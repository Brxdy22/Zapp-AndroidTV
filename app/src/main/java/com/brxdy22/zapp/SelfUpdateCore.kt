package com.brxdy22.zapp

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * 1.1 in-app update from the paired Zapp server: pure rules (no Android types, unit-tested on the JVM).
 * Server contract: GET /api/device/app-update (204 = none, else offer JSON), GET /api/device/app-apk (APK, Range),
 * POST /api/device/app-update/status {state, detail?, pct?}; /api/device/me may carry app_update (no url).
 */
object SelfUpdateCore {
    const val CHECK_PATH = "/api/device/app-update"
    const val APK_PATH = "/api/device/app-apk"
    const val STATUS_PATH = "/api/device/app-update/status"
    const val MAX_SIZE = 200L * 1024 * 1024
    /** Background check at most this often while the app runs (also on start / resume, with RESUME_GAP). */
    const val EVERY = 3 * 3600_000L
    const val RESUME_GAP = 10 * 60_000L
    /** After a failed or declined automatic attempt, the same version is not tried again on its own before this. */
    const val BACKOFF = 6 * 3600_000L
    val STATES = setOf("downloading", "verifying", "awaiting-confirm", "installed", "failed")

    class Offer(val version: String, val code: Int, val sha256: String, val size: Long, val url: String, val requested: Boolean)

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** Only a path on the Zapp origin under /api/device/ (the token never goes to another host). */
    fun safePath(u: String?): Boolean =
        u != null && u.startsWith("/api/device/") && u.length <= 200 && !u.contains("..") && !u.contains("//") &&
            !u.contains('\\') && u.none { it.isWhitespace() || it.code < 0x20 }

    /** An offer object -> Offer, or null when anything is missing / out of range. url missing = APK_PATH. */
    fun offer(j: JSONObject?): Offer? {
        j ?: return null
        val v = j.optString("version", "").trim()
        val code = j.optInt("code", 0)
        val sha = j.optString("sha256", "").trim().lowercase()
        val size = j.optLong("size", 0L)
        val url = j.optString("url", "").ifEmpty { APK_PATH }
        if (v.isEmpty() || v.length > 32 || code <= 0 || !HEX64.matches(sha) || size <= 0 || size > MAX_SIZE || !safePath(url)) return null
        return Offer(v, code, sha, size, url, j.optBoolean("requested", false))
    }

    /** GET app-update: 200 + offer JSON = Offer; 204, 404 (older server), anything else or bad JSON = null. */
    fun parseCheck(status: Int, body: String?): Offer? {
        if (status != 200 || body.isNullOrBlank()) return null
        return try { offer(JSONObject(body)) } catch (e: Exception) { null }
    }

    /** GET me: the additive app_update object, or null. */
    fun fromMe(body: String?): Offer? {
        if (body.isNullOrBlank()) return null
        return try { offer(JSONObject(body).optJSONObject("app_update")) } catch (e: Exception) { null }
    }

    /** Version codes decide (the Android rule for updates); versionName is for display only. */
    fun newer(o: Offer?, curCode: Int): Boolean = o != null && o.code > curCode

    enum class Gate { NONE, NOTICE, WAIT, GO }

    /**
     * What to do with an offer now. NONE = nothing newer. NOTICE = show "Update available" in settings only (not
     * asked from the server, no manual tap, or a recent automatic failure). WAIT = asked but something plays: do
     * nothing and look again when idle. GO = download and install.
     */
    fun gate(o: Offer?, curCode: Int, manual: Boolean, idle: Boolean, backoffUntil: Long = 0L, now: Long = 0L): Gate {
        if (!newer(o, curCode)) return Gate.NONE
        val asked = manual || (o!!.requested && now >= backoffUntil)
        if (!asked) return Gate.NOTICE
        return if (idle) Gate.GO else Gate.WAIT
    }

    /** Status POST body. Unknown state = null (nothing sent); detail cut to 120 printable chars; pct 0..100. */
    fun statusBody(state: String, detail: String? = null, pct: Int? = null): String? {
        if (state !in STATES) return null
        val j = JSONObject().put("state", state)
        detail?.let { d ->
            val s = d.filter { it.code >= 0x20 && it.code != 0x7f }.trim().take(120)
            if (s.isNotEmpty()) j.put("detail", s)
        }
        pct?.let { j.put("pct", it.coerceIn(0, 100)) }
        return j.toString()
    }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun shaOk(expected: String?, actual: String?): Boolean =
        expected != null && actual != null && HEX64.matches(expected) && expected.equals(actual, ignoreCase = true)

    class TooBig : RuntimeException("download larger than announced")

    /**
     * Copy in -> out while hashing into md. Stops with TooBig past `limit` total bytes (`have` already on disk).
     * Returns the new total. onProgress(total) after each chunk.
     */
    fun copyHashed(input: InputStream, out: OutputStream, md: MessageDigest, have: Long, limit: Long,
                   onProgress: (Long) -> Unit = {}): Long {
        val buf = ByteArray(64 * 1024)
        var total = have
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > limit) throw TooBig()
            md.update(buf, 0, n)
            out.write(buf, 0, n)
            onProgress(total)
        }
        return total
    }

    /** Download outcome check: exact size and sha256 as announced. null = fine, else a short reason. */
    fun verifyDownload(o: Offer, total: Long, sha: String): String? = when {
        total != o.size -> "size mismatch"
        !shaOk(o.sha256, sha) -> "sha256 mismatch"
        else -> null
    }

    enum class Check { OK, UNREADABLE, WRONG_PACKAGE, NOT_NEWER, WRONG_CERT, NOT_OFFERED }

    /**
     * The downloaded APK as PackageManager reads it vs this app. certs = sha256 hex of each signing cert (null =
     * could not be read). Same package, higher versionCode than now, the code the server announced, same cert set.
     */
    fun checkArchive(pkg: String?, code: Long, certs: Set<String>?, ownPkg: String, ownCode: Int, ownCerts: Set<String>,
                     offeredCode: Int): Check = when {
        pkg == null -> Check.UNREADABLE
        pkg != ownPkg -> Check.WRONG_PACKAGE
        code <= ownCode -> Check.NOT_NEWER
        code != offeredCode.toLong() -> Check.NOT_OFFERED
        certs.isNullOrEmpty() || ownCerts.isEmpty() -> Check.UNREADABLE
        certs != ownCerts -> Check.WRONG_CERT
        else -> Check.OK
    }

    fun certSet(certs: List<ByteArray>?): Set<String>? {
        if (certs.isNullOrEmpty()) return null
        val md = MessageDigest.getInstance("SHA-256")
        return certs.map { hex(md.digest(it)) }.toSet()
    }

    /** A timed check is due (last = 0 = never). */
    fun due(last: Long, now: Long, every: Long): Boolean = last <= 0L || now - last >= every || now < last

    /** On a start after an install was committed: true = this build is the pending one (or newer), report installed. */
    fun installedNow(pendingCode: Int, curCode: Int): Boolean = pendingCode > 0 && curCode >= pendingCode

    /** pct for the status report, steps of 25 so the server sees a few posts, not hundreds. null = no new step. */
    fun pctStep(total: Long, size: Long, lastSent: Int): Int? {
        if (size <= 0) return null
        val p = ((total * 100) / size).toInt().coerceIn(0, 100)
        val step = (p / 25) * 25
        return if (step > lastSent) step else null
    }
}
