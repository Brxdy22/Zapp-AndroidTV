package com.brxdy22.zapp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
 */
object SelfUpdate {
    private const val TAG = "ZappSelfUpd"
    private const val P_AT = "su_at"            // last app-update check
    private const val P_OFFER = "su_offer"      // last offer (JSON) for the settings line
    private const val P_PEND = "su_pend"        // versionCode committed to the installer (report installed once)
    private const val P_PEND_AT = "su_pend_at"
    private const val P_BACK_CODE = "su_back_code"
    private const val P_BACK_UNTIL = "su_back_until"
    const val ACTION_RESULT = "com.brxdy22.zapp.SELF_UPDATE_RESULT"

    /** What the activity offers: idle state, toasts, the install-permission screen. All called on the main thread. */
    interface Host {
        fun idle(): Boolean
        fun say(msg: String)
        fun askInstallPermission(version: String)
        fun post(r: Runnable)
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
            .put("size", o.size).put("url", o.url).put("requested", o.requested).toString())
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
        if (cur == null || cur.code != o.code || cur.requested != o.requested || cur.sha256 != o.sha256) keep(ctx, o)
    }

    // ---- status reports (ordered, best effort) ----

    fun report(ctx: Context, state: String, detail: String? = null, pct: Int? = null) {
        val app = ctx.applicationContext
        val body = SelfUpdateCore.statusBody(state, detail, pct) ?: return
        Log.i(TAG, "status $state${detail?.let { " ($it)" } ?: ""}${pct?.let { " $it%" } ?: ""}")
        try {
            reports.execute {
                try { creds(app)?.let { (b, t) -> Api.appUpdateStatus(b, t, body) } }
                catch (e: Throwable) { Log.i(TAG, "status not sent: ${e.javaClass.simpleName}") }
            }
        } catch (e: Throwable) {}
    }

    // ---- the flow ----

    /** Manual "Update" in the TV app settings. */
    fun manualStart(ctx: Context, host: Host) { manual = true; kick(ctx, host) }

    /** Main thread. Look at the offer and act: nothing, wait for idle, ask for the install permission, or go. */
    fun kick(ctx: Context, host: Host) {
        val app = ctx.applicationContext
        val o = offer(app) ?: run { manual = false; waiting = false; return }
        val p = prefs(app)
        val backUntil = if (p.getInt(P_BACK_CODE, 0) == o.code) p.getLong(P_BACK_UNTIL, 0L) else 0L
        when (SelfUpdateCore.gate(o, BuildConfig.VERSION_CODE, manual, host.idle(), backUntil, System.currentTimeMillis())) {
            SelfUpdateCore.Gate.NONE, SelfUpdateCore.Gate.NOTICE -> { waiting = false; return }
            SelfUpdateCore.Gate.WAIT -> {
                if (!waiting && manual) host.say("Zapp TV ${o.version} installs when nothing plays")
                waiting = true; return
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
            if (ro.code == o.code && f.isFile) { commitAsync(app, host, f, ro); return }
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
                report(app, "downloading", fresh.version, 0)
                val f = download(app, b, t, fresh)
                report(app, "verifying", fresh.version)
                val c = archiveCheck(app, f, fresh)
                if (c != SelfUpdateCore.Check.OK) { f.delete(); throw Fail("apk check: ${c.name.lowercase()}") }
                ready = f to fresh
                host.post(Runnable {
                    busy.set(false)
                    if (host.idle()) commitAsync(app, host, f, fresh) else waiting = true
                })
            } catch (e: Throwable) {
                busy.set(false)
                val why = (e as? Fail)?.detail ?: if (e is Fail) null else e.javaClass.simpleName
                if (why != null) {
                    report(app, "failed", why)
                    backoff(app)
                    host.post(Runnable { if (manual) host.say("Zapp TV update failed: $why") })
                }
                manual = false
            }
        }
    }

    /** "Not now" on the install-permission question: no automatic retry of this version for BACKOFF. */
    fun notNow(ctx: Context) { waitPerm = false; manual = false; backoff(ctx.applicationContext) }

    private class Fail(val detail: String?) : RuntimeException(detail ?: "nothing to do")

    private fun backoff(ctx: Context) {
        val o = offerCache ?: return
        prefs(ctx).edit().putInt(P_BACK_CODE, o.code).putLong(P_BACK_UNTIL, System.currentTimeMillis() + SelfUpdateCore.BACKOFF).apply()
    }

    /** Blocking. cacheDir/selfupdate, resumes a partial file with Range, sha256 while writing, exact size. */
    private fun download(ctx: Context, base: String, token: String, o: SelfUpdateCore.Offer): File {
        val dir = File(ctx.cacheDir, "selfupdate").apply { mkdirs() }
        val part = File(dir, "zapp-${o.code}-${o.sha256.take(16)}.part")
        val apk = File(dir, "zapp-${o.code}.apk")
        dir.listFiles()?.forEach { if (it != part) it.delete() }  // older attempts, other versions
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
            var sent = 0
            val total = FileOutputStream(part, append).use { out ->
                SelfUpdateCore.copyHashed(c.inputStream, out, md, have, o.size) { got ->
                    SelfUpdateCore.pctStep(got, o.size, sent)?.let { if (it in 1..99) { sent = it; report(ctx, "downloading", o.version, it) } }
                }
            }
            val why = SelfUpdateCore.verifyDownload(o, total, SelfUpdateCore.hex(md.digest()))
            if (why != null) { part.delete(); throw Fail(why) }
        } catch (e: SelfUpdateCore.TooBig) { part.delete(); throw Fail("size mismatch")
        } finally { c.disconnect() }
        if (!part.renameTo(apk)) { part.delete(); throw Fail("cache write") }
        return apk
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
                commit(ctx, f, o)
            } catch (e: Throwable) {
                Log.w(TAG, "install session failed: ${e.javaClass.simpleName}")
                report(ctx, "failed", "install session: ${e.javaClass.simpleName}")
                backoff(ctx)
                host.post(Runnable { if (manual) host.say("Zapp TV update failed") })
            } finally {
                f.delete(); busy.set(false); manual = false
            }
        }
    }

    /** Blocking. Stream the verified APK into a PackageInstaller session and commit; the result comes to InstallReceiver. */
    private fun commit(ctx: Context, f: File, o: SelfUpdateCore.Offer) {
        val pi = ctx.packageManager.packageInstaller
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
            prefs(ctx).edit().putInt(P_PEND, o.code).putLong(P_PEND_AT, System.currentTimeMillis()).apply()
            val i = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_RESULT).setPackage(ctx.packageName)
                .putExtra("version", o.version)
            val fl = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, i, fl).intentSender)
        } catch (e: Throwable) {
            try { s.abandon() } catch (_: Throwable) {}
            throw e
        } finally { s.close() }
    }

    /** Blocking. After a restart: the committed version is now running -> report installed once. Stale marker (1 day) cleared. */
    fun reportInstalledIfPending(ctx: Context) {
        val p = prefs(ctx)
        val pend = p.getInt(P_PEND, 0)
        if (pend <= 0) return
        if (SelfUpdateCore.installedNow(pend, BuildConfig.VERSION_CODE)) {
            p.edit().remove(P_PEND).remove(P_PEND_AT).remove(P_OFFER).remove(P_BACK_CODE).remove(P_BACK_UNTIL).apply()
            offerLoaded = false
            report(ctx, "installed", BuildConfig.VERSION_NAME)
        } else if (System.currentTimeMillis() - p.getLong(P_PEND_AT, 0L) > 24 * 3600_000L) {
            p.edit().remove(P_PEND).remove(P_PEND_AT).apply()
        }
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
                if (confirm == null) { failed(ctx, "no confirm screen"); return }
                try {
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    report(ctx, "awaiting-confirm", ver)
                } catch (e: Exception) { failed(ctx, "confirm screen: ${e.javaClass.simpleName}") }
            }
            PackageInstaller.STATUS_SUCCESS -> reportInstalledIfPending(ctx) // usually the process is gone first
            PackageInstaller.STATUS_FAILURE_ABORTED -> failed(ctx, "declined on the TV")
            else -> failed(ctx, "install status $st")
        }
    }

    private fun failed(ctx: Context, why: String) {
        prefs(ctx).edit().remove(P_PEND).remove(P_PEND_AT).apply()
        report(ctx, "failed", why)
        backoff(ctx)
        try { Toast.makeText(ctx, "Zapp TV update not installed", Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
    }
}

/** PackageInstaller session result (explicit PendingIntent, not exported). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action == SelfUpdate.ACTION_RESULT) SelfUpdate.onResult(ctx.applicationContext, i)
    }
}

/** MY_PACKAGE_REPLACED (system only): the update is in, report installed now instead of at the next launch. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = ctx.applicationContext
        val r = goAsync()
        Thread { try { SelfUpdate.reportInstalledIfPending(app); Thread.sleep(3000) } catch (_: Throwable) {} finally { r.finish() } }.start()
    }
}
