package com.brxdy22.zapp

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * 1.1 in-app update from the paired Zapp server: pure rules (no Android types, unit-tested on the JVM).
 * Server contract: GET /api/device/app-update (204 = none, else offer JSON), GET /api/device/app-apk (APK, Range),
 * POST /api/device/app-update/status {state, detail?, pct?}; /api/device/me may carry app_update (no url).
 * 1.1.1: the offer may carry approved (bool) and run (int, +1 per Update / Retry in Zapp: a new run lifts the failure
 * pause). 1.3: web-only trigger. The TV starts an update only when Zapp says requested AND approved == true for this
 * device (approved absent = not approved). No TV-side Update button, no "Install now", no periodic background check,
 * no notification. The TV installs its own package (OWN_PKG) and nothing else.
 */
object SelfUpdateCore {
    const val CHECK_PATH = "/api/device/app-update"
    const val APK_PATH = "/api/device/app-apk"
    const val STATUS_PATH = "/api/device/app-update/status"
    const val MAX_SIZE = 200L * 1024 * 1024
    /** 1.3: the only package this app ever installs (itself). Anything else is refused. */
    const val OWN_PKG = "com.brxdy22.zapp"
    /** GET app-update on app start / resume at most this often (the 5-min /me token check sees requests in between). */
    const val RESUME_GAP = 10 * 60_000L
    /** After a failed or declined attempt, the same version is not tried again on its own before this. */
    const val BACKOFF = 6 * 3600_000L
    val STATES = setOf("downloading", "verifying", "awaiting-approval", "awaiting-confirm", "installing", "installed", "failed", "waiting")
    /** 1.3: while Zapp has requested an update that is not approved yet: GET /me this often, only while the app is in
     *  front (the server's awaiting-approval heartbeat). Nothing is downloaded before the approval. */
    const val APPROVAL_POLL = 5_000L
    /** Download pct report: at least this many % apart, or this long since the last one. */
    const val PCT_STEP = 5
    const val PCT_EVERY = 2_000L
    /** A status POST that failed (network, 429, 5xx) is sent once more after this. */
    const val STATUS_RETRY = 1_500L
    /** Detail the server maps to its "permission" state (not final). */
    const val PERM_DETAIL = "install permission needed"

    /** approved: null = field absent (older server, no approval step), true / false as sent. run: 0 = absent. */
    class Offer(val version: String, val code: Int, val sha256: String, val size: Long, val url: String, val requested: Boolean,
                val approved: Boolean? = null, val run: Int = 0)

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
        val approved = j.opt("approved") as? Boolean  // anything but a JSON bool = absent (no approval step)
        return Offer(v, code, sha, size, url, j.optBoolean("requested", false), approved, j.optInt("run", 0).coerceAtLeast(0))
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

    /** 1.3: Zapp asked for this update AND approved it for this device. Approved absent (older server) = no. */
    fun webApproved(o: Offer?): Boolean = o != null && o.requested && o.approved == true

    enum class Gate { NONE, PAUSED, AWAIT, WAIT, GO }

    /**
     * 1.3 what to do with an offer now. NONE = nothing newer, or not requested in Zapp (no TV-side notice, no button).
     * PAUSED = a failure pause for this version + run. AWAIT = requested but not approved yet: report awaiting-approval,
     * download nothing. WAIT = requested + approved but something plays: look again when idle. GO = download + install.
     */
    fun gate(o: Offer?, curCode: Int, idle: Boolean, backoffUntil: Long = 0L, now: Long = 0L): Gate {
        if (!newer(o, curCode) || !o!!.requested) return Gate.NONE
        if (now < backoffUntil) return Gate.PAUSED
        if (!webApproved(o)) return Gate.AWAIT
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
        !ownOnly(pkg, ownPkg) -> Check.WRONG_PACKAGE
        code <= ownCode -> Check.NOT_NEWER
        code != offeredCode.toLong() -> Check.NOT_OFFERED
        certs.isNullOrEmpty() || ownCerts.isEmpty() -> Check.UNREADABLE
        certs != ownCerts -> Check.WRONG_CERT
        else -> Check.OK
    }

    /** 1.3: install target guard: the APK's package, this app's package and OWN_PKG must all be the same. */
    fun ownOnly(pkg: String?, appPkg: String?): Boolean = pkg == OWN_PKG && appPkg == OWN_PKG

    /** 1.3: an installer result / confirm for another package (or a mismatching session) is ignored. null = not given. */
    fun resultPkgOk(extraPkg: String?, appPkg: String?): Boolean = appPkg == OWN_PKG && (extraPkg == null || extraPkg == OWN_PKG)

    fun certSet(certs: List<ByteArray>?): Set<String>? {
        if (certs.isNullOrEmpty()) return null
        val md = MessageDigest.getInstance("SHA-256")
        return certs.map { hex(md.digest(it)) }.toSet()
    }

    /** A timed check is due (last = 0 = never). */
    fun due(last: Long, now: Long, every: Long): Boolean = last <= 0L || now - last >= every || now < last

    /** On a start after an install was committed: true = this build is the pending one (or newer), report installed. */
    fun installedNow(pendingCode: Int, curCode: Int): Boolean = pendingCode > 0 && curCode >= pendingCode

