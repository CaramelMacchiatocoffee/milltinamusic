package com.blatant.music

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import kotlin.math.min

/**
 * App-wide corner radius (Settings > Corner radius). 0 = square, the default.
 * Shapes read it when they draw, so a change shows at once after [refresh].
 */
object Look {
    const val MAX = 24f

    var corner: Float = MusicApp.prefs.getFloat("corner", 0f)
        private set

    val px: Float get() = corner * density

    /** Radius for a w x h shape, never more than half its short side. */
    fun r(w: Float, h: Float, scale: Float = 1f): Float = min(px * scale, min(w, h) / 2f).coerceAtLeast(0f)

    fun setCorner(dp: Float, root: View?) {
        if (dp == corner) return
        corner = dp
        MusicApp.prefs.edit().putFloat("corner", dp).apply()
        root?.let { refresh(it) }
    }

    /** Redraws every shape on screen (outlines and custom drawing). */
    fun refresh(v: View) {
        v.invalidateOutline()
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) refresh(v.getChildAt(i))
    }
}

/** Views kept in a list's cache miss [Look.refresh]; they catch up when they come back on screen. */
private val catchUp = object : View.OnAttachStateChangeListener {
    override fun onViewAttachedToWindow(v: View) { v.invalidateOutline(); v.invalidate() }
    override fun onViewDetachedFromWindow(v: View) {}
}

private class LookOutline(private val scale: Float, private val topOnly: Boolean) : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        val w = view.width; val h = view.height
        val r = Look.r(w.toFloat(), if (topOnly) w.toFloat() else h.toFloat(), scale)
        // top only: the bottom corners sit below the view, out of sight
        outline.setRoundRect(0, 0, w, if (topOnly) h + r.toInt() + 1 else h, r)
    }
}

/** Clips the view (and its children / image) to the corner radius. For images, glass and panels. */
fun <T : View> T.lookClip(scale: Float = 1f, topOnly: Boolean = false): T {
    outlineProvider = LookOutline(scale, topOnly)
    clipToOutline = true
    removeOnAttachStateChangeListener(catchUp)
    addOnAttachStateChangeListener(catchUp)
    return this
}

/** Filled (and optionally outlined) rounded background. For buttons, pills, chips, bubbles. */
class LookBg(var color: Int, var stroke: Int = 0, private val scale: Float = 1f, private val strokeW: Float = 1f) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = Look.r(b.width().toFloat(), b.height().toFloat(), scale)
        if (color != 0) {
            p.style = Paint.Style.FILL; p.color = color
            canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, p)
        }
        if (stroke != 0) {
            p.style = Paint.Style.STROKE; p.strokeWidth = strokeW; p.color = stroke
            val i = strokeW / 2
            canvas.drawRoundRect(b.left + i, b.top + i, b.right - i, b.bottom - i, (r - i).coerceAtLeast(0f), (r - i).coerceAtLeast(0f), p)
        }
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

fun <T : View> T.lookBg(color: Int, stroke: Int = 0, scale: Float = 1f, strokeW: Float = 1f): T {
    background = LookBg(color, stroke, scale, strokeW)
    removeOnAttachStateChangeListener(catchUp)
    addOnAttachStateChangeListener(catchUp)
    return this
}
