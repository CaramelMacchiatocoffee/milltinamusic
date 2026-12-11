package com.blatant.music

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray

/** Songs, artists, albums or playlists, 30 at a time as the list nears its end; past searches when empty. */
class SearchPage(act: MainActivity) : Page(act) {
    private val field = EditText(act)
    private val list = Rv(act)
    private val adapter = Items()
    private var history = ArrayList<String>()
    private var words = ""
    /** 0 songs, 1 artists, 2 albums, 3 playlists. */
    private var tab = 0
    private val songs = ArrayList<Song>()
    private val artists = ArrayList<Artist>()
    private val albums = ArrayList<Album>()
    private val lists = ArrayList<Playlist>()
    private var total = 0
    /** The current tab has no more pages. */
    private var exhausted = false
    private var loading = false
    private var error: String? = null
    private var run = 0
    private lateinit var tabs: SlideTabs
    private val tabRow = LinearLayout(act)
    private val playAll = act.row {}

    override fun build(): View {
        try {
            val h = JSONArray(MusicApp.prefs.getString("history", "[]"))
            for (i in 0 until h.length()) history += h.optString(i)
        } catch (_: Exception) {}
        field.apply {
            hint = L("Songs, artists, albums, playlists", "歌曲、歌手、专辑、歌单")
            textSize = 14f
            setTextColor(C.fg); setHintTextColor(C.muted)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(0, 0, 0, 0)
            setOnEditorActionListener { _, id, e -> if (id == EditorInfo.IME_ACTION_SEARCH || e?.keyCode == KeyEvent.KEYCODE_ENTER) { search(text.toString()); true } else false }
        }
        tabs = SlideTabs(act, listOf(L("Songs", "单曲"), L("Artists", "歌手"), L("Albums", "专辑"), L("Playlists", "歌单"))) { switch(it) }
        tabRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6.dp, 0, 6.dp, 0)
            addView(tabs, linLp(0, 40.dp, 1f))
            addView(playAll)
            visibility = View.GONE
        }
        playAll.apply {
            setPadding(10.dp, 0, 10.dp, 0)
            addView(ImageView(context).apply { setImageDrawable(Ico.play.copy(C.fg)) }, LinearLayout.LayoutParams(18.dp, 18.dp).apply { marginEnd = 4.dp })
            addView(context.text(L("Play all", "播放全部"), 13f))
            tapShade({ if (songs.isNotEmpty()) act.play(songs, 0, L("Search: $words", "搜索：$words"), "search") })
        }
        list.adapter = adapter
        list.setPadding(0, 0, 0, Insets.listEnd)
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (words.isNotEmpty() && list.lastVisible() >= adapter.itemCount - 8) more()
                if (dy > 6) act.hideKeyboard(field)
            }
        })
        render()
        val v = act.col {
            setPadding(0, Insets.top, 0, 0)
            addView(act.row {
                addView(context.icon(Ico.back, 22, C.fg, 13).apply { pressable(0.85f) { act.pop() } })
                addView(FrameLayout(context).apply {
                    background = box(C.surface)
                    setPadding(10.dp, 0, 10.dp, 0)
                    addView(field, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER_VERTICAL))
                }, linLp(0, 36.dp, 1f))
                addView(context.icon(Ico.search, 22, C.fg, 13).apply { pressable(0.85f) { search(field.text.toString()) } })
            }, linLp(MATCH, 52.dp))
            addView(tabRow, linLp(MATCH, 44.dp))
            addView(context.divider())
            addView(list, linLp(MATCH, 0, 1f))
        }
        field.post {
            field.requestFocus()
            (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(field, 0)
        }
        return v
    }

    override fun onHide() { act.hideKeyboard(field) }

    private fun search(w0: String) {
        val w = w0.trim()
        if (w.isEmpty()) return
        field.setText(w)
        field.setSelection(w.length)
        act.hideKeyboard(field)
        history.remove(w)
        history.add(0, w)
        while (history.size > 16) history.removeAt(history.size - 1)
        MusicApp.prefs.edit().putString("history", JSONArray(history).toString()).apply()
        words = w
        songs.clear(); artists.clear(); albums.clear(); lists.clear(); total = 0; exhausted = false; error = null
        tabRow.visibility = View.VISIBLE
        run++
        loading = false
        render()
        more()
    }

    private fun switch(t: Int) {
        if (t == tab) return
        tab = t
        run++
        loading = false
        songs.clear(); artists.clear(); albums.clear(); lists.clear(); total = 0; exhausted = false; error = null
        render()
        more()
    }

    private fun more() {
        if (loading || words.isEmpty() || exhausted) return
        val have = when (tab) {
            0 -> songs.size
            1 -> artists.size
            2 -> albums.size
            else -> lists.size
        }
        if (have > 0 && have >= total) return
        val r = ++run
        loading = true
        render()
        launch {
            try {
                when (tab) {
                    0 -> {
                        val (s, t) = Api.searchSongs(words, have)
                        if (r != run) return@launch
                        songs += s
                        total = if (s.isEmpty()) songs.size else t
                        exhausted = s.isEmpty()
                    }
                    1 -> {
                        val (a, t) = Api.searchArtists(words, have)
                        if (r != run) return@launch
                        artists += a
                        total = if (a.isEmpty()) artists.size else t
                        exhausted = a.isEmpty()
                    }
                    2 -> {
                        val (a, t) = Api.searchAlbums(words, have)
                        if (r != run) return@launch
                        albums += a
                        total = if (a.isEmpty()) albums.size else t
                        exhausted = a.isEmpty()
                    }
                    else -> {
                        val (l, t) = Api.searchPlaylists(words, have)
                        if (r != run) return@launch
                        lists += l
                        total = if (l.isEmpty()) lists.size else t
                        exhausted = l.isEmpty()
                    }
                }
                error = null
            } catch (e: Exception) {
                if (r == run) error = e.message
            }
            if (r == run) { loading = false; render() }
        }
    }

    private fun render() {
        playAll.visibility = if (words.isNotEmpty() && tab == 0 && songs.isNotEmpty()) View.VISIBLE else View.GONE
        val items = ArrayList<Item>()
        if (words.isEmpty()) {
            items += ViewItem(1, { historyView() })
        } else {
            when (tab) {
                0 -> songs.forEachIndexed { i, s -> items += SongItem(act, s, i, null, false) { act.play(songs, i, L("Search: $words", "搜索：$words"), "search") } }
                1 -> artists.forEach { items += ArtistItem(act, it) }
                2 -> albums.forEach { items += AlbumItem(act, it) }
                else -> lists.forEach { items += PlaylistItem(act, it) }
            }
            val count = when (tab) {
                0 -> songs.size
                1 -> artists.size
                2 -> albums.size
                else -> lists.size
            }
            items += ViewItem(2, { LoadState(act) { more() }.apply { layoutParams = ViewGroup.LayoutParams(MATCH, 56.dp) } }, { v ->
                val s = v as LoadState
                when {
                    loading -> s.loading()
                    error != null -> s.error(error!!)
                    count == 0 -> s.empty(L("Nothing found", "没有找到结果"))
                    else -> s.done()
                }
            })
        }
        adapter.set(items)
    }

    private fun historyView(): View = act.col {
        setPadding(14.dp, 10.dp, 14.dp, 0)
        if (history.isNotEmpty()) addView(context.row {
            addView(context.text(L("Recent", "搜索历史"), 13f, C.muted), linLp(0, WRAP, 1f))
            addView(context.icon(Ico.trash, 18, C.muted, 4).apply {
                pressable(0.85f) { history.clear(); MusicApp.prefs.edit().remove("history").apply(); render() }
            })
        }, linLp())
        addView(Flow(context).apply {
            for (h in history) addView(context.text(h, 13f).apply {
                background = box(C.surface)
                setPadding(10.dp, 6.dp, 10.dp, 6.dp)
                tapShade({ search(h) })
            })
        }, linLp().apply { topMargin = 8.dp })
    }
}

