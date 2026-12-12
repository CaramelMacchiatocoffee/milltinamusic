package com.blatant.music

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/** One clock for every [PlayingBars]: they move while the player plays, frozen when paused. */
object BarsClock {
    private var base = 0L
    private var runFrom = 0L
    private var running = false

    val seconds: Double
        get() {
            val ms = base + if (running) android.os.SystemClock.uptimeMillis() - runFrom else 0L
            return ms / 1000.0
        }

    fun sync() {
        val run = player.playing && !player.buffering
        if (run == running) return
        val now = android.os.SystemClock.uptimeMillis()
        if (run) runFrom = now else base += now - runFrom
        running = run
    }
}

/**
 * The playing song's mark: four square bars that bounce while it plays. The frame loop is
 * started by the player's events, attach and visibility changes, not by drawing: a draw that
 * fell on a pause, a buffering spell or a hidden moment used to end the loop for good.
 */
class PlayingBars(ctx: Context, private val color: Int, sizeDp: Int = 14) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = this@PlayingBars.color }
    private val f1 = floatArrayOf(1.7f, 2.3f, 1.9f, 2.6f)
    private val f2 = floatArrayOf(3.1f, 2.9f, 3.7f, 3.3f)
    private val ph = floatArrayOf(0f, 1.9f, 3.7f, 5.2f)
    private var looping = false
    private val frame = object : Runnable {
        override fun run() {
            looping = false
            if (!shouldRun()) return
            invalidate()
            looping = true
            postOnAnimationDelayed(this, 16)
        }
    }
    private val onPlayer: () -> Unit = { BarsClock.sync(); kick() }

    init { layoutParams = ViewGroup.LayoutParams(sizeDp.dp, sizeDp.dp) }

    private fun shouldRun() = isAttachedToWindow && windowVisibility == VISIBLE && isShown && player.playing && !player.buffering

    private fun kick() {
        if (!looping && shouldRun()) { looping = true; postOnAnimation(frame) }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        player.listeners += onPlayer
        kick()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        kick()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        kick()
    }

    override fun onDraw(canvas: Canvas) {
        BarsClock.sync()
        val t = BarsClock.seconds * 2 * PI
        val s = width.toFloat()
        val w = s * 0.15f; val gap = s * 0.09f
        val x0 = (s - 4 * w - 3 * gap) / 2
        val bottom = s * 0.9f; val top = s * 0.1f
        for (i in 0 until 4) {
            val v = 0.5 + 0.3 * sin(t * f1[i] + ph[i]) + 0.2 * sin(t * f2[i] + ph[i] * 1.7)
            val h = (bottom - top) * (0.22f + 0.78f * v.toFloat().coerceIn(0f, 1f))
            val x = x0 + i * (w + gap)
            canvas.drawRect(x, bottom - h, x + w, bottom, p)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        looping = false
        player.listeners -= onPlayer
        super.onDetachedFromWindow()
    }
}

/**
 * The playing row of a song list as one grey block that springs to the new row when the song
 * changes (cubic-bezier(0.34, 1.36, 0.64, 1), 600 ms) and squashes on the way (1.12 along,
 * 0.84 across, then 0.97 / 1.05, 650 ms); only the last four rows of a long move overshoot.
 * Inside it a fill grows with the song's progress. A faint block follows a held row.
 * Unavailable songs' dark red rows are painted here too, under the blocks.
 */
class SongBlock(private val rv: RecyclerView, private val firstPos: () -> Int, private val songs: () -> List<Song>) : RecyclerView.ItemDecoration() {
    private val spring = PathInterpolator(0.34f, 1.36f, 0.64f, 1f)
    private val glide = PathInterpolator(0.34f, 1f, 0.64f, 1f)
    private val paint = Paint()
    private val clip = android.graphics.Path()
    private val rowH = 56.dp.toFloat()

