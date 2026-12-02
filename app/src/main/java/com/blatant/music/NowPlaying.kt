package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Settings > Player look: "starry" (the 梵高星空 decoration) or "plain" (the blurred cover).
 * The decoration's pictures are NetEase's and are not in the public repository: without them
 * (app/src/main/assets/skin/starry) the look is always plain and Settings doesn't offer it.
 */
object PlayerLook {
    val starryInstalled: Boolean by lazy { StarrySkin.available(MusicApp.ctx) }
    val skin: String get() = if (starryInstalled) MusicApp.prefs.getString("skin", null) ?: "starry" else "plain"
    fun set(s: String) = MusicApp.prefs.edit().putString("skin", s).apply()
}

/** The full player: rises from the bottom, pulls down to close. Always dark. */
class NowPlaying(act: MainActivity) : Overlay(act) {
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var skin: StarrySkin? = null
    private val backdrop = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val scrim = View(act).apply { setBackgroundColor(0x99000000.toInt()) }
    private val cover = CoverView(act, 300)
    private val middle = FrameLayout(act)
    private val lyrics = LyricsView(act) { showLyrics(false) }
    private val name = act.text("", 20f, C.white, bold = true, lines = 1)
    private val artist = act.text("", 14f, 0xB3FFFFFF.toInt(), lines = 1)
    private val quality = act.text("", 10f, 0xB3FFFFFF.toInt()).apply { setPadding(5.dp, 1.dp, 5.dp, 1.dp); background = box(0, 0x8AFFFFFF.toInt(), 1.dp) }
    private val warn = act.text("", 12f, 0xFFFF8A80.toInt())
    private val comments = act.text("", 9f, 0xB3FFFFFF.toInt())
    private val like = ImageView(act)
    private val source = act.text("", 13f, C.white, lines = 1).apply { gravity = Gravity.CENTER }
    private val seek = SeekBar(act)
    private val now = act.text("0:00", 11f, 0x99FFFFFF.toInt())
    private val loading = act.text("", 11f, 0x99FFFFFF.toInt())
    private val total = act.text("0:00", 11f, 0x99FFFFFF.toInt())
    private val controls = ControlBar(act)
    private val content: LinearLayout
    private var showingLyrics = false
    private var songId = -1L
    private var lastIndex = -1
    private var commentJob: Job? = null
    private val counts = HashMap<Long, Int>()
    private var coverJob: Job? = null

