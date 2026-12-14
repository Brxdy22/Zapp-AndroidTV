package com.brxdy22.zapp

import org.json.JSONArray
import org.json.JSONObject

/**
 * 0.9.4 (bug 3, audio distortion): bounded audio event log (pure, JVM tested). Fixed ring of [cap] entries kept across
 * plays (newest win), counters per play. Entries hold only short codes and numbers: kind, play id, ms since that
 * open, media position, detail (format / config / exception class). Never a URL, header, token or exception message.
 * Read by the adb test aid (`state`) and summed into the `stats` event. UI thread only (Media3 app looper).
 */
class NpAudioLog(private val cap: Int = 32) {
    private val t = LongArray(cap)
    private val pid = LongArray(cap)
    private val pos = LongArray(cap)
    private val kind = arrayOfNulls<String>(cap)
    private val det = arrayOfNulls<String>(cap)
    private var head = 0 // next slot
    private var size = 0
    private var openAt = 0L
    private var id = 0L
    var underruns = 0; private set
    var sinkErr = 0; private set
    var codecErr = 0; private set
    var fmtChanges = 0; private set
    var trackInits = 0; private set

    /** New play: counters to 0, one "open" entry. */
    fun open(id: Long, now: Long) {
        this.id = id; openAt = now
        underruns = 0; sinkErr = 0; codecErr = 0; fmtChanges = 0; trackInits = 0
        add("open", now, -1, "")
    }

    fun underrun(now: Long, pos: Long, bufMs: Long, sinceFeedMs: Long) { underruns++; add("underrun", now, pos, "buf=${bufMs}ms feed=${sinceFeedMs}ms") }
    fun sinkError(now: Long, pos: Long, e: Throwable, code: Int?) { sinkErr++; add("sinkErr", now, pos, errText(e, code)) }
    fun codecError(now: Long, pos: Long, e: Throwable, code: Int?) { codecErr++; add("codecErr", now, pos, errText(e, code)) }
    fun format(now: Long, pos: Long, mime: String?, codecs: String?, ch: Int, rate: Int) {
        fmtChanges++; add("format", now, pos, "${clean(mime)} ${clean(codecs)} ch=$ch hz=$rate")
    }
    fun trackInit(now: Long, pos: Long, mode: String, rate: Int, chCfg: Int, bufBytes: Int, tunnel: Boolean, offload: Boolean) {
        trackInits++; add("track", now, pos, "${clean(mode).ifEmpty { "?" }} hz=$rate chcfg=$chCfg buf=$bufBytes${if (tunnel) " tunnel" else ""}${if (offload) " offload" else ""}")
    }
    fun trackReleased(now: Long, pos: Long, mode: String) { add("trackOff", now, pos, clean(mode)) }

    /** Short counter object for the `stats` event ("" when nothing happened this play). */
    fun statsJson(): String =
        if (underruns == 0 && sinkErr == 0 && codecErr == 0) ""
        else "{\"under\":$underruns,\"sink\":$sinkErr,\"codec\":$codecErr}"

    /** Oldest first. */
    fun toJson(): JSONObject {
        val a = JSONArray()
        for (k in 0 until size) {
            val i = (head - size + k + cap) % cap
            a.put(JSONObject().put("k", kind[i]).put("id", pid[i]).put("t", t[i]).put("pos", pos[i]).put("d", det[i]))
        }
        return JSONObject().put("under", underruns).put("sink", sinkErr).put("codec", codecErr)
            .put("fmt", fmtChanges).put("tracks", trackInits).put("log", a)
    }

    private fun add(k: String, now: Long, p: Long, d: String) {
        t[head] = (now - openAt).coerceAtLeast(0); pid[head] = id; pos[head] = p; kind[head] = k; det[head] = d.take(120)
        head = (head + 1) % cap
        if (size < cap) size++
    }

    companion object {
        /** Class name (+ numeric code from the caller); never the message (may carry a URL). */
        fun errText(e: Throwable, code: Int?): String = e.javaClass.simpleName.take(60) + (if (code != null) " code=$code" else "")

        /** Mime / codecs / mode text up to the first char outside letters, digits and . / ; _ + - : (max 40). */
        fun clean(s: String?): String = s.orEmpty().takeWhile { it.isLetterOrDigit() || it in "./;_+-:" }.take(40)
    }
}
