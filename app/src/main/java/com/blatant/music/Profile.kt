package com.blatant.music

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** The account's page: cover picture, avatar, name, level, VIP, follows, listening time, medals, playlists. */
class ProfilePage(act: MainActivity, private val isTab: Boolean = false) : Page(act) {
    override val lightIcons = true
    private var account = Account.version
    private val list = Rv(act)
    private val adapter = Items()
    private var profile: Profile? = null
    private var level: LevelInfo? = null
    private var hours: Int? = null
    private var vip: Vip? = null
    private var medals: Pair<Int, List<Medal>>? = null
    private var error: String? = null

    override fun build(): View {
        val host = FrameLayout(act)
        list.adapter = adapter
        list.setPadding(0, 0, 0, Insets.listEnd)
        list.onRefresh = { load(); Account.refresh() }
        host.addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
        list.withPullSpinner(host) { Insets.top + 40.dp }
        Account.listeners += changed
        showSaved()
        load()
        render()
        return host
    }

    private val changed: () -> Unit = {
        if (Account.version != account) {
            // signed in or out: the page starts over
            account = Account.version
            profile = null; level = null; hours = null; vip = null; medals = null; error = null
            showSaved()
            load()
        }
        render()
    }


    override fun onClose() {
        Account.listeners -= changed
        super.onClose()
    }

