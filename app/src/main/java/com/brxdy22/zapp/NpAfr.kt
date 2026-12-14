package com.brxdy22.zapp

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.view.Surface
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 0.8.4: frame-rate match (AFR) for the native player. Pure part, JVM-tested.
 * Same resolution only; refresh = fps or 2 x fps; O(modes).
 */
object NpAfr {
    /** One display mode (Display.Mode: modeId, physical size, refresh rate). */
    data class Mode(val id: Int, val w: Int, val h: Int, val hz: Float)

    /** kind: nofps | keep (current fits) | switch (to mode) | none (no same-res mode fits). */
    data class Pick(val kind: String, val mode: Mode?)

    const val TOL = 0.01f       // Hz per multiple: 23.976 vs 24 (0.024) and 59.94 vs 60 never mix
    const val WAIT_MS = 3_000L  // max wait for the TV after a mode change (HDMI blank)

    /** Content fps: the server probe (open.fps) first, else Media3 Format.frameRate; null = unknown / silly. */
    fun fps(open: Float?, format: Float): Float? = listOf(open, format).firstOrNull { it != null && it > 1f && it <= 200f }

    /** Multiple k when hz shows fps without judder, else 0. 2 x only below 40 fps (50 / 59.94 / 60 never double). */
    fun fit(hz: Float, fps: Float): Int {
        for (k in 1..(if (fps < 40f) 2 else 1)) if (abs(hz - k * fps) <= TOL * k) return k
        return 0
    }

    /** Best mode for fps at the current resolution. Current mode fits -> keep (no change, no HDMI blank). */
    fun choose(fps: Float?, cur: Mode, modes: List<Mode>): Pick {
        if (fps == null || !(fps > 1f && fps <= 200f)) return Pick("nofps", null)
        if (fit(cur.hz, fps) > 0) return Pick("keep", cur)
        var best: Mode? = null; var bk = 0; var bd = 0f
        for (m in modes) {
            if (m.w != cur.w || m.h != cur.h) continue // never change resolution
            val k = fit(m.hz, fps); if (k == 0) continue
            val d = abs(m.hz - k * fps)
            if (best == null || k < bk || (k == bk && d < bd)) { best = m; bk = k; bd = d }
        }
        return if (best == null) Pick("none", null) else Pick("switch", best)
    }

    /** 0.9.0: the usual broadcast / film rates a measured live fps snaps to. */
    val RATES = floatArrayOf(24000f / 1001f, 24f, 25f, 30000f / 1001f, 30f, 50f, 60000f / 1001f, 60f)
    const val SNAP = 0.01f      // within 1 %
    const val MEASURE_N = 30    // rendered frames measured on live when the stream has no frame rate

    /** Measured fps -> nearest usual rate within 1 % (23.976 / 24 / 25 / 29.97 / 30 / 50 / 59.94 / 60), else null. */
    fun snap(f: Double): Float? {
        if (f.isNaN() || f <= 0.0) return null
        var best: Float? = null; var bd = Double.MAX_VALUE
        for (r in RATES) { val d = abs(f - r) / r; if (d <= SNAP && d < bd) { best = r; bd = d } }
        return best
    }

    /**
     * fps from frame timestamps (us, render order; e.g. 30 frames): median of the positive deltas below 1 s
     * (robust to a dropped frame or a discontinuity), snapped. null = too few deltas / no usual rate.
     */
    fun measure(ts: LongArray, n: Int = ts.size): Float? {
        val d = ArrayList<Long>(n)
        for (i in 1 until n) { val x = ts[i] - ts[i - 1]; if (x in 1..999_999) d += x }
        if (d.size < 8) return null
        d.sort()
        val m = if (d.size % 2 == 1) d[d.size / 2].toDouble() else (d[d.size / 2 - 1] + d[d.size / 2]) / 2.0
        return snap(1_000_000.0 / m)
    }

    /** 23.976025 -> "23.976", 24.0 -> "24", 59.94006 -> "59.94". */
    fun hz(f: Float): String {
        val r = (f * 1000.0).roundToLong()
        val i = r / 1000; val d = r % 1000
        return if (d == 0L) "$i" else "$i." + "%03d".format(d).trimEnd('0')
    }

    /** prefs `afr`: off | vod (default) | all (VOD + live). */
    fun setting(v: String?): String = when (v) { "off", "all" -> v; else -> "vod" }

    /** Setting allows this play? Live only with `all` (VOD + live). */
    fun on(setting: String, live: Boolean): Boolean = setting == "all" || (setting == "vod" && !live)

