package com.blatant.music

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings in groups: the first page lists them, each with what is set now, and a group opens
 * its own page. Appearance (theme, corners, background picture), Player (look, sound quality),
 * Language & layout, Account, Storage, About.
 */
class SettingsPage(act: MainActivity, private val isTab: Boolean = false, private val group: Group? = null) : Page(act) {
    enum class Group { LOOK, PLAYER, GENERAL, ACCOUNT, STORAGE, ABOUT }

    companion object {
        /** A language, direction or theme change rebuilds the activity, which then opens this group again. */
        var reopen: Group? = null

        fun title(g: Group?): String = when (g) {
            null -> L("Settings", "设置")
            Group.LOOK -> L("Appearance", "外观")
            Group.PLAYER -> L("Player", "播放器")
            Group.GENERAL -> L("Language & layout", "语言与布局")
            Group.ACCOUNT -> L("Account", "账号")
            Group.STORAGE -> L("Storage", "存储")
            Group.ABOUT -> L("About", "关于")
        }
    }

    private val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var cacheMb: String? = null

    override fun build(): View {
        Account.listeners += refresh
        Backdrop.listeners += refresh
        player.listeners += qualityChanged
        render()
        measure()
        return act.col {
            if (isTab) addView(act.row {
                setPadding(16.dp, Insets.top, 6.dp, 0)
                addView(context.text(title(group), 17f, C.fg, bold = true), linLp(0, WRAP, 1f))
                layoutParams = LinearLayout.LayoutParams(MATCH, Insets.top + 52.dp)
            }) else addView(act.topBar(title(group)))
            addView(ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(body)
                clipToPadding = false
                setPadding(0, 0, 0, Insets.listEnd)
            }, linLp(MATCH, 0, 1f))
        }
    }

    private var shownPicture: Any? = null
    private val refresh: () -> Unit = {
        // the strength slider changes the veil while dragged: only a new picture rebuilds the page
        val pic = Backdrop.bitmap
        if (pic !== shownPicture || Account.version != shownAccount || Account.me != shownMe) render()
    }
    private var shownAccount = -1
    private var shownMe: User? = null
    private var lastQuality = ""
    private val qualityChanged: () -> Unit = {
        val q = player.quality + player.gotLevel
        if (q != lastQuality) { lastQuality = q; render() }
    }

    override fun onClose() {
        Account.listeners -= refresh
        Backdrop.listeners -= refresh
        player.listeners -= qualityChanged
        super.onClose()
    }

    override fun onShow() { measure() }

    private fun measure() {
        launch {
            val b = withContext(Dispatchers.IO) { Img.diskBytes() }
            cacheMb = String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
            render()
        }
    }

    private fun section(t: String) = body.addView(act.text(t, 12f, C.muted).apply { setPadding(16.dp, 18.dp, 16.dp, 8.dp) })

    private fun row(icon: Ico, text: String, detail: String? = null, tap: () -> Unit) = body.addView(act.row {
        setPadding(16.dp, 0, 16.dp, 0)
        addView(ImageView(context).apply { setImageDrawable(icon.copy(C.muted)) }, linLp(20.dp, 20.dp).apply { marginEnd = 14.dp })
        addView(context.text(text, 14f, C.fg, lines = 1), linLp(0, WRAP, 1f))
        if (detail != null) addView(context.text(detail, 12f, C.muted))
        tapShade({ tap() })
    }, linLp(MATCH, 48.dp))

    private fun button(label: String, tap: () -> Unit): View = act.text(label, 13f, C.fg).apply {
        gravity = Gravity.CENTER
        background = box(0, C.line)
        setPadding(14.dp, 0, 14.dp, 0)
        pressable(0.95f) { tap() }
    }

    private fun note(s: String, top: Int = 6) = body.addView(act.text(s, 11f, C.faint).apply { setPadding(16.dp, top.dp, 16.dp, 0); setLineSpacing(0f, 1.4f) })

    private fun choice(labels: List<String>, keys: List<String>, now: String, pick: (String) -> Unit) =
        body.addView(Choice(act, labels, keys.indexOf(now).coerceAtLeast(0)) { i -> if (keys[i] != now) pick(keys[i]) },
            linLp(MATCH, 34.dp).apply { leftMargin = 16.dp; rightMargin = 16.dp })

    /** Theme, language and direction are read while the screens are built: build them again, back on this group. */
    private fun rebuild() {
        reopen = group
        act.recreate()
    }

    private fun themeName() = when (Theme.mode) { "light" -> L("Light", "浅色"); "dark" -> L("Dark", "深色"); else -> L("System", "跟随系统") }
    private fun dirName() = when (Direction.mode) { "ltr" -> L("Left to right", "从左到右"); "rtl" -> L("Right to left", "从右到左"); else -> L("System", "跟随系统") }
    private fun langName() = when (Lang.mode) { "en" -> "English"; "zh" -> "中文"; else -> L("System", "跟随系统") }
    private fun skinName(k: String) = if (k == "starry") L("Starry Night", "梵高星空") else L("Plain", "简洁")

    /** One group row: icon, name, what is set now, chevron. Rows of a block touch on one grey card. */
    private class Entry(val icon: Ico, val group: Group, val detail: String?)

    private fun block(vararg es: Entry) {
        val box = act.col {}
        es.forEachIndexed { i, e ->
            box.addView(act.row {
                background = GroupBg(C.surface, i == 0, i == es.size - 1)
                setPadding(14.dp, 0, 10.dp, 0)
                addView(ImageView(context).apply { setImageDrawable(e.icon.copy(C.fg)) }, linLp(22.dp, 22.dp).apply { marginEnd = 14.dp })
                addView(context.text(title(e.group), 15f, C.fg, lines = 1), linLp(WRAP, WRAP))
                addView(context.text(e.detail ?: "", 12f, C.muted, lines = 1).apply { gravity = Gravity.END }, linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
                addView(ImageView(context).apply { setImageDrawable(Ico.chevron.copy(C.faint)) }, linLp(20.dp, 20.dp).apply { marginStart = 4.dp })
                tapShade({ act.push(SettingsPage(act, group = e.group)) })
            }, linLp(MATCH, 54.dp))
        }
        body.addView(box, linLp().apply { leftMargin = 12.dp; rightMargin = 12.dp; topMargin = 12.dp })
    }

    private fun render() {
        shownPicture = Backdrop.bitmap
        shownAccount = Account.version
        shownMe = Account.me
        body.removeAllViews()
        when (group) {
            null -> {
                block(
                    Entry(Ico.palette, Group.LOOK, "${themeName()} · ${cornerLabel(Look.corner)}"),
                    Entry(Ico.album, Group.PLAYER, listOfNotNull(skinName(PlayerLook.skin).takeIf { PlayerLook.starryInstalled }, NowPlaying.qualityName(player.quality)).joinToString(" · ")),
                    Entry(Ico.globe, Group.GENERAL, "${langName()} · ${dirName()}"),
                )
                block(
                    Entry(Ico.person, Group.ACCOUNT, if (Account.loggedIn) Account.me?.name else L("Not logged in", "未登录")),
                    Entry(Ico.sweep, Group.STORAGE, cacheMb),
                    Entry(Ico.info, Group.ABOUT, BuildConfigLite.version),
                )
            }
            Group.LOOK -> { theme(); corners(); picture() }
            Group.PLAYER -> { playerLook(); section(L("Sound quality", "音质")); body.addView(act.qualityRows()) }
            Group.GENERAL -> { language(); direction() }
            Group.ACCOUNT -> account()
            Group.STORAGE -> storage()
            Group.ABOUT -> about()
        }
    }

    private fun theme() {
        section(L("Theme", "主题"))
        choice(listOf(L("System", "跟随系统"), L("Light", "浅色"), L("Dark", "深色")), listOf("system", "light", "dark"), Theme.mode) { Theme.set(it); rebuild() }
    }

    private fun language() {
        section(L("Language", "语言"))
        choice(listOf(L("System", "跟随系统"), "English", "中文"), listOf("system", "en", "zh"), Lang.mode) { Lang.set(it); rebuild() }
        note(L("Song names, comments and NetEase's own titles stay as NetEase sends them.", "歌名、评论和网易云自己的标题按网易云原样显示。"))
    }

    private fun direction() {
        section(L("Layout direction", "布局方向"))
        choice(listOf(L("System", "跟随系统"), L("Left to right", "从左到右"), L("Right to left", "从右到左")), listOf("system", "ltr", "rtl"), Direction.mode) { Direction.set(it); rebuild() }
        note(L("System follows the phone, Force RTL in Developer options included.", "跟随系统时与手机一致，包括开发者选项里的「强制使用从右到左的布局方向」。"))
    }

    private fun corners() {
        section(L("Corners", "圆角"))
        lateinit var cornerValue: android.widget.TextView
        body.addView(act.row {
            setPadding(16.dp, 0, 16.dp, 0)
            addView(context.text(L("Corner radius", "圆角大小"), 14f, C.fg), linLp(0, WRAP, 1f))
            cornerValue = context.text(cornerLabel(Look.corner), 13f, C.muted)
            addView(cornerValue)
        }, linLp())
        body.addView(DampSlider(act, 0f, Look.MAX, Look.corner) { v ->
            cornerValue.text = cornerLabel(v)
            Look.setCorner(v, act.window.decorView)
        }, linLp(MATCH, 40.dp).apply { leftMargin = 16.dp; rightMargin = 16.dp; topMargin = 4.dp })
        note(L("Covers, the bottom bars, buttons, menus, dialogs and the playing row follow it.", "封面、底部栏、按钮、菜单、对话框和正在播放那一行都跟着它变。"), 0)
    }

    private fun playerLook() {
        // a build without the decoration's pictures has only the plain look: nothing to pick
        if (!PlayerLook.starryInstalled) return
        section(L("Player look", "播放器样式"))
        body.addView(act.row {
            setPadding(16.dp, 0, 16.dp, 0)
            val looks = listOf("starry" to skinName("starry"), "plain" to skinName("plain"))
            for ((key, label) in looks) addView(act.col {
                gravity = Gravity.CENTER_HORIZONTAL
                val on = PlayerLook.skin == key
                addView(LookPreview(context, key).apply { background = box(0, if (on) C.fg else C.line, if (on) 2.dp else 1); setPadding(2.dp, 2.dp, 2.dp, 2.dp); lookClip() }, linLp(92.dp, 164.dp))
                addView(context.text(label, 12f, if (on) C.fg else C.muted).apply { if (on) weight(600) }, linLp(WRAP, WRAP).apply { topMargin = 6.dp })
                pressable(0.96f) {
                    if (PlayerLook.skin != key) {
                        PlayerLook.set(key)
                        act.closeNowPlaying()
                        act.resetPlayer()
                        render()
                    }
                }
            }, linLp(WRAP, WRAP).apply { marginEnd = 14.dp })
        }, linLp())
        note(L("The decoration you wear in the official app, with its own disc, sky and village.", "你在官方 app 里戴的播放器装扮，有它自己的唱片、星空和村庄。"), 8)
    }

    private fun picture() {
        section(L("Background picture", "背景图片"))
        body.addView(act.row {
            setPadding(16.dp, 0, 16.dp, 0)
            addView(FrameLayout(context).apply {
                setBackgroundColor(C.surface)
                lookClip()
                val bmp = Backdrop.bitmap
                if (bmp == null) addView(ImageView(context).apply { setImageDrawable(Ico.image.copy(C.faint)) }, FrameLayout.LayoutParams(24.dp, 24.dp, Gravity.CENTER))
                else addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bmp) }, FrameLayout.LayoutParams(MATCH, MATCH))
            }, linLp(54.dp, 96.dp))
            addView(context.col {
                addView(context.text(L("Shown behind every page", "显示在每个页面后面"), 12f, C.muted))
                addView(context.row {
                    addView(button(L("Choose", "选择")) { act.pickImage(max = 1600, to = "background") { p -> if (p != null) Backdrop.set(p) } }, linLp(WRAP, 30.dp).apply { marginEnd = 6.dp })
                    if (Backdrop.path != null) addView(button(L("Remove", "移除")) { Backdrop.set(null) }, linLp(WRAP, 30.dp))
                }, linLp().apply { topMargin = 8.dp })
            }, linLp(0, WRAP, 1f).apply { marginStart = 12.dp })
        }, linLp())
        if (Backdrop.path != null) {
            body.addView(act.text(L("Picture strength", "图片浓度"), 12f, C.muted).apply { setPadding(16.dp, 10.dp, 16.dp, 0) })
            // strength is the inverse of the veil over the picture
            body.addView(DampSlider(act, 0.05f, 0.7f, 1 - Backdrop.veil, 0.01f) { Backdrop.setVeil(1 - it, true) },
                linLp(MATCH, 40.dp).apply { leftMargin = 16.dp; rightMargin = 16.dp })
        }
    }

    private fun gap() = body.addView(View(act), linLp(MATCH, 8.dp))

    private fun account() {
        gap()
        if (Account.loggedIn) {
            row(Ico.person, Account.me?.name ?: L("Logged in", "已登录")) { act.goTab(TabBar.ME) }
            row(Ico.mail, L("Messages", "我的消息")) { act.goTab(TabBar.MAIL) }
            row(Ico.logout, L("Log out", "退出登录")) {
                act.confirm(L("Log out?", "退出登录？"), null, L("Log out", "退出登录")) { Account.logout(); toast(L("Logged out", "已退出登录")) }
            }
        } else {
            row(Ico.login, L("Log in", "登录")) { act.logIn() }
            row(Ico.key, L("Log in with MUSIC_U", "用 MUSIC_U 登录")) { act.pasteLogin() }
        }
    }

    private fun storage() {
        gap()
        row(Ico.sweep, L("Clear cover cache", "清除封面缓存"), cacheMb) {
            Img.clear()
            DiskCache.clear()
            toast(L("Cache cleared", "缓存已清除"))
            later(400) { measure() }
        }
    }

    private fun about() {
        gap()
        row(Ico.info, "milltinamusic", BuildConfigLite.version) {}
        note(L("If songs say \"Not available\", NetEase sees a foreign address: add milltinamusic to the VPN's list of apps that bypass it.",
            "如果歌曲显示「无法播放」，是网易云看到了海外 IP：把 milltinamusic 加进 VPN 的绕过应用列表。"), 4)
    }
}

