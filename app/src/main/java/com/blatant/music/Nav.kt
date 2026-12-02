package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

abstract class Page(val act: MainActivity) {
    val ctx: Context get() = act
    private var built: View? = null
    val view: View get() = built ?: build().also { built = it }
    val isBuilt get() = built != null
    abstract fun build(): View

    /** The song bar and the tab pill float over this page. */
    open val showBars = true
    /** The song bar (pages that show the playing song themselves hide it). */
    open val showSongBar: Boolean get() = true
    open val lightIcons = false
    /** Work that dies with the page. */
    val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    open fun onShow() {}
    open fun onHide() {}
    open fun onClose() { scope.cancel() }
    open fun onReselect() {}
    /** The full player went up over the pages (true) or came down (false). */
    open fun onCovered(covered: Boolean) {}
    open fun back(): Boolean = false

    fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)
    fun toast(s: String) = act.toast(s)
}

/** Behind every page: the page colour, or the picked picture under a veil of it. */
class PageBg : Drawable() {
    private val p = Paint(Paint.FILTER_BITMAP_FLAG)
    private val m = Matrix()
    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawColor(C.bg)
        val bmp = Backdrop.bitmap ?: return
        // Scaled to the screen, not the view, so every page shows the same crop.
        val sw = screenW.toFloat(); val sh = screenH.toFloat()
        val s = max(sw / bmp.width, sh / bmp.height)
        m.setScale(s, s)
        m.postTranslate((sw - bmp.width * s) / 2 - b.left, (sh - bmp.height * s) / 2 - b.top)
        canvas.save()
        canvas.clipRect(b)
        canvas.drawBitmap(bmp, m, p)
        canvas.restore()
        canvas.drawColor(C.alpha(C.bg, Backdrop.veil))
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
}

/** Page container that follows a horizontal drag from anywhere to go back (unless something under the finger scrolls that way). */
@SuppressLint("ViewConstructor")
class PageFrame(ctx: Context, val page: Page, private val nav: MainActivity) : FrameLayout(ctx) {
    private var dx0 = 0f
    private var dy0 = 0f
    private var dragging = false
    private var vt: VelocityTracker? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val shade = Paint()

    init {
        background = PageBg()
        addView(page.view, LayoutParams(MATCH, MATCH))
        isClickable = true
    }

    private val dir get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1

    private fun scrollsUnder(v: View, x: Float, y: Float, d: Int): Boolean {
        if (v.visibility != VISIBLE) return false
        if (v !== this && v.canScrollHorizontally(d)) return true
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                val cx = x + v.scrollX - c.left - c.translationX
                val cy = y + v.scrollY - c.top - c.translationY
                if (cx >= 0 && cy >= 0 && cx < c.width && cy < c.height && scrollsUnder(c, cx, cy, d)) return true
            }
        }
        return false
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dx0 = e.rawX; dy0 = e.rawY; dragging = false; vt?.recycle(); vt = VelocityTracker.obtain() }
            MotionEvent.ACTION_MOVE -> {
                val dx = (e.rawX - dx0) * dir
                val dy = e.rawY - dy0
                if (dx > slop * 1.2f && abs(dx) > abs(dy) * 1.6f && nav.canGoBack() && !scrollsUnder(this, e.x, e.y, -dir)) {
                    dragging = true
                    dx0 = e.rawX
                    nav.swipeStart()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        vt?.addMovement(e)
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(e)
        vt?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> nav.swipeTo(max(0f, (e.rawX - dx0) * dir))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt?.computeCurrentVelocity(1000)
                val v = (vt?.xVelocity ?: 0f) * dir
                dragging = false
                nav.swipeEnd(v)
            }
        }
        return true
    }

    fun drawEdgeShadow(canvas: Canvas) {
        val w = 14.dp.toFloat()
        val x = if (dir == 1) left + translationX else right + translationX
        shade.shader = LinearGradient(x - w * dir, 0f, x, 0f, 0x00000000, 0x22000000, Shader.TileMode.CLAMP)
        canvas.drawRect(min(x, x - w * dir), 0f, max(x, x - w * dir), height.toFloat(), shade)
    }
}

