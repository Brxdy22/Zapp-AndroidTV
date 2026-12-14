package com.brxdy22.zapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.4: bounded audio log (bug 3). */
class NpAudioLogTest {
    @Test fun ringIsBoundedOldestFirst() {
        val l = NpAudioLog(4)
        l.open(1, 1000)
        for (i in 1..6) l.underrun(1000L + i, i * 10L, 50, 30)
        val a = l.toJson().getJSONArray("log")
        assertEquals(4, a.length())
        assertEquals(30L, a.getJSONObject(0).getLong("pos"))
        assertEquals(60L, a.getJSONObject(3).getLong("pos"))
        assertEquals(6, l.underruns)
    }

    @Test fun countersPerPlayStatsOnlyOnTrouble() {
        val l = NpAudioLog()
        l.open(1, 0)
        l.trackInit(10, 0, "pass:eac3", 48000, 252, 24000, false, false)
        l.format(5, 0, "audio/eac3", "ec-3", 6, 48000)
        assertEquals("", l.statsJson())
        l.sinkError(20, 500, java.io.IOException("http://secret.example/x?token=abc"), -6)
        assertEquals("""{"under":0,"sink":1,"codec":0}""", l.statsJson())
        l.open(2, 100)
        assertEquals("", l.statsJson())
        assertEquals(5, l.toJson().getJSONArray("log").length()) // entries kept across plays
    }

    @Test fun noUrlsOrMessages() {
        val l = NpAudioLog()
        l.open(1, 0)
        l.codecError(1, 2, IllegalStateException("https://host/api/vod/1?token=xyz"), null)
        l.format(1, 2, "audio/eac3 http://x", "ec-3?a=b&c", 2, 48000)
        val s = l.toJson().toString()
        assertFalse(s.contains("token")); assertFalse(s.contains("http")); assertFalse(s.contains("host"))
        assertTrue(s.contains("IllegalStateException"))
    }
}