    /**
     * Download pct to report now, or null. Only 1..99 here (100 is sent once after the sha256 passed), only when it
     * went up, and only PCT_STEP % past the last report or PCT_EVERY ms after it (a smooth bar, a few dozen posts).
     */
    fun pctNext(total: Long, size: Long, lastPct: Int, now: Long, lastAt: Long): Int? {
        if (size <= 0) return null
        val p = ((total * 100) / size).toInt()
        if (p !in 1..99 || p <= lastPct) return null
        return if (p - lastPct >= PCT_STEP || now - lastAt >= PCT_EVERY || now < lastAt) p else null
    }

    /** Send a failed status POST once more? code null = network error. 4xx (older server, bad state) = no. */
    fun retryStatus(code: Int?): Boolean = code == null || code == 429 || code >= 500

    /**
     * The failure pause that applies to this offer (0 = none). It holds only for the version that failed and only
     * while the server's run number is not higher than the run that failed (a new Update / Retry in Zapp lifts it).
     */
    fun pauseFor(o: Offer, backCode: Int, backRun: Int, backUntil: Long): Long =
        if (backCode != o.code || o.run > backRun) 0L else backUntil

    // ---- 1.1.2 background check-in after an update (any installer) or a reboot ----

    const val ACT_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    const val ACT_BOOT = "android.intent.action.BOOT_COMPLETED"

    /** Wait before each check-in try (try 0 at once). Sum ~2 min for a network that is not up yet, then give up. */
    val CHECKIN_DELAYS = longArrayOf(0L, 5_000L, 10_000L, 15_000L, 25_000L, 30_000L, 35_000L)
    /**
     * Hold the receiver (goAsync) at most this long before the next wait; later tries go on best effort. One try can
     * add up to 16 s (8 s connect + 8 s read), still under the 60 s a background broadcast may take.
     */
    const val CHECKIN_HOLD = 35_000L

    /** Only these system broadcasts start a check-in. */
    fun checkinAction(action: String?): Boolean = action == ACT_REPLACED || action == ACT_BOOT

    /** Check in only when paired (token) over the https Zapp hostname (base); else do nothing at all. */
    fun checkinGo(base: String?, token: String?): Boolean = !base.isNullOrEmpty() && !token.isNullOrEmpty()

    /** Keep holding the receiver through a wait of waitMs, elapsedMs after the start? false = let it finish first. */
    fun checkinHold(elapsedMs: Long, waitMs: Long): Boolean = elapsedMs + waitMs <= CHECKIN_HOLD

    /** Wait before try n (0-based), or null = give up (all tries used). */
    fun checkinDelay(n: Int): Long? = if (n in CHECKIN_DELAYS.indices) CHECKIN_DELAYS[n] else null

    /**
     * One /me answer: true = done (the server saw the X-Zapp-App header: any HTTP answer but 429 / 5xx; 401 too,
     * the app handles a revoked token on its next start). null = network not up / no answer, 429, 5xx = try again.
     */
    fun checkinDone(status: Int?): Boolean = !retryStatus(status)

    /** Send the "installed" status after the check-in: only when our own installer left a marker for this build. */
    fun installedReport(pendingCode: Int, curCode: Int): Boolean = installedNow(pendingCode, curCode)

    // ---- 1.3 web-requested update while the app is not in front (no polling) ----

    /** 1.2 WorkManager names (periodic poll + follow-up). 1.3 cancels them on start, boot and package replace. */
    val OLD_WORK = listOf("selfupdate", "selfupdate-next")
    /** 1.3 one-time job, enqueued only when a boot / replace check-in saw an approved request in /me. */
    const val RUN_WORK = "selfupdate-run"
    /** A "playing" flag the activity left behind counts (not idle) this long after it was written, then it is stale. */
    const val PLAY_GRACE = 10 * 60_000L
    const val HOLD_DETAIL = "confirm opens at the next app start"

    /** One-time run after a check-in: only for an approved request of a newer version outside a failure pause. */
    fun runAfterCheckin(o: Offer?, curCode: Int, backoffUntil: Long, now: Long): Boolean =
        gate(o, curCode, true, backoffUntil, now) == Gate.GO

    /**
     * Idle for a background install: the activity is not started in this process (it runs its own flow then) and no
     * fresh "playing" flag is left (a flag older than PLAY_GRACE, or a clock jump, is stale = idle).
     */
    fun bgIdle(uiOn: Boolean, playFlag: Boolean, playAt: Long, now: Long): Boolean =
        !uiOn && !(playFlag && now >= playAt && now - playAt < PLAY_GRACE)

    /** Report a state once per (state, version, run): the new key, or null = already sent. */
    fun reportKey(last: String?, state: String, code: Int, run: Int): String? {
        val k = "$state:$code:$run"
        return if (k == last) null else k
    }

    enum class Confirm { START, HOLD, FAIL }

    /**
     * STATUS_PENDING_USER_ACTION: Android's own confirm screen (cannot be skipped unless device owner). No confirm
     * intent = FAIL. Activity started = START. Android 9 and older allow a start from the background while the screen
     * is off = START. Else HOLD: shown at the next app open. 1.3: no notification, no extra TV prompt.
     */
    fun confirmRoute(api: Int, uiOn: Boolean, interactive: Boolean, hasIntent: Boolean): Confirm = when {
        !hasIntent -> Confirm.FAIL
        uiOn -> Confirm.START
        api < 29 && !interactive -> Confirm.START
        else -> Confirm.HOLD
    }
}