/** Holds the tab host and pushed pages; dims what is under the top page while it slides. */
class Stack(ctx: Context) : FrameLayout(ctx) {
    private val dim = Paint()
    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (childCount >= 2 && child === getChildAt(childCount - 1) && child is PageFrame) {
            val w = width.coerceAtLeast(1)
            val f = 1f - (abs(child.translationX) / w).coerceIn(0f, 1f)
            if (f > 0f && child.translationX != 0f) {
                dim.color = ((f * 0.25f * 255).toInt() shl 24)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
                child.drawEdgeShadow(canvas)
            }
        }
        return super.drawChild(canvas, child, drawingTime)
    }
}

// MARK: overlays (sheets, dialogs, the player): back closes the top one

abstract class Overlay(val act: MainActivity) {
    abstract val view: View
    /** The song bar and the tab pill step aside while it is up. */
    open val coversBars = true
    open fun show() {
        act.layer.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        act.overlays += this
        act.barsCovered()
        onOpen()
    }
    open fun onOpen() {}
    open fun dismiss() { close() }
    protected fun close() {
        if (!act.overlays.remove(this)) return
        (view.parent as? ViewGroup)?.removeView(view)
        act.barsCovered()
        onClosed()
    }
    open fun onClosed() {}
}

/** Bottom sheet on liquid glass: springs up, drags down to dismiss, hands the drag to an inner list once it is at the top. */
open class Sheet(act: MainActivity, private val content: View, private val frac: Float = 0.7f, private val fixed: Boolean = false) : Overlay(act) {
    private val dimView = View(act).apply { setBackgroundColor(0x66000000); alpha = 0f; setOnClickListener { dismiss() } }
    val panel = GlassView(act).apply {
        tint = if (isDark) 0xD9101010.toInt() else 0xE6FFFFFF.toInt()
        isClickable = true
        addView(content, FrameLayout.LayoutParams(MATCH, if (fixed) MATCH else WRAP))
        lookClip(topOnly = true)
    }
    var onDismissed: (() -> Unit)? = null
    private var closing = false

    override val view: View = object : FrameLayout(act) {
        private var y0 = 0f
        private var x0 = 0f
        private var drag = false
        private var vt: VelocityTracker? = null
        private val slop = ViewConfiguration.get(act).scaledTouchSlop

        private fun innerAtTop(v: View, x: Float, y: Float): Boolean {
            if (v is androidx.recyclerview.widget.RecyclerView || v is ScrollView) return !v.canScrollVertically(-1)
            if (v is ViewGroup) for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                val cx = x - c.left - c.translationX; val cy = y - c.top - c.translationY
                if (cx >= 0 && cy >= 0 && cx < c.width && cy < c.height) return innerAtTop(c, cx, cy)
            }
            return true
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; x0 = e.rawX; drag = false; vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(e) }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dy = e.rawY - y0
                    if (dy > slop && abs(dy) > abs(e.rawX - x0) && e.y > panel.top + panel.translationY &&
                        innerAtTop(panel, e.x - panel.left, e.y - panel.top - panel.translationY)) {
                        drag = true; y0 = e.rawY; return true
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            vt?.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; drag = e.y > panel.top + panel.translationY; return drag }
                MotionEvent.ACTION_MOVE -> if (drag) {
                    val dy = e.rawY - y0
                    panel.translationY = if (dy >= 0) dy else dy * 0.18f
                    dimView.alpha = 1f - (panel.translationY / panel.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag) {
                    drag = false
                    vt?.computeCurrentVelocity(1000)
                    val v = vt?.yVelocity ?: 0f
                    if (v > 1100 || panel.translationY > panel.height * 0.3f) fling(v) else settle()
                }
            }
            return true
        }
    }.apply {
        addView(dimView, FrameLayout.LayoutParams(MATCH, MATCH))
        val h = if (fixed) (screenH * frac).toInt() else WRAP
        addView(panel, FrameLayout.LayoutParams(MATCH, h, Gravity.BOTTOM))
        panel.setPadding(0, 0, 0, Insets.bottom)
        if (!fixed) content.post {
            val maxH = (screenH * frac).toInt()
            if (panel.height > maxH) panel.layoutParams = (panel.layoutParams as FrameLayout.LayoutParams).apply { height = maxH }
        }
    }

    override fun onOpen() {
        panel.translationY = screenH.toFloat()
        panel.post {
            panel.translationY = panel.height.toFloat()
            spring(panel, DynamicAnimation.TRANSLATION_Y, 0f, 520f, 0.9f)
            dimView.animate().alpha(1f).setDuration(220).start()
        }
    }

    private fun settle() {
        spring(panel, DynamicAnimation.TRANSLATION_Y, 0f, 600f, 0.82f)
        dimView.animate().alpha(1f).setDuration(160).start()
    }

    private fun fling(v: Float) {
        if (closing) return
        closing = true
        dimView.animate().alpha(0f).setDuration(200).start()
        spring(panel, DynamicAnimation.TRANSLATION_Y, panel.height.toFloat() + 40.dp, 420f, 1f, max(v, 800f)) { close(); onDismissed?.invoke() }
    }

    override fun dismiss() = fling(0f)
}

