package com.brxdy22.zapp

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Update from the paired Zapp server (https hostname only, device token, the server never reaches in).
 * Rules live in SelfUpdateCore (unit-tested). Download to cacheDir with sha256 on the fly, check package /
 * versionCode / signing cert, then a PackageInstaller session for this app's own package only.
 * Every step is best effort: failures are logged (no addresses, no tokens), reported, never crash the app.
 *
 * 1.3 web-only trigger: the TV starts an update only when Zapp says requested AND approved for this device
 * (/api/device/me app_update, or GET app-update). It learns of a request at its normal check-in points: app start /
 * resume, the 5-min /me token check while the app is open, and the boot / package-replace check-in (then a one-time
 * job runs it; no periodic job). Requested but not approved: report awaiting-approval, download nothing, ask /me every
 * 5 s only while the app is in front. No Update button, no "Install now", no notification, no TV prompt of our own;
 * Android's own installer confirm screen shows where Android requires it.
 */
object SelfUpdate {
    private const val TAG = "ZappSelfUpd"
    private const val P_AT = "su_at"            // last app-update check
    private const val P_OFFER = "su_offer"      // last offer (JSON)
    private const val P_PEND = "su_pend"        // versionCode committed to the installer (report installed once)
    private const val P_PEND_AT = "su_pend_at"
    private const val P_BACK_CODE = "su_back_code"
    private const val P_BACK_UNTIL = "su_back_until"
    private const val P_BACK_RUN = "su_back_run"     // server run number of the attempt that failed
    private const val P_REP = "su_rep"               // last once-only state reported (state:code:run)
    private const val P_PLAY = "su_play"             // the activity's "something plays" flag + when written
    private const val P_PLAY_AT = "su_play_at"
    /** 1.1/1.2 prefs that 1.3 no longer uses (removed once at start). */
    private val LEGACY = listOf("su_held_code", "su_held_sha", "su_conf_code", "su_conf_run", "su_conf_at", "su_follow_key",
        "su_follow_n", "upd_on", "upd_at", "upd_new")
    private const val OLD_CHANNEL = "zapp_update"    // 1.2 confirm notification
    private const val OLD_NOTE_ID = 4711
    const val ACTION_RESULT = "com.brxdy22.zapp.SELF_UPDATE_RESULT"

    /** What the activity offers: idle state and its main-thread handler. */
    interface Host {
        fun idle(): Boolean
        fun post(r: Runnable)
    }

    private val work = Executors.newSingleThreadExecutor()
    private val reports = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var offerCache: SelfUpdateCore.Offer? = null
    @Volatile private var offerLoaded = false
    @Volatile var waiting = false               // approved but something plays: kick again when idle
        private set
    @Volatile private var ready: Pair<File, SelfUpdateCore.Offer>? = null // verified APK waiting for an idle moment
    @Volatile private var awaiting = false      // requested in Zapp, not approved yet (nothing downloaded)
    @Volatile private var front = false         // activity resumed: the approval poll runs only then
    private var pollHost: java.lang.ref.WeakReference<Host>? = null
    private var pollCtx: Context? = null        // application context
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val polls = Executors.newSingleThreadExecutor()
    private val pollTick = Runnable { pollOnce() }
    /** Activity started (onStart..onStop) in this process: its own flow owns the update, the one-time job steps aside. */
    @Volatile var uiOn = false
        private set
    /** Android's confirm screen for a commit made while the app was not in front: shown at the next app open. */
    @Volatile private var pendingConfirm: Intent? = null
    @Volatile private var lastPlay: Boolean? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("zapp", Context.MODE_PRIVATE)

    /** https Zapp hostname + token, or null (no self-update over http / LAN IP:port, user rule). */
    fun creds(ctx: Context): Pair<String, String>? {
        val b = Nav.rowsBase(Nav.effective(prefs(ctx).getString("url", null), BuildConfig.ZAPP_URL)) ?: return null
        val t = Store(ctx).token ?: return null
        return b to t
    }

    // ---- offer state ----

