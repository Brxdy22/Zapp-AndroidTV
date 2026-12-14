package com.brxdy22.zapp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.1 adb test aid: arg checks, key names, clip, log lines. */
class ZappTestCoreTest {
    @Test fun check() {
        assertNull(ZappTestCore.check("state", null))
        assertNull(ZappTestCore.check("focus", null))
        assertNull(ZappTestCore.check("eval", "1+1"))
        assertNull(ZappTestCore.check("np", "{\"cmd\":\"pause\"}"))
        assertNull(ZappTestCore.check("key", "DPAD_DOWN"))
        assertNotNull(ZappTestCore.check(null, null))
        assertNotNull(ZappTestCore.check("rm", null))
        assertNotNull(ZappTestCore.check("eval", null))
        assertNotNull(ZappTestCore.check("eval", "  "))
        assertNotNull(ZappTestCore.check("key", null))
        assertNotNull(ZappTestCore.check("np", ""))
        assertNotNull(ZappTestCore.check("eval", "x".repeat(ZappTestCore.MAX_ARG + 1)))
        assertNull(ZappTestCore.check("eval", "x".repeat(ZappTestCore.MAX_ARG)))
        // 0.9.3: native on|off|reset, prefs without arg
        assertNull(ZappTestCore.check("prefs", null))
        listOf("on", "off", "reset", " ON ").forEach { assertNull(it, ZappTestCore.check("native", it)) }
        assertNotNull(ZappTestCore.check("native", null))
        assertNotNull(ZappTestCore.check("native", "web"))
        assertEquals("on", ZappTestCore.nativeArg(" On"))
        assertNull(ZappTestCore.nativeArg("maybe"))
    }

    @Test fun keyName() {
        assertEquals("KEYCODE_DPAD_DOWN", ZappTestCore.keyName("DPAD_DOWN"))
        assertEquals("KEYCODE_DPAD_DOWN", ZappTestCore.keyName("dpad_down"))
        assertEquals("KEYCODE_DPAD_CENTER", ZappTestCore.keyName(" KEYCODE_DPAD_CENTER "))
        assertEquals("KEYCODE_BACK", ZappTestCore.keyName("back"))
        assertEquals("20", ZappTestCore.keyName("20"))
        assertNull(ZappTestCore.keyName("0"))
        assertNull(ZappTestCore.keyName("9999"))
        assertNull(ZappTestCore.keyName(null))
        assertNull(ZappTestCore.keyName(""))
        assertNull(ZappTestCore.keyName("DPAD DOWN"))
        assertNull(ZappTestCore.keyName("KEYCODE_"))
        assertNull(ZappTestCore.keyName("a;b"))
    }

    @Test fun clipAndChunks() {
        assertEquals("", ZappTestCore.clip(null))
        assertEquals("abc", ZappTestCore.clip("abc"))
        val c = ZappTestCore.clip("x".repeat(5000))
        assertTrue(c.startsWith("x".repeat(4096)) && c.endsWith("...(5000)"))
        assertEquals(listOf("short"), ZappTestCore.chunks("short"))
        val p = ZappTestCore.chunks("y".repeat(8000))
        assertEquals(3, p.size)
        assertTrue(p[0].startsWith("[1/3] ") && p[2].startsWith("[3/3] "))
        assertTrue(p.all { it.length < 4000 })
    }

    @Test fun line() {
        val o = JSONObject(ZappTestCore.line("eval", true, "r", "\"hi\""))
        assertEquals("eval", o.getString("cmd")); assertTrue(o.getBoolean("ok")); assertEquals("\"hi\"", o.getString("r"))
        val e = JSONObject(ZappTestCore.line(null, false, "err", null))
        assertEquals("", e.getString("cmd")); assertTrue(e.isNull("err"))
        val s = JSONObject(ZappTestCore.line("state", true, "s", JSONObject().put("live", true)))
        assertTrue(s.getJSONObject("s").getBoolean("live"))
    }

    // 0.9.2: one bad field -> "<k>_err" with class, message and the top 3 frames; the rest of the line still there
    @Test fun safeFieldsAndErr() {
        fun boom(): Any? = (null as String?)!!.length
        val o = JSONObject().safe("a") { 1 }.safe("b") { boom() }.safe("c") { null }.safe("d") { "x" }
        assertEquals(1, o.getInt("a")); assertEquals("x", o.getString("d")); assertTrue(o.isNull("c"))
        assertTrue(!o.has("b"))
        val e = o.getString("b_err")
        assertTrue(e, e.startsWith("java.lang.NullPointerException") && e.contains(" @ ") && e.contains("ZappTestCoreTest"))
        assertTrue(e, e.substringAfter(" @ ").split(" < ").size <= 3)
        val t = IllegalStateException("m"); t.stackTrace = emptyArray()
        assertEquals("java.lang.IllegalStateException: m", ZappTestCore.err(t))
        val n = JSONObject().safe("x") { throw IllegalStateException("bad") }
        assertTrue(n.getString("x_err").startsWith("java.lang.IllegalStateException: bad @ "))
    }
}
