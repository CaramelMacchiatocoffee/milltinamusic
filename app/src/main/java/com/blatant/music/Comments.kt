package com.blatant.music

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

/** A comment: round avatar, name and VIP mark, time and place, text, what it replies to, replies, likes. */
fun MainActivity.commentView(c: Comment, hideReplyTo: Boolean = false, onLike: (() -> Unit)?, onTap: (() -> Unit)?, onHold: (() -> Unit)?, onReplies: (() -> Unit)?): View = row {
    gravity = Gravity.TOP
    setPadding(14.dp, 12.dp, 10.dp, 10.dp)
    val av = CoverView(context, 34)
    av.set(c.avatar)
    av.clipToOutline = true
    av.outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) = outline.setOval(0, 0, view.width, view.height)
    }
    addView(av, linLp(34.dp, 34.dp))
    addView(col {
        addView(row {
            addView(context.text(c.name, 13f, C.muted, lines = 1))
            if (c.vipIcon != null) addView(ImageView(context).apply { adjustViewBounds = true; Img.load(this, c.vipIcon.replaceFirst("http://", "https://"), 0) }, linLp(WRAP, 13.dp).apply { marginStart = 4.dp })
        }, linLp())
        addView(context.text(listOfNotNull(c.timeText, c.location).filter { it.isNotEmpty() }.joinToString(" · "), 11f, C.faint), linLp().apply { topMargin = 1.dp })
        addView(context.text(c.content, 14f, C.fg).apply { setLineSpacing(0f, 1.4f) }, linLp().apply { topMargin = 6.dp })
        if (c.replyTo != null && !hideReplyTo) addView(context.text(c.replyTo, 12f, C.muted, lines = 3).apply {
            background = box(C.surface); setPadding(8.dp, 8.dp, 8.dp, 8.dp); setLineSpacing(0f, 1.35f)
        }, linLp().apply { topMargin = 6.dp })
        if (c.replies > 0 && onReplies != null) addView(context.text(L("${Fmt.count(c.replies)} replies ›", "${Fmt.count(c.replies)}条回复 ›"), 12f, C.link).apply { setOnClickListener { onReplies() } }, linLp(WRAP, WRAP).apply { topMargin = 6.dp })
    }, linLp(0, WRAP, 1f).apply { marginStart = 10.dp })
    addView(row {
        setPadding(8.dp, 2.dp, 4.dp, 8.dp)
        if (c.likes > 0) addView(context.text(Fmt.count(c.likes), 11f, if (c.liked) C.accent else C.faint), linLp(WRAP, WRAP).apply { marginEnd = 3.dp })
        val icon = ImageView(context).apply { setImageDrawable((if (c.liked) Ico.thumb else Ico.thumbLine).copy(if (c.liked) C.accent else C.faint)) }
        addView(icon, linLp(15.dp, 15.dp))
        if (onLike != null) setOnClickListener { onLike(); icon.bounce(0.6f) }
    })
    tapShade({ onTap?.invoke() }, if (onHold != null) { _ -> onHold() } else null)
}

/** A song's comments: recommended, hot or newest; like, reply, read the replies, write one. */
class CommentsPage(act: MainActivity, private val song: Song, private val close: (() -> Unit)? = null) : Page(act) {
    override val showBars = false
    private var sort = 1
    private val items = ArrayList<Comment>()
    private var page = 0
    private var cursor: String? = null
    private var more = true
    private var loading = false
    private var error: String? = null
    private var total = 0
    private var run = 0
    private var replyTo: Comment? = null
    val list = Rv(act)
    private val adapter = Items()
    private val count = act.text("", 13f, C.muted)
    private val field = EditText(act)
    private val replying = act.text("", 12f, C.muted, lines = 1)
    private val replyRow = act.row {}
    private var sending = false

