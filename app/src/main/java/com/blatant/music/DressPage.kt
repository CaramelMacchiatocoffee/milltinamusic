package com.blatant.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import kotlinx.coroutines.launch

/**
 * 装扮: NetEase's player decorations like the official app's decoration page. "Mine" lists the ones the
 * account may wear (free, and VIP / SVIP ones with that membership) after "None"; then NetEase's
 * own groups. Three phone-shaped pictures a row; the worn one has a check, locked ones a lock.
 */
class DressPage(act: MainActivity) : Page(act) {
    private val list = Rv(act)
    private val items = Items()
    private val state = LoadState(act) { load(true) }
    private lateinit var tabs: SlideTabs
    private var tab = 0
    private var groups: List<DressGroup> = emptyList()

    override fun build(): View {
        Dress.listeners += changed
        Account.listeners += changed
        list.adapter = items
        val cols = 3
        list.layoutManager = GridLayoutManager(act, cols).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(p: Int) = if (items.items.getOrNull(p) is Cell) 1 else cols
            }
        }
        list.clipToPadding = false
        list.setPadding(9.dp, 4.dp, 9.dp, Insets.listEnd)
        tabs = SlideTabs(act, listOf(L("Mine", "我的")), 0, 14f) { if (it != tab) { tab = it; render(); list.scrollToPosition(0) } }
        load(false)
        return act.col {
            addView(act.topBar(L("Decorations", "装扮")))
            addView(tabs, linLp(MATCH, 40.dp).apply { marginStart = 6.dp; marginEnd = 6.dp; bottomMargin = 4.dp })
            addView(FrameLayout(context).apply {
                addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(state, FrameLayout.LayoutParams(MATCH, MATCH))
            }, linLp(MATCH, 0, 1f))
        }
    }

    override fun onClose() {
        Dress.listeners -= changed
        Account.listeners -= changed
        super.onClose()
    }

    private val changed: () -> Unit = { if (groups.isNotEmpty()) render() }

    private fun load(force: Boolean) {
        state.loading()
        launch {
            try {
                runCatching { Dress.rights() }
                groups = Dress.load(force)
                tabs.setLabels(listOf(L("Mine", "我的")) + groups.map { it.name }, tab)
                state.done()
                render()
            } catch (e: Exception) {
                state.error(e.message ?: L("Network error", "网络错误"))
            }
        }
    }

    private fun render() {
        val out = ArrayList<Item>()
        if (tab == 0) {
            if (!Account.loggedIn) out += Note(L("Log in to see the VIP decorations your account has.", "登录后可以看到你的账号能用的会员装扮。"))
            out += Cell(null)
            for (g in groups) for (it in g.items) if (Dress.canWear(it)) out += Cell(it)
        } else {
            groups.getOrNull(tab - 1)?.items?.forEach { out += Cell(it) }
        }
        items.set(out.distinctBy { (it as? Cell)?.item?.id ?: -it.hashCode().toLong() })
    }

    private class Note(val s: String) : Item(2) {
        override fun create(parent: ViewGroup): View = parent.context.text("", 12f, C.muted).apply { setPadding(6.dp, 4.dp, 6.dp, 10.dp) }
        override fun bind(v: View, pos: Int) { (v as TextView).text = s }
    }

    /** One decoration (or "None" for [item] null): its picture, name, tag, check or lock, download progress. */
    private inner class Cell(val item: DressItem?) : Item(1) {
        override val stableId: Long get() = item?.id ?: 0L

        override fun create(parent: ViewGroup): View = parent.context.col {
            setPadding(3.dp, 3.dp, 3.dp, 12.dp)
            addView(Ratio(context, 16f / 9f).apply {
                setBackgroundColor(C.surface)
                lookClip()
                addView(ImageView(context).apply { tag = "pic"; scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(context.text("", 13f, C.muted).apply { tag = "none"; gravity = Gravity.CENTER }, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(context.text("", 9f, C.white, bold = true).apply {
                    tag = "tag"; setPadding(5.dp, 1.dp, 5.dp, 1.dp); background = box(0xA6000000.toInt())
                }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(5.dp, 5.dp, 5.dp, 5.dp) })
                addView(ImageView(context).apply { tag = "mark"; setPadding(3.dp, 3.dp, 3.dp, 3.dp) },
                    FrameLayout.LayoutParams(22.dp, 22.dp, Gravity.BOTTOM or Gravity.END).apply { setMargins(6.dp, 6.dp, 6.dp, 6.dp) })
                addView(context.text("", 12f, C.white, bold = true).apply { tag = "prog"; gravity = Gravity.CENTER; setBackgroundColor(0x80000000.toInt()) },
                    FrameLayout.LayoutParams(MATCH, MATCH))
            }, linLp(MATCH, WRAP))
            addView(context.text("", 12f, C.fg, lines = 1).apply { tag = "name" }, linLp().apply { topMargin = 5.dp })
        }

        override fun bind(v: View, pos: Int) {
            val pic = v.findViewWithTag<ImageView>("pic")
            val none = v.findViewWithTag<TextView>("none")
            val tagV = v.findViewWithTag<TextView>("tag")
            val mark = v.findViewWithTag<ImageView>("mark")
            val prog = v.findViewWithTag<TextView>("prog")
            val name = v.findViewWithTag<TextView>("name")
            val it = item
            val worn = (it?.id ?: 0L) == Dress.current
            if (it == null) {
                Img.load(pic, null)
                none.text = L("None", "无装扮")
                none.visibility = View.VISIBLE
                tagV.visibility = View.GONE
                name.text = L("Plain player", "普通播放页")
            } else {
                none.visibility = View.GONE
                Img.load(pic, it.thumb)
                tagV.visibility = if (it.tag == "free") View.GONE else View.VISIBLE
                tagV.text = if (it.tag == "svip") "SVIP" else "VIP"
                name.text = it.name
            }
            val locked = it != null && !Dress.canWear(it)
            when {
                worn -> { mark.visibility = View.VISIBLE; mark.setImageDrawable(Ico.check.copy(C.black)); mark.background = box(C.white) }
                locked -> { mark.visibility = View.VISIBLE; mark.setImageDrawable(Ico.lock.copy(C.white)); mark.background = box(0xA6000000.toInt()) }
                else -> mark.visibility = View.GONE
            }
            val p = it?.let { d -> Dress.progress[d.id] }
            prog.visibility = if (p != null) View.VISIBLE else View.GONE
            if (p != null) prog.text = "${(p * 100).toInt()}%"
            v.tapShade({ _ -> if (it == null) wearNone() else act.push(DressDetail(act, it)) })
        }
    }

    private fun wearNone() {
        if (Dress.current == 0L) return
        Dress.wear(null)
        toast(L("Plain player", "已换回普通播放页"))
    }
}

/** A frame whose height is its width times [ratio]. */
@SuppressLint("ViewConstructor")
class Ratio(ctx: Context, private val ratio: Float) : FrameLayout(ctx) {
    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((width * ratio).toInt(), MeasureSpec.EXACTLY))
    }
}