    private var from = 0f; private var to = 0f; private var slide = 1f
    private var followFrom = 0f; private var followTo = 0f; private var follow = 1f
    private var along = 1f; private var across = 1f
    private var shown = 0f; private var held = 0f
    private var row: Int? = null
    private var pressed: Int? = null
    private var tapped: Int? = null
    private var fillFrom = 0f; private var fillJump = 1f; private var fillDrawn = 0f
    private val anims = HashMap<String, ValueAnimator>()
    private var lastQueue = -1
    private var lastIndex = -2
    private val fillTick = Runnable { tickFill() }

    private fun anim(key: String, ms: Long, from: Float, to: Float, interp: android.animation.TimeInterpolator? = null, set: (Float) -> Unit) {
        anims[key]?.cancel()
        anims[key] = ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            if (interp != null) interpolator = interp
            addUpdateListener { set(it.animatedValue as Float); rv.invalidate() }
            start()
        }
    }

    private fun travel(f: Float, t: Float, k: Float): Float {
        val d = t - f
        val springy = d.coerceIn(-4f, 4f)
        return t - (d - springy) * (1 - glide.getInterpolation(k)) - springy * (1 - spring.getInterpolation(k))
    }

    private val y get() = travel(from, to, slide)
    private val followY get() = travel(followFrom, followTo, follow)

    private val fillTarget: Float
        get() {
            val d = player.duration()
            return if (d > 0 && player.current != null) (player.position().toFloat() / d).coerceIn(0f, 1f) else 0f
        }

    /** The playing song's row: the tapped one, else the player's index when this list is the queue, else the first with its id. */
    private fun find(): Int? {
        val id = player.current?.let { Player.idOf(it) } ?: run { tapped = null; return null }
        val s = songs()
        val t = tapped
        tapped = null
        fun at(i: Int?) = i != null && i >= 0 && i < s.size && s[i].id == id
        if (at(t)) return t
        if (at(player.index)) return player.index
        if (at(row)) return row
        val i = s.indexOfFirst { it.id == id }
        return if (i < 0) null else i
    }

    /** The list changed (filtered, reloaded): the block goes straight to its row. */
    fun reset() {
        moveTo(find(), false)
        fillDrawn = fillTarget
        rv.invalidate()
    }

    fun onPlayer() {
        if (player.queueVersion != lastQueue || player.index != lastIndex) {
            lastQueue = player.queueVersion
            lastIndex = player.index
            moveTo(find(), true)
        }
        // More than 1.5 s off what is drawn: a seek or another song, so the fill eases there.
        val d = player.duration()
        if (d > 0 && kotlin.math.abs(fillTarget - fillDrawn) > 1500f / d) {
            fillFrom = fillDrawn
            anim("fill", 420, 0f, 1f) { fillJump = it }
        }
        scheduleFill()
        rv.invalidate()
    }

    fun tap(i: Int) { tapped = i }

    fun press(i: Int?) {
        if (i == pressed) return
        pressed = i
        if (i != null) {
            followTowards(i)
            anim("held", 250, held, 1f) { held = it }
        } else {
            row?.let { followTowards(it) }
            anim("held", 250, held, 0f) { held = it }
        }
    }

    private fun moveTo(i: Int?, animate: Boolean) {
        if (i == row && (shown > 0f || i == null)) return
        row = i
        if (i == null) {
            if (animate) anim("shown", 220, shown, 0f) { shown = it } else shown = 0f
            return
        }
        val t = i.toFloat()
        if (!animate) {
            anims.values.forEach { it.cancel() }
            from = t; to = t; followFrom = t; followTo = t
            slide = 1f; follow = 1f; along = 1f; across = 1f; shown = 1f; fillJump = 1f
            return
        }
        from = if (shown == 0f) t else y
        to = t
        anim("slide", 600, 0f, 1f) { slide = it }
        anim("squish", 650, 0f, 1f) { p ->
            fun seg(a: Float, b: Float) = ease(((p - a) / (b - a)).coerceIn(0f, 1f))
            when {
                p < 0.3f -> { val k = seg(0f, 0.3f); along = 1f + 0.12f * k; across = 1f - 0.16f * k }
                p < 0.65f -> { val k = seg(0.3f, 0.65f); along = 1.12f - 0.15f * k; across = 0.84f + 0.21f * k }
                else -> { val k = seg(0.65f, 1f); along = 0.97f + 0.03f * k; across = 1.05f - 0.05f * k }
            }
        }
        anim("shown", 220, shown, 1f) { shown = it }
        if (pressed == null) followTowards(i)
    }

    private val squishEase = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    private fun ease(k: Float) = squishEase.getInterpolation(k)

    private fun followTowards(i: Int) {
        val t = i.toFloat()
        if (t == followTo) return
        var f = followY
        if (held == 0f) f = f.coerceIn(t - 3, t + 3)
        followFrom = f; followTo = t
        anim("follow", 500, 0f, 1f, spring) { follow = it }
    }

    /** Redrawn as often as the fill moves half a pixel, between 16 and 250 ms; never every frame for nothing. */
    private fun scheduleFill() {
        rv.removeCallbacks(fillTick)
        val d = player.duration()
        if (!player.playing || player.buffering || row == null || d <= 0) return
        val px = rv.width.coerceAtLeast(1)
        rv.postDelayed(fillTick, (d / (2.0 * px)).toLong().coerceIn(16, 250))
    }

    private fun tickFill() {
        if (!rv.isAttachedToWindow) return
        rv.invalidate()
        scheduleFill()
    }

    fun detach() {
        rv.removeCallbacks(fillTick)
        anims.values.forEach { it.cancel() }
    }

    /** The page is out of sight (another page over it, screen off): no redraws meanwhile. */
    fun pause() { rv.removeCallbacks(fillTick) }

    /** Back in sight: the fill stands where the song is now and moves on from there. */
    fun resume() {
        anims.remove("fill")?.cancel()
        fillJump = 1f
        fillDrawn = fillTarget
        scheduleFill()
        rv.invalidate()
    }

    /** Top of song row [i] on screen, from a laid-out song row (all are 56 dp). */
    private fun topOf(i: Int): Float? {
        val first = firstPos()
        for (c in 0 until rv.childCount) {
            val v = rv.getChildAt(c)
            val p = rv.getChildAdapterPosition(v) - first
            if (p < 0 || p >= songs().size) continue
            return v.top + v.translationY + (i - p) * rowH
        }
        return null
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val s = songs()
        val first = firstPos()
        val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val w = parent.width.toFloat()
        // unavailable rows
        paint.color = C.unavailable
        paint.isAntiAlias = false
        for (ci in 0 until parent.childCount) {
            val v = parent.getChildAt(ci)
            val p = parent.getChildAdapterPosition(v) - first
            if (p in s.indices && s[p].unavailable) c.drawRect(0f, v.top + v.translationY, w, v.top + v.translationY + rowH, paint)
        }
        if (held == 0f && shown == 0f) return
        val fg = C.fg
        fun block(at: Float, al: Float, ac: Float, color: Int, fill: Float = 0f, fillColor: Int = 0) {
            val base = topOf(0) ?: return
            val mid = base + (at + 0.5f) * rowH
            val half = rowH * al / 2
            if (mid + half < 0 || mid - half > parent.height) return
            val inset = (1 - ac) * rowH / 2
            paint.color = color
            // square by default (hard edges, no seams); rounded with Settings > Corner radius
            val r = Look.r(w - 2 * inset, 2 * half)
            paint.isAntiAlias = r > 0f
            if (r > 0f) c.drawRoundRect(inset, mid - half, w - inset, mid + half, r, r, paint)
            else c.drawRect(inset, mid - half, w - inset, mid + half, paint)
            if (fill <= 0f) return
            val fw = (w - 2 * inset) * fill
            paint.color = fillColor
            c.save()
            if (r > 0f) { clip.reset(); clip.addRoundRect(inset, mid - half, w - inset, mid + half, r, r, android.graphics.Path.Direction.CW); c.clipPath(clip) }
            if (rtl) c.drawRect(w - inset - fw, mid - half, w - inset, mid + half, paint)
            else c.drawRect(inset, mid - half, inset + fw, mid + half, paint)
            c.restore()
        }
        if (held > 0f) block(followY, 1f, 1f, C.alpha(fg, 0.06f * held))
        if (shown > 0f) {
            val t = fillTarget
            val f = if (fillJump >= 1f) t else fillFrom + (t - fillFrom) * (1 - (1 - fillJump) * (1 - fillJump) * (1 - fillJump))
            fillDrawn = f
            block(y, along, across, C.alpha(fg, 0.1f * shown), f, C.alpha(fg, 0.09f * shown))
        }
    }
}