    override val view: FrameLayout = object : FrameLayout(act) {
        private var y0 = 0f
        private var x0 = 0f
        private var drag = false
        private var vt: VelocityTracker? = null
        private val slop = ViewConfiguration.get(act).scaledTouchSlop

        private fun onLyrics(x: Float, y: Float): Boolean {
            if (!showingLyrics) return false
            val r = IntArray(2); lyrics.getLocationOnScreen(r)
            return x >= r[0] && y >= r[1] && x < r[0] + lyrics.width && y < r[1] + lyrics.height
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; x0 = e.rawX; drag = false; vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(e) }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dy = e.rawY - y0
                    // pull down anywhere outside the lyrics and the seek bar to close
                    if (dy > slop && abs(dy) > abs(e.rawX - x0) * 1.4f && !onLyrics(e.rawX, e.rawY) && !seek.dragging) { drag = true; y0 = e.rawY; return true }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            vt?.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; return true }
                MotionEvent.ACTION_MOVE -> if (drag) translationY = (e.rawY - y0).coerceIn(0f, height.toFloat())
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag) {
                    drag = false
                    vt?.computeCurrentVelocity(1000)
                    val v = vt?.yVelocity ?: 0f
                    if (translationY > 120.dp || v > 700 * density) dismiss() else spring(this, DynamicAnimation.TRANSLATION_Y, 0f, 600f, 0.85f)
                }
            }
            return true
        }
    }

    init {
        view.isClickable = true
        view.setBackgroundColor(0)
        if (PlayerLook.skin == "starry" && StarrySkin.available(act)) {
            // above the Heartbeat / Roaming pages' own skin surface while sliding up over them
            skin = StarrySkin(act).apply { setZOrderMediaOverlay(true) }
            view.addView(skin, FrameLayout.LayoutParams(MATCH, MATCH))
        } else {
            view.setBackgroundColor(C.black)
            view.addView(backdrop, FrameLayout.LayoutParams(MATCH, MATCH))
            view.addView(scrim, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        content = act.col {
            setPadding(0, Insets.top, 0, Insets.bottom)
            addView(topBar(), linLp(MATCH, 52.dp))
            addView(middle, linLp(MATCH, 0, 1f))
            addView(titleRow(), linLp())
            addView(seekRow(), linLp())
            addView(FrameLayout(context).apply { addView(controls, FrameLayout.LayoutParams(controls.pillW, controls.pillH, Gravity.CENTER)) }, linLp(MATCH, WRAP).apply { topMargin = 6.dp })
            addView(View(context), linLp(MATCH, 14.dp))
        }
        view.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        // the middle: the cover (plain) or a tap target over the disc (skin); lyrics in its place
        if (skin == null) {
            middle.addView(FrameLayout(act).apply {
                addView(cover, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
                elevation = 0f
            }, FrameLayout.LayoutParams(MATCH, MATCH))
            cover.elevation = 12f.dpf
            middle.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                val side = ((r - l) - 56.dp).coerceAtMost((b - t) - 24.dp).coerceAtLeast(0)
                val lp = cover.layoutParams
                if (lp.width != side) { lp.width = side; lp.height = side; cover.layoutParams = lp }
            }
        }
        lyrics.visibility = View.GONE
        middle.addView(lyrics, FrameLayout.LayoutParams(MATCH, MATCH))
        middle.setOnClickListener {}
        val tap = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val s = skin
                if (s != null && !showingLyrics) {
                    val r = IntArray(2); middle.getLocationOnScreen(r)
                    val vr = IntArray(2); view.getLocationOnScreen(vr)
                    if (s.frameRect().contains(e.rawX - vr[0], e.rawY - vr[1])) { s.swing(); return true }
                }
                if (!showingLyrics) showLyrics(true)
                return true
            }
        })
        middle.setOnTouchListener { _, e -> if (!showingLyrics) tap.onTouchEvent(e) else false }
    }

    private fun glassSquare(ico: Ico, size: Int, icoSize: Int, run: () -> Unit): View = GlassView(act).apply {
        still = true
        rounded = true
        tint = 0x29FFFFFF
        addView(ImageView(context).apply { setImageDrawable(ico.copy(C.white)) }, FrameLayout.LayoutParams(icoSize.dp, icoSize.dp, Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(size.dp, size.dp)
        pressable(0.88f) { run() }
    }

    private fun topBar(): View = act.row {
        setPadding(10.dp, 0, 10.dp, 0)
        addView(glassSquare(Ico.down, 40, 28) { dismiss() })
        addView(context.col {
            gravity = Gravity.CENTER
            addView(context.text(L("Now playing", "正在播放"), 11f, 0x99FFFFFF.toInt()).apply { gravity = Gravity.CENTER }, linLp())
            addView(source, linLp())
        }, linLp(0, WRAP, 1f))
        addView(glassSquare(Ico.more, 40, 22) { player.current?.let { act.songMenu(Song.fromMap(it)) } })
    }

    private fun titleRow(): View = act.row {
        setPadding(28.dp, 8.dp, 12.dp, 4.dp)
        addView(context.col {
            addView(name, linLp())
            addView(context.row {
                addView(artist, linLp(WRAP, WRAP).apply { marginEnd = 8.dp })
                addView(quality, linLp(WRAP, WRAP))
            }, linLp().apply { topMargin = 3.dp })
            addView(warn, linLp().apply { topMargin = 4.dp })
        }, linLp(0, WRAP, 1f))
        artist.setOnClickListener {
            val s = player.current?.let { Song.fromMap(it) } ?: return@setOnClickListener
            val a = s.artists.firstOrNull { it.id != 0L } ?: return@setOnClickListener
            dismiss()
            act.openList({ Api.artist(a.id) }, "artist:${a.id}")
        }
        quality.setOnClickListener { act.qualitySheet() }
        addView(FrameLayout(context).apply {
            addView(ImageView(context).apply { setImageDrawable(Ico.bubble.copy(C.white)) }, FrameLayout.LayoutParams(22.dp, 22.dp, Gravity.CENTER))
            addView(comments, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { leftMargin = 29.dp; topMargin = 7.dp })
            pressable(0.88f) { player.current?.let { act.openComments(Song.fromMap(it)) } }
        }, linLp(48.dp, 48.dp))
        addView(like.apply { setPadding(12.dp, 12.dp, 12.dp, 12.dp) }, linLp(48.dp, 48.dp))
        like.pressable(0.85f) {
            val s = player.current?.let { Song.fromMap(it) } ?: return@pressable
            Account.toggleLike(s) { act.toast(it) }
            like.bounce(0.6f)
        }
    }

    private fun seekRow(): View = act.col {
        setPadding(28.dp, 6.dp, 28.dp, 0)
        addView(seek, linLp(MATCH, 24.dp))
        addView(context.row {
            addView(now, linLp(0, WRAP, 1f))
            addView(loading.apply { gravity = Gravity.CENTER }, linLp(WRAP, WRAP))
            addView(total.apply { gravity = Gravity.END }, linLp(0, WRAP, 1f))
        }, linLp().apply { topMargin = 2.dp })
    }

    private fun showLyrics(on: Boolean) {
        showingLyrics = on
        skin?.lyrics(on)
        val s = player.current?.let { Song.fromMap(it) }
        if (on) {
            lyrics.visibility = View.VISIBLE
            lyrics.alpha = 0f
            lyrics.animate().alpha(1f).setDuration(260).start()
            s?.let { lyrics.show(it) }
            if (skin == null) cover.animate().alpha(0f).setDuration(260).start()
        } else {
            lyrics.animate().alpha(0f).setDuration(200).withEndAction { if (!showingLyrics) lyrics.visibility = View.GONE }.start()
            if (skin == null) cover.animate().alpha(1f).setDuration(260).start()
        }
    }

    // MARK: open / close

    override fun show() {
        super.show()
        act.lightBars(false)
        act.tickers += ticker
        view.translationY = screenH.toFloat()
        onPlayer()
        skin?.let { it.start(); it.shown() }
        view.post {
            spring(view, DynamicAnimation.TRANSLATION_Y, 0f, 260f, 0.92f) { if (view.parent != null) act.covered(true) }
        }
    }

    override fun dismiss() {
        if (view.parent == null) return
        act.covered(false)
        act.tickers -= ticker
        stopSpring(view, DynamicAnimation.TRANSLATION_Y)
        view.animate().translationY(view.height.toFloat().coerceAtLeast(screenH.toFloat())).setDuration(280).setInterpolator(AccelerateInterpolator(1.6f)).withEndAction {
            skin?.stop()
            close()
            act.top()?.let { act.applyChrome(it) }
        }.start()
    }

    fun pause() { if (view.parent != null) skin?.stop() }
    fun resume() {
        if (view.parent == null) return
        skin?.start()
        // back from the screen off: the bar and the lyrics go straight to where the song is now
        seek.jump()
        lyrics.follow(jump = true)
        ticker()
    }
    fun release() { skin?.release(); lyrics.stop() }

    private val ticker: () -> Unit = {
        seek.follow()
        val d = player.duration()
        now.text = Fmt.clock((seek.shown * d).toLong())
        total.text = Fmt.clock(d)
        lyrics.follow()
    }

    fun onPlayer() {
        val m = player.current
        if (m == null) { if (view.parent != null) dismiss(); return }
        val s = Song.fromMap(m)
        skin?.playing = player.playing && !player.buffering
        source.text = player.source ?: ""
        name.text = s.name
        artist.text = s.artistText
        quality.text = qualityName(player.gotLevel ?: player.quality)
        val err = player.error
        warn.visibility = if (err != null || player.trial) View.VISIBLE else View.GONE
        warn.text = if (err == Player.NOT_AVAILABLE) L("Not available. If no song plays, let this app bypass the VPN.", "无法播放。如果所有歌都放不了，让这个 app 绕过 VPN。")
            else err ?: L("Trial clip (VIP song)", "试听片段（会员歌曲）")
        like.visibility = if (Account.loggedIn) View.VISIBLE else View.GONE
        val liked = Account.liked.contains(s.id)
        like.setImageDrawable((if (liked) Ico.heart else Ico.heartLine).copy(if (liked) C.accent else C.white))
        loading.text = if (player.buffering && player.playing) L("Loading", "加载中") else ""
        controls.update()
        ticker()
        if (s.id != songId) {
            val dir = if (lastIndex >= 0 && player.index < lastIndex && player.index >= 0) -1 else 1
            songId = s.id
            lastIndex = player.index
            seek.jump()
            cover.set(s.cover)
            Img.load(backdrop, sized(s.cover, 24), 0, fade = false, keep = true)
            if (showingLyrics) lyrics.show(s)
            loadComments(s.id)
            skin?.let { sk ->
                coverJob?.cancel()
                coverJob = scope.launch {
                    val b = s.cover?.let { Img.soft(sized(it, 600)!!, 600) }
                    sk.cover(b, dir)
                    sk.swing()
                }
            }
        }
    }

    private fun loadComments(id: Long) {
        comments.text = counts[id]?.let { label(it) } ?: ""
        if (counts.containsKey(id)) return
        commentJob?.cancel()
        commentJob = scope.launch {
            try {
                val n = Api.commentTotal(id)
                counts[id] = n
                if (songId == id) comments.text = label(n)
            } catch (_: Exception) {}
        }
    }

    private fun label(n: Int) = when { n <= 0 -> ""; n >= 100000 -> L("100K+", "10w+"); n >= 10000 -> L("10K+", "1w+"); n >= 1000 -> "999+"; else -> "$n" }

    companion object {
        // a getter: the names follow Settings > Language, which can change while the process lives
        val qualities get() = listOf(
            Triple("standard", L("Standard", "标准"), "128k MP3"),
            Triple("higher", L("Higher", "较高"), "192k MP3"),
            Triple("exhigh", L("Extreme", "极高"), "320k MP3"),
            Triple("lossless", L("Lossless", "无损"), L("FLAC, VIP", "FLAC，会员")),
            Triple("hires", "Hi-Res", L("24-bit FLAC, VIP", "24 位 FLAC，会员")),
        )

        fun qualityName(level: String?) = qualities.firstOrNull { it.first == level }?.second ?: (level ?: "")
    }
}

/**
 * The seek bar, as the alarm app's slider: a flat 12 dp bar that fills from the inside. While
 * dragged the fill trails the finger through an overdamped spring and the bar stretches and thins
 * when pulled past an end; the seek happens where the finger lifts.
 */
class SeekBar(ctx: Context) : View(ctx) {
    private val give = 0.04f
    private val barH = 12.dp.toFloat()
    private val p = Paint()
    private var fill = 0f
    private var aim = 0f
    var dragging = false
        private set
    private var seekTo: Long? = null
    private var seekAt = 0L
    private var anim: SpringAnimation? = null
    private val holder = FloatValueHolder(0f)

    val shown: Float get() = fill.coerceIn(0f, 1f)

    private val played: Float
        get() {
            val d = player.duration()
            return if (d > 0) (player.position().toFloat() / d).coerceIn(0f, 1f) else 0f
        }

    /** Not dragged: the fill is the play position (held at a just-asked seek until the player is near it). */
    fun follow() {
        if (dragging || anim?.isRunning == true) return
        val s = seekTo
        if (s != null) {
            val near = abs(player.position() - s) < 2000
            if (!near && System.currentTimeMillis() - seekAt < 3000) return
            seekTo = null
        }
        fill = played
        invalidate()
    }

    /** A new song: straight to its spot. */
    fun jump() {
        anim?.cancel()
        seekTo = null
        fill = played
        invalidate()
    }

    private fun moveTo(t: Float) {
        if (anim == null) {
            anim = SpringAnimation(holder).setSpring(SpringForce().setStiffness(90f).setDampingRatio(1.05f)).apply {
                setMinimumVisibleChange(0.0005f)
                addUpdateListener { _, v, _ -> fill = v; invalidate() }
            }
        }
        val a = anim!!
        if (!a.isRunning) holder.value = fill
        a.animateToFinalPosition(t)
    }

    private fun stretch(over: Float) = give * (1 - 1 / (1 + over * 9))

    private fun aimAt(x: Float) {
        val dx = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x else x
        aim = dx / width.coerceAtLeast(1)
        moveTo(if (aim < 0) -stretch(-aim) else if (aim > 1) 1 + stretch(aim - 1) else aim)
    }

    private fun release() {
        dragging = false
        val f = aim.coerceIn(0f, 1f)
        val ms = (f * player.duration()).toLong()
        seekTo = ms
        seekAt = System.currentTimeMillis()
        player.seek(ms)
        moveTo(f)
    }

    private var x0 = 0f
    private var y0 = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.x - x0) > 4.dp) dragging = true
                if (dragging) aimAt(e.x)
            }
            MotionEvent.ACTION_UP -> { if (!dragging) aimAt(e.x); release() }
            MotionEvent.ACTION_CANCEL -> if (dragging) release()
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        c.save()
        if (layoutDirection == LAYOUT_DIRECTION_RTL) { c.translate(w, 0f); c.scale(-1f, 1f) }
        val t = fill
        val over = if (t < 0) t else maxOf(0f, t - 1)
        val hh = barH * (1 - 0.3f * abs(over) / give)
        val mid = height / 2f
        val l = minOf(0f, over) * w
        val r = w + maxOf(0f, over) * w
        p.color = 0x3DFFFFFF
        c.drawRect(l, mid - hh / 2, r, mid + hh / 2, p)
        p.color = C.white
        c.drawRect(l, mid - hh / 2, l + (r - l) * t.coerceIn(0f, 1f), mid + hh / 2, p)
        c.restore()
    }
}

