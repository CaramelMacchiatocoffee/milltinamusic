package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

/**
 * The Heartbeat and Roaming tabs, immersive like the official app's 漫游 tab: the playing song of
 * that mode large on its blurred cover, its own buttons, or a start button while it is not playing.
 */
class ModePage(act: MainActivity, private val kind: Int) : Page(act) {
    companion object {
        const val HEARTBEAT = 0
        const val ROAMING = 1
    }

    override val lightIcons = true
    private val backdrop = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val cover = CoverView(act, 280)

    /** The player decoration (梵高星空) behind the page, the playing song's cover on its disc. */
    private val skin: StarrySkin? = if (PlayerLook.skin == "starry" && StarrySkin.available(act)) StarrySkin(act) else null
    private var shown = false
    private var covered = false
    private var coverJob: kotlinx.coroutines.Job? = null
    private var lastIndex = -1
    private val name = act.text("", 20f, C.white, bold = true, lines = 1).apply { gravity = Gravity.CENTER }
    private val artist = act.text("", 14f, 0xB3FFFFFF.toInt(), lines = 1).apply { gravity = Gravity.CENTER }
    private val startBtn = act.text("", 15f, C.black, bold = true).apply { gravity = Gravity.CENTER; background = box(C.white) }
    private val hint = act.text("", 13f, 0x99FFFFFF.toInt()).apply { gravity = Gravity.CENTER }
    private var pill = ModeBar(act, kind)
    private val pillHost = FrameLayout(act)
    private val playingBox = LinearLayout(act)
    private val idleBox = LinearLayout(act)
    private lateinit var content: LinearLayout
    private var shownId = -1L

    private val sourceId get() = if (kind == ROAMING) Player.FM else "heartbeat"
    private val active get() = player.sourceId == sourceId && player.current != null

    /** Playing this mode, the page is the player: no song bar under it. */
    override val showSongBar: Boolean get() = !active
    private var wasActive: Boolean? = null