    override fun build(): View {
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { if (list.lastVisible() >= adapter.itemCount - 6) load() }
        })
        load(first = true)
        return act.col {
            // in the panel over the player: a chevron that lowers the comments instead of Back
            val c = close
            addView(if (c == null) act.topBar(L("Comments", "评论"), count) else act.row {
                setPadding(4.dp, Insets.top, 6.dp, 0)
                addView(context.icon(Ico.down, 26, C.fg, 11).apply { pressable(0.85f) { c() } })
                addView(context.text(L("Comments", "评论"), 17f, C.fg, bold = true, lines = 1), linLp(0, WRAP, 1f))
                addView(count)
                layoutParams = LinearLayout.LayoutParams(MATCH, Insets.top + 52.dp)
            })
            addView(act.row {
                setPadding(14.dp, 0, 14.dp, 8.dp)
                val c = CoverView(context, 44); c.set(song.cover)
                addView(c, linLp(44.dp, 44.dp))
                addView(context.col {
                    addView(context.text(song.name, 14f, C.fg, lines = 1))
                    addView(context.text(song.artistText, 12f, C.muted, lines = 1))
                }, linLp(0, WRAP, 1f).apply { marginStart = 10.dp })
            })
            addView(SlideTabs(act, listOf(L("Recommended", "推荐"), L("Hot", "最热"), L("Newest", "最新")), 0, 13f) { setSort(it + 1) }, linLp(WRAP, 40.dp).apply { marginStart = 6.dp })
            addView(context.divider())
            addView(list, linLp(MATCH, 0, 1f))
            if (Account.loggedIn) addView(input())
            setPadding(0, 0, 0, Insets.bottom)
        }
    }

    private fun input(): View = act.col {
        setBackgroundColor(C.bg)
        addView(context.divider())
        replyRow.apply {
            setPadding(12.dp, 6.dp, 4.dp, 0)
            addView(replying, linLp(0, WRAP, 1f))
            addView(context.icon(Ico.close, 16, C.muted, 4).apply { pressable(0.85f) { setReply(null) } })
            visibility = View.GONE
        }
        addView(replyRow, linLp())
        addView(context.row {
            setPadding(12.dp, 6.dp, 4.dp, 6.dp)
            field.apply {
                textSize = 14f
                setTextColor(C.fg); setHintTextColor(C.faint)
                hint = L("Say something nice", "说点什么吧")
                background = box(C.surface)
                setPadding(10.dp, 8.dp, 10.dp, 8.dp)
                maxLines = 4
                filters = arrayOf(android.text.InputFilter.LengthFilter(140))
            }
            addView(field, linLp(0, WRAP, 1f))
            addView(context.icon(Ico.send, 22, C.fg, 12).apply { pressable(0.85f) { send() } })
        }, linLp())
    }

    private fun setReply(c: Comment?) {
        replyTo = c
        replyRow.visibility = if (c == null) View.GONE else View.VISIBLE
        replying.text = c?.let { L("Replying to ${it.name}", "回复 ${it.name}") } ?: ""
        field.hint = if (c == null) L("Say something nice", "说点什么吧") else L("Reply", "回复")
        if (c != null) {
            field.requestFocus()
            (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(field, 0)
        }
    }

    private fun setSort(s: Int) {
        if (s == sort) return
        sort = s
        run++
        loading = false
        load(first = true)
    }

    private fun load(first: Boolean = false) {
        if (loading || (!more && !first)) return
        val r = ++run
        loading = true
        if (first) { items.clear(); page = 0; cursor = null; more = true; error = null }
        render()
        launch {
            try {
                val p = Api.comments(song.id, sort, page + 1, cursor)
                if (r != run) return@launch
                page++
                items += p.comments
                cursor = p.cursor
                more = p.hasMore && p.comments.isNotEmpty()
                total = p.total
                count.text = if (total > 0) Fmt.count(total) else ""
                error = null
            } catch (e: Exception) {
                if (r == run) error = e.message
            }
            if (r == run) { loading = false; render() }
        }
    }

    private fun render() {
        val rows = ArrayList<Item>()
        items.forEachIndexed { i, c ->
            rows += object : Item(1) {
                override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(MATCH, WRAP) }
                override fun bind(v: View, pos: Int) {
                    val f = v as FrameLayout
                    f.removeAllViews()
                    f.addView(act.commentView(c, false, { like(i) }, { setReply(c.takeIf { Account.loggedIn }) }, { hold(c) }, { replies(c) }))
                }
            }
        }
        rows += ViewItem(2, { LoadState(act) { load(first = items.isEmpty()) }.apply { layoutParams = ViewGroup.LayoutParams(MATCH, 64.dp) } }, { v ->
            val s = v as LoadState
            when {
                loading -> s.loading()
                error != null -> s.error(error!!)
                else -> s.empty(if (items.isEmpty()) L("No comments yet", "还没有评论") else L("That is all", "没有更多了"))
            }
        })
        adapter.set(rows)
    }

    private fun like(i: Int) {
        if (!Account.loggedIn) { toast(L("Log in first", "请先登录")); return }
        val c = items[i]
        val on = !c.liked
        c.liked = on; c.likes += if (on) 1 else -1
        adapter.notifyItemChanged(i)
        launch {
            try { Api.likeComment(song.id, c.id, on) } catch (e: Exception) {
                c.liked = !on; c.likes += if (on) -1 else 1
                adapter.notifyItemChanged(i)
                toast(e.message ?: L("Failed", "失败"))
            }
        }
    }

    private fun hold(c: Comment) {
        val mine = c.userId == Account.me?.id
        val opts = ArrayList<Option>()
        opts += Option(L("Copy", "复制"), Ico.copy) { act.copyText(c.content); toast(L("Copied", "已复制")) }
        if (Account.loggedIn) opts += Option(L("Reply", "回复"), Ico.reply) { setReply(c) }
        if (mine) opts += Option(L("Delete", "删除"), Ico.trash, danger = true) {
            launch {
                try { Api.deleteComment(song.id, c.id); items.removeAll { it.id == c.id }; render() } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            }
        }
        act.options(null, opts)
    }

    private fun replies(c: Comment) = RepliesSheet(act, song, c) { setReply(it) }.show()

    private fun send() {
        val text = field.text.toString().trim()
        if (text.isEmpty() || sending) return
        sending = true
        val to = replyTo
        launch {
            try {
                if (to == null) Api.postComment(song.id, text) else Api.replyComment(song.id, to.id, text)
                field.setText("")
                act.hideKeyboard(field)
                setReply(null)
                toast(if (to == null) L("Posted", "已发布") else L("Replied", "已回复"))
                // your own comment shows first under Newest
                if (to == null) { sort = 3; run++; loading = false; load(first = true) }
            } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            sending = false
        }
    }
}