/** A song row: cover (or track number), name with alias, VIP mark, artists and album, a menu. */
@SuppressLint("ViewConstructor")
class SongRow(private val act: MainActivity, private val numbered: Boolean) : LinearLayout(act) {
    private val cover = CoverView(act, 42)
    private val num = act.text("", 13f, C.muted)
    private val bars = PlayingBars(act, C.fg)
    private val name = act.text("", 14f, C.fg, lines = 1)
    private val vip = act.text("VIP", 9f, C.accent).apply { setPadding(3.dp, 0, 3.dp, 0); background = box(0, C.accent, 1) }
    private val sub = act.text("", 12f, C.muted, lines = 1)
    private val more = act.icon(Ico.more, 20, C.muted, 10)
    var song: Song? = null
        private set
    private var index = -1
    private var block: SongBlock? = null
    private var inPlaylist: Long? = null
    private var onRemoved: (() -> Unit)? = null
    private var onTap: (() -> Unit)? = null
    private var now = false
    private var dirty = true

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(14.dp, 0, 0, 0)
        if (numbered) addView(num, LayoutParams(28.dp, WRAP)) else addView(cover, LayoutParams(42.dp, 42.dp))
        addView(act.col {
            gravity = Gravity.CENTER_VERTICAL
            addView(act.row {
                addView(bars, LayoutParams(14.dp, 14.dp).apply { marginEnd = 4.dp })
                addView(name, LayoutParams(0, WRAP, 1f))
            }, LayoutParams(MATCH, WRAP))
            addView(act.row {
                addView(vip, LayoutParams(WRAP, WRAP).apply { marginEnd = 4.dp })
                addView(sub, LayoutParams(0, WRAP, 1f))
            }, LayoutParams(MATCH, WRAP).apply { topMargin = 3.dp })
        }, LayoutParams(0, MATCH, 1f).apply { marginStart = 10.dp })
        addView(more)
        layoutParams = ViewGroup.LayoutParams(MATCH, 56.dp)
        more.pressable(0.85f) { song?.let { act.songMenu(it, inPlaylist, onRemoved) } }
        setOnClickListener { block?.tap(index); onTap?.invoke() }
        setOnLongClickListener { song?.let { act.songMenu(it, inPlaylist, onRemoved) }; true }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = block
        if (b == null) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> setBackgroundColor(C.alpha(C.fg, 0.06f))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> postDelayed({ refreshBg() }, 60)
            }
        } else when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> b.press(index)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> b.press(null)
        }
        return super.onTouchEvent(e)
    }

    fun bind(s: Song, i: Int, block: SongBlock?, inPlaylist: Long? = null, onRemoved: (() -> Unit)? = null, tap: () -> Unit) {
        song = s; index = i; this.block = block; this.inPlaylist = inPlaylist; this.onRemoved = onRemoved; onTap = tap
        if (numbered) num.text = "${i + 1}" else cover.set(s.cover)
        vip.visibility = if (s.vip) VISIBLE else GONE
        sub.text = listOf(s.artistText, s.album).filter { it.isNotEmpty() }.joinToString(" · ")
        dirty = true
        update()
    }

    private val off get() = song?.unavailable == true

    private fun refreshBg() {
        // In a list with a block the block is the playing mark; on its own the row turns grey.
        val bgc = when {
            block != null -> 0
            off && now -> C.unavailable
            off -> C.unavailable
            now -> C.alpha(C.fg, 0.1f)
            else -> 0
        }
        setBackgroundColor(bgc)
    }

    /** Playing or not: the bars, the weight. Cheap; called on every player change. */
    fun update() {
        val s = song ?: return
        val n = player.current?.let { Player.idOf(it) } == s.id
        val fg = if (off) 0xE6FFFFFF.toInt() else C.fg
        val muted = if (off) 0xA6FFFFFF.toInt() else C.muted
        if (n != now || dirty) {
            now = n
            dirty = false
            val t = SpannableStringBuilder(s.name)
            s.alias?.let { a -> val st = t.length; t.append(" ($a)"); t.setSpan(ForegroundColorSpan(muted), st, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            name.text = t
            name.weight(if (n) 600 else 400)
            bars.visibility = if (n) VISIBLE else GONE
            bars.invalidate()
        }
        name.setTextColor(fg)
        sub.setTextColor(muted)
        num.setTextColor(muted)
        more.ico(Ico.more, muted)
        vip.setTextColor(if (off) muted else C.accent)
        vip.background = box(0, if (off) muted else C.accent, 1)
        refreshBg()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        player.listeners += listener
        update()
    }

    override fun onDetachedFromWindow() {
        player.listeners -= listener
        super.onDetachedFromWindow()
    }

    private val listener: () -> Unit = { update() }
}

/** Song rows of a list, played as the queue from the tapped one. */
class SongItem(private val act: MainActivity, val song: Song, private val index: Int, private val block: SongBlock?, private val numbered: Boolean,
               private val inPlaylist: Long? = null, private val onRemoved: (() -> Unit)? = null, private val tap: () -> Unit) : Item(if (numbered) 101 else 100) {
    override fun create(parent: ViewGroup): View = SongRow(act, numbered)
    override fun bind(v: View, pos: Int) = (v as SongRow).bind(song, index, block, inPlaylist, onRemoved, tap)
}

/** A playlist as a square with its name under it, for the home page's rows. */
fun MainActivity.playlistCard(p: Playlist, size: Int = 108): View = col {
    val cover = CoverView(context, size)
    cover.set(p.cover)
    addView(cover, linLp(size.dp, size.dp))
    addView(text(p.name, 12f, C.fg, lines = 2).apply { setLineSpacing(0f, 1.15f) }, linLp(size.dp, WRAP).apply { topMargin = 5.dp })
    layoutParams = ViewGroup.LayoutParams(size.dp, WRAP)
    pressable(0.96f) { openPlaylist(p, cover) }
}

/**
 * A playlist row: cover, name, "N songs · creator". [card]: on the surface grey instead of the page;
 * the rows of a list touch, so together they read as one block ([first] / [last] round its ends).
 */
fun MainActivity.playlistRow(p: Playlist, card: Boolean = false, first: Boolean = true, last: Boolean = true): View = row {
    setPadding(if (card) 10.dp else 14.dp, 0, if (card) 10.dp else 14.dp, 0)
    if (card) background = GroupBg(C.surface, first, last)
    val cover = CoverView(context, 46)
    cover.set(p.cover)
    addView(cover, linLp(46.dp, 46.dp))
    addView(col {
        addView(text(p.name, 14f, C.fg, lines = 1), linLp())
        addView(text(listOfNotNull(if (p.count > 0) L("${p.count} songs", "${p.count}首") else null, p.creator).joinToString(" · "), 12f, C.muted, lines = 1), linLp().apply { topMargin = 3.dp })
    }, linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
    layoutParams = ViewGroup.LayoutParams(MATCH, if (card) 62.dp else 60.dp)
    tapShade({ openPlaylist(p, cover) })
}

/** Your own and saved playlists sit on one grey block, rows touching; search results stay plain rows. */
class PlaylistItem(private val act: MainActivity, private val p: Playlist, private val card: Boolean = false,
                   private val first: Boolean = true, private val last: Boolean = true) : Item(if (card) 111 else 110) {
    override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, if (card) 64.dp else 60.dp)
        if (card) setPadding(14.dp, 0, 14.dp, 0)
    }
    override fun bind(v: View, pos: Int) {
        val f = v as FrameLayout
        f.removeAllViews()
        f.addView(act.playlistRow(p, card, first, last), FrameLayout.LayoutParams(MATCH, MATCH))
    }
}