/**
 * One decoration: NetEase's own preview video of it full screen, its name and words, and the button:
 * Wear (downloads its package first), Wearing, or which membership it needs.
 */
class DressDetail(act: MainActivity, private val item: DressItem) : Page(act) {
    override val showBars = false
    override val lightIcons = true
    private val video = LoopVideo(act)
    private val poster = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val button = act.text("", 15f, C.black, bold = true).apply { gravity = Gravity.CENTER }
    private val hint = act.text("", 12f, 0xB3FFFFFF.toInt()).apply { gravity = Gravity.CENTER }

    override fun build(): View = FrameLayout(act).apply {
        setBackgroundColor(C.black)
        addView(poster, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(video, FrameLayout.LayoutParams(MATCH, MATCH))
        Img.load(poster, item.poster?.let { "${it.replaceFirst("http://", "https://")}?imageView=1&thumbnail=720x0&type=webp" })
        item.video?.let { video.play(it) }
        // the words over a fade at the bottom
        addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xCC000000.toInt(), 0xF0000000.toInt()))
        }, FrameLayout.LayoutParams(MATCH, 300.dp, Gravity.BOTTOM))
        addView(act.col {
            setPadding(24.dp, 0, 24.dp, Insets.bottom + 20.dp)
            addView(context.text(item.name, 22f, C.white, bold = true, lines = 2))
            if (item.sub.isNotEmpty()) addView(context.text(item.sub, 14f, 0xD9FFFFFF.toInt(), lines = 2), linLp().apply { topMargin = 4.dp })
            if (item.about.isNotEmpty()) addView(context.text(item.about, 12f, 0x99FFFFFF.toInt(), lines = 3).apply { setLineSpacing(0f, 1.3f) }, linLp().apply { topMargin = 8.dp })
            addView(button, linLp(MATCH, 46.dp).apply { topMargin = 18.dp })
            addView(hint, linLp().apply { topMargin = 8.dp })
        }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        addView(act.row {
            setPadding(4.dp, Insets.top, 6.dp, 0)
            addView(context.icon(Ico.back, 22, C.white, 13).apply { pressable(0.85f) { act.pop() } })
        }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        button.pressable(0.97f) { tap() }
        Dress.listeners += changed
        update()
    }

    private val changed: () -> Unit = { update() }

    override fun onShow() { video.resume() }
    override fun onHide() { video.pause() }

    override fun onClose() {
        Dress.listeners -= changed
        video.release()
        super.onClose()
    }

    private fun update() {
        val p = Dress.progress[item.id]
        val worn = Dress.current == item.id
        val can = Dress.canWear(item)
        button.text = when {
            p != null -> L("Downloading ${(p * 100).toInt()}%", "下载中 ${(p * 100).toInt()}%")
            worn -> L("Wearing", "使用中")
            !can && item.tag == "svip" -> L("SVIP only", "黑胶SVIP 专属")
            !can -> L("VIP only", "黑胶VIP 专属")
            else -> L("Wear", "使用")
        }
        button.background = box(if (can && !worn) C.white else 0x40FFFFFF)
        button.setTextColor(if (can && !worn) C.black else C.white)
        hint.text = when {
            worn -> L("Tap to take it off", "点击卸下")
            !can && !Account.loggedIn -> L("Log in to use your VIP decorations", "登录后可使用会员装扮")
            !can -> L("Your account doesn't have this membership", "你的账号没有这个会员")
            Dress.installed(item.id) -> ""
            else -> L("Downloaded once, then kept on the phone", "第一次使用时下载，之后保存在手机里")
        }
    }

    private fun tap() {
        if (Dress.progress.containsKey(item.id)) return
        if (Dress.current == item.id) {
            Dress.wear(null)
            toast(L("Taken off", "已卸下"))
            return
        }
        if (!Dress.canWear(item)) {
            if (!Account.loggedIn) act.logIn()
            return
        }
        MusicApp.scope.launch {
            try {
                Dress.install(item)
                Dress.wear(item)
                toast(L("Wearing ${item.name}", "已使用「${item.name}」"))
            } catch (e: Exception) {
                toast(e.message ?: L("Download failed", "下载失败"))
            }
        }
    }
}

/** A muted, looping, centre-cropped video from the network. */
class LoopVideo(ctx: Context) : TextureView(ctx), TextureView.SurfaceTextureListener {
    private var mp: MediaPlayer? = null
    private var url: String? = null
    private var surface: Surface? = null
    private var vw = 0
    private var vh = 0
    private var paused = false
    private var prepared = false