    override fun build(): View = FrameLayout(act).apply {
        setBackgroundColor(C.black)
        if (skin != null) {
            addView(skin, FrameLayout.LayoutParams(MATCH, MATCH))
        } else {
            addView(backdrop, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(View(context).apply { setBackgroundColor(0xA6000000.toInt()) }, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        addView(act.col {
            content = this
            setPadding(0, Insets.top, 0, Insets.listEnd)
            addView(act.col {
                setPadding(20.dp, 14.dp, 20.dp, 0)
                addView(context.text(if (kind == ROAMING) L("Roaming", "私人漫游") else L("Heartbeat", "心动模式"), 24f, C.white).apply { weight(700) })
                addView(context.text(if (kind == ROAMING) L("Personal FM: songs picked for you, one after another", "为你挑选的歌，一首接一首")
                    else L("Songs that go with the ones you love", "和你喜欢的歌相似的歌"),
                    13f, 0x99FFFFFF.toInt()), linLp().apply { topMargin = 4.dp })
            }, linLp())
            addView(FrameLayout(context).apply {
                if (skin != null) {
                    // the disc is drawn by the skin: this is only where a tap lands
                    setOnTouchListener { _, e ->
                        if (e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                            val r = IntArray(2); skin.getLocationOnScreen(r)
                            if (skin.frameRect().contains(e.rawX - r[0], e.rawY - r[1])) skin.swing()
                            else if (active) act.openNowPlaying() else start()
                        }
                        true
                    }
                    return@apply
                }
                addView(cover, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
                addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                    val side = minOf(r - l - 64.dp, b - t - 24.dp).coerceAtLeast(0)
                    val lp = cover.layoutParams
                    if (lp.width != side) { lp.width = side; lp.height = side; cover.layoutParams = lp }
                }
            }, linLp(MATCH, 0, 1f))
            cover.elevation = 12f.dpf
            cover.dark()
            cover.pressable(0.97f) { if (active) act.openNowPlaying() else start() }
            playingBox.apply {
                orientation = LinearLayout.VERTICAL
                addView(name, linLp().apply { leftMargin = 24.dp; rightMargin = 24.dp })
                addView(artist, linLp().apply { leftMargin = 24.dp; rightMargin = 24.dp; topMargin = 4.dp })
                pillHost.addView(pill, FrameLayout.LayoutParams(pill.pillW, pill.pillH, Gravity.CENTER))
                addView(pillHost, linLp().apply { topMargin = 18.dp })
            }
            addView(playingBox, linLp())
            idleBox.apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(hint, linLp().apply { leftMargin = 24.dp; rightMargin = 24.dp })
                addView(startBtn, linLp(200.dp, 44.dp).apply { topMargin = 14.dp })
            }
            addView(idleBox, linLp())
            startBtn.pressable(0.96f) { start() }
        }, FrameLayout.LayoutParams(MATCH, MATCH))
        player.listeners += onPlayer
        Account.listeners += onPlayer
        update()
    }

    private val onPlayer: () -> Unit = { update() }

    override fun onClose() {
        player.listeners -= onPlayer
        Account.listeners -= onPlayer
        skin?.release()
        super.onClose()
    }

    override fun onShow() { shown = true; skinState() }
    override fun onHide() { shown = false; skinState() }

    /** Under the full player the skin rests (and hides, so the player's own skin is the one on screen). */
    override fun onCovered(c: Boolean) { covered = c; skinState() }

    private fun skinState() {
        val s = skin ?: return
        if (shown && !covered) {
            s.visibility = View.VISIBLE
            if (!s.active) { s.start(); s.shown() }
        } else {
            s.stop()
            if (covered) s.visibility = View.INVISIBLE
        }
    }

    private fun start() {
        if (kind == ROAMING) act.startRoaming(open = false)
        else if (!Account.loggedIn) act.logIn() else act.startHeartbeat(open = false)
    }

    private fun update() {
        val on = active
        if (on != wasActive) {
            wasActive = on
            if (act.top() === this) act.barsCovered()
            content.setPadding(0, Insets.top, 0, if (on) TabBar.H + TabBar.GAP + Insets.bottom + 18.dp else Insets.listEnd)
        }
        playingBox.visibility = if (on) View.VISIBLE else View.GONE
        idleBox.visibility = if (on) View.GONE else View.VISIBLE
        skin?.playing = on && player.playing && !player.buffering
        if (on) {
            val s = Song.fromMap(player.current!!)
            if (s.id != shownId) {
                val dir = if (lastIndex >= 0 && player.index < lastIndex) -1 else 1
                shownId = s.id
                lastIndex = player.index
                cover.set(s.cover)
                Img.load(backdrop, sized(s.cover, 24), 0, fade = false, keep = true)
                name.text = s.name
                artist.text = s.artistText
                if (skin == null) cover.bounce(0.94f)
                skin?.let { sk ->
                    coverJob?.cancel()
                    coverJob = launch {
                        val b = s.cover?.let { Img.soft(sized(it, 600)!!, 600) }
                        sk.cover(b, dir)
                        sk.swing()
                    }
                }
            }
            // Roaming: a previous button pops in once there is a song to go back to
            val wantPrev = kind == ROAMING && player.index > 0
            if (wantPrev != pill.withPrev) {
                pillHost.removeView(pill)
                pill = ModeBar(act, kind, wantPrev)
                pillHost.addView(pill, FrameLayout.LayoutParams(pill.pillW, pill.pillH, Gravity.CENTER))
                pill.bounce(0.9f)
            }
            pill.update()
        } else {
            if (shownId != -1L) skin?.cover(null, 1)
            shownId = -1
            lastIndex = -1
            cover.set(null)
            backdrop.setImageDrawable(null)
            val needLogin = kind == HEARTBEAT && !Account.loggedIn
            hint.text = when {
                needLogin -> L("Log in to start heartbeat mode.", "登录后开启心动模式。")
                kind == ROAMING -> L("Tap to start. Songs you bin are not picked again.", "点击开始。扔进垃圾桶的歌不会再推荐。")
                else -> L("Starts from the playing song, or one you liked.", "从正在播放的歌或你喜欢的歌开始。")
            }
            startBtn.text = when {
                needLogin -> L("Log in", "登录")
                kind == ROAMING -> L("Start roaming", "开始漫游")
                else -> L("Start heartbeat", "开启心动模式")
            }
        }
    }
}

/**
 * The mode page's buttons, joined like the tabs. Heartbeat: like, previous, play, next, queue.
 * Roaming: like, bin, play, next, comments; once a song was skipped there is one to go back to,
 * and a previous button joins them ([withPrev]: the page swaps the pill and it pops in).
 */
@SuppressLint("ViewConstructor")
class ModeBar(private val act: MainActivity, private val kind: Int, val withPrev: Boolean = false) :
    PillBar(act, if (kind == ModePage.ROAMING && withPrev) 6 else 5, 58.dp, 52.dp, 5.dp) {
    override val block = false

    private enum class B { LIKE, BIN, PREV, PLAY, NEXT, COMMENTS, QUEUE }

    private val buttons: List<B> = when {
        kind != ModePage.ROAMING -> listOf(B.LIKE, B.PREV, B.PLAY, B.NEXT, B.QUEUE)
        withPrev -> listOf(B.LIKE, B.BIN, B.PREV, B.PLAY, B.NEXT, B.COMMENTS)
        else -> listOf(B.LIKE, B.BIN, B.PLAY, B.NEXT, B.COMMENTS)
    }

    init {
        rest(buttons.indexOf(B.PLAY), animate = false)
        update()
    }

    override fun keeps(i: Int) = false

    fun update() {
        val s = player.current?.let { Song.fromMap(it) }
        val liked = s != null && Account.liked.contains(s.id)
        buttons.forEachIndexed { i, b ->
            val (ico, size) = when (b) {
                B.LIKE -> (if (liked) Ico.heart else Ico.heartLine) to 24
                B.BIN -> Ico.trash to 24
                B.PREV -> Ico.prev to 28
                B.PLAY -> (if (player.playing) Ico.pause else Ico.play) to 34
                B.NEXT -> Ico.next to 28
                B.COMMENTS -> Ico.bubble to 22
                B.QUEUE -> Ico.queue to 22
            }
            cells[i].setImageDrawable(ico.copy(if (b == B.LIKE && liked) C.accent else C.white).apply { setBounds(0, 0, size.dp, size.dp) })
        }
    }

    override fun picked(i: Int, again: Boolean) {
        val s = player.current?.let { Song.fromMap(it) } ?: return
        when (buttons[i]) {
            B.LIKE -> if (Account.loggedIn) Account.toggleLike(s) { act.toast(it) } else act.logIn()
            B.BIN -> act.trashRoaming()
            B.PREV -> player.prev()
            B.PLAY -> player.toggle()
            B.NEXT -> player.next()
            B.COMMENTS -> act.openComments(s)
            B.QUEUE -> act.showQueue()
        }
    }
}

@Suppress("unused") private val keepCtx = Context::class
