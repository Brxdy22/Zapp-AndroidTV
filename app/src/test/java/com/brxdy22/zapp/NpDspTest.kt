package com.brxdy22.zapp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/** 0.8.3: NpDsp night compressor + A/V delay on fake PCM buffers. */
class NpDspTest {
    private fun buf(n: Int): ByteBuffer = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())

    /** Run frames through dsp in pieces of the given frame sizes; returns all output bytes. */
    private fun run(d: NpDsp, input: ByteArray, fb: Int, pieces: IntArray): ByteArray {
        val out = ByteArray(input.size)
        var off = 0; var pi = 0
        while (off < input.size) {
            val n = minOf(pieces[pi++ % pieces.size] * fb, input.size - off)
            val i = buf(n); i.put(input, off, n); i.flip()
            val o = buf(n + 64); o.position(0)
            d.process(i, o)
            assertEquals("input fully consumed", 0, i.remaining())
            assertEquals("frames out == frames in", n, o.position())
            o.flip(); o.get(out, off, n)
            off += n
        }
        return out
    }

    private fun shorts(frames: Int, ch: Int, f: (Int, Int) -> Int): ByteArray {
        val b = ByteBuffer.allocate(frames * ch * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) for (c in 0 until ch) b.putShort(f(i, c).toShort())
        return b.array()
    }

    private fun floats(frames: Int, ch: Int, f: (Int, Int) -> Float): ByteArray {
        val b = ByteBuffer.allocate(frames * ch * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) for (c in 0 until ch) b.putFloat(f(i, c))
        return b.array()
    }

    private fun sh(a: ByteArray, frame: Int, ch: Int, c: Int) = ByteBuffer.wrap(a).order(ByteOrder.nativeOrder()).getShort((frame * ch + c) * 2).toInt()
    private fun fl(a: ByteArray, frame: Int, ch: Int, c: Int) = ByteBuffer.wrap(a).order(ByteOrder.nativeOrder()).getFloat((frame * ch + c) * 4)

    @Test fun bypassOffAndZero() {
        for (ch in intArrayOf(1, 2, 6)) {
            val d = NpDsp(); d.configure(48000, ch, false)
            val inp = shorts(5000, ch) { i, c -> (i * 7 + c * 1000) % 30000 - 15000 }
            assertArrayEquals(inp, run(d, inp, ch * 2, intArrayOf(1024, 333, 4096)))
            val f = NpDsp(); f.configure(48000, ch, true)
            val fin = floats(3000, ch) { i, c -> ((i + c) % 200 - 100) / 100f }
            assertArrayEquals(fin, run(f, fin, ch * 4, intArrayOf(700)))
        }
    }

    @Test fun delayExactSamples16Stereo() {
        val d = NpDsp(); d.configure(48000, 2, false); d.wantMs = 100 // 4800 frames
        val frames = 20000
        val inp = shorts(frames, 2) { i, c -> (i % 30000) + 1 + c }
        val out = run(d, inp, 4, intArrayOf(1000, 7000, 37, 4096))
        for (i in 0 until frames) for (c in 0 until 2) {
            val want = if (i < 4800) 0 else ((i - 4800) % 30000) + 1 + c
            assertEquals("frame $i ch $c", want, sh(out, i, 2, c))
        }
    }

    @Test fun delayExactFloat51AndMono() {
        val d = NpDsp(); d.configure(44100, 6, true); d.wantMs = 50 // 2205 frames
        val inp = floats(9000, 6) { i, c -> (i + 1) * 1e-4f + c * 1e-6f }
        val out = run(d, inp, 24, intArrayOf(512, 5000))
        for (i in intArrayOf(0, 2204, 2205, 2206, 8999)) for (c in 0 until 6) {
            val want = if (i < 2205) 0f else (i - 2205 + 1) * 1e-4f + c * 1e-6f
            assertEquals(want, fl(out, i, 6, c), 0f)
        }
        val m = NpDsp(); m.configure(48000, 1, false); m.wantMs = 500 // max: 24000 frames, bigger than one piece
        val mi = shorts(60000, 1) { i, _ -> i % 20000 + 1 }
        val mo = run(m, mi, 2, intArrayOf(30000))
        assertEquals(0, sh(mo, 23999, 1, 0)); assertEquals(1, sh(mo, 24000, 1, 0)); assertEquals((59999 - 24000) % 20000 + 1, sh(mo, 59999, 1, 0))
    }

    @Test fun delayClampAndFlushAndLiveChange() {
        assertEquals(500, NpDsp.clampMs(900)); assertEquals(0, NpDsp.clampMs(-5)); assertEquals(250, NpDsp.clampMs(250))
        val d = NpDsp(); d.configure(48000, 2, false); d.wantMs = 10 // 480 frames
        val inp = shorts(2000, 2) { _, _ -> 1000 }
        run(d, inp, 4, intArrayOf(2000))
        d.flush() // seek: silent again for the delay
        val out = run(d, inp, 4, intArrayOf(2000))
        assertEquals(0, sh(out, 479, 2, 0)); assertEquals(1000, sh(out, 480, 2, 0))
        d.wantMs = 0 // live off: straight through at once
        val o2 = run(d, shorts(100, 2) { i, _ -> i + 5 }, 4, intArrayOf(100))
        assertEquals(5, sh(o2, 0, 2, 0))
        d.wantMs = 20 // 0 -> on again: stale ring cleared, 960 frames of silence
        val o3 = run(d, shorts(2000, 2) { _, _ -> 7 }, 4, intArrayOf(300))
        assertEquals(0, sh(o3, 959, 2, 1)); assertEquals(7, sh(o3, 960, 2, 1))
    }

    private fun db(x: Double) = 20 * log10(x)

    /** Steady square wave at level dB; returns the settled output level in dB. */
    private fun settled16(preset: String, levelDb: Double, ch: Int): Double {
        val d = NpDsp(); d.configure(48000, ch, false); d.wantPreset = preset
        val a = (32767 * 10.0.pow(levelDb / 20)).toInt()
        val inp = shorts(48000, ch) { i, _ -> if (i % 2 == 0) a else -a }
        val out = run(d, inp, ch * 2, intArrayOf(960))
        return db(abs(sh(out, 47999, ch, ch - 1)).toDouble() / 32767)
    }

    private fun settledF(preset: String, levelDb: Double, ch: Int): Double {
        val d = NpDsp(); d.configure(48000, ch, true); d.wantPreset = preset
        val a = 10.0.pow(levelDb / 20).toFloat()
        val inp = floats(48000, ch) { i, _ -> if (i % 2 == 0) a else -a }
        val out = run(d, inp, ch * 4, intArrayOf(1024))
        return db(abs(fl(out, 47999, ch, 0)).toDouble())
    }

    private fun expect(preset: String, x: Double): Double {
        val q = NpDsp.PRESETS.getValue(preset)
        val y = NpDsp.curve(x, q[0], q[1], q[2])
        return minOf(0.0, y + NpDsp.makeupDb(q[0], q[1], q[2]) + db(q[5]))
    }

    @Test fun compressorLevelsMatchCurve() {
        for (p in listOf("subtle", "balanced", "night")) for (ch in intArrayOf(1, 2, 6)) for (x in doubleArrayOf(-60.0, -30.0, -6.0)) {
            assertEquals("$p ch$ch ${x}dB 16-bit", expect(p, x), settled16(p, x, ch), 0.5)
            assertEquals("$p ch$ch ${x}dB float", expect(p, x), settledF(p, x, ch), 0.1)
        }
        // night mode squeezes: 54 dB in -> much less out; quiet speech up
        val spread = settled16("night", -6.0, 2) - settled16("night", -60.0, 2)
        assertTrue("spread $spread", spread < 20)
        assertTrue(settled16("balanced", -60.0, 2) > -45)
    }

    @Test fun presetsMatchWeb() {
        assertArrayEquals(doubleArrayOf(-40.0, 20.0, 8.0, 0.005, 0.25, 1.6), NpDsp.PRESETS.getValue("balanced"), 0.0)
        assertEquals("off", NpDsp.preset("loud")); assertEquals("off", NpDsp.preset(null)); assertEquals("night", NpDsp.preset("night"))
        // auto make-up (Chrome style): balanced 0 dBFS -> -26.25 dB, x0.6
        assertEquals(15.75, NpDsp.makeupDb(-40.0, 20.0, 8.0), 1e-9)
    }

    @Test fun clipsAndOffIsExact() {
        val d = NpDsp(); d.configure(48000, 2, true); d.wantPreset = "night"
        val out = run(d, floats(4800, 2) { i, _ -> if (i % 2 == 0) 1f else -1f }, 8, intArrayOf(480))
        for (i in 0 until 4800) assertTrue(abs(fl(out, i, 2, 0)) <= 1f)
        val s = NpDsp(); s.configure(48000, 2, false); s.wantPreset = "night"
        val o16 = run(s, shorts(4800, 2) { i, _ -> if (i % 2 == 0) 32767 else -32768 }, 4, intArrayOf(480))
        for (i in 0 until 4800) assertTrue(sh(o16, i, 2, 1) in -32768..32767)
        s.wantPreset = "off" // live off: exact copy again
        val inp = shorts(500, 2) { i, c -> i * 3 + c }
        assertArrayEquals(inp, run(s, inp, 4, intArrayOf(500)))
    }

    @Test fun nightPlusDelay() {
        val d = NpDsp(); d.configure(48000, 2, false); d.wantPreset = "balanced"; d.wantMs = 50 // 2400 frames
        val out = run(d, shorts(9600, 2) { _, _ -> 300 }, 4, intArrayOf(1200))
        assertEquals(0, sh(out, 2399, 2, 0)); assertTrue(sh(out, 9599, 2, 0) > 300) // delayed, then quiet raised
    }
}
