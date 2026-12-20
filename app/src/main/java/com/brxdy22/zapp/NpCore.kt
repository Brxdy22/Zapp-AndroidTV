package com.brxdy22.zapp

import androidx.media3.common.PlaybackException
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Native player: pure parts (no Android views, no Media3; unit-tested on the JVM).
 * Bridge contract: the JSON commands and events shared with the web page (ZappApp.np).
 */
object NpCore {
    const val MAX_CMD = 8192
    const val MAX_PATH = 2048
    const val VER = 10          // ZappApp.npVer(): 2 = audio/text/rep/tracks (APK 0.8.1), 3 = stats event (0.8.2), 4 = night/avdelay (0.8.3), 5 = open.fps + mode.afr (0.8.4), 6 = mode.hout (0.8.5), 7 = live (0.9.0: latencyMax, pos.edge, cmd live), 8 = picture shape (0.9.4: cmd aspect, open.aspect), 9 = real rect (1.4: cmd rect moves / sizes the picture, no reload), 10 = 1.5: open.sub / open.pt / open.afr, cmd warm, stats.zap + stats.live
    const val MAX_TRACKS = 64   // per type in the tracks event
    const val MAX_LABEL = 100
    const val RESUME_PATH = "/api/vod/resume"
    private const val MAX_SAFE = 9007199254740992.0 // 2^53

    /** open.rep: final resume report target (movie/episode). */
    data class Rep(val kind: String, val id: Long, val sid: Long?)

    /** Web -> app command (ZappApp.np(json)). Bad = refused, with a short reason. */
    sealed class Cmd {
        data class Open(
            val path: String, val kind: String, val startMs: Long, val live: Boolean, val latencyMs: Long?,
            val audio: Int?, val text: Int?, val title: String, val fmt: String, val id: Long,
            val rep: Rep? = null,
            val night: String = "off", val avMs: Int = 0, // 0.8.3
            val fps: Float? = null, // 0.8.4: server probe fps (frame-rate match); null = unknown
            val latencyMaxMs: Long? = null, // 0.9.0: live max offset (LiveConfiguration.maxOffsetMs); null = Media3 default
            val aspect: String = "fit", // 0.9.4: picture shape (NpAspect.MODES); missing / unknown -> fit
            val sub: NpSub.Sub? = null, // 1.5: subtitle size + box; null = today's look (m, box)
            val pt: String? = null,     // 1.5: passthrough auto|off from the server; null = not sent (cfg / local)
            val afr: String? = null,    // 1.5: frame-rate match off|vod|all from the server; null = not sent
        ) : Cmd()
        object Play : Cmd()
        object Pause : Cmd()
        data class Seek(val ms: Long) : Cmd()
        object Stop : Cmd()
        object Warm : Cmd()                            // 1.5 (npVer 10): build the player now, no media (hi class only)
        object Live : Cmd()                            // 0.9.0: go to the live point (VOD: ignored)
        data class Audio(val i: Int) : Cmd()
        data class Text(val i: Int?) : Cmd()
        data class Video(val off: Boolean) : Cmd()
        data class Night(val preset: String) : Cmd()   // 0.8.3
        data class AvDelay(val ms: Int) : Cmd()        // 0.8.3
        data class Aspect(val m: String) : Cmd()       // 0.9.4: picture shape now (VOD + live)
        /**
         * 1.4 (npVer 9): picture box. x / y / w / h in the page's CSS px (getBoundingClientRect: viewport space);
         * vw / vh = the viewport size in that same space (innerWidth / innerHeight), 0 = not sent (then CSS px x density).
         * w or h <= 0 (or missing) = full screen ([full]).
         */
        data class Rect(val x: Double, val y: Double, val w: Double, val h: Double, val vw: Double = 0.0, val vh: Double = 0.0) : Cmd() {
            val full: Boolean get() = w <= 0.0 || h <= 0.0
        }
        data class Bad(val why: String) : Cmd()
    }

    private val KINDS = setOf("movie", "episode", "dvr", "live")

    /** Parse one command. Never throws. */
    fun parse(json: String?): Cmd {
        if (json == null || json.isEmpty()) return Cmd.Bad("empty")
        if (json.length > MAX_CMD) return Cmd.Bad("too_long")
        val o = try { JSONObject(json) } catch (_: Exception) { return Cmd.Bad("json") }
        return try {
            when (o.optString("cmd", "")) {
                "open" -> open(o)
                "play" -> Cmd.Play
                "pause" -> Cmd.Pause
                "stop" -> Cmd.Stop
                "live" -> Cmd.Live
                "warm" -> Cmd.Warm
                "seek" -> {
                    val ms = num(o, "ms") ?: return Cmd.Bad("seek_ms")
                    Cmd.Seek(ms.coerceAtLeast(0))
                }
                "audio" -> Cmd.Audio((num(o, "i") ?: return Cmd.Bad("audio_i")).toInt())
                "text" -> Cmd.Text(if (!o.has("i") || o.isNull("i")) null else (num(o, "i") ?: return Cmd.Bad("text_i")).toInt())
                "night" -> {
                    val p = o.opt("preset") as? String
                    if (p != "off" && NpDsp.preset(p) == "off") return Cmd.Bad("night")
                    Cmd.Night(p!!)
                }
                "avdelay" -> Cmd.AvDelay(NpDsp.clampMs(num(o, "ms") ?: return Cmd.Bad("avdelay_ms")))
                "aspect" -> Cmd.Aspect(NpAspect.mode(o.opt("m")) ?: return Cmd.Bad("aspect"))
                "video" -> Cmd.Video(o.optBoolean("off", false))
                "rect" -> rect(o)
                "" -> Cmd.Bad("no_cmd")
                else -> Cmd.Bad("unknown_cmd")
            }
        } catch (_: Exception) { Cmd.Bad("json") }
    }

    /** Largest CSS px value taken (anything past it is clamped; a real page is a few thousand px at most). */
    const val RECT_MAX = 100_000.0