    /** The newer offer known (server check or /me), or null. Cheap: cached after the first read. */
    fun offer(ctx: Context): SelfUpdateCore.Offer? {
        if (!offerLoaded) {
            offerCache = try { SelfUpdateCore.offer(prefs(ctx).getString(P_OFFER, null)?.let { JSONObject(it) }) } catch (e: Exception) { null }
            offerLoaded = true
        }
        return offerCache?.takeIf { SelfUpdateCore.newer(it, BuildConfig.VERSION_CODE) }
    }

    private fun keep(ctx: Context, o: SelfUpdateCore.Offer?) {
        offerCache = o; offerLoaded = true
        val e = prefs(ctx).edit()
        if (o == null || !SelfUpdateCore.newer(o, BuildConfig.VERSION_CODE)) e.remove(P_OFFER)
        else e.putString(P_OFFER, JSONObject().put("version", o.version).put("code", o.code).put("sha256", o.sha256)
            .put("size", o.size).put("url", o.url).put("requested", o.requested).put("run", o.run)
            .apply { o.approved?.let { put("approved", it) } }.toString())
        e.apply()
    }

    /** Blocking. GET app-update when due (or forced); keeps the result. Silent offline / older server. */
    fun check(ctx: Context, force: Boolean): SelfUpdateCore.Offer? {
        val (b, t) = creds(ctx) ?: return offer(ctx)
        val p = prefs(ctx); val now = System.currentTimeMillis()
        if (!force && !SelfUpdateCore.due(p.getLong(P_AT, 0L), now, SelfUpdateCore.RESUME_GAP)) return offer(ctx)
        p.edit().putLong(P_AT, now).apply()
        return try {
            val r = Api.appUpdate(b, t)
            when (r.status) {
                200, 204 -> keep(ctx, SelfUpdateCore.parseCheck(r.status, r.body))
                else -> Log.i(TAG, "check: HTTP ${r.status}")  // 404 = older server: keep quiet, keep nothing new
            }
            offer(ctx)
        } catch (e: Exception) { Log.i(TAG, "check skipped: ${e.javaClass.simpleName}"); offer(ctx) }
    }

    /** A /api/device/me 200 body: its app_update object is kept; none = no offer any more (cancelled / gone). */
    fun noteMe(ctx: Context, body: String?) {
        val o = SelfUpdateCore.fromMe(body)
        val cur = offer(ctx)
        if (o == null) { if (cur != null) keep(ctx, null); return }
        if (cur == null || cur.code != o.code || cur.requested != o.requested || cur.sha256 != o.sha256 ||
            cur.approved != o.approved || cur.run != o.run) keep(ctx, o)
    }

    // ---- status reports (ordered, best effort) ----

    fun report(ctx: Context, state: String, detail: String? = null, pct: Int? = null) {
        val app = ctx.applicationContext
        val body = SelfUpdateCore.statusBody(state, detail, pct) ?: return
        Log.i(TAG, "status $state${detail?.let { " ($it)" } ?: ""}${pct?.let { " $it%" } ?: ""}")
        try {
            reports.execute {
                for (n in 0..1) {  // one retry after a short pause (network, 429, 5xx); a 4xx stays as it is
                    val code: Int? = try { creds(app)?.let { (b, t) -> Api.appUpdateStatus(b, t, body).status } ?: return@execute }
                        catch (e: Throwable) { Log.i(TAG, "status not sent: ${e.javaClass.simpleName}"); null }
                    if (n == 1 || !SelfUpdateCore.retryStatus(code)) break
                    try { Thread.sleep(SelfUpdateCore.STATUS_RETRY) } catch (_: InterruptedException) { break }
                }
            }
        } catch (e: Throwable) {}
    }

    /** Report a state once per (state, version, run). */
    private fun reportOnce(ctx: Context, state: String, detail: String?, o: SelfUpdateCore.Offer, blocking: Boolean = false) {
        val p = prefs(ctx)
        val k = SelfUpdateCore.reportKey(p.getString(P_REP, null), state, o.code, o.run) ?: return
        p.edit().putString(P_REP, k).apply()
        if (blocking) reportNow(ctx, state, detail) else report(ctx, state, detail)
    }

    // ---- the in-app flow (activity started) ----