    private fun showSaved() {
        val uid = Account.me?.id ?: return
        launch {
            val s = DiskCache.read("profile:$uid") { JSONObject(it) } ?: return@launch
            delay(250)
            if (profile != null) return@launch
            profile = Profile.from(s.optJSONObject("profile") ?: return@launch)
            level = level ?: s.optJSONObject("level")?.let(LevelInfo::from)
            hours = hours ?: s.optInt("hours", -1).takeIf { it >= 0 }
            vip = vip ?: s.optJSONObject("vip")?.let(Vip::from)
            if (medals == null) s.optJSONArray("medals")?.let { a -> medals = s.optInt("medalCount", a.length()) to (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Medal::from) } }
            render()
        }
    }

    /** Each part shows as soon as it comes; the 400 KB medal list does not hold up the rest. */
    private fun load() {
        val uid = Account.me?.id ?: return
        launch {
            val p = async { runCatching { Api.profile(uid) } }
            val l = async { runCatching { Api.level() } }
            val h = async { runCatching { Api.listenHours() } }
            val v = async { runCatching { Api.vip(uid) } }
            val m = async { runCatching { Api.medals(uid) } }
            p.await().onSuccess { profile = it; error = null; render() }.onFailure { if (profile == null) { error = it.message; render() } }
            l.await().onSuccess { level = it; render() }
            h.await().onSuccess { hours = it; render() }
            v.await().onSuccess { vip = it; render() }
            m.await().onSuccess { medals = it; render() }
            list.refreshDone()
            val pr = profile ?: return@launch
            val keep = JSONObject().put("profile", pr.raw).put("level", level?.toJson() ?: JSONObject.NULL).put("hours", hours ?: -1)
                .put("vip", vip?.toJson() ?: JSONObject.NULL).put("medalCount", medals?.first ?: 0)
                .put("medals", JSONArray().apply { medals?.second?.forEach { put(it.toJson()) } })
            DiskCache.write("profile:$uid") { keep.toString() }
        }
    }

    private fun render() {
        val items = ArrayList<Item>()
        val prof = profile
        items += ViewItem(1, { header() }, { fillHeader(it) })
        if (!Account.loggedIn) {
            items += ViewItem(10, { act.col {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(24.dp, 30.dp, 24.dp, 0)
                addView(context.text(L("Log in to see your profile, messages and playlists.", "登录后查看你的主页、消息和歌单。"), 14f, C.muted).apply { gravity = Gravity.CENTER }, linLp(WRAP, WRAP))
                addView(context.textButton(L("Log in", "登录")) { act.logIn() }, linLp(WRAP, WRAP).apply { topMargin = 8.dp })
                addView(context.textButton(L("Log in with MUSIC_U", "用 MUSIC_U 登录"), C.muted) { act.pasteLogin() }, linLp(WRAP, WRAP))
            } })
            adapter.set(items)
            return
        }
        if (prof == null) items += ViewItem(2, { LoadState(act) { load() }.apply { layoutParams = ViewGroup.LayoutParams(MATCH, 120.dp) } }, { v ->
            val s = v as LoadState; val e = error; if (e == null) s.loading() else s.error(e)
        }) else {
            items += ViewItem(3, { stats() }, { fillStats(it) })
            if (vip != null || level != null) items += ViewItem(4, { cards() }, { fillCards(it) })
            items += ViewItem(5, { rankingRow() })
            medals?.takeIf { it.second.isNotEmpty() }?.let { m ->
                items += ViewItem(6, { act.section(L("Medals", "勋章"), act.text("${m.first}", 12f, C.muted).apply { setPadding(0, 0, 6.dp, 0) }) })
                items += ViewItem(7, { medalsRow(m.second) })
            }
        }
        val me = Account.me?.id
        val made = Account.playlists.filter { it.creatorId == me }
        val saved = Account.playlists.filter { it.creatorId != me }
        items += ViewItem(8, { act.section(L("Created playlists", "创建的歌单"), act.icon(Ico.add, 20, C.muted, 10).apply { pressable(0.85f) { newPlaylist() } }) })
        items += act.playlistBlock(made)
        if (saved.isNotEmpty()) {
            items += ViewItem(9, { act.section(L("Saved playlists", "收藏的歌单")) })
            items += act.playlistBlock(saved)
        }
        adapter.set(items)
    }

    private fun newPlaylist() {
        act.askText(L("New playlist", "新建歌单"), L("Name", "歌单名")) { name ->
            if (name.isBlank()) return@askText
            launch {
                try { Api.createList(name.trim()); Account.refreshPlaylists(); toast(L("Created", "已创建")) } catch (e: Exception) { toast(e.message ?: L("Failed", "失败")) }
            }
        }
    }

    private fun header(): View = act.col {
        addView(FrameLayout(context).apply {
            val bg = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(C.surface); tag = "bg" }
            addView(bg, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x59000000, 0, C.alpha(C.bg, 0.9f)))
            }, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(context.row {
                setPadding(4.dp, Insets.top, 4.dp, 0)
                if (!isTab) addView(context.icon(Ico.back, 22, C.white, 13).apply { pressable(0.85f) { act.pop() } })
                addView(View(context), linLp(0, 48.dp, 1f))
            }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
            addView(FrameLayout(context).apply {
                setPadding(2.dp, 2.dp, 2.dp, 2.dp)
                setBackgroundColor(C.bg)
                addView(CoverView(context, 76).apply { tag = "avatar" }, FrameLayout.LayoutParams(76.dp, 76.dp))
            }, FrameLayout.LayoutParams(80.dp, 80.dp, Gravity.BOTTOM or Gravity.START).apply { marginStart = 16.dp })
            addView(context.row {
                setPadding(12.dp, 0, 12.dp, 0)
                background = box(C.alpha(C.bg, 0.7f), C.line)
                addView(ImageView(context).apply { setImageDrawable(Ico.edit.copy(C.fg)) }, linLp(15.dp, 15.dp).apply { marginEnd = 4.dp })
                addView(context.text(L("Edit profile", "编辑资料"), 12f))
                pressable(0.95f) { profile?.let { p -> act.push(EditProfilePage(act, p) { changed -> if (changed) { load(); Account.refresh() } }) } }
            }, FrameLayout.LayoutParams(WRAP, 30.dp, Gravity.BOTTOM or Gravity.END).apply { marginEnd = 12.dp; bottomMargin = 8.dp })
        }, linLp(MATCH, Insets.top + 190.dp))
        addView(Flow(context, 6.dp).apply { tag = "tags"; setPadding(16.dp, 10.dp, 16.dp, 0) }, linLp())
        addView(context.text("", 13f, C.muted, lines = 3).apply { tag = "sign"; setPadding(16.dp, 6.dp, 16.dp, 0); setLineSpacing(0f, 1.3f) }, linLp())
    }

    private fun tag(text: String, color: Int, filled: Boolean = false): View = act.text(text, 10f, if (filled) C.white else color).apply {
        weight(700)
        setPadding(5.dp, 1.dp, 5.dp, 1.dp)
        background = if (filled) box(color) else box(0, color, 1.dp)
    }

    private fun fillHeader(v: View) {
        val prof = profile
        val bg = prof?.background
        Img.load(v.findViewWithTag("bg"), bg?.let { "${it.replaceFirst("http://", "https://")}?param=1080y720" }, 1080)
        v.findViewWithTag<CoverView>("avatar").set(prof?.avatar ?: Account.me?.avatar)
        val tags = v.findViewWithTag<Flow>("tags")
        tags.removeAllViews()
        tags.addView(act.text(prof?.name ?: Account.me?.name ?: "", 20f, C.fg).apply { weight(700) })
        if (prof != null) {
            tags.addView(FrameLayout(act).apply { setPadding(0, 6.dp, 0, 0); addView(tag("Lv.${prof.level}", C.fg)) })
            if (prof.vipType > 0) tags.addView(FrameLayout(act).apply { setPadding(0, 6.dp, 0, 0); addView(tag("VIP", C.accent, true)) })
        }
        val sign = v.findViewWithTag<android.widget.TextView>("sign")
        sign.visibility = if (prof == null) View.GONE else View.VISIBLE
        sign.text = prof?.signature?.ifEmpty { L("No signature yet", "还没有签名") } ?: ""
    }

    private fun stats(): View = act.row { setPadding(8.dp, 16.dp, 8.dp, 4.dp) }

    private fun fillStats(v: View) {
        val r = v as LinearLayout
        val p = profile ?: return
        r.removeAllViews()
        fun stat(value: String, label: String) = r.addView(act.col {
            gravity = Gravity.CENTER_HORIZONTAL
            // both lines centred on the column, so each number sits over its label
            addView(context.text(value, 16f, C.fg, bold = true).apply { gravity = Gravity.CENTER }, linLp(MATCH, WRAP))
            addView(context.text(label, 11f, C.muted).apply { gravity = Gravity.CENTER }, linLp(MATCH, WRAP).apply { topMargin = 2.dp })
        }, linLp(0, WRAP, 1f))
        stat(Fmt.count(p.follows), L("Following", "关注"))
        stat(Fmt.count(p.followers), L("Followers", "粉丝"))
        stat(hours?.let { Fmt.count(it) } ?: "-", L("Hours listened", "听歌时长(小时)"))
        stat(Fmt.count(p.listenSongs), L("Songs played", "累计听歌"))
    }

    private fun cards(): View = act.row { setPadding(14.dp, 12.dp, 14.dp, 0); gravity = Gravity.TOP }

    private fun fillCards(v: View) {
        val r = v as LinearLayout
        r.removeAllViews()
        vip?.let { vp ->
            r.addView(act.col {
                background = box(C.surface)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(10.dp, 10.dp, 10.dp, 10.dp)
                addView(context.row {
                    addView(context.text(if (vp.black) L("Black VIP", "黑胶VIP") else "VIP", 13f, C.fg, bold = true))
                    if (vp.level > 0) addView(tag("VIP${vp.level}", C.accent), linLp(WRAP, WRAP).apply { marginStart = 6.dp })
                })
                addView(context.text(if (vp.active) L("Until ${Fmt.day(vp.expires)}", "${Fmt.day(vp.expires)} 到期") else L("Not active", "未开通"), 11f, C.muted), linLp().apply { topMargin = 4.dp })
            }, linLp(0, 64.dp, 1f))
        }
        if (vip != null && level != null) r.addView(View(act), linLp(8.dp, 1))
        level?.let { l ->
            r.addView(act.col {
                background = box(C.surface)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(10.dp, 10.dp, 10.dp, 10.dp)
                addView(context.text(L("Level ${l.level}", "等级 Lv.${l.level}"), 13f, C.fg, bold = true))
                addView(FillBar(context, C.line, C.fg).apply { value = l.progress.toFloat() }, linLp(MATCH, 3.dp).apply { topMargin = 6.dp })
                addView(context.text(if (l.level >= 10) L("Top level", "已满级") else L("${Math.round(l.progress * 100)}% to Lv.${l.level + 1}", "距 Lv.${l.level + 1} 还差 ${100 - Math.round(l.progress * 100)}%"), 11f, C.muted), linLp().apply { topMargin = 4.dp })
            }, linLp(0, 64.dp, 1f))
        }
    }

    private fun rankingRow(): View = FrameLayout(act).apply {
        setPadding(14.dp, 12.dp, 14.dp, 0)
        addView(act.row {
            background = box(C.surface)
            setPadding(12.dp, 0, 6.dp, 0)
            addView(ImageView(context).apply { setImageDrawable(Ico.chart.copy(C.fg)) }, linLp(22.dp, 22.dp).apply { marginEnd = 10.dp })
            addView(context.text(L("Listening ranking", "听歌排行"), 14f, C.fg, bold = true))
            addView(context.text(L("Last week · All time", "最近一周 · 所有时间"), 12f, C.muted, lines = 1), linLp(0, WRAP, 1f).apply { marginStart = 8.dp })
            addView(ImageView(context).apply { setImageDrawable(Ico.chevron.copy(C.muted)) }, linLp(20.dp, 20.dp))
            tapShade({ act.push(RankPage(act)) })
        }, FrameLayout.LayoutParams(MATCH, 52.dp))
    }

    private fun medalsRow(medals: List<Medal>): View {
        val rv = Rv(act, vertical = false)
        val a = Items()
        rv.adapter = a
        rv.setPadding(14.dp, 0, 14.dp, 0)
        a.set(medals.map { m -> object : Item(1) {
            override fun create(parent: ViewGroup): View = act.col {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; tag = "pic" }, linLp(56.dp, 56.dp))
                addView(context.text("", 10f, C.fg, lines = 2).apply { gravity = Gravity.CENTER; tag = "name" }, linLp(MATCH, WRAP).apply { topMargin = 4.dp })
                layoutParams = ViewGroup.LayoutParams(72.dp, 92.dp)
            }
            override fun bind(v: View, pos: Int) {
                Img.load(v.findViewWithTag("pic"), m.picture?.replaceFirst("http://", "https://"), 168)
                v.findViewWithTag<android.widget.TextView>("name").text = m.name
                v.setOnClickListener { showMedal(m) }
            }
        } })
        rv.layoutParams = ViewGroup.LayoutParams(MATCH, 92.dp)
        return rv
    }

    private fun showMedal(m: Medal) {
        val body = act.col {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; Img.load(this, m.picture?.replaceFirst("http://", "https://"), 360) }, linLp(120.dp, 120.dp))
            addView(context.text(m.name, 16f, C.fg, bold = true).apply { gravity = Gravity.CENTER }, linLp(WRAP, WRAP).apply { topMargin = 10.dp })
            addView(context.text(m.condition, 13f, C.muted).apply { gravity = Gravity.CENTER }, linLp(WRAP, WRAP).apply { topMargin = 6.dp })
            if (m.time > 0) addView(context.text(L("Got ${Fmt.day(m.time)}", "${Fmt.day(m.time)} 获得"), 12f, C.faint), linLp(WRAP, WRAP).apply { topMargin = 6.dp })
        }
        Dialog(act, null, body, listOf(L("OK", "好") to null)).show()
    }
}