    /**
     * 1.4: cmd rect {x, y, w, h, vw?, vh?}. Missing key = 0; a present key that is not a finite number = Bad("rect").
     * w / h clamped to 0..RECT_MAX, x / y to +-RECT_MAX, vw / vh <= 0 = not sent. {cmd:"rect"} alone = full screen.
     */
    private fun rect(o: JSONObject): Cmd {
        fun d(k: String): Double? {
            if (!o.has(k) || o.isNull(k)) return 0.0
            val v = (o.opt(k) as? Number)?.toDouble() ?: return null
            return if (v.isNaN() || v.isInfinite()) null else v
        }
        val x = d("x") ?: return Cmd.Bad("rect"); val y = d("y") ?: return Cmd.Bad("rect")
        val w = d("w") ?: return Cmd.Bad("rect"); val h = d("h") ?: return Cmd.Bad("rect")
        val vw = d("vw") ?: return Cmd.Bad("rect"); val vh = d("vh") ?: return Cmd.Bad("rect")
        return Cmd.Rect(
            x.coerceIn(-RECT_MAX, RECT_MAX), y.coerceIn(-RECT_MAX, RECT_MAX),
            w.coerceIn(0.0, RECT_MAX), h.coerceIn(0.0, RECT_MAX),
            vw.coerceIn(0.0, RECT_MAX), vh.coerceIn(0.0, RECT_MAX),
        )
    }

    /**
     * 1.4: the picture box in root px [left, top, width, height], or null = full screen (the whole root).
     * Scale per axis = webW / vw (webH / vh) when the page sent its viewport size, else the display density
     * (WebView: 1 CSS px = density px at page scale 1). The WebView's own offset in root is added. The box is clipped to
     * the root and kept at least 2 x 2 px (a box off screen never jumps to full screen). A box within 0.5 % of the
     * root on every edge = null (full, no hairline bars).
     */
    fun rectBox(r: Cmd.Rect?, webL: Int, webT: Int, webW: Int, webH: Int, density: Float, rootW: Int, rootH: Int): IntArray? {
        if (r == null || r.full || rootW <= 0 || rootH <= 0) return null
        val dens = if (density.isNaN() || density.isInfinite() || density <= 0f) 1.0 else density.toDouble()
        val sx = if (r.vw > 0.0 && webW > 0) webW / r.vw else dens
        val sy = if (r.vh > 0.0 && webH > 0) webH / r.vh else dens
        var l = Math.round(webL + r.x * sx).coerceIn(0L, rootW.toLong()).toInt()
        var t = Math.round(webT + r.y * sy).coerceIn(0L, rootH.toLong()).toInt()
        val rr = Math.round(webL + (r.x + r.w) * sx).coerceIn(0L, rootW.toLong()).toInt()
        val bb = Math.round(webT + (r.y + r.h) * sy).coerceIn(0L, rootH.toLong()).toInt()
        var w = rr - l; var h = bb - t
        val ex = maxOf(1, rootW / 200); val ey = maxOf(1, rootH / 200)
        if (l <= ex && t <= ey && rootW - rr <= ex && rootH - bb <= ey) return null
        if (w < 2) { w = 2; l = l.coerceAtMost(rootW - 2).coerceAtLeast(0) }
        if (h < 2) { h = 2; t = t.coerceAtMost(rootH - 2).coerceAtLeast(0) }
        return intArrayOf(l, t, w, h)
    }

    private fun open(o: JSONObject): Cmd {
        val path = o.opt("path") as? String ?: return Cmd.Bad("path")
        if (!pathOk(path)) return Cmd.Bad("path")
        val kind = o.optString("kind", "movie")
        if (kind !in KINDS) return Cmd.Bad("kind")
        val fmt = when (val f = o.optString("fmt", "")) {
            "hls", "file" -> f
            "" -> if (path.substringBefore('?').endsWith(".m3u8")) "hls" else "file"
            else -> return Cmd.Bad("fmt")
        }
        fun optInt(k: String): Int? = if (!o.has(k) || o.isNull(k)) null else num(o, k)?.toInt()
        val lat = if (!o.has("latency") || o.isNull("latency")) null else num(o, "latency")?.coerceIn(0, 120_000)
        return Cmd.Open(
            path = path, kind = kind,
            startMs = (num(o, "startMs") ?: 0L).coerceAtLeast(0),
            live = o.optBoolean("live", kind == "live"),
            latencyMs = lat,
            audio = optInt("audio"), text = optInt("text"),
            title = o.optString("title", "").take(200),
            fmt = fmt, id = num(o, "id") ?: 0L,
            rep = rep(o.opt("rep")),
            night = NpDsp.preset(o.opt("night") as? String),
            avMs = NpDsp.clampMs(if (!o.has("avdelay") || o.isNull("avdelay")) 0L else num(o, "avdelay") ?: 0L),
            fps = fps(o.opt("fps")),
            latencyMaxMs = latencyMax(o.opt("latencyMax"), lat),
            aspect = NpAspect.mode(o.opt("aspect")) ?: "fit",
            sub = NpSub.parse(o.opt("sub")),
            pt = pt(o.opt("pt")), afr = afr(o.opt("afr")),
        )
    }

    /** 1.5: passthrough value from open / server config: "auto" | "off", anything else null (not set). */
    fun pt(v: Any?): String? = (v as? String)?.takeIf { it == "auto" || it == "off" }

    /** 1.5: frame-rate match value from open / server config: "off" | "vod" | "all", anything else null (not set). */
    fun afr(v: Any?): String? = (v as? String)?.takeIf { it == "off" || it == "vod" || it == "all" }

    /** 1.5: passthrough off for this open. Precedence: open.pt, then server config (/me cache), then the local setting. */
    fun ptOffFor(open: String?, cfg: String?, local: Boolean): Boolean = (pt(open) ?: pt(cfg))?.let { it == "off" } ?: local

    /** 1.5: frame-rate match setting for this open. Precedence: open.afr, then server config, then local (NpAfr.setting). */
    fun afrFor(open: String?, cfg: String?, local: String?): String = afr(open) ?: afr(cfg) ?: NpAfr.setting(local)

