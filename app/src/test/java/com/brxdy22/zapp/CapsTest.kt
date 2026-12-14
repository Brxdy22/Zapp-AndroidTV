package com.brxdy22.zapp

import com.brxdy22.zapp.Caps.Codec
import com.brxdy22.zapp.Caps.Facts
import com.brxdy22.zapp.Caps.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Caps payload, fake device facts. */
class CapsTest {
    private val onn = Facts(
        codecs = listOf(
            Codec("video/avc", true), Codec("video/hevc", true, setOf(1, 2, 0x1000)),
            Codec("video/av01", true, setOf(1, 2)), Codec("video/x-vnd.on2.vp9", true, setOf(1, 4)),
            Codec("video/mpeg2", true), Codec("video/dolby-vision", true, setOf(1 shl 5, 1 shl 8)),
            Codec("video/dolby-vision", true, setOf(1 shl 10)),
            Codec("audio/mp4a-latm", false), Codec("audio/ac3", true), Codec("audio/eac3", true),
            Codec("audio/eac3-joc", true), Codec("audio/ac4", true), Codec("audio/vnd.dts", true),
            Codec("audio/vnd.dts.hd", true), Codec("audio/opus", false), Codec("audio/flac", false), Codec("audio/mpeg", false),
        ),
        encodings = setOf(2, 5, 6, 18, 13), hdr = setOf(2, 3, 4),
        modes = listOf(Mode(1920, 1080, 60f), Mode(3840, 2160, 59.94006f), Mode(3840, 2160, 23.976f), Mode(3840, 2160, 23.976025f)),
        cur = Mode(3840, 2160, 60f), sdk = 34, ramMb = 1880, ua = "Mozilla/5.0 (Linux; Android 14) Chrome/158.0.8127.46 Safari/537.36",
        nits = 1000, ch = 8,
    )

    @Test fun compactOnn() = assertEquals(
        "v:h264,hevc,hevc10,av1,av110,vp9,vp910,mpeg2,dv5,dv8,dv10;a:aac,ac3,eac3,eac3joc,ac4,dts,dtshd,opus,flac,mp3;" +
            "p:ac3,eac3,eac3joc;h:hdr10,hlg,hdr10p;c:mkv,mp4,ts,webm",
        Caps.compact(onn))

    @Test fun softwareVideoDoesNotCount() {
        // Sony: AV1 only as software c2.android.av1 -> no av1 token
        val f = Facts(codecs = listOf(Codec("video/hevc", true), Codec("video/av01", false, setOf(2))))
        assertEquals("v:hevc;a:;p:;h:;c:mkv,mp4,ts,webm", Caps.compact(f))
        assertTrue(Caps.swName("c2.android.av1.decoder"))
        assertTrue(Caps.swName("OMX.google.h264.decoder"))
        assertFalse(Caps.swName("OMX.amlogic.hevc.decoder.awesome2"))
        assertFalse(Caps.swName("c2.mtk.hevc.decoder"))
    }

    @Test fun emptyDeviceKeepsAllSections() {
        assertEquals("v:;a:;p:;h:;c:mkv,mp4,ts,webm", Caps.compact(Facts()))
        assertEquals(setOf("v", "a", "p", "h", "c"), Caps.parse(Caps.EMPTY_CAP)!!.keys)
    }

    @Test fun parseRoundTrip() {
        val p = Caps.parse(Caps.compact(onn))!!
        assertTrue("dv5" in p["v"]!!)
        assertTrue("hevc10" in p["v"]!!)
        assertEquals(setOf("ac3", "eac3", "eac3joc"), p["p"])
        assertEquals(setOf("hdr10", "hlg", "hdr10p"), p["h"])
    }

    @Test fun parseIsLenient() {
        val p = Caps.parse("V:H264,,zz;q:x;h:dv")!!
        assertEquals(setOf("h264", "zz"), p["v"])     // unknown tokens kept by the parser, ignored by users
        assertEquals(setOf("dv"), p["h"])
        assertEquals(emptySet<String>(), p["p"])     // missing section = empty
    }

    @Test fun parseRejectsMalformed() {
        assertNull(Caps.parse(null))
        assertNull(Caps.parse("v:h264;bad"))
        assertNull(Caps.parse("v:h 264"))
        assertNull(Caps.parse("v:" + "a".repeat(Caps.MAX_CAP)))
    }

    @Test fun jsonShape() {
        val j = Caps.json(onn)
        assertTrue(j.startsWith("{\"v\":1,\"cap\":\"v:h264,"))
        assertTrue(j.contains("\"sdk\":34,\"fire\":false,\"ram\":1880,\"lowram\":false,\"wv\":\"158.0.8127.46\""))
        assertTrue(j.contains("\"modes\":[\"3840x2160@23.976\",\"3840x2160@59.94\",\"1920x1080@60\"]"))
        assertTrue(j.endsWith("\"cur\":\"3840x2160@60\",\"nits\":1000,\"ch\":8}"))
        assertTrue(j.length < 1024)
    }

    @Test fun jsonEscapesAndDefaults() {
        val j = Caps.json(Facts(ua = null))
        assertTrue(j.contains("\"wv\":\"\""))
        assertTrue(j.contains("\"modes\":[]"))
        assertTrue(j.contains("\"cur\":\"\""))
        assertEquals("118.0.5993.0", Caps.webView("Mozilla/5.0 (Linux; Android 7.1.2; AFTMM) Chrome/118.0.5993.0 Safari"))
    }

    @Test fun hzFormat() {
        assertEquals("23.976", Caps.hz(23.976025f))
        assertEquals("59.94", Caps.hz(59.94006f))
        assertEquals("60", Caps.hz(60f))
        assertEquals("25", Caps.hz(25.000002f))
    }

    @Test fun cacheComputesOnceAndFallsBack() {
        var n = 0
        val c = CapsCache { n++; "x" }
        assertEquals("x", c.get()); assertEquals("x", c.get()); assertEquals(1, n)
        assertEquals(Caps.FALLBACK, CapsCache { throw IllegalStateException() }.get())
    }
}
