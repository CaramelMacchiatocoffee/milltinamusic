package com.blatant.music

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job

/** 我的消息: private messages, comments on yours, @me, notices; the unread counts on the tabs. */
class MessagesPage(act: MainActivity, private val isTab: Boolean = false) : Page(act) {
    private var tab = 0
    private val list = Rv(act)
    private val adapter = Items()
    private val state = LoadState(act) { load(true) }
    private val convs = ArrayList<Conversation>()
    private val notes = ArrayList<Notice>()
    private var more = true
    private var loading = false
    private var cursor = 0L
    private var offset = 0
    private var job: Job? = null
    private lateinit var tabs: SlideTabs

    override fun build(): View {
        list.adapter = adapter
        list.setPadding(0, 0, 0, Insets.listEnd)
        list.onRefresh = { load(true) }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { if (list.lastVisible() >= adapter.itemCount - 6) load(false) }
        })
        tabs = SlideTabs(act, tabNames, 0, 13f) { if (it != tab) { tab = it; if (Account.loggedIn) load(true) } }
        if (Account.loggedIn) { load(true); counts() } else state.empty(loginNote)
        Account.listeners += accountChanged
        val host = FrameLayout(act)
        host.addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
        host.addView(state, FrameLayout.LayoutParams(MATCH, MATCH))
        list.withPullSpinner(host) { 0 }
        return act.col {
            if (isTab) addView(act.row {
                setPadding(16.dp, Insets.top, 6.dp, 0)
                addView(context.text(L("Messages", "我的消息"), 17f, C.fg, bold = true), linLp(0, WRAP, 1f))
                layoutParams = LinearLayout.LayoutParams(MATCH, Insets.top + 52.dp)
            }) else addView(act.topBar(L("Messages", "我的消息")))
            addView(tabs, linLp(MATCH, 40.dp).apply { marginStart = 6.dp; bottomMargin = 4.dp })
            addView(context.divider())
            addView(host, linLp(MATCH, 0, 1f))
        }
    }

    private val loginNote get() = L("Log in to see your messages", "登录后查看消息")
    private val tabNames get() = listOf(L("Private", "私信"), L("Comments", "评论"), L("@Me", "@我"), L("Notices", "通知"))

    private var account = Account.version
    private val accountChanged: () -> Unit = {
        if (Account.version != account) {
            account = Account.version
            if (Account.loggedIn) { load(true); counts() } else { convs.clear(); notes.clear(); render(); state.empty(loginNote) }
        }
    }

    override fun onClose() {
        Account.listeners -= accountChanged
        super.onClose()
    }

    override fun onShow() {
        if (!Account.loggedIn) { state.empty(loginNote); return }
        if (tab == 0 && convs.isNotEmpty()) load(true)
        counts()
    }

    /** Unread counts beside the tab names (and on the mail cell of the tab pill). */
    private fun counts() {
        launch {
            try {
                val u = Api.unread()
                act.bar.setUnread(u.total)
                fun l(name: String, n: Int) = if (n > 0) "$name ${if (n > 99) "99+" else n}" else name
                val n = tabNames
                tabs.setLabels(listOf(l(n[0], u.msg), l(n[1], u.comment), l(n[2], u.forward), l(n[3], u.notice)))
            } catch (_: Exception) {}
        }
    }

    private fun load(first: Boolean) {
        if (!first && (loading || !more)) return
        if (first) { job?.cancel(); convs.clear(); notes.clear(); more = true; cursor = 0; offset = 0; state.loading(); render() }
        loading = true
        val t = tab
        job = launch {
            try {
                when (t) {
                    0 -> { val (l, m) = Api.conversations(offset); convs += l; offset += l.size; more = m && l.isNotEmpty() }
                    1 -> {
                        val (l, m) = Api.commentsToMe(Account.me?.id ?: 0, cursor)
                        notes += l; cursor = l.lastOrNull()?.time ?: 0; more = m && l.isNotEmpty()
                    }
                    2 -> { val (l, m) = Api.forwards(offset); notes += l; offset += l.size; more = m && l.isNotEmpty() }
                    else -> { val (l, m, last) = Api.notices(cursor); notes += l; cursor = last; more = m && l.isNotEmpty() }
                }
                val empty = if (t == 0) convs.isEmpty() else notes.isEmpty()
                if (empty) state.empty(L("Nothing here yet", "这里还没有内容")) else state.done()
            } catch (e: Exception) {
                if ((if (t == 0) convs else notes).isEmpty()) state.error(e.message ?: L("Failed", "失败")) else toast(e.message ?: L("Failed", "失败"))
            }
            loading = false
            list.refreshDone()
            render()
        }
    }

    private fun render() {
        val rows = ArrayList<Item>()
        if (tab == 0) convs.forEach { c -> rows += object : Item(1) {
            override fun create(parent: ViewGroup): View = convRow()
            override fun bind(v: View, pos: Int) = fillConv(v, c)
        } } else notes.forEach { n -> rows += object : Item(2) {
            override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(MATCH, WRAP) }
            override fun bind(v: View, pos: Int) {
                val f = v as FrameLayout
                f.removeAllViews()
                f.addView(noticeRow(n))
            }
        } }
        adapter.set(rows)
    }

    private fun convRow(): View = act.row {
        setPadding(14.dp, 0, 14.dp, 0)
        layoutParams = ViewGroup.LayoutParams(MATCH, 72.dp)
        addView(CoverView(context, 48).apply { tag = "av" }, linLp(48.dp, 48.dp))
        addView(context.col {
            addView(context.text("", 15f, C.fg, lines = 1).apply { tag = "name" }, linLp())
            addView(context.text("", 13f, C.muted, lines = 1).apply { tag = "last" }, linLp().apply { topMargin = 4.dp })
        }, linLp(0, WRAP, 1f).apply { marginStart = 12.dp; marginEnd = 10.dp })
        addView(context.col {
            gravity = Gravity.END
            addView(context.text("", 11f, C.faint).apply { tag = "time" }, linLp(WRAP, WRAP))
            addView(TextView0(context).apply { tag = "dot" }, linLp(WRAP, 16.dp).apply { topMargin = 6.dp })
        }, linLp(WRAP, WRAP))
    }

    private fun fillConv(v: View, c: Conversation) {
        v.findViewWithTag<CoverView>("av").set(c.user.avatar)
        v.findViewWithTag<TextView0>("dot").set(c.unread)
        v.findViewWithTag<android.widget.TextView>("name").text = c.user.name
        v.findViewWithTag<android.widget.TextView>("time").text = Fmt.time(c.time)
        v.findViewWithTag<android.widget.TextView>("last").text = c.last
        v.tapShade({ act.push(ChatPage(act, c.user)) })
    }

    private fun noticeRow(n: Notice): View = act.row {
        gravity = Gravity.TOP
        setPadding(14.dp, 12.dp, 14.dp, 12.dp)
        val av = CoverView(context, 40)
        av.set(n.user?.avatar)
        addView(av, linLp(40.dp, 40.dp))
        addView(context.col {
            addView(context.row {
                addView(context.text(n.user?.name ?: L("NetEase", "网易云音乐"), 13f, C.muted, lines = 1), linLp(0, WRAP, 1f))
                addView(context.text(Fmt.time(n.time), 11f, C.faint))
            }, linLp())
            addView(context.text(n.title, 14f, C.fg).apply { setLineSpacing(0f, 1.35f) }, linLp().apply { topMargin = 4.dp })
            if (n.body.isNotEmpty()) addView(context.text(n.body, 12f, C.muted, lines = 3).apply {
                background = box(C.surface); setPadding(8.dp, 8.dp, 8.dp, 8.dp); setLineSpacing(0f, 1.35f)
            }, linLp().apply { topMargin = 6.dp })
        }, linLp(0, WRAP, 1f).apply { marginStart = 10.dp })
        tapShade({
            when {
                n.playlist != null -> act.openPlaylist(n.playlist)
                n.song != null -> act.openComments(n.song)
                n.user != null && tab != 3 -> act.push(ChatPage(act, n.user))
            }
        })
    }
}

