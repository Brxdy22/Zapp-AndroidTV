package com.brxdy22.zapp

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecList
import android.os.Build
import android.provider.Settings
import android.view.Display

/** Reads the real device facts for Caps (read-only; changes no setting). Call off the UI thread. */
object CapsProbe {
    fun facts(ctx: Context, ua: String?): Caps.Facts {
        val fire = ctx.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
        val (enc, ch) = audioOut(ctx, fire)
        val d = (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val hdr = HashSet<Int>()
        var nits = 0
        if (d != null) {
            @Suppress("DEPRECATION") d.hdrCapabilities?.let { hc ->
                hc.supportedHdrTypes.forEach { hdr += it }
                nits = hc.desiredMaxLuminance.let { if (it.isFinite() && it > 0) it.toInt() else 0 }
            }
            if (Build.VERSION.SDK_INT >= 34) d.mode.supportedHdrTypes.forEach { hdr += it }
        }
        return Caps.Facts(
            codecs = codecs(),
            encodings = enc,
            hdr = hdr,
            modes = d?.supportedModes?.map { Caps.Mode(it.physicalWidth, it.physicalHeight, it.refreshRate) } ?: emptyList(),
            cur = d?.mode?.let { Caps.Mode(it.physicalWidth, it.physicalHeight, it.refreshRate) },
            sdk = Build.VERSION.SDK_INT,
            fire = fire,
            ramMb = mi.totalMem / (1024 * 1024),
            lowRam = am.isLowRamDevice,
            ua = ua,
            nits = nits,
            ch = ch,
        )
    }

    private fun codecs(): List<Caps.Codec> {
        val out = ArrayList<Caps.Codec>()
        for (ci in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (ci.isEncoder) continue
            val hw = if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly else !Caps.swName(ci.name)
            for (t in ci.supportedTypes) {
                val profiles = try { ci.getCapabilitiesForType(t).profileLevels.map { it.profile }.toSet() } catch (_: Exception) { emptySet() }
                out += Caps.Codec(t.lowercase(), hw, profiles)
            }
        }
        return out
    }

    /** Encodings the current output sink takes (explicit lists only: an empty list means "any" and says nothing) + max channels. */
    private fun audioOut(ctx: Context, fire: Boolean): Pair<Set<Int>, Int> {
        val enc = HashSet<Int>()
        var ch = 0
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        for (dev in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue
            dev.encodings.forEach { enc += it }
            dev.channelCounts.maxOrNull()?.let { ch = maxOf(ch, it) }
        }
        // HDMI sink (sticky broadcast; Media3 AudioCapabilities reads the same)
        val f = IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG)
        val i: Intent? = try {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(null, f, Context.RECEIVER_NOT_EXPORTED) else ctx.registerReceiver(null, f)
        } catch (_: Exception) { null }
        if (i != null && i.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1) {
            i.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.forEach { enc += it }
            ch = maxOf(ch, i.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 0))
        }
        // Fire OS: "external surround sound" on = Dolby passthrough (Media3 does the same check). Read only.
        if (fire && Settings.Global.getInt(ctx.contentResolver, "external_surround_sound_enabled", 0) == 1) { enc += 5; enc += 6 }
        return enc to ch
    }
}
