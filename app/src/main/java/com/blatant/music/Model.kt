package com.blatant.music

import org.json.JSONArray
import org.json.JSONObject

class Artist(val id: Long, val name: String)

class Song(
    val id: Long,
    val name: String,
    val artists: List<Artist>,
    val albumId: Long,
    val album: String,
    val cover: String?,
    val duration: Long,
    val alias: String? = null,
    val vip: Boolean = false,
    /** No rights where NetEase thinks the listener is. */
    val unavailable: Boolean = false,
) {
    val artistText: String get() = artists.joinToString(" / ") { it.name }

    /** What the player keeps and hands back; [fromMap] reads it again. */
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id,
        "name" to name,
        "ar" to artists.map { mapOf("id" to it.id, "name" to it.name) },
        "al" to mapOf("id" to albumId, "name" to album, "picUrl" to cover),
        "dt" to duration,
        "alia" to alias?.let { listOf(it) },
        "fee" to if (vip) 1 else 0,
        "privilege" to mapOf("st" to if (unavailable) -1 else 0),
    )

    fun toJson(): JSONObject = Player.toJson(toMap()) as JSONObject

    companion object {
        /** Reads the song shapes NetEase uses (ar/al or artists/album), and [toMap]'s. */
        fun from(m: JSONObject, privilege: JSONObject? = null): Song {
            val ar = m.optJSONArray("ar") ?: m.optJSONArray("artists") ?: JSONArray()
            val al = m.optJSONObject("al") ?: m.optJSONObject("album") ?: JSONObject()
            val priv = m.optJSONObject("privilege") ?: privilege
            val alia = m.optJSONArray("alia") ?: m.optJSONArray("alias") ?: m.optJSONArray("tns")
            val st = if (priv != null && priv.has("st")) priv.optInt("st") else 0
            return Song(
                id = m.optLong("id"),
                name = m.optString("name"),
                artists = (0 until ar.length()).mapNotNull { i -> ar.optJSONObject(i)?.let { Artist(it.optLong("id"), it.optString("name")) } },
                albumId = al.optLong("id"),
                album = al.optString("name"),
                cover = al.optString("picUrl").takeIf { it.isNotEmpty() && it != "null" },
                duration = if (m.has("dt")) m.optLong("dt") else m.optLong("duration"),
                alias = if (alia != null && alia.length() > 0) (0 until alia.length()).joinToString(" / ") { alia.optString(it) } else null,
                vip = m.optInt("fee") == 1,
                unavailable = st < 0,
            )
        }

        fun list(songs: JSONArray?, privileges: JSONArray? = null): List<Song> {
            if (songs == null) return emptyList()
            val privs = HashMap<Long, JSONObject>()
            if (privileges != null) for (i in 0 until privileges.length()) privileges.optJSONObject(i)?.let { privs[it.optLong("id")] = it }
            val out = ArrayList<Song>(songs.length())
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                if (!s.has("id")) continue
                out += from(s, privs[s.optLong("id")])
            }
            return out
        }

        @Suppress("UNCHECKED_CAST")
        fun fromMap(m: Map<String, Any?>): Song {
            val ar = m["ar"] as? List<Map<String, Any?>> ?: emptyList()
            val al = m["al"] as? Map<String, Any?> ?: emptyMap()
            val alia = m["alia"] as? List<Any?>
            val st = ((m["privilege"] as? Map<String, Any?>)?.get("st") as? Number)?.toInt() ?: 0
            return Song(
                id = (m["id"] as? Number)?.toLong() ?: 0,
                name = m["name"] as? String ?: "",
                artists = ar.map { Artist((it["id"] as? Number)?.toLong() ?: 0, it["name"] as? String ?: "") },
                albumId = (al["id"] as? Number)?.toLong() ?: 0,
                album = al["name"] as? String ?: "",
                cover = al["picUrl"] as? String,
                duration = (m["dt"] as? Number)?.toLong() ?: 0,
                alias = alia?.filterNotNull()?.joinToString(" / ")?.takeIf { it.isNotEmpty() },
                vip = (m["fee"] as? Number)?.toInt() == 1,
                unavailable = st < 0,
            )
        }
    }
}

