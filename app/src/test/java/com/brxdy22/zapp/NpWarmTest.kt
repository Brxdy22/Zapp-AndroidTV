package com.brxdy22.zapp

import com.brxdy22.zapp.NpCore.Cmd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5 (npVer 10): warm player rule + cmd warm. */
class NpWarmTest {
    private val gb = 1_000_000_000L

    @Test fun hiClassKeepsWarm() {
        assertTrue(NpWarm.ok("hi", false, gb, false))                 // Sony / onn
        assertTrue(NpWarm.ok("hi", false, NpWarm.MIN_AVAIL, false))
    }

    @Test fun loClassNever() {
        assertFalse(NpWarm.ok("lo", false, 4 * gb, false))            // Fire
        assertFalse(NpWarm.ok("hi", true, 4 * gb, false))             // lowRam flag
        assertFalse(NpWarm.ok("lo", true, 4 * gb, false))
    }

    @Test fun memoryPressureNever() {
        assertFalse(NpWarm.ok("hi", false, gb, true))                 // system lowMemory
        assertFalse(NpWarm.ok("hi", false, NpWarm.MIN_AVAIL - 1, false))
        assertFalse(NpWarm.ok("hi", false, 0, false))
    }

    @Test fun classFromRealTvs() {
        // RAM of the tested TVs (NpBuf): Sony 2.26 GB, onn 1.88 GB -> hi; Fire 1.26 GB -> lo
        assertTrue(NpWarm.ok(NpBuf.plan(2_260_000_000L, false).cls, false, gb, false))
        assertTrue(NpWarm.ok(NpBuf.plan(1_880_000_000L, false).cls, false, gb, false))
        assertFalse(NpWarm.ok(NpBuf.plan(1_260_000_000L, false).cls, false, gb, false))
    }

    @Test fun trimLevels() {
        assertFalse(NpWarm.dropOnTrim(5))   // RUNNING_MODERATE
        assertTrue(NpWarm.dropOnTrim(10))   // RUNNING_LOW
        assertTrue(NpWarm.dropOnTrim(15))   // RUNNING_CRITICAL
        assertTrue(NpWarm.dropOnTrim(20))   // UI_HIDDEN
        assertTrue(NpWarm.dropOnTrim(80))   // COMPLETE / onLowMemory
    }

    @Test fun warmCmd() {
        assertSame(Cmd.Warm, NpCore.parse("""{"cmd":"warm"}"""))
        assertSame(Cmd.Warm, NpCore.parse("""{"cmd":"warm","x":1}"""))
        assertEquals(10, NpCore.VER)
    }
}