    init {
        surfaceTextureListener = this
        alpha = 0f
    }

    fun play(u: String) { url = u; open() }

    private fun open() {
        val u = url ?: return
        val s = surface ?: return
        if (mp != null) return
        mp = MediaPlayer().apply {
            try {
                // the video host refuses players without an app-like agent
                setDataSource(context, Uri.parse(u.replaceFirst("http://", "https://")), mapOf("User-Agent" to "okhttp/4.9.3"))
                setSurface(s)
                isLooping = true
                setVolume(0f, 0f)
                setOnVideoSizeChangedListener { _, w, h -> vw = w; vh = h; crop() }
                setOnPreparedListener { prepared = true; if (!paused) it.start() }
                setOnInfoListener { _, what, _ -> if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) animate().alpha(1f).setDuration(220).start(); false }
                setOnErrorListener { _, a, b -> log("dress", "preview $a/$b"); true }
                prepareAsync()
            } catch (e: Exception) { log("dress", "preview: $e") }
        }
    }

    private fun crop() {
        if (vw <= 0 || vh <= 0 || width <= 0 || height <= 0) return
        val s = maxOf(width / vw.toFloat(), height / vh.toFloat())
        val m = Matrix()
        m.setScale(vw * s / width, vh * s / height, width / 2f, height / 2f)
        setTransform(m)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); crop() }

    fun pause() { paused = true; runCatching { mp?.takeIf { it.isPlaying }?.pause() } }
    fun resume() { paused = false; if (prepared) runCatching { mp?.start() } }

    fun release() {
        runCatching { mp?.release() }
        mp = null
        prepared = false
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = Surface(st); open() }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = crop()
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release(); surface?.release(); surface = null; return true }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
}

@Suppress("unused") private val keepLin = LinearLayout::class