/** Avatar, nickname, signature and gender, saved to NetEase. */
class EditProfilePage(act: MainActivity, private val p: Profile, private val done: (Boolean) -> Unit) : Page(act) {
    override val showBars = false
    private val name = EditText(act)
    private val sign = EditText(act)
    private var gender = p.gender
    private val avatar = CoverView(act, 96)
    private var busy = false
    private var changed = false
    private var reported = false
    private val save = act.textButton(L("Save", "保存")) { save() }
    private val spin = act.spinner(18)
    private val genders = act.row {}

    override fun build(): View = act.col {
        addView(act.topBar(L("Edit profile", "编辑资料"), FrameLayout(context).apply {
            addView(save, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
            addView(spin, FrameLayout.LayoutParams(18.dp, 18.dp, Gravity.CENTER))
            spin.visibility = View.GONE
        }))
        addView(ScrollView(context).apply {
            addView(context.col {
                setPadding(16.dp, 8.dp, 16.dp, 24.dp)
                addView(FrameLayout(context).apply {
                    avatar.set(p.avatar)
                    addView(avatar, FrameLayout.LayoutParams(96.dp, 96.dp))
                    addView(FrameLayout(context).apply {
                        setBackgroundColor(C.fg)
                        addView(ImageView(context).apply { setImageDrawable(Ico.camera.copy(C.bg)) }, FrameLayout.LayoutParams(15.dp, 15.dp, Gravity.CENTER))
                    }, FrameLayout.LayoutParams(25.dp, 25.dp, Gravity.BOTTOM or Gravity.END))
                    pressable(0.95f) { if (!busy) pickAvatar() }
                }, linLp(96.dp, 96.dp).apply { gravity = Gravity.CENTER_HORIZONTAL })
                addView(context.text(L("Tap to change the avatar", "点击更换头像"), 12f, C.muted).apply { gravity = Gravity.CENTER }, linLp().apply { topMargin = 6.dp })
                addView(field(name, L("Nickname", "昵称"), p.name, 30, 1), linLp().apply { topMargin = 20.dp })
                addView(field(sign, L("Signature", "签名"), p.signature, 300, 5), linLp().apply { topMargin = 8.dp })
                addView(context.text(L("Gender", "性别"), 12f, C.muted), linLp().apply { topMargin = 8.dp })
                addView(genders, linLp(MATCH, 34.dp).apply { topMargin = 6.dp })
                fillGenders()
            })
        }, linLp(MATCH, 0, 1f))
    }

    private fun fillGenders() {
        genders.removeAllViews()
        for ((v, label) in listOf(0 to L("Secret", "保密"), 1 to L("Male", "男"), 2 to L("Female", "女"))) genders.addView(act.text(label, 13f, if (gender == v) C.bg else C.fg).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(if (gender == v) C.fg else C.surface)
            setOnClickListener { gender = v; fillGenders() }
        }, linLp(0, MATCH, 1f).apply { marginEnd = 6.dp })
    }

