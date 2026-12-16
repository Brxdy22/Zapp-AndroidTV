package com.brxdy22.zapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1.1 in-app update from the paired Zapp server (https hostname only, device token, the server never reaches in).
 * Rules live in SelfUpdateCore (unit-tested). Acts only when the server says requested (an update asked for in
 * Zapp Settings) or on the manual "Update" button in the TV app settings, and only while nothing plays. Download to
 * cacheDir with sha256 on the fly, check package / versionCode / signing cert, then a PackageInstaller session.
 * Every step is best effort: failures are logged (no addresses, no tokens), reported, never crash the app.
 * 1.1.1: when the offer says approved = false the verified APK waits (awaiting-approval) until /me says approved
 * (polled every 5 s only then, only in front) or the TV user presses "Install now"; a cancel in Zapp drops it.
 * Right before the session commit the file is checked again (size, sha256, package, versionCode, cert).
 * 1.2: the same flow also runs without the app open (UpdateWorker, every 15 min + short follow-ups; background()).
 * The activity's own flow wins while it is started. The final install asks for no user action on Android 12+ where
 * Android allows it; else Android's confirm screen comes from a TV notification or the next app open.
 */
object SelfUpdate {
    private const val TAG = "ZappSelfUpd"
    private const val P_AT = "su_at"            // last app-update check
    private const val P_OFFER = "su_offer"      // last offer (JSON) for the settings line
    private const val P_PEND = "su_pend"        // versionCode committed to the installer (report installed once)
    private const val P_PEND_AT = "su_pend_at"
    private const val P_BACK_CODE = "su_back_code"
    private const val P_BACK_UNTIL = "su_back_until"
    private const val P_BACK_RUN = "su_back_run"     // 1.1.1: server run number of the attempt that failed
    private const val P_HELD_CODE = "su_held_code"   // 1.2: verified APK on disk (versionCode + sha256)
    private const val P_HELD_SHA = "su_held_sha"
    private const val P_CONF_CODE = "su_conf_code"   // 1.2: committed, Android's confirm screen still due
    private const val P_CONF_RUN = "su_conf_run"
    private const val P_CONF_AT = "su_conf_at"
    private const val P_REP = "su_rep"               // 1.2: last background state reported (state:code:run)
    private const val P_FOLLOW_KEY = "su_follow_key" // 1.2: follow-up count per wait
    private const val P_FOLLOW_N = "su_follow_n"
    private const val P_PLAY = "su_play"             // 1.2: the activity's "something plays" flag + when written
    private const val P_PLAY_AT = "su_play_at"
    private const val CHANNEL = "zapp_update"
    private const val NOTE_ID = 4711
    const val ACTION_RESULT = "com.brxdy22.zapp.SELF_UPDATE_RESULT"

    /** What the activity offers: idle state, toasts, the install-permission screen. All called on the main thread. */
    interface Host {
        fun idle(): Boolean
        fun say(msg: String)
        fun askInstallPermission(version: String)
        fun post(r: Runnable)
        /** 1.1.1: version = a verified update waits for an OK (offer "Install now" when idle); null = take it away. */
        fun approval(version: String?)
    }

    private val work = Executors.newSingleThreadExecutor()
    private val reports = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var offerCache: SelfUpdateCore.Offer? = null
    @Volatile private var offerLoaded = false
    @Volatile private var manual = false        // the user pressed Update: sticky until the attempt ends
    @Volatile var waiting = false               // asked but something plays: kick again when idle
        private set
    @Volatile var waitPerm = false              // sent to the unknown-sources screen: try again on resume
    @Volatile private var ready: Pair<File, SelfUpdateCore.Offer>? = null // verified APK waiting for an idle moment
    @Volatile var awaiting = false              // 1.1.1: verified APK held until approved (server or "Install now")
        private set
    @Volatile var promptDue = false             // 1.1.1: show the "Install now" dialog at the next idle moment
    @Volatile private var approvedRun = false   // the server said approved for the held APK
    @Volatile private var front = false         // activity resumed: the approval poll runs only then
    private var pollHost: java.lang.ref.WeakReference<Host>? = null
    private var pollCtx: Context? = null        // application context
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val polls = Executors.newSingleThreadExecutor()
    private val pollTick = Runnable { pollOnce() }
    /** 1.2: activity started (onStart..onStop) in this process: its own flow owns the update, the worker steps aside. */
    @Volatile var uiOn = false
        private set
    /** 1.2: Android's confirm screen for a background commit, shown at the next app open (or from the notification). */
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

