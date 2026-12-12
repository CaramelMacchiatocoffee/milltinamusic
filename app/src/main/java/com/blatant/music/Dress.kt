package com.blatant.music

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.Choreographer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** One of NetEase's player decorations (播放器装扮), from /api/playermode/group/list. */
class DressItem(
    val id: Long,
    val name: String,
    val sub: String,
    val about: String,
    val group: String,
    /** free, vip (黑胶VIP) or svip (黑胶SVIP). */
    val tag: String,
    val picture: String?,
    val poster: String?,
    val video: String?,
    val zip: String?,
    val zipVersion: String,
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("sub", sub).put("about", about).put("group", group)
        .put("tag", tag).put("picture", picture).put("poster", poster).put("video", video).put("zip", zip).put("zipVersion", zipVersion)

    /** A phone-sized still of it, small. */
    val thumb: String? get() = picture?.let { "${it.replaceFirst("http://", "https://").substringBefore('?')}?imageView=1&thumbnail=270x0&type=webp" }

    companion object {
        fun from(o: JSONObject) = DressItem(
            o.optLong("id"), o.str("name") ?: "", o.str("sub") ?: "", o.str("about") ?: "", o.str("group") ?: "",
            o.str("tag") ?: "free", o.str("picture"), o.str("poster"), o.str("video"), o.str("zip"), o.str("zipVersion") ?: "",
        )

        fun fromApi(o: JSONObject, group: String) = DressItem(
            id = o.optLong("id"),
            name = o.str("title") ?: o.str("name") ?: "",
            sub = o.str("subTitle") ?: "",
            about = o.str("description") ?: "",
            group = group,
            tag = when (o.str("vipLimitType") ?: o.str("tagCode")) { "svip" -> "svip"; "vip" -> "vip"; else -> "free" },
            picture = o.str("iconUrl") ?: o.str("videoCoverUrl"),
            poster = o.str("videoCoverUrl")?.substringBefore('?') ?: o.str("iconUrl"),
            video = o.str("newPlayerVideoUrl") ?: o.str("gifUrl"),
            zip = o.str("zipUrl"),
            zipVersion = o.str("zipVersion") ?: "0",
        )
    }
}

class DressGroup(val key: String, val name: String, val items: List<DressItem>)

/**
 * The decoration system: NetEase's catalogue, what the account may wear (free ones, 黑胶VIP ones with
 * VIP, SVIP ones with SVIP), the packages downloaded into files/dress/<id>, and the one worn now
 * (prefs "dress": its id, 0 for the plain player). The player and the Heartbeat / Roaming pages draw
 * the worn package with [AioSkin].
 */
object Dress {
    private val dir: File get() = File(MusicApp.ctx.filesDir, "dress")
    val listeners = ArrayList<() -> Unit>()

    /** id -> 0..1 while its package downloads. */
    val progress = HashMap<Long, Float>()

    var groups: List<DressGroup> = emptyList()
        private set

    var vip = false
        private set
    var svip = false
        private set
    private var rightsFor = -1L

    fun changed() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) for (l in listeners.toList()) l() else ui { changed() }
    }

    // MARK: what is worn

    /** The worn decoration's id, 0 for the plain player. Before the decoration system, the bundled Starry Night was the default. */
    val current: Long get() = MusicApp.prefs.getLong("dress", if (MusicApp.prefs.getString("skin", null) == "plain") 0L else STARRY)

    val currentItem: DressItem? get() = MusicApp.prefs.getString("dressItem", null)?.let { runCatching { DressItem.from(JSONObject(it)) }.getOrNull() }?.takeIf { it.id == current }

    fun wear(item: DressItem?) {
        MusicApp.prefs.edit().putLong("dress", item?.id ?: 0L).putString("dressItem", item?.json()?.toString()).apply()
        changed()
    }

    fun canWear(item: DressItem) = when (item.tag) { "svip" -> svip; "vip" -> vip || svip; else -> true }

    fun installed(id: Long): Boolean = File(folder(id), ".ok").isFile

    private fun folder(id: Long) = File(dir, "$id")

    /** The worn package, unpacked; null for the plain player or while it isn't downloaded. */
    fun pack(): AioPack? {
        val id = current
        if (id == 0L || !installed(id)) return null
        return try { AioPack(root(folder(id))) } catch (e: Exception) { log("dress", "$id: $e"); null }
    }

    /** The folder with the timeline in it (some zips have one more folder around everything). */
    private fun root(d: File): File {
        if (File(d, "001.json").isFile || File(d, "template.json").isFile) return d
        d.listFiles()?.filter { it.isDirectory && !it.name.startsWith("__") }?.forEach { sub ->
            if (File(sub, "001.json").isFile || File(sub, "template.json").isFile) return sub
        }
        return d
    }

    /** A view drawing the worn decoration, or null for the plain player. */
    fun skin(ctx: Context): PlayerSkin? = pack()?.let { AioSkin(ctx, it) }

    fun sizeOnDisk(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun clearUnworn() {
        val keep = current
        dir.listFiles()?.forEach { if (it.name != "$keep") it.deleteRecursively() }
    }

    // MARK: catalogue and rights

    suspend fun load(force: Boolean = false): List<DressGroup> {
        if (groups.isNotEmpty() && !force) return groups
        if (!force) DiskCache.read("dress:groups") { parseSaved(it) }?.let { if (it.isNotEmpty()) { groups = it; MusicApp.scope.launch { runCatching { load(true) } } ; return it } }
        val gs = Api.dressGroups()
        groups = gs
        DiskCache.write("dress:groups") {
            JSONArray().apply { for (g in gs) put(JSONObject().put("key", g.key).put("name", g.name).put("items", JSONArray().apply { g.items.forEach { put(it.json()) } })) }.toString()
        }
        changed()
        return gs
    }

    private fun parseSaved(s: String): List<DressGroup> {
        val a = JSONArray(s)
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { g ->
            val items = g.optJSONArray("items") ?: JSONArray()
            DressGroup(g.optString("key"), g.optString("name"), (0 until items.length()).mapNotNull { items.optJSONObject(it)?.let { o -> DressItem.from(o) } })
        }
    }

    /** VIP and SVIP of the logged-in account, asked once per account and run. */
    suspend fun rights() {
        val uid = Account.me?.id ?: run { vip = false; svip = false; return }
        if (uid == rightsFor) return
        val d = Api.weapi("/music-vip-membership/client/vip/info", JSONObject().put("userId", "$uid")).optJSONObject("data") ?: JSONObject()
        val now = d.optLong("now", System.currentTimeMillis())
        vip = (d.optJSONObject("associator")?.optLong("expireTime") ?: 0) > now
        svip = (d.optJSONObject("redplus")?.optLong("expireTime") ?: 0) > now
        rightsFor = uid
        changed()
    }

    // MARK: packages

    private val installing = HashMap<Long, kotlinx.coroutines.Deferred<Unit>>()

    /** Downloads and unpacks [item]'s package, reporting 0..1 through [progress] and [listeners]; one download per package at a time. */
    suspend fun install(item: DressItem) {
        if (installed(item.id) && File(folder(item.id), ".ok").readText() == item.zipVersion) return
        val job = synchronized(installing) {
            installing[item.id]?.takeIf { it.isActive } ?: MusicApp.scope.async(Dispatchers.Main) { fetch(item) }.also { installing[item.id] = it }
        }
        job.await()
    }

    private suspend fun fetch(item: DressItem) {
        val url = item.zip ?: throw ApiError(L("This one can't be drawn here", "这个装扮无法在这里显示"))
        progress[item.id] = 0f
        changed()
        try {
            withContext(Dispatchers.IO) {
                val zip = File(MusicApp.ctx.cacheDir, "dress-${item.id}.zip")
                val c = URL(url.replaceFirst("http://", "https://")).openConnection() as HttpURLConnection
                // the package host refuses curl-like agents
                c.setRequestProperty("User-Agent", "okhttp/4.9.3")
                c.connectTimeout = 10000
                c.readTimeout = 20000
                if (c.responseCode != 200) throw ApiError(L("Download failed (${c.responseCode})", "下载失败（${c.responseCode}）"))
                val total = c.contentLengthLong
                val t0 = SystemClock.uptimeMillis()
                log("dress", "${item.id}: downloading ${total / 1024} KB")
                var got = 0L
                var shown = 0L
                c.inputStream.use { inp ->
                    zip.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            val now = SystemClock.uptimeMillis()
                            if (total > 0 && now - shown > 120) {
                                shown = now
                                val p = got.toFloat() / total * 0.95f
                                ui { progress[item.id] = p; changed() }
                            }
                        }
                    }
                }
                val tmp = File(dir, "${item.id}.tmp").apply { deleteRecursively(); mkdirs() }
                ZipInputStream(zip.inputStream().buffered()).use { z ->
                    val base = tmp.canonicalPath + File.separator
                    while (true) {
                        val e = z.nextEntry ?: break
                        val n = e.name
                        if (n.startsWith("__MACOSX") || n.endsWith(".DS_Store")) continue
                        val f = File(tmp, n)
                        if (!f.canonicalPath.startsWith(base)) continue
                        if (e.isDirectory) { f.mkdirs(); continue }
                        f.parentFile?.mkdirs()
                        f.outputStream().use { z.copyTo(it) }
                    }
                }
                zip.delete()
                log("dress", "${item.id}: ${got / 1024} KB in ${SystemClock.uptimeMillis() - t0} ms, unpacked")
                File(tmp, ".ok").writeText(item.zipVersion)
                val final = folder(item.id)
                final.deleteRecursively()
                if (!tmp.renameTo(final)) throw ApiError(L("Couldn't save it", "保存失败"))
            }
        } finally {
            progress.remove(item.id)
            changed()
        }
    }

    /** The worn package went missing (a new install, cleared storage): get it back quietly. */
    fun restore() {
        val id = current
        if (id == 0L || installed(id) || progress.containsKey(id)) return
        MusicApp.scope.launch {
            try {
                // worn before the decoration system (Starry Night): find it in the catalogue first
                val item = currentItem ?: load().flatMap { it.items }.firstOrNull { it.id == id }?.also {
                    MusicApp.prefs.edit().putString("dressItem", it.json().toString()).apply()
                } ?: return@launch
                install(item)
                changed()
            } catch (e: Exception) { log("dress", "restore $id: $e") }
        }
    }

    const val STARRY = 1886002L
}

