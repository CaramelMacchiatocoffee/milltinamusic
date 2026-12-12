package com.blatant.music

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.async
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** A glass bar pinned over a page's list (the list scrolls on under it). */
class GlassPage(act: MainActivity) {
    val root = GlassRoot(act)
    val list = Rv(act)
    val bar = GlassView(act).apply { tint = if (isDark) 0x99000000.toInt() else 0xB3FFFFFF.toInt(); rim = false }
    val content = FrameLayout(act)

    init {
        content.addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
    }
}

/** 回到顶部: a glass pill under the top bar once you scroll back up a long list. */
@SuppressLint("ViewConstructor")
class JumpTop(act: MainActivity, private val list: Rv, top: () -> Int) : GlassView(act) {
    private var shown = false

    init {
        tint = if (isDark) 0xB3141414.toInt() else 0xCCFFFFFF.toInt()
        rounded = true
        addView(act.row {
            setPadding(12.dp, 0, 14.dp, 0)
            addView(ImageView(context).apply { setImageDrawable(Ico.down.copy(C.fg)); rotation = 180f }, linLp(18.dp, 18.dp).apply { marginEnd = 4.dp })
            addView(context.text(L("Back to top", "回到顶部"), 13f, C.fg))
        }, FrameLayout.LayoutParams(WRAP, 34.dp))
        translationY = -80.dp.toFloat()
        visibility = INVISIBLE
        setOnClickListener {
            list.stopScroll()
            if (list.firstVisible() > 30) list.scrollToPosition(12)
            list.smoothScrollToPosition(0)
            show(false)
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val far = list.offsetY() > screenH * 2
                if (dy < -12 && far) show(true) else if (dy > 12 || !far) show(false)
            }
        })
        post { (layoutParams as? FrameLayout.LayoutParams)?.topMargin = top() + 8.dp; requestLayout() }
    }

    private fun show(on: Boolean) {
        if (on == shown) return
        shown = on
        visibility = VISIBLE
        spring(this, DynamicAnimation.TRANSLATION_Y, if (on) 0f else -80.dp.toFloat(), 500f, 0.8f)
    }
}

/** 我的: search, the app's own home shelves (Daily songs first), your playlists. Pull down to refresh. */
class HomePage(act: MainActivity) : Page(act) {
    private val page = GlassPage(act)
    private val adapter = Items()
    private var shelves: List<Shelf> = emptyList()
    private var error: String? = null
    private var fresh = false
    private var account = -1

