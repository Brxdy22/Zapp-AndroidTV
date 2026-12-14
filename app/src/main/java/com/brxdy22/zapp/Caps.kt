package com.brxdy22.zapp

import java.util.Locale

/**
 * Device capability payload for ZappApp.caps(). Pure (no Android calls) so the encoding is JVM-tested;
 * CapsProbe reads the real device. The server parses the same format.
 * Constants are the Android values written out (MediaCodecInfo.CodecProfileLevel, AudioFormat, Display.HdrCapabilities).
 */
object Caps {
    /** One decoder: mime, hardware (not a software codec), supported profile constants. */
    data class Codec(val mime: String, val hw: Boolean, val profiles: Set<Int> = emptySet())
    data class Mode(val w: Int, val h: Int, val hz: Float)

    /** Raw device facts. encodings = AudioFormat ENCODING_* the output sink takes; hdr = HDR_TYPE_*. */
    data class Facts(
        val codecs: List<Codec> = emptyList(),
        val encodings: Set<Int> = emptySet(),
        val hdr: Set<Int> = emptySet(),
        val modes: List<Mode> = emptyList(),
        val cur: Mode? = null,
        val sdk: Int = 0,
        val fire: Boolean = false,
        val ramMb: Long = 0,
        val lowRam: Boolean = false,
        val ua: String? = null,
        val nits: Int = 0,
        val ch: Int = 0,
    )

    const val MAX_CAP = 512
    const val EMPTY_CAP = "v:;a:;p:;h:;c:"
    const val FALLBACK = "{\"v\":1,\"cap\":\"$EMPTY_CAP\"}"
    /** Containers the native player (Media3) demuxes. */
    private val CONTAINERS = listOf("mkv", "mp4", "ts", "webm")

    private const val HEVC_MAIN10 = 0x2; private const val HEVC_MAIN10_HDR10 = 0x1000; private const val HEVC_MAIN10_HDR10P = 0x2000
    private const val AV1_MAIN10 = 0x2; private const val AV1_MAIN10_HDR10 = 0x1000; private const val AV1_MAIN10_HDR10P = 0x2000
    private val VP9_10BIT = setOf(0x4, 0x8, 0x1000, 0x2000, 0x4000, 0x8000) // profile 2/3 (+HDR, HDR10+)
    /** Dolby Vision profile constant = bit n for profile n; listed profiles only. */
    private val DV_PROFILES = listOf(4, 5, 7, 8, 9, 10)

    private val AUDIO = linkedMapOf(
        "audio/mp4a-latm" to "aac", "audio/ac3" to "ac3", "audio/eac3" to "eac3", "audio/eac3-joc" to "eac3joc",
        "audio/ac4" to "ac4", "audio/vnd.dts" to "dts", "audio/vnd.dts.hd" to "dtshd", "audio/true-hd" to "truehd",
        "audio/opus" to "opus", "audio/flac" to "flac", "audio/mpeg" to "mp3",
    )
    private val PASS = linkedMapOf(5 to "ac3", 6 to "eac3", 18 to "eac3joc", 17 to "ac4", 7 to "dts", 8 to "dtshd", 14 to "truehd")
    private val HDR = linkedMapOf(1 to "dv", 2 to "hdr10", 3 to "hlg", 4 to "hdr10p")

    /** Software codec by name (pre-API 29, where isHardwareAccelerated does not exist). */
    fun swName(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.") ||
            n.startsWith("omx.ffmpeg.") || n.contains(".sw.") || n.endsWith(".sw")
    }

    fun video(codecs: List<Codec>): List<String> {
        val hw = codecs.filter { it.hw && it.mime.startsWith("video/") }
        fun has(m: String) = hw.any { it.mime == m }
        fun prof(m: String, p: (Int) -> Boolean) = hw.any { c -> c.mime == m && c.profiles.any(p) }
        val out = ArrayList<String>()
        if (has("video/avc")) out += "h264"
        if (has("video/hevc")) out += "hevc"
        if (prof("video/hevc") { it == HEVC_MAIN10 || it == HEVC_MAIN10_HDR10 || it == HEVC_MAIN10_HDR10P }) out += "hevc10"
        if (has("video/av01")) out += "av1"
        if (prof("video/av01") { it == AV1_MAIN10 || it == AV1_MAIN10_HDR10 || it == AV1_MAIN10_HDR10P }) out += "av110"
        if (has("video/x-vnd.on2.vp9")) out += "vp9"
        if (prof("video/x-vnd.on2.vp9") { it in VP9_10BIT }) out += "vp910"
        if (has("video/mpeg2")) out += "mpeg2"
        val dv = hw.filter { it.mime == "video/dolby-vision" }.flatMap { it.profiles }.fold(0) { a, b -> a or b }
        for (p in DV_PROFILES) if (dv and (1 shl p) != 0) out += "dv$p"
        return out
    }