/** A list of playlists as one block (see [PlaylistItem]). */
fun MainActivity.playlistBlock(lists: List<Playlist>): List<Item> =
    lists.mapIndexed { i, p -> PlaylistItem(this, p, card = true, first = i == 0, last = i == lists.size - 1) }

/** A row shaped like [playlistRow]: cover, name, a muted line; [tap] gets the cover for the page opening. */
fun MainActivity.coverRow(cover: String?, title: String, sub: String, card: Boolean, first: Boolean, last: Boolean, tap: (View) -> Unit): View = row {
    setPadding(if (card) 10.dp else 14.dp, 0, if (card) 10.dp else 14.dp, 0)
    if (card) background = GroupBg(C.surface, first, last)
    val c = CoverView(context, 46)
    c.set(cover)
    addView(c, linLp(46.dp, 46.dp))
    addView(col {
        addView(text(title, 14f, C.fg, lines = 1), linLp())
        if (sub.isNotEmpty()) addView(text(sub, 12f, C.muted, lines = 1), linLp().apply { topMargin = 3.dp })
    }, linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
    layoutParams = ViewGroup.LayoutParams(MATCH, if (card) 62.dp else 60.dp)
    tapShade({ tap(c) })
}

/** An album row: "artist · year · N songs"; opens the album. */
class AlbumItem(private val act: MainActivity, private val a: Album, private val card: Boolean = false,
                private val first: Boolean = true, private val last: Boolean = true) : Item(if (card) 113 else 112) {
    override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, if (card) 64.dp else 60.dp)
        if (card) setPadding(14.dp, 0, 14.dp, 0)
    }
    override fun bind(v: View, pos: Int) {
        val f = v as FrameLayout
        f.removeAllViews()
        val sub = listOfNotNull(a.artist, a.year, if (a.count > 0) L("${a.count} songs", "${a.count}首") else null).joinToString(" · ")
        f.addView(act.coverRow(a.cover, a.name, sub, card, first, last) { act.openAlbum(a, it) }, FrameLayout.LayoutParams(MATCH, MATCH))
    }
}

