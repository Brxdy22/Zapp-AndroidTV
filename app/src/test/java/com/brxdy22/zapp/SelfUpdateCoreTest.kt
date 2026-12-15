package com.brxdy22.zapp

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
        for (s in listOf("downloading", "verifying", "awaiting-confirm", "installed", "failed")) assertNotNull(SelfUpdateCore.statusBody(s))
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

    @Test fun pctSteps() {
        assertNull(SelfUpdateCore.pctStep(10, 100, 0))
        assertEquals(25, SelfUpdateCore.pctStep(30, 100, 0))
        assertNull(SelfUpdateCore.pctStep(40, 100, 25))
        assertEquals(75, SelfUpdateCore.pctStep(80, 100, 25))
        assertEquals(100, SelfUpdateCore.pctStep(100, 100, 75))
        assertNull(SelfUpdateCore.pctStep(1, 0, 0))
    }

    @Test fun keepAwakeIdle() {
        val k = KeepAwake()
        assertFalse(k.idle)                      // page has not spoken: unknown = not idle
        k.page(false); assertTrue(k.idle)
        k.page(true); assertFalse(k.idle)
        k.page(false); k.native(true); assertFalse(k.idle)
        k.native(false); assertTrue(k.idle)
    }
}
