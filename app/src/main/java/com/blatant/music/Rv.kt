package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EdgeEffect
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * RecyclerView with rubber-band overscroll (springs at the ends like ColorOS lists): the list
 * follows the finger past either end with growing resistance, springs home on release, and a
 * fling that hits an end carries on into a damped bounce. Optional pull-to-refresh holds it open.
 */
@SuppressLint("ViewConstructor")
class Rv(ctx: Context, val vertical: Boolean = true) : RecyclerView(ctx) {
    private var last = 0f
    private var dragging = false
    private var home: SpringAnimation? = null
    var onRefresh: (() -> Unit)? = null
    var onPull: ((Float) -> Unit)? = null
    var refreshing = false
        private set
    private val hold = 56.dp.toFloat()
    private val trigger = 76.dp.toFloat()

    private val prop: DynamicAnimation.ViewProperty get() = if (vertical) DynamicAnimation.TRANSLATION_Y else DynamicAnimation.TRANSLATION_X
    private var shift: Float
        get() = if (vertical) translationY else translationX
        set(v) { if (vertical) translationY = v else translationX = v; onPull?.invoke(v) }

    init {
        overScrollMode = OVER_SCROLL_ALWAYS
        layoutManager = LinearLayoutManager(ctx, if (vertical) VERTICAL else HORIZONTAL, false)
        edgeEffectFactory = object : EdgeEffectFactory() {
            override fun createEdgeEffect(view: RecyclerView, direction: Int): EdgeEffect = object : EdgeEffect(view.context) {
                override fun onPull(deltaDistance: Float) {}
                override fun onPull(deltaDistance: Float, displacement: Float) {}
                override fun onRelease() {}
                override fun onAbsorb(velocity: Int) {
                    if (dragging) return
                    // lists that pull to refresh keep their top still
                    if (direction == DIRECTION_TOP && onRefresh != null) return
                    val sign = if (direction == DIRECTION_TOP || direction == DIRECTION_LEFT) 1f else -1f
                    kick(sign * velocity * 0.22f)
                }
                override fun draw(canvas: Canvas) = false
                override fun isFinished() = true
            }
        }
        itemAnimator = null
        clipToPadding = false
    }

    private fun kick(v: Float) {
        home?.cancel()
        home = SpringAnimation(this, prop, 0f).apply {
            spring.stiffness = 260f; spring.dampingRatio = 0.86f
            setStartVelocity(v)
            addUpdateListener { _, value, _ -> onPull?.invoke(value) }
            start()
        }
    }

    private fun settle(to: Float) {
        home?.cancel()
        home = SpringAnimation(this, prop, to).apply {
            spring.stiffness = 420f; spring.dampingRatio = 0.92f
            addUpdateListener { _, value, _ -> onPull?.invoke(value) }
            start()
        }
    }

    private fun canBack() = if (vertical) canScrollVertically(-1) else canScrollHorizontally(-1)
    private fun canFwd() = if (vertical) canScrollVertically(1) else canScrollHorizontally(1)

    /**
     * How far a pull-to-refresh list is pulled down at its top. The list itself does not move (only
     * the spinner shows it), as the Flutter app's RefreshIndicator did.
     */
    private var pull = 0f
    private var pullAnim: android.animation.ValueAnimator? = null

    private fun setPull(v: Float) {
        pull = v
        onPull?.invoke(v)
    }

