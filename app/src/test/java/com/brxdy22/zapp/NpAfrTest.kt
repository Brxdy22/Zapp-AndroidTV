package com.brxdy22.zapp

import com.brxdy22.zapp.NpAfr.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.8.4 frame-rate match chooser. Mode lists = the real TVs. */
class NpAfrTest {
    private val rates = listOf(23.976025f, 24f, 25f, 29.97003f, 30f, 50f, 59.94006f, 60f)
    // onn 4K Plus: 19 modes (2160p + 1080p x 8 rates, 720p 50/59.94/60)
    private val onn = rates.mapIndexed { i, r -> Mode(1 + i, 3840, 2160, r) } +
        rates.mapIndexed { i, r -> Mode(11 + i, 1920, 1080, r) } +
        listOf(50f, 59.94006f, 60f).mapIndexed { i, r -> Mode(21 + i, 1280, 720, r) }
    private val sony = listOf(Mode(1, 1920, 1080, 60f))
    private val fire = listOf(Mode(1, 1920, 1080, 60f), Mode(2, 1920, 1080, 59.94006f))
    private val fpsList = listOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)

    private fun st(fps: Float?, cur: Mode, modes: List<Mode>) = NpAfr.state(NpAfr.choose(fps, cur, modes))

    @Test fun onnAt2160p60() {
        val cur = onn.first { it.w == 3840 && it.hz == 60f }
        assertEquals(19, onn.size)
        val want = listOf("switched:23.976", "switched:24", "switched:25", "switched:29.97", "keep:60", "switched:50",
            "switched:59.94", "keep:60")
        assertEquals(want, fpsList.map { st(it, cur, onn) })
        // the picked mode is always 2160p (never a resolution change)
        for (f in fpsList) NpAfr.choose(f, cur, onn).mode?.let { assertEquals(3840, it.w); assertEquals(2160, it.h) }
        assertEquals(1, NpAfr.choose(23.976f, cur, onn).mode!!.id)
    }

    @Test fun onnAt1080pAndCurrentFits() {
        val cur = onn.first { it.w == 1920 && it.hz == 59.94006f }
        assertEquals("keep:59.94", st(29.97f, cur, onn))  // 2 x 29.97 = current: no blank
        assertEquals("keep:59.94", st(59.94f, cur, onn))
        assertEquals("switched:24", st(24f, cur, onn))
        assertEquals(1920, NpAfr.choose(24f, cur, onn).mode!!.w)
        val m24 = onn.first { it.w == 3840 && it.hz == 24f }
        assertEquals("keep:24", st(24f, m24, onn))
        assertEquals("switched:23.976", st(23.976f, m24, onn)) // 24 Hz is not 23.976 (judder every 42 s)
        val m720 = onn.first { it.w == 1280 && it.hz == 60f }
        assertEquals("none", st(23.976f, m720, onn)) // no 720p24: never go to 1080p / 2160p
        assertEquals("switched:50", st(25f, m720, onn)) // 2 x 25
    }

    @Test fun doubleRateAndPreference() {
        val cur = Mode(9, 3840, 2160, 60f)
        val dbl = listOf(cur, Mode(5, 3840, 2160, 47.952f), Mode(6, 3840, 2160, 48f), Mode(7, 3840, 2160, 50f))
        assertEquals("switched:47.952", st(23.976f, cur, dbl))
        assertEquals("switched:48", st(24f, cur, dbl))
        assertEquals("switched:50", st(25f, cur, dbl))
        // 1 x preferred over 2 x
        val both = dbl + Mode(8, 3840, 2160, 23.976025f)
        assertEquals(8, NpAfr.choose(23.976f, cur, both).mode!!.id)
        assertEquals(8, NpAfr.choose(23.976f, cur, both.reversed()).mode!!.id)
        // 50 / 59.94 / 60 never double (no 100 / 120 Hz picked even if listed)
        assertEquals("none", st(50f, Mode(1, 1920, 1080, 60f), listOf(Mode(1, 1920, 1080, 60f), Mode(2, 1920, 1080, 100f))))
    }

    @Test fun sonyOneModeDoesNothing() {
        val cur = sony[0]
        assertEquals(listOf("none", "none", "none", "none", "keep:60", "none", "none", "keep:60"), fpsList.map { st(it, cur, sony) })
        for (f in fpsList) assertFalse(NpAfr.choose(f, cur, sony).kind == "switch")
    }

    @Test fun fireTvOffList() {
        val cur = fire[0]
        // film: nothing fits (only 60 / 59.94 listed with the TV off) -> no change
        assertEquals(listOf("none", "none", "none", "switched:59.94", "keep:60", "none", "switched:59.94", "keep:60"),
            fpsList.map { st(it, cur, fire) })
        assertEquals("keep:59.94", st(29.97f, fire[1], fire))
        assertEquals("switched:60", st(30f, fire[1], fire))
    }

    @Test fun noFps() {
        val cur = sony[0]
        for (f in listOf(null, 0f, -24f, 1f, 240f, Float.NaN)) assertEquals("nofps", st(f, cur, sony))
        assertEquals("none", st(23.976f, cur, emptyList()))
    }

    @Test fun fit() {
        assertEquals(1, NpAfr.fit(23.976025f, 23.976f)); assertEquals(0, NpAfr.fit(24f, 23.976f))
        assertEquals(2, NpAfr.fit(47.952f, 23.976f)); assertEquals(0, NpAfr.fit(48f, 23.976f))
        assertEquals(0, NpAfr.fit(60f, 59.94f)); assertEquals(0, NpAfr.fit(59.94006f, 30f))
        assertEquals(1, NpAfr.fit(23.976f, 23.98f)) // a rounded measured rate still fits
    }

    @Test fun fpsSource() {
        assertEquals(23.976f, NpAfr.fps(23.976f, 25f)) // probe first
        assertEquals(25f, NpAfr.fps(null, 25f))
        assertNull(NpAfr.fps(null, -1f)) // Format.NO_VALUE
        assertEquals(24f, NpAfr.fps(0f, 24f))
    }

    @Test fun hzText() {
        assertEquals("23.976", NpAfr.hz(23.976025f)); assertEquals("24", NpAfr.hz(24f)); assertEquals("59.94", NpAfr.hz(59.94006f))
        assertEquals("47.952", NpAfr.hz(47.952f)); assertEquals("29.97", NpAfr.hz(29.97003f)); assertEquals("50", NpAfr.hz(50f))
    }

    @Test fun settings() {
        assertEquals("vod", NpAfr.setting(null)); assertEquals("vod", NpAfr.setting("x")); assertEquals("vod", NpAfr.setting("vod"))
        assertEquals("off", NpAfr.setting("off")); assertEquals("all", NpAfr.setting("all"))
        assertTrue(NpAfr.on("vod", false)); assertFalse(NpAfr.on("vod", true))
        assertTrue(NpAfr.on("all", true)); assertTrue(NpAfr.on("all", false))
        assertFalse(NpAfr.on("off", false)); assertFalse(NpAfr.on("off", true))
        // Android 12+ Match content frame rate: only Never (0) stops us; Seamless only (1, onn default) does not
        assertFalse(NpAfr.sysAllows(0)); assertTrue(NpAfr.sysAllows(1)); assertTrue(NpAfr.sysAllows(2)); assertTrue(NpAfr.sysAllows(-1))
    }

    // --- 0.9.0: live fps measured from rendered frames, snapped to the usual rates within 1 %
    @Test fun snapRates() {
        assertEquals(24000f / 1001f, NpAfr.snap(23.98)); assertEquals(24f, NpAfr.snap(24.01)); assertEquals(25f, NpAfr.snap(25.2))
        assertEquals(30000f / 1001f, NpAfr.snap(29.97)); assertEquals(30f, NpAfr.snap(30.02)); assertEquals(50f, NpAfr.snap(49.7))
        assertEquals(60000f / 1001f, NpAfr.snap(59.94)); assertEquals(60f, NpAfr.snap(60.3))
        assertNull(NpAfr.snap(26.0)); assertNull(NpAfr.snap(15.0)); assertNull(NpAfr.snap(0.0)); assertNull(NpAfr.snap(Double.NaN))
    }

    @Test fun measureFromFrames() {
        // 90 kHz TS timestamps (us, rounded): 23.976 = 3753.75 ticks, 29.97 = 3003 ticks, 25 = 3600, 59.94 = 1501.5
        fun ts(ticks: Double, n: Int = NpAfr.MEASURE_N, start: Long = 10_000_000) = LongArray(n) { start + Math.round(Math.floor(it * ticks) * 1e6 / 90_000) }
        assertEquals(24000f / 1001f, NpAfr.measure(ts(3753.75))); assertEquals(24f, NpAfr.measure(ts(3750.0)))
        assertEquals(25f, NpAfr.measure(ts(3600.0))); assertEquals(30000f / 1001f, NpAfr.measure(ts(3003.0)))
        assertEquals(50f, NpAfr.measure(ts(1800.0))); assertEquals(60000f / 1001f, NpAfr.measure(ts(1501.5))); assertEquals(60f, NpAfr.measure(ts(1500.0)))
        // a dropped frame and a discontinuity jump do not move the median
        val t = ts(3600.0); for (i in 10 until t.size) t[i] += 40_000; for (i in 20 until t.size) t[i] += 5_000_000
        assertEquals(25f, NpAfr.measure(t))
        assertNull(NpAfr.measure(LongArray(5) { it * 40_000L }))          // too few frames
        assertNull(NpAfr.measure(LongArray(30) { 7L }))                    // no motion
        assertNull(NpAfr.measure(LongArray(30) { it * 66_000L }))          // 15 fps: no usual rate -> nofps
        assertTrue(NpAfr.on("all", true)); assertFalse(NpAfr.on("vod", true)); assertFalse(NpAfr.on("off", true))
    }
}
