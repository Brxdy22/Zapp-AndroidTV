package com.brxdy22.zapp

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * 1.1 in-app update from the paired Zapp server: pure rules (no Android types, unit-tested on the JVM).
 * Server contract: GET /api/device/app-update (204 = none, else offer JSON), GET /api/device/app-apk (APK, Range),
 * POST /api/device/app-update/status {state, detail?, pct?}; /api/device/me may carry app_update (no url).
 * 1.1.1: the offer may carry approved (bool: false = hold the verified APK until Zapp or the TV user says go) and run
 * (int, +1 per Update / Retry in Zapp: a new run lifts the failure pause). Both absent = older server, 1.1 rules.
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
    val STATES = setOf("downloading", "verifying", "awaiting-approval", "awaiting-confirm", "installing", "installed", "failed", "waiting")
    /** While a verified APK waits for approval: GET /me this often (only then, only while the app is in front). */
    const val APPROVAL_POLL = 5_000L
    /** Download pct report: at least this many % apart, or this long since the last one. */
    const val PCT_STEP = 5
    const val PCT_EVERY = 2_000L
    /** A status POST that failed (network, 429, 5xx) is sent once more after this. */
    const val STATUS_RETRY = 1_500L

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
     * After download + checks: hold for approval? Only when the server sent approved = false and the TV user did not
     * ask for it here (manual / "Install now"). Field absent (older server) or true = go on as in 1.1.
     */
    fun mustAwait(o: Offer, local: Boolean): Boolean = !local && o.approved == false

    enum class Approval { GO, WAIT, CANCELLED }

    /**
     * One /me answer while a verified APK (code, sha256) waits for approval. status null / not 200 / bad JSON =
     * WAIT (offline: keep waiting, a local OK still works). No app_update, not requested any more, or another
     * version / file = CANCELLED (drop the file). approved true or absent = GO.
     */
    fun approval(status: Int?, body: String?, code: Int, sha256: String): Approval {
        if (status != 200 || body.isNullOrBlank()) return Approval.WAIT
        val j = try { JSONObject(body) } catch (e: Exception) { return Approval.WAIT }
        val o = offer(j.optJSONObject("app_update")) ?: return Approval.CANCELLED
        if (o.code != code || !o.sha256.equals(sha256, ignoreCase = true) || !o.requested) return Approval.CANCELLED
        return if (o.approved == false) Approval.WAIT else Approval.GO
    }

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

    // ---- 1.2 background update (WorkManager, the app need not be open) ----

    /** Periodic job (WorkManager minimum), network connected. Without an offer it is one GET /me and nothing more. */
    const val BG_EVERY_MIN = 15L
    /** Short one-time follow-up while waiting for approval or for an idle moment (no worker held open). */
    const val FOLLOW_UP = 90_000L
    /** Follow-ups per wait (~1 h at FOLLOW_UP); after that only the 15-min periodic job looks again. */
    const val FOLLOW_CAP = 40
    /** A "playing" flag the activity left behind counts (not idle) this long after it was written, then it is stale. */
    const val PLAY_GRACE = 10 * 60_000L
    /** A background commit that waits for the Android confirm screen is not committed again for this long (same run). */
    const val CONFIRM_STALE = 24 * 3600_000L
    const val CONFIRM_DETAIL = "confirm on the TV"

    /**
     * Idle for a background install: the activity is not started in this process (it runs its own flow then) and no
     * fresh "playing" flag is left (the player sets / clears it; a flag older than PLAY_GRACE, or a clock jump, is
     * stale = idle: nothing can play without the activity, the app has no playback service).
     */
    fun bgIdle(uiOn: Boolean, playFlag: Boolean, playAt: Long, now: Long): Boolean =
        !uiOn && !(playFlag && now >= playAt && now - playAt < PLAY_GRACE)

    enum class Bg { NOOP, DEFER_UI, DROP, PAUSED, CONFIRM_WAIT, WAIT_IDLE, DOWNLOAD, AWAIT, COMMIT }

    /** What the background job knows from its own prefs. held = a verified APK (code + sha256) is on disk. */
    class BgState(val heldCode: Int = 0, val heldSha: String? = null, val heldFile: Boolean = false,
                  val confirmCode: Int = 0, val confirmRun: Int = 0, val confirmAt: Long = 0L,
                  val backCode: Int = 0, val backRun: Int = 0, val backUntil: Long = 0L)

    /**
     * One background pass. meStatus = HTTP status of GET /me (null = no answer), o = its app_update (or null).
     * Order: activity started = DEFER_UI (its own flow owns the update); no answer = NOOP (keep everything); no newer
     * requested offer = NOOP (DROP when a held file is left); failure pause for this version + run = PAUSED; a commit
     * waiting for the confirm screen (same version, no new run, < CONFIRM_STALE) = CONFIRM_WAIT; held file: approved
     * false = AWAIT, else idle = COMMIT, busy = WAIT_IDLE; no file: idle = DOWNLOAD, busy = WAIT_IDLE.
     */
    fun bgDecide(meStatus: Int?, o: Offer?, curCode: Int, uiOn: Boolean, idle: Boolean, s: BgState, now: Long): Bg {
        if (uiOn) return Bg.DEFER_UI
        if (meStatus != 200) return Bg.NOOP
        if (o == null || !newer(o, curCode) || !o.requested) return if (s.heldCode > 0) Bg.DROP else Bg.NOOP
        if (pauseFor(o, s.backCode, s.backRun, s.backUntil) > now) return Bg.PAUSED
        if (s.confirmCode == o.code && o.run <= s.confirmRun && now >= s.confirmAt && now - s.confirmAt < CONFIRM_STALE) return Bg.CONFIRM_WAIT
        val held = s.heldFile && s.heldCode == o.code && o.sha256.equals(s.heldSha ?: "", ignoreCase = true)
        if (held) return when {
            mustAwait(o, false) -> Bg.AWAIT
            idle -> Bg.COMMIT
            else -> Bg.WAIT_IDLE
        }
        return if (idle) Bg.DOWNLOAD else Bg.WAIT_IDLE
    }

    /** Follow-up one-time work for this decision after n follow-ups in the same wait: delay ms, or null = none. */
    fun followUp(d: Bg, n: Int): Long? =
        if ((d == Bg.AWAIT || d == Bg.WAIT_IDLE) && n in 0 until FOLLOW_CAP) FOLLOW_UP else null

    /** Report a background state once per (state, version, run): the new key, or null = already sent. */
    fun reportKey(last: String?, state: String, code: Int, run: Int): String? {
        val k = "$state:$code:$run"
        return if (k == last) null else k
    }

    enum class Confirm { START, NOTIFY, FAIL }

    /**
     * STATUS_PENDING_USER_ACTION: who shows Android's confirm screen. No confirm intent = FAIL. The activity is started
     * (in front) = START (the 1.1 path). Android 9 and older (Fire OS 6/7) allow a start from the background, but only
     * while the screen is off / in standby, so it never pops over another app in use = START; else NOTIFY (notification
     * on the TV + launched on the next app open).
     */
    fun confirmRoute(api: Int, uiOn: Boolean, interactive: Boolean, hasIntent: Boolean): Confirm = when {
        !hasIntent -> Confirm.FAIL
        uiOn -> Confirm.START
        api < 29 && !interactive -> Confirm.START
        else -> Confirm.NOTIFY
    }

    /**
     * Full-screen intent on the confirm notification: Android 10+ only, only while the screen is on (never wakes a
     * TV) and on Android 14+ only when the system lets this app use it (canFsi). Never asks for any permission.
     */
    fun fullScreenOk(api: Int, interactive: Boolean, canFsi: Boolean): Boolean =
        api >= 29 && interactive && (api < 34 || canFsi)
}
