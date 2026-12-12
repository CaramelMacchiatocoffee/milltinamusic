package com.blatant.music

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs

/**
 * A compact pill of joined cells, centred with room on both sides (millpin's bar): a block
 * sits under one cell, slides over with an overshoot and a squash (mccheat.info .ml-tabs),
 * swells a little while pressed and follows a finger dragged along the pill.
 */
@SuppressLint("ViewConstructor")
abstract class PillBar(ctx: Context, val n: Int, val cellW: Int, val cellH: Int, val pad: Int) : FrameLayout(ctx) {
    protected val cells = ArrayList<ImageView>()
    private val row = LinearLayout(ctx)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    protected var rest = 0
    private var blockX = -1f
    private var sx = 1f
    private var sy = 1f
    private var grow = 0f
    private var slide: ValueAnimator? = null
    private var squish: ValueAnimator? = null
    private var growAnim: SpringAnimation? = null
    private var downX = 0f
    private var moved = false
    protected var pressedCell = -1

    open val blockColor: Int get() = C.alpha(C.fg, 0.1f)

    /** The sliding block; without it (the player's buttons) the pressed icon squeezes instead. */
    open val block = true
    private var squeezed = -1

    private fun squeeze(i: Int) {
        if (block || i == squeezed) return
        if (squeezed >= 0) release(squeezed)
        squeezed = i
        if (i >= 0) cells[i].animate().scaleX(0.82f).scaleY(0.82f).setDuration(90).setInterpolator(null).start()
    }

    private fun release(i: Int) {
        cells[i].animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
    }

    init {
        setWillNotDraw(false)
        lookClip()
        row.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until n) {
            val cell = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE }
            row.addView(cell, LinearLayout.LayoutParams(cellW, cellH))
            cells += cell
        }
        addView(row, LayoutParams(WRAP, WRAP, Gravity.CENTER))
    }

    val pillW get() = cellW * n + pad * 2
    val pillH get() = cellH + pad * 2

    private val rtl get() = layoutDirection == LAYOUT_DIRECTION_RTL

    protected fun cellCenter(i: Int): Float {
        val idx = if (rtl) n - 1 - i else i
        return pad + cellW * idx + cellW / 2f
    }

    private fun indexAt(x: Float): Int {
        val idx = ((x - pad) / cellW).toInt().coerceIn(0, n - 1)
        return if (rtl) n - 1 - idx else idx
    }

    /** Where the block lives when nothing is pressed. */
    fun rest(i: Int, animate: Boolean = true) {
        val was = rest
        rest = i
        if (width == 0 || blockX < 0 || !animate) { blockX = cellCenter(i); invalidate(); return }
        if (was != i) moveBlock(cellCenter(i), true)
    }

    protected fun moveBlock(to: Float, squishIt: Boolean) {
        slide?.cancel()
        val from = blockX
        slide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            interpolator = PathInterpolator(0.34f, 1.36f, 0.64f, 1f)
            addUpdateListener { blockX = from + (to - from) * (it.animatedValue as Float); invalidate() }
            start()
        }
        if (!squishIt) return
        squish?.cancel()
        squish = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650
            val ease = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val p = it.animatedValue as Float
                fun seg(a: Float, b: Float) = ease.getInterpolation(((p - a) / (b - a)).coerceIn(0f, 1f))
                when {
                    p < 0.25f -> { val k = seg(0f, 0.25f); sx = 1f + 0.12f * k; sy = 1f - 0.16f * k }
                    p < 0.6f -> { val k = seg(0.25f, 0.6f); sx = 1.12f - 0.15f * k; sy = 0.84f + 0.21f * k }
                    else -> { val k = seg(0.6f, 1f); sx = 0.97f + 0.03f * k; sy = 1.05f - 0.05f * k }
                }
                invalidate()
            }
            start()
        }
    }

    private fun growTo(v: Float) {
        growAnim?.cancel()
        growAnim = SpringAnimation(FloatValueHolder(grow)).setSpring(SpringForce(v).setStiffness(600f).setDampingRatio(0.6f)).apply {
            addUpdateListener { _, value, _ -> grow = value; invalidate() }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        blockX = cellCenter(rest)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!block) { super.dispatchDraw(canvas); return }
        if (blockX < 0) blockX = cellCenter(rest)
        val bw = (cellW - 4.dp) * sx * (1f + 0.08f * grow)
        val bh = (cellH - 2.dp) * sy * (1f + 0.06f * grow)
        val cy = height / 2f
        fill.color = blockColor
        // the block sits inside the pill: its corners a little tighter than the pill's
        val r = (Look.r(bw, bh) - pad * 0.6f).coerceAtLeast(0f)
        canvas.drawRoundRect(blockX - bw / 2, cy - bh / 2, blockX + bw / 2, cy + bh / 2, r, r, fill)
        super.dispatchDraw(canvas)
    }

    // the cells are only pictures: the pill takes every touch on it
    override fun onInterceptTouchEvent(ev: MotionEvent?) = true

    /** A cell was let go on. [again]: it was the resting one, tapped without a drag. */
    abstract fun picked(i: Int, again: Boolean)

    /** Should the block stay on the picked cell (tabs) or go back to rest (buttons)? */
    open fun keeps(i: Int) = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; moved = false; growTo(1f)
                pressedCell = indexAt(e.x)
                squeeze(pressedCell)
                if (!keeps(pressedCell) || pressedCell != rest) moveBlock(cellCenter(pressedCell), true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) > 6.dp) moved = true
                if (moved) {
                    squeeze(indexAt(e.x))
                    slide?.cancel()
                    blockX = e.x.coerceIn(minOf(cellCenter(0), cellCenter(n - 1)), maxOf(cellCenter(0), cellCenter(n - 1)))
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                growTo(0f)
                squeeze(-1)
                val i = indexAt(if (moved) (if (block) blockX else e.x) else e.x)
                haptic()
                val again = i == rest && !moved
                pressedCell = -1
                if (keeps(i)) {
                    val was = rest
                    rest = i
                    moveBlock(cellCenter(i), was != i || moved)
                } else {
                    // a button: the block lands on it, then springs back to where it rests
                    moveBlock(cellCenter(i), moved)
                    postDelayed({ if (pressedCell < 0) moveBlock(cellCenter(rest), true) }, 260)
                }
                picked(i, again)
            }
            MotionEvent.ACTION_CANCEL -> { growTo(0f); squeeze(-1); pressedCell = -1; moveBlock(cellCenter(rest), false) }
        }
        return true
    }
}

