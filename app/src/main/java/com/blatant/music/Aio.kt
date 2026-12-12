package com.blatant.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * NetEase's player decorations (播放器装扮) come as zip packages for its own engine (libNeAVEditorTimeline):
 * template.json -> 001.json, a timeline of layers. Each layer shows one asset (a picture, a video, the
 * album cover "upic_*", or a nested timeline) through one effect: the engine's TRANSFORM, or a shader of
 * the package's own (customerN/: config.json, vert.glsl, frag.glsl). The props of an effect fill the
 * shader's params in order; values are static, keyframed (frames at "fr" per second, bezier eased) or
 * come from the package's expressions ("expr", in the screen height "dh").
 *
 * What the engine does that the packages don't say was read from the engine and the shaders:
 *  - the canvas is 1080 wide and dh = 1080 * height / width tall, origin in the middle, y up; the
 *    camera is a 70 degree perspective whose z = 0 plane is exactly the canvas;
 *  - a layer's quad is [-1, 1] with texture v = 0 at the top; uAdjust is the source's size in pixels
 *    (for the album cover: the placeholder picture's size), so quads come out at their natural size;
 *  - uTimeInfo = (seconds since shown, page-enter 0..1, 0, 0); uTickInfo = (turn time of the cover,
 *    of the cover going away, 0, quality level 3); uAudioTime = (song position s, length s, playing
 *    0..1, 0); uMainColorHSL = the cover's colour;
 *  - render_byclock: 6/0/none always; 7 and 8 the cover change to a later / earlier song (upic_00 the
 *    new cover, upic_10 the old one); 9 the cover at rest; 15 plays again on a tap of its clickitem;
 *    18 every periodduration ms from periodstart; layers listed first are on top.
 * Parts this does not draw: particle files (.emp), text (.txt), and the few effects that are not
 * TRANSFORM or a package shader.
 */

/** Lenient JSON: some packages have a byte order mark. */
internal fun aioJson(f: File): JSONObject? = try {
    val s = f.readText().trimStart('﻿')
    if (s.isBlank()) null else JSONObject(s)
} catch (e: Exception) {
    log("aio", "${f.name}: $e"); null
}

// MARK: expressions

/** The package's "expr" lines: numbers, names, + - * /, comparisons, && ||, if(c, a, b) and a few functions. */
class AioExpr(src: String) {
    private val t = Regex("""\s*(\d+\.?\d*(?:[eE][-+]?\d+)?|\.\d+|[A-Za-z_]\w*|<=|>=|==|!=|&&|\|\||[-+*/%(),<>!?:])""")
        .findAll(src).map { it.groupValues[1] }.toList()
    private var i = 0
    private var env: Map<String, Float> = emptyMap()

    fun eval(e: Map<String, Float>): Float = try {
        env = e; i = 0
        val v = or()
        if (v.isNaN()) 0f else v
    } catch (_: Exception) { 0f }

    private fun peek() = t.getOrNull(i)
    private fun take() = t[i++]
    private fun or(): Float {
        var a = and()
        while (peek() == "||") { take(); val b = and(); a = if (a != 0f || b != 0f) 1f else 0f }
        if (peek() == "?") { take(); val x = or(); take(); val y = or(); return if (a != 0f) x else y }
        return a
    }
    private fun and(): Float {
        var a = cmp()
        while (peek() == "&&") { take(); val b = cmp(); a = if (a != 0f && b != 0f) 1f else 0f }
        return a
    }
    private fun cmp(): Float {
        var a = add()
        while (true) {
            val op = peek() ?: return a
            if (op !in setOf("<", ">", "<=", ">=", "==", "!=")) return a
            take(); val b = add()
            a = when (op) { "<" -> a < b; ">" -> a > b; "<=" -> a <= b; ">=" -> a >= b; "==" -> a == b; else -> a != b }.let { if (it) 1f else 0f }
        }
    }
    private fun add(): Float {
        var a = mul()
        while (peek() == "+" || peek() == "-") { val op = take(); val b = mul(); a = if (op == "+") a + b else a - b }
        return a
    }
    private fun mul(): Float {
        var a = unary()
        while (peek() == "*" || peek() == "/" || peek() == "%") {
            val op = take(); val b = unary()
            a = when (op) { "*" -> a * b; "/" -> if (b == 0f) 0f else a / b; else -> if (b == 0f) 0f else a % b }
        }
        return a
    }
    private fun unary(): Float = when (peek()) {
        "-" -> { take(); -unary() }
        "+" -> { take(); unary() }
        "!" -> { take(); if (unary() == 0f) 1f else 0f }
        else -> atom()
    }
    private fun atom(): Float {
        val s = take()
        if (s == "(") { val v = or(); take(); return v }
        if (s[0].isDigit() || s[0] == '.') return s.toFloat()
        if (peek() == "(") {
            take()
            val args = ArrayList<Float>()
            if (peek() != ")") { args += or(); while (peek() == ",") { take(); args += or() } }
            take()
            fun a(n: Int) = args.getOrElse(n) { 0f }
            return when (s.lowercase()) {
                "if" -> if (a(0) != 0f) a(1) else a(2)
                "min" -> min(a(0), a(1)); "max" -> max(a(0), a(1))
                "abs" -> abs(a(0)); "floor" -> kotlin.math.floor(a(0)); "ceil" -> kotlin.math.ceil(a(0))
                "round" -> kotlin.math.round(a(0)); "sqrt" -> kotlin.math.sqrt(a(0))
                "pow" -> Math.pow(a(0).toDouble(), a(1).toDouble()).toFloat()
                "sin" -> kotlin.math.sin(a(0)); "cos" -> kotlin.math.cos(a(0))
                "clamp" -> a(0).coerceIn(a(1), max(a(1), a(2)))
                else -> a(0)
            }
        }
        return env[s] ?: 0f
    }
}

// MARK: model

class AioKey(val f: Float, val v: FloatArray, val ease: FloatArray?)

/** One prop of an effect: a string (shader folder, asset id) or numbers, static or keyframed, maybe from expressions. */
class AioProp(val ty: Int, val str: String?, private val stat: FloatArray?, private val keys: List<AioKey>?, private val expr: List<Pair<Int, String>>) {
    val animated get() = keys != null
    val lastFrame get() = keys?.lastOrNull()?.f ?: 0f

    fun at(f: Float, ex: Map<String, Float>): FloatArray {
        val v = when {
            keys != null -> sample(keys, f)
            stat != null -> stat.copyOf()
            else -> FloatArray(0)
        }
        if (expr.isEmpty()) return v
        val out = if (v.size < 4) v.copyOf(max(v.size, (expr.maxOf { it.first } + 1))) else v
        for ((i, n) in expr) if (i in out.indices) ex[n]?.let { out[i] = it }
        return out
    }

    private fun sample(ks: List<AioKey>, f: Float): FloatArray {
        if (f <= ks[0].f || ks.size == 1) return ks[0].v.copyOf()
        val last = ks[ks.size - 1]
        if (f >= last.f) return last.v.copyOf()
        var k = 0
        while (k < ks.size - 2 && f >= ks[k + 1].f) k++
        val a = ks[k]; val b = ks[k + 1]
        val span = b.f - a.f
        var t = if (span <= 0f) 1f else ((f - a.f) / span).coerceIn(0f, 1f)
        a.ease?.let { t = bezier(it[0], it[1], it[2], it[3], t) }
        val n = min(a.v.size, b.v.size)
        return FloatArray(max(a.v.size, b.v.size)) { i -> if (i < n) a.v[i] + (b.v[i] - a.v[i]) * t else a.v.getOrElse(i) { b.v[i] } }
    }

    companion object {
        /** cubic-bezier(x1, y1, x2, y2) at x = [t]. */
        fun bezier(x1: Float, y1: Float, x2: Float, y2: Float, t: Float): Float {
            fun c(a: Float, b: Float, s: Float) = 3 * (1 - s) * (1 - s) * s * a + 3 * (1 - s) * s * s * b + s * s * s
            var lo = 0f; var hi = 1f; var s = t
            repeat(24) { s = (lo + hi) / 2; if (c(x1, x2, s) < t) lo = s else hi = s }
            return c(y1, y2, s)
        }

        private fun nums(a: Any?): FloatArray? = when (a) {
            is Number -> floatArrayOf(a.toFloat())
            is JSONArray -> if (a.length() > 0 && a.opt(0) is JSONObject) null else FloatArray(a.length()) { a.optDouble(it, 0.0).toFloat() }
            else -> null
        }

        fun parse(o: JSONObject): AioProp {
            val ty = o.optInt("ty")
            val v = o.opt("v")
            val ex = ArrayList<Pair<Int, String>>()
            o.optJSONArray("expr")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { ex += it.optInt("idx") to it.optString("v") } }
            if (v is String) return AioProp(ty, v, null, null, ex)
            if (v is JSONArray && v.length() > 0 && v.opt(0) is JSONObject) {
                val ks = ArrayList<AioKey>()
                for (i in 0 until v.length()) {
                    val k = v.optJSONObject(i) ?: continue
                    val vals = nums(k.opt("v")) ?: continue
                    val p1 = k.optJSONArray("p1"); val p2 = k.optJSONArray("p2")
                    val ease = if (k.optInt("bz") == 1 && p1 != null && p2 != null)
                        floatArrayOf(p1.optDouble(0).toFloat(), p1.optDouble(1).toFloat(), p2.optDouble(0).toFloat(), p2.optDouble(1).toFloat()) else null
                    ks += AioKey(k.optDouble("ft").toFloat(), vals, ease)
                }
                ks.sortBy { it.f }
                return if (ks.isEmpty()) AioProp(ty, null, FloatArray(0), null, ex) else AioProp(ty, null, null, ks, ex)
            }
            return AioProp(ty, null, nums(v) ?: FloatArray(0), null, ex)
        }
    }
}

