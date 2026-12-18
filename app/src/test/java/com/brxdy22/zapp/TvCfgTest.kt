package com.brxdy22.zapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5: tv_config from /me, engine choice with the expiring auto-off, slim held-Back menu, slim settings. */
class TvCfgTest {
    private val now = 1_800_000_000_000L
    private val h = 3600_000L

    @Test fun fromMeFull() {
        val c = TvCfg.fromMe("""{"device":{"id":3},"tv_config":{"engine":"web","passthrough":"off","afr":"all","ok_fullscreen":true}}""")!!
        assertEquals(TvCfg.Cfg("web", "off", "all"), c)
        assertEquals(TvCfg.Cfg("native", "auto", "vod"),
            TvCfg.fromMe("""{"tv_config":{"engine":"native","passthrough":"auto","afr":"vod"}}"""))
    }

    @Test fun fromMeBadParts() {
        // unknown values drop to null (local fallback for that field), case / spaces tolerated
        assertEquals(TvCfg.Cfg(null, "off", null), TvCfg.fromMe("""{"tv_config":{"engine":"vlc","passthrough":" OFF ","afr":7}}"""))
        assertEquals(TvCfg.Cfg(null, null, null), TvCfg.fromMe("""{"tv_config":{}}"""))
    }

    @Test fun fromMeNone() {
        assertNull(TvCfg.fromMe(null))
        assertNull(TvCfg.fromMe(""))
        assertNull(TvCfg.fromMe("not json"))
        assertNull(TvCfg.fromMe("""{"device":{"id":3}}"""))          // old server: no tv_config
        assertNull(TvCfg.fromMe("""{"tv_config":"native"}"""))
    }

    @Test fun engineFromZappWins() {
        assertFalse(TvCfg.nativeWanted("web", true, false, null, now))
        assertTrue(TvCfg.nativeWanted("native", false, false, null, now))
    }

    @Test fun engineLocalFallback() {
        assertTrue(TvCfg.nativeWanted(null, null, false, null, now))     // never chosen = Native
        assertFalse(TvCfg.nativeWanted(null, false, false, null, now))   // user chose Web
        assertTrue(TvCfg.nativeWanted(null, true, false, null, now))
        assertTrue(TvCfg.nativeWanted(null, false, true, null, now))     // pre-1.5 permanent auto-off no longer sticks
    }

    @Test fun autoOffExpiresAfter24h() {
        val fails = listOf(now - 3 * h, now - 2 * h, now - h).joinToString(",")
        assertFalse(TvCfg.nativeWanted("native", true, false, fails, now))
        assertFalse(TvCfg.nativeWanted(null, null, false, fails, now))
        // the oldest failure ages out after 24 h: native again
        assertTrue(TvCfg.nativeWanted("native", true, false, fails, now - 3 * h + 24 * h))
        assertTrue(TvCfg.nativeWanted(null, null, false, fails, now + 24 * h))
        // two failures never trip
        assertTrue(TvCfg.nativeWanted(null, null, false, listOf(now - h, now).joinToString(","), now))
    }

    @Test fun menuItems() {
        assertEquals(listOf(TvMenu.Item.EXIT, TvMenu.Item.RELOAD), TvMenu.menuItems(true))
        assertEquals(listOf(TvMenu.Item.EXIT, TvMenu.Item.RELOAD, TvMenu.Item.SERVER), TvMenu.menuItems(false))
        assertEquals(listOf("Exit Zapp", "Reload", "Server & pairing"), TvMenu.menuItems(false).map { it.label })
    }

    @Test fun slimSettingsSource() {
        val ma = File("src/main/java/com/brxdy22/zapp/MainActivity.kt").readText()
        for (gone in listOf("RadioGroup", "Audio passthrough (native player)", "Frame-rate match (native player)",
                "TV app settings", "putBoolean(\"np_auto_off\", true)", "cleanupLegacy"))
            assertFalse(gone, ma.contains(gone))
        for (has in listOf("Unpair this TV", "managed from Zapp", "Api.forget", "TvMenu.menuItems", "cfg_engine", "warm()"))
            assertTrue(has, ma.contains(has))
        assertTrue(File("src/main/java/com/brxdy22/zapp/Api.kt").readText().contains("\"DELETE\", \"\$base/api/device/me\""))
    }
}
