package com.brxdy22.zapp

import com.brxdy22.zapp.SelfUpdateCore.Approval as A
import com.brxdy22.zapp.SelfUpdateCore.Check
import com.brxdy22.zapp.SelfUpdateCore.Gate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** 1.1 self-update rules: offer parse, version compare, gating, sha256, archive checks, status payload. */
class SelfUpdateCoreTest {
    private val sha = "a".repeat(64)
    private fun json(code: Int = 32, requested: Boolean = false, s: String = sha, size: Long = 1000, url: String? = "/api/device/app-apk") =
        JSONObject().put("version", "1.1.1").put("code", code).put("sha256", s).put("size", size).put("requested", requested)
            .apply { if (url != null) put("url", url) }
    private fun offer(code: Int = 32, requested: Boolean = false, s: String = sha, size: Long = 1000) =
        SelfUpdateCore.offer(json(code, requested, s, size))!!

    @Test fun parseCheck() {
        assertNull(SelfUpdateCore.parseCheck(204, ""))
        assertNull(SelfUpdateCore.parseCheck(404, "{}"))              // older server
        assertNull(SelfUpdateCore.parseCheck(200, "not json"))
        val o = SelfUpdateCore.parseCheck(200, json(requested = true).toString())!!
        assertEquals("1.1.1", o.version); assertEquals(32, o.code); assertEquals(1000L, o.size)
        assertTrue(o.requested); assertEquals("/api/device/app-apk", o.url)
        assertEquals(sha, SelfUpdateCore.parseCheck(200, json(s = "A".repeat(64)).toString())!!.sha256) // lower-cased
    }

    @Test fun offerRefusesBadFields() {
        assertNull(SelfUpdateCore.offer(json(code = 0)))
        assertNull(SelfUpdateCore.offer(json(s = "abc")))
        assertNull(SelfUpdateCore.offer(json(s = "g".repeat(64))))
        assertNull(SelfUpdateCore.offer(json(size = 0)))
        assertNull(SelfUpdateCore.offer(json(size = SelfUpdateCore.MAX_SIZE + 1)))
        for (u in listOf("https://evil.example.com/x.apk", "//evil.example.com/x", "/api/device/../admin", "/other/app.apk",
                "/api/device/app apk", "/api/device//x")) assertNull(u, SelfUpdateCore.offer(json(url = u)))
        assertNull(SelfUpdateCore.offer(json().put("version", "")))
        assertNull(SelfUpdateCore.offer(null))
    }

    @Test fun fromMeDefaultsUrl() {
        val me = JSONObject().put("name", "TV").put("app_update", json(url = null)).toString()
        val o = SelfUpdateCore.fromMe(me)!!
        assertEquals(SelfUpdateCore.APK_PATH, o.url)
        assertNull(SelfUpdateCore.fromMe(JSONObject().put("name", "TV").toString())) // no update = no key
        assertNull(SelfUpdateCore.fromMe("<html>"))
    }

    @Test fun versionCompare() {
        assertTrue(SelfUpdateCore.newer(offer(code = 32), 31))
        assertFalse(SelfUpdateCore.newer(offer(code = 31), 31))
        assertFalse(SelfUpdateCore.newer(offer(code = 30), 31))
        assertFalse(SelfUpdateCore.newer(null, 31))
        // names for display: 1.1.1 > 1.1 > 1.0
        assertTrue(Nav.newer("1.1.1", "1.1")); assertTrue(Nav.newer("1.1", "1.0")); assertFalse(Nav.newer("1.1", "1.1.1"))
    }

    @Test fun gateRequestedAndIdle() {
        assertEquals(Gate.NONE, SelfUpdateCore.gate(offer(code = 31, requested = true), 31, manual = true, idle = true))
        assertEquals(Gate.NONE, SelfUpdateCore.gate(null, 31, manual = true, idle = true))
        assertEquals(Gate.NOTICE, SelfUpdateCore.gate(offer(), 31, manual = false, idle = true))    // not asked: notice only
        assertEquals(Gate.GO, SelfUpdateCore.gate(offer(requested = true), 31, manual = false, idle = true))
        assertEquals(Gate.WAIT, SelfUpdateCore.gate(offer(requested = true), 31, manual = false, idle = false)) // plays: wait
        assertEquals(Gate.GO, SelfUpdateCore.gate(offer(), 31, manual = true, idle = true))
        assertEquals(Gate.WAIT, SelfUpdateCore.gate(offer(), 31, manual = true, idle = false))      // manual waits too
    }