    /** /api/device/me body (the 5-minute token check): an app_update object there is kept (requested shows up fast). */
    fun noteMe(ctx: Context, body: String?) {
        val o = SelfUpdateCore.fromMe(body) ?: return
        val cur = offer(ctx)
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

    // ---- the flow ----

    /** Manual "Update" in the TV app settings (also "Install now" while a verified APK waits for approval). */
    fun manualStart(ctx: Context, host: Host) {
        manual = true
        if (awaiting) { approveLocal(ctx, host); return }
        kick(ctx, host)
    }

    /** "Install now" on the TV: the held APK goes on, whatever the server says (works offline too). */
    fun approveLocal(ctx: Context, host: Host) {
        if (!awaiting) { kick(ctx, host); return }
        manual = true
        Log.i(TAG, "approved on the TV")
        release(ctx, host)
    }

    /** Main thread. The approval wait is over (approved): poll off, prompt off, then the normal idle / commit path. */
    private fun release(ctx: Context, host: Host) {
        awaiting = false; promptDue = false
        main.removeCallbacks(pollTick)
        host.approval(null)
        kick(ctx, host)
    }

    /** Main thread. Cancelled in Zapp (or another version offered): drop the held file, no failure, no pause. */
    private fun dropHeld(ctx: Context, host: Host?, why: String) {
        Log.i(TAG, "held update dropped: $why")
        awaiting = false; promptDue = false; approvedRun = false; manual = false; waiting = false
        main.removeCallbacks(pollTick)
        ready?.first?.delete(); ready = null
        clearHeld(ctx)
        File(ctx.cacheDir, "selfupdate").listFiles()?.forEach { it.delete() }
        host?.approval(null)
        host?.let { kick(ctx, it) }  // another version asked for meanwhile: picked up the normal way
    }

    /** Activity resumed / paused: the approval poll runs only while the app is in front (and at once on resume). */
    fun front(ctx: Context, host: Host, on: Boolean) {
        front = on
        main.removeCallbacks(pollTick)
        if (on && awaiting) { pollCtx = ctx.applicationContext; pollHost = java.lang.ref.WeakReference(host); main.post(pollTick) }
    }

    /** Main thread. One GET /me while awaiting; GO = release, CANCELLED = drop, WAIT = again in APPROVAL_POLL. */
    private fun pollOnce() {
        val app = pollCtx ?: return
        val held = ready?.second
        if (!awaiting || !front || held == null) return
        try {
            polls.execute {
                val r = try { creds(app)?.let { (b, t) -> Api.me(b, t) } } catch (e: Throwable) { null }
                val a = SelfUpdateCore.approval(r?.status, r?.body, held.code, held.sha256)
                if (r?.status == 200) {
                    val o = SelfUpdateCore.fromMe(r.body)
                    if (o != null) noteMe(app, r.body) else if (a == SelfUpdateCore.Approval.CANCELLED) keep(app, null)
                }
                main.post {
                    if (!awaiting || ready?.second !== held) return@post
                    val h = pollHost?.get()
                    when (a) {
                        SelfUpdateCore.Approval.GO -> { approvedRun = true; Log.i(TAG, "approved in Zapp"); if (h != null) release(app, h) else { awaiting = false; promptDue = false } }
                        SelfUpdateCore.Approval.CANCELLED -> dropHeld(app, h, "cancelled or changed in Zapp")
                        SelfUpdateCore.Approval.WAIT -> if (front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL)
                    }
                }
            }
        } catch (e: Throwable) { if (front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL) }
    }

    /** Main thread. Verified APK, server wants an OK first: report once, poll /me, offer "Install now" when idle. */
    private fun startAwait(ctx: Context, host: Host, o: SelfUpdateCore.Offer) {
        if (awaiting) return
        awaiting = true; promptDue = true; waiting = false
        pollCtx = ctx.applicationContext; pollHost = java.lang.ref.WeakReference(host)
        report(ctx, "awaiting-approval", o.version)
        main.removeCallbacks(pollTick)
        if (front) main.postDelayed(pollTick, SelfUpdateCore.APPROVAL_POLL)
        if (host.idle()) host.approval(o.version)
    }

    /** Main thread. Not playing: "wait" once per wait (reported), go on when idle. */
    private fun startWait(ctx: Context) {
        if (!waiting) report(ctx, "waiting", "something plays or the TV app is busy")
        waiting = true
    }

    /** Main thread. Look at the offer and act: nothing, wait for idle, ask for the install permission, or go. */
    fun kick(ctx: Context, host: Host) {
        val app = ctx.applicationContext
        if (pendingConfirm != null) { if (host.idle()) { waiting = false; launchConfirm(app) } else waiting = true; return } // 1.2
        if (awaiting) return  // the approval poll or "Install now" decides
        val o = offer(app) ?: run { manual = false; waiting = false; approvedRun = false; return }
        val p = prefs(app)
        val backUntil = SelfUpdateCore.pauseFor(o, p.getInt(P_BACK_CODE, 0), p.getInt(P_BACK_RUN, 0), p.getLong(P_BACK_UNTIL, 0L))
        val local = manual || approvedRun
        when (SelfUpdateCore.gate(o, BuildConfig.VERSION_CODE, local, host.idle(), backUntil, System.currentTimeMillis())) {
            SelfUpdateCore.Gate.NONE, SelfUpdateCore.Gate.NOTICE -> { waiting = false; return }
            SelfUpdateCore.Gate.WAIT -> {
                if (!waiting && manual) host.say("Zapp TV ${o.version} installs when nothing plays")
                startWait(app); return
            }
            SelfUpdateCore.Gate.GO -> {}
        }
        waiting = false
        if (!canInstall(app)) {
            if (!waitPerm) report(app, "failed", "install permission needed")
            waitPerm = true
            host.askInstallPermission(o.version)
            return
        }
        waitPerm = false
        ready?.let { (f, ro) ->
            if (ro.code == o.code && ro.sha256 == o.sha256 && f.isFile) {
                if (SelfUpdateCore.mustAwait(o, local)) startAwait(app, host, ro) else commitAsync(app, host, f, ro)
                return
            }
            ready = null; f.delete()
        }
        if (!busy.compareAndSet(false, true)) return
        if (manual) host.say("Downloading Zapp TV ${o.version}…")
        work.execute {
            try {
                // fresh offer from the server (a /me copy has no url and may be stale); 204 = nothing to do
                val (b, t) = creds(app) ?: throw Fail(null)
                val r = Api.appUpdate(b, t)
                val fresh = SelfUpdateCore.parseCheck(r.status, r.body)
                if (r.status == 204) { keep(app, null); throw Fail(null) }
                if (fresh == null || !SelfUpdateCore.newer(fresh, BuildConfig.VERSION_CODE)) throw Fail("no valid offer (HTTP ${r.status})")
                keep(app, fresh)
                val f = download(app, b, t, fresh)
                report(app, "verifying", fresh.version)
                val c = archiveCheck(app, f, fresh)
                if (c != SelfUpdateCore.Check.OK) { f.delete(); throw Fail("apk check: ${c.name.lowercase()}") }
                ready = f to fresh
                setHeld(app, fresh)
                host.post(Runnable {
                    busy.set(false)
                    when {
                        SelfUpdateCore.mustAwait(fresh, manual || approvedRun) -> startAwait(app, host, fresh)
                        host.idle() -> commitAsync(app, host, f, fresh)
                        else -> startWait(app)
                    }
                })
            } catch (e: Throwable) {
                busy.set(false)
                val why = (e as? Fail)?.detail ?: if (e is Fail) null else e.javaClass.simpleName
                if (why != null) {
                    report(app, "failed", why)
                    backoff(app)
                    host.post(Runnable { if (manual) host.say("Zapp TV update failed: $why") })
                }
                manual = false; approvedRun = false
            }
        }
    }

    /** "Not now" on the install-permission question: no automatic retry of this version for BACKOFF. */
    fun notNow(ctx: Context) { waitPerm = false; manual = false; backoff(ctx.applicationContext) }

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

    /** The settings screen where this app may be allowed to install apps (best match that exists on this TV). */
    fun permIntent(ctx: Context): Intent? {
        val pm = ctx.packageManager
        val list = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 26) list += Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
        if (Build.MANUFACTURER.equals("Amazon", true)) list += Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        list += Intent(Settings.ACTION_SECURITY_SETTINGS)
        list += Intent(Settings.ACTION_SETTINGS)
        return list.firstOrNull { it.resolveActivity(pm) != null }
    }