    /**
     * 0.9.0: open.latencyMax (live max offset ms). A finite number 0 < v <= 120000 and not below the target
     * (latency) -> v; anything else (missing, null, string, 0, NaN, below target) -> null = ignored.
     */
    fun latencyMax(v: Any?, target: Long?): Long? {
        val d = (v as? Number)?.toDouble() ?: return null
        if (d.isNaN() || d.isInfinite() || d <= 0.0 || d > 120_000.0) return null
        val ms = d.toLong()
        return if (target != null && ms < target) null else ms
    }

    /** open.fps: a number 1 < fps <= 200 (e.g. 23.976); anything else (missing, null, string, 0, NaN) -> null. */
    fun fps(v: Any?): Float? {
        val d = (v as? Number)?.toDouble() ?: return null
        return if (d > 1.0 && d <= 200.0) d.toFloat() else null
    }

    /** 0.8.3: `mode.fx`: "" no effect asked; "na" asked but the audio is a bitstream; "pcm" running on PCM. */
    fun fxState(want: Boolean, audio: String): String = when {
        !want -> ""
        audio.startsWith("pass:") -> "na"
        audio == "pcm" -> "pcm"
        else -> ""
    }

    /**
     * 0.8.5: `mode.hout` = what the TV really shows: dv | hdr10 | hlg | sdr | tonemap (the display does not
     * take that HDR type: box / TV maps it) | "" (unknown: display not readable). content = mode.hdr (Format);
     * base = the DV stream's base layer format (from its colorInfo; "" = HDR10, the usual 8.1); dvDec = the video
     * decoder in use is a Dolby Vision decoder (else Media3 fell back to the HEVC / AVC / AV1 base layer);
     * disp = display HDR types now (Caps names; null = unknown); force = Android 14 HDR output forced by the
     * user ("sdr" / "hdr10" / ...; null = not forced).
     */
    fun hdrOut(content: String, base: String, dvDec: Boolean, disp: Set<String>?, force: String?): String {
        val eff = if (content == "dv" && !dvDec) base.ifEmpty { "hdr10" } else content
        if (eff != "dv" && eff != "hdr10" && eff != "hlg") return "sdr"
        if (force != null) return if (force == "sdr") "tonemap" else force
        disp ?: return ""
        return when (eff) {
            "dv" -> if ("dv" in disp) "dv" else "tonemap"
            "hdr10" -> if ("hdr10" in disp || "hdr10p" in disp) "hdr10" else "tonemap"
            else -> if ("hlg" in disp) "hlg" else "tonemap"
        }
    }

    /** 0.8.3: refuse passthrough (decode to PCM) only when a decoder exists and night/A-V/setting Off/latched asks. */
    fun forcePcm(latch: Boolean, fxWant: Boolean, ptOff: Boolean, decodable: Boolean): Boolean =
        decodable && (latch || fxWant || ptOff)

    /** 0.8.3: prefs `pt` -> setting Off (decode)? Anything but "off" = Auto (default). */
    fun ptOff(v: String?): Boolean = v == "off"

    /** open.rep: {kind movie|episode, id positive int < 2^53, sid null|positive int}; any bad shape -> null. */
    fun rep(v: Any?): Rep? {
        val o = v as? JSONObject ?: return null
        val kind = o.opt("kind") as? String ?: return null
        if (kind != "movie" && kind != "episode") return null
        val id = posInt(o.opt("id")) ?: return null
        val sid = if (!o.has("sid") || o.isNull("sid")) null else posInt(o.opt("sid")) ?: return null
        return Rep(kind, id, sid)
    }

    private fun posInt(v: Any?): Long? {
        val n = v as? Number ?: return null
        val d = n.toDouble()
        if (d.isNaN() || d.isInfinite() || d < 1 || d >= MAX_SAFE || d != Math.floor(d)) return null
        return d.toLong()
    }

    /**
     * Body of the final POST /api/vod/resume (onStop), or null when it must not be sent:
     * seconds rounded; only dur > 0 and 0 < pos <= dur. Field order fixed: kind,id,sid,pos,dur,ev.
     */
    fun resumeBody(r: Rep?, posMs: Long, durMs: Long): String? {
        if (r == null || posMs < 0 || durMs <= 0) return null
        val pos = Math.round(posMs / 1000.0); val dur = Math.round(durMs / 1000.0)
        if (dur <= 0 || pos <= 0 || pos > dur) return null
        return "{\"kind\":${NpEv.q(r.kind)},\"id\":${r.id},\"sid\":${r.sid ?: "null"},\"pos\":$pos,\"dur\":$dur,\"ev\":\"stop\"}"
    }

    /** One track as Media3 gives it (type 'a' audio, 't' text, else ignored), with its group/track position. */
    data class Trk(
        val type: Char, val group: Int, val track: Int, val lang: String?, val label: String?, val mime: String?,
        val ch: Int, val def: Boolean, val forced: Boolean, val sel: Boolean, val ok: Boolean,
    )

    /** Tracks.groups order flattened per type: list index = Exo index. Lang ""/und -> "", label max 100, max 64 each. */
    fun flatten(all: List<Trk>): Pair<List<Trk>, List<Trk>> {
        fun norm(t: Trk) = t.copy(
            lang = t.lang?.takeUnless { it.isBlank() || it.equals("und", true) }.orEmpty(),
            label = t.label.orEmpty().take(MAX_LABEL), mime = t.mime.orEmpty(), ch = if (t.ch > 0) t.ch else -1,
        )
        return all.filter { it.type == 'a' }.take(MAX_TRACKS).map(::norm) to all.filter { it.type == 't' }.take(MAX_TRACKS).map(::norm)
    }

    /** A JSON number (int or double) as Long; null if missing or not a finite number. */
    private fun num(o: JSONObject, k: String): Long? {
        val v = o.opt(k) as? Number ?: return null
        val d = v.toDouble()
        if (d.isNaN() || d.isInfinite()) return null
        return d.toLong()
    }

