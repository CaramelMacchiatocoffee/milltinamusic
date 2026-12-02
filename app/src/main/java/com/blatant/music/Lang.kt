package com.blatant.music

import java.util.Locale

/**
 * Settings > General > Language: "system" (the phone's), "en" or "zh". Every interface string
 * goes through [L]; what NetEase sends (song names, comments, its own block titles) is shown
 * as it comes. A change rebuilds the screens.
 */
object Lang {
    private var picked: String = MusicApp.prefs.getString("lang", null) ?: "system"

    val mode: String get() = picked

    fun set(m: String) {
        picked = m
        MusicApp.prefs.edit().apply { if (m == "system") remove("lang") else putString("lang", m) }.apply()
    }

    /** Chinese on screen: picked, or the phone's language when following the system. */
    val zh: Boolean
        get() = when (picked) {
            "zh" -> true
            "en" -> false
            else -> Locale.getDefault().language == "zh"
        }
}

/** The English or the Chinese of an interface string, by Settings > Language. */
fun L(en: String, zh: String): String = if (Lang.zh) zh else en
