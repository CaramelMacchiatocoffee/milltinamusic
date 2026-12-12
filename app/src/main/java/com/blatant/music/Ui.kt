package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.graphics.PathParser
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

val density get() = MusicApp.ctx.resources.displayMetrics.density
val Int.dp: Int get() = (this * density + 0.5f).toInt()
val Float.dpf: Float get() = this * density
val screenW get() = MusicApp.ctx.resources.displayMetrics.widthPixels
val screenH get() = MusicApp.ctx.resources.displayMetrics.heightPixels

object Insets {
    var top = 0
    var bottom = 0

    /** Room the floating bars take at the bottom: the song bar (when a song is queued), the tab pill, gaps, system bar. */
    val bars: Int get() = (if (player.current != null) MiniBar.H + 8.dp else 0) + TabBar.H + TabBar.GAP + bottom

    /** Under scrolling content, so its end clears the bars. */
    val listEnd: Int get() = bars + 16.dp
}

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun frameLp(w: Int = MATCH, h: Int = WRAP, gravity: Int = Gravity.NO_GRAVITY) = FrameLayout.LayoutParams(w, h, gravity)
fun linLp(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

fun Context.col(build: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; build() }
fun Context.row(build: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; build() }
fun Context.frame(build: FrameLayout.() -> Unit = {}) = FrameLayout(this).apply { build() }

private val semi by lazy { Typeface.create(Typeface.DEFAULT, 600, false) }
private val heavy by lazy { Typeface.create(Typeface.DEFAULT, 700, false) }

/** Weights as the Flutter app used them: 400, 600 (bold), 700 (heavy). */
fun TextView.weight(w: Int) {
    typeface = when {
        w >= 700 -> heavy
        w >= 600 -> semi
        else -> Typeface.DEFAULT
    }
}

/**
 * Text aligned by the layout direction (Force RTL), not by the language of the text: a plain
 * TextView puts Chinese or Latin lines on the left even in a right-to-left layout. Centre and
 * end gravity still work as set.
 */
class Txt(ctx: Context) : TextView(ctx) {
    override fun setGravity(gravity: Int) {
        super.setGravity(gravity)
        textAlignment = when (gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) {
            Gravity.CENTER_HORIZONTAL -> TEXT_ALIGNMENT_CENTER
            Gravity.END, Gravity.RIGHT -> TEXT_ALIGNMENT_VIEW_END
            else -> TEXT_ALIGNMENT_VIEW_START
        }
    }
}

fun Context.text(s: CharSequence = "", size: Float = 14f, color: Int = C.fg, bold: Boolean = false, lines: Int = 0): TextView =
    Txt(this).apply {
        gravity = Gravity.START or Gravity.TOP
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) weight(600)
        includeFontPadding = false
        setLineSpacing(0f, 1.1f)
        if (lines > 0) {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

fun Context.icon(d: Ico, size: Int = 22, color: Int = C.fg, pad: Int = 10): ImageView = ImageView(this).apply {
    setImageDrawable(d.copy(color))
    setPadding(pad.dp, pad.dp, pad.dp, pad.dp)
    layoutParams = ViewGroup.LayoutParams((size + pad * 2).dp, (size + pad * 2).dp)
}

fun ImageView.ico(d: Ico, color: Int) = setImageDrawable(d.copy(color))

fun Context.spinner(sizeDp: Int = 22, color: Int = C.muted): ProgressBar = ProgressBar(this).apply {
    isIndeterminate = true
    indeterminateTintList = ColorStateList.valueOf(color)
    layoutParams = ViewGroup.LayoutParams(sizeDp.dp, sizeDp.dp)
}

fun View.haptic() = performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

/** A flat background: fill, with an optional outline; corners follow Settings > Corner radius (square by default). */
fun box(fill: Int, stroke: Int = 0, strokeW: Int = 1): Drawable = LookBg(fill, stroke, strokeW = strokeW.toFloat())

@Suppress("unused") private val keepGd = GradientDrawable::class

/**
 * One row of a block of rows that reads as one card: only the block's outer corners are rounded
 * (the first row's top ones, the last row's bottom ones), following Settings > Corner radius.
 */
class GroupBg(private val color: Int, private val top: Boolean, private val bottom: Boolean) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    override fun draw(canvas: Canvas) {
        val b = bounds
        p.color = color
        val r = Look.r(b.width().toFloat(), b.height().toFloat() * 2)
        if (r <= 0f || (!top && !bottom)) { canvas.drawRect(b, p); return }
        val t = if (top) r else 0f
        val d = if (bottom) r else 0f
        path.reset()
        path.addRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), floatArrayOf(t, t, t, t, d, d, d, d), Path.Direction.CW)
        canvas.drawPath(path, p)
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The press shade of the Flutter rows (fg at 6 %), drawn over a flat or empty background. */
@SuppressLint("ClickableViewAccessibility")
fun View.tapShade(onClick: ((View) -> Unit)? = null, onLong: ((View) -> Unit)? = null): View {
    val shade = ColorDrawable(C.alpha(C.fg, 0.06f))
    shade.alpha = 0
    foreground = shade
    setOnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { shade.alpha = 255; invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> postDelayed({ shade.alpha = 0; invalidate() }, 60)
        }
        false
    }
    if (onClick != null) setOnClickListener { onClick(it) }
    if (onLong != null) setOnLongClickListener { onLong(it); true }
    return this
}