    /**
     * A server path the web may hand over: "/api/..." only, printable ASCII, no scheme / host / backslash /
     * fragment / "..", max 2048. Full URLs, "//host" and tokens in other shapes never pass.
     */
    fun pathOk(p: String): Boolean {
        if (p.length > MAX_PATH || !p.startsWith("/api/")) return false
        if (p.any { it.code < 0x21 || it.code > 0x7e || it == '\\' || it == '#' }) return false
        val path = p.substringBefore('?')
        if (path.contains("//") || path.split('/').any { it == ".." || it == "." }) return false
        val q = p.substringAfter('?', "")
        if (Regex("(^|&)(dt|st|token)=").containsMatchIn(q)) return false // no token in the URL: Bearer only
        return true
    }

    /** Server base the native player may use: https + a host name (never an IP literal / LAN IP:port). */
    fun baseOk(base: String?): Boolean {
        val b = Nav.parseServer(base) ?: return false
        if (!b.startsWith("https://")) return false
        val host = try { URI(b).host } catch (_: Exception) { return false } ?: return false
        if (host.startsWith("[") || host.contains(':')) return false // IPv6 literal
        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)) return false // IPv4 literal
        return host.contains('.') || host == "localhost"
    }

    /** Full URL for a web path, or null (refused). */
    fun resolve(base: String?, path: String): String? {
        if (!baseOk(base) || !pathOk(path)) return null
        val b = Nav.parseServer(base)!!
        val u = b + path
        return if (Nav.sameOrigin(b, u)) u else null
    }

    /** DataSource gate: may this URL be fetched, with Bearer + X-Zapp-App? Only the https Zapp origin. */
    fun allowed(base: String?, url: String?): Boolean = baseOk(base) && Nav.sameOrigin(Nav.parseServer(base)!!, url)
}

/** Native failures (24 h window): 3 -> native off on this device until the user turns it on again. */
object NpFails {
    const val WINDOW = 24 * 3600_000L
    const val LIMIT = 3

    private fun list(stored: String?, now: Long): List<Long> =
        stored.orEmpty().split(',').mapNotNull { it.toLongOrNull() }.filter { it in (now - WINDOW + 1)..now }

    /** Stored string after one more failure at now (only the last LIMIT inside the window are kept). */
    fun add(stored: String?, now: Long): String = (list(stored, now) + now).takeLast(LIMIT).joinToString(",")

    fun count(stored: String?, now: Long): Int = list(stored, now).size

    fun tripped(stored: String?, now: Long): Boolean = count(stored, now) >= LIMIT

    /** Media3 PlaybackException.errorCode -> our short code (web contract; http / origin come from the cause chain). */
    fun code(n: Int): String = when {
        n == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> "behind_live"
        n == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            n == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "network"
        n in 2000..2999 -> "source"
        n in 3000..3999 -> "parse"
        n == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            n == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "unsupported"
        n in 4000..4999 -> "decoder"
        n in 5000..5999 -> "audio"
        n in 6000..6999 -> "unsupported"
        else -> "unknown"
    }

    /** Our codes that are never the engine's fault (server / network / stream / recovery). */
    private val SRC_CODES = setOf("http", "network", "source", "parse", "origin", "disabled", "behind_live", "stuck", "provider_down", "try_another")
    /** Our codes that are engine / device faults when nothing else says otherwise. */
    private val ENGINE_CODES = setOf("decoder", "unsupported", "audio", "unknown")
    /** DRM answers that come from the content / licence server, not the device. */
    private val DRM_SRC = setOf("ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED", "ERROR_CODE_DRM_CONTENT_ERROR", "ERROR_CODE_DRM_LICENSE_EXPIRED")

    /**
     * 0.9.3: does this failure count for the 3-in-24 h auto-off? Only real engine / device faults (decoder init or
     * format unsupported, audio sink, renderer / video frame processing, unexpected Media3 errors). Never: HTTP 4xx/5xx
     * and any other network / IO error (ERROR_CODE_IO_*, an IOException anywhere in the cause chain = [io]), parse
     * errors (empty / truncated stream), behind live window, stuck, refused origin, and anything on an item where the
     * server sent no data or a load already failed ([noData]). [code] = our short code, [name] = Media3 errorCodeName.
     */
    fun counts(code: String, name: String = "", io: Boolean = false, noData: Boolean = false): Boolean {
        if (io || noData || code in SRC_CODES) return false
        return when {
            name.startsWith("ERROR_CODE_IO_") || name.startsWith("ERROR_CODE_PARSING_") -> false
            name == "ERROR_CODE_BEHIND_LIVE_WINDOW" || name == "ERROR_CODE_REMOTE_ERROR" || name in DRM_SRC -> false
            name == "ERROR_CODE_DECODING_RESOURCES_RECLAIMED" -> false // another app took the codec: transient
            name.startsWith("ERROR_CODE_DECOD") || name.startsWith("ERROR_CODE_AUDIO_TRACK_") ||
                name.startsWith("ERROR_CODE_VIDEO_FRAME_PROCESS") || name.startsWith("ERROR_CODE_DRM_") -> true
            else -> code in ENGINE_CODES
        }
    }
}

/** App -> web event JSON (window.zappNP.ev). Field order fixed; numbers plain; ms everywhere. */
object NpEv {
    fun state(ev: String, id: Long) = "{\"ev\":${q(ev)},\"id\":$id}"

    fun ready(id: Long, dur: Long, live: Boolean) = "{\"ev\":\"ready\",\"id\":$id,\"dur\":$dur,\"live\":$live}"

    fun error(id: Long, code: String, http: Int, body: String, first: Boolean, off: Boolean, name: String, msg: String = "", ask: Boolean = false) =
        "{\"ev\":\"error\",\"id\":$id,\"code\":${q(code)},\"http\":$http,\"body\":${q(body.take(500))}," +
            "\"first\":$first,\"off\":$off,\"name\":${q(name.take(80))}" +
            (if (msg.isEmpty()) "" else ",\"msg\":${q(msg.take(200))}") + (if (ask) ",\"ask\":true" else "") + "}"

    fun size(id: Long, w: Int, h: Int, par: Float) = "{\"ev\":\"size\",\"id\":$id,\"w\":$w,\"h\":$h,\"par\":${f3(par)}}"

