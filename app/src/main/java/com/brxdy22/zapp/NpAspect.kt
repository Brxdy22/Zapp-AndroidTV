package com.brxdy22.zapp

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 0.9.4: picture shape of the native player (pure, JVM tested). Mode ids exactly as the web's aspect.js MODES:
 * fit (whole picture, bars), fill (cover, crops edges), stretch (box, distorts), zoom (fit x1.2),
 * 169 / 43 (picture forced to that shape, as large as the box allows). The SurfaceView is sized to the result and
 * centred in the box (larger than the box = cropped by it). Video ratio = w * pixelWidthHeightRatio / h.
 */
object NpAspect {
    val MODES = listOf("fit", "fill", "stretch", "zoom", "169", "43")
    const val ZOOM = 1.2

    /** A mode id from the bridge (string, or the numbers 169 / 43); anything else -> null. */
    fun mode(v: Any?): String? {
        val s = when (v) { is String -> v; is Int, is Long -> v.toString(); else -> return null }
        return s.takeIf { it in MODES }
    }

    /**
     * 1.4: shape inside a small rect box (mini player). fill / zoom would draw past the box (a SurfaceView is not
     * clipped by its parent on older Android), so they show as fit there; full screen keeps the real mode.
     */
    fun inBox(m: String): String = if (m == "fill" || m == "zoom") "fit" else m

    private fun forced(m: String): Double? = when (m) { "169" -> 16.0 / 9.0; "43" -> 4.0 / 3.0; else -> null }

    /**
     * [w, h] of the surface for a bw x bh box. vw / vh = decoded size (<= 0 = unknown: the whole box),
     * par = pixel width/height ratio (not a positive number -> 1). Within 0.5 % of the box -> the box (no hairline bars).
     */
    fun size(m: String, bw: Int, bh: Int, vw: Int, vh: Int, par: Float): IntArray {
        if (bw <= 0 || bh <= 0 || m == "stretch") return intArrayOf(bw.coerceAtLeast(0), bh.coerceAtLeast(0))
        val r = forced(m) ?: run {
            if (vw <= 0 || vh <= 0) return intArrayOf(bw, bh)
            val p = if (par.isNaN() || par.isInfinite() || par <= 0f) 1.0 else par.toDouble()
            vw * p / vh
        }
        val wide = bw.toDouble() / bh > r // box wider than the picture
        val inside = if (wide) intArrayOf((bh * r).roundToInt(), bh) else intArrayOf(bw, (bw / r).roundToInt())
        val out = when (m) {
            "fill" -> if (wide) intArrayOf(bw, (bw / r).roundToInt()) else intArrayOf((bh * r).roundToInt(), bh)
            "zoom" -> intArrayOf((inside[0] * ZOOM).roundToInt(), (inside[1] * ZOOM).roundToInt())
            else -> inside // fit, 169, 43
        }
        if (abs(out[0] - bw) <= maxOf(1, bw / 200)) out[0] = bw // within 0.5 % (unseen): no hairline bars
        if (abs(out[1] - bh) <= maxOf(1, bh / 200)) out[1] = bh
        return out
    }
}