/** An artist row: alias, album and song counts; opens the artist. */
class ArtistItem(private val act: MainActivity, private val a: ArtistCard, private val card: Boolean = false,
                 private val first: Boolean = true, private val last: Boolean = true) : Item(if (card) 115 else 114) {
    override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, if (card) 64.dp else 60.dp)
        if (card) setPadding(14.dp, 0, 14.dp, 0)
    }
    override fun bind(v: View, pos: Int) {
        val f = v as FrameLayout
        f.removeAllViews()
        val sub = listOfNotNull(
            a.alias,
            if (a.albums > 0) L("${a.albums} albums", "${a.albums}张专辑") else null,
            if (a.songs > 0) L("${a.songs} songs", "${a.songs}首") else null,
        ).joinToString(" · ")
        f.addView(act.coverRow(a.pic, a.name, sub, card, first, last) { act.openArtist(a, it) }, FrameLayout.LayoutParams(MATCH, MATCH))
    }
}

fun MainActivity.albumBlock(l: List<Album>): List<Item> =
    l.mapIndexed { i, a -> AlbumItem(this, a, card = true, first = i == 0, last = i == l.size - 1) }

fun MainActivity.artistBlock(l: List<ArtistCard>): List<Item> =
    l.mapIndexed { i, a -> ArtistItem(this, a, card = true, first = i == 0, last = i == l.size - 1) }