    fun mode(id: Long, fps: Float, hdr: String, audio: String, vcodec: String, acodec: String, dec: String, adec: String, fx: String = "", afr: String = "", hout: String = "") =
        "{\"ev\":\"mode\",\"id\":$id,\"fps\":${f3(fps)},\"hdr\":${q(hdr)},\"audio\":${q(audio)}," +
            "\"vcodec\":${q(vcodec)},\"acodec\":${q(acodec)},\"dec\":${q(dec)},\"adec\":${q(adec)},\"fx\":${q(fx)},\"afr\":${q(afr)},\"hout\":${q(hout)}}"

    /** 0.9.0: `edge` appended = live point (window default position ms) on live, -1 on VOD. */
    fun pos(id: Long, pos: Long, dur: Long, seekStart: Long, seekEnd: Long, rate: Float, at: Long, buf: Long, edge: Long = -1) =
        "{\"ev\":\"pos\",\"id\":$id,\"pos\":$pos,\"dur\":$dur,\"seekStart\":$seekStart,\"seekEnd\":$seekEnd," +
            "\"rate\":${f3(rate)},\"at\":$at,\"buf\":$buf,\"edge\":$edge}"

    /** tracks event; lists already flattened (NpCore.flatten). Audio: lang,label,mime,ch,def,sel,ok; text: lang,label,mime,def,forced,sel,ok. */
    fun tracks(id: Long, audio: List<NpCore.Trk>, text: List<NpCore.Trk>) = buildString {
        append("{\"ev\":\"tracks\",\"id\":").append(id).append(",\"audio\":[")
        audio.take(NpCore.MAX_TRACKS).forEachIndexed { i, t ->
            if (i > 0) append(',')
            append("{\"lang\":").append(q(t.lang.orEmpty())).append(",\"label\":").append(q(t.label.orEmpty().take(NpCore.MAX_LABEL)))
                .append(",\"mime\":").append(q(t.mime.orEmpty())).append(",\"ch\":").append(if (t.ch > 0) t.ch else -1)
                .append(",\"def\":").append(t.def).append(",\"sel\":").append(t.sel).append(",\"ok\":").append(t.ok).append('}')
        }
        append("],\"text\":[")
        text.take(NpCore.MAX_TRACKS).forEachIndexed { i, t ->
            if (i > 0) append(',')
            append("{\"lang\":").append(q(t.lang.orEmpty())).append(",\"label\":").append(q(t.label.orEmpty().take(NpCore.MAX_LABEL)))
                .append(",\"mime\":").append(q(t.mime.orEmpty())).append(",\"def\":").append(t.def)
                .append(",\"forced\":").append(t.forced).append(",\"sel\":").append(t.sel).append(",\"ok\":").append(t.ok).append('}')
        }
        append("]}")
    }

    /** 0.8.2: per-play metrics: n stalls, ms stalled, ff = ms open -> first frame (-1 none yet), cls = buffer class. */
    /** 0.9.4: `au` appended only when this play had audio trouble (NpAudioLog.statsJson: under, sink, codec counts). */
    /** 1.5: `live` + `zap` (NpZap.statsJson: keep, pl, seg, vinit, ready) appended when given (first-frame metric). */
    fun stats(id: Long, n: Int, ms: Long, ff: Long, cls: String, au: String = "", zap: String = "", live: Boolean? = null) =
        "{\"ev\":\"stats\",\"id\":$id,\"n\":$n,\"ms\":$ms,\"ff\":$ff,\"cls\":${q(cls)}" +
            (if (live == null) "" else ",\"live\":$live") + (if (zap.isEmpty()) "" else ",\"zap\":$zap") +
            (if (au.isEmpty()) "}" else ",\"au\":$au}")

    fun stopped(id: Long, why: String) = "{\"ev\":\"stopped\",\"id\":$id,\"why\":${q(why)}}"

    /** Reply of ZappApp.np(): {"ok":true} or {"ok":false,"err":"..."}. */
    fun reply(err: String?) = if (err == null) "{\"ok\":true}" else "{\"ok\":false,\"err\":${q(err)}}"

    /** The JS run in the page for one event: the JSON is passed as a string (web JSON.parse-s it). */
    fun js(json: String) = "window.zappNP&&window.zappNP.ev(${q(json)})"

    /** Number with at most 3 decimals, trailing zeros cut; NaN / unknown -> 0. */
    fun f3(v: Float): String {
        if (v.isNaN() || v.isInfinite() || v <= 0f) return "0"
        return String.format(Locale.ROOT, "%.3f", v).trimEnd('0').trimEnd('.')
    }

    /** JSON string literal; also escapes U+2028/2029 (safe inside a JS source string). */
    fun q(s: String) = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch < ' ' || ch == '\u2028' || ch == '\u2029' || ch == '<' -> append(String.format(Locale.ROOT, "\\u%04x", ch.code))
            else -> append(ch)
        }
        append('"')
    }
}

/**
 * 0.8.2: engine choice + buffer size per RAM class. Pure, JVM-tested.
 * Native is the main player: unset pref = Native; an explicit choice (Web or Native, or the 3-in-24 h auto-off
 * which writes false) is kept. Still needs the https Zapp hostname (checked by the caller with NpCore.baseOk).
 */
object NpPref {
    /** stored = prefs "np" when the key exists, else null (never chosen). */
    fun wanted(stored: Boolean?): Boolean = stored ?: true
}

/**
 * DefaultLoadControl sizes. RAM of the tested TVs: Sony 2.26 GB, onn 1.88 GB, Fire Stick 4K 1.26 GB.
 * hi (>= 1.7 GB and not lowRam: Sony, onn): 45/60 s, 64 MB (bytes cap first: 64 MB = 60 s at ~8.5 Mbit/s,
 * ~13-20 s of 25-40 Mbit/s 4K, so a 4K remux never holds more than 64 MB). lo (Fire, any lowRam device):
 * 20/30 s, 48 MB (0.8.0 sizes). Start after 750 ms, 1.5 s after a rebuffer (no stall / play / stall loop).
 */