class Playlist(
    val id: Long,
    val name: String,
    val cover: String? = null,
    val count: Int = 0,
    val creator: String? = null,
    val creatorId: Long = 0,
    val subtitle: String? = null,
    /** The user's "liked songs" list. */
    val liked: Boolean = false,
    val plays: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("coverImgUrl", cover ?: JSONObject.NULL).put("trackCount", count)
        .put("creator", JSONObject().put("nickname", creator ?: JSONObject.NULL).put("userId", creatorId))
        .put("copywriter", subtitle ?: JSONObject.NULL).put("specialType", if (liked) 5 else 0).put("playCount", plays)

    companion object {
        fun from(m: JSONObject): Playlist {
            val creator = m.optJSONObject("creator")
            return Playlist(
                id = m.optLong("id"),
                name = m.optString("name"),
                cover = (m.optString("coverImgUrl").ifEmpty { m.optString("picUrl") }).takeIf { it.isNotEmpty() && it != "null" },
                count = m.optInt("trackCount"),
                creator = creator?.optString("nickname")?.takeIf { it.isNotEmpty() && it != "null" },
                creatorId = creator?.optLong("userId") ?: 0,
                subtitle = (m.optString("updateFrequency").ifEmpty { m.optString("copywriter") }).takeIf { it.isNotEmpty() && it != "null" },
                liked = m.optInt("specialType") == 5,
                plays = m.optLong("playCount"),
            )
        }

        fun list(a: JSONArray?): List<Playlist> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::from) }

        fun toJson(l: List<Playlist>) = JSONArray().apply { l.forEach { put(it.toJson()) } }
    }
}

/** An album as a row: album search results and the saved albums. */
class Album(val id: Long, val name: String, val cover: String?, val artist: String?, val count: Int, val year: String?) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("picUrl", cover ?: JSONObject.NULL).put("artistText", artist ?: JSONObject.NULL)
        .put("size", count).put("year", year ?: JSONObject.NULL)

    companion object {
        /** A search hit, a /album/sublist entry or one saved by [toJson]. */
        fun from(m: JSONObject): Album {
            val names = m.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.str("name") } }.orEmpty()
            val time = m.optLong("publishTime")
            return Album(
                id = m.optLong("id"),
                name = m.optString("name"),
                cover = m.str("picUrl") ?: m.str("blurPicUrl"),
                artist = m.str("artistText") ?: names.takeIf { it.isNotEmpty() }?.joinToString(" / ") ?: m.optJSONObject("artist")?.str("name"),
                count = m.optInt("size"),
                year = m.str("year") ?: time.takeIf { it > 0 }?.let { java.util.Calendar.getInstance().apply { timeInMillis = it }.get(java.util.Calendar.YEAR).toString() },
            )
        }

        fun list(a: JSONArray?): List<Album> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::from) }

        fun toJson(l: List<Album>) = JSONArray().apply { l.forEach { put(it.toJson()) } }
    }
}

/** An artist as a row: artist search results and the followed artists. */
class ArtistCard(val id: Long, val name: String, val pic: String?, val alias: String?, val albums: Int, val songs: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("picUrl", pic ?: JSONObject.NULL).put("aliasText", alias ?: JSONObject.NULL)
        .put("albumSize", albums).put("musicSize", songs)

    companion object {
        fun from(m: JSONObject): ArtistCard {
            val alias = m.str("aliasText") ?: m.optJSONArray("alias")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } } }
                ?.takeIf { it.isNotEmpty() }?.joinToString(" / ") ?: m.str("trans")
            return ArtistCard(
                id = m.optLong("id"),
                name = m.optString("name"),
                pic = m.str("picUrl") ?: m.str("img1v1Url"),
                alias = alias,
                albums = m.optInt("albumSize"),
                songs = m.optInt("musicSize"),
            )
        }

        fun list(a: JSONArray?): List<ArtistCard> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::from) }

        fun toJson(l: List<ArtistCard>) = JSONArray().apply { l.forEach { put(it.toJson()) } }
    }
}