/** Press squeeze on a spring. */
@SuppressLint("ClickableViewAccessibility")
fun View.pressable(scale: Float = 0.9f, onClick: ((View) -> Unit)? = null): View {
    val sx = SpringAnimation(this, DynamicAnimation.SCALE_X, 1f).apply { spring.stiffness = 900f; spring.dampingRatio = 0.55f }
    val sy = SpringAnimation(this, DynamicAnimation.SCALE_Y, 1f).apply { spring.stiffness = 900f; spring.dampingRatio = 0.55f }
    setOnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { sx.animateToFinalPosition(scale); sy.animateToFinalPosition(scale) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { sx.animateToFinalPosition(1f); sy.animateToFinalPosition(1f) }
        }
        false
    }
    if (onClick != null) setOnClickListener { onClick(it) }
    return this
}

/** Shrink then overshoot back (heart, save). */
fun View.bounce(from: Float = 0.6f) {
    scaleX = from; scaleY = from
    SpringAnimation(this, DynamicAnimation.SCALE_X, 1f).apply { spring.stiffness = 600f; spring.dampingRatio = 0.35f }.start()
    SpringAnimation(this, DynamicAnimation.SCALE_Y, 1f).apply { spring.stiffness = 600f; spring.dampingRatio = 0.35f }.start()
}

private val running = java.util.WeakHashMap<View, MutableMap<DynamicAnimation.ViewProperty, SpringAnimation>>()

fun stopSpring(v: View, prop: DynamicAnimation.ViewProperty) { running[v]?.remove(prop)?.cancel() }

/** A new spring replaces the one already running on the same view and property. */
fun spring(v: View, prop: DynamicAnimation.ViewProperty, to: Float, stiff: Float = 500f, damp: Float = 1f, vel: Float = 0f, onUpdate: (() -> Unit)? = null, end: (() -> Unit)? = null): SpringAnimation {
    stopSpring(v, prop)
    val a = SpringAnimation(v, prop).setSpring(SpringForce(to).setStiffness(stiff).setDampingRatio(damp))
    a.setStartVelocity(vel)
    if (onUpdate != null) a.addUpdateListener { _, _, _ -> onUpdate() }
    a.addEndListener { _, _, _, _ -> running[v]?.let { if (it[prop] === a) it.remove(prop) } }
    if (end != null) a.addEndListener { _, canceled, _, _ -> if (!canceled) end() }
    running.getOrPut(v) { HashMap() }[prop] = a
    a.start()
    return a
}