    @Test fun gateBackoffOnlyStopsAutomatic() {
        val now = 1_000_000L
        assertEquals(Gate.NOTICE, SelfUpdateCore.gate(offer(requested = true), 31, false, true, backoffUntil = now + 1, now = now))
        assertEquals(Gate.GO, SelfUpdateCore.gate(offer(requested = true), 31, false, true, backoffUntil = now, now = now))
        assertEquals(Gate.GO, SelfUpdateCore.gate(offer(requested = true), 31, true, true, backoffUntil = now + 1, now = now))
    }

    @Test fun statusPayload() {
        assertEquals("downloading", JSONObject(SelfUpdateCore.statusBody("downloading", "1.1.1", 25)!!).getString("state"))
        val j = JSONObject(SelfUpdateCore.statusBody("failed", "x".repeat(300) + "\n", 150)!!)
        assertEquals(120, j.getString("detail").length)
        assertEquals(100, j.getInt("pct"))
        assertEquals(0, JSONObject(SelfUpdateCore.statusBody("downloading", null, -5)!!).getInt("pct"))
        val k = JSONObject(SelfUpdateCore.statusBody("installed")!!)
        assertFalse(k.has("detail")); assertFalse(k.has("pct"))
        assertFalse(JSONObject(SelfUpdateCore.statusBody("verifying", "  ")!!).has("detail"))
        assertNull(SelfUpdateCore.statusBody("deferred"))   // not in the contract: nothing sent
        for (s in listOf("downloading", "verifying", "awaiting-approval", "awaiting-confirm", "installing", "installed", "failed", "waiting"))
            assertNotNull(s, SelfUpdateCore.statusBody(s))
    }

    private fun sha(b: ByteArray) = SelfUpdateCore.hex(MessageDigest.getInstance("SHA-256").digest(b))

    @Test fun downloadHashMatches() {
        val data = ByteArray(200_000) { (it * 31).toByte() }
        val o = offer(s = sha(data), size = data.size.toLong())
        val md = MessageDigest.getInstance("SHA-256"); val out = ByteArrayOutputStream()
        var last = 0L
        val total = SelfUpdateCore.copyHashed(ByteArrayInputStream(data), out, md, 0, o.size) { last = it }
        assertEquals(data.size.toLong(), total); assertEquals(total, last)
        assertNull(SelfUpdateCore.verifyDownload(o, total, SelfUpdateCore.hex(md.digest())))
        assertTrue(out.toByteArray().contentEquals(data))
    }

    @Test fun shaMismatchAborts() {
        val data = "zapp".toByteArray()
        val o = offer(s = sha("other".toByteArray()), size = data.size.toLong())
        val md = MessageDigest.getInstance("SHA-256")
        val total = SelfUpdateCore.copyHashed(ByteArrayInputStream(data), ByteArrayOutputStream(), md, 0, o.size)
        assertEquals("sha256 mismatch", SelfUpdateCore.verifyDownload(o, total, SelfUpdateCore.hex(md.digest())))
        assertFalse(SelfUpdateCore.shaOk(sha, null)); assertFalse(SelfUpdateCore.shaOk("short", "short"))
        assertTrue(SelfUpdateCore.shaOk(sha, sha.uppercase()))
    }

    @Test fun sizeMismatchAborts() {
        val data = ByteArray(10)
        val short = offer(s = sha(data), size = 11)
        assertEquals("size mismatch", SelfUpdateCore.verifyDownload(short, 10, sha(data)))
        try {
            SelfUpdateCore.copyHashed(ByteArrayInputStream(data), ByteArrayOutputStream(), MessageDigest.getInstance("SHA-256"), 0, 9)
            fail("larger than announced must stop")
        } catch (e: SelfUpdateCore.TooBig) {}
    }

    @Test fun resumeHashesWholeFile() {
        val data = ByteArray(5000) { it.toByte() }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(data, 0, 2000) // already on disk
        val total = SelfUpdateCore.copyHashed(ByteArrayInputStream(data, 2000, 3000), ByteArrayOutputStream(), md, 2000, 5000)
        assertEquals(5000L, total)
        assertEquals(sha(data), SelfUpdateCore.hex(md.digest()))
    }

    private val own = setOf("c1")
    private fun chk(pkg: String? = "com.brxdy22.zapp", code: Long = 32, certs: Set<String>? = own, offered: Int = 32) =
        SelfUpdateCore.checkArchive(pkg, code, certs, "com.brxdy22.zapp", 31, own, offered)

