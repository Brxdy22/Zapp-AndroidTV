package com.brxdy22.zapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Server address parse, navigation allow-list (only the Zapp origin stays in the WebView), update compare. */
class NavTest {
    private val base = "http://192.168.1.10:9393"

    @Test fun backOnlyToOwnOrigin() {
        val s = "https://zapp.example.com"
        assertTrue(Nav.backOk(s, "https://zapp.example.com/#/live"))
        assertTrue(Nav.backOk(s, "https://zapp.example.com:443/#/vod/movie/1/play"))
        assertFalse(Nav.backOk(s, "about:blank"))                       // server switch / unpair left this behind
        assertFalse(Nav.backOk(s, "https://old.example.com/#/live"))    // previous server: goBack skips the nav lock
        assertFalse(Nav.backOk(s, "http://zapp.example.com/"))          // other scheme = other origin
        assertFalse(Nav.backOk(s, "data:text/html,x"))
        assertFalse(Nav.backOk(s, null))                                // root: no previous entry
        assertFalse(Nav.backOk(null, "https://zapp.example.com/"))      // no server
    }

    @Test fun parseServerOk() {
        assertEquals("http://192.168.1.10:9393", Nav.parseServer("http://192.168.1.10:9393"))
        assertEquals("http://192.168.1.10:9393", Nav.parseServer("  192.168.1.10:9393/ "))
        assertEquals("https://zapp.example.com", Nav.parseServer("HTTPS://Zapp.Example.com/"))
        assertEquals("http://tv.local", Nav.parseServer("tv.local"))
        assertEquals("http://[::1]:9393", Nav.parseServer("http://[::1]:9393"))
    }

    @Test fun parseServerRefuses() {
        for (u in listOf(null, "", "   ", "javascript:alert(1)", "file:///sdcard/x.html", "intent://x#Intent;end",
                "ftp://host", "http://", "http://user:pw@host", "http://host/path", "http://host/?q=1",
                "http://host/#/settings", "http://host:99999", "http://ho st", "content://com.brxdy22.zapp.art/x",
                "data:text/html,hi", "http://host:0")) assertNull(u, Nav.parseServer(u))
    }

    @Test fun effective() {
        assertNull(Nav.effective(null, Nav.PLACEHOLDER))                     // first run: ask
        assertEquals(base, Nav.effective(base, Nav.PLACEHOLDER))
        assertEquals("http://a.lan:1", Nav.effective(null, "http://a.lan:1")) // build default
        assertEquals(base, Nav.effective("$base/", "http://a.lan:1"))        // saved wins
        assertEquals("http://a.lan:1", Nav.effective("junk url", "http://a.lan:1"))
    }

    @Test fun staysOnServer() {
        for (u in listOf("$base/", "$base/#/live", "$base/api/vod/movies/1/play?st=x", "HTTP://192.168.1.10:9393/x"))
            assertEquals(u, Nav.Go.STAY, Nav.decide(base, u))
        assertEquals(Nav.Go.STAY, Nav.decide("https://z.example.com", "https://z.example.com:443/x"))
        assertEquals(Nav.Go.STAY, Nav.decide("http://z.example.com", "http://z.example.com:80/"))
    }

    @Test fun otherHostsOpenOutside() {
        for (u in listOf("http://192.168.1.10:9394/", "https://192.168.1.10:9393/", "http://192.168.1.11:9393/",
                "https://www.themoviedb.org/movie/1", "http://evil.example/phish", "http://192.168.1.10/"))
            assertEquals(u, Nav.Go.EXTERNAL, Nav.decide(base, u))
    }

    @Test fun nonWebBlocked() {
        for (u in listOf(null, "", "javascript:alert(1)", "intent://scan/#Intent;scheme=zxing;end", "file:///etc/hosts",
                "content://x/y", "market://details?id=x", "data:text/html,x", "http://user@192.168.1.10:9393/", "zapp://live"))
            assertEquals(u.toString(), Nav.Go.BLOCK, Nav.decide(base, u))
    }

    @Test fun noServerNoOrigin() {
        assertFalse(Nav.sameOrigin("", "$base/"))
        assertFalse(Nav.sameOrigin(base, null))
        assertTrue(Nav.sameOrigin(base, "$base/x"))
    }

    @Test fun header() = assertEquals("ZappTV/0.6.0", Nav.appHeader("0.6.0"))

    @Test fun versions() {
        assertTrue(Nav.newer("v0.6.1", "0.6.0"))
        assertTrue(Nav.newer("0.7", "0.6.0"))
        assertTrue(Nav.newer("1.0", "0.9.9"))
        assertTrue(Nav.newer("0.10.0", "0.9.0"))
        assertFalse(Nav.newer("v0.6.0", "0.6.0"))
        assertFalse(Nav.newer("0.6", "0.6.0"))
        assertFalse(Nav.newer("0.5.9", "0.6.0"))
        assertFalse(Nav.newer("1.0-rc1", "0.6.0")) // pre-release tags never nag
        assertFalse(Nav.newer(null, "0.6.0"))
        assertFalse(Nav.newer("", "0.6.0"))
        assertFalse(Nav.newer("latest", "0.6.0"))
        assertEquals(listOf(1, 0), Nav.ver("v1.0"))
        // current may be a pre-release (1.0-rc1): the plain release and later are newer, earlier ones not
        assertTrue(Nav.newer("v1.0", "1.0-rc1"))
        assertTrue(Nav.newer("1.0.1", "1.0-rc1"))
        assertFalse(Nav.newer("0.9.6", "1.0-rc1"))
        assertFalse(Nav.newer("1.0-rc2", "1.0-rc1"))
        assertFalse(Nav.newer("1.0", "1.0"))
        assertFalse(Nav.newer("v1.0", "1.0")) // 1.0 sees its own release tag as not newer
        assertTrue(Nav.newer("v1.0.1", "1.0"))
        assertFalse(Nav.newer("1.0", "junk-rc1"))
    }
}