/**
 * Lyrics with their translation; the current line stays a little above the middle. Scrolling by
 * hand holds the auto-scroll for three seconds; tapping a line seeks to it, a double tap goes back.
 */
@SuppressLint("ViewConstructor")
class LyricsView(ctx: Context, private val back: () -> Unit) : FrameLayout(ctx) {
    private val scroll = object : ScrollView(ctx) {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) heldUntil = System.currentTimeMillis() + 3000
            return super.onTouchEvent(ev)
        }
    }
    private val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val note = ctx.text("", 14f, 0x99FFFFFF.toInt()).apply { gravity = Gravity.CENTER }
    private var lines: List<LyricLine> = emptyList()
    private val rows = ArrayList<LinearLayout>()
    private var current = -1
    private var heldUntil = 0L
    private var songId = -1L
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var job: Job? = null

    companion object { private val cache = HashMap<Long, List<LyricLine>>() }

    init {
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(column, LayoutParams(MATCH, WRAP))
        addView(scroll, LayoutParams(MATCH, MATCH))
        addView(note, LayoutParams(MATCH, MATCH))
        note.setOnClickListener { back() }
        fadeEdges(this, 0.1f, 0.15f)
    }

    fun stop() { job?.cancel() }

    fun show(s: Song) {
        if (s.id == songId) return
        songId = s.id
        lines = emptyList()
        column.removeAllViews(); rows.clear(); current = -1
        note.text = L("Loading lyrics", "歌词加载中")
        note.visibility = VISIBLE
        job?.cancel()
        job = scope.launch {
            try {
                val l = cache[s.id] ?: Api.lyrics(s.id).also { cache[s.id] = it }
                if (songId != s.id) return@launch
                post { if (songId == s.id) put(l) }
            } catch (e: Exception) {
                note.text = e.message ?: L("No lyrics", "暂无歌词")
            }
        }
    }

    private fun put(l: List<LyricLine>) {
        lines = l
        if (l.isEmpty()) { note.text = L("No lyrics", "暂无歌词"); return }
        note.visibility = GONE
        column.setPadding(0, (height * 0.4f).toInt(), 0, (height * 0.4f).toInt())
        val gd = { i: Int -> GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { player.seek(lines[i].time); heldUntil = 0; return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { back(); return true }
        }) }
        l.forEachIndexed { i, line ->
            val r = context.col {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(28.dp, 8.dp, 28.dp, 8.dp)
                addView(context.text(line.text, 15f, 0x8AFFFFFF.toInt()).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.35f) }, linLp())
                if (!line.trans.isNullOrEmpty()) addView(context.text(line.trans, 13f, 0x8AFFFFFF.toInt()).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f) }, linLp().apply { topMargin = 2.dp })
            }
            val det = gd(i)
            r.setOnTouchListener { _, e -> det.onTouchEvent(e); true }
            rows += r
            column.addView(r, linLp())
        }
        post { follow(jump = true) }
    }

    fun follow(jump: Boolean = false) {
        if (lines.isEmpty() || visibility != VISIBLE) return
        val t = player.position() + 150
        var i = -1
        for (k in lines.indices) if (lines[k].time <= t) i = k
        if (i == current && !jump) return
        val old = current
        current = i
        if (old in rows.indices) style(rows[old], false)
        if (i in rows.indices) style(rows[i], true)
        if (System.currentTimeMillis() < heldUntil || i < 0) return
        val r = rows[i]
        val target = (r.top + r.height / 2 - scroll.height * 0.38f).toInt().coerceAtLeast(0)
        if (jump) scroll.scrollTo(0, target) else scroll.smoothScrollTo(0, target)
    }

    private fun style(r: LinearLayout, on: Boolean) {
        (r.getChildAt(0) as TextView).apply {
            textSize = if (on) 18f else 15f
            setTextColor(if (on) C.white else 0x8AFFFFFF.toInt())
            weight(if (on) 600 else 400)
        }
        (r.getChildAt(1) as? TextView)?.apply {
            textSize = if (on) 14f else 13f
            setTextColor(if (on) C.white else 0x8AFFFFFF.toInt())
        }
    }
}