fun Context.divider(): View = View(this).apply { setBackgroundColor(C.line); layoutParams = LinearLayout.LayoutParams(MATCH, 1) }

fun Context.shareText(s: String) {
    try { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s), null)) } catch (_: Exception) {}
}

fun Context.copyText(s: String) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    cm.setPrimaryClip(android.content.ClipData.newPlainText("text", s))
}

/** A square cover on the surface colour, a note while there is no picture. */
class CoverView(ctx: Context, private val sizeDp: Int) : FrameLayout(ctx) {
    val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val note = ImageView(ctx)
    private var url: String? = null

    init {
        setBackgroundColor(C.surface)
        addView(note, LayoutParams((sizeDp * 0.4f).toInt().dp, (sizeDp * 0.4f).toInt().dp, Gravity.CENTER))
        addView(img, LayoutParams(MATCH, MATCH))
        note.setImageDrawable(Ico.note.copy(C.faint))
        layoutParams = ViewGroup.LayoutParams(sizeDp.dp, sizeDp.dp)
        lookClip()
    }

    /** On the always-dark pages: a faint white square instead of the page's surface grey. */
    fun dark() {
        setBackgroundColor(0x14FFFFFF)
        note.setImageDrawable(Ico.note.copy(0x40FFFFFF))
    }

    fun set(u: String?) {
        if (u == url && img.drawable != null) return
        url = u
        val px = ((sizeDp.dp + 99) / 100 * 100).coerceIn(100, 1000)
        Img.load(img, sized(u, px), px)
    }
}

// MARK: icons (24-unit paths, Material shapes)

class Ico(private val d: String, private val fill: Boolean = true, private val sw: Float = 2f, val mirror: Boolean = false) : Drawable() {
    var ink: Int = C.fg
        set(v) { field = v; invalidateSelf() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path: Path = cache.getOrPut(d) { PathParser.createPathFromPathData(d) }

    fun copy(color: Int) = Ico(d, fill, sw, mirror).also { it.ink = color }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.left + (b.width() - 24 * s) / 2, b.top + (b.height() - 24 * s) / 2)
        if (mirror && layoutDirection == View.LAYOUT_DIRECTION_RTL) { canvas.translate(24 * s, 0f); canvas.scale(-1f, 1f) }
        canvas.scale(s, s)
        paint.color = ink
        paint.style = if (fill) Paint.Style.FILL else Paint.Style.STROKE
        paint.strokeWidth = sw
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth() = 24.dp
    override fun getIntrinsicHeight() = 24.dp

