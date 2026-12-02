package com.blatant.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Covers from NetEase's picture servers: memory LRU of decoded bitmaps, the files on disk,
 * downsampled decode, fade-in. Without the VPN some covers answer 403 from one picture host
 * and load from another, so other forms of the address are tried in turn.
 */
object Img {
    private lateinit var dir: File
    private val net = Executors.newFixedThreadPool(8).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + net)
    private val jobs = WeakHashMap<ImageView, Job>()
    private val inflight = ConcurrentHashMap<String, Deferred<ByteArray?>>()
    private val mem = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 5).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun init(ctx: Context) {
        dir = File(ctx.cacheDir, "covers").apply { mkdirs() }
        scope.launch { trim() }
    }

    val folder: File get() = dir

    private fun name(url: String): String {
        var h = -0x340d631b7bdddcdbL
        for (c in url) { h = h xor c.code.toLong(); h *= 0x100000001b3L }
        return java.lang.Long.toHexString(h) + ".img"
    }

    private fun trim() {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total < 200L shl 20) return
        for (f in files.sortedBy { it.lastModified() }) {
            total -= f.length(); f.delete()
            if (total < 150L shl 20) break
        }
    }

    /** JPEG, PNG, GIF or WebP by their first bytes (NetEase serves PNGs named .jpg). */
    private fun isPicture(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val u = { i: Int -> b[i].toInt() and 0xFF }
        if (u(0) == 0xFF && u(1) == 0xD8) return true
        if (u(0) == 0x89 && u(1) == 0x50 && u(2) == 0x4E && u(3) == 0x47) return true
        if (u(0) == 0x47 && u(1) == 0x49 && u(2) == 0x46) return true
        return u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46 && u(8) == 0x57 && u(9) == 0x45 && u(10) == 0x42
    }

    private class Refused(why: String) : Exception(why)

    private fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 15000
        try {
            val code = c.responseCode
            if (code != 200) throw Refused("HTTP $code")
            val b = c.inputStream.use { it.readBytes() }
            if (!isPicture(b)) throw Refused("not a picture: ${b.size} bytes")
            return b
        } catch (e: Exception) {
            c.disconnect()
            throw e
        }
    }

    /** [url], then the other picture host (p1 <-> p3), the other resize form, unresized, plain http. */
    private fun variants(url: String): List<String> {
        val q = url.indexOf('?')
        val base = if (q < 0) url else url.substring(0, q)
        val query = if (q < 0) "" else url.substring(q)
        val size = Regex("param=(\\d+)y").find(query)?.groupValues?.get(1)
        val host = Regex("^https?://p(\\d)\\.music\\.126\\.net/").find(base)?.groupValues?.get(1)
        return listOfNotNull(
            url,
            host?.let { base.replaceFirst("p$it.", if (it == "3") "p1." else "p3.") + query },
            size?.let { "$base?imageView=1&thumbnail=${it}y$it&quality=85" },
            if (q >= 0) base else null,
            if (base.startsWith("https://")) "http://" + base.substring(8) + query else null,
        )
    }

    private suspend fun bytes(url: String): ByteArray? {
        val f = File(dir, name(url))
        if (f.isFile) {
            val b = try { f.readBytes() } catch (_: Exception) { null }
            if (b != null && isPicture(b)) return b
            f.delete()
        }
        val d = inflight[url] ?: run {
            val nd = CompletableDeferred<ByteArray?>()
            val prev = inflight.putIfAbsent(url, nd)
            if (prev != null) return prev.await()
            scope.launch {
                var got: ByteArray? = null
                var first: Exception? = null
                for ((i, v) in variants(url).withIndex()) {
                    try {
                        got = fetch(v)
                        if (i > 0) log("cover", "$url failed ($first), loaded as $v")
                        break
                    } catch (e: Exception) {
                        if (first == null) first = e
                        if (e !is Refused) break
                    }
                }
                if (got == null) log("cover", "$url: $first")
                got?.let { b -> try { val tmp = File(f.path + ".part"); tmp.writeBytes(b); tmp.renameTo(f) } catch (_: Exception) {} }
                nd.complete(got)
                inflight.remove(url)
            }
            nd
        }
        return d.await()
    }

    private fun decode(b: ByteArray, want: Int, hardware: Boolean = true): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1
        if (want > 0) while (minOf(o.outWidth, o.outHeight) / (s * 2) >= want) s *= 2
        val o2 = BitmapFactory.Options().apply {
            inSampleSize = s
            if (hardware) inPreferredConfig = Bitmap.Config.HARDWARE
        }
        return BitmapFactory.decodeByteArray(b, 0, b.size, o2)
    }

    /**
     * What each view shows ([shown]) and what it is loading ([keys]); not the view's tag, which pages
     * use to find their views. Kept apart: a view still holding an old picture (keep = true) while
     * the new one loads is not "showing" the new one, so a second call must not stop there.
     */
    private val keys = WeakHashMap<ImageView, String>()
    private val shown = WeakHashMap<ImageView, String>()

    /** want = target pixel size (0 = full). keep = leave the current picture up until the new one is in. */
    fun load(iv: ImageView, url: String?, want: Int = 0, fade: Boolean = true, keep: Boolean = false, done: ((Bitmap?) -> Unit)? = null) {
        if (url.isNullOrEmpty()) { jobs.remove(iv)?.cancel(); iv.setImageDrawable(null); keys.remove(iv); shown.remove(iv); done?.invoke(null); return }
        val key = "$url@$want"
        if (shown[iv] == key && iv.drawable != null) { done?.invoke(null); return }
        // already on its way: let that load finish instead of starting over
        if (keys[iv] == key && jobs[iv]?.isActive == true) return
        jobs.remove(iv)?.cancel()
        keys[iv] = key
        mem.get(key)?.let { iv.setImageBitmap(it); iv.alpha = 1f; shown[iv] = key; done?.invoke(it); return }
        shown.remove(iv)
        val hold = keep && iv.drawable != null
        if (!hold) iv.setImageDrawable(null)
        jobs[iv] = MusicApp.scope.launch {
            val bmp = withContext(net) { bytes(url)?.let { runCatching { decode(it, want) }.getOrNull() } }
            if (bmp != null) mem.put(key, bmp)
            if (keys[iv] != key) return@launch
            if (bmp != null) shown[iv] = key
            if (bmp == null && hold) { done?.invoke(null); return@launch }
            iv.setImageBitmap(bmp)
            if (fade && !hold && bmp != null) { iv.alpha = 0f; iv.animate().alpha(1f).setDuration(200).start() }
            done?.invoke(bmp)
        }
    }

    /** A software bitmap (GL textures, blurs), not kept in memory here. */
    suspend fun soft(url: String, want: Int): Bitmap? = withContext(net) { bytes(url)?.let { runCatching { decode(it, want, hardware = false) }.getOrNull() } }

    suspend fun get(url: String, want: Int): Bitmap? {
        mem.get("$url@$want")?.let { return it }
        return withContext(net) { bytes(url)?.let { runCatching { decode(it, want) }.getOrNull() } }?.also { mem.put("$url@$want", it) }
    }

    fun clear() {
        mem.evictAll()
        scope.launch { dir.listFiles()?.forEach { it.delete() } }
    }

    fun diskBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L
}
