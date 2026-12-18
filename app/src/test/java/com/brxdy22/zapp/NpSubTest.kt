package com.brxdy22.zapp

import com.brxdy22.zapp.NpCore.Cmd
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** 1.5 (npVer 10): open.sub parse + subtitle size / style, open.pt / open.afr parse + precedence, stats.zap. */
class NpSubTest {
    private fun open(extra: String) = NpCore.parse("""{"cmd":"open","path":"/api/live/5/index.m3u8","kind":"live"$extra}""") as Cmd.Open

    @Test fun subParse() {
        assertEquals(NpSub.Sub("xl", false), open(""","sub":{"size":"xl","bg":false}""").sub)
        assertEquals(NpSub.Sub("s", true), open(""","sub":{"size":"s","bg":true}""").sub)
        assertNull(open("").sub) // missing = today's look
        assertNull(open(""","sub":null""").sub)
        assertNull(open(""","sub":"l"""").sub)
        assertNull(open(""","sub":[1]""").sub)
        // bad fields fall back per field, never a refused open
        assertEquals(NpSub.Sub("m", true), open(""","sub":{}""").sub)
        assertEquals(NpSub.Sub("m", false), open(""","sub":{"size":"huge","bg":false}""").sub)
        assertEquals(NpSub.Sub("l", true), open(""","sub":{"size":"l","bg":"no"}""").sub)
        assertEquals(NpSub.Sub("m", true), open(""","sub":{"size":2,"bg":0}""").sub)
    }

    @Test fun subFraction() {
        val d = 0.0533f
        assertEquals(0.8f * d, NpSub.fraction("s"), 1e-6f)
        assertEquals(d, NpSub.fraction("m"), 1e-6f)
        assertEquals(1.25f * d, NpSub.fraction("l"), 1e-6f)
        assertEquals(1.5f * d, NpSub.fraction("xl"), 1e-6f)
        assertEquals(d, NpSub.fraction(null), 1e-6f)
        assertEquals(d, NpSub.fraction("XL"), 1e-6f)
        assertEquals(androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION, NpSub.BASE, 0f)
    }

    @Test fun subStyle() {
        val box = NpSub.style(true)
        assertEquals(0xFFFFFFFF.toInt(), box.fg); assertEquals(0x99000000.toInt(), box.bg); assertEquals(0, box.window)
        assertEquals(androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE, box.edge)
        assertSame(box, NpSub.style(null)) // missing = today's look
        val out = NpSub.style(false)
        assertEquals(0xFFFFFFFF.toInt(), out.fg); assertEquals(0, out.bg); assertEquals(0, out.window)
        assertEquals(androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, out.edge); assertEquals(0xFF000000.toInt(), out.edgeColor)
    }

    @Test fun ptAfrParse() {
        val a = open(""","pt":"off","afr":"all"""")
        assertEquals("off", a.pt); assertEquals("all", a.afr)
        val b = open(""","pt":"auto","afr":"off"""")
        assertEquals("auto", b.pt); assertEquals("off", b.afr)
        val c = open("")
        assertNull(c.pt); assertNull(c.afr)
        val d = open(""","pt":"OFF","afr":1""")
        assertNull(d.pt); assertNull(d.afr)
        val e = open(""","pt":null,"afr":"vod"""")
        assertNull(e.pt); assertEquals("vod", e.afr)
    }

    @Test fun ptPrecedence() {
        // open wins
        assertEquals(true, NpCore.ptOffFor("off", "auto", false))
        assertEquals(false, NpCore.ptOffFor("auto", "off", true))
        // then server config
        assertEquals(true, NpCore.ptOffFor(null, "off", false))
        assertEquals(false, NpCore.ptOffFor(null, "auto", true))
        assertEquals(true, NpCore.ptOffFor("bad", "off", false))
        // then local
        assertEquals(true, NpCore.ptOffFor(null, null, true))
        assertEquals(false, NpCore.ptOffFor(null, "junk", false))
    }

    @Test fun afrPrecedence() {
        assertEquals("all", NpCore.afrFor("all", "off", "vod"))
        assertEquals("off", NpCore.afrFor(null, "off", "all"))
        assertEquals("all", NpCore.afrFor("x", null, "all"))
        assertEquals("vod", NpCore.afrFor(null, null, null)) // local default as before
        assertEquals("vod", NpCore.afrFor(null, "", "junk"))
    }

    @Test fun statsZapLive() {
        val z = NpZap()
        z.open(1_000, true); z.playlist(1_120); z.segment(1_300); z.ready(1_500); z.frame(1_600)
        assertEquals("""{"keep":true,"pl":120,"seg":300,"vinit":-1,"ready":500}""", z.statsJson())
        val s = NpEv.stats(4, 0, 0, 600, "hi", "", z.statsJson(), true)
        assertEquals("""{"ev":"stats","id":4,"n":0,"ms":0,"ff":600,"cls":"hi","live":true,"zap":{"keep":true,"pl":120,"seg":300,"vinit":-1,"ready":500}}""", s)
        val j = JSONObject(NpEv.stats(4, 1, 20, 600, "lo", """{"under":1,"sink":0,"codec":0}""", z.statsJson(), false))
        assertEquals(false, j.getBoolean("live")); assertEquals(300, j.getJSONObject("zap").getInt("seg"))
        assertEquals(1, j.getJSONObject("au").getInt("under"))
        // old callers: unchanged
        assertEquals("""{"ev":"stats","id":7,"n":0,"ms":0,"ff":-1,"cls":"lo"}""", NpEv.stats(7, 0, 0, -1, "lo"))
    }
}
