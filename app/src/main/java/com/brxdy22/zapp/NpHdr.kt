package com.brxdy22.zapp

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.HdrConversionMode
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes

/**
 * 0.8.5: Android facts for `mode.hout` (pure rule: NpCore.hdrOut). Read only for HDR / DV content, a few
 * times per play (mode events); every call guarded (null / false = unknown, playback untouched).
 */
object NpHdr {
    /** Names of the Dolby Vision decoders on this device (MediaCodecList once, only when DV content plays). */
    private val dvNames: Set<String> by lazy {
        try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MimeTypes.VIDEO_DOLBY_VISION, true) } }
                .map { it.name }.toSet()
        } catch (_: Throwable) { emptySet() }
    }

    fun dvDecoder(name: String): Boolean = name.isNotEmpty() && name in dvNames

    /** DV base layer format from the stream's colorInfo ("" = not signalled: NpCore takes HDR10). */
    fun base(f: Format?): String = when (f?.colorInfo?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> "hdr10"
        C.COLOR_TRANSFER_HLG -> "hlg"
        C.COLOR_TRANSFER_SDR -> "sdr"
        else -> ""
    }

    private fun dm(ctx: Context) = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    /** Display HDR types now (Caps names), current mode included on API 34+; null = cannot read. */
    fun disp(ctx: Context): Set<String>? = try {
        val d = dm(ctx)?.getDisplay(Display.DEFAULT_DISPLAY)
        if (d == null) null else {
            val t = HashSet<Int>()
            @Suppress("DEPRECATION") d.hdrCapabilities?.supportedHdrTypes?.forEach { t += it }
            if (Build.VERSION.SDK_INT >= 34) d.mode.supportedHdrTypes.forEach { t += it }
            Caps.hdr(t).toSet()
        }
    } catch (_: Throwable) { null }

    /** Android 14+ HDR output forced in the TV settings: "sdr" | "dv" | "hdr10" | ... ; null = not forced / unknown. */
    fun forced(ctx: Context): String? {
        if (Build.VERSION.SDK_INT < 34) return null
        return try {
            val m = dm(ctx)?.hdrConversionMode ?: return null
            if (m.conversionMode != HdrConversionMode.HDR_CONVERSION_FORCE) null
            else if (m.preferredHdrOutputType == Display.HdrCapabilities.HDR_TYPE_INVALID) "sdr"
            else Caps.hdr(setOf(m.preferredHdrOutputType)).firstOrNull()
        } catch (_: Throwable) { null }
    }
}