/** The queue in a sheet: tap to play, the cross to take out. */
class QueueSheet(private val a: MainActivity) : Sheet(a, QueueBody(a), 0.7f, fixed = true) {
    override fun onOpen() {
        super.onOpen()
        (panel.getChildAt(0) as QueueBody).attach(this)
    }
    override fun onClosed() { (panel.getChildAt(0) as QueueBody).detach() }
}

@SuppressLint("ViewConstructor")
class QueueBody(private val act: MainActivity) : LinearLayout(act) {
    private val count = act.text("", 13f, C.muted)
    private val modeIcon = ImageView(act)
    private val modeLabel = act.text("", 13f, C.fg)
    private val list = RecyclerView(act)
    private var qv = -1
    private var sheet: Sheet? = null
    private var songs: List<Song> = emptyList()

    init {
        orientation = VERTICAL
        addView(act.row {
            setPadding(16.dp, 0, 4.dp, 0)
            addView(context.text(L("Queue", "播放列表"), 16f, C.fg, bold = true))
            addView(count, linLp(WRAP, WRAP).apply { marginStart = 8.dp })
            addView(View(context), linLp(0, 1, 1f))
            addView(context.row {
                setPadding(10.dp, 0, 10.dp, 0)
                addView(modeIcon, linLp(18.dp, 18.dp).apply { marginEnd = 4.dp })
                addView(modeLabel)
                tapShade({ player.setMode(when (player.mode) { "loop" -> "one"; "one" -> "shuffle"; else -> "loop" }) })
            }, linLp(WRAP, 40.dp))
            addView(context.icon(Ico.trash, 20, C.muted, 10).apply { pressable(0.85f) { player.clear(); sheet?.dismiss() } })
        }, LayoutParams(MATCH, 50.dp))
        addView(act.divider())
        list.layoutManager = LinearLayoutManager(act)
        list.itemAnimator = null
        list.adapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = songs.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(row())
            override fun onBindViewHolder(h: Holder, i: Int) = bindRow(h.itemView as LinearLayout, i)
        }
        addView(list, LayoutParams(MATCH, 0, 1f))
    }

    private fun row(): LinearLayout = act.row {
        setPadding(16.dp, 0, 0, 0)
        addView(FrameLayout(context), linLp(0, 16.dp).apply { marginEnd = 0 })
        addView(context.text("", 14f, C.fg, lines = 1), linLp(0, WRAP, 1f))
        addView(context.icon(Ico.close, 18, C.faint, 12))
        layoutParams = RecyclerView.LayoutParams(MATCH, 50.dp)
    }

    private fun bindRow(r: LinearLayout, i: Int) {
        val s = songs[i]
        val now = i == player.index
        val barsHost = r.getChildAt(0) as FrameLayout
        barsHost.removeAllViews()
        (barsHost.layoutParams as LinearLayout.LayoutParams).apply { width = if (now) 16.dp else 0; marginEnd = if (now) 8.dp else 0 }
        if (now) barsHost.addView(PlayingBars(act, C.accent, 16), FrameLayout.LayoutParams(16.dp, 16.dp))
        val t = android.text.SpannableStringBuilder(s.name)
        val st = t.length
        t.append("  ${s.artistText}")
        t.setSpan(android.text.style.AbsoluteSizeSpan(12, true), st, t.length, 0)
        t.setSpan(android.text.style.ForegroundColorSpan(if (now) C.accent else C.muted), st, t.length, 0)
        val name = r.getChildAt(1) as TextView
        name.text = t
        name.setTextColor(if (now) C.accent else C.fg)
        r.setOnClickListener { player.jump(i) }
        r.getChildAt(2).setOnClickListener { player.remove(i) }
    }

    private val listener: () -> Unit = { update() }

    fun attach(s: Sheet) {
        sheet = s
        player.listeners += listener
        update()
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset((player.index - 3).coerceAtLeast(0), 0)
    }

    fun detach() { player.listeners -= listener }

    @SuppressLint("NotifyDataSetChanged")
    private fun update() {
        if (player.queueVersion != qv) {
            qv = player.queueVersion
            songs = player.queue.map { Song.fromMap(it) }
        }
        count.text = "${songs.size}"
        modeIcon.setImageDrawable(when (player.mode) { "one" -> Ico.repeatOne; "shuffle" -> Ico.shuffle; else -> Ico.repeat }.copy(C.fg))
        modeLabel.text = when (player.mode) { "one" -> L("Repeat one", "单曲循环"); "shuffle" -> L("Shuffle", "随机播放"); else -> L("Repeat all", "列表循环") }
        list.adapter?.notifyDataSetChanged()
    }
}

