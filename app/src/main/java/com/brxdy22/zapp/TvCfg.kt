package com.brxdy22.zapp

import org.json.JSONObject

/**
 * 1.5: TV settings managed from Zapp (web Settings > TVs). GET /api/device/me carries `tv_config`
 * {engine native|web, passthrough auto|off, afr vod|off|all, ok_fullscreen}; the app caches engine / pt / afr in prefs
 * (cfg_engine, cfg_pt, cfg_afr). Precedence at a native open: open.pt/afr (web) > this cache > old local prefs.
 * Pure (JVM tested).
 */
object TvCfg {
    data class Cfg(val engine: String?, val pt: String?, val afr: String?)

    private val ENGINE = setOf("native", "web")
    private val PT = setOf("auto", "off")
    private val AFR = setOf("off", "vod", "all")

    private fun pick(o: JSONObject, k: String, ok: Set<String>): String? =
        o.optString(k, "").trim().lowercase().takeIf { it in ok }

    /** A /me 200 body -> its tv_config (bad / unknown values = null field); null = no tv_config (old server, junk). */
    fun fromMe(body: String?): Cfg? {
        if (body.isNullOrBlank()) return null
        val o = try { JSONObject(body).optJSONObject("tv_config") } catch (_: Exception) { null } ?: return null
        return Cfg(pick(o, "engine", ENGINE), pick(o, "passthrough", PT), pick(o, "afr", AFR))
    }

    /**
     * Native engine wanted? 3 failures in 24 h = off until the oldest one is 24 h old (no permanent auto-off any more).
     * Else Zapp's engine when known, else the old local choice (unset = Native). [legacyAutoOff] = a pre-1.5
     * auto-off wrote np=false: that was not the user's choice, so it no longer counts.
     */
    fun nativeWanted(cfgEngine: String?, localNp: Boolean?, legacyAutoOff: Boolean, fails: String?, now: Long): Boolean {
        if (NpFails.tripped(fails, now)) return false
        return when (cfgEngine) {
            "native" -> true
            "web" -> false
            else -> NpPref.wanted(if (legacyAutoOff) null else localNp)
        }
    }
}

/** 1.5 held-Back native menu: Exit / Reload, plus "Server & pairing" only while no web page is loaded. */
object TvMenu {
    enum class Item(val label: String) { EXIT("Exit Zapp"), RELOAD("Reload"), SERVER("Server & pairing") }

    fun menuItems(webLoaded: Boolean): List<Item> =
        if (webLoaded) listOf(Item.EXIT, Item.RELOAD) else listOf(Item.EXIT, Item.RELOAD, Item.SERVER)
}
