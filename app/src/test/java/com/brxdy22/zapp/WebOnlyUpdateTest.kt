package com.brxdy22.zapp

import com.brxdy22.zapp.SelfUpdateCore.Confirm
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.3 web-only update trigger: the TV acts only on requested + approved, installs only its own package, schedules no
 * polling job, and has no TV-side update UI or notification left.
 */
class WebOnlyUpdateTest {
    private val sha = "c".repeat(64)
    private val now = 50_000_000L
    private fun offer(code: Int = 36, requested: Boolean = true, approved: Boolean? = true, run: Int = 1) =
        SelfUpdateCore.offer(JSONObject().put("version", "1.3").put("code", code).put("sha256", sha).put("size", 5_000_000)
            .put("requested", requested).put("run", run).apply { if (approved != null) put("approved", approved) })!!

    @Test fun checkinRunsOnlyForApprovedRequest() {
        assertTrue(SelfUpdateCore.runAfterCheckin(offer(), 35, 0L, now))
        assertFalse(SelfUpdateCore.runAfterCheckin(offer(approved = false), 35, 0L, now))
        assertFalse(SelfUpdateCore.runAfterCheckin(offer(approved = null), 35, 0L, now))
        assertFalse(SelfUpdateCore.runAfterCheckin(offer(requested = false), 35, 0L, now))
        assertFalse(SelfUpdateCore.runAfterCheckin(offer(code = 35), 35, 0L, now))    // not newer
        assertFalse(SelfUpdateCore.runAfterCheckin(null, 35, 0L, now))
        assertFalse(SelfUpdateCore.runAfterCheckin(offer(), 35, now + 1, now))        // failure pause
    }

    @Test fun ownPackageOnly() {
        assertEquals("com.brxdy22.zapp", SelfUpdateCore.OWN_PKG)
        assertTrue(SelfUpdateCore.ownOnly("com.brxdy22.zapp", "com.brxdy22.zapp"))
        assertFalse(SelfUpdateCore.ownOnly("com.other.app", "com.brxdy22.zapp"))
        assertFalse(SelfUpdateCore.ownOnly("com.brxdy22.zapp", "com.brxdy22.zapp.debug")) // another build: no
        assertFalse(SelfUpdateCore.ownOnly(null, "com.brxdy22.zapp"))
        // archive check: an APK of another package is refused even with the right code and cert
        assertEquals(SelfUpdateCore.Check.WRONG_PACKAGE, SelfUpdateCore.checkArchive("com.other.app", 36, setOf("c1"),
            "com.brxdy22.zapp", 35, setOf("c1"), 36))
        assertEquals(SelfUpdateCore.Check.WRONG_PACKAGE, SelfUpdateCore.checkArchive("com.other.app", 36, setOf("c1"),
            "com.other.app", 35, setOf("c1"), 36))                                         // even if "own" says so
        assertEquals(SelfUpdateCore.Check.OK, SelfUpdateCore.checkArchive("com.brxdy22.zapp", 36, setOf("c1"),
            "com.brxdy22.zapp", 35, setOf("c1"), 36))
        // installer result guard
        assertTrue(SelfUpdateCore.resultPkgOk(null, "com.brxdy22.zapp"))
        assertTrue(SelfUpdateCore.resultPkgOk("com.brxdy22.zapp", "com.brxdy22.zapp"))
        assertFalse(SelfUpdateCore.resultPkgOk("com.other.app", "com.brxdy22.zapp"))
        assertFalse(SelfUpdateCore.resultPkgOk(null, "com.other.app"))
    }

    @Test fun idleUnknownHandling() {
        assertTrue(SelfUpdateCore.bgIdle(false, false, 0L, now))
        assertFalse(SelfUpdateCore.bgIdle(true, false, 0L, now))                       // activity started
        assertFalse(SelfUpdateCore.bgIdle(false, true, now - 1000, now))               // fresh playing flag
        assertTrue(SelfUpdateCore.bgIdle(false, true, now - SelfUpdateCore.PLAY_GRACE, now)) // stale
        assertTrue(SelfUpdateCore.bgIdle(false, true, now + 60_000, now))              // clock jumped back
    }

    @Test fun confirmScreenNoNotification() {
        assertEquals(Confirm.FAIL, SelfUpdateCore.confirmRoute(34, true, true, false))
        assertEquals(Confirm.START, SelfUpdateCore.confirmRoute(34, true, true, true))   // app in front
        assertEquals(Confirm.HOLD, SelfUpdateCore.confirmRoute(34, false, true, true))   // next app open
        assertEquals(Confirm.HOLD, SelfUpdateCore.confirmRoute(29, false, false, true))
        assertEquals(Confirm.START, SelfUpdateCore.confirmRoute(25, false, false, true)) // Fire OS 6, standby
        assertEquals(Confirm.HOLD, SelfUpdateCore.confirmRoute(25, false, true, true))   // never pops over another app
        assertTrue(SelfUpdateCore.statusBody("awaiting-confirm", SelfUpdateCore.HOLD_DETAIL)!!.contains("next app start"))
    }

    @Test fun reportOnce() {
        val k = SelfUpdateCore.reportKey(null, "awaiting-approval", 36, 1)
        assertEquals("awaiting-approval:36:1", k)
        assertNull(SelfUpdateCore.reportKey(k, "awaiting-approval", 36, 1))
        assertEquals("awaiting-approval:36:2", SelfUpdateCore.reportKey(k, "awaiting-approval", 36, 2))
        assertEquals("install permission needed", SelfUpdateCore.PERM_DETAIL) // server maps it to "permission"
        assertEquals(6 * 3600_000L, SelfUpdateCore.BACKOFF)
    }

    // ---- source checks (JVM tests run in the app module dir) ----

    private val src = File("src/main/java/com/brxdy22/zapp")
    private fun mainSources() = src.listFiles()!!.filter { it.name.endsWith(".kt") }

    @Test fun noPollingUpdateWorker() {
        assertFalse(File(src, "UpdateWorker.kt").exists())
        assertFalse(File(src, "Updater.kt").exists())                 // GitHub "newer version" notice gone
        for (f in mainSources()) {
            val t = f.readText()
            if (t.contains("PeriodicWorkRequest")) assertFalse(f.name, t.contains("SelfUpdate") || t.contains("UpdateRun"))
        }
        val su = File(src, "SelfUpdate.kt").readText()
        assertFalse(su.contains("PeriodicWorkRequest"))
        assertTrue(su.contains("OneTimeWorkRequestBuilder<UpdateRunWorker>"))
        assertTrue(SelfUpdateCore.OLD_WORK.containsAll(listOf("selfupdate", "selfupdate-next")))  // 1.2 jobs cancelled
        assertTrue(su.contains("cancelUniqueWork"))
        assertFalse(su.contains("Notification.Builder"))
        assertTrue(su.contains("setAppPackageName(SelfUpdateCore.OWN_PKG)"))
    }

    @Test fun noTvSideUpdateUi() {
        val ma = File(src, "MainActivity.kt").readText()
        for (gone in listOf("manualStart", "approveLocal", "askApprove", "askInstallPerm", "Updater", "Install now", "updTick"))
            assertFalse(gone, ma.contains(gone))
        val man = File("src/main/AndroidManifest.xml").readText()
        assertFalse(man.contains("POST_NOTIFICATIONS"))
        assertFalse(man.contains("USE_FULL_SCREEN_INTENT"))
        assertTrue(man.contains("BOOT_COMPLETED") && man.contains("MY_PACKAGE_REPLACED"))   // check-in stays
    }
}
