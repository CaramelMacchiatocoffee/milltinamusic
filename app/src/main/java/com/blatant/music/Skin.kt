package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * The player decoration (播放页装扮) the user wears in the official app: 梵高星空. Its parts
 * come from the official app's own skin files (aio_material/blackAnim/1886002), drawn here in the
 * order the skin lists them, bottom first:
 *  - the sky: a still (bg1.png) under the moving Starry Night (bg.mp4), width-fit from the top,
 *    sharpened by a high-pass on green like the skin's shader;
 *  - the blue glass disc (disc.png), breathing, under a teal swirl ring (disc1.png) that turns
 *    with the album cover cut round in the middle; a new cover slides in over 0.5 s;
 *  - the cypress and the village (cover.mp4: colour on the right half, matte on the left),
 *    in front of the lower part of the disc, so it rises behind them;
 *  - a dark fade to the bottom (mask.png) for the controls, a blue fade at the top (top.png);
 *  - a small framed painting (base.png) hanging on a string by the disc, which swings when tapped.
 */
@SuppressLint("ViewConstructor")
class StarrySkin(ctx: Context) : GLSurfaceView(ctx), GLSurfaceView.Renderer {
    @Volatile private var w = 1
    @Volatile private var h = 1

    // state set from the main thread, read on the GL thread
    @Volatile var playing = false
    @Volatile private var discAlphaTarget = 1f
    @Volatile private var pendingCover: Bitmap? = null
    @Volatile private var coverDir = 1
    @Volatile private var swingAt = 0L
    @Volatile private var shownAt = 0L
    @Volatile var active = false
        private set