class User(val id: Long, val name: String, val avatar: String?)

/** A page of songs: a playlist, an album, an artist's top songs, the daily list. */
class SongList(
    val title: String,
    val subtitle: String? = null,
    val cover: String? = null,
    val songs: MutableList<Song>,
    val sourceId: String,
    /** Set for playlists only. */
    val playlistId: Long? = null,
    val creatorId: Long = 0,
    val description: String? = null,
    val subscribed: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("title", title).put("subtitle", subtitle ?: JSONObject.NULL).put("cover", cover ?: JSONObject.NULL)
        .put("songs", JSONArray().apply { songs.forEach { put(it.toJson()) } })
        .put("sourceId", sourceId).put("playlistId", playlistId ?: JSONObject.NULL).put("creatorId", creatorId)
        .put("description", description ?: JSONObject.NULL).put("subscribed", subscribed)

    companion object {
        fun from(m: JSONObject) = SongList(
            title = m.optString("title"),
            subtitle = m.str("subtitle"),
            cover = m.str("cover"),
            songs = Song.list(m.optJSONArray("songs")).toMutableList(),
            sourceId = m.optString("sourceId"),
            playlistId = if (m.isNull("playlistId")) null else m.optLong("playlistId"),
            creatorId = m.optLong("creatorId"),
            description = m.str("description"),
            subscribed = m.optBoolean("subscribed"),
        )
    }
}

/** optString that treats a missing key and JSON null as null. */
fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotEmpty() }

class LyricLine(val time: Long, val text: String, val trans: String? = null)

/** A home page shelf: a block's own title (推荐歌单, 雷达歌单, 猜你喜欢 …) with playlists or songs. */
class Shelf(val code: String, val title: String, val lists: List<Playlist>, val songs: List<Song>) {
    fun toJson(): JSONObject = JSONObject().put("code", code).put("title", title)
        .put("lists", Playlist.toJson(lists)).put("songs", JSONArray().apply { songs.forEach { put(it.toJson()) } })

    companion object {
        fun from(m: JSONObject) = Shelf(m.optString("code"), m.optString("title"), Playlist.list(m.optJSONArray("lists")), Song.list(m.optJSONArray("songs")))
    }
}

/** A user's page: what the app shows at the top of 我的. */
class Profile(
    val id: Long,
    val name: String,
    val avatar: String?,
    val background: String?,
    val signature: String,
    val level: Int,
    val listenSongs: Int,
    val follows: Int,
    val followers: Int,
    val vipType: Int,
    /** 0 secret, 1 male, 2 female. */
    val gender: Int,
    val birthday: Long,
    val province: Int,
    val city: Int,
    val raw: JSONObject,
) {
    companion object {
        fun from(d: JSONObject): Profile {
            val p = d.optJSONObject("profile") ?: JSONObject()
            return Profile(
                id = p.optLong("userId"),
                name = p.optString("nickname"),
                avatar = p.str("avatarUrl"),
                background = p.str("backgroundUrl"),
                signature = p.str("signature") ?: "",
                level = d.optInt("level"),
                listenSongs = d.optInt("listenSongs"),
                follows = p.optInt("follows"),
                followers = p.optInt("followeds"),
                vipType = p.optInt("vipType"),
                gender = p.optInt("gender"),
                birthday = p.optLong("birthday"),
                province = p.optInt("province"),
                city = p.optInt("city"),
                raw = d,
            )
        }
    }
}

class Vip(val level: Int, val expires: Long, val black: Boolean) {
    val active get() = expires > System.currentTimeMillis()
    fun toJson(): JSONObject = JSONObject().put("level", level).put("expires", expires).put("black", black)

    companion object {
        fun from(m: JSONObject) = Vip(m.optInt("level"), m.optLong("expires"), m.optBoolean("black"))
    }
}

