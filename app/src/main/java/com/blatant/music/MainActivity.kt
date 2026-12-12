package com.blatant.music

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : Activity() {
    lateinit var root: GlassRoot
    lateinit var stack: Stack
    lateinit var tabsHost: FrameLayout
    lateinit var bar: TabBar
    lateinit var mini: MiniBar
    lateinit var layer: FrameLayout
    private val tabs = arrayOfNulls<Page>(7)
    var tab = TabBar.MINE
        private set
    val frames = ArrayList<PageFrame>()
    val overlays = ArrayList<Overlay>()
    private var nowPlaying: NowPlaying? = null
    private var builtInsets = false

    /** Things that move with the play position (the song bar's line, the player's bar and lyrics). */
    val tickers = ArrayList<() -> Unit>()
    private var resumed = false
    private val tick = object : Runnable {
        override fun run() {
            if (!resumed) return
            for (t in tickers.toList()) t()
            if (player.playing) root.postDelayed(this, 250)
        }
    }

    private val onPlayer: () -> Unit = {
        mini.update()
        barsCovered()
        nowPlaying?.onPlayer()
        root.removeCallbacks(tick)
        if (player.playing && resumed) root.post(tick) else for (t in tickers.toList()) t()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        window.decorView.setBackgroundColor(C.bg)
        // before the window is shown: an explicit direction here is never reset from the configuration
        Direction.apply(this)
        Backdrop.load()

        root = GlassRoot(this)
        stack = Stack(this)
        tabsHost = FrameLayout(this).apply { background = PageBg() }
        stack.addView(tabsHost, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(stack, FrameLayout.LayoutParams(MATCH, MATCH))
        mini = MiniBar(this)
        root.addView(mini, FrameLayout.LayoutParams(MATCH, MiniBar.H, Gravity.BOTTOM).apply { leftMargin = 8.dp; rightMargin = 8.dp })
        // starts hidden: barsCovered() brings it up once there is a song and the page wants it
        mini.visibility = View.INVISIBLE
        mini.translationY = 200.dp.toFloat()
        // its progress fill moves with the 250 ms tick, which stops with the screen and starts again in onResume
        tickers += { if (mini.visibility == View.VISIBLE) mini.invalidate() }
        bar = TabBar(this) { i, again -> pickTab(i, again) }
        root.addView(bar, FrameLayout.LayoutParams(bar.pillW, bar.pillH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        layer = FrameLayout(this)
        root.addView(layer, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)
        lightBars(!isDark)

        root.setOnApplyWindowInsetsListener { _, ins ->
            val sb = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = ins.getInsets(WindowInsets.Type.ime()).bottom
            Insets.top = sb.top
            Insets.bottom = sb.bottom
            bar.layoutParams = (bar.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = Insets.bottom + TabBar.GAP }
            mini.layoutParams = (mini.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = Insets.bottom + TabBar.GAP + TabBar.H + 8.dp }
            // the keyboard pushes up the overlays and the pages (chat, comments, search keep their box in sight)
            val lift = maxOf(0, ime - Insets.bottom)
            layer.setPadding(0, 0, 0, lift)
            stack.setPadding(0, 0, 0, lift)
            if (!builtInsets) {
                builtInsets = true
                showTab(MusicApp.prefs.getInt("tab", TabBar.MINE).coerceIn(0, 6))
                // rebuilt for a theme / language / direction change: back on that settings group
                SettingsPage.reopen?.let { g -> SettingsPage.reopen = null; push(SettingsPage(this, group = g)) }
                handleIntent(intent)
            }
            ins
        }
        root.requestApplyInsets()
        player.listeners += onPlayer
        Backdrop.listeners += backdropChanged
        Account.listeners += accountChanged
        wornState = dressState()
        Dress.listeners += dressWatch
        accountChanged()
        barsCovered()
    }

    /** The language the screens were built in. */
    private val builtZh = Lang.zh

    private var unreadFor = -1
    private val accountChanged: () -> Unit = {
        bar.setAvatar(if (Account.loggedIn) Account.me?.avatar else null)
        if (Account.version != unreadFor) { unreadFor = Account.version; checkUnread() }
    }

    private val backdropChanged: () -> Unit = { root.invalidate(); stack.invalidate(); invalidateAll(root) }

    private fun invalidateAll(v: View) {
        v.invalidate()
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) invalidateAll(v.getChildAt(i))
    }

    override fun onDestroy() {
        player.listeners -= onPlayer
        Backdrop.listeners -= backdropChanged
        Account.listeners -= accountChanged
        Dress.listeners -= dressWatch
        nowPlaying?.release()
        tabs.forEach { it?.onClose() }
        frames.forEach { it.page.onClose() }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** The notification opens the player. */
    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra("player", false) == true && player.current != null) root.post { openNowPlaying() }
    }

    fun lightBars(light: Boolean) {
        val m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (light) m else 0, m)
    }

    // MARK: tabs

    private fun makeTab(i: Int): Page = when (i) {
        TabBar.HEARTBEAT -> ModePage(this, ModePage.HEARTBEAT)
        TabBar.LIKED -> LikedPage(this)
        TabBar.SETTINGS -> SettingsPage(this, isTab = true)
        TabBar.ROAMING -> ModePage(this, ModePage.ROAMING)
        TabBar.ME -> ProfilePage(this, isTab = true)
        TabBar.MAIL -> MessagesPage(this, isTab = true)
        else -> HomePage(this)
    }

    /** The unread count on the mail cell: asked on start, on resume and every few minutes. */
    fun checkUnread() {
        if (!Account.loggedIn) { bar.setUnread(0); return }
        MusicApp.scope.launch {
            try { bar.setUnread(Api.unread().total) } catch (_: Exception) {}
        }
    }

    private val unreadTick = object : Runnable {
        override fun run() {
            if (!resumed) return
            checkUnread()
            root.postDelayed(this, 180_000)
        }
    }

    private fun showTab(i: Int) {
        val old = tabs[tab]
        if (old != null && tab != i) { old.view.visibility = View.GONE; old.onHide() }
        tab = i
        MusicApp.prefs.edit().putInt("tab", i).apply()
        bar.select(i)
        val p = tabs[i] ?: makeTab(i).also { tabs[i] = it; tabsHost.addView(it.view, FrameLayout.LayoutParams(MATCH, MATCH)) }
        p.view.visibility = View.VISIBLE
        if (frames.isEmpty()) {
            stopSpring(tabsHost, DynamicAnimation.TRANSLATION_X)
            tabsHost.visibility = View.VISIBLE
            tabsHost.translationX = 0f
            p.onShow(); applyChrome(p)
        }
    }

    private fun pickTab(i: Int, again: Boolean) {
        overlays.toList().forEach { it.dismiss() }
        if (frames.isNotEmpty()) {
            while (frames.isNotEmpty()) removeTop()
            if (i == tab) { tabs[tab]?.let { it.onShow(); applyChrome(it) }; return }
        }
        if (again && i == tab) { tabs[i]?.onReselect(); return }
        showTab(i)
    }

    fun top(): Page? = frames.lastOrNull()?.page ?: tabs[tab]

    fun applyChrome(p: Page) {
        barsCovered()
        lightBars(!isDark && !p.lightIcons)
        // the bars stay white everywhere; over the always-dark pages (Heartbeat, Roaming) no glass sampling over their skin
        val dark = p is ModePage
        if (GlassView.paused != dark) {
            GlassView.paused = dark
            bar.invalidate(); mini.invalidate()
        }
    }

    private var barsDown = false
    private var miniShown = false

    /** The song bar and the tabs step aside under the player, sheets and pages with their own bottom bar. */
    fun barsCovered() {
        val down = overlays.any { it.coversBars } || top()?.showBars == false
        val hasSong = player.current != null
        val fullDrop = Insets.bars.toFloat() + 24.dp
        if (down != barsDown) {
            barsDown = down
            spring(bar, DynamicAnimation.TRANSLATION_Y, if (down) fullDrop else 0f, 520f, 1f)
        }
        val miniWant = !down && hasSong && top()?.showSongBar != false
        if (miniWant != miniShown || (miniWant && mini.visibility != View.VISIBLE)) {
            miniShown = miniWant
            if (miniWant) mini.visibility = View.VISIBLE
            spring(mini, DynamicAnimation.TRANSLATION_Y, if (miniWant) 0f else fullDrop, 520f, 1f) { if (!miniShown) mini.visibility = View.INVISIBLE }
        }
    }

    // MARK: page stack

    /** [from]: the tapped picture, which the page grows out of. */
    fun push(p: Page, from: View? = null) {
        overlays.toList().forEach { it.dismiss() }
        val under = top()
        val f = PageFrame(this, p, this)
        stack.addView(f, FrameLayout.LayoutParams(MATCH, MATCH))
        frames += f
        val w = stack.width.toFloat().coerceAtLeast(1f)
        val dir = if (stack.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        if (from != null && from.isAttachedToWindow && from.width > 0) {
            // grows out of the tapped cover
            val r = IntArray(2); from.getLocationOnScreen(r)
            val sr = IntArray(2); stack.getLocationOnScreen(sr)
            f.pivotX = (r[0] - sr[0] + from.width / 2f)
            f.pivotY = (r[1] - sr[1] + from.height / 2f)
            val s = (from.width.toFloat() / w).coerceIn(0.15f, 0.9f)
            f.scaleX = s; f.scaleY = s; f.alpha = 0f
            f.animate().alpha(1f).setDuration(140).start()
            spring(f, DynamicAnimation.SCALE_X, 1f, 380f, 0.86f)
            spring(f, DynamicAnimation.SCALE_Y, 1f, 380f, 0.86f) { if (frames.lastOrNull() === f) prevView()?.let { if (it !== f) it.visibility = View.INVISIBLE } }
        } else {
            f.translationX = w * dir
            val prev = prevView()
            slide(f, 0f, 420f) { if (frames.lastOrNull() === f) prevView()?.let { if (it !== f) it.visibility = View.INVISIBLE } }
            prev?.let { slide(it, -w * 0.28f * dir, 420f) }
        }
        under?.onHide()
        p.onShow()
        applyChrome(p)
    }

    private fun prevView(): View? = if (frames.size >= 2) frames[frames.size - 2] else tabsHost

    fun canGoBack() = frames.isNotEmpty()

    fun pop() {
        if (frames.isEmpty()) return
        val f = frames.last()
        val w = stack.width.toFloat()
        val dir = if (stack.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        val prev = prevView()
        prev?.visibility = View.VISIBLE
        frames.removeAt(frames.size - 1)
        f.page.onHide()
        hideKeyboard(f)
        f.scaleX = 1f; f.scaleY = 1f; f.alpha = 1f
        slide(f, w * dir, 420f) { stack.removeView(f); f.page.onClose() }
        prev?.let { slide(it, 0f, 420f) }
        top()?.let { it.onShow(); applyChrome(it) }
    }

    private fun slide(v: View, to: Float, stiff: Float, vel: Float = 0f, end: (() -> Unit)? = null) =
        spring(v, DynamicAnimation.TRANSLATION_X, to, stiff, 1f, vel, onUpdate = { stack.invalidate() }, end = end)

    private fun removeTop() {
        val f = frames.removeAt(frames.size - 1)
        f.page.onHide()
        stack.removeView(f)
        f.page.onClose()
        prevView()?.apply { visibility = View.VISIBLE; translationX = 0f }
        tabsHost.translationX = 0f
    }

    fun swipeStart() {
        frames.lastOrNull()?.let { stopSpring(it, DynamicAnimation.TRANSLATION_X); it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f }
        prevView()?.let { stopSpring(it, DynamicAnimation.TRANSLATION_X); it.visibility = View.VISIBLE }
    }

    fun swipeTo(x: Float) {
        val f = frames.lastOrNull() ?: return
        val w = stack.width.toFloat()
        val dir = if (stack.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        f.translationX = x * dir
        prevView()?.translationX = (-w * 0.28f + x * 0.28f) * dir
        stack.invalidate()
    }

    fun swipeEnd(v: Float) {
        val f = frames.lastOrNull() ?: return
        val w = stack.width.toFloat()
        val dir = if (stack.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        val x = f.translationX * dir
        if (v > 700 || (x > w * 0.4f && v > -300)) {
            frames.removeAt(frames.size - 1)
            f.page.onHide()
            slide(f, w * dir, 380f, v * dir) { stack.removeView(f); f.page.onClose() }
            prevView()?.let { slide(it, 0f, 380f, v * 0.28f * dir) }
            top()?.let { it.onShow(); applyChrome(it) }
        } else {
            slide(f, 0f, 500f, v * dir)
            prevView()?.let { p -> slide(p, -w * 0.28f * dir, 500f) { if (frames.lastOrNull() === f) p.visibility = View.INVISIBLE } }
        }
    }

    // MARK: system

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        overlays.lastOrNull()?.let { it.dismiss(); return }
        top()?.let { if (it.back()) return }
        if (frames.isNotEmpty()) { pop(); return }
        if (tab != TabBar.MINE) { showTab(TabBar.MINE); return }
        // Back at the first page keeps the app (and its pages) around, like a music app should.
        moveTaskToBack(true)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        top()?.onShow()
        root.removeCallbacks(tick)
        root.post(tick)
        root.removeCallbacks(unreadTick)
        root.post(unreadTick)
        nowPlaying?.resume()
    }

    override fun onPause() {
        resumed = false
        nowPlaying?.pause()
        top()?.onHide()
        super.onPause()
    }

    /** The full player covers the page under it, or uncovers it (pages with a skin of their own rest meanwhile). */
    fun covered(c: Boolean) {
        tabs.forEach { it?.onCovered(c) }
        frames.forEach { it.page.onCovered(c) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Dark mode follows the phone unless the app sets its own; a switch rebuilds the screens.
        // So does the phone's language while Settings > Language follows it.
        if (Theme.mode == "system" || Lang.zh != builtZh) recreate()
        else Direction.apply(this)
    }

    fun toast(s: String) = Toast.show(this, s)

    // MARK: shared actions

    fun openList(load: suspend () -> SongList, cacheKey: String? = null, preview: SongList? = null, from: View? = null) =
        push(ListPage(this, load, cacheKey, preview), from)

    fun openPlaylist(p: Playlist, from: View? = null) = openList(
        { Api.playlist(p.id) }, "playlist:${p.id}",
        SongList(p.name, p.creator, p.cover, ArrayList(), "playlist:${p.id}", p.id, p.creatorId), from,
    )

    fun openAlbum(a: Album, from: View? = null) = openList(
        { Api.album(a.id) }, "album:${a.id}",
        SongList(a.name, listOfNotNull(a.artist, a.year).joinToString(" · "), a.cover, ArrayList(), "album:${a.id}"), from,
    )

    fun openArtist(a: ArtistCard, from: View? = null) = openList(
        { Api.artist(a.id) }, "artist:${a.id}",
        SongList(a.name, a.alias, a.pic, ArrayList(), "artist:${a.id}"), from,
    )

    /**
     * From the full player or Heartbeat / Roaming the comments rise and push that screen up
     * (and lower it again on the way back); from anywhere else they are a page.
     */
    fun openComments(song: Song) {
        if (overlays.any { it is CommentsPanel }) return
        val np = nowPlaying?.takeIf { it in overlays && it.view.parent != null }
        // a sheet still closing over the player (its ⋯ menu) does not count
        if (np != null) {
            CommentsPanel(this, song, np.view) { r -> if (r) np.pause() else np.resume() }.show()
            return
        }
        val mode = top() as? ModePage
        if (mode != null && mode.isBuilt) {
            CommentsPanel(this, song, mode.view) { r -> mode.onCovered(r) }.show()
            return
        }
        push(CommentsPage(this, song))
    }

    fun openNowPlaying() {
        if (player.current == null) return
        val np = nowPlaying ?: NowPlaying(this).also { nowPlaying = it }
        if (np in overlays) return
        np.show()
    }

    fun closeNowPlaying() { nowPlaying?.takeIf { it in overlays }?.dismiss() }

    /** Settings > Player look changed: the next open builds the player in the new look. */
    fun resetPlayer() {
        val np = nowPlaying ?: return
        if (np in overlays) return
        np.release()
        nowPlaying = null
    }

    private var wornState = ""
    private fun dressState() = "${Dress.current}:${Dress.installed(Dress.current)}"
    private val dressWatch: () -> Unit = {
        val s = dressState()
        if (s != wornState) { wornState = s; dressChanged() }
    }

    /** The worn decoration changed (or its package arrived): the player and the Heartbeat / Roaming pages draw it when built again. */
    private fun dressChanged() {
        resetPlayer()
        for (i in listOf(TabBar.HEARTBEAT, TabBar.ROAMING)) {
            if (i == tab) continue
            val p = tabs[i] ?: continue
            tabsHost.removeView(p.view)
            p.onClose()
            tabs[i] = null
        }
    }

    /** From the 我的 page's shortcuts. */
    fun goTab(i: Int) = pickTab(i, false)

    fun showQueue() = QueueSheet(this).show()

    /** Plays [songs] from [start] as the queue. */
    fun play(songs: List<Song>, start: Int, source: String?, sourceId: String?) {
        if (songs.isEmpty()) return
        askNotifications()
        val t0 = System.nanoTime()
        val maps = songs.map { it.toMap() }
        player.setQueue(maps, start.coerceIn(0, songs.size - 1), source, sourceId, true)
        log("player", "play ${songs.size} songs in ${(System.nanoTime() - t0) / 1_000_000} ms")
    }

    fun shuffle(songs: List<Song>, source: String?, sourceId: String?) {
        if (songs.isEmpty()) return
        player.setMode("shuffle")
        play(songs, (songs.indices).random(), source, sourceId)
    }

    /** Personal FM (私人漫游). The player tops the queue up by itself; already roaming, it just plays. */
    fun startRoaming(open: Boolean = true) {
        if (player.sourceId == Player.FM && player.current != null) {
            if (!player.playing) player.toggle()
            if (open) openNowPlaying()
            return
        }
        toast(L("Starting roaming", "开始私人漫游"))
        MusicApp.scope.launch {
            try {
                val songs = Api.personalFm()
                if (songs.isEmpty()) throw ApiError(L("Nothing came back", "没有拿到歌曲"))
                play(songs, 0, L("Roaming", "私人漫游"), Player.FM)
                if (open) openNowPlaying()
            } catch (e: Exception) { toast(L("Roaming: ${e.message}", "私人漫游：${e.message}")) }
        }
    }

    /** Roaming's bin: this song goes, NetEase stops picking it, the next one plays. */
    fun trashRoaming() {
        val s = player.current?.let { Song.fromMap(it) } ?: return
        player.next()
        MusicApp.scope.launch {
            try { Api.fmTrash(s.id); toast(L("Won't play this again", "不会再推荐这首歌")) } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
        }
    }

    /** The heartbeat list (心动模式), seeded by the playing song or a liked one. */
    fun startHeartbeat(open: Boolean = false) {
        val liked = Account.likedList
        if (!Account.loggedIn || liked == null) { toast(L("Log in first", "请先登录")); return }
        val seed = player.current?.let { Player.idOf(it) } ?: Account.liked.firstOrNull()
        if (seed == null) { toast(L("Like a song first", "先喜欢一首歌")); return }
        toast(L("Starting heartbeat", "开始心动模式"))
        MusicApp.scope.launch {
            try {
                val songs = Api.heartbeat(seed, liked.id)
                if (songs.isEmpty()) throw ApiError(L("Nothing came back", "没有拿到歌曲"))
                play(songs, 0, L("Heartbeat", "心动模式"), "heartbeat")
                if (open) openNowPlaying()
            } catch (e: Exception) { toast(L("Heartbeat: ${e.message}", "心动模式：${e.message}")) }
        }
    }

    // MARK: sign-in, pictures

    private var loginDone: ((Boolean) -> Unit)? = null
    private var picked: ((String?) -> Unit)? = null
    private var pickSquare = false
    private var pickMax = 1080
    private var pickTo = "pick"

    fun logIn(done: (Boolean) -> Unit = {}) {
        loginDone = done
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, LoginActivity::class.java), LOGIN)
    }

    fun pasteLogin() {
        askText(L("Log in with MUSIC_U", "用 MUSIC_U 登录"), L("MUSIC_U value or a whole Cookie header", "MUSIC_U 的值，或整段 Cookie"), lines = 3) { text ->
            if (text.isBlank()) return@askText
            val ok = ncm.signIn(text)
            if (ok) Account.signedIn()
            toast(if (ok) L("Logged in", "已登录") else L("No MUSIC_U in that", "里面没有 MUSIC_U"))
        }
    }

    /** Opens the photo picker. Answers a JPEG path: centre square when [square], no side over [max]. */
    fun pickImage(square: Boolean = false, max: Int = 1080, to: String = "pick", done: (String?) -> Unit) {
        picked = done
        pickSquare = square; pickMax = max; pickTo = to
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PICK)
        } catch (e: ActivityNotFoundException) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), PICK)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LOGIN) {
            val cookies = data?.getStringExtra(LoginActivity.COOKIES)
            val ok = cookies != null && ncm.signIn(cookies)
            if (ok) Account.signedIn()
            toast(if (ok) L("Logged in", "已登录") else L("Not logged in", "未登录"))
            loginDone?.invoke(ok)
            loginDone = null
        }
        if (requestCode == PICK) {
            val done = picked ?: return
            picked = null
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) { done(null); return }
            val square = pickSquare; val max = pickMax; val to = pickTo
            MusicApp.scope.launch {
                val path = withContext(Dispatchers.IO) {
                    try { savePicked(uri, square, max, to) } catch (e: Exception) { log("pick", "$e"); null }
                }
                done(path)
            }
        }
    }

    private fun savePicked(uri: Uri, square: Boolean, max: Int, to: String): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= max) sample *= 2
        var bmp = contentResolver.openInputStream(uri)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("not a picture")
        val turn = try {
            contentResolver.openInputStream(uri)!!.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        } catch (e: Exception) { 0f }
        if (turn != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(turn) }, true)
        if (square) {
            val side = minOf(bmp.width, bmp.height)
            bmp = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        }
        val scale = max.toFloat() / maxOf(bmp.width, bmp.height)
        if (scale < 1f) bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        val out = if (to == "background") File(filesDir, "background.jpg") else File(cacheDir, "$to-${System.currentTimeMillis()}.jpg")
        val tmp = File(out.path + ".tmp")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        tmp.renameTo(out)
        return out.absolutePath
    }

    /** Once, at the first play: the media notification needs it on Android 13+. */
    private fun askNotifications() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (MusicApp.prefs.getBoolean("askedNotify", false)) return
        MusicApp.prefs.edit().putBoolean("askedNotify", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
    }

    private companion object {
        const val LOGIN = 7
        const val PICK = 8
    }
}
