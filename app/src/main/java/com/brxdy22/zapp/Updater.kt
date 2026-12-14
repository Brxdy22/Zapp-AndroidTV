package com.brxdy22.zapp

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Opt-in "update available" notice (Settings, default OFF). When on: at most one GitHub "latest release" call
 * per day, on app start (no polling). Notice only, never downloads or installs. Offline / no repo = silent.
 */
object Updater {
    private const val TAG = "ZappUpdate"
    private const val EVERY = 24 * 3600_000L
    const val PREF_ON = "upd_on"
    private const val PREF_AT = "upd_at"

    fun enabled(ctx: Context) = prefs(ctx).getBoolean(PREF_ON, false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(PREF_ON, on).remove(PREF_AT).apply()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("zapp", Context.MODE_PRIVATE)

    /** Blocking (run off the main thread). The newer versionName, or null (off, checked today, none, offline). */
    fun check(ctx: Context, force: Boolean = false): String? {
        if (!enabled(ctx)) return null
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        if (!force && now - p.getLong(PREF_AT, 0L) < EVERY) return null
        p.edit().putLong(PREF_AT, now).apply()
        return try {
            val c = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", Nav.appHeader(BuildConfig.VERSION_NAME))
                if (c.responseCode != 200) { Log.i(TAG, "latest release: HTTP ${c.responseCode}"); return null }
                val tag = JSONObject(c.inputStream.bufferedReader().readText()).optString("tag_name")
                if (Nav.newer(tag, BuildConfig.VERSION_NAME)) Nav.ver(tag)!!.joinToString(".") else null
            } finally { c.disconnect() }
        } catch (e: Exception) {
            Log.i(TAG, "update check skipped: ${e.javaClass.simpleName}"); null
        }
    }
}
