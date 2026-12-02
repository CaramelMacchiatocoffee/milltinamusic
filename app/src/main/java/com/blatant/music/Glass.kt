package com.blatant.music

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout

/**
 * Liquid glass for plain Views.
 *
 * GlassRoot records its first child (the content) into one RenderNode and draws that node; the other
 * children are overlays. A GlassView among the overlays draws the same node again, offset to where it
 * sits, through blur + an AGSL lens (edge refraction, a movable magnifying lens, light dispersion,
 * rim highlight). The content's display lists are reused, nothing is re-recorded per frame, and a
 * GlassView only samples content it is not part of, so there is no feedback loop.
 */
open class GlassRoot(ctx: Context) : FrameLayout(ctx) {
    val backdrop = RenderNode("backdrop")
    private val glasses = ArrayList<GlassView>()

    fun register(g: GlassView) { if (!glasses.contains(g)) glasses += g }
    fun unregister(g: GlassView) { glasses -= g }

    override fun dispatchDraw(canvas: Canvas) {
        val content = if (childCount > 0) getChildAt(0) else null
        if (content == null || !canvas.isHardwareAccelerated) { super.dispatchDraw(canvas); return }
        backdrop.setPosition(0, 0, width, height)
        val rc = backdrop.beginRecording(width, height)
        rc.drawColor(C.bg)
        drawChild(rc, content, drawingTime)
        backdrop.endRecording()
        canvas.drawRenderNode(backdrop)
        // each overlay in its own Z section: elevation shadows get drawn (ViewGroup does this,
        // a plain drawChild does not), and the overlays keep their child order
        for (i in 1 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.VISIBLE || c.animation != null) {
                canvas.enableZ()
                drawChild(canvas, c, drawingTime)
                canvas.disableZ()
            }
        }
    }
}

open class GlassView(ctx: Context) : FrameLayout(ctx) {
    private val node = RenderNode("glass")
    private val shader: RuntimeShader? = lensShader()
    private var root: GlassRoot? = null
    private var ox = Int.MIN_VALUE
    private var oy = Int.MIN_VALUE
    private val loc = IntArray(2)
    private val rloc = IntArray(2)
    private val margin = 28.dp

    /** 0..1 how much of the content shows through the tint. */
    var tint: Int = 0
    var blur = 7f.dpf
    var edge = 14f.dpf
    var depth = 10f.dpf
    var dispersion = 0.25f
    var saturation = 1.5f
    var radius = 0f
    /** Follow the app corner radius (Settings) instead of [radius]. */
    /** Follow Settings > Corner radius: the pane (and what is in it) is clipped to it. */
    var rounded = false
        set(v) { field = v; if (v) lookClip(); invalidate() }
    /** Corner radius of the movable lens (tab block). */
    var lensRadius = 0f
    var rim = true
    /** Still glass: tint only, no sampling (over video, or while hidden). */
    var still = false
        set(v) { field = v; invalidate() }

    // movable lens (tab block, finger) in view coordinates
    var lensL = 0f; var lensT = 0f; var lensR = 0f; var lensB = 0f
    var lensMag = 0f
        set(v) { field = v; invalidate() }

    private val tintPaint = Paint()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pre = ViewTreeObserver.OnPreDrawListener {
        val r = root
        if (r != null && !still) {
            getLocationInWindow(loc); r.getLocationInWindow(rloc)
            val x = loc[0] - rloc[0]; val y = loc[1] - rloc[1]
            if (x != ox || y != oy) invalidate()
        }
        true
    }

    init {
        setWillNotDraw(false)
        tint = defaultTint()
    }