/** A conversation: bubbles, older ones on scroll up, a box to write. Shared songs play on a tap. */
class ChatPage(act: MainActivity, private val user: User) : Page(act) {
    override val showBars = false
    private val list = RecyclerView(act)
    private val msgs = ArrayList<ChatMsg>()
    private var more = true
    private var loading = false
    private val field = EditText(act)
    private val lm = LinearLayoutManager(act).apply { stackFromEnd = true }

    override fun build(): View {
        list.layoutManager = lm
        list.itemAnimator = null
        list.adapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = rows.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(FrameLayout(parent.context).apply { layoutParams = RecyclerView.LayoutParams(MATCH, WRAP) })
            override fun onBindViewHolder(h: Holder, i: Int) {
                val f = h.itemView as FrameLayout
                f.removeAllViews()
                when (val r = rows[i]) {
                    is ChatMsg -> f.addView(bubble(r))
                    is Long -> f.addView(timeLabel(r), FrameLayout.LayoutParams(MATCH, WRAP))
                }
            }
        }
        list.setPadding(0, 6.dp, 0, 10.dp)
        list.clipToPadding = false
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy < 0 && lm.findFirstVisibleItemPosition() <= 3) load()
                if (dy < -6) act.hideKeyboard(field)
            }
        })
        load()
        val send = act.text(L("Send", "发送"), 14f, C.bg, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(16.dp, 0, 16.dp, 0)
            background = box(C.fg)
            alpha = 0.35f
            pressable(0.94f) { send() }
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { send.alpha = if (s.isNullOrBlank()) 0.35f else 1f }
        })
        return act.col {
            addView(act.topBar(user.name))
            addView(context.divider())
            addView(list, linLp(MATCH, 0, 1f))
            addView(context.divider())
            addView(context.row {
                gravity = Gravity.BOTTOM
                setPadding(12.dp, 8.dp, 12.dp, 8.dp)
                field.apply {
                    textSize = 15f
                    setTextColor(C.fg); setHintTextColor(C.faint)
                    hint = L("Message ${user.name}", "发私信给 ${user.name}")
                    background = box(C.surface)
                    setPadding(12.dp, 9.dp, 12.dp, 9.dp)
                    minHeight = 40.dp
                    maxLines = 5
                }
                addView(field, linLp(0, WRAP, 1f))
                addView(send, linLp(WRAP, 40.dp).apply { marginStart = 8.dp })
            }, linLp())
            setPadding(0, 0, 0, Insets.bottom)
        }
    }

    /** The rows: a centred time before a message that comes 5 minutes after the one before it, then the messages. */
    private val rows = ArrayList<Any>()

    private fun rebuildRows() {
        rows.clear()
        var last = 0L
        for (m in msgs) {
            if (m.time - last > 5 * 60_000L) rows += m.time
            rows += m
            last = m.time
        }
    }

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    private fun load() {
        if (loading || !more) return
        loading = true
        val before = msgs.firstOrNull()?.time ?: 0L
        launch {
            try {
                val (l, m) = Api.history(user.id, before)
                val fresh = l.filter { n -> msgs.none { it.id == n.id } }
                // older messages go in above without moving what is on screen
                val anchor = lm.findFirstVisibleItemPosition()
                val anchorTop = list.getChildAt(0)?.top ?: 0
                val oldRows = rows.size
                msgs.addAll(0, fresh)
                more = m && fresh.isNotEmpty()
                rebuildRows()
                list.adapter?.notifyDataSetChanged()
                if (before == 0L) list.scrollToPosition(rows.size - 1)
                else if (anchor >= 0) lm.scrollToPositionWithOffset(anchor + rows.size - oldRows, anchorTop)
                if (before == 0L && msgs.isEmpty()) toast(L("No messages yet", "还没有消息"))
            } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            loading = false
        }
    }

    private fun timeLabel(t: Long): View = act.text(Fmt.time(t), 11f, C.faint).apply {
        gravity = Gravity.CENTER
        setPadding(0, 14.dp, 0, 6.dp)
    }

    /** One message: the avatar and a bubble sized to its text, or a card for a shared song, album or playlist. */
    private fun bubble(m: ChatMsg): View {
        val mine = m.fromId != user.id
        val maxW = (screenW * 0.7f).toInt()
        return act.row {
            gravity = (if (mine) Gravity.END else Gravity.START) or Gravity.TOP
            setPadding(12.dp, 5.dp, 12.dp, 5.dp)
            val av = CoverView(context, 38)
            av.set(if (mine) Account.me?.avatar else user.avatar)
            val body = context.col {
                gravity = if (mine) Gravity.END else Gravity.START
                // a card's text is usually its own title again: then only the card
                val showText = m.text.isNotEmpty() && m.text != m.cardTitle
                if (showText) addView(context.text(m.text, 15f, C.fg).apply {
                    background = box(if (mine) C.alpha(C.fg, 0.12f) else C.surface)
                    setPadding(12.dp, 9.dp, 12.dp, 9.dp)
                    setLineSpacing(0f, 1.3f)
                    maxWidth = maxW
                    setTextIsSelectable(true)
                }, LinearLayout.LayoutParams(WRAP, WRAP))
                if (m.cardTitle != null) addView(card(m), LinearLayout.LayoutParams((screenW * 0.64f).toInt(), WRAP).apply { if (showText) topMargin = 6.dp })
            }
            if (mine) {
                addView(body, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = 8.dp })
                addView(av, linLp(38.dp, 38.dp))
            } else {
                addView(av, linLp(38.dp, 38.dp))
                addView(body, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = 8.dp })
            }
            layoutParams = ViewGroup.LayoutParams(MATCH, WRAP)
        }
    }

    /** A shared song (plays on a tap), album or playlist (opens), or an official account's card. */
    private fun card(m: ChatMsg): View = act.col {
        background = box(C.surface, C.line)
        setPadding(10.dp, 10.dp, 10.dp, 10.dp)
        addView(context.row {
            gravity = Gravity.CENTER_VERTICAL
            if (m.cardPic != null) addView(CoverView(context, 52).apply { set(m.cardPic) }, linLp(52.dp, 52.dp).apply { marginEnd = 10.dp })
            addView(context.col {
                addView(context.text(m.cardTitle ?: "", 14f, C.fg, bold = true, lines = 2), linLp())
                if (!m.cardSub.isNullOrEmpty()) addView(context.text(m.cardSub, 12f, C.muted, lines = 2), linLp().apply { topMargin = 3.dp })
            }, linLp(0, WRAP, 1f))
            if (m.song != null) addView(ImageView(context).apply { setImageDrawable(Ico.play.copy(C.fg)) }, linLp(22.dp, 22.dp).apply { marginStart = 6.dp })
        }, linLp())
        val kind = when { m.song != null -> L("Song", "单曲"); m.albumId != null -> L("Album", "专辑"); m.playlistId != null -> L("Playlist", "歌单"); else -> null }
        if (kind != null) addView(context.text(kind, 11f, C.faint), linLp().apply { topMargin = 8.dp })
        tapShade({
            when {
                m.song != null -> act.play(listOf(m.song), 0, user.name, "chat")
                m.playlistId != null -> act.openPlaylist(Playlist(m.playlistId, m.cardTitle ?: "", m.cardPic))
                m.albumId != null -> act.openList({ Api.album(m.albumId) }, "album:${m.albumId}")
            }
        })
    }

    private fun send() {
        val text = field.text.toString().trim()
        if (text.isEmpty() || sending) return
        sending = true
        launch {
            try {
                Api.sendText(user.id, text)
                field.setText("")
                msgs += ChatMsg(System.currentTimeMillis(), Account.me?.id ?: 0, System.currentTimeMillis(), text)
                rebuildRows()
                @Suppress("NotifyDataSetChanged") list.adapter?.notifyDataSetChanged()
                list.scrollToPosition(rows.size - 1)
            } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            sending = false
        }
    }

    private var sending = false
}

@Suppress("unused") private val keepIv = ImageView::class