object NpBuf {
    const val HI_MEM = 1_700_000_000L // bytes; gap between Fire (1.26 GB) and onn (1.88 GB)
    data class Plan(val cls: String, val minMs: Int, val maxMs: Int, val playMs: Int, val rebufMs: Int, val bytes: Int)
    val HI = Plan("hi", 45_000, 60_000, 750, 1_500, 64 * 1024 * 1024)
    val LO = Plan("lo", 20_000, 30_000, 750, 1_500, 48 * 1024 * 1024)
    fun plan(totalMem: Long, lowRam: Boolean): Plan = if (!lowRam && totalMem >= HI_MEM) HI else LO

    /**
     * 0.9.0 live sizes: 10 s / 15 s ahead (server keeps the rest in its tmpfs; rewind reloads), 24 MB (hi) /
     * 16 MB (lo). Class name kept (stats `cls`). Back buffer 0 for both.
     * 0.9.6 (zap): live start after 500 ms buffered (was 750; floor LIVE_MIN_START_US stays), 1.5 s after a rebuffer
     * (unchanged). The server's first playlist holds a 4-12 s backlog, so the start point has data ready at once.
     */
    val LIVE_HI = Plan("hi", 10_000, 15_000, 500, 1_500, 24 * 1024 * 1024)
    val LIVE_LO = Plan("lo", 10_000, 15_000, 500, 1_500, 16 * 1024 * 1024)

    /** Sizes for the current item: VOD = the RAM class plan unchanged; live = the live plan of that class. */
    fun forItem(vod: Plan, live: Boolean): Plan = if (!live) vod else if (vod.cls == "hi") LIVE_HI else LIVE_LO

    const val UNSET = Long.MIN_VALUE + 1 // = Media3 C.TIME_UNSET
    const val LIVE_MIN_START_US = 250_000L // 0.9.2: live start / restart needs at least this much buffered (or bytes)

    /**
     * DefaultLoadControl.shouldContinueLoading (Media3 1.11, prioritizeTimeOverSizeThresholds false) for a plan:
     * below min -> load unless the byte target is reached; at max or byte target -> stop; between -> keep [was].
     */
    fun keepLoading(p: Plan, bufferedUs: Long, speed: Float, bytes: Int, was: Boolean): Boolean {
        val reached = bytes >= p.bytes
        val maxUs = p.maxMs * 1000L
        var minUs = p.minMs * 1000L
        if (speed > 1f) minUs = minOf(Math.round(minUs.toDouble() * speed), maxUs)
        minUs = maxOf(minUs, 500_000L)
        return when {
            bufferedUs < minUs -> !reached
            bufferedUs >= maxUs || reached -> false
            else -> was
        }
    }

    /** DefaultLoadControl.shouldStartPlayback for a plan (bufferedUs = media time; live: at most half the target offset). */
    fun startPlay(p: Plan, bufferedUs: Long, speed: Float, rebuffering: Boolean, liveOffsetUs: Long, bytes: Int): Boolean {
        val buffered = if (speed == 1f || speed <= 0f) bufferedUs else Math.round(bufferedUs.toDouble() / speed)
        var minUs = (if (rebuffering) p.rebufMs else p.playMs) * 1000L
        // 0.9.2: live floor. A seek near / past the live point makes Media3's target offset ~0 (or < 0); half of it
        // allowed READY with nothing buffered -> READY / BUFFERING many times a second. Targets >= 0.5 s unchanged.
        if (liveOffsetUs != UNSET) minUs = maxOf(minOf(liveOffsetUs / 2, minUs), LIVE_MIN_START_US)
        return minUs <= 0 || buffered >= minUs || bytes >= p.bytes
    }
}

/**
 * 0.9.0 live rules. Pure, JVM-tested. Times = elapsedRealtime ms; last = time of the previous recovery on this
 * open (null = none yet).
 */
object NpLive {
    const val BEHIND_GAP = 10_000L  // behind-live-window self recovery at most once per 10 s
    const val RECOVER_GAP = 30_000L // codec change / failover silent re-prepare at most once per 30 s
    private val RECOVER_CODES = setOf("decoder", "parse", "audio", "unsupported")

    /**
     * 0.9.6 (zap): keep the decoders for this open (clearMediaItems, no stop) = live -> live while the player is
     * prepared, the last open is still active and no error is pending. Else the full stop as before (VOD, first
     * open, after Back / error / idle).
     */
    fun keepDecoders(newLive: Boolean, curLive: Boolean, active: Boolean, idle: Boolean, err: Boolean): Boolean =
        newLive && curLive && active && !idle && !err

    /** Behind the live window: true = recover silently (seek to the live point + prepare); false = error behind_live. */
    fun behindRetry(last: Long?, now: Long): Boolean = last == null || now - last >= BEHIND_GAP

    /** Error after the first frame on live (codec change / failover): true = one silent re-prepare at the live point. */
    fun codecRetry(live: Boolean, firstFrame: Boolean, code: String, last: Long?, now: Long): Boolean =
        live && firstFrame && code in RECOVER_CODES && (last == null || now - last >= RECOVER_GAP)

    /**
     * seek{ms} on live = window ms clamped to [0, live point]. 0.9.2: the upper bound is the live point ([edge] =
     * window default position) when known, not the window end: past it the player sits at the end of the playlist
     * with nothing to buffer (Media3 target offset ~0, constant stalls). edge < 0 -> seekEnd; both < 0 -> only >= 0.
     */
    fun clampSeek(ms: Long, seekEnd: Long, edge: Long = -1): Long {
        val hi = if (edge >= 0) (if (seekEnd >= 0) minOf(edge, seekEnd) else edge) else seekEnd
        return if (hi < 0) ms.coerceAtLeast(0) else ms.coerceIn(0, hi)
    }
}

/**
 * Per-play stall metrics (0.8.2): time to first frame, stall count (buffering after the first frame while
 * playWhenReady and not seeking) and total stall time. All times ms on one monotonic clock.
 */
