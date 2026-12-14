package com.brxdy22.zapp

import com.brxdy22.zapp.NpCore.Cmd
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0.9.4: picture shape (bug 2): mode ids = web aspect.js MODES, bridge parse, surface size per mode. */
class NpAspectTest {
    private fun sz(m: String, bw: Int, bh: Int, vw: Int, vh: Int, par: Float = 1f) = NpAspect.size(m, bw, bh, vw, vh, par)

    @Test fun modeIdsMatchWeb() {
        assertEquals(listOf("fit", "fill", "stretch", "zoom", "169", "43"), NpAspect.MODES)
        for (m in NpAspect.MODES) assertEquals(m, NpAspect.mode(m))
        assertEquals("169", NpAspect.mode(169)); assertEquals("43", NpAspect.mode(43))
        assertNull(NpAspect.mode("FIT")); assertNull(NpAspect.mode("16:9")); assertNull(NpAspect.mode(null))
        assertNull(NpAspect.mode(169.0)); assertNull(NpAspect.mode(""))
    }

    @Test fun parseCommand() {
        assertEquals(Cmd.Aspect("zoom"), NpCore.parse("""{"cmd":"aspect","m":"zoom"}"""))
        assertEquals(Cmd.Aspect("43"), NpCore.parse("""{"cmd":"aspect","m":"43"}"""))
        assertEquals(Cmd.Bad("aspect"), NpCore.parse("""{"cmd":"aspect","m":"huge"}"""))
        assertEquals(Cmd.Bad("aspect"), NpCore.parse("""{"cmd":"aspect"}"""))
    }

    @Test fun parseOpen() {
        val o = """{"cmd":"open","path":"/api/vod/movies/1/play","kind":"movie","id":3"""
        assertEquals("fill", (NpCore.parse("$o,\"aspect\":\"fill\"}") as Cmd.Open).aspect)
        assertEquals("fit", (NpCore.parse("$o}") as Cmd.Open).aspect)
        assertEquals("fit", (NpCore.parse("$o,\"aspect\":null}") as Cmd.Open).aspect)
        assertEquals("fit", (NpCore.parse("$o,\"aspect\":\"nope\"}") as Cmd.Open).aspect)
        val l = """{"cmd":"open","path":"/api/live/5/stream.m3u8","kind":"live","id":4,"aspect":"169"}"""
        assertEquals("169", (NpCore.parse(l) as Cmd.Open).aspect)
    }

    @Test fun fitKeepsTrueRatio() {
        assertArrayEquals(intArrayOf(1920, 1080), sz("fit", 1920, 1080, 1920, 1080))
        assertArrayEquals(intArrayOf(1440, 1080), sz("fit", 1920, 1080, 640, 480))        // 4:3 pillarbox
        assertArrayEquals(intArrayOf(1920, 800), sz("fit", 1920, 1080, 1920, 800))        // 2.4:1 letterbox
        // anamorphic DVD 720x480 PAR 32/27 = 16:9 -> full box, not 1.5:1
        assertArrayEquals(intArrayOf(1920, 1080), sz("fit", 1920, 1080, 720, 480, 32f / 27f))
        assertArrayEquals(intArrayOf(1620, 1080), sz("fit", 1920, 1080, 720, 480, 1f))     // same, square pixels
        assertArrayEquals(intArrayOf(1440, 1080), sz("fit", 1920, 1080, 720, 576, 16f / 15f)) // PAL 4:3
    }

    @Test fun fillCoversBox() {
        assertArrayEquals(intArrayOf(1920, 1440), sz("fill", 1920, 1080, 640, 480))
        assertArrayEquals(intArrayOf(2592, 1080), sz("fill", 1920, 1080, 1920, 800))
        assertArrayEquals(intArrayOf(1920, 1080), sz("fill", 1920, 1080, 1280, 720))
    }

    @Test fun stretchIsBox() {
        assertArrayEquals(intArrayOf(1920, 1080), sz("stretch", 1920, 1080, 640, 480))
        assertArrayEquals(intArrayOf(1920, 1080), sz("stretch", 1920, 1080, 0, 0))
    }

    @Test fun zoomIsFitTimes12() {
        assertArrayEquals(intArrayOf(2304, 1296), sz("zoom", 1920, 1080, 1920, 1080))
        assertArrayEquals(intArrayOf(1728, 1296), sz("zoom", 1920, 1080, 640, 480))
    }

    @Test fun forcedIgnoresVideo() {
        assertArrayEquals(intArrayOf(1920, 1080), sz("169", 1920, 1080, 640, 480))
        assertArrayEquals(intArrayOf(1440, 1080), sz("43", 1920, 1080, 1920, 1080))
        assertArrayEquals(intArrayOf(1440, 1080), sz("43", 1920, 1080, 0, 0))
        assertArrayEquals(intArrayOf(960, 540), sz("169", 960, 720, 1, 1))                // tall box
    }

    @Test fun unknownVideoOrBox() {
        assertArrayEquals(intArrayOf(1920, 1080), sz("fit", 1920, 1080, 0, 0))
        assertArrayEquals(intArrayOf(1920, 1080), sz("zoom", 1920, 1080, 1920, 0))
        assertArrayEquals(intArrayOf(0, 0), sz("fit", 0, 0, 1920, 1080))
        assertArrayEquals(intArrayOf(1920, 1080), sz("fit", 1920, 1080, 1920, 1080, Float.NaN)) // bad PAR -> 1
        assertArrayEquals(intArrayOf(1920, 1080), sz("fit", 1920, 1080, 1920, 1081))        // near box -> box
    }

    @Test fun statsAudioField() {
        assertEquals("""{"ev":"stats","id":7,"n":0,"ms":0,"ff":-1,"cls":"lo"}""", NpEv.stats(7, 0, 0, -1, "lo", ""))
        val j = JSONObject(NpEv.stats(7, 1, 5, 9, "hi", """{"under":2,"sink":0,"codec":1}"""))
        assertEquals(2, j.getJSONObject("au").getInt("under")); assertEquals(1, j.getJSONObject("au").getInt("codec"))
    }
}