/** The bottom tabs: 我的, Heartbeat, Liked, Settings, Roaming, 我的消息, and your avatar (profile). Icons only. */
@SuppressLint("ViewConstructor")
class TabBar(ctx: Context, private val onPick: (Int, Boolean) -> Unit) : PillBar(ctx, 7, 47.dp, 46.dp, 5.dp) {
    companion object {
        val H get() = 46.dp + 10.dp
        val GAP get() = 10.dp
        // listening first, then the account's three together: messages, settings, avatar
        const val MINE = 0
        const val HEARTBEAT = 1
        const val LIKED = 2
        const val ROAMING = 3
        const val MAIL = 4
        const val SETTINGS = 5
        const val ME = 6
    }

    private var avatarUrl: String? = null
    private var unread = 0
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f * resources.displayMetrics.scaledDensity; color = C.white; textAlign = Paint.Align.CENTER }

    /** Unread messages, comments, @ and notices: a small red count on the mail cell. */
    fun setUnread(n: Int) {
        if (n == unread) return
        unread = n
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (unread <= 0) return
        val label = if (unread > 99) "99+" else "$unread"
        val w = maxOf(14.dp.toFloat(), badgeText.measureText(label) + 6.dp)
        val cx = cellCenter(MAIL) + 9.dp
        val top = pad + 5.dp.toFloat()
        badge.color = C.accent
        val r = Look.r(w, 14.dp.toFloat())
        canvas.drawRoundRect(cx - w / 2, top, cx + w / 2, top + 14.dp, r, r, badge)
        val fm = badgeText.fontMetrics
        canvas.drawText(label, cx, top + 7.dp - (fm.ascent + fm.descent) / 2, badgeText)
    }

    /** The profile cell shows the account's picture (square), a person while signed out. */
    fun setAvatar(url: String?) {
        if (url == avatarUrl && cells[ME].drawable != null) return
        avatarUrl = url
        refresh()
    }

    /** By cell: 我的, Heartbeat, Liked, Roaming, 我的消息, Settings (the avatar is the last cell). */
    private val icons = listOf(Ico.library to Ico.libraryOn, Ico.heartbeat to Ico.heartbeatOn, Ico.heartLine to Ico.heart, Ico.radio to Ico.radioOn, Ico.mailLine to Ico.mail, Ico.settings to Ico.settingsOn)


    init {
        // a plain white pill with a shadow (millpin), no glass
        lookBg(C.raised)
        elevation = 8f.dpf
        refresh()
    }

    fun refresh() {
        val ink = C.fg
        for (i in icons.indices) cells[i].setImageDrawable((if (i == rest) icons[i].second else icons[i].first).copy(ink).apply { setBounds(0, 0, 24.dp, 24.dp) })
        val me = cells[ME]
        val url = avatarUrl
        if (url == null) {
            me.scaleType = ImageView.ScaleType.CENTER_INSIDE
            me.setPadding(0, 0, 0, 0)
            Img.load(me, null)
            me.setImageDrawable(Ico.person.copy(ink).apply { setBounds(0, 0, 24.dp, 24.dp) })
        } else {
            me.scaleType = ImageView.ScaleType.CENTER_CROP
            val px = (cellW - 26.dp) / 2; val py = (cellH - 26.dp) / 2
            me.setPadding(px, py, px, py)
            // the picture (not the whole cell) follows the corner radius
            if (me.outlineProvider !is AvatarOutline) { me.outlineProvider = AvatarOutline; me.clipToOutline = true }
            Img.load(me, sized(url, 100), 100, fade = false, keep = true)
        }
        invalidate()
    }

    fun select(i: Int) {
        rest(i)
        refresh()
    }

    override fun picked(i: Int, again: Boolean) {
        refresh()
        onPick(i, again)
    }
}