class Option(val label: String, val icon: Ico? = null, val danger: Boolean = false, val run: () -> Unit)

/** The Flutter app's menu sheet: a title and 46 dp rows with a muted icon. */
fun MainActivity.options(title: String?, items: List<Option>): Sheet {
    lateinit var sheet: Sheet
    val list = col {
        setPadding(0, 0, 0, 6.dp)
        if (title != null) addView(text(title, 15f, C.fg, bold = true, lines = 1).apply { setPadding(16.dp, 14.dp, 16.dp, 8.dp) }, linLp())
        for (o in items) {
            addView(row {
                setPadding(16.dp, 0, 16.dp, 0)
                addView(android.widget.ImageView(context).apply { setImageDrawable((o.icon ?: Ico.chevron).copy(if (o.danger) C.accent else C.muted)) }, linLp(20.dp, 20.dp).apply { marginEnd = 14.dp })
                addView(context.text(o.label, 14f, if (o.danger) C.accent else C.fg, lines = 1), linLp(0, WRAP, 1f))
                tapShade({ sheet.dismiss(); o.run() })
            }, linLp(MATCH, 46.dp))
        }
    }
    val scroll = ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = false }
    sheet = Sheet(this, scroll)
    sheet.show()
    return sheet
}

/** A centred glass panel: title, body, plain text buttons. */
class Dialog(act: MainActivity, title: String?, body: View?, private val actions: List<Pair<String, (() -> Boolean)?>>, danger: Int = -1) : Overlay(act) {
    private val dimView = View(act).apply { setBackgroundColor(0x80000000.toInt()); alpha = 0f; setOnClickListener { dismiss() } }
    private val panel = GlassView(act).apply {
        tint = if (isDark) 0xE6141414.toInt() else 0xF0FFFFFF.toInt()
        isClickable = true
        rounded = true
        addView(act.col {
            setPadding(20.dp, 18.dp, 8.dp, 6.dp)
            if (title != null) addView(context.text(title, 16f, C.fg, bold = true).apply { setPadding(0, 0, 12.dp, 12.dp) }, linLp())
            if (body != null) addView(body, linLp().apply { marginEnd = 12.dp })
            addView(context.row {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, 10.dp, 0, 0)
                actions.forEachIndexed { i, (label, run) ->
                    addView(context.text(label, 14f, if (i == danger) C.accent else C.fg, bold = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(14.dp, 0, 14.dp, 0)
                        tapShade({ if (run == null || run()) dismiss() })
                    }, linLp(WRAP, 40.dp))
                }
            }, linLp())
        }, FrameLayout.LayoutParams(MATCH, WRAP))
    }

    override val view: View = FrameLayout(act).apply {
        addView(dimView, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(panel, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER).apply { leftMargin = 28.dp; rightMargin = 28.dp })
    }

    override fun onOpen() {
        panel.scaleX = 0.92f; panel.scaleY = 0.92f; panel.alpha = 0f
        panel.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(200).start()
        dimView.animate().alpha(1f).setDuration(180).start()
    }

    override fun dismiss() {
        act.hideKeyboard(view)
        dimView.animate().alpha(0f).setDuration(150).start()
        panel.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(150).withEndAction { close() }.start()
    }
}