    // GL-thread state
    private var progTex = 0
    private var progBg = 0
    private var progLand = 0
    private val tex = HashMap<String, Int>()
    private var coverTex = 0
    private var oldCoverTex = 0
    private var swapStart = 0L
    private var hasCover = false
    private var angle = 0f
    private var lastFrame = 0L
    private var discAlpha = 1f
    private var bgOes = 0
    private var landOes = 0
    private var bgSt: SurfaceTexture? = null
    private var landSt: SurfaceTexture? = null
    private var bgPlayer: MediaPlayer? = null
    private var landPlayer: MediaPlayer? = null
    @Volatile private var bgReady = false
    @Volatile private var landReady = false
    private val stm = FloatArray(16)
    private val proj = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        // x, y (centred unit square), u, v (v = 0 at the top)
        put(floatArrayOf(-0.5f, -0.5f, 0f, 0f, 0.5f, -0.5f, 1f, 0f, -0.5f, 0.5f, 0f, 1f, 0.5f, 0.5f, 1f, 1f))
        position(0)
    }

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true
    }

    // MARK: main thread

    private var lastRequest = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            if (!active) return
            // about 30 frames a second: the videos run at 25
            if (t - lastRequest >= 30_000_000L) { lastRequest = t; requestRender() }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (active) return
        active = true
        onResume()
        queueEvent { bgPlayer?.takeIf { bgReady }?.start(); landPlayer?.takeIf { landReady }?.start() }
        Choreographer.getInstance().postFrameCallback(frame)
    }

    fun stop() {
        if (!active) return
        active = false
        Choreographer.getInstance().removeFrameCallback(frame)
        queueEvent { runCatching { bgPlayer?.pause(); landPlayer?.pause() } }
        onPause()
    }

    /** The page opened: the disc grows in from 85 % and rises 230 px like the skin's shaders. */
    fun shown() { shownAt = SystemClock.uptimeMillis() }

    fun lyrics(on: Boolean) { discAlphaTarget = if (on) 0f else 1f }

    fun swing() { swingAt = SystemClock.uptimeMillis() }

    /** A new album cover; [dir] +1 for a later song (slides in from the end), -1 for an earlier one. */
    fun cover(b: Bitmap?, dir: Int) {
        coverDir = dir
        lastCover = b
        if (b == null) clearCover = true else pendingCover = b
        requestRender()
    }

    /** No song: the disc goes empty. */
    @Volatile private var clearCover = false

    @Volatile private var lastCover: Bitmap? = null

    /** The painting's box on screen, for taps. */
    fun frameRect(): android.graphics.RectF {
        val fw = w * 0.15f
        return android.graphics.RectF(w * 0.84f - fw / 2, frameTop(), w * 0.84f + fw / 2, frameTop() + fw * 1.05f)
    }

    private fun discCy() = h * 0.35f
    private fun discR() = w * 0.39f
    private fun frameTop() = discCy() - discR() * 0.95f

    fun release() {
        stop()
        queueEvent {
            runCatching { bgPlayer?.release() }; runCatching { landPlayer?.release() }
            bgPlayer = null; landPlayer = null
            bgSt?.release(); landSt?.release()
        }
    }

    // MARK: GL thread

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // A new context (the view was taken off the screen and put back): everything GL is gone,
        // the videos still hold the old surfaces.
        runCatching { bgPlayer?.release() }; runCatching { landPlayer?.release() }
        bgPlayer = null; landPlayer = null
        runCatching { bgSt?.release() }; runCatching { landSt?.release() }
        whiteTex = 0
        progTex = program(VS, FS_TEX)
        progBg = program(VS_OES, FS_BG)
        progLand = program(VS_OES, FS_LAND)
        tex.clear()
        for (n in listOf("bg1", "disc", "disc1", "mask", "top", "base")) tex[n] = load("skin/starry/$n.png")
        coverTex = 0; oldCoverTex = 0; hasCover = false
        // the album cover again, without a slide
        if (pendingCover == null) lastCover?.let { pendingCover = it; swapStart = 0L }
        bgOes = oes(); landOes = oes()
        bgSt = SurfaceTexture(bgOes).also { it.setOnFrameAvailableListener { requestRender() } }
        landSt = SurfaceTexture(landOes).also { it.setOnFrameAvailableListener { requestRender() } }
        bgReady = false; landReady = false
        bgPlayer = video("skin/starry/bg.mp4", bgSt!!) { bgReady = true }
        landPlayer = video("skin/starry/cover.mp4", landSt!!) { landReady = true }
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun video(asset: String, st: SurfaceTexture, ready: () -> Unit): MediaPlayer? = try {
        val afd = context.assets.openFd(asset)
        MediaPlayer().apply {
            setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            setSurface(Surface(st))
            isLooping = true
            setVolume(0f, 0f)
            setOnPreparedListener { ready(); if (active) it.start() }
            prepareAsync()
        }
    } catch (e: Exception) {
        log("skin", "$asset: $e")
        null
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        GLES20.glViewport(0, 0, width, height)
        Matrix.orthoM(proj, 0, 0f, width.toFloat(), height.toFloat(), 0f, -1f, 1f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1000f).coerceAtMost(0.1f)
        lastFrame = now
        if (playing) angle = (angle + dt * 18f) % 360f
        discAlpha += (discAlphaTarget - discAlpha) * (dt * 8f).coerceAtMost(1f)
        if (clearCover) {
            clearCover = false
            pendingCover = null
            if (coverTex != 0) GLES20.glDeleteTextures(1, intArrayOf(coverTex), 0)
            if (oldCoverTex != 0) GLES20.glDeleteTextures(1, intArrayOf(oldCoverTex), 0)
            coverTex = 0; oldCoverTex = 0; hasCover = false
        }
        pendingCover?.let { b ->
            pendingCover = null
            if (hasCover) { if (oldCoverTex != 0) GLES20.glDeleteTextures(1, intArrayOf(oldCoverTex), 0); oldCoverTex = coverTex; swapStart = now } else swapStart = 0L
            coverTex = upload(b)
            hasCover = true
        }
        runCatching { if (bgReady) bgSt?.updateTexImage() }
        runCatching { if (landReady) landSt?.updateTexImage() }

        GLES20.glClearColor(0.07f, 0.09f, 0.12f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val W = w.toFloat(); val H = h.toFloat()

        // the sky
        tex["bg1"]?.let { drawTex(it, W / 2, W * 1559f / 720f / 2, W, W * 1559f / 720f, 0f, 1f, false) }
        if (bgReady) {
            bgSt?.getTransformMatrix(stm)
            drawOes(progBg, bgOes, W / 2, W, W, W * 2f, 720f, 1440f)
        }

        // the disc, entering from 85 % and 230 px lower when the page opens
        val enter = ease(((now - shownAt) / 450f).coerceIn(0f, 1f))
        val scaleV = 0.85f + 0.15f * enter
        val cx = W / 2
        val cy = discCy() + (1 - enter) * 230f * (H / 2338f)
        val r = discR() * scaleV
        val a = discAlpha
        if (a > 0.01f) {
            val breathe = if (playing) 0.85f + 0.15f * (0.5f + 0.5f * sin(now / 1000.0 * 2 * PI / 2.4).toFloat()) else 0.85f
            tex["disc"]?.let { drawTex(it, cx, cy, 2 * r, 2 * r, 0f, a * breathe, false) }
            tex["disc1"]?.let { drawTex(it, cx, cy, 2 * r, 2 * r, angle, a, true) }
            // the cover: a new one slides in from the side, the old one out, eased like the skin's bezier
            val coverD = 2 * r * 0.62f
            val k = if (swapStart == 0L) 1f else ((now - swapStart) / 500f).coerceIn(0f, 1f)
            val e = ease(k)
            if (k < 1f && oldCoverTex != 0) drawTex(oldCoverTex, cx - coverDir * W * e, cy, coverD, coverD, angle, a, true)
            if (coverTex != 0) drawTex(coverTex, cx + coverDir * W * (1 - e), cy, coverD, coverD, if (k < 1f) 0f else angle, a, true)
            if (k >= 1f && oldCoverTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(oldCoverTex), 0); oldCoverTex = 0 }
        }

        // the cypress and the village, the horizon a little under the disc's middle
        val landH = W * 1280f / 720f
        val horizon = discCy() + discR() * 0.55f
        val landTop = horizon - landH * 0.36f
        if (landReady) {
            landSt?.getTransformMatrix(stm)
            drawOes(progLand, landOes, W / 2, landTop + landH / 2, W, landH, 1440f, 1280f)
        }
        // the fade to dark behind the controls
        val maskH = W * 757f / 540f
        val maskTop = horizon - W * 0.12f
        tex["mask"]?.let {
            drawTex(it, W / 2, maskTop + maskH / 2, W, maskH, 0f, 1f, false)
            if (maskTop + maskH < H) drawTex(it, W / 2, (maskTop + maskH + H) / 2, W, H - maskTop - maskH + 2, 0f, 1f, false, bottomRow = true)
        }
        // the blue fade at the top
        tex["top"]?.let { drawTex(it, W / 2, H * 461f / 2338f / 2, W, H * 461f / 2338f, 0f, 1f, false) }

        // the painting on its string, swinging after a tap or a new song
        if (a > 0.01f) {
            val t = (now - swingAt) / 1000f
            val sw = if (swingAt == 0L || t > 6f) 0f else 7f * exp(-t / 1.3f) * sin(2 * PI * t / 1.15).toFloat()
            val fw = W * 0.15f
            val fx = W * 0.84f
            val top = frameTop() + (1 - enter) * 230f * (H / 2338f)
            val pivotY = 0f
            // string from the top edge to the frame, turning with it
            drawLine(fx, pivotY, fx, top, 1.2f * (W / 1080f) * 2, a * 0.55f, sw, fx, pivotY)
            tex["base"]?.let { drawTex(it, fx, top + fw / 2, fw, fw, sw, a, false, pivotX = fx, pivotY = pivotY) }
        }
    }

    private fun ease(t: Float): Float {
        // cubic-bezier(0.5, 0, 0.5, 1), close enough: smoothstep
        return t * t * (3 - 2 * t)
    }

    private fun drawTex(id: Int, cx: Float, cy: Float, qw: Float, qh: Float, deg: Float, alpha: Float, circle: Boolean,
                        pivotX: Float = cx, pivotY: Float = cy, bottomRow: Boolean = false) {
        GLES20.glUseProgram(progTex)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, pivotX, pivotY, 0f)
        if (deg != 0f) Matrix.rotateM(model, 0, deg, 0f, 0f, 1f)
        Matrix.translateM(model, 0, cx - pivotX, cy - pivotY, 0f)
        Matrix.scaleM(model, 0, qw, qh, 1f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progTex, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progTex, "uAlpha"), alpha)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progTex, "uCircle"), if (circle) 1f else 0f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progTex, "uBottom"), if (bottomRow) 1f else 0f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progTex, "uTex"), 0)
        attribs(progTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private var whiteTex = 0

    private fun drawLine(x0: Float, y0: Float, x1: Float, y1: Float, thick: Float, alpha: Float, deg: Float, px: Float, py: Float) {
        if (whiteTex == 0) whiteTex = upload(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFCFE0FF.toInt()) }, recycle = true)
        drawTex(whiteTex, (x0 + x1) / 2, (y0 + y1) / 2, thick, y1 - y0, deg, alpha, false, pivotX = px, pivotY = py)
    }

    private fun drawOes(prog: Int, id: Int, cx: Float, cy: Float, qw: Float, qh: Float, texW: Float, texH: Float) {
        GLES20.glUseProgram(prog)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy, 0f)
        Matrix.scaleM(model, 0, qw, qh, 1f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uSt"), 1, false, stm, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uStep"), 2f / texW, 2f / texH)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        attribs(prog)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun attribs(prog: Int) {
        val pos = GLES20.glGetAttribLocation(prog, "aPos")
        val uv = GLES20.glGetAttribLocation(prog, "aUv")
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(pos)
        quad.position(2)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(uv)
    }

    private fun load(asset: String): Int {
        val b = try { context.assets.open(asset).use { BitmapFactory.decodeStream(it) } } catch (e: Exception) { log("skin", "$asset: $e"); null } ?: return 0
        return upload(b, recycle = true)
    }

    /** Uploads premultiplied (the blend is ONE, ONE_MINUS_SRC_ALPHA). */
    private fun upload(b: Bitmap, recycle: Boolean = false): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        if (recycle) b.recycle()
        return ids[0]
    }

    private fun oes(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) log("skin", "shader: ${GLES20.glGetShaderInfoLog(s)}")
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    companion object {
        /** Whether the skin's files are in the app (they are packed with it). */
        fun available(ctx: Context) = try { ctx.assets.open("skin/starry/disc.png").close(); true } catch (_: Exception) { false }

        private const val VS = """
attribute vec2 aPos;
attribute vec2 aUv;
uniform mat4 uMvp;
varying vec2 vUv;
void main() { vUv = aUv; gl_Position = uMvp * vec4(aPos, 0.0, 1.0); }
"""
        private const val FS_TEX = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uAlpha;
uniform float uCircle;
uniform float uBottom;
void main() {
    vec2 uv = uBottom > 0.5 ? vec2(vUv.x, 0.999) : vUv;
    vec4 c = texture2D(uTex, uv);
    float a = uAlpha;
    if (uCircle > 0.5) a *= 1.0 - smoothstep(0.494, 0.5, length(vUv - 0.5));
    gl_FragColor = c * a;
}
"""
        private const val VS_OES = """
attribute vec2 aPos;
attribute vec2 aUv;
uniform mat4 uMvp;
uniform mat4 uSt;
varying vec2 vUv;
void main() { vUv = aUv; gl_Position = uMvp * vec4(aPos, 0.0, 1.0); }
"""
        /** The skin's customer5: a high-pass on green blended half in, so the brush strokes stay crisp. */
        private const val FS_BG = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uSt;
uniform vec2 uStep;
vec4 at(vec2 uv) { return texture2D(uTex, (uSt * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy); }
void main() {
    vec3 o = at(vUv).rgb;
    float sum = 0.25 * o.g;
    sum += 0.125 * at(vUv + vec2(-uStep.x, 0.0)).g + 0.125 * at(vUv + vec2(uStep.x, 0.0)).g;
    sum += 0.125 * at(vUv + vec2(0.0, -uStep.y)).g + 0.125 * at(vUv + vec2(0.0, uStep.y)).g;
    sum += 0.0625 * (at(vUv + uStep).g + at(vUv - uStep).g + at(vUv + vec2(uStep.x, -uStep.y)).g + at(vUv + vec2(-uStep.x, uStep.y)).g);
    float hp = o.g - sum + 0.5;
    vec3 c = mix(max(vec3(0.0), 2.0 * hp + o - 1.0), min(vec3(1.0), o + 2.0 * hp - 1.0), step(0.5, hp));
    gl_FragColor = vec4(mix(o, c, 0.5), 1.0);
}
"""
        /** The skin's customer11: colour from the right half, the matte (green) from the left half. */
        private const val FS_LAND = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uSt;
uniform vec2 uStep;
vec4 at(vec2 uv) { return texture2D(uTex, (uSt * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy); }
void main() {
    vec2 cu = vec2(0.5 + vUv.x * 0.5, vUv.y);
    vec2 mu = vec2(vUv.x * 0.5, vUv.y);
    vec2 s = vec2(uStep.x * 0.5, uStep.y);
    vec3 o = at(cu).rgb;
    float sum = 0.25 * o.g;
    sum += 0.125 * at(cu + vec2(-s.x, 0.0)).g + 0.125 * at(cu + vec2(s.x, 0.0)).g;
    sum += 0.125 * at(cu + vec2(0.0, -s.y)).g + 0.125 * at(cu + vec2(0.0, s.y)).g;
    sum += 0.0625 * (at(cu + s).g + at(cu - s).g + at(cu + vec2(s.x, -s.y)).g + at(cu + vec2(-s.x, s.y)).g);
    float hp = o.g - sum + 0.5;
    vec3 c = mix(max(vec3(0.0), 2.0 * hp + o - 1.0), min(vec3(1.0), o + 2.0 * hp - 1.0), step(0.5, hp));
    float a = clamp(at(mu).g, 0.0, 1.0);
    gl_FragColor = vec4(mix(o, c, 0.5) * a, a);
}
"""
    }
}