/** The padded area of an image cell, rounded like everything else. */
private object AvatarOutline : android.view.ViewOutlineProvider() {
    override fun getOutline(view: View, outline: android.graphics.Outline) {
        val l = view.paddingLeft; val t = view.paddingTop
        val r = view.width - view.paddingRight; val b = view.height - view.paddingBottom
        outline.setRoundRect(l, t, r, b, Look.r((r - l).toFloat(), (b - t).toFloat()))
    }
}

/**
 * The current song along the bottom, above the tabs: tap or swipe up for the full player,
 * drag sideways anywhere on it to move through the song (the fill follows the finger).
 */
@SuppressLint("ViewConstructor")
class MiniBar(private val act: MainActivity) : FrameLayout(act) {
    companion object { val H get() = 56.dp }

    private val cover = CoverView(act, 40)
    private val name = act.text("", 14f, C.fg, lines = 1)
    private val sub = act.text("", 12f, C.muted, lines = 1)
    private val play = act.icon(Ico.play, 28, C.fg, 10)
    private val queue = act.icon(Ico.queue, 24, C.fg, 12)
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = android.view.ViewConfiguration.get(act).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var shownId = -1L

    // sideways drag: where the fill was when it began, the finger's x then, where it is now
    private var scrubbing = false
    private var scrubFrom = 0f
    private var scrubX = 0f
    private var scrubAt = 0f
    // after a release the fill stays at the chosen spot until the player gets there
    private var heldAt = 0f
    private var heldUntil = 0L

