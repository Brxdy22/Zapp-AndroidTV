package com.brxdy22.zapp

import com.brxdy22.zapp.SelfUpdateCore.Bg
import com.brxdy22.zapp.SelfUpdateCore.BgState
import com.brxdy22.zapp.SelfUpdateCore.Confirm
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.2 background update rules: worker decision table, follow-ups, idle, confirm fallback, pause by run. */
class BgUpdateTest {
    private val sha = "b".repeat(64)
    private val cur = 34
    private val now = 1_000_000_000L
    private fun offer(code: Int = 35, requested: Boolean = true, approved: Boolean? = null, run: Int = 1) =
        SelfUpdateCore.offer(JSONObject().put("version", "1.3").put("code", code).put("sha256", sha).put("size", 1000)
            .put("requested", requested).put("run", run).apply { approved?.let { put("approved", it) } })!!
    private val held = BgState(heldCode = 35, heldSha = sha, heldFile = true)
    private fun d(o: SelfUpdateCore.Offer?, s: BgState = BgState(), idle: Boolean = true, ui: Boolean = false, st: Int? = 200) =
        SelfUpdateCore.bgDecide(st, o, cur, ui, idle, s, now)

    @Test fun noOfferIsNoop() {
        assertEquals(Bg.NOOP, d(null))
        assertEquals(Bg.NOOP, d(offer(code = 34)))          // not newer
        assertEquals(Bg.NOOP, d(offer(code = 30)))
    }

    @Test fun notRequestedIsNoop() {
        assertEquals(Bg.NOOP, d(offer(requested = false)))
        assertEquals(Bg.DROP, d(offer(requested = false), held)) // cancelled in Zapp: drop the held file
        assertEquals(Bg.DROP, d(null, held))
    }

    @Test fun requestedDownloads() {
        assertEquals(Bg.DOWNLOAD, d(offer()))
        assertEquals(Bg.DOWNLOAD, d(offer(approved = false)))   // download first, approval gate after the checks
        assertEquals(Bg.WAIT_IDLE, d(offer(), idle = false))
    }

    @Test fun heldFile() {
        assertEquals(Bg.COMMIT, d(offer(), held))
        assertEquals(Bg.COMMIT, d(offer(approved = true), held))
        assertEquals(Bg.AWAIT, d(offer(approved = false), held))
        assertEquals(Bg.AWAIT, d(offer(approved = false), held, idle = false))
        assertEquals(Bg.WAIT_IDLE, d(offer(approved = true), held, idle = false))
        // file gone, other version or other sha: download again
        assertEquals(Bg.DOWNLOAD, d(offer(), BgState(35, sha, heldFile = false)))
        assertEquals(Bg.DOWNLOAD, d(offer(code = 36), held))
        assertEquals(Bg.DOWNLOAD, d(offer(), BgState(35, "c".repeat(64), true)))
        assertEquals(Bg.COMMIT, d(offer(), BgState(35, sha.uppercase(), true)))
    }

    @Test fun uiAndOffline() {
        assertEquals(Bg.DEFER_UI, d(offer(), held, ui = true))
        assertEquals(Bg.DEFER_UI, d(null, ui = true, st = null))
        assertEquals(Bg.NOOP, d(offer(), held, st = null))   // no answer: keep the file, keep waiting
        assertEquals(Bg.NOOP, d(offer(), held, st = 500))
        assertEquals(Bg.NOOP, d(offer(), held, st = 401))
    }

    @Test fun approvalWaitFollowUpCap() {
        assertEquals(SelfUpdateCore.FOLLOW_UP, SelfUpdateCore.followUp(Bg.AWAIT, 0))
        assertEquals(SelfUpdateCore.FOLLOW_UP, SelfUpdateCore.followUp(Bg.AWAIT, SelfUpdateCore.FOLLOW_CAP - 1))
        assertNull(SelfUpdateCore.followUp(Bg.AWAIT, SelfUpdateCore.FOLLOW_CAP))
        assertNull(SelfUpdateCore.followUp(Bg.AWAIT, -1))
        assertEquals(SelfUpdateCore.FOLLOW_UP, SelfUpdateCore.followUp(Bg.WAIT_IDLE, 3))
        for (b in listOf(Bg.NOOP, Bg.DEFER_UI, Bg.DROP, Bg.PAUSED, Bg.CONFIRM_WAIT, Bg.DOWNLOAD, Bg.COMMIT))
            assertNull(b.name, SelfUpdateCore.followUp(b, 0))
        assertTrue(SelfUpdateCore.FOLLOW_UP in 60_000L..120_000L)
        assertTrue(SelfUpdateCore.FOLLOW_UP * SelfUpdateCore.FOLLOW_CAP <= 2 * 3600_000L)
    }