class AioEffect(val kind: Int, val props: List<AioProp>) {
    val shader: String? get() = if (kind == SHADER) props.firstOrNull { it.ty == 5 }?.str?.trimEnd('/') else null

    companion object {
        const val TRANSFORM = 1
        const val SHADER = 2
        const val OTHER = 0

        fun parse(o: JSONObject): AioEffect {
            val props = ArrayList<AioProp>()
            o.optJSONArray("props")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { props += AioProp.parse(it) } }
            val id = o.optString("id").uppercase()
            val kind = when {
                id.startsWith("125459F4") -> TRANSFORM
                id.startsWith("1A9A362F") && props.firstOrNull()?.ty == 5 -> SHADER
                else -> OTHER
            }
            return AioEffect(kind, props)
        }
    }
}

class AioLayer(o: JSONObject) {
    val aid: String = o.optString("aid")
    val sf = o.optDouble("sf", 0.0).toFloat()
    val ef = o.optDouble("ef", 62500000.0).toFloat()
    val offset = o.optDouble("offset", 0.0).toFloat()
    val repeat = o.optInt("repeat", 0)
    val clock = if (o.has("render_byclock")) o.optInt("render_byclock", -1) else -1
    val bm = o.optInt("bm", 0)
    val clickId = o.optInt("clickid", 0)
    val flag = o.optInt("flag", 0)
    val st = o.optDouble("st", -1.0).toFloat()
    val et = o.optDouble("et", -1.0).toFloat()
    val periodStart = o.optDouble("periodstart", -1.0).toFloat()
    val periodDur = o.optDouble("periodduration", -1.0).toFloat()
    val effects: List<AioEffect> = ArrayList<AioEffect>().apply {
        o.optJSONArray("effects")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { add(AioEffect.parse(it)) } }
    }
    val forever get() = ef >= 1e6f
    /** The last keyframe of its effects, for how long a cover change lasts. */
    val lastKey: Float get() = effects.maxOfOrNull { e -> e.props.maxOfOrNull { it.lastFrame } ?: 0f } ?: 0f
}

