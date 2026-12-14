package com.brxdy22.zapp

import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 0.8.3: night mode (compressor) + A/V delay on the PCM path. Pure (java.nio only), JVM-tested;
 * NpFx wraps it as a Media3 AudioProcessor.
 *
 * Fire-budget: no allocation per buffer (the delay ring is made once, on the first delay > 0, sized for 500 ms of the
 * current format), per sample only multiply/compare/clamp; log10 + pow once per 32-frame block (~1500/s at 48 kHz).
 * Off + 0 ms = one bulk copy. Settings are written by the UI thread (volatile) and picked up at the next buffer.
 */
class NpDsp {
    companion object {
        const val AV_MAX = 500          // ms, same as web avoffset.js
        const val BLOCK = 32            // frames per gain step
        private const val CHUNK = 4096  // frames of ring headroom over the delay (piece size)
        /** Web night.js PARAMS: threshold dB, knee dB, ratio, attack s, release s, make-up gain (linear). */
        val PRESETS: Map<String, DoubleArray> = mapOf(
            "subtle" to doubleArrayOf(-28.0, 30.0, 3.0, 0.01, 0.25, 1.2),
            "balanced" to doubleArrayOf(-40.0, 20.0, 8.0, 0.005, 0.25, 1.6),
            "night" to doubleArrayOf(-50.0, 12.0, 12.0, 0.003, 0.2, 1.9),
        )
        fun clampMs(ms: Long): Int = ms.coerceIn(0, AV_MAX.toLong()).toInt()
        fun preset(p: String?): String = if (p != null && PRESETS.containsKey(p)) p else "off"

        /** Static curve (dB in -> dB out): soft knee from threshold to threshold+knee, then slope 1/ratio. */
        fun curve(x: Double, t: Double, k: Double, r: Double): Double = when {
            x <= t -> x
            k > 0 && x < t + k -> x + (1 / r - 1) * (x - t) * (x - t) / (2 * k)
            else -> t + k / 2 + k / (2 * r) + (x - t - k) / r
        }

        /** Chrome DynamicsCompressor style auto make-up: 0.6 x the reduction at 0 dBFS, in dB. */
        fun makeupDb(t: Double, k: Double, r: Double): Double = 0.6 * -curve(0.0, t, k, r)
    }

    @Volatile var wantPreset = "off"
    @Volatile var wantMs = 0

    // format
    private var rate = 0
    private var ch = 0
    private var isFloat = false
    private var fb = 0 // bytes per frame

    // delay
    private var ring: ByteArray? = null
    private var w = 0
    private var dBytes = 0
    private var curMs = 0

    // compressor
    private var preset = "off"
    private var t = 0.0; private var k = 0.0; private var r = 1.0
    private var aCoef = 0.0; private var rCoef = 0.0
    private var outLin = 1.0 // make-up (auto) x preset gain, linear
    private var env = 0.0    // smoothed gain reduction, dB (<= 0)
    private var g = 1f       // last applied linear gain

    val delayMs: Int get() = curMs
    val presetNow: String get() = preset

    /** New PCM format (16-bit when isFloat false, else 32-bit float). Keeps a big-enough ring. */
    fun configure(sampleRate: Int, channels: Int, float: Boolean) {
        rate = sampleRate; ch = channels; isFloat = float; fb = channels * (if (float) 4 else 2)
        val need = ringBytes()
        if ((ring?.size ?: 0) < need) ring = null
        curMs = -1; preset = "" // force re-apply at next buffer
        flush()
    }

    private fun ringBytes() = ((AV_MAX.toLong() * rate / 1000 + CHUNK) * fb).toInt()

    /** Seek / new stream: delay line silent again, detector reset. */
    fun flush() {
        ring?.let { Arrays.fill(it, 0.toByte()) }
        w = 0; env = 0.0; g = outLinOr1()
    }

    fun reset() { ring = null; rate = 0; ch = 0; fb = 0; curMs = 0; dBytes = 0; preset = "off"; env = 0.0; g = 1f }