private fun cornerLabel(n: Float) = if (n == 0f) L("Square", "直角") else "${Math.round(n)}"

object BuildConfigLite {
    val version: String get() = try {
        MusicApp.ctx.packageManager.getPackageInfo(MusicApp.ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }
}

/** A thumbnail of a player look, drawn from the skin's own pictures. */
class LookPreview(ctx: Context, private val key: String) : View(ctx) {
    private var sky: Bitmap? = null
    private var disc: Bitmap? = null
    private var ring: Bitmap? = null
    private var land: Bitmap? = null
    private val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    init {
        if (key == "starry") MusicApp.scope.launch {
            val bs = withContext(Dispatchers.IO) {
                fun load(n: String, s: Int) = try { ctx.assets.open("skin/starry/$n").use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) } } catch (_: Exception) { null }
                listOf(load("bg1.png", 4), load("disc.png", 4), load("disc1.png", 4), load("mask.png", 4))
            }
            sky = bs[0]; disc = bs[1]; ring = bs[2]; land = bs[3]
            invalidate()
        }
    }

    override fun onDraw(c: Canvas) {
        val l = paddingLeft.toFloat(); val t = paddingTop.toFloat()
        val w = width - paddingLeft - paddingRight.toFloat()
        val h = height - paddingTop - paddingBottom.toFloat()
        c.save()
        c.clipRect(l, t, l + w, t + h)
        if (key == "starry") {
            c.drawColor(0xFF12161E.toInt())
            sky?.let { c.drawBitmap(it, null, RectF(l, t, l + w, t + w * it.height / it.width), p) }
            val r = w * 0.39f; val cx = l + w / 2; val cy = t + h * 0.35f
            disc?.let { c.drawBitmap(it, null, RectF(cx - r, cy - r, cx + r, cy + r), p) }
            ring?.let { c.drawBitmap(it, null, RectF(cx - r, cy - r, cx + r, cy + r), p) }
            p.color = 0xFF2A3A55.toInt()
            c.drawCircle(cx, cy, r * 0.62f, p)
            land?.let { val top = cy + r * 0.55f - w * 0.12f; c.drawBitmap(it, null, RectF(l, top, l + w, top + w * it.height / it.width), p) }
        } else {
            c.drawColor(0xFF1C1C1C.toInt())
            p.color = 0xFF3A3A3A.toInt()
            val s = w * 0.62f
            c.drawRect(l + (w - s) / 2, t + h * 0.22f, l + (w + s) / 2, t + h * 0.22f + s, p)
            p.color = 0xFF555555.toInt()
            c.drawRect(l + w * 0.15f, t + h * 0.72f, l + w * 0.7f, t + h * 0.72f + 5.dp, p)
            c.drawRect(l + w * 0.15f, t + h * 0.82f, l + w * 0.85f, t + h * 0.82f + 3.dp, p)
        }
        c.restore()
    }
}