    /**
     * Android 12+ "Match content frame rate" (DisplayManager user preference). Obey Never (0) only.
     * Seamless only (1, onn default) still switches via preferredDisplayModeId (no TV setting change);
     * Always (2) / unknown (-1) / API < 31 = allowed.
     */
    fun sysAllows(pref: Int): Boolean = pref != 0

    /** `mode.afr` text for a decision. */
    fun state(p: Pick): String = when (p.kind) {
        "keep" -> "keep:" + hz(p.mode!!.hz)
        "switch" -> "switched:" + hz(p.mode!!.hz)
        else -> p.kind
    }
}

/**
 * Android side of AFR: Window.preferredDisplayModeId (all APIs; works with onn "Seamless only") + on API 31+ a
 * Surface.setFrameRate vote once the video surface is live. Made at the first native open only (no app-start work).
 * Every display call is guarded: an exception = afr "failed", playback goes on.
 */
class NpAfrCtl(private val act: Activity, private val ui: Handler) {
    private var savedPref: Int? = null   // window preferredDisplayModeId before our first change (null = untouched)
    private var origId = 0               // display mode id before our first change
    private var target = 0
    private var fps = 0f
    private var ready: (() -> Unit)? = null
    private var listener: DisplayManager.DisplayListener? = null
    private val dm by lazy { act.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }
    private val timeout = Runnable { done() }
    var state = ""; private set

    @Suppress("DEPRECATION")
    private fun display() = act.windowManager.defaultDisplay

    private fun cur(): NpAfr.Mode? = display()?.mode?.let { NpAfr.Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }

    /**
     * Decide for this play. Returns true when it changed the mode and holds playback: [go] then runs once (UI thread)
     * after the TV reports the new mode or after 3 s. false = play now ([go] never runs).
     */
    fun start(fpsIn: Float?, setting: String, live: Boolean, go: () -> Unit): Boolean {
        cancelWait()
        state = ""
        try {
            val cur = cur() ?: run { state = "failed"; return false }
            val off = when {
                !NpAfr.on(setting, live) -> "off"
                Build.VERSION.SDK_INT >= 31 && !NpAfr.sysAllows(dm?.matchContentFrameRateUserPreference ?: -1) -> "sys"
                else -> null
            }
            val pick = if (off != null) NpAfr.Pick(off, null)
                else NpAfr.choose(fpsIn, cur, display().supportedModes.map { NpAfr.Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) })
            state = NpAfr.state(pick)
            fps = fpsIn ?: 0f
            val want = when {
                pick.kind == "keep" -> return false
                pick.kind == "switch" -> pick.mode!!.id
                savedPref != null && cur.id != origId -> origId  // an earlier play switched; this one cannot use it: back
                else -> return false
            }
            if (savedPref == null) { savedPref = act.window.attributes.preferredDisplayModeId; origId = cur.id }
            target = want; ready = go
            val l = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) {}
                override fun onDisplayRemoved(id: Int) {}
                override fun onDisplayChanged(id: Int) { if (cur()?.id == target) done() }
            }
            listener = l
            dm?.registerDisplayListener(l, ui)
            setPref(if (pick.kind != "switch") savedPref ?: 0 else want)
            ui.postDelayed(timeout, NpAfr.WAIT_MS)
            return true
        } catch (e: Exception) {
            cancelWait(); state = "failed"; return false
        }
    }

    private fun setPref(id: Int) {
        val w = act.window
        val a = w.attributes
        if (a.preferredDisplayModeId != id) { a.preferredDisplayModeId = id; w.attributes = a }
    }

    private fun done() {
        val go = ready ?: return
        val ok = try { cur()?.id == target } catch (e: Exception) { false }
        if (!ok && state.startsWith("switched:")) state = "failed"
        cancelWait()
        go()
    }

    private fun cancelWait() {
        ui.removeCallbacks(timeout)
        listener?.let { l -> try { dm?.unregisterDisplayListener(l) } catch (e: Exception) {} }
        listener = null; ready = null
    }

    /** API 31+: frame-rate vote on the live video surface (first frame) when we switched; same rate as the mode. */
    fun vote(s: Surface?) {
        if (Build.VERSION.SDK_INT < 31 || s == null || !state.startsWith("switched:") || fps <= 0f) return
        try { if (s.isValid) s.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS) } catch (e: Exception) {}
    }

    /** Back to the mode from before the first switch (stop, Back, error, onStop, page change). No-op when untouched. */
    fun restore(s: Surface?) {
        cancelWait()
        val p = savedPref ?: return
        savedPref = null
        try { setPref(p) } catch (e: Exception) {}
        if (Build.VERSION.SDK_INT >= 31 && s != null) try { if (s.isValid) s.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS) } catch (e: Exception) {}
    }
}