    private fun outLinOr1() = if (preset == "off" || preset == "") 1f else outLin.toFloat()

    private fun apply() {
        val ms = wantMs
        if (ms != curMs) {
            val was = dBytes
            curMs = ms
            dBytes = ((ms.toLong() * rate / 1000) * fb).toInt()
            if (dBytes > 0) {
                val need = ringBytes()
                val rg = ring
                if (rg == null || rg.size < need) { ring = ByteArray(need); w = 0 }
                else if (was == 0) { Arrays.fill(rg, 0.toByte()); w = 0 } // ring is stale while bypassed
            }
        }
        val p = wantPreset
        if (p != preset) {
            preset = p
            val q = PRESETS[p]
            if (q != null) {
                t = q[0]; k = q[1]; r = q[2]
                val br = BLOCK.toDouble() / max(rate, 1)
                aCoef = exp(-br / q[3]); rCoef = exp(-br / q[4])
                outLin = 10.0.pow(makeupDb(t, k, r) / 20) * q[5]
                env = 0.0
            }
        }
    }

    /** Consume all of inp, write the same number of bytes to out (out.remaining() >= inp.remaining()). */
    fun process(inp: ByteBuffer, out: ByteBuffer) {
        apply()
        val start = out.position()
        val n = inp.remaining()
        val rg = ring
        if (dBytes <= 0 || rg == null) out.put(inp)
        else {
            val cap = rg.size
            var rem = n
            while (rem > 0) {
                val piece = min(rem, cap - dBytes)
                val w0 = w
                val a = min(piece, cap - w0)
                inp.get(rg, w0, a); if (piece > a) inp.get(rg, 0, piece - a)
                w = (w0 + piece) % cap
                val rd = (w0 - dBytes + cap) % cap
                val b = min(piece, cap - rd)
                out.put(rg, rd, b); if (piece > b) out.put(rg, 0, piece - b)
                rem -= piece
            }
        }
        if (preset != "off" && PRESETS.containsKey(preset) && fb > 0) compress(out, start, start + n)
    }

    /** In place on out[from, to): linked peak detector per block, gain ramped per frame, hard clip. */
    private fun compress(out: ByteBuffer, from: Int, to: Int) {
        val c = ch
        val step = if (isFloat) 4 else 2
        var pos = from
        val blockBytes = BLOCK * fb
        while (pos < to) {
            val end = min(to, pos + blockBytes)
            var peak = 0f
            var i = pos
            if (isFloat) while (i < end) { val v = out.getFloat(i); val av = if (v < 0) -v else v; if (av > peak) peak = av; i += 4 }
            else while (i < end) { val v = out.getShort(i).toInt(); val av = if (v < 0) -v else v; if (av > peak) peak = av.toFloat(); i += 2 }
            if (!isFloat) peak /= 32768f
            val lvl = if (peak < 1e-6f) -120.0 else 20 * log10(peak.toDouble())
            val tgt = curve(lvl, t, k, r) - lvl
            env = if (tgt < env) tgt + (env - tgt) * aCoef else tgt + (env - tgt) * rCoef
            val gNew = (10.0.pow(env / 20) * outLin).toFloat()
            val frames = (end - pos) / fb
            val dg = if (frames > 0) (gNew - g) / frames else 0f
            var gg = g
            i = pos
            if (isFloat) {
                while (i < end) {
                    gg += dg
                    for (j in 0 until c) {
                        var v = out.getFloat(i) * gg
                        if (v > 1f) v = 1f else if (v < -1f) v = -1f
                        out.putFloat(i, v); i += step
                    }
                }
            } else {
                while (i < end) {
                    gg += dg
                    for (j in 0 until c) {
                        var v = out.getShort(i) * gg
                        if (v > 32767f) v = 32767f else if (v < -32768f) v = -32768f
                        out.putShort(i, v.toInt().toShort()); i += step
                    }
                }
            }
            g = gNew
            pos = end
        }
    }
}