/** A one-field dialog; [done] gets the text unless cancelled. */
fun MainActivity.askText(title: String, hint: String = "", initial: String = "", lines: Int = 1, done: (String) -> Unit) {
    val field = EditText(this).apply {
        setText(initial)
        this.hint = hint
        setTextColor(C.fg)
        setHintTextColor(C.faint)
        textSize = 14f
        background = box(C.surface)
        setPadding(10.dp, 10.dp, 10.dp, 10.dp)
        inputType = InputType.TYPE_CLASS_TEXT or if (lines > 1) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
        if (lines > 1) { minLines = 1; maxLines = lines } else isSingleLine = true
    }
    Dialog(this, title, field, listOf(L("Cancel", "取消") to null, L("OK", "确定") to { done(field.text.toString()); true })).show()
    field.post { field.requestFocus(); (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(field, 0) }
}

fun MainActivity.confirm(title: String, body: String?, yes: String, run: () -> Unit) {
    Dialog(this, title, body?.let { text(it, 14f, C.muted) }, listOf(L("Cancel", "取消") to null, yes to { run(); true }), danger = 1).show()
}

fun MainActivity.hideKeyboard(v: View) {
    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
}

/** A glass toast above the song bar, springing up; one at a time. */
object Toast {
    private var cur: View? = null
    fun show(act: MainActivity, msg: String) {
        cur?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val g = GlassView(act).apply {
            tint = if (isDark) 0xCC1A1A1A.toInt() else 0xD9FFFFFF.toInt()
            rounded = true
            addView(act.text(msg, 13f, C.fg, lines = 3).apply { setPadding(16.dp, 12.dp, 16.dp, 12.dp) }, FrameLayout.LayoutParams(WRAP, WRAP))
        }
        val lift = if (act.overlays.isEmpty()) Insets.bars else Insets.bottom
        val lp = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = 24.dp; rightMargin = 24.dp
            bottomMargin = lift + 10.dp
        }
        act.root.addView(g, lp)
        cur = g
        g.translationY = 120.dp.toFloat()
        spring(g, DynamicAnimation.TRANSLATION_Y, 0f, 520f, 0.75f)
        later(2600) {
            if (cur !== g) { (g.parent as? ViewGroup)?.removeView(g); return@later }
            spring(g, DynamicAnimation.TRANSLATION_Y, 160.dp.toFloat(), 380f, 1f) { (g.parent as? ViewGroup)?.removeView(g); if (cur === g) cur = null }
        }
    }
}

/** Page top bar of the Flutter app: back arrow, title, trailing buttons; 52 dp under the status bar. */
fun MainActivity.topBar(title: String, vararg trailing: View): LinearLayout = row {
    setPadding(4.dp, Insets.top, 6.dp, 0)
    addView(icon(Ico.back, 22, C.fg, 13).apply { pressable(0.85f) { pop() } })
    addView(text(title, 17f, C.fg, bold = true, lines = 1), linLp(0, WRAP, 1f))
    trailing.forEach { addView(it) }
    layoutParams = LinearLayout.LayoutParams(MATCH, Insets.top + 52.dp)
}

/** Grey section label of the settings page, or the home page's titled rows. */
fun Context.section(title: String, trailing: View? = null, size: Float = 15f, top: Int = 18): View = row {
    setPadding(14.dp, top.dp, 8.dp, 8.dp)
    addView(text(title, size, C.fg, bold = true, lines = 1), linLp(0, WRAP, 1f))
    trailing?.let { addView(it) }
}

/** The Flutter app's text buttons. */
fun Context.textButton(label: String, color: Int = C.fg, onClick: (View) -> Unit): TextView = text(label, 14f, color).apply {
    gravity = Gravity.CENTER
    setPadding(12.dp, 0, 12.dp, 0)
    minHeight = 36.dp
    tapShade(onClick)
}

/** Centred spinner or a "message · Retry" line, for pages still loading. */
class LoadState(ctx: Context, private val retry: () -> Unit) : FrameLayout(ctx) {
    private val spin = ctx.spinner()
    private val msg = ctx.textButton("") { retry() }.apply { setTextColor(C.muted) }

    init {
        addView(spin, FrameLayout.LayoutParams(22.dp, 22.dp, Gravity.CENTER))
        addView(msg, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        loading()
    }

    fun loading() { spin.visibility = VISIBLE; msg.visibility = GONE; visibility = VISIBLE }
    fun error(e: String) { spin.visibility = GONE; msg.text = L("$e · Retry", "$e · 点击重试"); msg.visibility = VISIBLE; visibility = VISIBLE }
    fun empty(s: String) { spin.visibility = GONE; msg.text = s; msg.visibility = VISIBLE; msg.isClickable = false; visibility = VISIBLE }
    fun done() { visibility = GONE }
}

@Suppress("unused") private val keep = LinearLayout::class