    private fun field(e: EditText, label: String, value: String, max: Int, lines: Int): View = act.col {
        addView(context.text(label, 12f, C.muted).apply { setPadding(0, 0, 0, 4.dp) })
        e.setText(value)
        e.textSize = 14f
        e.setTextColor(C.fg)
        e.background = box(C.surface)
        e.setPadding(12.dp, 10.dp, 12.dp, 10.dp)
        e.filters = arrayOf(android.text.InputFilter.LengthFilter(max))
        if (lines > 1) { e.minLines = 2; e.maxLines = lines; e.gravity = Gravity.TOP or Gravity.START } else e.isSingleLine = true
        addView(e, linLp())
    }

    override fun onClose() {
        if (!reported) { reported = true; done(changed) }
        super.onClose()
    }

    private fun setBusy(b: Boolean) {
        busy = b
        save.visibility = if (b) View.INVISIBLE else View.VISIBLE
        spin.visibility = if (b) View.VISIBLE else View.GONE
    }

    private fun pickAvatar() {
        act.pickImage(square = true, max = 640) { path ->
            if (path == null) return@pickImage
            setBusy(true)
            launch {
                try {
                    Api.setAvatar(path)
                    changed = true
                    avatar.img.setImageBitmap(android.graphics.BitmapFactory.decodeFile(path))
                    toast(L("Avatar changed", "头像已更换"))
                } catch (e: Exception) { toast(L("Avatar: ${e.message}", "头像：${e.message}")) }
                setBusy(false)
            }
        }
    }

