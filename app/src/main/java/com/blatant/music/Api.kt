package com.blatant.music

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ApiError(message: String, val code: Int = 0) : Exception(message)

/** NetEase, through [Ncm] (encryption, cookies). Every call runs and parses on the IO pool. */
object Api {
    private fun check(text: String?): JSONObject {
        val o = try {
            JSONObject(if (text.isNullOrEmpty()) "{}" else text)
        } catch (e: Exception) {
            throw ApiError(L("Bad answer", "返回数据有误"))
        }
        if (o.has("code")) {
            val code = o.optInt("code", 200)
            if (code != 200) {
                val msg = o.str("message") ?: o.str("msg") ?: L("Error $code", "错误 $code")
                throw ApiError(if (code == 301) L("Log in first", "请先登录") else msg, code)
            }
        }
        return o
    }

    private suspend fun <T> io(path: String, block: () -> T): T = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        try {
            block().also { log("api", "$path ${(System.nanoTime() - t0) / 1_000_000}ms") }
        } catch (e: ApiError) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw ApiError(L("Timed out", "请求超时"))
        } catch (e: java.io.IOException) {
            log("api", "$path: $e")
            throw ApiError(L("Network error", "网络错误"))
        }
    }

    suspend fun weapi(path: String, data: JSONObject = JSONObject()): JSONObject = io(path) { check(ncm.weapi(path, data.toString())) }
    suspend fun eapi(path: String, data: JSONObject = JSONObject()): JSONObject = io(path) { check(ncm.eapi(path, data.toString())) }
    private suspend fun app(path: String, data: JSONObject = JSONObject()): JSONObject = io(path) { check(ncm.appEapi(path, data.toString())) }

    private fun obj(vararg kv: Pair<String, Any?>) = JSONObject().apply { for ((k, v) in kv) put(k, v ?: JSONObject.NULL) }

    // ---- decorations ----

    /** NetEase's player decorations by group, as the official app's 装扮 page asks for them; only those with a package. */
    suspend fun dressGroups(): List<DressGroup> {
        val a = app("/api/playermode/group/list").optJSONArray("data") ?: JSONArray()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { g ->
            val name = g.str("groupName") ?: ""
            val items = g.optJSONArray("list") ?: JSONArray()
            DressGroup(g.str("groupKey") ?: name, name,
                (0 until items.length()).mapNotNull { items.optJSONObject(it) }.map { DressItem.fromApi(it, name) }.filter { it.zip != null })
        }.filter { it.items.isNotEmpty() }
    }

    // ---- account ----

    suspend fun account(): User? {
        val p = weapi("/w/nuser/account/get").optJSONObject("profile") ?: return null
        return User(p.optLong("userId"), p.optString("nickname"), p.str("avatarUrl"))
    }

    suspend fun userPlaylists(uid: Long): List<Playlist> =
        Playlist.list(weapi("/user/playlist", obj("uid" to uid, "limit" to 1000, "offset" to 0, "includeVideo" to true)).optJSONArray("playlist"))

    suspend fun likedIds(uid: Long): Set<Long> {
        val a = weapi("/song/like/get", obj("uid" to uid)).optJSONArray("ids") ?: return emptySet()
        return (0 until a.length()).mapTo(HashSet()) { a.optLong(it) }
    }

    suspend fun like(id: Long, on: Boolean) {
        weapi("/radio/like?alg=itembased&trackId=$id&like=$on&time=3", obj("alg" to "itembased", "trackId" to id, "like" to on, "time" to "3"))
    }

    // ---- lists ----

    suspend fun daily(): SongList {
        val d = weapi("/v3/discovery/recommend/songs").optJSONObject("data") ?: JSONObject()
        val songs = Song.list(d.optJSONArray("dailySongs"))
        // The list has no picture of its own; the first song's cover stands in.
        return SongList(L("Daily songs", "每日推荐"), L("Made for you, new every day", "根据你的口味生成，每天更新"), songs.firstOrNull { it.cover != null }?.cover, songs.toMutableList(), "daily")
    }

    suspend fun heartbeat(seed: Long, likedList: Long): List<Song> {
        val a = weapi("/playmode/intelligence/list", obj("songId" to seed, "type" to "fromPlayOne", "playlistId" to likedList, "startMusicId" to seed, "count" to 1))
        val data = a.optJSONArray("data") ?: return emptyList()
        val infos = JSONArray()
        for (i in 0 until data.length()) data.optJSONObject(i)?.optJSONObject("songInfo")?.let { infos.put(it) }
        return Song.list(infos)
    }

    /** Personal FM (the app's 私人漫游): 1 to 3 songs per ask, also for a guest. */
    suspend fun personalFm(): List<Song> = Song.list(weapi("/v1/radio/get").optJSONArray("data"))

    /** The roaming bin: NetEase stops picking this song for the listener. */
    suspend fun fmTrash(id: Long) {
        weapi("/radio/trash/add?alg=RT&songId=$id&time=25", obj("songId" to id, "alg" to "RT", "time" to 25))
    }

    /** NetEase gives only 5 similar songs per song, so the songs similar to those 5 follow them. */
    suspend fun similar(song: Song): SongList = coroutineScope {
        val first = similarTo(song.id)
        val more = first.map { s -> async { try { similarTo(s.id) } catch (_: Exception) { emptyList() } } }.awaitAll()
        val seen = hashSetOf(song.id)
        val songs = ArrayList<Song>()
        for (s in first) if (seen.add(s.id)) songs += s
        for (i in 0 until 5) for (m in more) if (i < m.size && seen.add(m[i].id)) songs += m[i]
        SongList(L("Similar to ${song.name}", "${song.name} 的相似歌曲"), song.artistText, song.cover, songs, "similar:${song.id}")
    }

    private suspend fun similarTo(id: Long) = Song.list(weapi("/v1/discovery/simiSong", obj("songid" to id, "limit" to 50, "offset" to 0)).optJSONArray("songs"))

    /** Blocks shown on the home page, in the official app's order, with English names (NetEase's own titles are Chinese). */
    private val shelfNames = linkedMapOf(
        "HOMEPAGE_BLOCK_PLAYLIST_RCMD" to "Recommended playlists",
        "HOMEPAGE_BLOCK_STYLE_RCMD" to "Songs you may like",
        "HOMEPAGE_BLOCK_MGC_PLAYLIST" to "Your radar",
        "HOMPAGE_BLOCK_VIP_RCMD" to "VIP picks",
        "HOMEPAGE_BLOCK_OFFICIAL_PLAYLIST" to "For the moment",
    )
    private val shelfCodes = shelfNames.keys.toList()

    /** In Chinese, for a block (or an old saved copy) that came without NetEase's own title. */
    private val shelfNamesZh = mapOf(
        "HOMEPAGE_BLOCK_PLAYLIST_RCMD" to "推荐歌单",
        "HOMEPAGE_BLOCK_STYLE_RCMD" to "猜你喜欢",
        "HOMEPAGE_BLOCK_MGC_PLAYLIST" to "雷达歌单",
        "HOMPAGE_BLOCK_VIP_RCMD" to "VIP 专属推荐",
        "HOMEPAGE_BLOCK_OFFICIAL_PLAYLIST" to "此刻的歌单",
    )

    /** A home block's heading: NetEase's own (Chinese) title in Chinese, the English name otherwise. */
    fun shelfTitle(s: Shelf): String =
        if (Lang.zh) s.title.takeIf { it.isNotEmpty() && it != shelfNames[s.code] } ?: shelfNamesZh[s.code] ?: s.title
        else shelfNames[s.code] ?: s.title

    /**
     * The phone app's home page (发现), asked as the Android app does: asked as the desktop
     * or web player, NetEase gives other picks than the official app shows. Two pages, as
     * the app loads them while you scroll. [refresh] (pulling down) asks for new picks.
     */
    suspend fun home(refresh: Boolean): List<Shelf> {
        val found = LinkedHashMap<String, Shelf>()
        var cursor: String? = null
        for (page in 0 until 2) {
            val d = app("/api/homepage/block/page", obj("refresh" to (refresh && page == 0), "cursor" to cursor)).optJSONObject("data") ?: break
            val blocks = d.optJSONArray("blocks") ?: JSONArray()
            for (i in 0 until blocks.length()) {
                val b = blocks.optJSONObject(i) ?: continue
                val code = b.optString("blockCode")
                if (code !in shelfCodes) continue
                // NetEase's own heading (Chinese); shelfTitle() picks it or the English name
                val head = b.optJSONObject("uiElement")
                val title = head?.optJSONObject("subTitle")?.str("title") ?: head?.optJSONObject("mainTitle")?.str("title") ?: ""
                val lists = ArrayList<Playlist>()
                val songs = ArrayList<Song>()
                val creatives = b.optJSONArray("creatives") ?: JSONArray()
                for (c in 0 until creatives.length()) {
                    val res = creatives.optJSONObject(c)?.optJSONArray("resources") ?: continue
                    for (r in 0 until res.length()) {
                        val x = res.optJSONObject(r) ?: continue
                        val ui = x.optJSONObject("uiElement") ?: JSONObject()
                        val ext = x.optJSONObject("resourceExtInfo") ?: JSONObject()
                        when (x.optString("resourceType")) {
                            "list" -> {
                                val id = x.optString("resourceId").toLongOrNull() ?: continue
                                lists += Playlist(id, ui.optJSONObject("mainTitle")?.optString("title") ?: "", ui.optJSONObject("image")?.str("imageUrl"), plays = ext.optLong("playCount"))
                            }
                            "song" -> ext.optJSONObject("song")?.let { songs += Song.from(it) }
                        }
                    }
                }
                if (lists.isNotEmpty() || songs.isNotEmpty()) found[code] = Shelf(code, title, lists, songs)
            }
            if (!d.optBoolean("hasMore")) break
            cursor = d.opt("cursor")?.toString() ?: break
        }
        return shelfCodes.mapNotNull { found[it] }
    }

    suspend fun charts(): List<Playlist> = Playlist.list(weapi("/toplist").optJSONArray("list"))

    suspend fun playlist(id: Long): SongList {
        val a = weapi("/v6/playlist/detail", obj("id" to id, "n" to 100000, "s" to 8))
        val p = a.optJSONObject("playlist") ?: throw ApiError(L("No playlist", "歌单不存在"))
        val songs = Song.list(p.optJSONArray("tracks"), a.optJSONArray("privileges")).toMutableList()
        val idsArr = p.optJSONArray("trackIds") ?: JSONArray()
        val ids = (0 until idsArr.length()).map { idsArr.optJSONObject(it)?.optLong("id") ?: 0L }
        if (songs.size < ids.size) {
            val got = HashMap<Long, Song>()
            songs.forEach { got[it.id] = it }
            val missing = ids.filter { it !in got }
            for (part in missing.chunked(500)) details(part).forEach { got[it.id] = it }
            songs.clear()
            ids.mapNotNullTo(songs) { got[it] }
        }
        val creator = p.optJSONObject("creator")
        val plays = p.optLong("playCount")
        return SongList(
            title = p.optString("name"),
            subtitle = listOfNotNull(creator?.str("nickname"), if (plays > 0) L("${Fmt.count(plays)} plays", "播放${Fmt.count(plays)}次") else null).joinToString(" · "),
            cover = p.str("coverImgUrl"),
            songs = songs,
            sourceId = "playlist:$id",
            playlistId = id,
            creatorId = creator?.optLong("userId") ?: 0,
            description = p.str("description"),
            subscribed = p.optBoolean("subscribed"),
        )
    }

    suspend fun details(ids: List<Long>): List<Song> {
        val c = JSONArray().apply { ids.forEach { put(JSONObject().put("id", it)) } }.toString()
        val a = weapi("/v3/song/detail", obj("c" to c))
        return Song.list(a.optJSONArray("songs"), a.optJSONArray("privileges"))
    }

    /** An album's songs; signed in, also whether it is saved (album/detail/dynamic isSub). */
    suspend fun album(id: Long): SongList = coroutineScope {
        val sub = async { if (Account.loggedIn) runCatching { weapi("/album/detail/dynamic", obj("id" to id)).optBoolean("isSub") }.getOrNull() else null }
        val a = weapi("/v1/album/$id")
        val al = a.optJSONObject("album") ?: JSONObject()
        val year = al.optLong("publishTime").takeIf { it > 0 }?.let { java.util.Calendar.getInstance().apply { timeInMillis = it }.get(java.util.Calendar.YEAR).toString() }
        SongList(
            title = al.optString("name"),
            subtitle = listOfNotNull(al.optJSONObject("artist")?.str("name"), year).joinToString(" · "),
            cover = al.str("picUrl"),
            songs = Song.list(a.optJSONArray("songs")).toMutableList(),
            sourceId = "album:$id",
            subscribed = sub.await() ?: Account.albums.any { it.id == id },
        )
    }

    /** An artist's top songs; signed in, artist.followed says whether they are followed. */
    suspend fun artist(id: Long): SongList {
        val a = weapi("/v1/artist/$id")
        val ar = a.optJSONObject("artist") ?: JSONObject()
        val alias = ar.optJSONArray("alias")?.let { x -> (0 until x.length()).joinToString(" / ") { x.optString(it) } }?.takeIf { it.isNotEmpty() }
        return SongList(
            title = ar.optString("name"),
            subtitle = listOfNotNull(alias, L("Top songs", "热门歌曲")).joinToString(" · "),
            cover = ar.str("picUrl") ?: ar.str("img1v1Url"),
            songs = Song.list(a.optJSONArray("hotSongs")).toMutableList(),
            sourceId = "artist:$id",
            description = ar.str("briefDesc"),
            subscribed = if (ar.has("followed")) ar.optBoolean("followed") else Account.artists.any { it.id == id },
        )
    }

    suspend fun saveAlbum(id: Long, on: Boolean) { weapi("/album/${if (on) "sub" else "unsub"}", obj("id" to id)) }

    suspend fun followArtist(id: Long, on: Boolean) { weapi("/artist/${if (on) "sub" else "unsub"}", obj("artistId" to id, "artistIds" to "[$id]")) }

    /** Every saved album (NetEase pages them; 100 a page, newest first). */
    suspend fun savedAlbums(): List<Album> = pagedSublist("/album/sublist", Album::list)

    /** Every followed artist, the same way. */
    suspend fun followedArtists(): List<ArtistCard> = pagedSublist("/artist/sublist", ArtistCard::list)

    private suspend fun <T> pagedSublist(path: String, read: (JSONArray?) -> List<T>): List<T> {
        val all = ArrayList<T>()
        var offset = 0
        while (offset < 2000) {
            val r = weapi(path, obj("limit" to 100, "offset" to offset, "total" to true))
            val page = read(r.optJSONArray("data"))
            all += page
            offset += 100
            if (page.isEmpty() || !r.optBoolean("hasMore")) break
        }
        return all
    }

    suspend fun searchSongs(words: String, offset: Int): Pair<List<Song>, Int> {
        val r = eapi("/api/cloudsearch/pc", obj("s" to words, "type" to 1, "limit" to 30, "offset" to offset, "total" to true)).optJSONObject("result") ?: JSONObject()
        return Song.list(r.optJSONArray("songs")) to r.optInt("songCount")
    }

    suspend fun searchPlaylists(words: String, offset: Int): Pair<List<Playlist>, Int> {
        val r = eapi("/api/cloudsearch/pc", obj("s" to words, "type" to 1000, "limit" to 30, "offset" to offset, "total" to true)).optJSONObject("result") ?: JSONObject()
        return Playlist.list(r.optJSONArray("playlists")) to r.optInt("playlistCount")
    }

    suspend fun searchAlbums(words: String, offset: Int): Pair<List<Album>, Int> {
        val r = eapi("/api/cloudsearch/pc", obj("s" to words, "type" to 10, "limit" to 30, "offset" to offset, "total" to true)).optJSONObject("result") ?: JSONObject()
        return Album.list(r.optJSONArray("albums")) to r.optInt("albumCount")
    }

    suspend fun searchArtists(words: String, offset: Int): Pair<List<ArtistCard>, Int> {
        val r = eapi("/api/cloudsearch/pc", obj("s" to words, "type" to 100, "limit" to 30, "offset" to offset, "total" to true)).optJSONObject("result") ?: JSONObject()
        return ArtistCard.list(r.optJSONArray("artists")) to r.optInt("artistCount")
    }

    suspend fun lyrics(id: Long): List<LyricLine> = io("/song/lyric") {
        val m = JSONObject(ncm.get("https://music.163.com/api/song/lyric?id=$id&lv=-1&tv=-1") ?: "{}")
        val lines = parseLrc(m.optJSONObject("lrc")?.optString("lyric") ?: "")
        val trans = parseLrc(m.optJSONObject("tlyric")?.optString("lyric") ?: "").associate { it.time to it.text }
        lines.map { LyricLine(it.time, it.text, trans[it.time]) }
    }

    private val tag = Regex("""\[(\d+):(\d+)(?:[.:](\d+))?]""")

    /** LRC lines, several time tags per line allowed, plus NetEase's JSON credit lines. */
    fun parseLrc(text: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("{")) {
                try {
                    val j = JSONObject(line)
                    val c = j.optJSONArray("c") ?: JSONArray()
                    val words = (0 until c.length()).joinToString("") { c.optJSONObject(it)?.optString("tx") ?: "" }.trim()
                    if (words.isNotEmpty()) out += LyricLine(j.optLong("t"), words)
                } catch (_: Exception) {}
                continue
            }
            val tags = tag.findAll(line).toList()
            if (tags.isEmpty()) continue
            val words = line.substring(tags.last().range.last + 1).trim()
            if (words.isEmpty()) continue
            for (t in tags) {
                val frac = (t.groupValues[3].ifEmpty { "0" }).padEnd(3, '0').substring(0, 3)
                out += LyricLine(t.groupValues[1].toLong() * 60000 + t.groupValues[2].toLong() * 1000 + frac.toLong(), words)
            }
        }
        out.sortBy { it.time }
        return out
    }

    // ---- the signed-in account: its page and the edits the official app allows ----

    suspend fun profile(uid: Long): Profile = Profile.from(weapi("/v1/user/detail/$uid"))

    suspend fun level(): LevelInfo {
        val d = weapi("/user/level").optJSONObject("data") ?: JSONObject()
        return LevelInfo(d.optInt("level"), d.optDouble("progress", 0.0), d.optString("info").replace("$", " · "))
    }

    /** Total listening time in hours (NetEase counts seconds). */
    suspend fun listenHours(): Int {
        val d = eapi("/api/content/activity/listen/data/total").optJSONObject("data") ?: JSONObject()
        return Math.round(d.optDouble("totalDuration", 0.0) / 3600).toInt()
    }

    suspend fun vip(uid: Long): Vip {
        val d = weapi("/music-vip-membership/client/vip/info", obj("userId" to "$uid")).optJSONObject("data") ?: JSONObject()
        val blackUntil = d.optJSONObject("associator")?.optLong("expireTime") ?: 0
        val packUntil = d.optJSONObject("musicPackage")?.optLong("expireTime") ?: 0
        return Vip(d.optInt("redVipLevel"), maxOf(blackUntil, packUntil), blackUntil >= packUntil && blackUntil > 0)
    }

    /** 听歌排行: [week] is the last seven days, else all time; 100 songs at most. */
    suspend fun ranking(uid: Long, week: Boolean): List<RankEntry> =
        RankEntry.list(weapi("/v1/play/record", obj("uid" to uid, "type" to if (week) 1 else 0)).optJSONArray(if (week) "weekData" else "allData"))

    suspend fun medals(uid: Long): Pair<Int, List<Medal>> {
        val d = eapi("/api/medal/user/page", obj("uid" to "$uid")).optJSONObject("data") ?: JSONObject()
        val a = d.optJSONArray("obtainMedals") ?: JSONArray()
        val list = (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let { Medal(it.optString("medalName"), it.str("medalPicUrl"), it.optString("acceptCondition"), it.optLong("obtainTime")) }
        }
        return (if (d.has("medalNum")) d.optInt("medalNum") else list.size) to list
    }

    /** NetEase wants every field back, so the unchanged ones come from [p]. */
    suspend fun updateProfile(p: Profile, name: String, signature: String, gender: Int) {
        eapi("/api/user/profile/update", obj("birthday" to p.birthday, "city" to p.city, "gender" to gender, "nickname" to name, "province" to p.province, "signature" to signature))
    }

    suspend fun upload(path: String): String = io("upload") { ncm.uploadImage(File(path).readBytes(), "image") }

    suspend fun setAvatar(path: String) {
        val id = upload(path)
        eapi("/api/user/avatar/upload/v1", obj("imgid" to id))
    }

    // ---- playlist edits ----

    suspend fun createList(name: String): Long {
        val a = weapi("/playlist/create", obj("name" to name, "privacy" to "0", "type" to "NORMAL"))
        return a.optJSONObject("playlist")?.optLong("id") ?: a.optLong("id")
    }

    suspend fun deleteList(id: Long) { weapi("/playlist/remove", obj("ids" to "[$id]")) }
    suspend fun renameList(id: Long, name: String) { eapi("/api/playlist/update/name", obj("id" to id, "name" to name)) }
    suspend fun describeList(id: Long, desc: String) { eapi("/api/playlist/desc/update", obj("id" to id, "desc" to desc)) }

    suspend fun setListCover(id: Long, path: String) {
        val img = upload(path)
        weapi("/playlist/cover/update", obj("id" to id, "coverImgId" to img))
    }

    suspend fun subscribe(id: Long, on: Boolean) {
        if (on) io("/api/playlist/subscribe") { check(ncm.eapiChecked("/api/playlist/subscribe", obj("id" to id, "checkToken" to CHECK).toString())) }
        else eapi("/api/playlist/unsubscribe", obj("id" to id))
    }

    private const val CHECK = "9ca17ae2e6ffcda170e2e6ee8af14fbabdb988f225b3868eb2c15a879b9a83d274a790ac8ff54a97b889d5d42af0feaec3b92af58cff99c470a7eafd88f75e839a9ea7c14e909da883e83fb692a3abdb6b92adee9e"

    /** Adds or removes songs; NetEase sometimes answers 512 and wants the ids twice. */
    suspend fun tracks(playlist: Long, ids: List<Long>, add: Boolean) {
        fun body(list: List<Long>) = obj("op" to if (add) "add" else "del", "pid" to playlist, "trackIds" to JSONArray(list.map { "$it" }).toString(), "imme" to "true")
        try {
            eapi("/api/playlist/manipulate/tracks", body(ids))
        } catch (e: ApiError) {
            if (e.code != 512) throw e
            eapi("/api/playlist/manipulate/tracks", body(ids + ids))
        }
    }

    // ---- comments (thread R_SO_4_<id>) ----

    private fun thread(song: Long) = "R_SO_4_$song"

    /** [sort]: 1 recommended, 2 hot, 3 newest. [cursor]: the previous page's, for newest. */
    suspend fun comments(song: Long, sort: Int, pageNo: Int, cursor: String?): CommentPage {
        val c = when (sort) { 2 -> "normalHot#${(pageNo - 1) * 20}"; 3 -> cursor ?: "0"; else -> "${(pageNo - 1) * 20}" }
        val d = eapi("/api/v2/resource/comments", obj("threadId" to thread(song), "pageNo" to pageNo, "showInner" to true, "pageSize" to 20, "cursor" to c, "sortType" to if (sort == 1) 99 else sort))
            .optJSONObject("data") ?: JSONObject()
        val a = d.optJSONArray("comments") ?: JSONArray()
        val list = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.takeIf { it.has("commentId") }?.let(Comment::from) }
        return CommentPage(list, d.optBoolean("hasMore"), d.opt("cursor")?.toString() ?: "", d.optInt("totalCount"))
    }

    suspend fun commentTotal(song: Long): Int =
        weapi("/v1/resource/comments/${thread(song)}", obj("rid" to song, "limit" to 1, "offset" to 0, "beforeTime" to 0)).optInt("total")

    /** Replies under [parent], older pages by [time] (-1 for the first). */
    suspend fun floor(song: Long, parent: Long, time: Long): Triple<List<Comment>, Boolean, Long> {
        val d = weapi("/resource/comment/floor/get", obj("parentCommentId" to parent, "threadId" to thread(song), "time" to time, "limit" to 20)).optJSONObject("data") ?: JSONObject()
        val a = d.optJSONArray("comments") ?: JSONArray()
        val list = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.takeIf { it.has("commentId") }?.let(Comment::from) }
        return Triple(list, d.optBoolean("hasMore"), if (d.has("time")) d.optLong("time") else list.lastOrNull()?.time ?: -1)
    }

    suspend fun likeComment(song: Long, comment: Long, on: Boolean) { weapi("/v1/comment/${if (on) "like" else "unlike"}", obj("threadId" to thread(song), "commentId" to comment)) }
    suspend fun postComment(song: Long, content: String) { weapi("/resource/comments/add", obj("threadId" to thread(song), "content" to content)) }
    suspend fun replyComment(song: Long, comment: Long, content: String) { weapi("/resource/comments/reply", obj("threadId" to thread(song), "commentId" to comment, "content" to content)) }
    suspend fun deleteComment(song: Long, comment: Long) { weapi("/resource/comments/delete", obj("threadId" to thread(song), "commentId" to comment)) }

    // ---- 我的消息: private messages, comments on you, @me, notices ----

    suspend fun unread(): Unread {
        val a = weapi("/pl/count")
        return Unread(a.optInt("msg"), a.optInt("comment"), a.optInt("forward"), a.optInt("notice"))
    }

    suspend fun conversations(offset: Int): Pair<List<Conversation>, Boolean> {
        val a = weapi("/msg/private/users", obj("offset" to offset, "limit" to 30, "total" to "true"))
        val m = a.optJSONArray("msgs") ?: JSONArray()
        val list = (0 until m.length()).mapNotNull { i ->
            val x = m.optJSONObject(i) ?: return@mapNotNull null
            val u = x.optJSONObject("fromUser") ?: return@mapNotNull null
            val msg = readMsg(0, u.optLong("userId"), 0, x.optString("lastMsg"))
            Conversation(User(u.optLong("userId"), u.optString("nickname"), u.str("avatarUrl")), msg.cardTitle?.takeIf { msg.text.isEmpty() } ?: msg.text, x.optLong("lastMsgTime"), x.optInt("newMsgCount"))
        }
        return list to a.optBoolean("more")
    }

    /** Older messages with [uid] before [before] (0 for the newest); oldest first. */
    suspend fun history(uid: Long, before: Long): Pair<List<ChatMsg>, Boolean> {
        val a = weapi("/msg/private/history", obj("userId" to uid, "limit" to 30, "time" to before, "total" to "true"))
        val m = a.optJSONArray("msgs") ?: JSONArray()
        val list = (0 until m.length()).mapNotNull { i ->
            val x = m.optJSONObject(i) ?: return@mapNotNull null
            readMsg(x.optLong("id"), x.optJSONObject("fromUser")?.optLong("userId") ?: 0, x.optLong("time"), x.optString("msg"))
        }
        return list.sortedBy { it.time } to a.optBoolean("more")
    }

    /** A message body is JSON inside a string: text, or a shared song / album / playlist, or a card. */
    private fun readMsg(id: Long, from: Long, time: Long, raw: String): ChatMsg {
        val j = try { JSONObject(raw) } catch (_: Exception) { return ChatMsg(id, from, time, raw) }
        val text = j.str("msg") ?: j.str("title") ?: ""
        j.optJSONObject("song")?.let { s -> val song = Song.from(s); return ChatMsg(id, from, time, text, song.name, song.artistText, song.cover, song = song) }
        j.optJSONObject("album")?.let { al -> return ChatMsg(id, from, time, text, al.optString("name"), al.optJSONObject("artist")?.str("name"), al.str("picUrl") ?: al.str("blurPicUrl"), albumId = al.optLong("id")) }
        j.optJSONObject("playlist")?.let { p -> return ChatMsg(id, from, time, text, p.optString("name"), p.optJSONObject("creator")?.str("nickname"), p.str("coverImgUrl"), playlistId = p.optLong("id")) }
        j.optJSONObject("generalMsg")?.let { g -> return ChatMsg(id, from, time, text, g.str("title"), g.str("noticeMsg")?.takeIf { it != g.str("title") }, g.str("cover")) }
        return ChatMsg(id, from, time, text)
    }

    suspend fun sendText(uid: Long, text: String) {
        weapi("/msg/private/send", obj("type" to "text", "msg" to text, "userIds" to "[$uid]"))
    }

    /** Comments people left on yours (评论). */
    suspend fun commentsToMe(uid: Long, before: Long): Pair<List<Notice>, Boolean> {
        val a = weapi("/v1/user/comments/$uid", obj("beforeTime" to if (before > 0) "$before" else "-1", "limit" to 30, "total" to "true", "uid" to uid))
        val c = a.optJSONArray("comments") ?: JSONArray()
        val list = (0 until c.length()).mapNotNull { i ->
            val x = c.optJSONObject(i) ?: return@mapNotNull null
            val u = x.optJSONObject("user")
            val res = try { JSONObject(x.optString("resourceJson")) } catch (_: Exception) { null }
            val song = res?.takeIf { x.optString("threadId").startsWith("R_SO_4_") }?.let {
                Song(it.optLong("id"), it.optString("name"), emptyList(), 0, "", it.str("coverUrl") ?: it.str("picUrl"), 0)
            }
            Notice(u?.let { User(it.optLong("userId"), it.optString("nickname"), it.str("avatarUrl")) },
                x.optString("content"), x.str("beRepliedContent") ?: "", x.optLong("time"), song = song)
        }
        return list to a.optBoolean("more")
    }

    /** @我. */
    suspend fun forwards(offset: Int): Pair<List<Notice>, Boolean> {
        val a = weapi("/forwards/get", obj("offset" to offset, "limit" to 30, "total" to "true"))
        val f = a.optJSONArray("forwards") ?: JSONArray()
        val list = (0 until f.length()).mapNotNull { i ->
            val x = f.optJSONObject(i) ?: return@mapNotNull null
            val u = x.optJSONObject("user")
            val json = try { JSONObject(x.optString("json")) } catch (_: Exception) { JSONObject() }
            Notice(u?.let { User(it.optLong("userId"), it.optString("nickname"), it.str("avatarUrl")) }, json.str("msg") ?: x.optString("msg"), "", x.optLong("time"))
        }
        return list to a.optBoolean("more")
    }

    /** 通知: saves of your playlists, likes, system notes. */
    suspend fun notices(lastTime: Long): Triple<List<Notice>, Boolean, Long> {
        val a = weapi("/msg/notices", obj("limit" to 30, "time" to if (lastTime > 0) lastTime else -1))
        val n = a.optJSONArray("notices") ?: JSONArray()
        val list = (0 until n.length()).mapNotNull { i ->
            val x = n.optJSONObject(i) ?: return@mapNotNull null
            val j = try { JSONObject(x.optString("notice")) } catch (_: Exception) { return@mapNotNull null }
            val u = j.optJSONObject("user")?.let { User(it.optLong("userId"), it.optString("nickname"), it.str("avatarUrl")) }
            val time = x.optLong("time")
            when (j.optInt("type")) {
                2 -> j.optJSONObject("playlist")?.let { p -> Notice(u, L("Saved your playlist", "收藏了你的歌单"), p.optString("name"), time, playlist = Playlist.from(p)) }
                6 -> j.optJSONObject("comment")?.let { c ->
                    val sid = c.optString("threadId").removePrefix("R_SO_4_").toLongOrNull()
                    Notice(u, L("Liked your comment", "赞了你的评论"), c.optString("content"), time, song = sid?.let { Song(it, "", emptyList(), 0, "", null, 0) })
                }
                10 -> j.optJSONObject("generalNotice")?.let { g -> Notice(u, g.str("actionDesc") ?: L("Notice", "通知"), g.optString("content"), time) }
                else -> Notice(u, L("Notice", "通知"), j.str("msg") ?: "", time)
            }
        }
        return Triple(list, a.optBoolean("more"), a.optLong("lastTime"))
    }
}
