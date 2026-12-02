package com.blatant.music

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView

/**
 * NetEase's own sign-in page in a WebView (phone number, password or SMS code, with its
 * own slider check). Once music.163.com holds a MUSIC_U cookie, the cookies go back.
 * "Desktop" switches to the desktop site, whose sign-in box has more ways in.
 */
class LoginActivity : Activity() {
    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var done = false
    private var phoneAgent = ""

    private val poll = object : Runnable {
        override fun run() {
            if (!check()) handler.postDelayed(this, 700)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Direction.apply(this)
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val bg = if (dark) Color.BLACK else Color.WHITE
        val fg = if (dark) Color.WHITE else Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(bg)
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun label(text: String, size: Float, click: (() -> Unit)?) = TextView(this).apply {
            this.text = text
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            if (click != null) setOnClickListener { click() }
        }
        bar.addView(label(L("Log in to NetEase", "登录网易云音乐"), 15f, null), LinearLayout.LayoutParams(0, dp(44), 1f))
        bar.addView(label(L("Desktop", "电脑版"), 14f) { desktop() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        bar.addView(label(L("Close", "关闭"), 14f) { finish() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))

        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            phoneAgent = userAgentString.replace("; wv", "")
            userAgentString = phoneAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView, url: String) {
                check()
            }
        }
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        if (!check()) {
            web.loadUrl("https://music.163.com/m/login")
            handler.postDelayed(poll, 700)
        }
    }

    private fun desktop() {
        web.settings.userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        web.loadUrl("https://music.163.com/#/my/")
    }

    private fun check(): Boolean {
        if (done) return true
        val cookies = CookieManager.getInstance().getCookie("https://music.163.com") ?: return false
        if (!Regex("(^|;\\s*)MUSIC_U=[^;]{20,}").containsMatchIn(cookies)) return false
        done = true
        CookieManager.getInstance().flush()
        setResult(RESULT_OK, Intent().putExtra(COOKIES, cookies))
        finish()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        web.destroy()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val COOKIES = "cookies"
    }
}