    private fun save() {
        val n = name.text.toString().trim()
        if (n.isEmpty()) { toast(L("Nickname cannot be empty", "昵称不能为空")); return }
        if (n == p.name && sign.text.toString() == p.signature && gender == p.gender) { act.pop(); return }
        setBusy(true)
        launch {
            try {
                Api.updateProfile(p, n, sign.text.toString(), gender)
                changed = true
                act.pop()
            } catch (e: Exception) {
                setBusy(false)
                toast(e.message ?: L("Failed", "失败"))
            }
        }
    }
}

/** 听歌排行: the most played songs of the last week and of all time, each row backed by a bar of its score. */
class RankPage(act: MainActivity) : Page(act) {
    private var week = true
    private val data = HashMap<Boolean, List<RankEntry>>()
    private val errors = HashMap<Boolean, String>()
    private val list = Rv(act)
    private val adapter = Items()
    private val state = LoadState(act) { load(week) }

    override fun build(): View {
        list.adapter = adapter
        list.setPadding(0, 0, 0, Insets.listEnd)
        load(true); load(false)
        return act.col {
            addView(act.topBar(L("Listening ranking", "听歌排行")))
            addView(SlideTabs(act, listOf(L("Last week", "最近一周"), L("All time", "所有时间")), 0, 14f) { week = it == 0; render() }, linLp(WRAP, 40.dp).apply { marginStart = 6.dp; bottomMargin = 6.dp })
            addView(FrameLayout(context).apply {
                addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(state, FrameLayout.LayoutParams(MATCH, MATCH))
            }, linLp(MATCH, 0, 1f))
        }
    }