    /** What to tell the user before the settings screen opens. */
    fun permText(version: String): String = if (Build.VERSION.SDK_INT >= 26)
        "Zapp TV $version is ready to install from your Zapp server.\n\nAndroid needs your OK first: on the next screen " +
            "allow Zapp to install apps (\"Install unknown apps\" / \"Unknown sources\"), then press Back. The update goes on by itself."
    else
        "Zapp TV $version is ready to install from your Zapp server.\n\nAndroid needs your OK first: on the next screen " +
            "turn on \"Apps from Unknown Sources\" (on Fire TV: My Fire TV > Developer options), then press Back."

    private fun commitAsync(ctx: Context, host: Host, f: File, o: SelfUpdateCore.Offer) {
        if (!busy.compareAndSet(false, true)) return
        ready = null
        work.execute {
            try {
                val why = commitChecked(ctx, f, o)
                if (why != null) host.post(Runnable { if (manual) host.say("Zapp TV update failed: $why") })
            } finally {
                busy.set(false); manual = false; approvedRun = false
            }
        }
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
            Log.w(TAG, "install session failed: ${e.javaClass.simpleName}")
            report(ctx, "failed", "install session: ${e.javaClass.simpleName}")
            backoff(ctx)
            return "install session"
        } finally {
            f.delete(); clearHeld(ctx)
        }
    }

    /** Blocking. Stream the verified APK into a PackageInstaller session and commit; the result comes to InstallReceiver. */
    private fun commit(ctx: Context, f: File, o: SelfUpdateCore.Offer) {
        val pi = ctx.packageManager.packageInstaller
        // 1.2: an older session of ours that still waits for a confirm (never answered) goes first
        try { pi.mySessions.forEach { if (it.appPackageName == ctx.packageName) try { pi.abandonSession(it.sessionId) } catch (_: Throwable) {} } } catch (_: Throwable) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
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
                .remove(P_CONF_CODE).remove(P_CONF_RUN).remove(P_CONF_AT).apply()
            val i = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_RESULT).setPackage(ctx.packageName)
                .putExtra("version", o.version)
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
                .remove(P_CONF_CODE).remove(P_CONF_RUN).remove(P_CONF_AT).remove(P_REP).remove(P_FOLLOW_KEY).remove(P_FOLLOW_N).apply()
            offerLoaded = false
            pendingConfirm = null
            clearHeld(ctx)
            cancelNote(ctx)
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
                            break
                        }
                        n++
                    }
                } catch (_: Throwable) {
                } finally { checking.set(false); release() }
            }.start()
        } catch (e: Throwable) { checking.set(false); done() }
    }

    /** InstallReceiver: the installer's answer for our session. */
    internal fun onResult(ctx: Context, i: Intent) {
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
                markConfirm(ctx)
                if (route == SelfUpdateCore.Confirm.START) try {
                    ctx.startActivity(confirm)
                    report(ctx, "awaiting-confirm", if (uiOn) ver else SelfUpdateCore.CONFIRM_DETAIL)
                    return
                } catch (e: Exception) { Log.i(TAG, "confirm start: ${e.javaClass.simpleName}") }
                // 1.2: no activity in front: a TV notification + the next app open show Android's confirm screen
                pendingConfirm = confirm
                notifyConfirm(ctx, confirm, ver)
                report(ctx, "awaiting-confirm", SelfUpdateCore.CONFIRM_DETAIL)
            }
            PackageInstaller.STATUS_SUCCESS -> reportInstalledIfPending(ctx) // usually the process is gone first
            PackageInstaller.STATUS_FAILURE_ABORTED -> failed(ctx, "declined on the TV")
            else -> failed(ctx, "install status $st")
        }
    }

    private fun failed(ctx: Context, why: String) {
        prefs(ctx).edit().remove(P_PEND).remove(P_PEND_AT).remove(P_CONF_CODE).remove(P_CONF_RUN).remove(P_CONF_AT).apply()
        pendingConfirm = null
        cancelNote(ctx)
        report(ctx, "failed", why)
        backoff(ctx)
        // 1.2: no toast over another app when the install ran in the background
        if (uiOn) try { Toast.makeText(ctx, "Zapp TV update not installed", Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
    }

    // ---- 1.2 background update (UpdateWorker) ----

    /** MainActivity onStart / onStop. */
    fun ui(ctx: Context, on: Boolean) {
        uiOn = on
        if (on) cancelNote(ctx.applicationContext)
    }

    /** The activity's "something plays" state (KeepAwake: not idle). Written on change, and always when force. */
    fun notePlay(ctx: Context, on: Boolean, force: Boolean = false) {
        if (!force && lastPlay == on) return
        lastPlay = on
        try { prefs(ctx).edit().putBoolean(P_PLAY, on).putLong(P_PLAY_AT, System.currentTimeMillis()).apply() } catch (_: Throwable) {}
    }

    private fun setHeld(ctx: Context, o: SelfUpdateCore.Offer) {
        prefs(ctx).edit().putInt(P_HELD_CODE, o.code).putString(P_HELD_SHA, o.sha256).apply()
    }

    /** Held file + its prefs gone (installed, failed, dropped, committed). */
    private fun clearHeld(ctx: Context) {
        prefs(ctx).edit().remove(P_HELD_CODE).remove(P_HELD_SHA).apply()
        File(ctx.cacheDir, "selfupdate").listFiles()?.forEach { if (it.name.endsWith(".apk")) it.delete() }
    }

    private fun heldFile(ctx: Context, code: Int): File = File(File(ctx.cacheDir, "selfupdate"), "zapp-$code.apk")

    private fun markConfirm(ctx: Context) {
        val p = prefs(ctx)
        val code = p.getInt(P_PEND, 0).takeIf { it > 0 } ?: return
        val run = (offerCache ?: offer(ctx))?.takeIf { it.code == code }?.run ?: 0
        p.edit().putInt(P_CONF_CODE, code).putInt(P_CONF_RUN, run).putLong(P_CONF_AT, System.currentTimeMillis()).apply()
    }

    private fun interactive(ctx: Context): Boolean =
        try { (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive } catch (_: Throwable) { true }

    /** Activity in front, nothing plays: Android's confirm screen for a background commit, now. */
    private fun launchConfirm(ctx: Context) {
        val i = pendingConfirm ?: return
        pendingConfirm = null
        cancelNote(ctx)
        try { ctx.startActivity(i) } catch (e: Exception) { failed(ctx, "confirm screen: ${e.javaClass.simpleName}") }
    }

    /** Silent TV notification (own channel, no sound, no vibration) that opens Android's confirm screen. */
    @Suppress("DEPRECATION")
    private fun notifyConfirm(ctx: Context, confirm: Intent, ver: String?) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) { Log.i(TAG, "notifications off: confirm at the next app open"); return }
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Zapp TV updates", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "An update that needs your OK"
                    setSound(null, null); enableVibration(false); enableLights(false); setShowBadge(false)
                })
            }
            val fl = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getActivity(ctx, NOTE_ID, confirm, fl)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Zapp TV ${ver ?: ""} is ready".replace("  ", " "))
                .setContentText("Select to install the update")
                .setContentIntent(pi).setAutoCancel(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_RECOMMENDATION)
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(0).setSound(null).setVibrate(null)
            val canFsi = Build.VERSION.SDK_INT >= 34 && try { nm.canUseFullScreenIntent() } catch (_: Throwable) { false }
            if (SelfUpdateCore.fullScreenOk(Build.VERSION.SDK_INT, interactive(ctx), canFsi)) b.setFullScreenIntent(pi, true)
            nm.notify(NOTE_ID, b.build())
        } catch (e: Throwable) { Log.i(TAG, "confirm notification: ${e.javaClass.simpleName}") }
    }

    private fun cancelNote(ctx: Context) {
        try { (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTE_ID) } catch (_: Throwable) {}
    }

    /** Main thread state of the in-app flow, after the background pass dropped or committed the held APK. */
    private fun resetFg() {
        main.post { awaiting = false; promptDue = false; approvedRun = false; waiting = false; ready = null; main.removeCallbacks(pollTick) }
    }

    private fun reportOnce(ctx: Context, state: String, detail: String?, o: SelfUpdateCore.Offer) {
        val p = prefs(ctx)
        val k = SelfUpdateCore.reportKey(p.getString(P_REP, null), state, o.code, o.run) ?: return
        p.edit().putString(P_REP, k).apply()
        reportNow(ctx, state, detail)
    }

    private fun bgState(ctx: Context): SelfUpdateCore.BgState {
        val p = prefs(ctx)
        val hc = p.getInt(P_HELD_CODE, 0)
        return SelfUpdateCore.BgState(hc, p.getString(P_HELD_SHA, null), hc > 0 && heldFile(ctx, hc).isFile,
            p.getInt(P_CONF_CODE, 0), p.getInt(P_CONF_RUN, 0), p.getLong(P_CONF_AT, 0L),
            p.getInt(P_BACK_CODE, 0), p.getInt(P_BACK_RUN, 0), p.getLong(P_BACK_UNTIL, 0L))
    }

    /** Follow-up delay for this decision (counted per wait), or null; the count resets when the wait changes. */
    private fun follow(ctx: Context, d: SelfUpdateCore.Bg, o: SelfUpdateCore.Offer?): Long? {
        val p = prefs(ctx)
        val key = "${d.name}:${o?.code ?: 0}:${o?.run ?: 0}"
        val n = if (p.getString(P_FOLLOW_KEY, null) == key) p.getInt(P_FOLLOW_N, 0) else 0
        val next = SelfUpdateCore.followUp(d, n)
        p.edit().putString(P_FOLLOW_KEY, key).putInt(P_FOLLOW_N, if (next != null) n + 1 else n).apply()
        return next
    }

    /**
     * 1.2 one background pass (UpdateWorker thread, blocking, short). Not paired / no https host = nothing. Activity
     * started = nothing (its own flow). Else one GET /me (also tells Zapp the running version), then SelfUpdateCore.bgDecide.
     * Returns the delay of a one-time follow-up (approval / idle wait), or null.
     */
    fun background(ctx: Context): Long? = try { pass(ctx.applicationContext) } finally { drainReports() }

    /** Let queued status posts go out before the worker returns (the process may be frozen then); 20 s at most. */
    private fun drainReports() {
        try { reports.submit {}.get(20, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
    }

    private fun pass(app: Context): Long? {
        val (b, t) = creds(app) ?: return null
        try { reportInstalledIfPending(app, blocking = true) } catch (_: Throwable) {}
        if (uiOn) return null
        val r = try { Api.me(b, t) } catch (e: Exception) { Log.i(TAG, "bg: /me ${e.javaClass.simpleName}"); null }
        val o = if (r?.status == 200) SelfUpdateCore.fromMe(r.body) else null
        if (o != null) noteMe(app, r?.body)
        val p = prefs(app)
        for (pass in 0..1) {
            val now = System.currentTimeMillis()
            val idle = SelfUpdateCore.bgIdle(uiOn, p.getBoolean(P_PLAY, false), p.getLong(P_PLAY_AT, 0L), now)
            val d = SelfUpdateCore.bgDecide(r?.status, o, BuildConfig.VERSION_CODE, uiOn, idle, bgState(app), now)
            if (d != SelfUpdateCore.Bg.NOOP) Log.i(TAG, "bg: ${d.name.lowercase()}")
            when (d) {
                SelfUpdateCore.Bg.NOOP, SelfUpdateCore.Bg.DEFER_UI, SelfUpdateCore.Bg.PAUSED, SelfUpdateCore.Bg.CONFIRM_WAIT -> {
                    follow(app, d, o); return null
                }
                SelfUpdateCore.Bg.DROP -> {
                    Log.i(TAG, "held update dropped: cancelled or changed in Zapp")
                    if (busy.get()) return null
                    clearHeld(app); keep(app, o); resetFg(); follow(app, d, o); return null
                }
                SelfUpdateCore.Bg.WAIT_IDLE -> {
                    reportOnce(app, "waiting", "something plays or the TV app is busy", o!!)
                    return follow(app, d, o)
                }
                SelfUpdateCore.Bg.AWAIT -> {
                    reportOnce(app, "awaiting-approval", o!!.version, o)
                    return follow(app, d, o)
                }
                SelfUpdateCore.Bg.DOWNLOAD -> {
                    if (pass > 0 || !canInstall(app)) {
                        if (!canInstall(app)) reportOnce(app, "failed", "install permission needed", o!!)
                        return null
                    }
                    if (!busy.compareAndSet(false, true)) return SelfUpdateCore.FOLLOW_UP
                    try {
                        val cr = Api.appUpdate(b, t)
                        val fresh = SelfUpdateCore.parseCheck(cr.status, cr.body)
                        if (cr.status == 204) { keep(app, null); return null }
                        if (fresh == null || !SelfUpdateCore.newer(fresh, BuildConfig.VERSION_CODE) || fresh.code != o!!.code ||
                            !fresh.sha256.equals(o.sha256, ignoreCase = true)) {
                            Log.i(TAG, "bg: offer changed (HTTP ${cr.status})"); return null
                        }
                        val f = download(app, b, t, fresh)
                        report(app, "verifying", fresh.version)
                        val c = archiveCheck(app, f, fresh)
                        if (c != SelfUpdateCore.Check.OK) { f.delete(); throw Fail("apk check: ${c.name.lowercase()}") }
                        setHeld(app, fresh)
                        ready = f to fresh
                    } catch (e: Throwable) {
                        val why = (e as? Fail)?.detail ?: if (e is Fail) null else e.javaClass.simpleName
                        if (why != null) { report(app, "failed", why); backoff(app) }
                        return null
                    } finally { busy.set(false) }
                    // pass 1: the verified file -> AWAIT / COMMIT / WAIT_IDLE
                }
                SelfUpdateCore.Bg.COMMIT -> {
                    if (!canInstall(app)) { reportOnce(app, "failed", "install permission needed", o!!); return null }
                    if (!busy.compareAndSet(false, true)) return SelfUpdateCore.FOLLOW_UP
                    try {
                        resetFg()
                        follow(app, d, o)
                        commitChecked(app, heldFile(app, o!!.code), o)
                    } finally { busy.set(false) }
                    return null
                }
            }
        }
        return null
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
 * paired Zapp server so Settings > Devices shows the running version without opening the app (1.1.2; before, only
 * our own installer's marker led to a report, so an adb install was not seen until the next launch).
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (!SelfUpdateCore.checkinAction(i.action)) return
        val r = goAsync()
        try { UpdateWorker.schedule(ctx.applicationContext) } catch (_: Throwable) {} // 1.2 background updates
        SelfUpdate.checkin(ctx.applicationContext) { r.finish() }
    }
}