// MARK: song actions

fun MainActivity.songMenu(song: Song, inPlaylist: Long? = null, onRemoved: (() -> Unit)? = null) {
    val items = ArrayList<Option>()
    items += Option(L("Play next", "下一首播放"), Ico.playNext) { player.playNext(song.toMap()); toast(L("Plays next", "将在下一首播放")) }
    items += Option(L("Add to queue", "加入播放列表"), Ico.queue) { player.add(song.toMap()); toast(L("Added to the queue", "已加入播放列表")) }
    if (Account.loggedIn) {
        val on = Account.liked.contains(song.id)
        items += Option(if (on) L("Remove from liked", "取消喜欢") else L("Like", "喜欢"), if (on) Ico.heart else Ico.heartLine) { Account.toggleLike(song) { toast(it) } }
        items += Option(L("Add to playlist", "收藏到歌单"), Ico.listAdd) { addToPlaylist(listOf(song)) }
    }
    if (inPlaylist != null) items += Option(L("Remove from this playlist", "从歌单中删除"), Ico.listRemove) {
        MusicApp.scope.launch {
            try {
                Api.tracks(inPlaylist, listOf(song.id), add = false)
                onRemoved?.invoke()
                Account.refreshPlaylists()
                toast(L("Removed", "已删除"))
            } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
        }
    }
    items += Option(L("Similar songs", "相似歌曲"), Ico.sparkle) { openList({ Api.similar(song) }, "similar:${song.id}") }
    items += Option(L("Comments", "评论"), Ico.bubble) { openComments(song) }
    items += Option(L("Share", "分享"), Ico.share) { shareText("${song.name} - ${song.artistText} https://music.163.com/song?id=${song.id}") }
    if (song.albumId != 0L) items += Option(L("Album: ${song.album}", "专辑：${song.album}"), Ico.album) { openList({ Api.album(song.albumId) }, "album:${song.albumId}") }
    for (a in song.artists) if (a.id != 0L) items += Option(L("Artist: ${a.name}", "歌手：${a.name}"), Ico.person) { openList({ Api.artist(a.id) }, "artist:${a.id}") }
    options(song.name, items)
}