    private fun load(w: Boolean) {
        val uid = Account.me?.id ?: return
        val key = "rank:$uid:${if (w) "week" else "all"}"
        launch {
            DiskCache.read(key) { RankEntry.list(JSONArray(it)) }?.let { if (data[w] == null) { data[w] = it; render() } }
        }
        launch {
            try {
                val l = Api.ranking(uid, w)
                data[w] = l
                errors.remove(w)
                render()
                DiskCache.write(key) { JSONArray().apply { l.forEach { put(it.toJson()) } }.toString() }
            } catch (e: Exception) {
                if (data[w] == null) { errors[w] = e.message ?: L("Failed", "失败"); render() }
            }
        }
    }

    private fun render() {
        val l = data[week]
        val e = errors[week]
        when {
            l == null -> if (e == null) state.loading() else state.error(e)
            l.isEmpty() -> state.empty(L("Nothing played yet", "还没有听歌记录"))
            else -> state.done()
        }
        val rows = l ?: emptyList()
        adapter.set(rows.mapIndexed { i, entry -> object : Item(1) {
            override fun create(parent: ViewGroup): View = rankRow()
            override fun bind(v: View, pos: Int) = fillRank(v, entry, i, rows)
        } })
        list.scrollToPosition(0)
    }

    /**
     * The rows read as one grey block; inside each, a darker fill from the start side as long as the
     * song's score against the top one (the Flutter app's bar), under the rank, song and plays.
     */
    private fun rankRow(): View = FrameLayout(act).apply {
        layoutParams = ViewGroup.LayoutParams(MATCH, 58.dp)
        setPadding(14.dp, 0, 14.dp, 0)
        addView(FrameLayout(context).apply {
            tag = "card"
            clipToOutline = true
            addView(FillBar(context, 0, C.alpha(C.fg, 0.07f)).apply { tag = "bar" }, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(act.row {
                addView(context.text("", 15f, C.muted, bold = true).apply { gravity = Gravity.CENTER; tag = "rank" }, linLp(40.dp, WRAP))
                addView(context.col {
                    addView(context.text("", 14f, C.fg, lines = 1).apply { tag = "name" }, linLp())
                    addView(context.text("", 12f, C.muted, lines = 1).apply { tag = "artist" }, linLp().apply { topMargin = 2.dp })
                }, linLp(0, WRAP, 1f))
                addView(context.text("", 12f, C.muted).apply { tag = "plays"; gravity = Gravity.END }, linLp(WRAP, WRAP).apply { marginStart = 10.dp })
                addView(context.icon(Ico.more, 18, C.faint, 12).apply { tag = "more" })
            }, FrameLayout.LayoutParams(MATCH, MATCH))
        }, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun fillRank(v: View, e: RankEntry, i: Int, rows: List<RankEntry>) {
        val first = i == 0
        val last = i == rows.size - 1
        v.findViewWithTag<FrameLayout>("card").apply {
            background = GroupBg(C.surface, first, last)
            // the fill keeps inside the block's rounded ends
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = Look.r(view.width.toFloat(), view.height * 2f)
                    val top = if (first) 0 else -(r.toInt() + 1)
                    val bottom = if (last) view.height else view.height + r.toInt() + 1
                    outline.setRoundRect(0, top, view.width, bottom, r)
                }
            }
            invalidateOutline()
        }
        v.findViewWithTag<FillBar>("bar").value = e.score / 100f
        v.findViewWithTag<android.widget.TextView>("rank").apply { text = "${i + 1}"; setTextColor(if (i < 3) C.accent else C.muted) }
        v.findViewWithTag<android.widget.TextView>("name").text = e.song.name
        v.findViewWithTag<android.widget.TextView>("artist").text = e.song.artistText
        v.findViewWithTag<android.widget.TextView>("plays").text = if (Lang.zh) "${e.plays}次" else if (e.plays == 1) "1 play" else "${e.plays} plays"
        v.findViewWithTag<View>("more").setOnClickListener { act.songMenu(e.song) }
        // the press shade and the tap on the grey row itself, not the page margin beside it
        v.findViewWithTag<View>("card").tapShade({
            act.play(rows.map { it.song }, i, if (week) L("Listening ranking · Last week", "听歌排行 · 最近一周") else L("Listening ranking · All time", "听歌排行 · 所有时间"), "rank:${if (week) "week" else "all"}")
        })
    }
}

@Suppress("unused") private val keepRv = RecyclerView::class
@Suppress("unused") private val keepLl = LinearLayout::class