    @Test fun archiveChecks() {
        assertEquals(Check.OK, chk())
        assertEquals(Check.WRONG_PACKAGE, chk(pkg = "com.other.app"))
        assertEquals(Check.UNREADABLE, chk(pkg = null))
        assertEquals(Check.NOT_NEWER, chk(code = 31))
        assertEquals(Check.NOT_NEWER, chk(code = 30))
        assertEquals(Check.NOT_OFFERED, chk(code = 33))
        assertEquals(Check.WRONG_CERT, chk(certs = setOf("c2")))
        assertEquals(Check.WRONG_CERT, chk(certs = setOf("c1", "c2")))
        assertEquals(Check.UNREADABLE, chk(certs = null))
        assertEquals(Check.UNREADABLE, chk(certs = emptySet()))
        assertEquals(Check.UNREADABLE, SelfUpdateCore.checkArchive("com.brxdy22.zapp", 32, own, "com.brxdy22.zapp", 31, emptySet(), 32))
    }

    @Test fun certSetHashes() {
        val a = SelfUpdateCore.certSet(listOf("cert".toByteArray()))!!
        assertEquals(setOf(sha("cert".toByteArray())), a)
        assertNull(SelfUpdateCore.certSet(null)); assertNull(SelfUpdateCore.certSet(emptyList()))
        assertTrue(a != SelfUpdateCore.certSet(listOf("other".toByteArray())))
    }

    @Test fun timingAndInstalled() {
        assertTrue(SelfUpdateCore.due(0, 5, 10))
        assertFalse(SelfUpdateCore.due(100, 105, 10))
        assertTrue(SelfUpdateCore.due(100, 110, 10))
        assertTrue(SelfUpdateCore.due(100, 50, 10))   // clock went back
        assertTrue(SelfUpdateCore.installedNow(32, 32)); assertTrue(SelfUpdateCore.installedNow(32, 33))
        assertFalse(SelfUpdateCore.installedNow(32, 31)); assertFalse(SelfUpdateCore.installedNow(0, 31))
    }

    @Test fun pctThrottle() {
        val t = 10_000L
        assertNull(SelfUpdateCore.pctNext(0, 100, 0, t, t))           // 0 % is sent at the start, not here
        assertNull(SelfUpdateCore.pctNext(3, 100, 0, t + 100, t))     // < 5 % and < 2 s
        assertEquals(5, SelfUpdateCore.pctNext(5, 100, 0, t + 100, t))
        assertEquals(3, SelfUpdateCore.pctNext(3, 100, 0, t + 2_000, t)) // 2 s passed: any rise
        assertNull(SelfUpdateCore.pctNext(7, 100, 7, t + 5_000, t))    // no rise, no post
        assertNull(SelfUpdateCore.pctNext(100, 100, 95, t + 5_000, t)) // 100 only once, after the sha256
        assertEquals(99, SelfUpdateCore.pctNext(99, 100, 90, t + 1, t))
        assertEquals(12, SelfUpdateCore.pctNext(12, 100, 10, t - 5, t)) // clock went back: send
        assertNull(SelfUpdateCore.pctNext(1, 0, 0, t, t))
        // a 5.7 MB download in 64 KB chunks, 20 ms each: about one post per 5 %, steady, all 1..99
        val size = 5_728_405L; var sent = 0; var at = 0L; var now = 0L; var got = 0L; val posts = mutableListOf<Int>()
        while (got < size) {
            got = minOf(size, got + 65_536); now += 20
            SelfUpdateCore.pctNext(got, size, sent, now, at)?.let { posts += it; sent = it; at = now }
        }
        assertTrue(posts.toString(), posts.size in 15..20); assertTrue(posts.all { it in 1..99 }); assertEquals(posts.sorted(), posts)
    }

    @Test fun statusRetryPolicy() {
        assertTrue(SelfUpdateCore.retryStatus(null))   // network
        assertTrue(SelfUpdateCore.retryStatus(500)); assertTrue(SelfUpdateCore.retryStatus(503)); assertTrue(SelfUpdateCore.retryStatus(429))
        assertFalse(SelfUpdateCore.retryStatus(200)); assertFalse(SelfUpdateCore.retryStatus(204))
        assertFalse(SelfUpdateCore.retryStatus(400)); assertFalse(SelfUpdateCore.retryStatus(401)); assertFalse(SelfUpdateCore.retryStatus(404))
    }