    init {
        // plain white like the tabs under it
        lookBg(C.raised)
        lookClip()
        elevation = 8f.dpf
        setWillNotDraw(false)
        addView(act.row {
            setPadding(10.dp, 0, 4.dp, 0)
            addView(cover, linLp(40.dp, 40.dp))
            addView(act.col {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, linLp())
                addView(sub, linLp().apply { topMargin = 2.dp })
            }, linLp(0, MATCH, 1f).apply { marginStart = 10.dp; marginEnd = 4.dp })
            addView(play)
            addView(queue)
        }, FrameLayout.LayoutParams(MATCH, MATCH))
        play.pressable(0.85f) { player.toggle() }
        queue.pressable(0.85f) { act.showQueue() }
        isClickable = true
        setOnClickListener { act.openNowPlaying() }
        update()
    }

    private fun canScrub() = player.current != null && player.duration() > 0

    private fun sideways(e: MotionEvent): Boolean {
        val dx = abs(e.x - downX)
        return dx > slop && dx > abs(e.rawY - downY)
    }

    /** A sideways drag that starts on the cover, the text or a button becomes a scrub too. */
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.rawY }
            MotionEvent.ACTION_MOVE -> if (!scrubbing && canScrub() && sideways(e)) { startScrub(e); return true }
        }
        return scrubbing
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.rawY }
            MotionEvent.ACTION_MOVE -> {
                if (!scrubbing && canScrub() && sideways(e)) {
                    // the press that began as a tap is called off: no click on release
                    val c = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    super.onTouchEvent(c); c.recycle()
                    startScrub(e)
                }
                if (scrubbing) { moveScrub(e); return true }
            }
            MotionEvent.ACTION_UP -> {
                if (scrubbing) { endScrub(true); return true }
                if (downY - e.rawY > 40.dp) { act.openNowPlaying(); return true }
            }
            MotionEvent.ACTION_CANCEL -> if (scrubbing) { endScrub(false); return true }
        }
        return super.onTouchEvent(e)
    }

    private fun startScrub(e: MotionEvent) {
        scrubbing = true
        parent?.requestDisallowInterceptTouchEvent(true)
        scrubFrom = if (fillX >= 0f) fillX else fraction()
        scrubAt = scrubFrom
        scrubX = e.x
        performHapticFeedback(android.view.HapticFeedbackConstants.GESTURE_START)
        showScrubTime()
        kick()
    }

    private fun moveScrub(e: MotionEvent) {
        val dx = (e.x - scrubX) / width.coerceAtLeast(1)
        scrubAt = (scrubFrom + if (layoutDirection == LAYOUT_DIRECTION_RTL) -dx else dx).coerceIn(0f, 1f)
        showScrubTime()
        kick()
    }

    private fun endScrub(commit: Boolean) {
        scrubbing = false
        val d = player.duration()
        if (commit && d > 0) {
            heldAt = scrubAt
            heldUntil = android.os.SystemClock.uptimeMillis() + 1500
            player.seek((scrubAt * d).toLong())
            performHapticFeedback(android.view.HapticFeedbackConstants.GESTURE_END)
        }
        update()
    }

    /** Under the name while dragging: where the song will start, and its length. */
    private fun showScrubTime() {
        val d = player.duration()
        sub.text = "${Fmt.clock((scrubAt * d).toLong())} / ${Fmt.clock(d)}"
        sub.setTextColor(C.fg)
    }

    private val ink get() = C.fg

    fun update() {
        val s = player.current?.let { Song.fromMap(it) }
        if (s == null) return
        if (s.id != shownId) {
            shownId = s.id
            cover.set(s.cover)
            name.text = s.name
        }
        if (!scrubbing) {
            val err = player.error
            sub.text = err ?: s.artistText
            sub.setTextColor(if (err != null) C.accent else C.muted)
        }
        name.setTextColor(ink)
        play.ico(if (player.playing) Ico.pause else Ico.play, ink)
        queue.ico(Ico.queue, ink)
        kick()
    }

    // MARK: the fill

    /** Where the fill is drawn (-1 = not drawn yet) and how fast it is moving, in bar widths. */
    private var fillX = -1f
    private var fillV = 0f
    private var lastFrame = 0L
    private var settled = true
    private var looping = false

    private val frame = object : Runnable {
        override fun run() {
            looping = false
            if (!shouldRun()) return
            invalidate()
            looping = true
            postOnAnimation(this)
        }
    }

    private fun shouldRun() = isAttachedToWindow && windowVisibility == VISIBLE && isShown &&
        (player.playing || scrubbing || !settled)

    private fun kick() {
        if (!looping && shouldRun()) { looping = true; postOnAnimation(frame) }
        invalidate()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); kick() }
    override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); kick() }
    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); kick() }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        looping = false
        super.onDetachedFromWindow()
    }

    private fun fraction(): Float {
        val d = player.duration()
        return if (d > 0) (player.position().toFloat() / d).coerceIn(0f, 1f) else 0f
    }

    /**
     * Progress as the playing row of a list shows it: a fill (fg 9 %) from the start side over
     * the whole bar, under the cover and text, clipped to the bar's corners. Drawn every frame
     * while the song plays; the fill follows the song on a critically damped spring, so a seek,
     * a new song or a drag glides there and settles without a bounce.
     */
    override fun dispatchDraw(canvas: Canvas) {
        val now = android.os.SystemClock.uptimeMillis()
        val actual = fraction()
        val target = when {
            scrubbing -> scrubAt
            now < heldUntil && abs(actual - heldAt) > 0.004f -> heldAt
            else -> { heldUntil = 0L; actual }
        }
        val gap = now - lastFrame
        lastFrame = now
        if (fillX < 0f) { fillX = target; fillV = 0f }
        else {
            // after a pause in drawing the spring takes one ordinary frame, not the whole gap
            val dt = if (gap > 200) 0.016f else (gap / 1000f).coerceIn(0f, 0.034f)
            val w = if (scrubbing) 34f else 15f
            val e = fillX - target
            val c = fillV + w * e
            val ex = kotlin.math.exp(-w * dt)
            fillX = target + (e + c * dt) * ex
            fillV = (fillV - w * c * dt) * ex
        }
        settled = abs(fillX - target) < 0.0005f && abs(fillV) < 0.002f
        if (settled && !scrubbing) { fillX = target; fillV = 0f }
        val f = fillX.coerceIn(0f, 1f)
        if (f > 0f) {
            bar.color = C.alpha(C.fg, if (scrubbing) 0.14f else 0.09f)
            val w = width * f
            if (layoutDirection == LAYOUT_DIRECTION_RTL) canvas.drawRect(width - w, 0f, width.toFloat(), height.toFloat(), bar)
            else canvas.drawRect(0f, 0f, w, height.toFloat(), bar)
        }
        super.dispatchDraw(canvas)
        // a draw from elsewhere (paused, new song) that left the spring moving starts the frames
        if (!looping && shouldRun()) { looping = true; postOnAnimation(frame) }
    }
}

