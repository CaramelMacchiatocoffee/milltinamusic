package com.blatant.music

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * The queue and the playback, independent of the screen: it keeps going after the
 * activity is gone, with [PlayerService] holding the notification. Everything here runs
 * on the main thread; NetEase lookups and file writes go to [io] and post back.
 *
 * Tracks are the maps the Flutter side sends (id, name, ar, al, dt, ...), kept as they
 * came so they can be handed back unchanged.
 */
class Player(private val app: Context, private val ncm: Ncm) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    /** Queue JSON for Flutter and queue.json, in order, apart from song loads on [io]. */
    private val queueIo = Executors.newSingleThreadExecutor()
    private val art = Executors.newSingleThreadExecutor()
    private val prefs = app.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val queueFile = File(app.filesDir, "queue.json")

    var queue: List<Map<String, Any?>> = emptyList()
        private set

    /** Bumped by every queue change, so views can tell a new queue from a state change. */
    var queueVersion = 0
        private set
    var source: String? = null
        private set
    var sourceId: String? = null
        private set
    var index = -1
        private set
    var mode = prefs.getString("mode", "loop") ?: "loop"
        private set
    var quality = prefs.getString("quality", "exhigh") ?: "exhigh"
        private set

    /** Wants to play; also true while the song is still loading. */
    var playing = false
        private set
    var buffering = false
        private set
    var error: String? = null
        private set
    var trial = false
        private set

    /** The level NetEase actually gave (a song may lack the one asked for). */
    var gotLevel: String? = null
        private set

    private var mp: MediaPlayer? = null
    private var prepared = false
    private var token = 0
    private var retried = false
    private var loadStarted = 0L

    /**
     * The song after this one, loaded in a second player once the current one runs, so
     * next and the end of a song start at once. [aheadId] is set while it is still coming.
     */
    private var ahead: MediaPlayer? = null
    private var aheadId = 0L
    private var aheadLevel = ""
    private var aheadReady = false
    private var aheadTrial = false
    private var aheadGot: String? = null
    private var aheadAt = 0L
    private var aheadToken = 0
    private val pre = Executors.newSingleThreadExecutor()
    private val preloadNext = Runnable { preload() }

    /** Play addresses by "id/level" with the time they came; NetEase keeps them 20 minutes. */
    private val urls = object : LinkedHashMap<String, Pair<JSONObject, Long>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<JSONObject, Long>>?) = size > 40
    }

    /** Where the song starts once loaded, and where a paused unloaded song sits. */
    private var resumeAt = 0L
    private var order = IntArray(0)
    private var failures = 0

    /** The screens: told of every state and queue change, on the main thread. */
    val listeners = ArrayList<() -> Unit>()

    private fun changed() {
        for (l in listeners.toList()) l()
    }

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "blatant:load")
        .apply { setReferenceCounted(false) }

    val session: MediaSession = MediaSession(app, "milltinamusic").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = play()
            override fun onPause() = pause()
            override fun onSkipToNext() = next()
            override fun onSkipToPrevious() = prev()
            override fun onSeekTo(pos: Long) = seek(pos)
            override fun onStop() = pause()
        }, main)
        setSessionActivity(
            PendingIntent.getActivity(
                app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("player", true),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )
    }

    var artwork: Bitmap? = null
        private set
    private var artworkUrl: String? = null

    init {
        restore()
    }

    // ---- what the outside sees ----------------------------------------------------------

    val current: Map<String, Any?>? get() = queue.getOrNull(index)

    fun position(): Long = mp?.takeIf { prepared }?.currentPosition?.toLong() ?: resumeAt

    fun duration(): Long {
        mp?.takeIf { prepared }?.duration?.toLong()?.takeIf { it > 0 }?.let { return it }
        return (current?.get("dt") as? Number)?.toLong() ?: 0L
    }

    fun state(): Map<String, Any?> = mapOf(
        "type" to "state",
        "qv" to queueVersion,
        "index" to index,
        "playing" to playing,
        "buffering" to buffering,
        "pos" to position(),
        "dur" to duration(),
        "mode" to mode,
        "quality" to quality,
        "level" to gotLevel,
        "error" to error,
        "trial" to trial,
    )

    /** queue.json is written on [queueIo], off the main thread. */
    private fun postQueue(q: List<Map<String, Any?>>, src: String?, srcId: String?) {
        queueIo.execute {
            val items = JSONArray(q.map { toJson(it) }).toString()
            saveQueue(src, srcId, items)
        }
    }

    private fun emit() {
        changed()
        publishState()
        PlayerService.update(app)
    }

    private fun emitQueue() {
        queueVersion++
        postQueue(queue, source, sourceId)
        changed()
    }

    // ---- commands -------------------------------------------------------------------------

    fun setQueue(items: List<Map<String, Any?>>, start: Int, src: String?, srcId: String?, play: Boolean) {
        queue = items.toList()
        source = src
        sourceId = srcId
        failures = 0
        reorder(start)
        emitQueue()
        if (queue.isEmpty()) {
            stop()
            return
        }
        load(start.coerceIn(0, queue.size - 1), play, 0)
    }

    fun jump(i: Int) {
        if (i !in queue.indices) return
        failures = 0
        load(i, true, 0)
    }

    fun toggle() = if (playing) pause() else play()

    fun play() {
        if (index !in queue.indices) return
        val m = mp
        if (m == null || (!prepared && !buffering)) {
            load(index, true, resumeAt)
            return
        }
        playing = true
        if (prepared) {
            if (!focus()) {
                playing = false
            } else {
                m.start()
                heardStart()
                listenNoisy(true)
            }
        }
        emit()
    }

    fun pause() {
        resumeOnGain = false
        pauseKeepingFocus()
        abandonFocus()
    }

    private fun pauseKeepingFocus() {
        if (!playing) return
        playing = false
        mp?.takeIf { prepared && it.isPlaying }?.pause()
        heardStop()
        resumeAt = position()
        listenNoisy(false)
        savePosition()
        emit()
    }

    fun next() {
        if (queue.isEmpty()) return
        failures = 0
        advance()
    }

    /** On to the next song; at the end of a roaming queue, once more songs came. */
    private fun advance() {
        if (isFm && index >= queue.size - 1) {
            fmAdvance = true
            release()
            playing = true
            buffering = true
            emit()
            refillFm()
            return
        }
        load(step(1), true, 0)
    }

    // ---- personal FM (私人漫游) ----------------------------------------------------------

    private val isFm get() = sourceId == FM
    private val fmIo = Executors.newSingleThreadExecutor()
    private var fmLoading = false

    /** The song ended or next was pressed at the end of the queue: play what comes next. */
    private var fmAdvance = false

    /**
     * NetEase hands out 1 to 3 roaming songs per ask, so the queue is topped up whenever
     * the playing song is one of the last two.
     */
    private fun refillFm() {
        if (!isFm || fmLoading || index < queue.size - 2) return
        fmLoading = true
        fmIo.execute {
            val got = ArrayList<Map<String, Any?>>()
            for (attempt in 1..3) {
                try {
                    got += fmSongs()
                    if (got.size >= 2) break
                } catch (e: Exception) {
                    Log.w("music", "fm try $attempt: $e")
                    Thread.sleep(700L * attempt)
                }
            }
            main.post {
                fmLoading = false
                if (!isFm) {
                    fmAdvance = false
                    return@post
                }
                val have = queue.mapTo(HashSet()) { idOf(it) }
                val add = got.filter { have.add(idOf(it)) }
                Log.i("music", "[player] fm +${add.size} songs")
                if (add.isNotEmpty()) {
                    queue = queue + add
                    reorder(index)
                    emitQueue()
                }
                if (fmAdvance) {
                    fmAdvance = false
                    if (index + 1 < queue.size) {
                        load(index + 1, true, 0)
                    } else {
                        playing = false
                        buffering = false
                        error = L("No more songs came", "没有更多歌曲了")
                        emit()
                    }
                } else if (add.isNotEmpty()) {
                    emit()
                    schedulePreload(1000)
                }
            }
        }
    }

    /** One ask for roaming songs, turned into the queue's song shape. Off the main thread. */
    @Suppress("UNCHECKED_CAST")
    private fun fmSongs(): List<Map<String, Any?>> {
        val a = JSONObject(ncm.weapi("/v1/radio/get", "{}"))
        val data = a.optJSONArray("data") ?: throw IllegalStateException("code ${a.optInt("code")}")
        return (0 until data.length()).mapNotNull { i ->
            val s = data.optJSONObject(i) ?: return@mapNotNull null
            val al = s.optJSONObject("album") ?: s.optJSONObject("al") ?: JSONObject()
            val ar = s.optJSONArray("artists") ?: s.optJSONArray("ar") ?: JSONArray()
            val alias = s.optJSONArray("alias") ?: s.optJSONArray("alia")
            val st = s.optJSONObject("privilege")?.optInt("st", 0) ?: 0
            mapOf(
                "id" to s.optLong("id"),
                "name" to s.optString("name"),
                "ar" to (0 until ar.length()).map {
                    val x = ar.optJSONObject(it) ?: JSONObject()
                    mapOf("id" to x.optLong("id"), "name" to x.optString("name"))
                },
                "al" to mapOf(
                    "id" to al.optLong("id"),
                    "name" to al.optString("name"),
                    "picUrl" to al.optString("picUrl").ifEmpty { null },
                ),
                "dt" to s.optLong("duration", s.optLong("dt")),
                "alia" to if (alias != null && alias.length() > 0) listOf((0 until alias.length()).joinToString(" / ") { alias.optString(it) }) else null,
                "fee" to if (s.optInt("fee") == 1) 1 else 0,
                "privilege" to mapOf("st" to if (st < 0) -1 else 0),
            )
        }.filter { idOf(it) != 0L }
    }

    fun prev() {
        if (queue.isEmpty()) return
        if (position() > 3000) {
            seek(0)
            return
        }
        failures = 0
        load(step(-1), true, 0)
    }

    fun seek(ms: Long) {
        val to = ms.coerceAtLeast(0)
        val m = mp
        if (m != null && prepared) {
            m.seekTo(to, MediaPlayer.SEEK_CLOSEST)
        } else {
            resumeAt = to
        }
        emit()
    }

    fun setMode(m: String) {
        mode = m
        prefs.edit().putString("mode", m).apply()
        reorder(index)
        emit()
        schedulePreload(1000)
    }

    /** Applies at once: the playing song loads again in the new quality at the same spot. */
    fun setQuality(q: String) {
        if (q == quality) return
        quality = q
        prefs.edit().putString("quality", q).apply()
        dropAhead()
        if (index in queue.indices && mp != null) load(index, playing, position()) else emit()
    }

    /** Puts [item] right after the current song (moving it if it is already queued). */
    fun playNext(item: Map<String, Any?>) {
        if (queue.isEmpty()) {
            setQueue(listOf(item), 0, null, null, true)
            return
        }
        val list = queue.toMutableList()
        val id = idOf(item)
        val old = list.indexOfFirst { idOf(it) == id }
        if (old == index) return
        var cur = index
        if (old >= 0) {
            list.removeAt(old)
            if (old < cur) cur--
        }
        list.add(cur + 1, item)
        queue = list
        index = cur
        reorder(index)
        emitQueue()
        emit()
        schedulePreload(1000)
    }

    fun add(item: Map<String, Any?>) {
        if (queue.isEmpty()) {
            setQueue(listOf(item), 0, null, null, true)
            return
        }
        if (queue.any { idOf(it) == idOf(item) }) return
        queue = queue + item
        reorder(index)
        emitQueue()
        emit()
        schedulePreload(1000)
    }

    fun remove(i: Int) {
        if (i !in queue.indices) return
        val list = queue.toMutableList()
        list.removeAt(i)
        queue = list
        when {
            list.isEmpty() -> {
                emitQueue()
                stop()
                return
            }
            i < index -> index--
            i == index -> {
                reorder(index.coerceAtMost(list.size - 1))
                emitQueue()
                load(index.coerceAtMost(list.size - 1), playing, 0)
                return
            }
        }
        reorder(index)
        emitQueue()
        emit()
        schedulePreload(1000)
    }

    fun clear() {
        report("ui")
        queue = emptyList()
        source = null
        sourceId = null
        emitQueue()
        stop()
    }

    private fun stop() {
        report("ui")
        token++
        main.removeCallbacks(preloadNext)
        dropAhead()
        release()
        index = -1
        playing = false
        buffering = false
        error = null
        trial = false
        resumeAt = 0
        abandonFocus()
        listenNoisy(false)
        savePosition()
        emit()
        session.isActive = false
    }

    // ---- loading ---------------------------------------------------------------------------

    private fun load(i: Int, play: Boolean, startAt: Long, retry: Boolean = false) {
        // Another song, or this one from the start: the last listen is over. A retry or a
        // quality change goes on at the same spot and keeps counting.
        if (!retry && (idOf(queue[i]) != heardId || startAt == 0L)) report("ui")
        val t = ++token
        main.removeCallbacks(preloadNext)
        release()
        index = i
        playing = play
        buffering = play
        error = null
        trial = false
        gotLevel = null
        retried = retry
        resumeAt = startAt
        fmAdvance = false
        savePosition()
        publishMetadata()
        emit()
        refillFm()
        if (!play) return
        session.isActive = true
        PlayerService.start(app)
        val id = idOf(queue[i])
        val level = quality
        loadStarted = SystemClock.elapsedRealtime()
        val a = ahead
        if (!retry && a != null && aheadId == id && aheadLevel == level && loadStarted - aheadAt < URL_FRESH_MS) {
            // Taken over as it is: its listeners are set again for this load.
            val ready = aheadReady
            trial = aheadTrial
            gotLevel = aheadGot
            ahead = null
            aheadId = 0
            aheadReady = false
            aheadToken++
            Log.i("music", "[player] $id from ahead, ready=$ready")
            use(t, a)
            if (ready) started(t, a)
            return
        }
        // Whatever was loading ahead would only share the bandwidth with this song.
        dropAhead()
        wake.acquire(60_000)
        io.execute {
            // One failed request (a dropped connection, a slow DNS answer) used to skip the
            // song, which then played fine when tapped again: tried three times first.
            var failure: String? = null
            var info: JSONObject? = null
            for (attempt in 1..3) {
                try {
                    info = urlFor(id, level, fresh = retry || attempt > 1)
                    failure = null
                    break
                } catch (e: Exception) {
                    failure = L("Network error", "网络错误")
                    Log.w("music", "url $id try $attempt: $e")
                    if (attempt < 3) Thread.sleep(700L * attempt)
                }
            }
            main.post {
                if (t != token) return@post
                when {
                    info != null -> open(t, info)
                    // No network: skipping on would only fail the next songs too.
                    failure != null -> fail(t, failure, skip = false)
                    else -> fail(t, NOT_AVAILABLE)
                }
            }
        }
    }

    /** A cached address unless [fresh]; runs off the main thread. */
    private fun urlFor(id: Long, level: String, fresh: Boolean): JSONObject? {
        val key = "$id/$level"
        val now = SystemClock.elapsedRealtime()
        if (!fresh) {
            synchronized(urls) { urls[key] }?.let { (info, at) -> if (now - at < URL_FRESH_MS) return info }
        }
        val info = ncm.songUrl(id, level) ?: return null
        synchronized(urls) { urls[key] = info to now }
        return info
    }

    private fun schedulePreload(delay: Long) {
        main.removeCallbacks(preloadNext)
        if (prepared) main.postDelayed(preloadNext, delay)
    }

    /** Loads the song [step] would play next into [ahead], without playing it. */
    private fun preload() {
        if (queue.size < 2 || index !in queue.indices) return
        val i = step(1)
        if (i !in queue.indices || i == index) return
        val id = idOf(queue[i])
        val level = quality
        if (aheadId == id && aheadLevel == level) return
        dropAhead()
        val t = ++aheadToken
        aheadId = id
        aheadLevel = level
        pre.execute {
            val info = try {
                urlFor(id, level, fresh = false)
            } catch (e: Exception) {
                null
            }
            main.post {
                if (t != aheadToken) return@post
                if (info == null) {
                    aheadId = 0
                    return@post
                }
                val a = MediaPlayer()
                a.setAudioAttributes(attrs)
                a.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
                a.setOnPreparedListener { if (t == aheadToken) aheadReady = true }
                a.setOnErrorListener { _, _, _ ->
                    if (t == aheadToken) dropAhead()
                    true
                }
                ahead = a
                aheadAt = SystemClock.elapsedRealtime()
                aheadTrial = info.optJSONObject("freeTrialInfo") != null
                aheadGot = info.optString("level").ifEmpty { null }
                try {
                    a.setDataSource(info.getString("url"))
                    a.prepareAsync()
                    Log.i("music", "[player] ahead $id ${info.optString("level")}")
                } catch (e: Exception) {
                    dropAhead()
                }
            }
        }
    }

    private fun dropAhead() {
        aheadToken++
        ahead?.release()
        ahead = null
        aheadId = 0
        aheadReady = false
    }

    private fun open(t: Int, info: JSONObject) {
        trial = info.optJSONObject("freeTrialInfo") != null
        gotLevel = info.optString("level").ifEmpty { null }
        val m = MediaPlayer()
        m.setAudioAttributes(attrs)
        m.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
        use(t, m)
        try {
            m.setDataSource(info.getString("url"))
            m.prepareAsync()
        } catch (e: Exception) {
            Log.w("music", "open: $e")
            fail(t, L("Cannot play", "播放失败"))
        }
        Log.i("music", "[player] ${idOf(queue[index])} ${info.optString("level")} ${info.optInt("br") / 1000}k trial=$trial")
    }

    /** Ready to play: start where it should, then get the next song ready. */
    private fun started(t: Int, m: MediaPlayer) {
        if (t != token) return
        prepared = true
        buffering = false
        failures = 0
        if (resumeAt > 0) m.seekTo(resumeAt, MediaPlayer.SEEK_CLOSEST)
        if (playing) {
            if (focus()) {
                m.start()
                heardStart()
                listenNoisy(true)
            } else {
                playing = false
            }
        }
        wake.release()
        publishMetadata()
        emit()
        Log.i("music", "[player] ready in ${SystemClock.elapsedRealtime() - loadStarted} ms")
        // Late enough that this song has its start buffered first.
        schedulePreload(4000)
    }

    /** This load's listeners on [m], which becomes the player. */
    private fun use(t: Int, m: MediaPlayer) {
        m.setOnPreparedListener { started(t, m) }
        m.setOnCompletionListener { if (t == token) completed() }
        m.setOnErrorListener { _, what, extra ->
            if (t == token) mediaError(t, what, extra)
            true
        }
        m.setOnInfoListener { _, what, _ ->
            if (t == token) {
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> buffering = true
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> buffering = false
                }
                emit()
            }
            false
        }
        m.setOnSeekCompleteListener { if (t == token) emit() }
        mp = m
    }

    private fun completed() {
        report("playend")
        if (mode == "one" && !isFm) {
            mp?.seekTo(0)
            mp?.start()
            heardStart()
            return
        }
        advance()
    }

    private fun mediaError(t: Int, what: Int, extra: Int) {
        Log.w("music", "media error $what/$extra")
        // Play addresses expire after 20 minutes: a long pause, then a read past what was
        // buffered, fails. A stream can also drop while it opens. One fresh address at
        // the same spot either way.
        if (!retried) {
            load(index, playing, position(), retry = true)
            return
        }
        fail(t, L("Cannot play", "播放失败"))
    }

    private fun fail(t: Int, why: String, skip: Boolean = true) {
        release()
        buffering = false
        error = why
        failures++
        wake.release()
        if (skip && playing && failures < minOf(queue.size, 10)) {
            emit()
            main.postDelayed({ if (t == token) advance() }, 1500)
        } else {
            playing = false
            listenNoisy(false)
            emit()
        }
    }

    private fun release() {
        heardStop()
        mp?.let {
            it.setOnCompletionListener(null)
            it.setOnErrorListener(null)
            it.release()
        }
        mp = null
        prepared = false
    }

    // ---- 听歌打卡 ---------------------------------------------------------------------------

    /**
     * The song being listened to, how long it has really played (pauses and loading left
     * out), and since when it runs, 0 while it does not.
     */
    private var heardId = 0L
    private var heardMs = 0L
    private var heardFrom = 0L
    private var heardSource: String? = null
    private val logIo = Executors.newSingleThreadExecutor()

    fun endListen() = report("ui")

    private fun heardStart() {
        val id = current?.let { idOf(it) } ?: return
        if (id != heardId) {
            report("ui")
            heardId = id
            heardSource = sourceId
        }
        if (heardFrom == 0L) heardFrom = SystemClock.elapsedRealtime()
    }

    private fun heardStop() {
        if (heardFrom == 0L) return
        heardMs += SystemClock.elapsedRealtime() - heardFrom
        heardFrom = 0
    }

    /**
     * Tells NetEase the song was played, as the official app does when a song ends
     * ("playend") or is left ("ui"). Without it nothing played here counted: 听歌排行's
     * last week stayed empty. Signed in only, and 3 s of listening at least.
     */
    private fun report(end: String) {
        heardStop()
        val id = heardId
        val sec = heardMs / 1000
        val src = heardSource
        heardId = 0
        heardMs = 0
        if (id == 0L || sec < 3 || !ncm.loggedIn()) return
        val (source, srcId) = when {
            src == FM -> "userfm" to ""
            src == "daily" -> "dailySongRecommend" to ""
            src != null && src.startsWith("playlist:") -> "list" to src.substringAfter(':')
            src != null && src.startsWith("album:") -> "album" to src.substringAfter(':')
            src != null && src.startsWith("artist:") -> "artist" to src.substringAfter(':')
            else -> "list" to ""
        }
        val json = JSONObject()
            .put("download", 0)
            .put("end", end)
            .put("id", id)
            .put("sourceId", srcId)
            .put("time", sec)
            .put("type", "song")
            .put("wifi", 0)
            .put("source", source)
            .put("mainsite", 1)
            .put("content", "")
        val logs = JSONArray().put(JSONObject().put("action", "play").put("json", json)).toString()
        val data = JSONObject().put("logs", logs).toString()
        logIo.execute {
            try {
                val a = JSONObject(ncm.weapi("/feedback/weblog", data))
                Log.i("music", "[player] played $id ${sec}s $end -> ${a.optInt("code")}")
            } catch (e: Exception) {
                Log.w("music", "[player] played $id not sent: $e")
            }
        }
    }

    // ---- order -----------------------------------------------------------------------------

    /** The play order: the queue as is, or shuffled with [first] at the front. */
    private fun reorder(first: Int) {
        val n = queue.size
        order = IntArray(n) { it }
        if (mode != "shuffle" || n < 2) return
        val rest = (0 until n).filter { it != first }.shuffled()
        order = (listOf(first.coerceIn(0, n - 1)) + rest).toIntArray()
    }

    private fun step(by: Int): Int {
        val n = queue.size
        if (n == 0) return -1
        // Roaming goes one way and has no modes, like the app's.
        if (isFm) return (index + by).coerceIn(0, n - 1)
        if (mode != "shuffle" || order.size != n) return Math.floorMod(index + by, n)
        val at = order.indexOf(index).coerceAtLeast(0)
        return order[Math.floorMod(at + by, n)]
    }

    // ---- audio focus, unplugged headphones --------------------------------------------------

    private var hasFocus = false
    private var resumeOnGain = false

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    hasFocus = false
                    pause()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (playing) {
                        resumeOnGain = true
                        pauseKeepingFocus()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> mp?.setVolume(0.2f, 0.2f)
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasFocus = true
                    mp?.setVolume(1f, 1f)
                    if (resumeOnGain) {
                        resumeOnGain = false
                        play()
                    }
                }
            }
        }, main)
        .build()

    private fun focus(): Boolean {
        if (!hasFocus) {
            hasFocus = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        return hasFocus
    }

    private fun abandonFocus() {
        if (hasFocus) audio.abandonAudioFocusRequest(focusRequest)
        hasFocus = false
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }
    private var noisyOn = false

    private fun listenNoisy(on: Boolean) {
        if (on == noisyOn) return
        noisyOn = on
        if (on) {
            app.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.unregisterReceiver(noisy)
        }
    }

    // ---- media session ---------------------------------------------------------------------

    private fun publishState() {
        val state = when {
            index < 0 -> PlaybackState.STATE_NONE
            playing && buffering -> PlaybackState.STATE_BUFFERING
            playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
                )
                .setState(state, position(), if (state == PlaybackState.STATE_PLAYING) 1f else 0f, SystemClock.elapsedRealtime())
                .build()
        )
    }

    private fun publishMetadata() {
        val t = current ?: return
        val cover = coverOf(t)
        val b = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, t["name"] as? String ?: "")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artistsOf(t))
            .putString(MediaMetadata.METADATA_KEY_ALBUM, albumOf(t))
            .putLong(MediaMetadata.METADATA_KEY_DURATION, duration())
        if (cover != null && cover == artworkUrl) b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
        session.setMetadata(b.build())
        if (cover != null && cover != artworkUrl) loadArtwork(cover)
    }

    private fun loadArtwork(url: String) {
        artworkUrl = url
        artwork = null
        art.execute {
            val bitmap = try {
                val c = URL(url.replace("http://", "https://") + "?param=500y500").openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 10000
                c.inputStream.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) {
                null
            }
            main.post {
                if (artworkUrl == url && bitmap != null) {
                    artwork = bitmap
                    publishMetadata()
                    PlayerService.update(app)
                }
            }
        }
    }

    // ---- saved session ----------------------------------------------------------------------

    private fun savePosition() {
        prefs.edit().putInt("index", index).putLong("pos", resumeAt.coerceAtLeast(position())).apply()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (playing && prepared) prefs.edit().putLong("pos", position()).apply()
            main.postDelayed(this, 10_000)
        }
    }

    /** Runs on [queueIo]; [items] is the queue's JSON array. */
    private fun saveQueue(src: String?, srcId: String?, items: String) {
        try {
            val head = JSONObject().apply {
                put("source", src ?: JSONObject.NULL)
                put("sourceId", srcId ?: JSONObject.NULL)
            }.toString()
            val tmp = File(queueFile.path + ".tmp")
            tmp.writeText(head.dropLast(1) + ",\"items\":" + items + "}")
            tmp.renameTo(queueFile)
        } catch (e: Exception) {
            Log.w("music", "save queue: $e")
        }
    }

    /** Last session's queue and spot, paused; nothing loads until play. */
    private fun restore() {
        main.postDelayed(tick, 10_000)
        io.execute {
            val saved = try {
                if (queueFile.isFile) JSONObject(queueFile.readText()) else null
            } catch (e: Exception) {
                null
            } ?: return@execute
            @Suppress("UNCHECKED_CAST")
            val items = (fromJson(saved.optJSONArray("items")) as? List<Map<String, Any?>>) ?: return@execute
            main.post {
                if (queue.isNotEmpty() || items.isEmpty()) return@post
                queue = items
                source = saved.optString("source").takeIf { !saved.isNull("source") }
                sourceId = saved.optString("sourceId").takeIf { !saved.isNull("sourceId") }
                index = prefs.getInt("index", 0).coerceIn(0, items.size - 1)
                resumeAt = prefs.getLong("pos", 0)
                reorder(index)
                queueVersion++
                publishMetadata()
                emit()
            }
        }
    }

    companion object {
        /** Half of the 20 minutes a play address lasts. */
        private const val URL_FRESH_MS = 10 * 60_000L

        /** The sourceId of a personal FM (私人漫游) queue, which tops itself up. */
        const val FM = "fm"

        /** The error of a song NetEase gives no address for (the player page adds the VPN hint to it). */
        val NOT_AVAILABLE get() = L("Not available", "无法播放")

        fun idOf(t: Map<String, Any?>): Long = (t["id"] as? Number)?.toLong() ?: 0L

        @Suppress("UNCHECKED_CAST")
        fun artistsOf(t: Map<String, Any?>): String =
            (t["ar"] as? List<Map<String, Any?>>)?.mapNotNull { it["name"] as? String }?.joinToString(" / ") ?: ""

        @Suppress("UNCHECKED_CAST")
        fun albumOf(t: Map<String, Any?>): String = (t["al"] as? Map<String, Any?>)?.get("name") as? String ?: ""

        @Suppress("UNCHECKED_CAST")
        fun coverOf(t: Map<String, Any?>): String? = (t["al"] as? Map<String, Any?>)?.get("picUrl") as? String

        fun toJson(v: Any?): Any = when (v) {
            null -> JSONObject.NULL
            is Map<*, *> -> JSONObject().apply { v.forEach { (k, x) -> put(k.toString(), toJson(x)) } }
            is List<*> -> JSONArray().apply { v.forEach { put(toJson(it)) } }
            else -> v
        }

        fun fromJson(v: Any?): Any? = when (v) {
            null, JSONObject.NULL -> null
            is JSONObject -> HashMap<String, Any?>().apply { v.keys().forEach { put(it, fromJson(v.opt(it))) } }
            is JSONArray -> ArrayList<Any?>(v.length()).apply { for (i in 0 until v.length()) add(fromJson(v.opt(i))) }
            else -> v
        }
    }
}
