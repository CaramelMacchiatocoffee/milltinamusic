package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Slider bar with a damped fill and no knob: the fill springs after the finger, the value follows the
 * fill (so what is shown is what is set), the bar stretches a little past either end and springs back,
 * and it thickens while held. Ticks on every step. A tap jumps on release. Fills from the right in RTL.
 */
@SuppressLint("ViewConstructor")
class DampSlider(
    ctx: Context,
    private val min: Float,
    private val max: Float,
    value: Float,
    private val step: Float = 1f,
    private val onChange: (Float) -> Unit,
) : View(ctx) {
    private var shown = norm(value)
    private var stretch = 0f
    private var thick = 0f
    private var emitted = snap(value)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var dragging = false

    private val shownHolder = FloatValueHolder(shown)
    private val fillAnim = SpringAnimation(shownHolder).apply {
        spring = SpringForce(shown).setStiffness(220f).setDampingRatio(0.86f)
        setMinimumVisibleChange(0.0005f)
        addUpdateListener { _, v, _ -> shown = v; emit(); invalidate() }
    }
    private val stretchHolder = FloatValueHolder(0f)
    private val stretchAnim = SpringAnimation(stretchHolder).apply {
        spring = SpringForce(0f).setStiffness(420f).setDampingRatio(0.5f)
        setMinimumVisibleChange(0.1f)
        addUpdateListener { _, v, _ -> stretch = v; invalidate() }
    }
    private val thickHolder = FloatValueHolder(0f)
    private val thickAnim = SpringAnimation(thickHolder).apply {
        spring = SpringForce(0f).setStiffness(600f).setDampingRatio(0.7f)
        setMinimumVisibleChange(0.002f)
        addUpdateListener { _, v, _ -> thick = v; invalidate() }
    }

    init { layoutParams = LinearLayout.LayoutParams(MATCH, 40.dp) }

    private fun norm(v: Float) = ((v - min) / (max - min)).coerceIn(0f, 1f)
    private fun snap(v: Float) = ((v / step).roundToInt() * step).coerceIn(min, max)
    private val pad get() = 2.dp.toFloat()
    private val trackW get() = (width - 2 * pad).coerceAtLeast(1f)
    private val rtl get() = layoutDirection == LAYOUT_DIRECTION_RTL
    /** Most the bar stretches past an end. */
    private val give get() = trackW * 0.04f

    private fun emit() {
        val v = snap(min + shown * (max - min))
        if (v != emitted) { emitted = v; haptic(); onChange(v) }
    }

    /** Finger x -> 0..1 along the bar (unclamped), mirrored in RTL. */
    private fun at(x: Float): Float { val f = (x - pad) / trackW; return if (rtl) 1f - f else f }

    private fun follow(x: Float) {
        val f = at(x)
        val over = if (f < 0f) f else if (f > 1f) f - 1f else 0f
        stretchAnim.cancel()
        stretch = if (over == 0f) 0f else Math.signum(over) * give * (1f - exp(-abs(over) * trackW / give / 3f))
        stretchHolder.value = stretch
        fillAnim.animateToFinalPosition(f.coerceIn(0f, 1f))
        invalidate()
    }

    private fun hold(on: Boolean) = thickAnim.animateToFinalPosition(if (on) 1f else 0f)

    // the page's swipe-back and the list's scroll must not take a drag that starts on the bar
    override fun canScrollHorizontally(direction: Int) = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x; dragging = false
                hold(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.x - downX) > slop) dragging = true
                if (dragging) follow(e.x)
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) follow(e.x)
                release()
            }
            MotionEvent.ACTION_CANCEL -> release()
        }
        return true
    }

    private fun release() {
        dragging = false
        hold(false)
        stretchHolder.value = stretch
        stretchAnim.animateToFinalPosition(0f)
    }

    override fun onDraw(canvas: Canvas) {
        val h0 = 6.dp; val h1 = 12.dp
        val squeeze = 1f - 0.3f * (abs(stretch) / give.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val th = (h0 + (h1 - h0) * thick) * squeeze
        val cy = height / 2f
        var l = pad; var r = pad + trackW
        if (stretch > 0) r += stretch else l += stretch
        canvas.save()
        if (rtl) canvas.scale(-1f, 1f, width / 2f, 0f)
        val rad = Look.r(r - l, th)
        track.color = C.surface
        canvas.drawRoundRect(l, cy - th / 2, r, cy + th / 2, rad, rad, track)
        val fx = if (stretch > 0) r else pad + trackW * shown
        if (stretch > 0 || fx > pad + 0.5f) {
            fill.color = C.fg
            canvas.save()
            canvas.clipRect(l, 0f, fx, height.toFloat())
            canvas.drawRoundRect(l, cy - th / 2, r, cy + th / 2, rad, rad, fill)
            canvas.restore()
        }
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        fillAnim.cancel(); stretchAnim.cancel(); thickAnim.cancel()
        super.onDetachedFromWindow()
    }
}

