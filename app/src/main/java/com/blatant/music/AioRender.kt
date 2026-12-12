package com.blatant.music

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws an [AioPack] with GLES 2 on whatever context is current: the player's GLSurfaceView, or an
 * offscreen one. Inputs are set from any thread; everything GL happens in [draw] and [release].
 */
class AioRenderer(val pack: AioPack) {
    // MARK: inputs

    @Volatile var playing = false
    @Volatile var position = 0f
    @Volatile var duration = 0f
    @Volatile var lyrics = false
    @Volatile private var pendingCover: Bitmap? = null
    @Volatile private var pendingClear = false
    @Volatile private var pendingDir = 1
    @Volatile private var pendingHsl: FloatArray? = null
    @Volatile private var lastCover: Bitmap? = null
    @Volatile var shownAt = 0L
    private val startAt = SystemClock.uptimeMillis()
    private val clickAt = ConcurrentHashMap<Int, Long>()
    @Volatile private var paused = false

    /** A new album cover; [dir] +1 for a later song, -1 for an earlier one; null: no song. */
    fun cover(b: Bitmap?, dir: Int) {
        pendingDir = dir
        lastCover = b
        if (b == null) { pendingClear = true; pendingCover = null; return }
        pendingHsl = hsl(b)
        pendingCover = b
    }

    /** A tap at ([x], [y]) of a [w] x [h] view: starts the clickitems there. */
    fun tap(x: Float, y: Float, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val cw = CANVAS_W; val ch = CANVAS_W * h / w
        val ex = pack.evalExprs(cw, ch)
        val nx = x / w - 0.5f
        val ny = 0.5f - y / h
        // a hung painting's clickitem moves up with it
        val lift = HashMap<Int, Float>()
        for (l in pack.layers) {
            val e = l.effects.firstOrNull { it.kind == AioEffect.SHADER } ?: continue
            val from = hangFrom(l, e) ?: continue
            lift[l.clickId] = hangY(cw, ch, ex) - from[1]
        }
        var hit = false
        for (c in pack.clicks) {
            val a = c.area.copyOf()
            for ((i, n) in c.expr) if (i in a.indices) ex[n]?.let { a[i] = it }
            lift[c.id]?.let { a[1] += it; a[3] += it }
            if (nx >= min(a[0], a[2]) && nx <= max(a[0], a[2]) && ny >= min(a[1], a[3]) && ny <= max(a[1], a[3])) {
                clickAt[c.id] = SystemClock.uptimeMillis(); hit = true
            }
        }
        return hit
    }

    /** Videos stop while the view is off screen. */
    fun pause(p: Boolean) {
        paused = p
        for (v in videos.values) v.pause(p)
    }

    // MARK: GL state

    private class Tex(val id: Int, val w: Int, val h: Int)
    private class Uni(val loc: Int, val type: Int)
    private class Prog(val id: Int, val aPos: Int, val aUv: Int, val unis: Map<String, Uni>)
    private class Fbo(val fb: Int, val tex: Tex)

