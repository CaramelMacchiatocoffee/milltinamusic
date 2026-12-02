package com.blatant.music

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.HorizontalScrollView
import kotlin.math.abs

/**
 * Pinterest's top tabs ("All", boards; "Pins", "Boards"): the picked one sits on a dark pill.
 * The pill slides over with an overshoot and squashes on the way, a faint pill follows a pressed finger.
 * Scrolls sideways when the labels don't fit; follows RTL.
 */
@SuppressLint("ViewConstructor")
class SlideTabs(ctx: Context, labels: List<String>, selected: Int = 0, private val size: Float = 15f, private val onSelect: (Int) -> Unit) : HorizontalScrollView(ctx) {
    var labels: List<String> = labels
        private set
    var selected = selected
        private set
    private val strip = Strip(ctx)

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(strip, LayoutParams(WRAP, MATCH))
    }

    fun setLabels(l: List<String>, sel: Int = selected.coerceAtMost(l.size - 1)) {
        labels = l; selected = sel.coerceAtLeast(0)
        strip.snap()
        strip.requestLayout(); strip.invalidate()
    }

    fun select(i: Int) {
        if (i == selected || i !in labels.indices) return
        strip.moveTo(i)
        selected = i
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class Strip(ctx: Context) : View(ctx) {
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size * resources.displayMetrics.scaledDensity }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val padX = 14.dp.toFloat()
        private val gap = 4.dp.toFloat()
        private var starts = FloatArray(0)
        private var widths = FloatArray(0)
        private var blockL = -1f
        private var blockW = 0f
        private var sx = 1f
        private var sy = 1f
        private var slide: ValueAnimator? = null
        private var squish: ValueAnimator? = null
        private var press = -1
        private var pressA = 0f
        private var downX = 0f
        private var downY = 0f
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

        private val rtl get() = layoutDirection == LAYOUT_DIRECTION_RTL

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            starts = FloatArray(labels.size); widths = FloatArray(labels.size)
            var x = 8.dp.toFloat()
            text.typeface = Typeface.DEFAULT_BOLD
            for (i in labels.indices) {
                widths[i] = text.measureText(labels[i]) + padX * 2
                starts[i] = x
                x += widths[i] + gap
            }
            val total = (x - gap + 8.dp).toInt()
            setMeasuredDimension(maxOf(total, 0), MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: 44.dp)
        }

        /** Reading-order start mirrored in RTL. */
        private fun left(i: Int): Float = if (!rtl) starts[i] else width - starts[i] - widths[i]

        fun snap() { blockL = -1f; slide?.cancel(); squish?.cancel(); sx = 1f; sy = 1f }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (selected in labels.indices && (blockL < 0 || changed)) { blockL = left(selected); blockW = widths[selected] }
        }

        fun moveTo(i: Int) {
            if (i !in labels.indices) return
            val fl = blockL; val fw = blockW
            val tl = left(i); val tw = widths[i]
            slide?.cancel()
            slide = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 600
                interpolator = PathInterpolator(0.34f, 1.36f, 0.64f, 1f)
                addUpdateListener { val k = it.animatedValue as Float; blockL = fl + (tl - fl) * k; blockW = fw + (tw - fw) * k; invalidate() }
                start()
            }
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
            // keep the picked tab in view
            val target = (left(i) + tw / 2 - this@SlideTabs.width / 2f).toInt()
            this@SlideTabs.smoothScrollTo(target.coerceAtLeast(0), 0)
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            val ph = 30.dp.toFloat()
            val cy = h / 2
            if (press >= 0 && pressA > 0f && press != selected) {
                fill.color = C.surface; fill.alpha = (255 * pressA).toInt()
                val l = left(press); val r = Look.r(widths[press], ph)
                canvas.drawRoundRect(l, cy - ph / 2, l + widths[press], cy + ph / 2, r, r, fill)
            }
            if (blockL >= 0 && selected in labels.indices) {
                fill.color = C.fg; fill.alpha = 255
                val w = blockW * sx; val bh = ph * sy
                val cx = blockL + blockW / 2
                val r = Look.r(w, bh)
                canvas.drawRoundRect(cx - w / 2, cy - bh / 2, cx + w / 2, cy + bh / 2, r, r, fill)
            }
            val fm = text.fontMetrics
            val base = cy - (fm.ascent + fm.descent) / 2
            for (i in labels.indices) {
                val l = left(i)
                // the label is inverted where the pill covers it
                val covered = blockL >= 0 && abs((l + widths[i] / 2) - (blockL + blockW / 2)) < widths[i] / 2
                text.color = if (covered) C.bg else C.fg
                text.typeface = Typeface.DEFAULT_BOLD
                canvas.drawText(labels[i], l + padX, base, text)
            }
        }

        private fun cellAt(x: Float): Int { for (i in labels.indices) { val l = left(i); if (x >= l && x < l + widths[i]) return i }; return -1 }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; press = cellAt(e.x); fadePress(1f) }
                MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) fadePress(0f)
                MotionEvent.ACTION_UP -> {
                    val i = cellAt(e.x)
                    fadePress(0f)
                    if (abs(e.x - downX) <= slop && i >= 0) {
                        haptic()
                        if (i != selected) { moveTo(i); selected = i }
                        onSelect(i)
                    }
                }
                MotionEvent.ACTION_CANCEL -> fadePress(0f)
            }
            return true
        }

        private var pressAnim: ValueAnimator? = null
        private fun fadePress(to: Float) {
            pressAnim?.cancel()
            pressAnim = ValueAnimator.ofFloat(pressA, to).apply { duration = 160; addUpdateListener { pressA = it.animatedValue as Float; invalidate() }; start() }
        }
    }
}