/** Picks one of the user's own playlists (or a new one) and adds [songs] to it. */
fun MainActivity.addToPlaylist(songs: List<Song>) {
    val me = Account.me?.id
    val own = Account.playlists.filter { it.creatorId == me && !it.liked }
    lateinit var sheet: Sheet
    fun add(id: Long) {
        MusicApp.scope.launch {
            try {
                Api.tracks(id, songs.map { it.id }, add = true)
                Account.refreshPlaylists()
                toast(L("Added", "已收藏"))
            } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
        }
    }
    val list = col {
        addView(text(L("Add to playlist", "收藏到歌单"), 15f, C.fg, bold = true).apply { setPadding(16.dp, 14.dp, 16.dp, 6.dp) }, linLp())
        addView(row {
            setPadding(14.dp, 0, 14.dp, 0)
            addView(frame { background = box(C.surface); addView(ImageView(context).apply { setImageDrawable(Ico.add.copy(C.muted)) }, frameLp(24.dp, 24.dp, Gravity.CENTER)) }, linLp(42.dp, 42.dp))
            addView(text(L("New playlist", "新建歌单"), 14f), linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
            tapShade({
                sheet.dismiss()
                askText(L("New playlist", "新建歌单"), L("Name", "歌单名")) { name ->
                    if (name.isBlank()) return@askText
                    MusicApp.scope.launch {
                        try { add(Api.createList(name.trim())) } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
                    }
                }
            })
        }, linLp(MATCH, 56.dp))
        for (l in own) addView(row {
            setPadding(14.dp, 0, 16.dp, 0)
            val c = CoverView(context, 42); c.set(l.cover)
            addView(c, linLp(42.dp, 42.dp))
            addView(text(l.name, 14f, lines = 1), linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
            addView(text("${l.count}", 12f, C.muted))
            tapShade({ sheet.dismiss(); add(l.id) })
        }, linLp(MATCH, 56.dp))
    }
    sheet = Sheet(this, android.widget.ScrollView(this).apply { addView(list) })
    sheet.show()
}

@Suppress("unused") private val keepRect = Rect::class
@Suppress("unused") private val keepTv = TextView::class