    override fun build(): View {
        page.list.adapter = adapter
        page.list.setPadding(0, Insets.top + 58.dp, 0, Insets.listEnd)
        page.list.onRefresh = { reload(true); Account.refresh() }
        page.list.withPullSpinner(page.content) { Insets.top + 58.dp }
        page.bar.addView(topBar(), FrameLayout.LayoutParams(MATCH, Insets.top + 58.dp))
        page.root.addView(JumpTop(act, page.list) { Insets.top + 58.dp }, FrameLayout.LayoutParams(WRAP, 34.dp, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        Account.listeners += accountChanged
        player.listeners += playerChanged
        showSaved()
        accountChanged()
        return page.root
    }

    private var lastHasSong = false
    private val playerChanged: () -> Unit = {
        // the list's end clears the song bar once there is one
        val has = player.current != null
        if (has != lastHasSong) { lastHasSong = has; page.list.setPadding(0, page.list.paddingTop, 0, Insets.listEnd) }
    }

    private val accountChanged: () -> Unit = {
        if (Account.version != account) {
            account = Account.version
            reload(false)
        }
        render()
    }

    override fun onClose() {
        Account.listeners -= accountChanged
        player.listeners -= playerChanged
        super.onClose()
    }

    override fun onReselect() { page.list.smoothScrollToPosition(0) }

    /** Only the search box: the avatar went into the tab pill, messages into the profile. */
    private fun topBar(): View = act.row {
        setPadding(14.dp, Insets.top + 6.dp, 14.dp, 4.dp)
        addView(act.row {
            background = box(C.surface)
            setPadding(10.dp, 0, 10.dp, 0)
            addView(ImageView(context).apply { setImageDrawable(Ico.search.copy(C.muted)) }, linLp(18.dp, 18.dp).apply { marginEnd = 8.dp })
            addView(context.text(L("Search songs, artists, playlists", "搜索歌曲、歌手、歌单"), 13f, C.muted, lines = 1), linLp(0, WRAP, 1f))
            tapShade({ act.push(SearchPage(act)) })
        }, linLp(0, 38.dp, 1f))
    }

    private fun showSaved() {
        launch {
            val saved = DiskCache.read("home") { JSONObject(it) } ?: return@launch
            if (fresh) return@launch
            val sh = saved.optJSONArray("shelves") ?: JSONArray()
            // headings are picked when shown (Api.shelfTitle), by the language of the moment
            shelves = (0 until sh.length()).mapNotNull { sh.optJSONObject(it)?.let(Shelf::from) }
            render()
        }
    }

    private fun reload(refresh: Boolean) {
        launch {
            try {
                shelves = Api.home(refresh)
                fresh = true
                error = null
                render()
                val keep = JSONObject().put("shelves", JSONArray().apply { shelves.forEach { put(it.toJson()) } })
                DiskCache.write("home") { keep.toString() }
            } catch (e: Exception) {
                error = e.message
                if (refresh || shelves.isNotEmpty()) toast(L("Refresh failed: ${e.message}", "刷新失败：${e.message}"))
                render()
            }
            page.list.refreshDone()
        }
    }

    private fun render() {
        val items = ArrayList<Item>()
        if (!Account.loggedIn) items += ViewItem(1, { loginPrompt() })
        if (error != null && shelves.isEmpty()) items += ViewItem(2, { act.col {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24.dp, 24.dp, 24.dp, 24.dp)
            addView(context.text(error ?: "", 14f, C.muted), linLp(WRAP, WRAP))
            addView(context.textButton(L("Retry", "重试")) { reload(false) }, linLp(WRAP, WRAP))
        } })
        // Daily songs leads the first row of playlists (the four shortcut buttons are gone: the tabs have them)
        var daily = Account.loggedIn
        for ((i, s) in shelves.withIndex()) {
            items += ViewItem(1000 + i * 2, { act.section(Api.shelfTitle(s)) })
            if (s.lists.isNotEmpty()) {
                val withDaily = daily
                daily = false
                items += ViewItem(1001 + i * 2, { cardShelf(s.lists, withDaily) })
            } else items += ViewItem(1001 + i * 2, { songShelf(s) })
        }
        if (daily) {
            items += ViewItem(10, { act.section(L("Daily songs", "每日推荐")) })
            items += ViewItem(11, { cardShelf(emptyList(), true) })
        }
        if (Account.loggedIn && Account.playlists.isNotEmpty()) {
            val me = Account.me?.id
            val liked = Account.likedList
            val made = Account.playlists.filter { it.creatorId == me && it != liked }
            val saved = Account.playlists.filter { it.creatorId != me }
            items += ViewItem(5, { act.section(L("Your playlists", "我的歌单"), act.row {
                addView(context.text("${made.size}", 12f, C.muted), linLp(WRAP, WRAP).apply { marginEnd = 6.dp })
                addView(context.icon(Ico.add, 20, C.muted, 6).apply { pressable(0.85f) { newPlaylist() } })
            }) })
            items += act.playlistBlock(made)
            if (saved.isNotEmpty()) {
                items += ViewItem(6, { act.section(L("Saved playlists", "收藏的歌单"), act.text("${saved.size}", 12f, C.muted).apply { setPadding(0, 0, 6.dp, 0) }) })
                items += act.playlistBlock(saved)
            }
        }
        if (Account.loggedIn) {
            val albums = Account.albums
            val artists = Account.artists
            if (albums.isNotEmpty()) {
                items += ViewItem(12, { act.section(L("Saved albums", "收藏的专辑"), act.text("${albums.size}", 12f, C.muted).apply { setPadding(0, 0, 6.dp, 0) }) })
                items += act.albumBlock(albums)
            }
            if (artists.isNotEmpty()) {
                items += ViewItem(13, { act.section(L("Followed artists", "关注的歌手"), act.text("${artists.size}", 12f, C.muted).apply { setPadding(0, 0, 6.dp, 0) }) })
                items += act.artistBlock(artists)
            }
        }
        adapter.set(items.map { if (it is ViewItem) Fresh(it) else it })
    }

    /** A one-off row (header, shelf): its view is made once and moved into whichever holder shows it. */
    private class Fresh(private val inner: Item) : Item(9) {
        private var built: View? = null
        override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(MATCH, WRAP) }
        override fun bind(v: View, pos: Int) {
            val f = v as FrameLayout
            val c = built ?: inner.create(f).also { built = it }
            if (c.parent === f) return
            (c.parent as? ViewGroup)?.removeView(c)
            f.removeAllViews()
            f.addView(c)
        }
    }

    private fun newPlaylist() {
        act.askText(L("New playlist", "新建歌单"), L("Name", "歌单名")) { name ->
            if (name.isBlank()) return@askText
            launch {
                try {
                    Api.createList(name.trim())
                    Account.refreshPlaylists()
                    toast(L("Created", "已创建"))
                } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            }
        }
    }

