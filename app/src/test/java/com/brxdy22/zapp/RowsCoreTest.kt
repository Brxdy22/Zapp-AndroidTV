package com.brxdy22.zapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/** Launcher rows v2 (0.9.5): row ids, row diff, boundary wake math, card text, https hostname base. */
class RowsCoreTest {
    private val utc = TimeZone.getTimeZone("UTC")

    @Test fun rowIdSafe() {
        val a = RowsCore.rowId("g:Sports & More")!!
        assertTrue(Regex("^r[0-9a-f]{16}$").matches(a))
        assertEquals(a, RowsCore.rowId("g:Sports & More"))
        assertNotEquals(a, RowsCore.rowId("g:News"))
        assertNotEquals(RowsCore.FAV, RowsCore.rowId("fav"))
        assertNull(RowsCore.rowId("")); assertNull(RowsCore.rowId(null)); assertNull(RowsCore.rowId("  "))
    }

    @Test fun diff() {
        val d = RowsCore.rowDiff(setOf("a", "b", "c"), listOf("c", "d", "a", "d"))
        assertEquals(listOf("d"), d.add)
        assertEquals(listOf("b"), d.remove)
        assertEquals(listOf("c", "a"), d.keep)
        val none = RowsCore.rowDiff(setOf("a", "b"), emptyList())      // old server / no rows: all extra rows go
        assertEquals(listOf("a", "b"), none.remove.sorted()); assertTrue(none.add.isEmpty())
        val fresh = RowsCore.rowDiff(emptySet(), listOf("x", "y"))
        assertEquals(listOf("x", "y"), fresh.add); assertTrue(fresh.remove.isEmpty() && fresh.keep.isEmpty())
    }

    @Test fun wake() {
        val now = 1_000_000L
        assertNull(RowsCore.wakeDelay(0, now))                          // no wake (old server)
        assertNull(RowsCore.wakeDelay(now - 10, now))                    // past
        assertNull(RowsCore.wakeDelay(now, now))
        assertEquals(300L, RowsCore.wakeDelay(now + 60, now))            // floor 5 min
        assertEquals(300L, RowsCore.wakeDelay(now + 270, now))
        assertEquals(630L, RowsCore.wakeDelay(now + 600, now))           // boundary + 30 s
        assertEquals(899L, RowsCore.wakeDelay(now + 869, now))
        assertNull(RowsCore.wakeDelay(now + 870, now))                   // periodic (15 min) comes first
        assertNull(RowsCore.wakeDelay(now + 7200, now))
    }

    @Test fun text() {
        val e = 1_700_000_000L - 1_700_000_000L % 86400 + 21 * 3600 + 30 * 60 // 21:30 UTC
        assertEquals("News · until 21:30", RowsCore.cardText(null, "News", e, null, "5", true, utc, Locale.US))
        assertEquals("News · until 9:30 PM · Next: Weather", RowsCore.cardText(null, "News", e, "Weather", null, false, utc, Locale.US))
        assertEquals("Custom", RowsCore.cardText("Custom", "News", e, "Weather", "5", true, utc, Locale.US))
        val long = "x".repeat(80)
        assertEquals("$long · until 21:30", RowsCore.cardText(null, long, e, "Weather report", null, true, utc, Locale.US))
        assertEquals("Next: Weather", RowsCore.cardText(null, null, 0, "Weather", "5", true, utc, Locale.US))
        assertEquals("News", RowsCore.cardText(null, "News", 0, null, null, true, utc, Locale.US))
        assertEquals("Channel 5", RowsCore.cardText(null, "", 0, "", "5", true, utc, Locale.US))      // old server
        assertNull(RowsCore.cardText(null, null, 0, null, null, true, utc, Locale.US))
    }

    @Test fun uri() {
        assertEquals("zapp://live/7/full", RowsCore.liveUri(7, true))
        assertEquals("zapp://live/7", RowsCore.liveUri(7, false))
        assertEquals("#/live/7/full", routeOf(RowsCore.liveUri(7, true)))
        assertEquals("#/live/7", routeOf(RowsCore.liveUri(7, false)))
    }

    @Test fun rowsBase() {
        assertEquals("https://zapp.example.com", Nav.rowsBase("https://Zapp.Example.com/"))
        assertEquals("https://zapp.example.com:8443", Nav.rowsBase("https://zapp.example.com:8443"))
        assertEquals("https://zapp", Nav.rowsBase("https://zapp"))
        for (u in listOf(null, "", "http://zapp.example.com", "zapp.example.com", "https://192.168.1.10",
                "https://192.168.1.10:9393", "https://10.1", "https://127.0.0.1", "https://[::1]", "https://[fe80::1]:443",
                "https://localhost", "https://localhost:9393", "https://tv.localhost", "https://0x7f000001",
                "https://1.2.3.4.", "http://192.168.1.10:9393", "ftp://zapp.example.com")) assertNull(u, Nav.rowsBase(u))
    }
}