/**
 * The comments rising from the bottom over the full player (or Heartbeat / Roaming), pushing it
 * up out of the screen as they come: one spring moves both, so the two stay joined at the seam.
 * The chevron, Back, or a pull down on the header (or on the list once it is at its top) brings
 * the player back down the same way. [rest] (true once the player is fully hidden) lets its
 * skin stop drawing meanwhile.
 */
class CommentsPanel(act: MainActivity, song: Song, private val host: View, private val rest: (Boolean) -> Unit) : Overlay(act) {
    private val page = CommentsPage(act, song) { dismiss() }
    /** The panel's distance from the top: the host's height when closed, 0 when open. */
    private var y = 0f
    private var anim: SpringAnimation? = null
    private var closing = false
    private var rested = false
    private val full get() = host.height.toFloat().coerceAtLeast(1f)
    private val relift = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        if (bottom - top != oldBottom - oldTop && view.parent != null && !closing && anim?.isRunning != true) place(y)
    }

    override val view: FrameLayout = object : FrameLayout(act) {
        private var y0 = 0f
        private var x0 = 0f
        private var downY = 0f
        private var drag = false
        private var vt: VelocityTracker? = null
        private val slop = ViewConfiguration.get(act).scaledTouchSlop

        /** The header (bar, song row, tabs) always pulls; the list only from its top. */
        private fun canPull(localY: Float) = localY < Insets.top + 144.dp || !page.list.canScrollVertically(-1)

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    y0 = e.rawY; x0 = e.rawX; downY = e.y; drag = false
                    vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(e)
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dy = e.rawY - y0
                    if (!closing && dy > slop && dy > abs(e.rawX - x0) * 1.4f && canPull(downY)) {
                        drag = true
                        y0 = e.rawY
                        anim?.cancel()
                        act.hideKeyboard(this)
                        setRest(false)
                        return true
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            vt?.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; downY = e.y }
                MotionEvent.ACTION_MOVE -> if (drag) place(e.rawY - y0)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag) {
                    drag = false
                    vt?.computeCurrentVelocity(1000)
                    val v = vt?.yVelocity ?: 0f
                    if (y > 120.dp || v > 700 * density) dismiss(v) else move(0f, v) { setRest(true) }
                }
            }
            return true
        }
    }

    init {
        view.background = PageBg()
        view.isClickable = true
        view.addView(page.view, FrameLayout.LayoutParams(MATCH, MATCH))
        // the keyboard changes the host's height: keep it lifted by all of it, not by the old height
        host.addOnLayoutChangeListener(relift)
    }

    /** Both at once: the panel [to] px from the top, the host lifted by what the panel covers. */
    private fun place(to: Float) {
        y = to.coerceIn(0f, full)
        view.translationY = y
        host.translationY = y - full
    }

    private fun move(to: Float, velocity: Float = 0f, end: () -> Unit) {
        anim?.cancel()
        anim = SpringAnimation(FloatValueHolder(y)).apply {
            spring = SpringForce(to).setStiffness(340f).setDampingRatio(0.9f)
            setStartVelocity(velocity)
            addUpdateListener { _, v, _ -> place(v) }
            addEndListener { _, canceled, _, _ -> if (!canceled) end() }
            start()
        }
    }

    private fun setRest(r: Boolean) {
        if (r == rested) return
        rested = r
        rest(r)
    }

    override fun show() {
        super.show()
        page.onShow()
        act.lightBars(!isDark)
        y = screenH.toFloat()
        view.translationY = y
        view.post {
            y = full
            place(y)
            move(0f) { setRest(true) }
        }
    }

    override fun dismiss() = dismiss(0f)

    private fun dismiss(velocity: Float) {
        if (closing || view.parent == null) return
        closing = true
        act.hideKeyboard(view)
        setRest(false)
        page.onHide()
        // the player and the mode pages are dark: light bar icons again
        if (act.overlays.any { it is NowPlaying }) act.lightBars(false) else act.top()?.let { act.applyChrome(it) }
        move(full, velocity) {
            host.removeOnLayoutChangeListener(relift)
            host.translationY = 0f
            close()
            page.onClose()
        }
    }
}