/** What the player and the mode pages need from a drawn decoration. */
abstract class PlayerSkin(ctx: Context) : GLSurfaceView(ctx) {
    abstract var playing: Boolean
    abstract val active: Boolean
    abstract fun start()
    abstract fun stop()
    /** The page opened: the decoration's entering motion. */
    abstract fun shown()
    abstract fun lyrics(on: Boolean)
    /** A new album cover; [dir] +1 for a later song, -1 for an earlier one; null: no song. */
    abstract fun cover(b: Bitmap?, dir: Int)
    /** A tap at view pixels: true when it hit something of the decoration's own. */
    abstract fun tap(x: Float, y: Float): Boolean
    abstract fun release()
}

/** A NetEase decoration package drawn by [AioRenderer], about 30 frames a second while shown. */
class AioSkin(ctx: Context, pack: AioPack) : PlayerSkin(ctx), GLSurfaceView.Renderer {
    private val r = AioRenderer(pack)
    @Volatile private var vw = 1
    @Volatile private var vh = 1
    override var playing: Boolean
        get() = r.playing
        set(v) { r.playing = v }
    override var active = false
        private set

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true
    }

    private var lastRequest = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            if (!active) return
            if (t - lastRequest >= 30_000_000L) {
                lastRequest = t
                r.position = player.position() / 1000f
                r.duration = player.duration() / 1000f
                requestRender()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun start() {
        if (active) return
        active = true
        onResume()
        r.pause(false)
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun stop() {
        if (!active) return
        active = false
        Choreographer.getInstance().removeFrameCallback(frame)
        r.pause(true)
        onPause()
    }

    override fun shown() { r.shownAt = SystemClock.uptimeMillis() }
    override fun lyrics(on: Boolean) { r.lyrics = on }
    override fun cover(b: Bitmap?, dir: Int) { r.cover(b, dir); requestRender() }
    override fun tap(x: Float, y: Float) = r.tap(x, y, width, height)

    override fun release() {
        stop()
        queueEvent { r.release() }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = r.lost()

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        vw = width; vh = height
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) = r.draw(vw, vh)
}