    private inner class Video(val path: String) {
        var mp: MediaPlayer? = null
        /** Kept open while it plays: some players read the file later than setDataSource. */
        var input: java.io.FileInputStream? = null
        var st: SurfaceTexture? = null
        var oes = 0
        var fbo: Fbo? = null
        @Volatile var ready = false
        @Volatile var vw = 0
        @Volatile var vh = 0
        val fresh = AtomicBoolean(false)
        var drew = false

        fun open() {
            oes = genTex(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            st = SurfaceTexture(oes).also { it.setOnFrameAvailableListener { fresh.set(true) } }
            mp = try {
                MediaPlayer().apply {
                    val fis = java.io.FileInputStream(pack.file(path)).also { input = it }
                    setDataSource(fis.fd)
                    setSurface(Surface(st))
                    isLooping = true
                    setVolume(0f, 0f)
                    setOnVideoSizeChangedListener { _, w, h -> vw = w; vh = h }
                    setOnPreparedListener { vw = it.videoWidth; vh = it.videoHeight; ready = true; if (!paused) it.start() }
                    setOnErrorListener { _, a, b -> log("aio", "$path: video error $a/$b"); true }
                    prepareAsync()
                }
            } catch (e: Exception) { log("aio", "$path: $e"); null }
        }

        fun pause(p: Boolean) {
            val m = mp ?: return
            if (!ready) return
            runCatching { if (p) m.pause() else m.start() }
        }

        /** The latest frame as a 2D texture, top row at v = 0. */
        fun frame(): Tex? {
            if (!ready || vw <= 0 || vh <= 0) return null
            val f = fbo?.takeIf { it.tex.w == vw && it.tex.h == vh } ?: run { fbo?.let { freeFbo(it) }; newFbo(vw, vh).also { fbo = it } }
            if (fresh.getAndSet(false)) {
                runCatching { st?.updateTexImage(); st?.getTransformMatrix(stm) }
                copyOes(oes, f)
                drew = true
            }
            return if (drew) f.tex else null
        }

        fun free() {
            runCatching { mp?.release() }
            mp = null
            runCatching { input?.close() }
            input = null
            runCatching { st?.release() }
            st = null
            if (oes != 0) GLES20.glDeleteTextures(1, intArrayOf(oes), 0)
            fbo?.let { freeFbo(it) }
        }
    }

    private var ready = false
    private lateinit var quad: FloatBuffer
    private val progs = HashMap<String, Prog?>()
    private val images = HashMap<String, Tex?>()
    private val videos = HashMap<String, Video>()
    private val comps = HashMap<String, Fbo>()
    private var progTransform: Prog? = null
    private var progOes = 0
    private var curCover: Tex? = null
    private var oldCover: Tex? = null
    private var placeholder: Tex? = null
    private var blank: Tex? = null
    private var cord: Tex? = null
    private var mainHsl = floatArrayOf(210f, 0.5f, 0.5f, 0f)
    private val stm = FloatArray(16)
    private val warned = HashSet<String>()

    // per frame
    private var now = 0L
    private var t = 0f
    private var enter = 1f
    private var playEase = 0f
    private var tickCur = 0f
    private var tickOld = 0f
    private var lastFrame = 0L
    private var switchAt = 0L
    private var switchDir = 1
    private var switching = false
    private var energy = 0f
    private var minuteOfDay = 0f
    private var ex: Map<String, Float> = emptyMap()
    private var exFor = -1f
    private val fbStack = ArrayList<IntArray>()
    private var curFb = 0
    private var curVp = intArrayOf(0, 0, 1, 1)

    private fun init() {
        quad = ByteBuffer.allocateDirect(4 * 6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // x, y, z, w, u, v: v = 0 at the top
            put(floatArrayOf(
                -1f, 1f, 0f, 1f, 0f, 0f,
                1f, 1f, 0f, 1f, 1f, 0f,
                -1f, -1f, 0f, 1f, 0f, 1f,
                1f, -1f, 0f, 1f, 1f, 1f,
            ))
            position(0)
        }
        progTransform = link("transform", VS_TRANSFORM, FS_TRANSFORM)
        progOes = link("oes", VS_OES, FS_OES)?.id ?: 0
        blank = upload(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }, true)
        cord = upload(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFCFE0FF.toInt()) }, true)
        ready = true
    }

    // MARK: drawing

    /** One frame into the current framebuffer, [vw] x [vh] pixels. */
    fun draw(vw: Int, vh: Int) {
        if (!ready) init()
        now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1000f).coerceIn(0f, 0.1f)
        lastFrame = now
        t = (now - startAt) / 1000f
        enter = if (shownAt == 0L) 1f else easeOut(((now - shownAt) / 600f).coerceIn(0f, 1f))
        playEase += ((if (playing) 1f else 0f) - playEase) * min(1f, dt * 3f)
        tickCur += dt * playEase
        tickOld += dt * playEase
        energy = playEase * (0.45f + 0.3f * sin(t * 2f * PI.toFloat() * 2f) * sin(t * 1.3f))
        minuteOfDay = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60f + it.get(Calendar.MINUTE) }
        takeCover()
        switching = switchAt != 0L && (now - switchAt) / 1000f * pack.fr < pack.switchFrames + 1f

        val cw = CANVAS_W
        val ch = CANVAS_W * vh / max(1, vw)
        if (ch != exFor) { ex = pack.evalExprs(cw, ch); exFor = ch }
        if (!warm) {
            // a new GL context (the player opened again): until its pictures and videos are in,
            // show the last frame drawn of this decoration instead of an empty one
            if (coldAt == 0L) coldAt = now
            val ready = prewarm()
            if (!ready && snapKey == pack.dir.path && now - coldAt < 1200) { drawSnap(vw, vh); return }
            warm = true
            snapTex?.let { free(it) }; snapTex = null
            // the entering motion starts with what is seen
            if (shownAt != 0L) shownAt = now
            enter = if (shownAt == 0L) 1f else 0f
        }
        curFb = 0
        curVp = intArrayOf(0, 0, vw, vh)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawLayers(pack.layers, t * pack.fr, cw, ch, persp(cw, ch, false), true)
        if (now - snapAt > 2000 && !lyrics) { snapAt = now; capture(vw, vh) }
    }

    private var warm = false
    private var coldAt = 0L
    private var snapAt = 0L
    private var snapTex: Tex? = null
    private var snapBuf: ByteBuffer? = null

    /** Loads the pictures of what shows now and starts its videos; true once all are in. */
    private fun prewarm(): Boolean {
        var ok = true
        for (l in pack.layers) {
            frameOf(l, t * pack.fr, true) ?: continue
            val a = pack.assets[l.aid] ?: continue
            when (a.kind) {
                AioAsset.IMAGE -> image(a)
                AioAsset.COVER -> placeholderTex(a)
                AioAsset.VIDEO -> if (video(a) == null) ok = false
            }
        }
        return ok
    }

    private fun drawSnap(vw: Int, vh: Int) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val b = snap?.takeIf { snapKey == pack.dir.path } ?: return
        val tx = snapTex ?: upload(b, false).also { snapTex = it }
        val p = progTransform ?: return
        GLES20.glUseProgram(p.id)
        attribs(p)
        Matrix.setIdentityM(mvp, 0)
        p.unis["uMvp"]?.let { GLES20.glUniformMatrix4fv(it.loc, 1, false, mvp, 0) }
        p.unis["uAlpha"]?.let { GLES20.glUniform1f(it.loc, 1f) }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tx.id)
        p.unis["uTexture"]?.let { GLES20.glUniform1i(it.loc, 0) }
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** A third-size copy of the frame, for the next context's first moments. */
    private fun capture(vw: Int, vh: Int) {
        try {
            val buf = snapBuf?.takeIf { it.capacity() == vw * vh * 4 } ?: ByteBuffer.allocateDirect(vw * vh * 4).order(ByteOrder.nativeOrder()).also { snapBuf = it }
            buf.rewind()
            GLES20.glReadPixels(0, 0, vw, vh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val full = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(buf)
            val m = android.graphics.Matrix().apply { setScale(1f / 3f, -1f / 3f) }
            snap = Bitmap.createBitmap(full, 0, 0, vw, vh, m, true)
            snapKey = pack.dir.path
            full.recycle()
        } catch (e: Throwable) { warn("snapshot", e.toString()) }
    }

    private fun takeCover() {
        if (pendingClear) {
            pendingClear = false
            curCover?.let { free(it) }; oldCover?.let { free(it) }
            curCover = null; oldCover = null; switchAt = 0L
        }
        val b = pendingCover ?: return
        pendingCover = null
        pendingHsl?.let { mainHsl = it }
        val had = curCover != null
        oldCover?.let { free(it) }
        oldCover = curCover
        curCover = upload(b, false)
        if (had) {
            switchAt = now; switchDir = pendingDir
            tickOld = tickCur; tickCur = 0f
        }
    }

    private fun drawLayers(layers: List<AioLayer>, frame: Float, cw: Float, ch: Float, proj: FloatArray, root: Boolean) {
        for (i in layers.indices.reversed()) {
            val l = layers[i]
            val f = frameOf(l, frame, root) ?: continue
            try {
                drawLayer(l, f, cw, ch, proj)
            } catch (e: Exception) {
                warn("layer ${l.aid}", e.toString())
            }
        }
    }

    /** The layer's own frame now, or null while it is not shown. */
    private fun frameOf(l: AioLayer, parent: Float, root: Boolean): Float? {
        var f = parent
        if (root) {
            if (lyrics && (l.clock in 7..9 || l.aid.startsWith("upic_") || l.aid.contains("disc", true))) return null
            when (l.clock) {
                7, 8 -> { if (!switching || (l.clock == 7) != (switchDir > 0)) return null; f = (now - switchAt) / 1000f * pack.fr }
                9 -> if (switching) return null
                // at rest (its first frame) until a tap on its clickitem plays it once
                15 -> {
                    val at = clickAt[l.clickId]
                    f = if (at == null) l.sf + l.offset else (now - at) / 1000f * pack.fr + l.sf + l.offset
                    if (!l.forever && f - l.offset >= l.ef) f = l.sf + l.offset
                }
                18 -> {
                    val ms = t * 1000f
                    if (l.periodStart < 0 || l.periodDur <= 0) return null
                    if (ms < l.periodStart) return null
                    f = ((ms - l.periodStart) % l.periodDur) / 1000f * pack.fr
                }
                2 -> if (playing) return null
                3 -> if (!playing) return null
                14 -> if (position < l.st || position >= l.et) return null
                24 -> if (!l.aid.startsWith("General")) return null
                12 -> if (l.flag != 0) return null
                4, 5 -> return null
            }
            if (l.clock != 14 && l.st >= 0f && l.et > l.st && l.et <= 2880f) {
                val m = minuteOfDay
                if (!((m >= l.st && m < l.et) || (m + 1440f >= l.st && m + 1440f < l.et))) return null
            }
        }
        var x = f - l.offset
        if (!l.forever && l.repeat == 1 && l.ef > l.sf) {
            val span = l.ef - l.sf
            x = l.sf + (((x - l.sf) % span) + span) % span
        }
        if (x < l.sf || (!l.forever && x >= l.ef)) return null
        return x
    }

    private fun drawLayer(l: AioLayer, f: Float, cw: Float, ch: Float, proj: FloatArray) {
        val asset = pack.assets[l.aid] ?: return
        if (asset.kind == AioAsset.NONE) return
        val src = source(asset, l.aid, f) ?: return
        val shader = l.effects.firstOrNull { it.kind == AioEffect.SHADER }
        val tr = l.effects.firstOrNull { it.kind == AioEffect.TRANSFORM }
        when {
            shader != null -> {
                val from = hangFrom(l, shader)
                val pos = from?.let { floatArrayOf(it[0], hangY(cw, ch, ex)) }
                if (pos != null) drawCord(pos, cw, ch, proj)
                drawShader(shader, src.first, src.second, f, cw, ch, proj, l.bm, pos)
            }
            else -> { blend(l.bm); drawTransform(tr, src.first, src.second, f, cw, ch, proj) }
        }
    }

    /**
     * The Starry Night painting (a tap-played clock-15 layer on a shader with uPos + uRotate, the
     * same in all five Starry Night packages) hangs at the top right on a cord from the top edge,
     * as the first skin drew it. The packages put it low beside the village with no cord; the
     * user asked for it back up (12-12). Returns the package's uPos (shares of the canvas), or
     * null for any other layer.
     */
    private fun hangFrom(l: AioLayer, e: AioEffect): FloatArray? {
        if (l.clock != 15) return null
        val def = pack.shader(e.shader ?: return null) ?: return null
        if (def.params.none { it.name == "uRotate" }) return null
        var pi = 0
        for (pr in e.props) {
            if (pr.ty == 5) continue
            val param = def.params.getOrNull(pi++) ?: break
            if (param.name == "uPos") return pr.at(0f, ex).takeIf { it.size >= 2 }
        }
        return null
    }

    /** The painting's top edge (its pivot): a little over the disc's top right, as share of the canvas, y up. */
    private fun hangY(cw: Float, ch: Float, ex: Map<String, Float>): Float =
        ((ex["discy"] ?: 0.15f) * ch + 0.37f * cw) / ch

    /** The cord: 2.4 px of pale blue at 55 % from the top edge down to the painting's pivot. */
    private fun drawCord(pos: FloatArray, cw: Float, ch: Float, proj: FloatArray) {
        val p = progTransform ?: return
        val tex = cord ?: return
        val top = ch / 2f
        val y = pos[1] * ch
        if (y >= top) return
        blend(0)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, pos[0] * cw, (top + y) / 2f, 0f)
        Matrix.scaleM(model, 0, 1.2f, (top - y) / 2f, 1f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUseProgram(p.id)
        attribs(p)
        p.unis["uMvp"]?.let { GLES20.glUniformMatrix4fv(it.loc, 1, false, mvp, 0) }
        p.unis["uAlpha"]?.let { GLES20.glUniform1f(it.loc, 0.55f) }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex.id)
        p.unis["uTexture"]?.let { GLES20.glUniform1i(it.loc, 0) }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** bm 16 adds light; everything else is premultiplied over. */
    private fun blend(bm: Int) {
        if (bm == 16) GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
        else GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    /** The texture an asset shows at [f], and its size for uAdjust. */
    private fun source(a: AioAsset, aid: String, f: Float): Pair<Tex, FloatArray>? = when (a.kind) {
        AioAsset.IMAGE -> image(a)?.let { it to floatArrayOf(it.w.toFloat(), it.h.toFloat()) }
        AioAsset.VIDEO -> video(a)?.let { it to floatArrayOf(it.w.toFloat(), it.h.toFloat()) }
        AioAsset.COVER -> {
            val ph = placeholderTex(a)
            val size = floatArrayOf((if (a.w > 100) a.w else ph?.w ?: 480).toFloat(), (if (a.h > 100) a.h else ph?.h ?: 480).toFloat())
            val tex = if (aid == "upic_10") (if (switching) oldCover else null) ?: curCover ?: ph else curCover ?: ph
            tex?.let { it to size }
        }
        AioAsset.COMP -> comp(a, f)?.let { it to floatArrayOf(a.w.toFloat(), a.h.toFloat()) }
        else -> null
    }

    private fun image(a: AioAsset): Tex? = images.getOrPut(a.id) {
        val p = a.path ?: return@getOrPut null
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(pack.file(p).path, o)
            var s = 1
            while (max(o.outWidth, o.outHeight) / s > 2048) s *= 2
            val b = BitmapFactory.decodeFile(pack.file(p).path, BitmapFactory.Options().apply { inSampleSize = s })
                ?: return@getOrPut null.also { warn(p, "can't decode") }
            // the size the package was drawn for, even when read smaller
            val t = upload(b, true)
            Tex(t.id, o.outWidth, o.outHeight)
        } catch (e: Exception) { warn(p, e.toString()); null }
    }

    private fun placeholderTex(a: AioAsset): Tex? {
        placeholder?.let { return it }
        placeholder = image(a)
        return placeholder
    }

    private fun video(a: AioAsset): Tex? {
        val p = a.path ?: return null
        val v = videos.getOrPut(p) {
            if (videos.size >= 8) return null
            Video(p).also { it.open() }
        }
        return v.frame()
    }

    private fun comp(a: AioAsset, f: Float): Tex? {
        val ls = a.layers ?: return null
        if (a.w <= 0 || a.h <= 0) return null
        val fb = comps.getOrPut(a.id) { newFbo(a.w, a.h) }
        pushFb(fb.fb, a.w, a.h)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawLayers(ls, f, a.w.toFloat(), a.h.toFloat(), persp(a.w.toFloat(), a.h.toFloat(), true), false)
        popFb()
        return fb.tex
    }

    private fun drawShader(e: AioEffect, src: Tex, size: FloatArray, f: Float, cw: Float, ch: Float, proj: FloatArray, bm: Int, pos: FloatArray? = null) {
        val name = e.shader ?: return
        val def = pack.shader(name) ?: return
        val p = progs.getOrPut(name) { link(name, prep(def.vert ?: VS_DEFAULT, false), prep(def.frag, true)) } ?: return
        // props fill the params in order (the first prop names the shader); a nested timeline as a
        // texture param draws itself here, so the program and the blend are set after
        val vals = HashMap<String, FloatArray>()
        val texs = HashMap<String, Tex>()
        var pi = 0
        for (pr in e.props) {
            if (pr.ty == 5) continue
            val param = def.params.getOrNull(pi++) ?: break
            if (pr.ty == 11 || param.ty == 13) {
                val a = pr.str?.let { pack.assets[it] }
                a?.let { source(it, it.id, f) }?.let { texs[param.name] = it.first }
            } else vals[param.name] = pr.at(f, ex)
        }
        for (param in def.params) if (!vals.containsKey(param.name) && param.ty != 13) vals[param.name] = param.def
        if (pos != null) vals["uPos"] = pos
        blend(bm)
        GLES20.glUseProgram(p.id)
        attribs(p)
        var unit = 1
        for ((uname, u) in p.unis) {
            when (u.type) {
                GLES20.GL_SAMPLER_2D -> {
                    val tex = if (uname == "uTexture") src else texs[uname] ?: blank
                    val k = if (uname == "uTexture") 0 else unit++
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + k)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex?.id ?: 0)
                    GLES20.glUniform1i(u.loc, k)
                }
                GLES20.GL_FLOAT_MAT4 -> {
                    if (uname == "uPerspMatrix") GLES20.glUniformMatrix4fv(u.loc, 1, false, proj, 0)
                    else vals[uname]?.takeIf { it.size >= 16 }?.let { GLES20.glUniformMatrix4fv(u.loc, 1, false, it, 0) }
                }
                else -> set(u, engine(uname, vals[uname], size, cw, ch) ?: continue)
            }
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** What the engine puts in a uniform; else the param's own value. */
    private fun engine(n: String, v: FloatArray?, size: FloatArray, cw: Float, ch: Float): FloatArray? = when (n) {
        "uSize", "uAspect" -> floatArrayOf(cw, ch)
        "uScreenInfo" -> floatArrayOf(cw, ch, 0f, 0f)
        "uAdjust" -> size
        "uStep" -> floatArrayOf(1f / max(1f, size[0]), 1f / max(1f, size[1]))
        "uTimeInfo" -> floatArrayOf(t, enter, 0f, 0f)
        "uTickInfo" -> floatArrayOf(tickCur, tickOld, 0f, 3f)
        "uAudioTime" -> floatArrayOf(position, max(duration, 1f), playEase, 0f)
        "uMainColorHSL", "uMainColorHSL_t", "uMainColorHSL_b" -> mainHsl
        "uGamma" -> (v ?: floatArrayOf(0f, 0f, 1f, 0f)).copyOf(4).also { it[0] = energy }
        "uGammaEx" -> floatArrayOf(energy, energy * 0.8f, 0f, 0f)
        "uHighLight" -> floatArrayOf(0f, 0f, 0f, 0f)
        "uDeviceInfo", "uStatusInfo", "uUiStatus", "uLyStatus", "uStageInfo", "uDragInfo" -> floatArrayOf(0f, 0f, 0f, 0f)
        "uTime" -> floatArrayOf(t)
        "uPlayBar" -> floatArrayOf(position)
        "uBPM" -> floatArrayOf(120f)
        else -> v
    }

    private fun set(u: Uni, v: FloatArray) {
        fun g(i: Int) = v.getOrElse(i) { 0f }
        when (u.type) {
            GLES20.GL_FLOAT -> GLES20.glUniform1f(u.loc, g(0))
            GLES20.GL_FLOAT_VEC2 -> GLES20.glUniform2f(u.loc, g(0), g(1))
            GLES20.GL_FLOAT_VEC3 -> GLES20.glUniform3f(u.loc, g(0), g(1), g(2))
            GLES20.GL_FLOAT_VEC4 -> GLES20.glUniform4f(u.loc, g(0), g(1), g(2), g(3))
            GLES20.GL_INT, GLES20.GL_BOOL -> GLES20.glUniform1i(u.loc, g(0).toInt())
        }
    }

    private val model = FloatArray(16)
    private val mvp = FloatArray(16)

    /** The engine's TRANSFORM: position (share of the canvas), anchor (share of the half size, y down), scale %, degrees, opacity %. */
    private fun drawTransform(e: AioEffect?, src: Tex, size: FloatArray, f: Float, cw: Float, ch: Float, proj: FloatArray) {
        val p = progTransform ?: return
        fun prop(i: Int, d: FloatArray) = e?.props?.getOrNull(i)?.at(f, ex)?.takeIf { it.isNotEmpty() } ?: d
        val pos = prop(0, floatArrayOf(0f, 0f))
        val anc = prop(1, floatArrayOf(0f, 0f))
        val sc = prop(2, floatArrayOf(100f, 100f))
        val rot = prop(3, floatArrayOf(0f))[0]
        val op = prop(4, floatArrayOf(100f))[0] / 100f
        if (op <= 0.001f) return
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, pos[0] * cw, pos.getOrElse(1) { 0f } * ch, 0f)
        if (rot != 0f) Matrix.rotateM(model, 0, -rot, 0f, 0f, 1f)
        Matrix.scaleM(model, 0, size[0] / 2f * sc[0] / 100f, size[1] / 2f * sc.getOrElse(1) { sc[0] } / 100f, 1f)
        Matrix.translateM(model, 0, -anc[0], anc.getOrElse(1) { 0f }, 0f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUseProgram(p.id)
        attribs(p)
        p.unis["uMvp"]?.let { GLES20.glUniformMatrix4fv(it.loc, 1, false, mvp, 0) }
        p.unis["uAlpha"]?.let { GLES20.glUniform1f(it.loc, op) }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src.id)
        p.unis["uTexture"]?.let { GLES20.glUniform1i(it.loc, 0) }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun attribs(p: Prog) {
        if (p.aPos >= 0) {
            quad.position(0)
            GLES20.glVertexAttribPointer(p.aPos, 4, GLES20.GL_FLOAT, false, 24, quad)
            GLES20.glEnableVertexAttribArray(p.aPos)
        }
        if (p.aUv >= 0) {
            quad.position(4)
            GLES20.glVertexAttribPointer(p.aUv, 2, GLES20.GL_FLOAT, false, 24, quad)
            GLES20.glEnableVertexAttribArray(p.aUv)
        }
    }

    /** The engine's camera: 70 degrees, the z = 0 plane exactly [w] x [h], y up ([flip] for framebuffers read with v = 0 at the top). */
    private fun persp(w: Float, h: Float, flip: Boolean): FloatArray {
        val pm = FloatArray(16)
        val vm = FloatArray(16)
        val out = FloatArray(16)
        Matrix.perspectiveM(pm, 0, 70f, w / h, 1f, h * 8f)
        Matrix.setIdentityM(vm, 0)
        Matrix.translateM(vm, 0, 0f, 0f, -h * 0.714074f)
        Matrix.multiplyMM(out, 0, pm, 0, vm, 0)
        if (flip) {
            val s = FloatArray(16)
            Matrix.setIdentityM(s, 0)
            Matrix.scaleM(s, 0, 1f, -1f, 1f)
            val r = FloatArray(16)
            Matrix.multiplyMM(r, 0, s, 0, out, 0)
            return r
        }
        return out
    }

    // MARK: framebuffers

    private fun pushFb(fb: Int, w: Int, h: Int) {
        fbStack += intArrayOf(curFb, curVp[0], curVp[1], curVp[2], curVp[3])
        curFb = fb
        curVp = intArrayOf(0, 0, w, h)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glViewport(0, 0, w, h)
    }

    private fun popFb() {
        val s = fbStack.removeAt(fbStack.size - 1)
        curFb = s[0]
        curVp = intArrayOf(s[1], s[2], s[3], s[4])
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, curFb)
        GLES20.glViewport(s[1], s[2], s[3], s[4])
    }

    private fun newFbo(w: Int, h: Int): Fbo {
        val t = genTex(GLES20.GL_TEXTURE_2D)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, curFb)
        return Fbo(ids[0], Tex(t, w, h))
    }

    private fun freeFbo(f: Fbo) {
        GLES20.glDeleteFramebuffers(1, intArrayOf(f.fb), 0)
        GLES20.glDeleteTextures(1, intArrayOf(f.tex.id), 0)
    }

    /** A video frame into [f], flipped so its top row is at v = 0 like the pictures. */
    private fun copyOes(oes: Int, f: Fbo) {
        if (progOes == 0) return
        pushFb(f.fb, f.tex.w, f.tex.h)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(progOes)
        val pos = GLES20.glGetAttribLocation(progOes, "aPosition")
        val uv = GLES20.glGetAttribLocation(progOes, "aTextureCoord")
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 4, GLES20.GL_FLOAT, false, 24, quad)
        GLES20.glEnableVertexAttribArray(pos)
        quad.position(4)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 24, quad)
        GLES20.glEnableVertexAttribArray(uv)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progOes, "uSt"), 1, false, stm, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progOes, "uTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glEnable(GLES20.GL_BLEND)
        popFb()
    }

    // MARK: textures and programs

    private fun genTex(target: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    /** Premultiplied, as Android decodes: the blend is ONE, ONE_MINUS_SRC_ALPHA. */
    private fun upload(b: Bitmap, recycle: Boolean): Tex {
        val id = genTex(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        val t = Tex(id, b.width, b.height)
        if (recycle) b.recycle()
        return t
    }

    private fun free(t: Tex) = GLES20.glDeleteTextures(1, intArrayOf(t.id), 0)

    /** GLES 2 wants a default float precision in fragment shaders. */
    private fun prep(src: String, frag: Boolean): String {
        if (!frag || Regex("""precision\s+\w+\s+float""").containsMatchIn(src)) return src
        val lines = src.lines()
        val head = lines.takeWhile { it.trim().startsWith("#extension") || it.trim().startsWith("#version") || it.isBlank() }
        return (head + "precision highp float;" + lines.drop(head.size)).joinToString("\n")
    }

    private fun link(name: String, vs: String, fs: String): Prog? {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { warn(name, "${if (type == GLES20.GL_VERTEX_SHADER) "vert" else "frag"}: ${GLES20.glGetShaderInfoLog(s)}"); GLES20.glDeleteShader(s); return 0 }
            return s
        }
        val v = shader(GLES20.GL_VERTEX_SHADER, vs).takeIf { it != 0 } ?: return null
        val f = shader(GLES20.GL_FRAGMENT_SHADER, fs).takeIf { it != 0 } ?: return null
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { warn(name, "link: ${GLES20.glGetProgramInfoLog(p)}"); return null }
        val n = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_ACTIVE_UNIFORMS, n, 0)
        val unis = LinkedHashMap<String, Uni>()
        val len = IntArray(1); val size = IntArray(1); val type = IntArray(1); val buf = ByteArray(256)
        for (i in 0 until n[0]) {
            GLES20.glGetActiveUniform(p, i, buf.size, len, 0, size, 0, type, 0, buf, 0)
            val un = String(buf, 0, len[0]).substringBefore('[')
            unis[un] = Uni(GLES20.glGetUniformLocation(p, un), type[0])
        }
        return Prog(p, GLES20.glGetAttribLocation(p, "aPosition"), GLES20.glGetAttribLocation(p, "aTextureCoord"), unis)
    }

    private fun warn(what: String, msg: String) {
        if (warned.add(what)) log("aio", "${pack.dir.name} $what: $msg")
    }

    fun release() {
        for (v in videos.values) v.free()
        videos.clear()
        if (!ready) return
        for (t in images.values) t?.let { free(it) }
        images.clear()
        for (c in comps.values) freeFbo(c)
        comps.clear()
        curCover?.let { free(it) }; oldCover?.let { free(it) }
        curCover = null; oldCover = null
        for (p in progs.values) p?.let { GLES20.glDeleteProgram(it.id) }
        progs.clear()
        ready = false
    }

    /** The GL context was lost (the view came back): drop the handles without deleting them. */
    fun lost() {
        for (v in videos.values) { runCatching { v.mp?.release() }; runCatching { v.st?.release() }; runCatching { v.input?.close() } }
        videos.clear(); images.clear(); comps.clear(); progs.clear()
        curCover = null; oldCover = null; switchAt = 0L
        placeholder = null
        snapTex = null; warm = false; coldAt = 0L
        // the cover again, without a change
        pendingClear = false
        pendingCover = lastCover
        ready = false
    }

    companion object {
        const val CANVAS_W = 1080f

        /** The last frame drawn of the worn decoration (any view), and which package it was. */
        @Volatile var snap: Bitmap? = null
        @Volatile var snapKey: String? = null

        private fun easeOut(x: Float) = 1f - (1f - x) * (1f - x) * (1f - x)

        /** The cover's colour as the engine's uMainColorHSL: hue in degrees, saturation, lightness. */
        fun hsl(b: Bitmap): FloatArray {
            val s = Bitmap.createScaledBitmap(b, 12, 12, true)
            var r = 0f; var g = 0f; var bl = 0f
            for (y in 0 until 12) for (x in 0 until 12) { val c = s.getPixel(x, y); r += Color.red(c); g += Color.green(c); bl += Color.blue(c) }
            if (s !== b) s.recycle()
            val hsl = FloatArray(3)
            androidx.core.graphics.ColorUtils.RGBToHSL((r / 144).toInt(), (g / 144).toInt(), (bl / 144).toInt(), hsl)
            return floatArrayOf(hsl[0], hsl[1], hsl[2], 0f)
        }

        private const val VS_DEFAULT = """
attribute vec4 aPosition;
attribute vec2 aTextureCoord;
varying vec2 vTextureCoord;
void main() { gl_Position = aPosition; vTextureCoord = aTextureCoord; }
"""
        private const val VS_TRANSFORM = """
attribute vec4 aPosition;
attribute vec2 aTextureCoord;
uniform mat4 uMvp;
varying vec2 vTextureCoord;
void main() { gl_Position = uMvp * aPosition; vTextureCoord = aTextureCoord; }
"""
        private const val FS_TRANSFORM = """
precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D uTexture;
uniform float uAlpha;
void main() { gl_FragColor = texture2D(uTexture, vTextureCoord) * uAlpha; }
"""
        private const val VS_OES = """
attribute vec4 aPosition;
attribute vec2 aTextureCoord;
uniform mat4 uSt;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
    vUv = (uSt * vec4(aTextureCoord.x, 1.0 - aTextureCoord.y, 0.0, 1.0)).xy;
}
"""
        private const val FS_OES = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
void main() { gl_FragColor = texture2D(uTex, vUv); }
"""
    }
}