class AioAsset(val id: String, val path: String?, val w: Int, val h: Int, val layers: List<AioLayer>?) {
    val kind: Int = when {
        layers != null -> COMP
        id.startsWith("upic_") -> COVER
        path == null -> NONE
        path.endsWith(".mp4", true) -> VIDEO
        path.endsWith(".png", true) || path.endsWith(".jpg", true) || path.endsWith(".jpeg", true) || path.endsWith(".webp", true) -> IMAGE
        else -> NONE
    }

    companion object {
        const val NONE = 0
        const val IMAGE = 1
        const val VIDEO = 2
        const val COVER = 3
        const val COMP = 4
    }
}

class AioClick(val id: Int, val area: FloatArray, val expr: List<Pair<Int, String>>)

class AioShaderDef(val dir: String, val vert: String?, val frag: String, val params: List<Param>) {
    class Param(val name: String, val ty: Int, val def: FloatArray)
}

/** A package unpacked on disk. */
class AioPack(val dir: File) {
    val fr: Float
    val w: Int
    val h: Int
    val layers: List<AioLayer>
    val assets = HashMap<String, AioAsset>()
    val exprs = ArrayList<Pair<String, AioExpr>>()
    val clicks = ArrayList<AioClick>()
    val shaders = HashMap<String, AioShaderDef?>()
    /** Frames a cover change lasts, read from its keyframes. */
    val switchFrames: Float

