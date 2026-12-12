package com.blatant.music

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Locale

/** Holds the one API client and the one player, which outlive the activity. */
class MusicApp : Application() {
    lateinit var ncm: Ncm
        private set
    lateinit var player: Player
        private set

    override fun onCreate() {
        super.onCreate()
        ctx = this
        prefs = getSharedPreferences("music", Context.MODE_PRIVATE)
        val cookies = getSharedPreferences("ncm", Context.MODE_PRIVATE)
        ncm = Ncm(object : Ncm.Store {
            override fun load(): String? = cookies.getString("cookies", null)
            override fun save(text: String) {
                cookies.edit().putString("cookies", text).apply()
            }
        })
        ncm.log = Ncm.Log { Log.i("music", "[ncm] $it") }
        player = Player(this, ncm)
        Img.init(this)
        DiskCache.init(this)
        Account.init()
        Dress.restore()
    }

    companion object {
        lateinit var ctx: MusicApp
        lateinit var prefs: SharedPreferences
        val main = Handler(Looper.getMainLooper())
        private val errors = CoroutineExceptionHandler { _, e -> log("crash", "coroutine: ${e.stackTraceToString().take(1500)}") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + errors)

        fun of(context: Context) = context.applicationContext as MusicApp
    }
}

val ncm: Ncm get() = MusicApp.ctx.ncm
val player: Player get() = MusicApp.ctx.player

fun log(tag: String, msg: String) {
    Log.i("music", "[$tag] $msg")
}

fun ui(block: () -> Unit) = MusicApp.main.post(block)
fun later(ms: Long, block: () -> Unit): Runnable = Runnable(block).also { MusicApp.main.postDelayed(it, ms) }
fun cancel(r: Runnable?) { if (r != null) MusicApp.main.removeCallbacks(r) }

/** Settings > Theme: "system", "light" or "dark". */
object Theme {
    val mode: String
        get() = MusicApp.prefs.getString("theme", null) ?: "system"

    fun set(m: String) {
        MusicApp.prefs.edit().apply { if (m == "system") remove("theme") else putString("theme", m) }.apply()
    }
}

/**
 * Settings > Layout direction: "system" (the phone's, Force RTL included), "ltr" or "rtl".
 * Set on the window's root view, so every page, sheet and dialog in it follows; the
 * Configuration route can't force LTR, since Force RTL wins inside it.
 */
object Direction {
    val mode: String
        get() = MusicApp.prefs.getString("dir", null) ?: "system"

    fun set(m: String) {
        MusicApp.prefs.edit().apply { if (m == "system") remove("dir") else putString("dir", m) }.apply()
    }

    fun apply(a: android.app.Activity) {
        a.window.decorView.layoutDirection = when (mode) {
            "ltr" -> android.view.View.LAYOUT_DIRECTION_LTR
            "rtl" -> android.view.View.LAYOUT_DIRECTION_RTL
            else -> a.resources.configuration.layoutDirection
        }
    }
}

val systemDark: Boolean
    get() = (MusicApp.ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

val isDark: Boolean
    get() = when (Theme.mode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }

/** Pure white or pure black, NetEase's red kept for a few marks (as the Flutter app's Palette). */
object C {
    val bg get() = if (isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    val surface get() = if (isDark) 0xFF161616.toInt() else 0xFFF2F2F2.toInt()
    /** The floating bars (tabs, song bar): white with a shadow, like millpin's tab bar. */
    val raised get() = if (isDark) 0xFF1E1E1E.toInt() else 0xFFFFFFFF.toInt()
    val fg get() = if (isDark) 0xFFEDEDED.toInt() else 0xFF1F1F1F.toInt()
    val muted get() = if (isDark) 0xFF9A9A9A.toInt() else 0xFF6E6E6E.toInt()
    val faint get() = if (isDark) 0xFF5E5E5E.toInt() else 0xFFA8A8A8.toInt()
    val line get() = if (isDark) 0xFF242424.toInt() else 0xFFE6E6E6.toInt()
    const val accent = 0xFFD43C33.toInt()
    const val white = 0xFFFFFFFF.toInt()
    const val black = 0xFF000000.toInt()
    const val link = 0xFF507DAF.toInt()

    /** Background of a song NetEase will not play (no copyright, taken down). */
    const val unavailable = 0xFF7F1D1D.toInt()

    fun alpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
}

object Fmt {
    /** 1234 -> 1234, 23456 -> 23.5K, 1234567 -> 1.2M in English; 2.3万, 1.2亿 in Chinese (as the official app). */
    fun count(n: Long): String = when {
        n < 10_000 -> "$n"
        Lang.zh -> if (n < 100_000_000) String.format(Locale.US, "%.1f万", n / 10_000.0).replace(".0万", "万")
            else String.format(Locale.US, "%.1f亿", n / 100_000_000.0).replace(".0亿", "亿")
        n < 1_000_000 -> String.format(Locale.US, if (n < 100_000) "%.1fK" else "%.0fK", n / 1_000.0)
        n < 1_000_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
        else -> String.format(Locale.US, "%.1fB", n / 1_000_000_000.0)
    }

    fun count(n: Int) = count(n.toLong())

    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    fun day(ms: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return String.format(Locale.US, "%d-%02d-%02d", c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    /** Message times: 14:05 today, 11-28 this year, else the date. */
    fun time(ms: Long): String {
        if (ms <= 0) return ""
        val now = java.util.Calendar.getInstance()
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return when {
            now.get(java.util.Calendar.YEAR) != c.get(java.util.Calendar.YEAR) -> day(ms)
            now.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR) ->
                String.format(Locale.US, "%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE))
            else -> String.format(Locale.US, "%02d-%02d", c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH))
        }
    }
}

/** A cover at [px] square pixels; NetEase resizes on its side. */
fun sized(url: String?, px: Int): String? = url?.takeIf { it.isNotEmpty() }?.let { "${it.replaceFirst("http://", "https://")}?param=${px}y$px" }