/** Equal cells with a block that slides to the picked one (mccheat.info .ml-tabs), square. */
@SuppressLint("ViewConstructor")
class Choice(ctx: Context, private val labels: List<String>, private var sel: Int, private val onPick: (Int) -> Unit) : View(ctx) {
    private val fill = Paint()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * resources.displayMetrics.scaledDensity; typeface = Typeface.DEFAULT }
    private var x = -1f
    private var anim: ValueAnimator? = null
    private val gap = 6.dp

    private fun cellW() = (width - gap * (labels.size - 1)).toFloat() / labels.size
    private fun leftOf(i: Int): Float {
        val idx = if (layoutDirection == LAYOUT_DIRECTION_RTL) labels.size - 1 - i else i
        return idx * (cellW() + gap)
    }

    override fun onDraw(c: Canvas) {
        val cw = cellW()
        if (x < 0) x = leftOf(sel)
        val r = Look.r(cw, height.toFloat())
        fill.isAntiAlias = true
        fill.color = C.surface
        for (i in labels.indices) c.drawRoundRect(leftOf(i), 0f, leftOf(i) + cw, height.toFloat(), r, r, fill)
        fill.color = C.fg
        c.drawRoundRect(x, 0f, x + cw, height.toFloat(), r, r, fill)
        val fm = text.fontMetrics
        for (i in labels.indices) {
            val l = leftOf(i)
            val covered = kotlin.math.abs(l - x) < cw / 2
            text.color = if (covered) C.bg else C.fg
            c.drawText(labels[i], l + (cw - text.measureText(labels[i])) / 2, height / 2f - (fm.ascent + fm.descent) / 2, text)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val cw = cellW()
            var i = (e.x / (cw + gap)).toInt().coerceIn(0, labels.size - 1)
            if (layoutDirection == LAYOUT_DIRECTION_RTL) i = labels.size - 1 - i
            haptic()
            val from = x
            val to = leftOf(i)
            sel = i
            anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 600
                interpolator = PathInterpolator(0.34f, 1.36f, 0.64f, 1f)
                addUpdateListener { x = from + (to - from) * (it.animatedValue as Float); invalidate() }
                start()
            }
            postDelayed({ onPick(i) }, 180)
        }
        return true
    }
}

