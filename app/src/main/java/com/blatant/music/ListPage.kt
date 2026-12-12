package com.blatant.music

import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * A playlist, an album, an artist's top songs or the daily list: a header with the cover
 * tinted behind it, Play all and Shuffle, a filter for long lists, the songs. Your own
 * playlists can be edited; other people's saved.
 */
open class ListPage(
    act: MainActivity,
    private var load: suspend () -> SongList,
    private var cacheKey: String?,
    private val preview: SongList?,
    private val isTab: Boolean = false,
) : Page(act) {
    private val page = GlassPage(act)
    private val adapter = Items()
    protected var list: SongList? = null
    private var error: String? = null
    private var fresh = false
    private var filter = ""
    private var filtering = false
    private var saved = false
    private var shown: List<Song> = emptyList()
    private var firstSong = 0
    private lateinit var block: SongBlock
    private val title = act.text("", 16f, C.fg, lines = 1)
    private val actions = act.row {}
    private val filterBox = EditText(act)
    private var collapsed = false
    /** Status bar + top bar + the 124 dp cover + 14 dp under it: the cover never runs into the padding. */
    private val headH get() = Insets.top + 56.dp + 124.dp + 14.dp
    private val collapseAt get() = headH - 62.dp

    companion object {
        /** Lists opened in this run, so going back into one needs no disk read either. */
        private val recent = object : LinkedHashMap<String, SongList>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SongList>?) = size > 12
        }
    }

    override fun build(): View {
        val rv = page.list
        rv.adapter = adapter
        rv.setPadding(0, 0, 0, Insets.listEnd)
        block = SongBlock(rv, { firstSong }, { shown })
        rv.addItemDecoration(block)
        rv.onRefresh = { reload() }
        rv.withPullSpinner(page.content) { Insets.top + 56.dp }
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(r: RecyclerView, dx: Int, dy: Int) { collapse(rv.offsetY() > collapseAt) }
        })
        page.bar.still = true
        page.bar.tint = 0
        page.bar.addView(act.col {
            addView(act.row {
                setPadding(4.dp, Insets.top, 4.dp, 0)
                if (!isTab) addView(context.icon(Ico.back, 22, C.fg, 13).apply { pressable(0.85f) { act.pop() } })
                else addView(View(context), linLp(14.dp, 1))
                addView(title, linLp(0, WRAP, 1f))
                addView(actions)
            }, linLp(MATCH, Insets.top + 56.dp))
            addView(filterBox, linLp(MATCH, 40.dp).apply { setMargins(14.dp, 2.dp, 14.dp, 8.dp) })
        }, FrameLayout.LayoutParams(MATCH, WRAP))
        filterBox.apply {
            hint = L("Filter this list", "搜索歌单内歌曲")
            textSize = 14f
            setTextColor(C.fg); setHintTextColor(C.faint)
            background = box(C.surface)
            setPadding(12.dp, 0, 12.dp, 0)
            isSingleLine = true
            visibility = View.GONE
            setCompoundDrawablesRelative(Ico.filter.copy(C.muted).apply { setBounds(0, 0, 18.dp, 18.dp) }, null, null, null)
            compoundDrawablePadding = 8.dp
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { filter = s.toString().trim(); render(); block.reset() }
            })
        }
        page.root.addView(JumpTop(act, rv) { Insets.top + 56.dp }, FrameLayout.LayoutParams(WRAP, 34.dp, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        player.listeners += onPlayer
        Account.listeners += onAccount
        collapse(false, force = true)
        render()
        showSaved()
        reload()
        return page.root
    }

    private val onPlayer: () -> Unit = { block.onPlayer() }
    private val onAccount: () -> Unit = { renderActions() }

    override fun onClose() {
        player.listeners -= onPlayer
        Account.listeners -= onAccount
        block.detach()
        super.onClose()
    }

    override fun onReselect() { page.list.smoothScrollToPosition(0) }

    // the playing row's fill stops while out of sight and picks up where the song is on return
    override fun onShow() { if (::block.isInitialized) block.resume() }
    override fun onHide() { if (::block.isInitialized) block.pause() }

    /** Past the header the bar turns to glass and shows the title. */
    private fun collapse(c: Boolean, force: Boolean = false) {
        if (c == collapsed && !force) return
        collapsed = c
        page.bar.still = !c
        page.bar.tint = if (c) (if (isDark) 0x99000000.toInt() else 0xB3FFFFFF.toInt()) else 0
        title.animate().alpha(if (c) 1f else 0f).setDuration(160).start()
        page.bar.invalidate()
    }

    protected fun setSource(l: suspend () -> SongList, key: String?) {
        load = l; cacheKey = key
    }

    private fun showSaved() {
        val key = cacheKey ?: return
        recent[key]?.let { if (!fresh) { put(it, false) }; return }
        launch {
            val s = DiskCache.read(key) { SongList.from(JSONObject(it)) } ?: return@launch
            kotlinx.coroutines.delay(280)
            if (!fresh) put(s, false)
        }
    }

    fun reload() {
        error = null
        launch {
            try {
                val l = load()
                fresh = true
                cacheKey?.let { k ->
                    recent.remove(k); recent[k] = l
                    DiskCache.write(k) { l.toJson().toString() }
                }
                put(l, true)
            } catch (e: Exception) {
                if (list == null) { error = e.message; render() } else toast(L("Showing the saved copy: ${e.message}", "显示的是缓存：${e.message}"))
            }
            page.list.refreshDone()
        }
    }

    private fun put(l: SongList, isFresh: Boolean) {
        list = l
        saved = l.subscribed
        title.text = l.title
        renderActions()
        render()
        block.reset()
        if (isFresh) onLoaded(l)
    }

    protected open fun onLoaded(l: SongList) {}

    private val mine get() = list?.playlistId != null && Account.loggedIn && list?.creatorId == Account.me?.id

    private fun renderActions() {
        actions.removeAllViews()
        val l = list
        if (l != null && l.songs.size > 20) actions.addView(act.icon(if (filtering) Ico.close else Ico.search, 22, C.fg, 11).apply {
            pressable(0.85f) {
                filtering = !filtering
                filterBox.visibility = if (filtering) View.VISIBLE else View.GONE
                if (filtering) { filterBox.requestFocus(); showKeyboard() } else { filterBox.setText(""); act.hideKeyboard(filterBox) }
                collapse(filtering || page.list.offsetY() > collapseAt, force = true)
                renderActions()
            }
        })
        if (mine) actions.addView(act.icon(Ico.edit, 21, C.fg, 11).apply { pressable(0.85f) { edit() } })
        if (l?.playlistId != null && !mine && Account.loggedIn) actions.addView(act.icon(if (saved) Ico.saved else Ico.save, 22, C.fg, 11).apply {
            pressable(0.85f) { toggleSave(this) }
        })
        // an album is saved like a playlist; an artist is followed (a filled person once followed)
        if (l != null && Account.loggedIn && sourceKind(l) == "album") actions.addView(act.icon(if (saved) Ico.saved else Ico.save, 22, C.fg, 11).apply {
            pressable(0.85f) { toggleSave(this) }
        })
        if (l != null && Account.loggedIn && sourceKind(l) == "artist") actions.addView(act.row {
            background = if (saved) box(0, C.line) else box(C.fg)
            setPadding(10.dp, 0, 10.dp, 0)
            val fg = if (saved) C.muted else C.bg
            if (!saved) addView(ImageView(context).apply { setImageDrawable(Ico.add.copy(fg)) }, linLp(16.dp, 16.dp).apply { marginEnd = 3.dp })
            addView(context.text(if (saved) L("Following", "已关注") else L("Follow", "关注"), 12f, fg))
            pressable(0.92f) { toggleSave(this) }
        }, linLp(WRAP, 28.dp).apply { marginEnd = 10.dp })
    }

    private fun sourceKind(l: SongList): String = l.sourceId.substringBefore(':')

    private fun sourceNum(l: SongList): Long? = l.sourceId.substringAfter(':', "").toLongOrNull()

    private fun showKeyboard() {
        filterBox.post { (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(filterBox, 0) }
    }

    private fun shownSongs(): List<Song> {
        val songs = list?.songs ?: return emptyList()
        if (filter.isEmpty()) return songs
        val f = filter.lowercase()
        return songs.filter { s -> s.name.lowercase().contains(f) || s.artistText.lowercase().contains(f) || s.album.lowercase().contains(f) || (s.alias?.lowercase()?.contains(f) == true) }
    }

    private fun render() {
        val l = list
        val head = l ?: preview
        shown = shownSongs()
        val items = ArrayList<Item>()
        items += ViewItem(1, { header(head) }, { v -> fillHeader(v, head) })
        if (l != null && !l.description.isNullOrBlank()) items += ViewItem(2, {
            act.text("", 12f, C.muted, lines = 2).apply { setPadding(14.dp, 8.dp, 14.dp, 0); setLineSpacing(0f, 1.3f) }
        }, { v -> (v as android.widget.TextView).apply { text = l.description?.trim(); setOnClickListener { showDescription() } } })
        if (l != null) items += ViewItem(3, { actionRow() }, { v -> (v.findViewWithTag<android.widget.TextView>("count")).text = L("${l.songs.size} songs", "共${l.songs.size}首") })
        when {
            l == null -> items += ViewItem(4, { LoadState(act) { reload() }.apply { layoutParams = ViewGroup.LayoutParams(MATCH, 200.dp) } }, { v ->
                val s = v as LoadState
                val e = error
                if (e == null) s.loading() else s.error(e)
            })
            l.songs.isEmpty() -> items += ViewItem(5, { act.text(L("No songs yet", "还没有歌曲"), 14f, C.muted).apply { gravity = Gravity.CENTER; layoutParams = ViewGroup.LayoutParams(MATCH, 120.dp) } })
            else -> {
                firstSong = items.size
                val numbered = l.sourceId.startsWith("album:")
                val pid = if (mine) l.playlistId else null
                shown.forEachIndexed { i, s ->
                    items += SongItem(act, s, i, block, numbered, pid, {
                        l.songs.removeAll { it.id == s.id }
                        render(); block.reset()
                    }) { play(i) }
                }
            }
        }
        adapter.set(items)
    }

    private fun play(i: Int) {
        val l = list ?: return
        act.play(shown, i, l.title, l.sourceId)
    }

    private fun header(head: SongList?): View = FrameLayout(act).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, headH)
        val bg = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; tag = "bg" }
        addView(bg, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(View(context).apply { setBackgroundColor(if (isDark) 0xB3000000.toInt() else 0xC8FFFFFF.toInt()) }, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(act.row {
            gravity = Gravity.BOTTOM
            setPadding(14.dp, Insets.top + 56.dp, 14.dp, 14.dp)
            addView(CoverView(context, 124).apply { tag = "cover" }, linLp(124.dp, 124.dp))
            addView(context.col {
                gravity = Gravity.BOTTOM
                addView(context.text("", 18f, C.fg, bold = true, lines = 3).apply { tag = "title"; setLineSpacing(0f, 1.25f) }, linLp())
                addView(context.text("", 12f, C.muted, lines = 2).apply { tag = "sub" }, linLp().apply { topMargin = 6.dp })
            }, linLp(0, MATCH, 1f).apply { marginStart = 14.dp })
        }, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun fillHeader(v: View, head: SongList?) {
        val bg = v.findViewWithTag<ImageView>("bg")
        // the cover from a tiny copy, stretched so it reads as a blur
        Img.load(bg, sized(head?.cover, 24), 0, fade = false)
        v.findViewWithTag<CoverView>("cover").set(head?.cover)
        v.findViewWithTag<android.widget.TextView>("title").text = head?.title ?: ""
        val sub = v.findViewWithTag<android.widget.TextView>("sub")
        sub.text = head?.subtitle ?: ""
        sub.visibility = if (head?.subtitle.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun actionRow(): View = act.row {
        setPadding(14.dp, 10.dp, 14.dp, 6.dp)
        addView(actionButton(Ico.play, L("Play all", "播放全部"), true) { if (shown.isNotEmpty()) play(0) }, linLp(WRAP, 32.dp).apply { marginEnd = 8.dp })
        addView(actionButton(Ico.shuffle, L("Shuffle", "随机播放"), false) { list?.let { act.shuffle(it.songs, it.title, it.sourceId) } }, linLp(WRAP, 32.dp))
        addView(View(context), linLp(0, 1, 1f))
        addView(context.text("", 12f, C.muted).apply { tag = "count" })
    }

    private fun actionButton(ico: Ico, label: String, filled: Boolean, tap: () -> Unit): View = act.row {
        val fg = if (filled) C.bg else C.fg
        background = if (filled) box(C.fg) else box(0, C.line)
        setPadding(12.dp, 0, 12.dp, 0)
        addView(ImageView(context).apply { setImageDrawable(ico.copy(fg)) }, linLp(18.dp, 18.dp).apply { marginEnd = 4.dp })
        addView(context.text(label, 13f, fg))
        pressable(0.95f) { tap() }
    }

    private fun toggleSave(btn: View) {
        val l = list ?: return
        val kind = if (l.playlistId != null) "playlist" else sourceKind(l)
        val id = l.playlistId ?: sourceNum(l) ?: return
        if (kind !in setOf("playlist", "album", "artist")) return
        val on = !saved
        saved = on
        renderActions()
        launch {
            try {
                when (kind) {
                    "album" -> { Api.saveAlbum(id, on); Account.refreshAlbums() }
                    "artist" -> { Api.followArtist(id, on); Account.refreshArtists() }
                    else -> { Api.subscribe(id, on); Account.refreshPlaylists() }
                }
                toast(when {
                    kind == "artist" && on -> L("Following", "已关注")
                    kind == "artist" -> L("Unfollowed", "已取消关注")
                    on -> L("Saved to your library", "已收藏")
                    else -> L("Removed from your library", "已取消收藏")
                })
            } catch (e: Exception) {
                saved = !on
                renderActions()
                toast(e.message ?: L("Failed", "失败"))
            }
        }
        btn.bounce(0.7f)
    }

    private fun edit() {
        val l = list ?: return
        act.push(EditPlaylistPage(act, l) { result ->
            when (result) {
                "deleted" -> act.pop()
                "changed" -> reload()
            }
        })
    }

    private fun showDescription() {
        val d = list?.description ?: return
        Sheet(act, ScrollView(act).apply {
            addView(act.text(d, 14f, C.fg).apply { setPadding(18.dp, 18.dp, 18.dp, 18.dp); setLineSpacing(0f, 1.5f); setTextIsSelectable(true) })
        }).show()
    }
}

/** The Liked tab: your liked songs list, always the fresh one; a sign-in prompt for a guest. */
class LikedPage(act: MainActivity) : Page(act) {
    private val host = FrameLayout(act)
    private var inner: ListPage? = null
    private var shownFor: Long? = null
    private var likedCount = -1

    override fun build(): View {
        Account.listeners += changed
        changed()
        return host
    }

    private val changed: () -> Unit = {
        val l = Account.likedList
        if (!Account.loggedIn) {
            if (shownFor != -1L) {
                shownFor = -1L
                inner?.onClose(); inner = null
                host.removeAllViews()
                host.addView(act.col {
                    gravity = Gravity.CENTER
                    addView(ImageView(context).apply { setImageDrawable(Ico.heart.copy(C.accent)) }, linLp(40.dp, 40.dp))
                    addView(context.text(L("Log in to see the songs you liked.", "登录后查看你喜欢的音乐。"), 14f, C.muted).apply { gravity = Gravity.CENTER; setPadding(24.dp, 12.dp, 24.dp, 8.dp) }, linLp(WRAP, WRAP))
                    addView(context.textButton(L("Log in", "登录")) { act.logIn() }, linLp(WRAP, WRAP))
                }, FrameLayout.LayoutParams(MATCH, MATCH))
            }
        } else if (l != null && (l.id != shownFor)) {
            shownFor = l.id
            likedCount = Account.liked.size
            inner?.onClose()
            host.removeAllViews()
            val p = ListPage(act, { Api.playlist(l.id) }, "playlist:${l.id}",
                SongList(l.name, l.creator, l.cover, ArrayList(), "playlist:${l.id}", l.id, l.creatorId), isTab = true)
            inner = p
            host.addView(p.view, FrameLayout.LayoutParams(MATCH, MATCH))
        } else if (l != null && Account.liked.size != likedCount) {
            // a song was liked or unliked somewhere: the list comes again
            likedCount = Account.liked.size
            inner?.reload()
        }
    }

    override fun onShow() { inner?.onShow() }
    override fun onHide() { inner?.onHide() }
    override fun onReselect() { inner?.onReselect() }
    override fun onClose() {
        Account.listeners -= changed
        inner?.onClose()
        super.onClose()
    }
}

/** Name, description and cover of one of your playlists; or delete it. Ends with "changed" or "deleted". */
class EditPlaylistPage(act: MainActivity, private val list: SongList, private val done: (String?) -> Unit) : Page(act) {
    override val showBars = false
    private val name = EditText(act)
    private val desc = EditText(act)
    private val cover = CoverView(act, 110)
    private var busy = false
    private var changed = false
    private val save = act.textButton(L("Save", "保存")) { save() }
    private val spin = act.spinner(18)
    private val id get() = list.playlistId!!

    override fun build(): View = act.col {
        addView(act.topBar(L("Edit playlist", "编辑歌单"), FrameLayout(context).apply {
            addView(save, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
            addView(spin, FrameLayout.LayoutParams(18.dp, 18.dp, Gravity.CENTER))
            spin.visibility = View.GONE
        }))
        addView(ScrollView(context).apply {
            addView(context.col {
                setPadding(16.dp, 8.dp, 16.dp, 24.dp)
                addView(context.row {
                    addView(FrameLayout(context).apply {
                        cover.set(list.cover)
                        addView(cover, FrameLayout.LayoutParams(110.dp, 110.dp))
                        addView(FrameLayout(context).apply {
                            setBackgroundColor(C.fg)
                            addView(ImageView(context).apply { setImageDrawable(Ico.camera.copy(C.bg)) }, FrameLayout.LayoutParams(15.dp, 15.dp, Gravity.CENTER))
                        }, FrameLayout.LayoutParams(25.dp, 25.dp, Gravity.BOTTOM or Gravity.END))
                        pressable(0.95f) { if (!busy) pickCover() }
                    }, linLp(110.dp, 110.dp))
                    addView(context.text(L("Tap the cover to pick a new one", "点击封面更换"), 12f, C.muted), linLp(0, WRAP, 1f).apply { marginStart = 14.dp })
                }, linLp())
                addView(field(name, L("Name", "歌单名"), list.title, 40, 1), linLp().apply { topMargin = 18.dp })
                addView(field(desc, L("Description", "简介"), list.description ?: "", 1000, 8), linLp().apply { topMargin = 8.dp })
                addView(context.text(L("Delete playlist", "删除歌单"), 14f, C.accent).apply {
                    gravity = Gravity.CENTER
                    background = box(0, C.accent)
                    pressable(0.97f) { if (!busy) delete() }
                }, linLp(MATCH, 40.dp).apply { topMargin = 24.dp })
            })
        }, linLp(MATCH, 0, 1f))
    }

    private var reported = false

    override fun onClose() {
        if (!reported) { reported = true; done(if (changed) "changed" else null) }
        super.onClose()
    }

    private fun field(e: EditText, label: String, value: String, max: Int, lines: Int): View = act.col {
        addView(context.text(label, 12f, C.muted).apply { setPadding(0, 0, 0, 4.dp) })
        e.setText(value)
        e.textSize = 14f
        e.setTextColor(C.fg)
        e.background = box(C.surface)
        e.setPadding(12.dp, 10.dp, 12.dp, 10.dp)
        e.filters = arrayOf(android.text.InputFilter.LengthFilter(max))
        if (lines > 1) { e.minLines = 3; e.maxLines = lines; e.gravity = Gravity.TOP or Gravity.START } else e.isSingleLine = true
        addView(e, linLp())
    }

    private fun setBusy(b: Boolean) {
        busy = b
        save.visibility = if (b) View.INVISIBLE else View.VISIBLE
        spin.visibility = if (b) View.VISIBLE else View.GONE
    }

    private fun pickCover() {
        act.pickImage(square = true, max = 800, to = "cover") { path ->
            if (path == null) return@pickImage
            setBusy(true)
            launch {
                try {
                    Api.setListCover(id, path)
                    changed = true
                    cover.img.setImageBitmap(android.graphics.BitmapFactory.decodeFile(path))
                    toast(L("Cover changed", "封面已更换"))
                } catch (e: Exception) { toast(L("Cover: ${e.message}", "封面：${e.message}")) }
                setBusy(false)
            }
        }
    }

    private fun save() {
        val n = name.text.toString().trim()
        if (n.isEmpty()) { toast(L("Name cannot be empty", "歌单名不能为空")); return }
        setBusy(true)
        launch {
            try {
                if (n != list.title) Api.renameList(id, n)
                if (desc.text.toString() != (list.description ?: "")) Api.describeList(id, desc.text.toString())
                Account.refreshPlaylists()
                reported = true
                act.pop()
                done("changed")
            } catch (e: Exception) {
                setBusy(false)
                toast(e.message ?: L("Failed", "失败"))
            }
        }
    }

    private fun delete() {
        act.confirm(L("Delete this playlist?", "删除这个歌单？"), list.title, L("Delete", "删除")) {
            setBusy(true)
            launch {
                try {
                    Api.deleteList(id)
                    Account.refreshPlaylists()
                    reported = true
                    act.pop()
                    done("deleted")
                } catch (e: Exception) {
                    setBusy(false)
                    toast(e.message ?: L("Failed", "失败"))
                }
            }
        }
    }
}

@Suppress("unused") private val keepLl = LinearLayout::class