/** The replies under one comment, in a tall sheet. */
class RepliesSheet(act: MainActivity, private val song: Song, private val head: Comment, private val onReply: (Comment) -> Unit) :
    Sheet(act, LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }, 0.8f, fixed = true) {
    private val body get() = panel.getChildAt(0) as LinearLayout
    private val list = Rv(act)
    private val adapter = Items()
    private val items = ArrayList<Comment>()
    private var time = -1L
    private var more = true
    private var loading = false
    private var error: String? = null
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    override fun onOpen() {
        super.onOpen()
        body.addView(act.row {
            setPadding(16.dp, 0, 4.dp, 0)
            addView(context.text(L("${head.replies} replies", "${head.replies}条回复"), 15f, C.fg, bold = true), linLp(0, WRAP, 1f))
            addView(context.icon(Ico.close, 20, C.fg, 12).apply { pressable(0.85f) { dismiss() } })
        }, LinearLayout.LayoutParams(MATCH, 48.dp))
        body.addView(act.divider())
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { if (list.lastVisible() >= adapter.itemCount - 5) load() }
        })
        body.addView(list, LinearLayout.LayoutParams(MATCH, 0, 1f))
        load()
    }

    override fun onClosed() { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }

    private fun load() {
        if (loading || !more) return
        loading = true
        render()
        scope.launch {
            try {
                val (l, m, t) = Api.floor(song.id, head.id, time)
                items += l
                more = m && l.isNotEmpty()
                time = t
                error = null
            } catch (e: Exception) { error = e.message }
            loading = false
            render()
        }
    }

    private fun render() {
        val rows = ArrayList<Item>()
        rows += ViewItem(1, { FrameLayout(act).apply {
            setBackgroundColor(C.alpha(C.surface, 0.5f))
            addView(act.commentView(head, false, null, { dismiss(); onReply(head) }, null, null))
        } })
        items.forEach { c ->
            rows += object : Item(2) {
                override fun create(parent: ViewGroup): View = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(MATCH, WRAP) }
                override fun bind(v: View, pos: Int) {
                    val f = v as FrameLayout
                    f.removeAllViews()
                    f.addView(act.commentView(c, c.replyToId == head.id, { like(c) }, { dismiss(); onReply(c) }, null, null))
                }
            }
        }
        rows += ViewItem(3, { LoadState(act) { load() }.apply { layoutParams = ViewGroup.LayoutParams(MATCH, 56.dp) } }, { v ->
            val s = v as LoadState
            when { loading -> s.loading(); error != null -> s.error(error!!); else -> s.done() }
        })
        adapter.set(rows)
    }

    private fun like(c: Comment) {
        if (!Account.loggedIn) return
        val on = !c.liked
        c.liked = on; c.likes += if (on) 1 else -1
        render()
        scope.launch {
            try { Api.likeComment(song.id, c.id, on) } catch (_: Exception) { c.liked = !on; c.likes += if (on) -1 else 1; render() }
        }
    }
}

@Suppress("unused") private val keepTv = TextView::class