    @Test fun approvedFieldParse() {
        assertNull(offer().approved)                                       // older server: absent
        assertEquals(0, offer().run)
        assertEquals(false, SelfUpdateCore.offer(json().put("approved", false))!!.approved)
        assertEquals(true, SelfUpdateCore.offer(json().put("approved", true))!!.approved)
        assertNull(SelfUpdateCore.offer(json().put("approved", "no"))!!.approved) // not a bool = absent
        assertNull(SelfUpdateCore.offer(json().put("approved", JSONObject.NULL))!!.approved)
        assertEquals(4, SelfUpdateCore.offer(json().put("run", 4))!!.run)
        assertEquals(0, SelfUpdateCore.offer(json().put("run", -2))!!.run)
    }

    @Test fun approvalGate() {
        fun o(a: Any?) = SelfUpdateCore.offer(json(requested = true).apply { if (a != null) put("approved", a) })!!
        assertFalse(SelfUpdateCore.mustAwait(o(null), local = false))   // field absent: 1.1, no wait
        assertFalse(SelfUpdateCore.mustAwait(o(true), local = false))   // approved (setting off): at once
        assertTrue(SelfUpdateCore.mustAwait(o(false), local = false))   // present and false: hold
        assertFalse(SelfUpdateCore.mustAwait(o(false), local = true))   // "Install now" / manual on the TV
    }

    private fun me(app: JSONObject?) = JSONObject().put("name", "TV").apply { if (app != null) put("app_update", app) }.toString()

    @Test fun approvalPollAndCancel() {

        fun ap(status: Int?, body: String?) = SelfUpdateCore.approval(status, body, 32, sha)
        assertEquals(A.WAIT, ap(200, me(json(requested = true).put("approved", false))))
        assertEquals(A.GO, ap(200, me(json(requested = true).put("approved", true))))
        assertEquals(A.GO, ap(200, me(json(requested = true))))                  // field gone: go (older rules)
        assertEquals(A.CANCELLED, ap(200, me(null)))                             // no offer any more
        assertEquals(A.CANCELLED, ap(200, me(json(requested = false).put("approved", false)))) // request cancelled
        assertEquals(A.CANCELLED, ap(200, me(json(code = 33, requested = true).put("approved", true)))) // other version
        assertEquals(A.CANCELLED, ap(200, me(json(requested = true, s = "b".repeat(64)).put("approved", true)))) // other file
        assertEquals(A.CANCELLED, ap(200, me(json(code = 0, requested = true))))  // broken offer = none
        assertEquals(A.WAIT, ap(null, null))                                     // offline: keep waiting
        assertEquals(A.WAIT, ap(503, "{}")); assertEquals(A.WAIT, ap(401, "{}"))
        assertEquals(A.WAIT, ap(200, "<html>")); assertEquals(A.WAIT, ap(200, ""))
        assertEquals(A.GO, SelfUpdateCore.approval(200, me(json(requested = true).put("approved", true)), 32, sha.uppercase()))
    }

    @Test fun runResetsPause() {
        val until = 5_000_000L
        fun o(run: Int?, code: Int = 32) = SelfUpdateCore.offer(json(code = code, requested = true).apply { if (run != null) put("run", run) })!!
        assertEquals(until, SelfUpdateCore.pauseFor(o(3), 32, 3, until))   // same run that failed: pause holds
        assertEquals(0L, SelfUpdateCore.pauseFor(o(4), 32, 3, until))      // Retry in Zapp: new run, pause gone
        assertEquals(until, SelfUpdateCore.pauseFor(o(2), 32, 3, until))   // older run number: still paused
        assertEquals(0L, SelfUpdateCore.pauseFor(o(3, code = 33), 32, 3, until)) // other version: never paused
        assertEquals(until, SelfUpdateCore.pauseFor(o(null), 32, 0, until)) // older server (no run): 1.1 pause
        // gate with the result: requested, idle, now inside the pause
        val now = until - 1
        assertEquals(Gate.NOTICE, SelfUpdateCore.gate(o(3), 31, false, true, SelfUpdateCore.pauseFor(o(3), 32, 3, until), now))
        assertEquals(Gate.GO, SelfUpdateCore.gate(o(4), 31, false, true, SelfUpdateCore.pauseFor(o(4), 32, 3, until), now))
        assertEquals(Gate.GO, SelfUpdateCore.gate(o(3), 31, true, true, SelfUpdateCore.pauseFor(o(3), 32, 3, until), now)) // button
        assertEquals(Gate.WAIT, SelfUpdateCore.gate(o(4), 31, false, false, 0L, now))  // new run but playing: wait
    }

