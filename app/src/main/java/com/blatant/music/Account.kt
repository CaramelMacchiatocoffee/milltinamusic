package com.blatant.music

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The last answer of each page, kept on disk, so a page shows at once and the fresh one replaces it. */
object DiskCache {
    private lateinit var dir: File

    fun init(ctx: Context) {
        dir = File(ctx.cacheDir, "pages").apply { mkdirs() }
    }

    private fun file(key: String) = File(dir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".json")

    suspend fun <T> read(key: String, decode: (String) -> T): T? = withContext(Dispatchers.IO) {
        try {
            val f = file(key)
            if (!f.isFile) null else decode(f.readText())
        } catch (e: Exception) {
            log("cache", "$key: $e")
            null
        }
    }

    fun write(key: String, text: () -> String) {
        MusicApp.scope.launch(Dispatchers.IO) {
            try {
                val f = file(key)
                val tmp = File(f.path + ".tmp")
                tmp.writeText(text())
                tmp.renameTo(f)
            } catch (e: Exception) {
                log("cache", "write $key: $e")
            }
        }
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}

/** Who is signed in, their playlists and liked songs. Screens listen for changes. */
object Account {
    var me: User? = null
        private set
    var playlists: List<Playlist> = emptyList()
        private set
    var liked: MutableSet<Long> = HashSet()
        private set
    var albums: List<Album> = emptyList()
        private set
    var artists: List<ArtistCard> = emptyList()
        private set

    /** Bumped on sign-in and sign-out, so pages that depend on the account start over. */
    var version = 0
        private set

    val loggedIn: Boolean get() = ncm.loggedIn()

    val listeners = ArrayList<() -> Unit>()

    fun changed() {
        for (l in listeners.toList()) l()
    }

    val likedList: Playlist? get() = playlists.firstOrNull { it.liked } ?: playlists.firstOrNull()

    fun init() {
        val saved = MusicApp.prefs.getString("me", null)
        if (loggedIn && saved != null) {
            try {
                val m = JSONObject(saved)
                me = User(m.optLong("id"), m.optString("name"), m.str("avatar"))
            } catch (_: Exception) {}
        }
        val uid = me?.id
        if (loggedIn && uid != null) {
            MusicApp.scope.launch {
                val lib = DiskCache.read("library:$uid") { JSONObject(it) }
                if (lib != null && me?.id == uid && playlists.isEmpty()) {
                    playlists = Playlist.list(lib.optJSONArray("playlists"))
                    val ids = lib.optJSONArray("liked") ?: JSONArray()
                    liked = (0 until ids.length()).mapTo(HashSet()) { ids.optLong(it) }
                    albums = Album.list(lib.optJSONArray("albums"))
                    artists = ArtistCard.list(lib.optJSONArray("artists"))
                    changed()
                }
            }
        }
        if (loggedIn) refresh()
    }

    fun refresh() {
        MusicApp.scope.launch {
            try {
                val u = Api.account() ?: return@launch
                me = u
                MusicApp.prefs.edit().putString("me", JSONObject().put("id", u.id).put("name", u.name).put("avatar", u.avatar ?: JSONObject.NULL).toString()).apply()
                changed()
                val lists = async { Api.userPlaylists(u.id) }
                val ids = async { Api.likedIds(u.id) }
                // saved albums and followed artists: a failure here keeps the old ones, not the playlists from showing
                val al = async { runCatching { Api.savedAlbums() }.onFailure { log("app", "albums: $it") }.getOrNull() }
                val ar = async { runCatching { Api.followedArtists() }.onFailure { log("app", "artists: $it") }.getOrNull() }
                playlists = lists.await()
                liked = ids.await().toMutableSet()
                changed()
                al.await()?.let { albums = it }
                ar.await()?.let { artists = it }
                changed()
                saveLibrary()
            } catch (e: Exception) {
                log("app", "refresh: $e")
            }
        }
    }

    private fun saveLibrary() {
        val uid = me?.id ?: return
        val keep = JSONObject().put("playlists", Playlist.toJson(playlists)).put("liked", JSONArray(liked.toList()))
            .put("albums", Album.toJson(albums)).put("artists", ArtistCard.toJson(artists))
        DiskCache.write("library:$uid") { keep.toString() }
    }

    /** The account's playlists again, after one was made, edited or deleted. */
    suspend fun refreshPlaylists() {
        val id = me?.id ?: return
        try {
            playlists = Api.userPlaylists(id)
            changed()
        } catch (_: Exception) {}
    }

    /** Saved albums again, after one was saved or removed. */
    suspend fun refreshAlbums() {
        if (me == null) return
        try {
            albums = Api.savedAlbums()
            changed()
            saveLibrary()
        } catch (_: Exception) {}
    }

    /** Followed artists again, after one was followed or unfollowed. */
    suspend fun refreshArtists() {
        if (me == null) return
        try {
            artists = Api.followedArtists()
            changed()
            saveLibrary()
        } catch (_: Exception) {}
    }

    fun signedIn() {
        version++
        changed()
        refresh()
    }

    fun logout() {
        ncm.logout()
        android.webkit.CookieManager.getInstance().removeAllCookies(null)
        MusicApp.prefs.edit().remove("me").apply()
        me = null
        playlists = emptyList()
        liked = HashSet()
        albums = emptyList()
        artists = emptyList()
        version++
        changed()
    }

    fun toggleLike(s: Song, onError: (String) -> Unit = {}) {
        val on = !liked.contains(s.id)
        if (on) liked.add(s.id) else liked.remove(s.id)
        changed()
        MusicApp.scope.launch {
            try {
                Api.like(s.id, on)
            } catch (e: Exception) {
                if (on) liked.remove(s.id) else liked.add(s.id)
                changed()
                onError(e.message ?: L("Failed", "失败"))
            }
        }
    }
}

/** The picture behind every page, if one was picked, and how much of the page colour lies over it. */
object Backdrop {
    var path: String? = MusicApp.prefs.getString("background", null)
        private set
    var veil: Float = MusicApp.prefs.getString("veil", null)?.toFloatOrNull() ?: 0.75f
        private set
    var bitmap: android.graphics.Bitmap? = null
        private set
    val listeners = ArrayList<() -> Unit>()

    fun changed() { for (l in listeners.toList()) l() }

    fun load() {
        val p = path ?: run { bitmap = null; return }
        MusicApp.scope.launch {
            bitmap = withContext(Dispatchers.IO) {
                try {
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(p, o)
                    var s = 1
                    while (o.outWidth / (s * 2) >= 1080) s *= 2
                    android.graphics.BitmapFactory.decodeFile(p, android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
                } catch (_: Exception) { null }
            }
            changed()
        }
    }

    fun set(p: String?) {
        path = p
        MusicApp.prefs.edit().apply { if (p == null) remove("background") else putString("background", p) }.apply()
        if (p == null) { bitmap = null; File(MusicApp.ctx.filesDir, "background.jpg").delete(); changed() } else load()
    }

    fun setVeil(v: Float, save: Boolean) {
        veil = v
        if (save) MusicApp.prefs.edit().putString("veil", String.format(java.util.Locale.US, "%.2f", v)).apply()
        changed()
    }
}