/**
 * The player's five buttons in a row: no pane and no block, the icons sit on the skin and the
 * pressed one squeezes (a finger dragged along the row moves the squeeze with it).
 */
@SuppressLint("ViewConstructor")
class ControlBar(private val act: MainActivity) : PillBar(act, 5, 62.dp, 54.dp, 5.dp) {
    override val block = false

    init {
        rest(2, animate = false)
        update()
    }

    override fun keeps(i: Int) = false

    fun update() {
        val fm = player.sourceId == Player.FM
        val mode = if (fm) Ico.trash else when (player.mode) { "one" -> Ico.repeatOne; "shuffle" -> Ico.shuffle; else -> Ico.repeat }
        val list = listOf(mode to 24, Ico.prev to 30, (if (player.playing) Ico.pause else Ico.play) to 36, Ico.next to 30, Ico.queue to 24)
        list.forEachIndexed { i, (ico, size) -> cells[i].setImageDrawable(ico.copy(C.white).apply { setBounds(0, 0, size.dp, size.dp) }) }
    }

    override fun picked(i: Int, again: Boolean) {
        when (i) {
            0 -> if (player.sourceId == Player.FM) act.trashRoaming() else player.setMode(when (player.mode) { "loop" -> "one"; "one" -> "shuffle"; else -> "loop" })
            1 -> player.prev()
            2 -> player.toggle()
            3 -> player.next()
            4 -> act.showQueue()
        }
    }
}

/** A plain grey/white bar drawn by hand, for the profile level card and rank rows. */
class FillBar(ctx: Context, private val track: Int, private val fillColor: Int) : View(ctx) {
    var value = 0f
        set(v) { field = v; invalidate() }
    private val p = Paint()
    override fun onDraw(canvas: Canvas) {
        p.color = track
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
        p.color = fillColor
        val w = width * value.coerceIn(0f, 1f)
        if (layoutDirection == LAYOUT_DIRECTION_RTL) canvas.drawRect(width - w, 0f, width.toFloat(), height.toFloat(), p)
        else canvas.drawRect(0f, 0f, w, height.toFloat(), p)
    }
}

/** The fade at the top of the player's lyrics and the bottom (Flutter ShaderMask). */
fun fadeEdges(v: View, top: Float = 0.1f, bottom: Float = 0.15f) {
    v.setLayerType(View.LAYER_TYPE_HARDWARE, null)
    val p = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
    v.overlay.add(object : android.graphics.drawable.Drawable() {
        override fun draw(c: Canvas) {
            val h = v.height.toFloat()
            p.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(0, -1, -1, 0), floatArrayOf(0f, top, 1f - bottom, 1f), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, v.width.toFloat(), h, p)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }.also { d -> v.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> d.setBounds(0, 0, r - l, b - t) } })
}

@Suppress("unused") private val keepTv = TextView::class