    private fun animPull(to: Float) {
        pullAnim?.cancel()
        pullAnim = android.animation.ValueAnimator.ofFloat(pull, to).apply {
            duration = 260
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setPull(it.animatedValue as Float) }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val pos = if (vertical) e.rawY else e.rawX
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { last = pos; dragging = true; home?.cancel(); pullAnim?.cancel() }
            MotionEvent.ACTION_MOVE -> {
                val d = pos - last
                last = pos
                if (vertical && onRefresh != null && shift == 0f && (pull > 0f || (d > 0 && !canBack()))) {
                    val size = height.coerceAtLeast(1).toFloat()
                    setPull(if (d > 0) pull + d * resist(pull, size) else max(0f, pull + d))
                    // the list stays where it is while the spinner is pulled
                    if (pull > 0f) return true
                }
                val t = shift
                val size = (if (vertical) height else width).coerceAtLeast(1).toFloat()
                var nt = t
                if (t > 0f) nt = if (d > 0) t + d * resist(t, size) else max(0f, t + d)
                else if (t < 0f) nt = if (d < 0) t + d * resist(-t, size) else min(0f, t + d)
                else if (d > 0 && !canBack()) nt = d * resist(0f, size)
                else if (d < 0 && !canFwd()) nt = d * resist(0f, size)
                if (nt != t) shift = nt
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dragging = false; release() }
        }
        return super.onTouchEvent(e)
    }

    // vertical lists: a swipe that starts on a sideways row (shelves) only becomes a scroll when clearly vertical
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var sx0 = 0f
    private var sy0 = 0f
    private var leanX = false
    private var decided = 0

    private fun sidewaysUnder(v: View, x: Float, y: Float): Boolean {
        if (v !== this && v is RecyclerView && v.layoutManager?.canScrollHorizontally() == true) return true
        if (v !== this && v is android.widget.HorizontalScrollView) return true
        if (v is ViewGroup) for (i in v.childCount - 1 downTo 0) {
            val c = v.getChildAt(i)
            if (c.visibility != VISIBLE) continue
            val cx = x + v.scrollX - c.left - c.translationX
            val cy = y + v.scrollY - c.top - c.translationY
            if (cx >= 0 && cy >= 0 && cx < c.width && cy < c.height && sidewaysUnder(c, cx, cy)) return true
        }
        return false
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            last = if (vertical) e.rawY else e.rawX; dragging = true; home?.cancel()
            sx0 = e.x; sy0 = e.y; decided = 0
            leanX = vertical && sidewaysUnder(this, e.x, e.y)
        }
        if (e.actionMasked == MotionEvent.ACTION_MOVE) {
            last = if (vertical) e.rawY else e.rawX
            if (leanX) {
                val ax = abs(e.x - sx0); val ay = abs(e.y - sy0)
                if (decided == 0 && ax * ax + ay * ay > slop * slop * 0.56f) decided = if (ay > ax * 1.5f) 1 else 2
                else if (decided == 2 && ay > slop * 3 && ay > ax * 2f) decided = 1
                if (decided != 1) return false
            }
        }
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { dragging = false; if (shift != 0f) release() }
        return super.onInterceptTouchEvent(e)
    }

    private fun resist(t: Float, size: Float) = 0.55f * (1f - min(t / (size * 0.6f), 0.92f))

    private fun release() {
        if (pull > 0f) {
            if (pull >= trigger && !refreshing) {
                refreshing = true
                haptic()
                onRefresh?.invoke()
                animPull(hold)
            } else animPull(if (refreshing) hold else 0f)
            return
        }
        val t = shift
        if (t == 0f) return
        settle(0f)
    }

    fun refreshDone() {
        if (!refreshing) return
        refreshing = false
        if (!dragging) animPull(0f)
    }

    fun firstVisible(): Int = (layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: -1
    fun lastVisible(): Int = (layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition() ?: -1

    /** Scroll offset from the top, for lists whose first rows are on screen. */
    fun offsetY(): Int = computeVerticalScrollOffset()
}

/** The spinner that shows above a pulled list (the Flutter RefreshIndicator's place). */
fun Rv.withPullSpinner(host: FrameLayout, top: () -> Int) {
    val s = context.spinner(20)
    host.addView(s, FrameLayout.LayoutParams(20.dp, 20.dp, android.view.Gravity.CENTER_HORIZONTAL))
    s.alpha = 0f
    onPull = { t ->
        s.alpha = (t / 56.dp).coerceIn(0f, 1f)
        s.translationY = top() + t / 2 - 10.dp
    }
}

/** A row of a page list: its view type, how to make the view, and how to fill it. */
abstract class Item(val type: Int) {
    abstract fun create(parent: ViewGroup): View
    open fun bind(v: View, pos: Int) {}
    open val stableId: Long = NO_ID
    companion object { const val NO_ID = RecyclerView.NO_ID }
}

/** One-off rows with a view made once (headers, buttons). */
class ViewItem(type: Int, private val make: (ViewGroup) -> View, private val fill: ((View) -> Unit)? = null) : Item(type) {
    override fun create(parent: ViewGroup) = make(parent)
    override fun bind(v: View, pos: Int) { fill?.invoke(v) }
}

class Holder(v: View) : RecyclerView.ViewHolder(v)

class Items : RecyclerView.Adapter<Holder>() {
    var items: List<Item> = emptyList()
        private set
    private val proto = HashMap<Int, Item>()

    @SuppressLint("NotifyDataSetChanged")
    fun set(list: List<Item>) {
        items = list
        for (i in list) proto.putIfAbsent(i.type, i)
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size
    override fun getItemViewType(position: Int) = items[position].type
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = (items.firstOrNull { it.type == viewType } ?: proto[viewType]!!).create(parent)
        if (v.layoutParams == null || v.layoutParams !is RecyclerView.LayoutParams) {
            val lp = v.layoutParams
            v.layoutParams = RecyclerView.LayoutParams(lp?.width ?: MATCH, lp?.height ?: WRAP)
        }
        return Holder(v)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) = items[position].bind(holder.itemView, position)
}