    fun audio(codecs: List<Codec>): List<String> {
        val mimes = codecs.map { it.mime }.toSet()
        return AUDIO.filter { it.key in mimes }.values.toList()
    }

    fun pass(enc: Set<Int>) = PASS.filter { it.key in enc }.values.toList()
    fun hdr(types: Set<Int>) = HDR.filter { it.key in types }.values.toList()

    /** The compact `cap=` value: v;a;p;h;c in fixed order, empty section kept as "key:". */
    fun compact(f: Facts): String {
        val s = listOf("v" to video(f.codecs), "a" to audio(f.codecs), "p" to pass(f.encodings), "h" to hdr(f.hdr), "c" to CONTAINERS)
            .joinToString(";") { (k, t) -> k + ":" + t.joinToString(",") }
        return if (s.length <= MAX_CAP) s else EMPTY_CAP
    }

    /** Mirror of the server parser: section -> tokens; null = malformed / too long (treat as no cap). */
    fun parse(cap: String?): Map<String, Set<String>>? {
        if (cap == null || cap.length > MAX_CAP) return null
        val c = cap.lowercase(Locale.ROOT)
        if (!Regex("^[a-z0-9:;,]*$").matches(c)) return null
        val out = linkedMapOf<String, Set<String>>()
        for (sec in c.split(';')) {
            if (sec.isEmpty()) continue
            val i = sec.indexOf(':')
            if (i <= 0) return null
            out[sec.substring(0, i)] = sec.substring(i + 1).split(',').filter { it.isNotEmpty() }.toSet()
        }
        for (k in listOf("v", "a", "p", "h", "c")) out.getOrPut(k) { emptySet() }
        return out
    }

    fun hz(r: Float): String = String.format(Locale.ROOT, "%.3f", r).trimEnd('0').trimEnd('.')
    fun mode(m: Mode) = "${m.w}x${m.h}@${hz(m.hz)}"
    fun webView(ua: String?): String = ua?.let { Regex("Chrome/([0-9.]+)").find(it)?.groupValues?.get(1) } ?: ""

    /** Full JSON for ZappApp.caps(): only "cap" goes to the server, the rest is for display. */
    fun json(f: Facts): String {
        val modes = f.modes.sortedWith(compareByDescending<Mode> { it.w }.thenByDescending { it.h }.thenBy { it.hz })
            .map { mode(it) }.distinct()
        return buildString {
            append("{\"v\":1,\"cap\":").append(q(compact(f)))
            append(",\"sdk\":").append(f.sdk)
            append(",\"fire\":").append(f.fire)
            append(",\"ram\":").append(f.ramMb)
            append(",\"lowram\":").append(f.lowRam)
            append(",\"wv\":").append(q(webView(f.ua)))
            append(",\"modes\":[").append(modes.joinToString(",") { q(it) }).append(']')
            append(",\"cur\":").append(q(f.cur?.let { mode(it) } ?: ""))
            append(",\"nits\":").append(f.nits)
            append(",\"ch\":").append(f.ch)
            append('}')
        }
    }

    private fun q(s: String) = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch < ' ' -> append(String.format(Locale.ROOT, "\\u%04x", ch.code))
            else -> append(ch)
        }
        append('"')
    }
}

/** Lazy, cached caps JSON: computed on the first call (JavaBridge thread, never the UI thread), then reused. */
class CapsCache(private val compute: () -> String) {
    @Volatile private var v: String? = null
    fun get(): String = v ?: synchronized(this) {
        v ?: (try { compute() } catch (_: Throwable) { Caps.FALLBACK }).also { v = it }
    }
}