    /** Activity resumed / paused: the approval poll runs only while the app is in front. */
    fun front(ctx: Context, host: Host, on: Boolean) {
        front = on
        main.removeCallbacks(pollTick)
        if (on) { pollCtx = ctx.applicationContext; pollHost = java.lang.ref.WeakReference(host); if (awaiting) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL) }
    }

    /** Main thread. One GET /me while a request waits for approval, then kick (which plans the next poll if needed). */
    private fun pollOnce() {
        val app = pollCtx ?: return
        if (!awaiting || !front) return
        try {
            polls.execute {
                val r = try { creds(app)?.let { (b, t) -> Api.me(b, t) } } catch (e: Throwable) { null }
                if (r?.status == 200) try { noteMe(app, r.body) } catch (_: Throwable) {}
                main.post {
                    val h = pollHost?.get()
                    if (h != null) kick(app, h) else if (awaiting && front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL)
                }
            }
        } catch (e: Throwable) { if (front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL) }
    }

    /** Main thread. Look at the offer and act: nothing, report awaiting-approval, wait for idle, or go. */
    fun kick(ctx: Context, host: Host) {
        val app = ctx.applicationContext
        pollCtx = app; pollHost = java.lang.ref.WeakReference(host)
        if (pendingConfirm != null) { if (host.idle()) { waiting = false; launchConfirm(app) } else waiting = true; return }
        val o = offer(app)
        val p = prefs(app)
        val backUntil = o?.let { SelfUpdateCore.pauseFor(it, p.getInt(P_BACK_CODE, 0), p.getInt(P_BACK_RUN, 0), p.getLong(P_BACK_UNTIL, 0L)) } ?: 0L
        val g = SelfUpdateCore.gate(o, BuildConfig.VERSION_CODE, host.idle(), backUntil, System.currentTimeMillis())
        val wasAwaiting = awaiting
        awaiting = g == SelfUpdateCore.Gate.AWAIT
        main.removeCallbacks(pollTick)
        when (g) {
            SelfUpdateCore.Gate.NONE, SelfUpdateCore.Gate.PAUSED -> {
                waiting = false
                if (g == SelfUpdateCore.Gate.NONE && ready != null) { Log.i(TAG, "verified update dropped: no request any more"); dropReady(app) }
                return
            }
            SelfUpdateCore.Gate.AWAIT -> {
                waiting = false
                if (!wasAwaiting) Log.i(TAG, "requested in Zapp, waiting for approval")
                reportOnce(app, "awaiting-approval", o!!.version, o)
                if (front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL)
                return
            }
            SelfUpdateCore.Gate.WAIT -> {
                if (!waiting) reportOnce(app, "waiting", "something plays or the TV app is busy", o!!)
                waiting = true; return
            }
            SelfUpdateCore.Gate.GO -> {}
        }
        waiting = false
        if (!canInstall(app)) { reportOnce(app, "failed", SelfUpdateCore.PERM_DETAIL, o!!); return }
        ready?.let { (f, ro) ->
            if (ro.code == o!!.code && ro.sha256 == o.sha256 && f.isFile) { commitAsync(app, f, ro); return }
            ready = null; f.delete()
        }
        if (!busy.compareAndSet(false, true)) return
        work.execute {
            try {
                // fresh offer from the server (a /me copy has no url and may be stale); 204 = nothing to do
                val (b, t) = creds(app) ?: throw Fail(null)
                val r = Api.appUpdate(b, t)
                if (r.status == 204) { keep(app, null); throw Fail(null) }
                val fresh = SelfUpdateCore.parseCheck(r.status, r.body)
                if (fresh == null || !SelfUpdateCore.newer(fresh, BuildConfig.VERSION_CODE)) throw Fail("no valid offer (HTTP ${r.status})")
                keep(app, fresh)
                if (!SelfUpdateCore.webApproved(fresh)) { host.post(Runnable { busy.set(false); kick(app, host) }); return@execute }
                val f = download(app, b, t, fresh)
                report(app, "verifying", fresh.version)
                val c = archiveCheck(app, f, fresh)
                if (c != SelfUpdateCore.Check.OK) { f.delete(); throw Fail("apk check: ${c.name.lowercase()}") }
                ready = f to fresh
                host.post(Runnable {
                    busy.set(false)
                    if (host.idle()) commitAsync(app, f, fresh) else { waiting = true; reportOnce(app, "waiting", "something plays or the TV app is busy", fresh) }
                })
            } catch (e: Throwable) {
                busy.set(false)
                val why = (e as? Fail)?.detail ?: if (e is Fail) null else e.javaClass.simpleName
                if (why != null) { report(app, "failed", why); backoff(app) }
            }
        }
    }

    private fun dropReady(ctx: Context) {
        ready?.first?.delete(); ready = null
        File(ctx.cacheDir, "selfupdate").listFiles()?.forEach { it.delete() }
    }

    private class Fail(val detail: String?) : RuntimeException(detail ?: "nothing to do")

    private fun backoff(ctx: Context) {
        val o = offerCache ?: offer(ctx) ?: return
        prefs(ctx).edit().putInt(P_BACK_CODE, o.code).putInt(P_BACK_RUN, o.run)
            .putLong(P_BACK_UNTIL, System.currentTimeMillis() + SelfUpdateCore.BACKOFF).apply()
    }

    /** Blocking. cacheDir/selfupdate, resumes a partial file with Range, sha256 while writing, exact size. */
    private fun download(ctx: Context, base: String, token: String, o: SelfUpdateCore.Offer): File {
        val dir = File(ctx.cacheDir, "selfupdate").apply { mkdirs() }
        val part = File(dir, "zapp-${o.code}-${o.sha256.take(16)}.part")
        val apk = File(dir, "zapp-${o.code}.apk")
        dir.listFiles()?.forEach { if (it != part && it != apk) it.delete() }  // older attempts, other versions
        // 1.1.1: a complete file from a moment ago (app restarted while it waited) is used again if size + sha256 match
        if (apk.isFile) {
            if (apk.length() == o.size && SelfUpdateCore.shaOk(o.sha256, fileSha(apk))) {
                part.delete(); report(ctx, "downloading", o.version, 100); return apk
            }
            apk.delete()
        }
        report(ctx, "downloading", o.version, 0)
        var have = if (part.isFile && part.length() in 1 until o.size) part.length() else { part.delete(); 0L }
        val md = MessageDigest.getInstance("SHA-256")
        val c = URL(base + o.url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000; c.readTimeout = 30_000
            c.instanceFollowRedirects = false; c.useCaches = false
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("X-Zapp-App", Nav.appHeader(BuildConfig.VERSION_NAME))
            c.setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
            val st = c.responseCode
            val append = st == 206 && have > 0 &&
                c.getHeaderField("Content-Range")?.startsWith("bytes $have-") == true
            if (!append) {
                if (st != 200) throw Fail("download HTTP $st")
                have = 0L
            } else part.inputStream().use { i ->  // hash what is already on disk
                val buf = ByteArray(64 * 1024); var n: Int
                while (i.read(buf).also { n = it } > 0) md.update(buf, 0, n)
            }
            var sent = 0; var sentAt = System.currentTimeMillis()
            val total = FileOutputStream(part, append).use { out ->
                SelfUpdateCore.copyHashed(c.inputStream, out, md, have, o.size) { got ->
                    val now = System.currentTimeMillis()
                    SelfUpdateCore.pctNext(got, o.size, sent, now, sentAt)?.let { sent = it; sentAt = now; report(ctx, "downloading", o.version, it) }
                }
            }
            val why = SelfUpdateCore.verifyDownload(o, total, SelfUpdateCore.hex(md.digest()))
            if (why != null) { part.delete(); throw Fail(why) }
            report(ctx, "downloading", o.version, 100)
        } catch (e: SelfUpdateCore.TooBig) { part.delete(); throw Fail("size mismatch")
        } finally { c.disconnect() }
        if (!part.renameTo(apk)) { part.delete(); throw Fail("cache write") }
        return apk
    }

    private fun fileSha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val buf = ByteArray(64 * 1024); var n: Int; while (i.read(buf).also { n = it } > 0) md.update(buf, 0, n) }
        return SelfUpdateCore.hex(md.digest())
    }

    /** Right before the commit: the file on disk again (size, sha256, package, versionCode, cert). null = fine. */
    private fun recheck(ctx: Context, f: File, o: SelfUpdateCore.Offer): String? {
        if (!f.isFile) return "file gone"
        SelfUpdateCore.verifyDownload(o, f.length(), fileSha(f))?.let { return it }
        val c = archiveCheck(ctx, f, o)
        return if (c == SelfUpdateCore.Check.OK) null else "apk check: ${c.name.lowercase()}"
    }

    @Suppress("DEPRECATION")
    private fun sigFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun certs(pi: PackageInfo?): List<ByteArray>? {
        pi ?: return null
        if (Build.VERSION.SDK_INT >= 28) pi.signingInfo?.let { si ->
            val a = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            if (!a.isNullOrEmpty()) return a.map { it.toByteArray() }
        }
        return pi.signatures?.map { it.toByteArray() }
    }

    @Suppress("DEPRECATION")
    private fun archiveCheck(ctx: Context, f: File, o: SelfUpdateCore.Offer): SelfUpdateCore.Check {
        val pm = ctx.packageManager
        val own = try { pm.getPackageInfo(ctx.packageName, sigFlags()) } catch (e: Exception) { null }
        val arc = try { pm.getPackageArchiveInfo(f.path, sigFlags()) } catch (e: Exception) { null }
        val code = arc?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong() } ?: 0L
        return SelfUpdateCore.checkArchive(arc?.packageName, code, SelfUpdateCore.certSet(certs(arc)), ctx.packageName,
            BuildConfig.VERSION_CODE, SelfUpdateCore.certSet(certs(own)) ?: emptySet(), o.code)
    }

    /** Install permission: per app on Android 8+, the global "unknown sources" switch before (Fire OS 6). */
    @Suppress("DEPRECATION")
    fun canInstall(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) ctx.packageManager.canRequestPackageInstalls()
        else try { Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 1) != 0 } catch (e: Exception) { true }

    private fun commitAsync(ctx: Context, f: File, o: SelfUpdateCore.Offer) {
        if (!busy.compareAndSet(false, true)) return
        ready = null
        work.execute { try { commitChecked(ctx, f, o) } finally { busy.set(false) } }
    }

    /**
     * Blocking, busy held by the caller. Check the file again, report installing, commit; failures reported + pause.
     * null = committed (the result comes to InstallReceiver), else the reason. The file is gone afterwards.
     */
    private fun commitChecked(ctx: Context, f: File, o: SelfUpdateCore.Offer): String? {
        try {
            val why = recheck(ctx, f, o)
            if (why != null) { report(ctx, "failed", why); backoff(ctx); return why }
            report(ctx, "installing", o.version)
            commit(ctx, f, o)
            return null
        } catch (e: Throwable) {
            val why = (e as? Fail)?.detail ?: "install session: ${e.javaClass.simpleName}"
            Log.w(TAG, "install session failed: $why")
            report(ctx, "failed", why)
            backoff(ctx)
            return why
        } finally {
            f.delete()
        }
    }

    /** Blocking. Stream the verified APK into a PackageInstaller session and commit; the result comes to InstallReceiver. */
    private fun commit(ctx: Context, f: File, o: SelfUpdateCore.Offer) {
        // 1.3: only ever our own package (the archive check said so too; this guards the session itself)
        if (!SelfUpdateCore.ownOnly(ctx.packageName, ctx.packageName)) throw Fail("not our package")
        val pi = ctx.packageManager.packageInstaller
        // 1.2: an older session of ours that still waits for a confirm (never answered) goes first
        try { pi.mySessions.forEach { if (it.appPackageName == ctx.packageName) try { pi.abandonSession(it.sessionId) } catch (_: Throwable) {} } } catch (_: Throwable) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(SelfUpdateCore.OWN_PKG)
            setSize(f.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        val s = pi.openSession(id)
        try {
            s.openWrite("zapp.apk", 0, f.length()).use { out ->
                f.inputStream().use { it.copyTo(out, 64 * 1024) }
                s.fsync(out)
            }
            prefs(ctx).edit().putInt(P_PEND, o.code).putLong(P_PEND_AT, System.currentTimeMillis())
                .apply()
            val i = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_RESULT).setPackage(ctx.packageName)
                .putExtra("version", o.version).putExtra("pkg", SelfUpdateCore.OWN_PKG)
            val fl = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, i, fl).intentSender)
        } catch (e: Throwable) {
            try { s.abandon() } catch (_: Throwable) {}
            throw e
        } finally { s.close() }
    }

    /**
     * After a restart: the committed version is now running -> report installed once. Stale marker (1 day) cleared.
     * 1.1.2: blocking = send it on this thread (receiver check-in: done before the process may go), else queued.
     */
    @Synchronized
    fun reportInstalledIfPending(ctx: Context, blocking: Boolean = false) {
        val p = prefs(ctx)
        val pend = p.getInt(P_PEND, 0)
        if (pend <= 0) return
        if (SelfUpdateCore.installedReport(pend, BuildConfig.VERSION_CODE)) {
            p.edit().remove(P_PEND).remove(P_PEND_AT).remove(P_OFFER).remove(P_BACK_CODE).remove(P_BACK_UNTIL).remove(P_BACK_RUN)
                .remove(P_REP).apply()
            offerLoaded = false
            pendingConfirm = null
            File(ctx.cacheDir, "selfupdate").listFiles()?.forEach { it.delete() }
            if (blocking) reportNow(ctx, "installed", BuildConfig.VERSION_NAME) else report(ctx, "installed", BuildConfig.VERSION_NAME)
        } else if (System.currentTimeMillis() - p.getLong(P_PEND_AT, 0L) > 24 * 3600_000L) {
            p.edit().remove(P_PEND).remove(P_PEND_AT).apply()
        }
    }

    /** Blocking status POST, one retry (as report). */
    private fun reportNow(ctx: Context, state: String, detail: String?) {
        val body = SelfUpdateCore.statusBody(state, detail) ?: return
        Log.i(TAG, "status $state${detail?.let { " ($it)" } ?: ""}")
        for (n in 0..1) {
            val code: Int? = try { creds(ctx)?.let { (b, t) -> Api.appUpdateStatus(b, t, body).status } ?: return }
                catch (e: Throwable) { Log.i(TAG, "status not sent: ${e.javaClass.simpleName}"); null }
            if (n == 1 || !SelfUpdateCore.retryStatus(code)) break
            try { Thread.sleep(SelfUpdateCore.STATUS_RETRY) } catch (_: InterruptedException) { break }
        }
    }

    // ---- 1.1.2 background check-in (MY_PACKAGE_REPLACED from any installer, BOOT_COMPLETED) ----

    private val checking = AtomicBoolean(false)

    /**
     * Tell the paired Zapp server the running version: GET /api/device/me with X-Zapp-App (Api.call), tries with
     * backoff for ~2 min while the network comes up, then give up. Then the "installed" report if our installer left
     * a marker. Not paired / no https host = nothing. No UI, no activity, no wake lock, no notification.
     * done() is called once the receiver may finish (after CHECKIN_HOLD at the latest; later tries are best effort).
     */
    fun checkin(ctx: Context, done: () -> Unit) {
        val app = ctx.applicationContext
        if (!checking.compareAndSet(false, true)) { done(); return }
        try {
            Thread {
                val t0 = System.currentTimeMillis()
                var released = false
                fun release() { if (!released) { released = true; try { done() } catch (_: Throwable) {} } }
                try {
                    val c = creds(app)
                    if (!SelfUpdateCore.checkinGo(c?.first, c?.second)) return@Thread
                    val (b, t) = c!!
                    var n = 0
                    while (true) {
                        val wait = SelfUpdateCore.checkinDelay(n)
                        if (wait == null) { Log.i(TAG, "check-in: gave up"); break }
                        if (wait > 0) {
                            if (!SelfUpdateCore.checkinHold(System.currentTimeMillis() - t0, wait)) release()
                            Thread.sleep(wait)
                        }
                        val r = try { Api.me(b, t) } catch (e: Exception) { Log.i(TAG, "check-in try ${n + 1}: ${e.javaClass.simpleName}"); null }
                        if (SelfUpdateCore.checkinDone(r?.status)) {
                            Log.i(TAG, "check-in: HTTP ${r?.status}")
                            if (r?.status == 200) try { noteMe(app, r.body) } catch (_: Throwable) {}
                            reportInstalledIfPending(app, blocking = true)
                            // 1.3: an update Zapp requested AND approved for this TV: one-time run (no polling)
                            if (r?.status == 200) try { afterCheckin(app) } catch (_: Throwable) {}
                            break
                        }
                        n++
                    }
                } catch (_: Throwable) {
                } finally { checking.set(false); release() }
            }.start()
        } catch (e: Throwable) { checking.set(false); done() }
    }

    /** InstallReceiver: the installer's answer for our session (our own package only). */
    internal fun onResult(ctx: Context, i: Intent) {
        val pkg = i.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        if (!SelfUpdateCore.resultPkgOk(pkg, ctx.packageName) || i.getStringExtra("pkg") != SelfUpdateCore.OWN_PKG) {
            Log.w(TAG, "installer result for another package ignored"); return
        }
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val ver = i.getStringExtra("version")
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                val route = SelfUpdateCore.confirmRoute(Build.VERSION.SDK_INT, uiOn, interactive(ctx), confirm != null)
                if (route == SelfUpdateCore.Confirm.FAIL || confirm == null) { failed(ctx, "no confirm screen"); return }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (route == SelfUpdateCore.Confirm.START) try {
                    ctx.startActivity(confirm)
                    report(ctx, "awaiting-confirm", ver)
                    return
                } catch (e: Exception) { Log.i(TAG, "confirm start: ${e.javaClass.simpleName}") }
                // not in front: Android's confirm screen shows at the next app open (no notification, no own prompt)
                pendingConfirm = confirm
                report(ctx, "awaiting-confirm", SelfUpdateCore.HOLD_DETAIL)
            }
            PackageInstaller.STATUS_SUCCESS -> reportInstalledIfPending(ctx) // usually the process is gone first
            PackageInstaller.STATUS_FAILURE_ABORTED -> failed(ctx, "declined on the TV")
            else -> failed(ctx, "install status $st")
        }
    }

    private fun failed(ctx: Context, why: String) {
        prefs(ctx).edit().remove(P_PEND).remove(P_PEND_AT).apply()
        pendingConfirm = null
        report(ctx, "failed", why)
        backoff(ctx)
    }

    /** MainActivity onStart / onStop. */
    fun ui(ctx: Context, on: Boolean) { uiOn = on }

    /** The activity's "something plays" state (KeepAwake: not idle). Written on change, and always when force. */
    fun notePlay(ctx: Context, on: Boolean, force: Boolean = false) {
        if (!force && lastPlay == on) return
        lastPlay = on
        try { prefs(ctx).edit().putBoolean(P_PLAY, on).putLong(P_PLAY_AT, System.currentTimeMillis()).apply() } catch (_: Throwable) {}
    }

    private fun interactive(ctx: Context): Boolean =
        try { (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive } catch (_: Throwable) { true }

    /** Activity in front, nothing plays: Android's confirm screen for a commit made while the app was not in front. */
    private fun launchConfirm(ctx: Context) {
        val i = pendingConfirm ?: return
        pendingConfirm = null
        try { ctx.startActivity(i) } catch (e: Exception) { failed(ctx, "confirm screen: ${e.javaClass.simpleName}") }
    }

    /**
     * 1.3 once per app start, boot and package replace: cancel the 1.2 periodic update poll and its follow-up, drop the
     * 1.2 confirm notification + channel and unused prefs. Blocking-safe, best effort.
     */
    fun cleanupLegacy(ctx: Context) {
        val app = ctx.applicationContext
        try { val wm = WorkManager.getInstance(app); SelfUpdateCore.OLD_WORK.forEach { wm.cancelUniqueWork(it) } } catch (_: Throwable) {}
        try {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(OLD_NOTE_ID)
            if (Build.VERSION.SDK_INT >= 26) nm.deleteNotificationChannel(OLD_CHANNEL)
        } catch (_: Throwable) {}
        try { val p = prefs(app); if (LEGACY.any { p.contains(it) }) p.edit().apply { LEGACY.forEach { remove(it) } }.apply() } catch (_: Throwable) {}
    }

    /** After a check-in /me (boot / replace): an approved request -> one-time run. No request = nothing planned. */
    private fun afterCheckin(app: Context) {
        val o = offer(app) ?: return
        val p = prefs(app)
        val back = SelfUpdateCore.pauseFor(o, p.getInt(P_BACK_CODE, 0), p.getInt(P_BACK_RUN, 0), p.getLong(P_BACK_UNTIL, 0L))
        val now = System.currentTimeMillis()
        if (SelfUpdateCore.runAfterCheckin(o, BuildConfig.VERSION_CODE, back, now)) UpdateRunWorker.enqueue(app)
        else if (SelfUpdateCore.gate(o, BuildConfig.VERSION_CODE, true, back, now) == SelfUpdateCore.Gate.AWAIT)
            reportOnce(app, "awaiting-approval", o.version, o, blocking = true)
    }

    /**
     * 1.3 one-time run (UpdateRunWorker, blocking): only an update Zapp requested AND approved, only while the activity
     * is not started and nothing plays. Fresh GET app-update, download, verify, commit. No follow-ups, no retry loop:
     * anything else waits for the next app open / check-in.
     */
    fun runApproved(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val (b, t) = creds(app) ?: return
            try { reportInstalledIfPending(app, blocking = true) } catch (_: Throwable) {}
            if (uiOn || !busy.compareAndSet(false, true)) return
            try {
                val cr = Api.appUpdate(b, t)
                if (cr.status == 204) { keep(app, null); return }
                val o = SelfUpdateCore.parseCheck(cr.status, cr.body) ?: return
                keep(app, o)
                val p = prefs(app); val now = System.currentTimeMillis()
                val idle = SelfUpdateCore.bgIdle(uiOn, p.getBoolean(P_PLAY, false), p.getLong(P_PLAY_AT, 0L), now)
                val back = SelfUpdateCore.pauseFor(o, p.getInt(P_BACK_CODE, 0), p.getInt(P_BACK_RUN, 0), p.getLong(P_BACK_UNTIL, 0L))
                when (SelfUpdateCore.gate(o, BuildConfig.VERSION_CODE, idle, back, now)) {
                    SelfUpdateCore.Gate.NONE, SelfUpdateCore.Gate.PAUSED -> return
                    SelfUpdateCore.Gate.AWAIT -> { reportOnce(app, "awaiting-approval", o.version, o, blocking = true); return }
                    SelfUpdateCore.Gate.WAIT -> { reportOnce(app, "waiting", "something plays or the TV app is busy", o, blocking = true); return }
                    SelfUpdateCore.Gate.GO -> {}
                }
                if (!canInstall(app)) { reportOnce(app, "failed", SelfUpdateCore.PERM_DETAIL, o, blocking = true); return }
                Log.i(TAG, "bg: approved update ${o.code}")
                val f = download(app, b, t, o)
                report(app, "verifying", o.version)
                val c = archiveCheck(app, f, o)
                if (c != SelfUpdateCore.Check.OK) { f.delete(); throw Fail("apk check: ${c.name.lowercase()}") }
                if (uiOn) { ready = f to o; return } // the app opened meanwhile: its flow commits when idle
                commitChecked(app, f, o)
            } catch (e: Throwable) {
                val why = (e as? Fail)?.detail ?: if (e is Fail) null else e.javaClass.simpleName
                if (why != null) { report(app, "failed", why); backoff(app) }
            } finally { busy.set(false) }
        } finally { drainReports() }
    }

    /** Let queued status posts go out before the worker returns (the process may be frozen then); 20 s at most. */
    private fun drainReports() {
        try { reports.submit {}.get(20, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
    }
}

/** PackageInstaller session result (explicit PendingIntent, not exported). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action == SelfUpdate.ACTION_RESULT) SelfUpdate.onResult(ctx.applicationContext, i)
    }
}

/**
 * MY_PACKAGE_REPLACED (any installer: our own, adb, a store) and BOOT_COMPLETED, system only: check in with the
 * paired Zapp server so Settings > Devices shows the running version without opening the app (1.1.2). 1.3: also
 * cancels the 1.2 periodic update job, and starts a one-time run when /me says an update is requested AND approved.
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (!SelfUpdateCore.checkinAction(i.action)) return
        val r = goAsync()
        SelfUpdate.cleanupLegacy(ctx.applicationContext)
        SelfUpdate.checkin(ctx.applicationContext) { r.finish() }
    }
}

/** 1.3 one-time job for a web-requested + approved update found at a check-in (network connected). Never periodic. */
class UpdateRunWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        try { SelfUpdate.runApproved(applicationContext) } catch (_: Throwable) {}
        return Result.success()
    }

    companion object {
        fun enqueue(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(SelfUpdateCore.RUN_WORK, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<UpdateRunWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
    }
}