class NpStats {
    companion object { const val MERGE_MS = 1_000L } // 0.9.2: buffering again within 1 s of READY = same stall
    private var openAt = 0L
    private var startAt = 0L
    var ff = -1L; private set
    var n = 0; private set
    private var done = 0L
    private var since = 0L // stall start, 0 = not stalled
    private var endAt = 0L // 0.9.2: end of the last stall by READY (0 = none / ended by pause, seek, stop)
    private var reopened = false

    fun open(now: Long) { openAt = now; ff = -1; n = 0; done = 0; since = 0; endAt = 0; reopened = false }
    /** true = first frame now (once). */
    fun firstFrame(now: Long): Boolean { if (ff >= 0) return false; ff = (now - openAt).coerceAtLeast(0); return true }
    /** Buffering began; true = a new stall counted. Before the first frame or while seeking = start-up, not a stall. */
    fun waiting(now: Long, seeking: Boolean): Boolean {
        if (ff < 0 || seeking || since > 0) return false
        if (endAt > 0 && now - endAt < MERGE_MS) {
            // 0.9.2: buffering again right after a READY (READY / BUFFERING flapping on a stuck stream, ~25 / s):
            // the same stall goes on (the short READY counts as stalled), no new count, no event
            since = startAt; done -= (endAt - startAt).coerceAtLeast(0); endAt = 0; reopened = true; return false
        }
        since = now.coerceAtLeast(1); startAt = since; endAt = 0; reopened = false; n++; return true
    }
    /**
     * Playing again (READY: [hard] false) or paused / stopped / seek ([hard] true): true = a stall ended now and the
     * web should hear it (a reopened stall's end is silent: one event pair per stall, also while it flaps).
     */
    fun resumed(now: Long, hard: Boolean = false): Boolean {
        if (since == 0L) { if (hard) endAt = 0; return false }
        done += (now - since).coerceAtLeast(0); since = 0; endAt = if (hard) 0 else now.coerceAtLeast(1)
        val tell = !reopened; reopened = false; return tell
    }
    fun stalledMs(now: Long): Long = done + if (since > 0) (now - since).coerceAtLeast(0) else 0
}

/**
 * 0.9.2 live stuck watch (pure, JVM-tested). Media3 can sit "ready" / flapping READY-BUFFERING with a frozen
 * position while the live window keeps growing (seen after an upstream gap + server ffmpeg restart / discontinuity):
 * no error ever comes. Fed every [NpStuck.EVERY_MS] while a live item should play. No position progress for
 * [STUCK_MS]: first [Act.RECOVER] (back to the live point, silent), again within [RETRY_GAP] -> [Act.FAIL] (error
 * `stuck`: the web reopens native, then uses the web player). A healthy stream moves every check: never acts.
 */
class NpStuck {
    enum class Act { NONE, RECOVER, NEXT, FAIL } // 1.5.1: NEXT = one more server-side next-source try before FAIL
    companion object {
        const val EVERY_MS = 2_000L
        const val STUCK_MS = 15_000L
        const val MOVE_MS = 500L      // progress = position moved at least this much since the mark
        const val RETRY_GAP = 60_000L // a second stuck within this after a recovery = fail
    }
    private var markPos = -1L
    private var markAt = 0L
    private var recAt = -1L
    private var nextTried = false

    /** New play: forget everything. */
    fun open() { markPos = -1; markAt = 0; recAt = -1; nextTried = false }
    /** Seek / live / paused / not watched: start the clock again from here. */
    fun reset(now: Long, pos: Long) { markPos = pos; markAt = now }

    /** [watch] = live, active, after the first frame, playWhenReady, no AFR hold, not idle / ended. */
    fun check(now: Long, pos: Long, watch: Boolean): Act {
        if (!watch || markPos < 0 || pos < 0 || kotlin.math.abs(pos - markPos) >= MOVE_MS) { reset(now, pos); return Act.NONE }
        if (now - markAt < STUCK_MS) return Act.NONE
        reset(now, pos)
        val again = recAt >= 0 && now - recAt < RETRY_GAP
        recAt = now
        if (!again) return Act.RECOVER
        if (!nextTried) { nextTried = true; return Act.NEXT } // 1.5.1: 2nd stuck in 60 s: ask for the next source first
        return Act.FAIL
    }
}

/**
 * 0.9.6 (zap): load retries on a live item before its first frame. Media3 default waits 0, 1, 2, 3 s (3 retries,
 * ~3 s); here 0, 250, 500, 1000, 1000 ms (5 retries, ~2.75 s): a one-off hiccup at start costs less, the total
 * patience before an error stays about the same. After the first frame (and on VOD): Media3 default. Fatal errors
 * (Media3's non-retriable list) stay fatal.
 */
object NpRetry {
    const val START_RETRIES = 5
    /** Delay before retry number [errorCount] (1-based) while a live item starts. */
    fun startDelayMs(errorCount: Int): Long = when {
        errorCount <= 1 -> 0L
        errorCount == 2 -> 250L
        errorCount == 3 -> 500L
        else -> 1_000L
    }
}

/**
 * 0.9.6 (zap): start timeline of one open, ms after `open` (-1 = not yet). pl = first playlist loaded, seg = first
 * media segment loaded, vinit = video decoder created (-1 = decoder kept from the last channel), ready, ff = first
 * frame. keep = this zap kept the decoders (no player stop). Test aid `state.zap` + one logcat line (tag ZappZap).
 */
class NpZap {
    private var at = 0L
    var keep = false; private set
    var pl = -1L; private set
    var seg = -1L; private set
    var vinit = -1L; private set
    var ready = -1L; private set
    var ff = -1L; private set

    fun open(now: Long, keep: Boolean) { at = now; this.keep = keep; pl = -1; seg = -1; vinit = -1; ready = -1; ff = -1 }
    private fun d(now: Long) = (now - at).coerceAtLeast(0)
    fun playlist(now: Long) { if (pl < 0) pl = d(now) }
    fun segment(now: Long) { if (seg < 0) seg = d(now) }
    fun decoder(now: Long) { if (vinit < 0 && ff < 0) vinit = d(now) }
    fun ready(now: Long) { if (ready < 0) ready = d(now) }
    /** true = first frame now (once). */
    fun frame(now: Long): Boolean { if (ff >= 0) return false; ff = d(now); return true }