/** Wrapping row of chips (the Flutter Wrap), 8 dp apart, following RTL. */
class Flow(ctx: Context, private val gap: Int = 8.dp) : ViewGroup(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val full = MeasureSpec.getSize(widthMeasureSpec)
        val maxW = full - paddingLeft - paddingRight
        var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
            x += c.measuredWidth + gap
            rowH = maxOf(rowH, c.measuredHeight)
        }
        setMeasuredDimension(full, paddingTop + y + rowH + paddingBottom)
    }

    /** Children of a row share its middle line (a big name next to small tags). */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var x = 0; var y = 0
        var start = 0
        fun place(from: Int, to: Int, top: Int, h: Int) {
            var px = 0
            for (k in from until to) {
                val c = getChildAt(k)
                val left = paddingLeft + if (rtl) maxW - px - c.measuredWidth else px
                val ct = paddingTop + top + (h - c.measuredHeight) / 2
                c.layout(left, ct, left + c.measuredWidth, ct + c.measuredHeight)
                px += c.measuredWidth + gap
            }
        }
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > maxW) { place(start, i, y, rowH); start = i; x = 0; y += rowH + gap; rowH = 0 }
            x += c.measuredWidth + gap
            rowH = maxOf(rowH, c.measuredHeight)
        }
        place(start, childCount, y, rowH)
    }
}