    init {
        val tpl = aioJson(File(dir, "template.json"))
        val segName = tpl?.optJSONArray("segs")?.optJSONObject(0)?.optString("p")?.takeIf { it.isNotEmpty() } ?: "001.json"
        val j = aioJson(File(dir, segName)) ?: throw IllegalStateException("no timeline in ${dir.name}")
        fr = j.optDouble("fr", 25.0).toFloat().takeIf { it > 0 } ?: 25f
        w = j.optInt("w", tpl?.optInt("w", 1080) ?: 1080)
        h = j.optInt("h", tpl?.optInt("h", 2338) ?: 2338)
        j.optJSONArray("assets")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val ls = o.optJSONArray("layers")?.let { la -> (0 until la.length()).mapNotNull { la.optJSONObject(it)?.let { lo -> AioLayer(lo) } } }
                val id = o.optString("id")
                assets[id] = AioAsset(id, o.optString("p").takeIf { it.isNotEmpty() }, o.optInt("w", 100), o.optInt("h", 100), ls)
            }
        }
        j.optJSONArray("expr")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { exprs += it.optString("out") to AioExpr(it.optString("expr")) }
        }
        j.optJSONArray("clickitem")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                val ar = o.optJSONArray("area") ?: return@let
                val ex = ArrayList<Pair<Int, String>>()
                o.optJSONArray("expr")?.let { e -> for (k in 0 until e.length()) e.optJSONObject(k)?.let { ex += it.optInt("idx") to it.optString("v") } }
                clicks += AioClick(o.optInt("id"), FloatArray(4) { ar.optDouble(it, 0.0).toFloat() }, ex)
            }
        }
        layers = j.optJSONArray("layers")?.let { la -> (0 until la.length()).mapNotNull { la.optJSONObject(it)?.let { o -> AioLayer(o) } } } ?: emptyList()
        switchFrames = (layers.filter { it.clock == 7 || it.clock == 8 }.maxOfOrNull { it.lastKey } ?: 0f).let { if (it <= 0f) 12.5f else it }
    }

    fun shader(name: String): AioShaderDef? = shaders.getOrPut(name) {
        try {
            val d = File(dir, name)
            val cfg = aioJson(File(d, "config.json")) ?: return@getOrPut null
            val frag = File(d, cfg.optString("fragment", "frag.glsl")).takeIf { it.isFile }?.readText() ?: return@getOrPut null
            val vert = cfg.optString("vertex", "").takeIf { it.isNotEmpty() }?.let { File(d, it) }?.takeIf { it.isFile }?.readText()
            val ps = ArrayList<AioShaderDef.Param>()
            cfg.optJSONArray("params")?.let { a ->
                for (i in 0 until a.length()) {
                    val p = a.optJSONObject(i) ?: continue
                    val v = p.opt("v")
                    val def = when (v) {
                        is Number -> floatArrayOf(v.toFloat())
                        is JSONArray -> FloatArray(v.length()) { v.optDouble(it, 0.0).toFloat() }
                        else -> FloatArray(0)
                    }
                    ps += AioShaderDef.Param(p.optString("nm"), p.optInt("ty"), def)
                }
            }
            AioShaderDef(name, vert, frag, ps)
        } catch (e: Exception) {
            log("aio", "$name: $e"); null
        }
    }

    /** The expression outputs for a canvas [dh] tall (and 1080 wide). */
    fun evalExprs(dw: Float, dh: Float): Map<String, Float> {
        val env = HashMap<String, Float>()
        env["dh"] = dh; env["dw"] = dw; env["screenHeight"] = dh; env["screenWidth"] = dw
        env["bottomViewHeight"] = 0f
        for ((out, e) in exprs) env[out] = e.eval(env)
        return env
    }

    fun file(path: String) = File(dir, path)
}