/** The quality levels as rows with a tick. A change reloads the playing song at the same spot. */
fun MainActivity.qualityRows(onPicked: (() -> Unit)? = null): LinearLayout = col {
    val rowsBox = this
    fun fill() {
        rowsBox.removeAllViews()
        for ((value, label, detail) in NowPlaying.qualities) rowsBox.addView(context.row {
            setPadding(16.dp, 0, 16.dp, 0)
            addView(context.text(label, 14f, C.fg))
            addView(context.text(detail, 12f, C.muted), linLp(0, WRAP, 1f).apply { marginStart = 8.dp })
            if (player.quality == value) addView(ImageView(context).apply { setImageDrawable(Ico.check.copy(C.fg)) }, linLp(18.dp, 18.dp))
            tapShade({ player.setQuality(value); fill(); onPicked?.invoke() })
        }, linLp(MATCH, 44.dp))
        val lvl = player.gotLevel
        if (lvl != null && lvl != player.quality) rowsBox.addView(context.text(L("This song plays in ${NowPlaying.qualityName(lvl)}: it has nothing higher for this account.",
            "这首歌以「${NowPlaying.qualityName(lvl)}」播放：这个账号没有更高的音质。"), 11f, C.faint).apply {
            setPadding(16.dp, 2.dp, 16.dp, 4.dp)
        }, linLp())
    }
    fill()
}

fun MainActivity.qualitySheet() {
    lateinit var sheet: Sheet
    val body = col {
        addView(text(L("Sound quality", "音质"), 16f, C.fg, bold = true).apply { setPadding(16.dp, 16.dp, 16.dp, 6.dp) })
        addView(qualityRows { sheet.dismiss() })
        addView(View(context), linLp(MATCH, 8.dp))
    }
    sheet = Sheet(this, body)
    sheet.show()
}