    fun json(): String = "{\"keep\":$keep,\"pl\":$pl,\"seg\":$seg,\"vinit\":$vinit,\"ready\":$ready,\"ff\":$ff}"

    /** 1.5: the `stats.zap` object (ff is already top-level in stats). */
    fun statsJson(): String = "{\"keep\":$keep,\"pl\":$pl,\"seg\":$seg,\"vinit\":$vinit,\"ready\":$ready}"
}

/**
 * 1.5 (npVer 10): subtitle look per open (web sends open.sub {size, bg}). size s|m|l|xl = 0.8 / 1 / 1.25 / 1.5 x
 * the Media3 default fraction; bg true = white on a ~60 % black box (the look before 1.5), false = no box + black
 * outline. Missing / bad = today's look (m, box). Pure, JVM-tested.
 */
object NpSub {
    const val BASE = 0.0533f // = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION (media3-ui)
    const val EDGE_NONE = 0     // CaptionStyleCompat.EDGE_TYPE_NONE
    const val EDGE_OUTLINE = 1  // CaptionStyleCompat.EDGE_TYPE_OUTLINE
    const val WHITE = -0x1                 // 0xFFFFFFFF
    const val BLACK = -0x1000000           // 0xFF000000
    const val BOX = -0x67000000            // 0x99000000 (~60 % black)
    const val CLEAR = 0

    data class Sub(val size: String, val bg: Boolean)
    /** fg, background, window, edge type, edge colour: maps 1:1 to CaptionStyleCompat. */
    data class Style(val fg: Int, val bg: Int, val window: Int, val edge: Int, val edgeColor: Int)

    private val SIZES = mapOf("s" to 0.8f, "m" to 1f, "l" to 1.25f, "xl" to 1.5f)
    val BOXED = Style(WHITE, BOX, CLEAR, EDGE_NONE, CLEAR)
    val OUTLINED = Style(WHITE, CLEAR, CLEAR, EDGE_OUTLINE, BLACK)

    /** open.sub: an object -> Sub (bad size -> m, non-boolean bg -> true); anything else null. */
    fun parse(v: Any?): Sub? {
        val o = v as? JSONObject ?: return null
        val size = (o.opt("size") as? String)?.takeIf { it in SIZES } ?: "m"
        val bg = o.opt("bg") as? Boolean ?: true
        return Sub(size, bg)
    }

    fun fraction(size: String?): Float = BASE * (SIZES[size] ?: 1f)

    fun style(bg: Boolean?): Style = if (bg == false) OUTLINED else BOXED
}

/**
 * 1.5 (npVer 10): keep a warm player (ExoPlayer + views, no media) so the first open skips the build. Only on the
 * hi RAM class (Sony, onn) with no low-RAM flag, no system low-memory state and enough free RAM; lo class (Fire,
 * any lowRam device) never keeps one. A trim at RUNNING_LOW or worse drops it. Pure, JVM-tested.
 */
object NpWarm {
    const val MIN_AVAIL = 400_000_000L // bytes free RAM needed to build / keep a warm player
    const val TRIM_DROP = 10           // ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW: at or above -> release warm

    fun ok(cls: String, lowRam: Boolean, availMem: Long, lowMemory: Boolean): Boolean =
        cls == "hi" && !lowRam && !lowMemory && availMem >= MIN_AVAIL

    fun dropOnTrim(level: Int): Boolean = level >= TRIM_DROP
}

/**
 * 1.5.1: server answers on a failed start (TV_CONTRACT). Body `{"code":"provider_down"|...,"message":..,"hint":{"code":"try_another"}}`:
 * [code] = "provider_down" / "try_another" (hint present) or null; [message] = server text for the user; [ask] = true when
 * the user hand-picked a source that failed: the web must ASK "Try another source?" (never switch silently).
 */
object NpServerErr {
    data class Info(val code: String, val message: String, val ask: Boolean)
    fun parse(body: String?): Info? {
        if (body.isNullOrBlank() || body[0] != '{') return null
        return try {
            val o = JSONObject(body)
            val hint = o.optJSONObject("hint")?.optString("code") == "try_another"
            val c = o.optString("code")
            if (c != "provider_down" && !hint) null
            else Info(if (hint) "try_another" else c, o.optString("message", ""), hint)
        } catch (_: Exception) { null }
    }
}

/**
 * 1.5.1 adaptive live buffer. Each stall (not start-up) adds [STEP_MS] of extra live offset / buffer, up to the RAM
 * class cap; [DECAY_EVERY_MS] of stable play takes one step back. Start stays fast: extra 0 until a stall. Pure.
 */
class NpAdapt(private val cap: Long) {
    companion object {
        const val STEP_MS = 3_000L
        const val DECAY_EVERY_MS = 180_000L
        const val CAP_HI = 12_000L // >= 1.7 GB
        const val CAP_LO = 6_000L  // 1.3 GB Fire / lowRam: bytes cap (16 MB) stays, so time stays small
        fun forCls(cls: String) = NpAdapt(if (cls == "hi") CAP_HI else CAP_LO)
    }
    @Volatile var extraMs = 0L; private set
    private var okAt = 0L // start of the current stable stretch (0 = none)
    fun onStall(now: Long) { extraMs = minOf(cap, extraMs + STEP_MS); okAt = now }
    /** Call on every playing tick; false stall-free time decays. */
    fun onStable(now: Long) {
        if (extraMs == 0L) return
        if (okAt == 0L) { okAt = now; return }
        if (now - okAt >= DECAY_EVERY_MS) { extraMs = maxOf(0L, extraMs - STEP_MS); okAt = now }
    }
    fun open(now: Long) { okAt = if (extraMs > 0) now else 0 }
    /** Live plan with the extra time added to min / max / start (bytes cap unchanged). */
    fun plan(p: NpBuf.Plan): NpBuf.Plan = if (extraMs == 0L) p else
        p.copy(minMs = p.minMs + extraMs.toInt(), maxMs = p.maxMs + extraMs.toInt(), playMs = p.playMs + (extraMs / 3).toInt())
}