    open fun defaultTint() = if (isDark) 0x8C141414.toInt() else 0x99FFFFFF.toInt()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        var p = parent
        while (p != null && p !is GlassRoot) p = p.parent
        root = p as? GlassRoot
        root?.register(this)
        viewTreeObserver.addOnPreDrawListener(pre)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(pre)
        root?.unregister(this)
        root = null
        super.onDetachedFromWindow()
    }

    fun setLens(l: Float, t: Float, r: Float, b: Float, mag: Float) {
        lensL = l; lensT = t; lensR = r; lensB = b; lensMag = mag
    }

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        if (w == 0 || h == 0) return
        val rr = if (rounded) Look.r(w.toFloat(), h.toFloat()) else radius
        val r = root
        if (!still && !paused && r != null && canvas.isHardwareAccelerated) {
            getLocationInWindow(loc); r.getLocationInWindow(rloc)
            ox = loc[0] - rloc[0]; oy = loc[1] - rloc[1]
            val m = margin
            node.setPosition(0, 0, w + 2 * m, h + 2 * m)
            val blurFx = RenderEffect.createBlurEffect(blur.coerceAtLeast(1f), blur.coerceAtLeast(1f), Shader.TileMode.CLAMP)
            val lens = shader?.let { sh ->
                try {
                    sh.setFloatUniform("size", (w + 2 * m).toFloat(), (h + 2 * m).toFloat())
                    sh.setFloatUniform("rect", m.toFloat(), m.toFloat(), (m + w).toFloat(), (m + h).toFloat())
                    sh.setFloatUniform("radius", rr)
                    sh.setFloatUniform("lensR", lensRadius)
                    sh.setFloatUniform("edge", edge)
                    sh.setFloatUniform("depth", depth)
                    sh.setFloatUniform("disp", dispersion)
                    sh.setFloatUniform("sat", saturation)
                    sh.setFloatUniform("lens", m + lensL, m + lensT, m + lensR, m + lensB)
                    sh.setFloatUniform("lensMag", lensMag)
                    sh.setFloatUniform("dark", if (isDark) 1f else 0f)
                    RenderEffect.createRuntimeShaderEffect(sh, "content")
                } catch (e: Exception) { if (!warned) { warned = true; log("glass", "lens uniforms failed: $e") }; null }
            }
            node.setRenderEffect(if (lens != null) RenderEffect.createChainEffect(lens, blurFx) else blurFx)
            val rc = node.beginRecording()
            rc.translate((m - ox).toFloat(), (m - oy).toFloat())
            rc.drawRenderNode(r.backdrop)
            node.endRecording()
            canvas.save()
            canvas.clipRect(0, 0, w, h)
            canvas.translate(-m.toFloat(), -m.toFloat())
            canvas.drawRenderNode(node)
            canvas.restore()
        }
        tintPaint.color = tint
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), tintPaint)
        if (rim) {
            val hl = if (isDark) 0x40FFFFFF else 0xB0FFFFFF.toInt()
            rimPaint.strokeWidth = 1f.dpf
            rimPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(hl, 0x00FFFFFF, if (isDark) 0x14FFFFFF else 0x18000000), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, rr, rr, rimPaint)
        }
    }

    companion object {
        private var warned = false
        private var broken = false

        /**
         * No sampling anywhere (tint only): set while a page with a GL surface (the skin on
         * Heartbeat / Roaming) is on top, since drawing the content again elsewhere for the
         * glass would also move that surface.
         */
        var paused = false

        /** Null (plain blur) if this GPU's AGSL compiler rejects the lens. */
        fun lensShader(): RuntimeShader? {
            if (broken) return null
            return try { RuntimeShader(LENS) } catch (e: Exception) {
                broken = true
                log("glass", "lens shader failed, blur only: ${e.message?.take(400)}")
                null
            }
        }

        const val LENS = """
uniform shader content;
uniform float2 size;
uniform float4 rect;
uniform float radius;
uniform float edge;
uniform float depth;
uniform float disp;
uniform float sat;
uniform float4 lens;
uniform float lensMag;
uniform float lensR;
uniform float dark;

float box(float2 p, float2 c, float2 b, float r) {
    float2 q = abs(p - c) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float2 nrm(float2 p, float2 c, float2 b, float r) {
    float e = 1.0;
    float dx = box(p + float2(e, 0.0), c, b, r) - box(p - float2(e, 0.0), c, b, r);
    float dy = box(p + float2(0.0, e), c, b, r) - box(p - float2(0.0, e), c, b, r);
    float2 g = float2(dx, dy);
    float l = length(g);
    return l > 0.0001 ? g / l : float2(0.0, 0.0);
}

half4 main(float2 p) {
    float2 c = (rect.xy + rect.zw) * 0.5;
    float2 b = (rect.zw - rect.xy) * 0.5;
    float d = box(p, c, b, radius);
    if (d > 1.0 || p.x > size.x + 1.0) return content.eval(p);
    float2 n = nrm(p, c, b, radius);
    float t = clamp(1.0 + d / edge, 0.0, 1.0);
    float k = t * t * (3.0 - 2.0 * t);
    k = k * k;
    float2 off = -n * depth * k;
    float spec = 0.0;

    if (lensMag > 0.001) {
        float2 lc = (lens.xy + lens.zw) * 0.5;
        float2 lb = max((lens.zw - lens.xy) * 0.5, float2(1.0, 1.0));
        float lr = min(lensR, min(lb.x, lb.y));
        float ld = box(p, lc, lb, lr);
        if (ld < 0.0) {
            float le = min(lb.x, lb.y) * 0.6;
            float lt = clamp(1.0 + ld / le, 0.0, 1.0);
            float2 ln = nrm(p, lc, lb, lr);
            off += (lc - p) * (0.12 * lensMag) - ln * (depth * 0.9 * lensMag) * lt * lt;
            spec += lt * lt * lt * 0.18 * lensMag;
        }
    }

    half4 col;
    if (disp > 0.001) {
        half4 cg = content.eval(p + off);
        col = half4(content.eval(p + off * (1.0 + disp)).r, cg.g, content.eval(p + off * (1.0 - disp)).b, cg.a);
    } else {
        col = content.eval(p + off);
    }
    half lum = dot(col.rgb, half3(0.2126, 0.7152, 0.0722));
    col.rgb = mix(half3(lum), col.rgb, half(sat));
    float lit = 0.5 + 0.5 * dot(n, normalize(float2(-0.55, -0.83)));
    spec += k * k * lit * (dark > 0.5 ? 0.22 : 0.35);
    col.rgb = clamp(col.rgb + half3(spec), half3(0.0), half3(1.0));
    return col;
}
"""
    }
}

/** Liquid glass pane that only shows its tint (no sampling) - over playing video, or under a solid sheet. */
fun GlassView.stillFace(on: Boolean) { still = on }

fun View.findGlassRoot(): GlassRoot? {
    var p: Any? = this
    while (p != null) {
        if (p is GlassRoot) return p
        p = (p as? View)?.parent
    }
    return null
}

fun ViewGroup.addGlass(g: GlassView, lp: ViewGroup.LayoutParams) = addView(g, lp)