class Medal(val name: String, val picture: String?, val condition: String, val time: Long) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("picture", picture ?: JSONObject.NULL).put("condition", condition).put("time", time)

    companion object {
        fun from(m: JSONObject) = Medal(m.optString("name"), m.str("picture"), m.optString("condition"), m.optLong("time"))
    }
}

class LevelInfo(val level: Int, val progress: Double, val info: String) {
    fun toJson(): JSONObject = JSONObject().put("level", level).put("progress", progress).put("info", info)

    companion object {
        fun from(m: JSONObject) = LevelInfo(m.optInt("level"), m.optDouble("progress", 0.0), m.optString("info"))
    }
}

/** A row of 听歌排行: the song, how often it was played, and NetEase's 0-100 score against the top song. */
class RankEntry(val song: Song, val plays: Int, val score: Int) {
    fun toJson(): JSONObject = JSONObject().put("song", song.toJson()).put("plays", plays).put("score", score)

    companion object {
        fun list(a: JSONArray?): List<RankEntry> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { i ->
            val e = a.optJSONObject(i) ?: return@mapNotNull null
            val s = e.optJSONObject("song") ?: return@mapNotNull null
            RankEntry(Song.from(s), if (e.has("plays")) e.optInt("plays") else e.optInt("playCount"), e.optInt("score"))
        }
    }
}

class Comment(
    val id: Long,
    val userId: Long,
    val name: String,
    val avatar: String?,
    val content: String,
    val time: Long,
    val timeText: String?,
    var likes: Int,
    var liked: Boolean,
    val replies: Int,
    val location: String?,
    /** "@name: what they said" for a reply. */
    val replyTo: String?,
    val replyToId: Long?,
    val vipIcon: String?,
) {
    companion object {
        fun from(c: JSONObject): Comment {
            val u = c.optJSONObject("user") ?: JSONObject()
            val re = c.optJSONArray("beReplied")?.optJSONObject(0)
            val reUser = re?.optJSONObject("user")
            val rights = u.optJSONObject("vipRights")
            val vip = rights?.optJSONObject("associator")?.str("iconUrl") ?: rights?.optJSONObject("musicPackage")?.str("iconUrl")
            val floor = c.optJSONObject("showFloorComment")
            return Comment(
                id = c.optLong("commentId"),
                userId = u.optLong("userId"),
                name = u.optString("nickname"),
                avatar = u.str("avatarUrl"),
                content = c.optString("content"),
                time = c.optLong("time"),
                timeText = c.str("timeStr"),
                likes = c.optInt("likedCount"),
                liked = c.optBoolean("liked"),
                replies = floor?.optInt("replyCount") ?: c.optInt("replyCount"),
                location = c.optJSONObject("ipLocation")?.str("location"),
                replyTo = re?.let { "@${reUser?.optString("nickname") ?: ""}: ${it.optString("content")}" },
                replyToId = re?.optLong("beRepliedCommentId"),
                vipIcon = vip,
            )
        }
    }
}

class CommentPage(val comments: List<Comment>, val hasMore: Boolean, val cursor: String, val total: Int)

/** One row of 私信: who, what they last said, how many unread. */
class Conversation(val user: User, val last: String, val time: Long, val unread: Int)

/** One private message, already read out of NetEase's JSON-in-a-string. */
class ChatMsg(
    val id: Long,
    val fromId: Long,
    val time: Long,
    val text: String,
    /** A shared song, album or playlist, or a card from an official account. */
    val cardTitle: String? = null,
    val cardSub: String? = null,
    val cardPic: String? = null,
    val song: Song? = null,
    val playlistId: Long? = null,
    val albumId: Long? = null,
)

/** A row of 评论 / @我 / 通知: who, what, when, and what it points at. */
class Notice(
    val user: User?,
    val title: String,
    val body: String,
    val time: Long,
    val song: Song? = null,
    val playlist: Playlist? = null,
)

class Unread(val msg: Int, val comment: Int, val forward: Int, val notice: Int) {
    val total get() = msg + comment + forward + notice
}