    companion object {
        private val cache = HashMap<String, Path>()
        val search = Ico("M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z")
        // media controls keep their direction in right-to-left layouts (Material guidance)
        val play = Ico("M8 5v14l11-7z")
        val pause = Ico("M6 19h4V5H6v14zm8-14v14h4V5h-4z")
        val prev = Ico("M6 6h2v12H6zm3.5 6l8.5 6V6z")
        val next = Ico("M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z")
        val repeat = Ico("M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4z")
        val repeatOne = Ico("M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4zm-4-2V9h-1l-2 1v1h1.5v4H13z")
        val shuffle = Ico("M10.59 9.17L5.41 4 4 5.41l5.17 5.17 1.42-1.41zM14.5 4l2.04 2.04L4 18.59 5.41 20 17.96 7.46 20 9.5V4h-5.5zm.33 9.41l-1.41 1.41 3.13 3.13L14.5 20H20v-5.5l-2.04 2.04-3.13-3.13z")
        val queue = Ico("M15 6H3v2h12V6zm0 4H3v2h12v-2zM3 16h8v-2H3v2zM17 6v8.18c-.31-.11-.65-.18-1-.18-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3V8h3V6h-5z")
        val heart = Ico("M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z")
        val heartLine = Ico("M16.5 3c-1.74 0-3.41.81-4.5 2.09C10.91 3.81 9.24 3 7.5 3 4.42 3 2 5.42 2 8.5c0 3.78 3.4 6.86 8.55 11.54L12 21.35l1.45-1.32C18.6 15.36 22 12.28 22 8.5 22 5.42 19.58 3 16.5 3zm-4.4 15.55l-.1.1-.1-.1C7.14 14.24 4 11.39 4 8.5 4 6.5 5.5 5 7.5 5c1.54 0 3.04.99 3.57 2.36h1.87C13.46 5.99 14.96 5 16.5 5c2 0 3.5 1.5 3.5 3.5 0 2.89-3.14 5.74-7.9 10.05z")
        val heartbeat = Ico("M12 20.4C12 20.4 2.8 14.8 2.8 8.7C2.8 5.9 5 3.8 7.6 3.8C9.5 3.8 11.1 4.8 12 6.4C12.9 4.8 14.5 3.8 16.4 3.8C19 3.8 21.2 5.9 21.2 8.7C21.2 14.8 12 20.4 12 20.4Z M3.5 12H8L9.8 9L12.6 15L14.3 12H20.5", fill = false, sw = 1.9f)
        val heartbeatOn = Ico("M12 20.4C12 20.4 2.8 14.8 2.8 8.7C2.8 5.9 5 3.8 7.6 3.8C9.5 3.8 11.1 4.8 12 6.4C12.9 4.8 14.5 3.8 16.4 3.8C19 3.8 21.2 5.9 21.2 8.7C21.2 14.8 12 20.4 12 20.4Z M3.5 12H8L9.8 9L12.6 15L14.3 12H20.5", fill = false, sw = 2.6f)
        val more = Ico("M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z")
        val down = Ico("M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6 1.41-1.41z")
        val back = Ico("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z", mirror = true)
        val close = Ico("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")
        val add = Ico("M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
        val trash = Ico("M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM8 9h8v10H8V9zm7.5-5l-1-1h-5l-1 1H5v2h14V4z")
        val radio = Ico("M20 6H8.3l8.26-3.34L15.88 1 3.24 6.15C2.51 6.43 2 7.17 2 8v12c0 1.1.89 2 2 2h16c1.11 0 2-.9 2-2V8c0-1.11-.89-2-2-2zm0 2v3h-2V9h-2v2H4V8h16zM4 20v-7h16v7H4z M8 14.2a2.4 2.4 0 1 0 0 4.8a2.4 2.4 0 1 0 0-4.8z")
        val radioOn = Ico("M3.24 6.15C2.51 6.43 2 7.17 2 8v12c0 1.1.89 2 2 2h16c1.11 0 2-.9 2-2V8c0-1.11-.89-2-2-2H8.3l8.26-3.34L15.88 1 3.24 6.15zM7 20c-1.66 0-3-1.34-3-3s1.34-3 3-3 3 1.34 3 3-1.34 3-3 3zm13-8h-2v-2h-2v2H4V8h16v4z")
        val bubble = Ico("M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H6l-2 2V4h16v12z")
        val share = Ico("M18 16.08c-.76 0-1.44.3-1.96.77L8.91 12.7c.05-.23.09-.46.09-.7s-.04-.47-.09-.7l7.05-4.11c.54.5 1.25.81 2.04.81 1.66 0 3-1.34 3-3s-1.34-3-3-3-3 1.34-3 3c0 .24.04.47.09.7L8.04 9.81C7.5 9.31 6.79 9 6 9c-1.66 0-3 1.34-3 3s1.34 3 3 3c.79 0 1.5-.31 2.04-.81l7.12 4.16c-.05.21-.08.43-.08.65 0 1.61 1.31 2.92 2.92 2.92 1.61 0 2.92-1.31 2.92-2.92s-1.31-2.92-2.92-2.92z")
        val album = Ico("M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 14.5c-2.49 0-4.5-2.01-4.5-4.5S9.51 7.5 12 7.5s4.5 2.01 4.5 4.5-2.01 4.5-4.5 4.5zm0-5.5c-.55 0-1 .45-1 1s.45 1 1 1 1-.45 1-1-.45-1-1-1z")
        val person = Ico("M12 5.9c1.16 0 2.1.94 2.1 2.1s-.94 2.1-2.1 2.1S9.9 9.16 9.9 8s.94-2.1 2.1-2.1m0 9c2.97 0 6.1 1.46 6.1 2.1v1.1H5.9V17c0-.64 3.13-2.1 6.1-2.1M12 4C9.79 4 8 5.79 8 8s1.79 4 4 4 4-1.79 4-4-1.79-4-4-4zm0 9c-2.67 0-8 1.34-8 4v3h16v-3c0-2.66-5.33-4-8-4z")
        val playNext = Ico("M19 9H2v2h17V9zm0-4H2v2h17V5zM2 15h13v-2H2v2zm15-2v6l5-3-5-3z")
        val listAdd = Ico("M14 10H2v2h12v-2zm0-4H2v2h12V6zm4 8v-4h-2v4h-4v2h4v4h2v-4h4v-2h-4zM2 16h8v-2H2v2z")
        val listRemove = Ico("M14 10H3v2h11v-2zm0-4H3v2h11V6zM3 16h7v-2H3v2zm11.41 6L17 19.41 19.59 22 21 20.59 18.41 18 21 15.41 19.59 14 17 16.59 14.41 14 13 15.41 15.59 18 13 20.59 14.41 22z")
        val sparkle = Ico("M19 9l1.25-2.75L23 5l-2.75-1.25L19 1l-1.25 2.75L15 5l2.75 1.25L19 9zm-7.5.5L9 4 6.5 9.5 1 12l5.5 2.5L9 20l2.5-5.5L17 12l-5.5-2.5zM19 15l-1.25 2.75L15 19l2.75 1.25L19 23l1.25-2.75L23 19l-2.75-1.25L19 15z")
        val save = Ico("M4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6zm16-4H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H8V4h12v12zm-7-2h2v-3h3V9h-3V6h-2v3h-3v2h3z")
        val saved = Ico("M20 2H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm-7.53 12L9 10.5l1.4-1.41 2.07 2.08L17.6 6 19 7.41 12.47 14zM4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6z")
        val edit = Ico("M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z")
        val check = Ico("M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z")
        val filter = Ico("M10 18h4v-2h-4v2zM3 6v2h18V6H3zm3 7h12v-2H6v2z")
        val chart = Ico("M5 9.2h3V19H5zM10.6 5h2.8v14h-2.8zm5.6 8H19v6h-2.8z")
        val chevron = Ico("M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z", mirror = true)
        val camera = Ico("M3.5 7.5H7.5L9.3 5H14.7L16.5 7.5H20.5V19H3.5Z M12 9.8A3.3 3.3 0 1 0 12 16.4A3.3 3.3 0 1 0 12 9.8Z", fill = false, sw = 1.9f)
        val image = Ico("M3.5 4.5H20.5V19.5H3.5Z M3.5 16L9 11L13 15L15.5 12.5L20.5 17 M15.5 8A1.5 1.5 0 1 0 15.5 11A1.5 1.5 0 1 0 15.5 8Z", fill = false, sw = 1.9f)
        val logout = Ico("M17 7l-1.41 1.41L18.17 11H8v2h10.17l-2.58 2.58L17 17l5-5zM4 5h8V3H4c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h8v-2H4V5z", mirror = true)
        val login = Ico("M11 7L9.6 8.4l2.6 2.6H2v2h10.2l-2.6 2.6L11 17l5-5-5-5zm9 12h-8v2h8c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2h-8v2h8v14z", mirror = true)
        val key = Ico("M8 9.5A4.5 4.5 0 1 0 8 18.5A4.5 4.5 0 1 0 8 9.5Z M11.5 11L20 2.5 M17 5.5L19.5 8 M14.5 8L16.5 10", fill = false, sw = 2f)
        val info = Ico("M11 7h2v2h-2zm0 4h2v6h-2zm1-9C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 18c-4.41 0-8-3.59-8-8s3.59-8 8-8 8 3.59 8 8-3.59 8-8 8z")
        val sweep = Ico("M15 16h4v2h-4zm0-8h7v2h-7zm0 4h6v2h-6zM3 18c0 1.1.9 2 2 2h6c1.1 0 2-.9 2-2V8H3v10zM14 5h-3l-1-1H6L5 5H2v2h12z")
        val mailLine = Ico("M22 6c0-1.1-.9-2-2-2H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6zm-2 0l-8 5-8-5h16zm0 12H4V8l8 5 8-5v10z")
        val mail = Ico("M20 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zm0 4l-8 5-8-5V6l8 5 8-5v2z")
        val send = Ico("M2.01 21L23 12 2.01 3 2 10l15 2-15 2z", mirror = true)
        val thumb = Ico("M1 21h4V9H1v12zm22-11c0-1.1-.9-2-2-2h-6.31l.95-4.57.03-.32c0-.41-.17-.79-.44-1.06L14.17 1 7.59 7.59C7.22 7.95 7 8.45 7 9v10c0 1.1.9 2 2 2h9c.83 0 1.54-.5 1.84-1.22l3.02-7.05c.09-.23.14-.47.14-.73v-2z")
        val thumbLine = Ico("M9 21h9c.83 0 1.54-.5 1.84-1.22l3.02-7.05c.09-.23.14-.47.14-.73v-2c0-1.1-.9-2-2-2h-6.31l.95-4.57.03-.32c0-.41-.17-.79-.44-1.06L14.17 1 7.58 7.59C7.22 7.95 7 8.45 7 9v10c0 1.1.9 2 2 2zM9 9l4.34-4.34L12 10h9v2l-3 7H9V9zM1 9h4v12H1z")
        val copy = Ico("M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z")
        val reply = Ico("M10 9V5l-7 7 7 7v-4.1c5 0 8.5 1.6 11 5.1-1-5-4-10-11-11z", mirror = true)
        val note = Ico("M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z")
        val library = Ico("M20 2H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H8V4h12v12zm-7.5-1c1.38 0 2.5-1.12 2.5-2.5V7h3V5h-4v5.51c-.42-.32-.93-.51-1.5-.51-1.38 0-2.5 1.12-2.5 2.5s1.12 2.5 2.5 2.5zM4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6z")
        val libraryOn = Ico("M20 2H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm-2 5h-3v5.5c0 1.38-1.12 2.5-2.5 2.5S10 13.88 10 12.5s1.12-2.5 2.5-2.5c.57 0 1.08.19 1.5.51V5h4v2zM4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6z")
        val settings = Ico("M12 9A3 3 0 1 0 12 15A3 3 0 1 0 12 9Z M10.3 2.8H13.7L14.2 5.3L16.3 6.5L18.7 5.7L20.4 8.6L18.5 10.3V12.7L20.4 14.4L18.7 17.3L16.3 16.5L14.2 17.7L13.7 20.2H10.3L9.8 17.7L7.7 16.5L5.3 17.3L3.6 14.4L5.5 12.7V10.3L3.6 8.6L5.3 5.7L7.7 6.5L9.8 5.3Z", fill = false, sw = 1.8f)
        val settingsOn = Ico("M12 9A3 3 0 1 0 12 15A3 3 0 1 0 12 9Z M10.3 2.8H13.7L14.2 5.3L16.3 6.5L18.7 5.7L20.4 8.6L18.5 10.3V12.7L20.4 14.4L18.7 17.3L16.3 16.5L14.2 17.7L13.7 20.2H10.3L9.8 17.7L7.7 16.5L5.3 17.3L3.6 14.4L5.5 12.7V10.3L3.6 8.6L5.3 5.7L7.7 6.5L9.8 5.3Z", fill = false, sw = 2.6f)
        val medal = Ico("M12 13A5 5 0 1 0 12 23A5 5 0 1 0 12 13Z M8 13.6L5 2H10L12 8L14 2H19L16 13.6", fill = false, sw = 1.8f)
        // settings categories: appearance (palette), general (language globe)
        val palette = Ico("M12 3c-4.97 0-9 4.03-9 9s4.03 9 9 9c.83 0 1.5-.67 1.5-1.5 0-.39-.15-.74-.39-1.01-.23-.26-.38-.61-.38-.99 0-.83.67-1.5 1.5-1.5H16c2.76 0 5-2.24 5-5 0-4.42-4.03-8-9-8zm-5.5 9c-.83 0-1.5-.67-1.5-1.5S5.67 9 6.5 9 8 9.67 8 10.5 7.33 12 6.5 12zm3-4C8.67 8 8 7.33 8 6.5S8.67 5 9.5 5s1.5.67 1.5 1.5S10.33 8 9.5 8zm5 0c-.83 0-1.5-.67-1.5-1.5S13.67 5 14.5 5s1.5.67 1.5 1.5S15.33 8 14.5 8zm3 4c-.83 0-1.5-.67-1.5-1.5S16.67 9 17.5 9s1.5.67 1.5 1.5-.67 1.5-1.5 1.5z")
        /** 装扮: a clothes hanger. */
        val shirt = Ico("M21.6 18.2L13 11.75v-.91c1.65-.49 2.8-2.17 2.43-4.05-.26-1.31-1.3-2.4-2.61-2.7C10.54 3.57 8.5 5.3 8.5 7.5h2c0-.83.67-1.5 1.5-1.5s1.5.67 1.5 1.5c0 .84-.69 1.52-1.53 1.5-.54-.01-.97.45-.97.99v1.76L2.4 18.2c-.77.58-.36 1.8.6 1.8h18c.96 0 1.37-1.22.6-1.8zM6 18l6-4.5 6 4.5H6z")
        val lock = Ico("M18 8h-1V6c0-2.76-2.24-5-5-5S7 3.24 7 6v2H6c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V10c0-1.1-.9-2-2-2zm-6 9c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2zm3.1-9H8.9V6c0-1.71 1.39-3.1 3.1-3.1 1.71 0 3.1 1.39 3.1 3.1v2z")
        val globe = Ico("M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zm6.93 6h-2.95c-.32-1.25-.78-2.45-1.38-3.56 1.84.63 3.37 1.91 4.33 3.56zM12 4.04c.83 1.2 1.48 2.53 1.91 3.96h-3.82c.43-1.43 1.08-2.76 1.91-3.96zM4.26 14C4.1 13.36 4 12.69 4 12s.1-1.36.26-2h3.38c-.08.66-.14 1.32-.14 2 0 .68.06 1.34.14 2H4.26zm.82 2h2.95c.32 1.25.78 2.45 1.38 3.56-1.84-.63-3.37-1.9-4.33-3.56zm2.95-8H5.08c.96-1.66 2.49-2.93 4.33-3.56C8.81 5.55 8.35 6.75 8.03 8zM12 19.96c-.83-1.2-1.48-2.53-1.91-3.96h3.82c-.43 1.43-1.08 2.76-1.91 3.96zM14.34 14H9.66c-.09-.66-.16-1.32-.16-2 0-.68.07-1.35.16-2h4.68c.09.65.16 1.32.16 2 0 .68-.07 1.34-.16 2zm.25 5.56c.6-1.11 1.06-2.31 1.38-3.56h2.95c-.96 1.65-2.49 2.93-4.33 3.56zM16.36 14c.08-.66.14-1.32.14-2 0-.68-.06-1.34-.14-2h3.38c.16.64.26 1.31.26 2s-.1 1.36-.26 2h-3.38z")
    }
}