    @Test fun idleUnknownHandling() {
        assertTrue(SelfUpdateCore.bgIdle(false, false, 0L, now))                 // nothing known = idle
        assertFalse(SelfUpdateCore.bgIdle(true, false, 0L, now))                 // activity started
        assertFalse(SelfUpdateCore.bgIdle(false, true, now - 1000, now))        // fresh playing flag
        assertFalse(SelfUpdateCore.bgIdle(false, true, now - SelfUpdateCore.PLAY_GRACE + 1, now))
        assertTrue(SelfUpdateCore.bgIdle(false, true, now - SelfUpdateCore.PLAY_GRACE, now)) // stale
        assertTrue(SelfUpdateCore.bgIdle(false, true, now + 60_000, now))       // clock jumped back: stale
        assertTrue(SelfUpdateCore.bgIdle(false, false, now, now))               // cleared flag
    }

    @Test fun pauseByRun() {
        val paused = BgState(backCode = 35, backRun = 1, backUntil = now + 1000)
        assertEquals(Bg.PAUSED, d(offer(run = 1), paused))
        assertEquals(Bg.DOWNLOAD, d(offer(run = 2), paused))              // Retry in Zapp lifts it
        assertEquals(Bg.DOWNLOAD, d(offer(code = 36, run = 1), paused))   // other version
        assertEquals(Bg.DOWNLOAD, d(offer(run = 1), BgState(backCode = 35, backRun = 1, backUntil = now))) // over
    }

    @Test fun backoffIsSixHours() {
        assertEquals(6 * 3600_000L, SelfUpdateCore.BACKOFF)
        assertEquals(15L, SelfUpdateCore.BG_EVERY_MIN)
    }

    @Test fun confirmWait() {
        val c = BgState(heldCode = 0, confirmCode = 35, confirmRun = 1, confirmAt = now - 1000)
        assertEquals(Bg.CONFIRM_WAIT, d(offer(run = 1), c))
        assertEquals(Bg.DOWNLOAD, d(offer(run = 2), c))                    // new run: commit again
        assertEquals(Bg.DOWNLOAD, d(offer(code = 36), c))
        assertEquals(Bg.DOWNLOAD, d(offer(run = 1), BgState(confirmCode = 35, confirmRun = 1,
            confirmAt = now - SelfUpdateCore.CONFIRM_STALE)))             // stale after a day
        assertEquals(Bg.DOWNLOAD, d(offer(run = 1), BgState(confirmCode = 35, confirmRun = 1, confirmAt = now + 5000)))
    }

    @Test fun pendingUserActionFallback() {
        assertEquals(Confirm.FAIL, SelfUpdateCore.confirmRoute(34, true, true, false))
        assertEquals(Confirm.START, SelfUpdateCore.confirmRoute(34, true, true, true))   // app in front: 1.1 path
        assertEquals(Confirm.NOTIFY, SelfUpdateCore.confirmRoute(34, false, true, true)) // onn, background
        assertEquals(Confirm.NOTIFY, SelfUpdateCore.confirmRoute(34, false, false, true))
        assertEquals(Confirm.NOTIFY, SelfUpdateCore.confirmRoute(29, false, false, true)) // Sony
        assertEquals(Confirm.START, SelfUpdateCore.confirmRoute(25, false, false, true))  // Fire OS 6, standby
        assertEquals(Confirm.NOTIFY, SelfUpdateCore.confirmRoute(25, false, true, true))  // Fire in use: never pop over
        assertEquals(Confirm.START, SelfUpdateCore.confirmRoute(28, false, false, true))
    }

    @Test fun fullScreenIntent() {
        assertFalse(SelfUpdateCore.fullScreenOk(25, true, true))
        assertFalse(SelfUpdateCore.fullScreenOk(29, false, true))   // never wakes the screen
        assertTrue(SelfUpdateCore.fullScreenOk(29, true, false))
        assertFalse(SelfUpdateCore.fullScreenOk(34, true, false))
        assertTrue(SelfUpdateCore.fullScreenOk(34, true, true))
    }

    @Test fun reportOnce() {
        val k = SelfUpdateCore.reportKey(null, "awaiting-approval", 35, 1)
        assertEquals("awaiting-approval:35:1", k)
        assertNull(SelfUpdateCore.reportKey(k, "awaiting-approval", 35, 1))
        assertEquals("awaiting-approval:35:2", SelfUpdateCore.reportKey(k, "awaiting-approval", 35, 2))
        assertEquals("waiting:35:1", SelfUpdateCore.reportKey(k, "waiting", 35, 1))
        assertTrue("awaiting-confirm" in SelfUpdateCore.STATES && "waiting" in SelfUpdateCore.STATES)
        assertTrue(SelfUpdateCore.statusBody("awaiting-confirm", SelfUpdateCore.CONFIRM_DETAIL)!!.contains("confirm on the TV"))
    }
}