    @Test fun keepAwakeIdle() {
        val k = KeepAwake()
        assertFalse(k.idle)                      // page has not spoken: unknown = not idle
        k.page(false); assertTrue(k.idle)
        k.page(true); assertFalse(k.idle)
        k.page(false); k.native(true); assertFalse(k.idle)
        k.native(false); assertTrue(k.idle)
    }

    // ---- 1.1.2 background check-in ----

    @Test fun checkinOnlyOnSystemActions() {
        assertTrue(SelfUpdateCore.checkinAction("android.intent.action.MY_PACKAGE_REPLACED"))
        assertTrue(SelfUpdateCore.checkinAction("android.intent.action.BOOT_COMPLETED"))
        assertFalse(SelfUpdateCore.checkinAction("android.intent.action.LOCKED_BOOT_COMPLETED"))
        assertFalse(SelfUpdateCore.checkinAction("android.intent.action.PACKAGE_REPLACED"))
        assertFalse(SelfUpdateCore.checkinAction(null)); assertFalse(SelfUpdateCore.checkinAction(""))
    }

    @Test fun checkinNeedsTokenAndHost() {
        assertTrue(SelfUpdateCore.checkinGo("https://zapp.example.com", "tok"))
        assertFalse(SelfUpdateCore.checkinGo("https://zapp.example.com", null))   // not paired: nothing
        assertFalse(SelfUpdateCore.checkinGo("https://zapp.example.com", ""))
        assertFalse(SelfUpdateCore.checkinGo(null, "tok"))                         // no https hostname: nothing
        assertFalse(SelfUpdateCore.checkinGo("", "tok"))
        assertFalse(SelfUpdateCore.checkinGo(null, null))
    }

    @Test fun checkinBackoffAndGiveUp() {
        assertEquals(0L, SelfUpdateCore.checkinDelay(0))           // first try at once
        var last = -1L; var sum = 0L; var n = 0
        while (true) {
            val d = SelfUpdateCore.checkinDelay(n) ?: break
            assertTrue("grows", d >= last); last = d; sum += d; n++
        }
        assertTrue("a few tries: $n", n in 4..10)
        assertTrue("about 2 min: $sum", sum in 90_000L..150_000L)
        assertNull(SelfUpdateCore.checkinDelay(n)); assertNull(SelfUpdateCore.checkinDelay(n + 5))
        assertNull(SelfUpdateCore.checkinDelay(-1))
    }

    @Test fun checkinDoneOrRetry() {
        assertTrue(SelfUpdateCore.checkinDone(200))
        assertTrue(SelfUpdateCore.checkinDone(401))   // revoked: header seen or not, stop; the app handles it on start
        assertTrue(SelfUpdateCore.checkinDone(404))
        assertFalse(SelfUpdateCore.checkinDone(null)) // network not up yet
        assertFalse(SelfUpdateCore.checkinDone(429)); assertFalse(SelfUpdateCore.checkinDone(502)); assertFalse(SelfUpdateCore.checkinDone(503))
    }

    @Test fun checkinHoldUnderBroadcastLimit() {
        assertTrue(SelfUpdateCore.checkinHold(0, 5_000)); assertTrue(SelfUpdateCore.checkinHold(20_000, 15_000))
        assertFalse(SelfUpdateCore.checkinHold(20_000, 25_000))
        // worst case while held: hold limit + one try (8 s connect + 8 s read) stays under 60 s
        assertTrue(SelfUpdateCore.CHECKIN_HOLD + 16_000L < 60_000L)
        // simulate: every try fails at once -> receiver released before the wait that would pass the hold limit
        var t = 0L; var n = 0; var releasedAt = -1L
        while (true) {
            val d = SelfUpdateCore.checkinDelay(n) ?: break
            if (releasedAt < 0 && d > 0 && !SelfUpdateCore.checkinHold(t, d)) releasedAt = t
            t += d; n++
        }
        assertTrue(releasedAt in 1..SelfUpdateCore.CHECKIN_HOLD)
    }

    @Test fun installedReportOnlyWithMarker() {
        assertFalse(SelfUpdateCore.installedReport(0, 33))   // adb / store install: check-in only, no installed report
        assertTrue(SelfUpdateCore.installedReport(33, 33))   // our installer committed 33, 33 runs
        assertTrue(SelfUpdateCore.installedReport(33, 34))
        assertFalse(SelfUpdateCore.installedReport(34, 33))  // marker for a newer build not in yet
        assertFalse(SelfUpdateCore.installedReport(-1, 33))
    }
}