    /** The Daily songs card: today's date big on the surface square, like the app's 每日推荐 mark. */
    private fun dailyCard(): View = act.col {
        val day = Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
        val sq = FrameLayout(context).apply {
            background = box(C.surface)
            addView(context.text("$day", 40f, C.fg).apply { weight(700); gravity = Gravity.CENTER }, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        addView(sq, linLp(108.dp, 108.dp))
        addView(context.text(L("Daily songs", "每日推荐"), 12f, C.fg, lines = 2), linLp(108.dp, WRAP).apply { topMargin = 5.dp })
        layoutParams = ViewGroup.LayoutParams(108.dp, WRAP)
        pressable(0.96f) { act.openList({ Api.daily() }, "daily:${Fmt.day(System.currentTimeMillis())}", from = sq) }
    }

    private fun loginPrompt(): View = FrameLayout(act).apply {
        setPadding(14.dp, 10.dp, 14.dp, 0)
        addView(act.row {
            background = box(C.surface)
            setPadding(12.dp, 10.dp, 6.dp, 10.dp)
            addView(context.text(L("Log in for daily songs, heartbeat and your playlists.", "登录后可以看每日推荐、心动模式和你的歌单。"), 13f, C.muted), linLp(0, WRAP, 1f))
            addView(context.textButton(L("Log in", "登录")) { act.logIn() })
        }, FrameLayout.LayoutParams(MATCH, WRAP))
    }

    /** Squares in a sideways row, 108 dp, like the app's shelves. */
    private fun cardShelf(lists: List<Playlist>, withDaily: Boolean = false): View {
        val rv = Rv(act, vertical = false)
        val a = Items()
        rv.adapter = a
        rv.setPadding(14.dp, 0, 14.dp, 0)
        rv.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(out: android.graphics.Rect, v: View, parent: RecyclerView, s: RecyclerView.State) {
                if (parent.getChildAdapterPosition(v) <= 0) return
                if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL) out.right = 10.dp else out.left = 10.dp
            }
        })
        val cards = ArrayList<Item>()
        if (withDaily) cards += object : Item(6) {
            override fun create(parent: ViewGroup): View = dailyCard()
        }
        lists.mapTo(cards) { CardItem(act, it) }
        a.set(cards)
        rv.layoutParams = ViewGroup.LayoutParams(MATCH, 148.dp)
        return rv
    }

    private class CardItem(private val act: MainActivity, private val p: Playlist) : Item(7) {
        override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(108.dp, 148.dp) }
        override fun bind(v: View, pos: Int) {
            val f = v as FrameLayout
            f.removeAllViews()
            f.addView(act.playlistCard(p))
        }
    }

    /** 猜你喜欢: songs in columns of three, paged sideways like the app. */
    private fun songShelf(s: Shelf): View {
        val rv = Rv(act, vertical = false)
        val a = Items()
        rv.adapter = a
        rv.setPadding(14.dp, 0, 14.dp, 0)
        val colW = screenW - 56.dp
        val cols = s.songs.chunked(3)
        a.set(cols.mapIndexed { ci, three -> SongColumn(act, three, ci * 3, s, colW) })
        androidx.recyclerview.widget.PagerSnapHelper().attachToRecyclerView(rv)
        rv.layoutParams = ViewGroup.LayoutParams(MATCH, 3 * 58.dp)
        return rv
    }

    private class SongColumn(private val act: MainActivity, private val songs: List<Song>, private val start: Int, private val shelf: Shelf, private val w: Int) : Item(8) {
        override fun create(parent: ViewGroup): View = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL; layoutParams = ViewGroup.LayoutParams(w, 3 * 58.dp) }
        override fun bind(v: View, pos: Int) {
            val col = v as LinearLayout
            col.removeAllViews()
            songs.forEachIndexed { i, s ->
                col.addView(act.row {
                    val c = CoverView(context, 46); c.set(s.cover)
                    addView(c, linLp(46.dp, 46.dp))
                    addView(context.col {
                        addView(context.text(s.name, 14f, C.fg, lines = 1), linLp())
                        addView(context.text(s.artistText, 12f, C.muted, lines = 1), linLp().apply { topMargin = 3.dp })
                    }, linLp(0, WRAP, 1f).apply { marginStart = 10.dp; marginEnd = 10.dp })
                    tapShade({ act.play(shelf.songs, start + i, Api.shelfTitle(shelf), "home:${shelf.code}") }, { act.songMenu(s) })
                }, linLp(MATCH, 58.dp))
            }
        }
    }
}

/** The unread count over the messages button: a small red square with the number. */
class TextView0(ctx: android.content.Context) : android.widget.TextView(ctx) {
    init {
        setTextColor(C.white)
        textSize = 9f
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(3.dp, 0, 3.dp, 0)
        minWidth = 14.dp
        background = box(C.accent)
        visibility = View.GONE
    }

    fun set(n: Int) {
        visibility = if (n > 0) View.VISIBLE else View.GONE
        text = if (n > 99) "99+" else "$n"
    }
}

@Suppress("unused") private val keepPaint = Paint::class
@Suppress("unused") private val keepCanvas = Canvas::class