/** A flat 2 dp track with a square thumb (the Flutter slider, square). */
@SuppressLint("ViewConstructor")
class SquareSlider(ctx: Context, private val min: Float, private val max: Float, private var value: Float, private val onChange: (Float) -> Unit, private val onEnd: (Float) -> Unit) : View(ctx) {
    private val p = Paint()
    private val thumb = 14.dp.toFloat()

    override fun onDraw(c: Canvas) {
        val w = width - thumb
        val f = ((value - min) / (max - min)).coerceIn(0f, 1f)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val x = thumb / 2 + (if (rtl) 1 - f else f) * w
        val cy = height / 2f
        p.color = C.line
        c.drawRect(thumb / 2, cy - 1.dp, width - thumb / 2, cy + 1.dp, p)
        p.color = C.fg
        if (rtl) c.drawRect(x, cy - 1.dp, width - thumb / 2, cy + 1.dp, p) else c.drawRect(thumb / 2, cy - 1.dp, x, cy + 1.dp, p)
        c.drawRect(x - thumb / 2, cy - thumb / 2, x + thumb / 2, cy + thumb / 2, p)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        var f = ((e.x - thumb / 2) / (width - thumb)).coerceIn(0f, 1f)
        if (layoutDirection == LAYOUT_DIRECTION_RTL) f = 1 - f
        value = min + f * (max - min)
        invalidate()
        onChange(value)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) onEnd(value)
        return true
    }
}
