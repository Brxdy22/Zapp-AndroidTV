package com.brxdy22.zapp

import com.brxdy22.zapp.NpCore.Cmd
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Native player bridge. */
class NpCoreTest {
    private val base = "https://zapp.example.org"

    // --- command parser
    @Test fun openFull() {
        val c = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/12/play?mode=direct&cap=v:h264","kind":"movie",
            "startMs":61000,"live":false,"latency":null,"audio":1,"text":null,"title":"A \"film\"","fmt":"file","id":7}""")
        assertEquals(Cmd.Open("/api/vod/movies/12/play?mode=direct&cap=v:h264", "movie", 61000, false, null, 1, null,
            "A \"film\"", "file", 7), c)
    }

    @Test fun openDefaults() {
        val c = NpCore.parse("""{"cmd":"open","path":"/api/live/5/index.m3u8?v=1","kind":"live","latency":4000.7}""") as Cmd.Open
        assertEquals("hls", c.fmt); assertTrue(c.live); assertEquals(4000L, c.latencyMs); assertEquals(0L, c.startMs)
        assertEquals(0L, c.id); assertNull(c.audio); assertNull(c.text); assertEquals("", c.title)
        val v = NpCore.parse("""{"cmd":"open","path":"/api/vod/episodes/3/play?mode=remux","startMs":-5}""") as Cmd.Open
        assertEquals("file", v.fmt); assertEquals("movie", v.kind); assertFalse(v.live); assertEquals(0L, v.startMs)
    }

    @Test fun simpleCommands() {
        assertEquals(Cmd.Play, NpCore.parse("""{"cmd":"play"}"""))
        assertEquals(Cmd.Pause, NpCore.parse("""{"cmd":"pause"}"""))
        assertEquals(Cmd.Stop, NpCore.parse("""{"cmd":"stop"}"""))
        assertEquals(Cmd.Seek(90500), NpCore.parse("""{"cmd":"seek","ms":90500.9}"""))
        assertEquals(Cmd.Seek(0), NpCore.parse("""{"cmd":"seek","ms":-3}"""))
        assertEquals(Cmd.Audio(2), NpCore.parse("""{"cmd":"audio","i":2}"""))
        assertEquals(Cmd.Text(null), NpCore.parse("""{"cmd":"text","i":null}"""))
        assertEquals(Cmd.Text(0), NpCore.parse("""{"cmd":"text","i":0}"""))
        assertEquals(Cmd.Video(true), NpCore.parse("""{"cmd":"video","off":true}"""))
        assertEquals(Cmd.Rect(1.0, 2.0, 3.0, 4.0), NpCore.parse("""{"cmd":"rect","x":1,"y":2,"w":3,"h":4}"""))
    }

    // --- 1.4 rect (npVer 9)
    @Test fun rectParse() {
        assertEquals(Cmd.Rect(10.5, 20.0, 320.0, 180.0, 1280.0, 720.0),
            NpCore.parse("""{"cmd":"rect","x":10.5,"y":20,"w":320,"h":180,"vw":1280,"vh":720}"""))
        val full = NpCore.parse("""{"cmd":"rect"}""") as Cmd.Rect
        assertTrue(full.full)
        assertTrue((NpCore.parse("""{"cmd":"rect","x":5,"y":5,"w":0,"h":100}""") as Cmd.Rect).full)
        assertTrue((NpCore.parse("""{"cmd":"rect","w":100,"h":-4}""") as Cmd.Rect).full)  // clamped to 0 = full
        assertFalse((NpCore.parse("""{"cmd":"rect","w":1,"h":1}""") as Cmd.Rect).full)
        assertEquals(Cmd.Rect(0.0, 0.0, 10.0, 10.0), NpCore.parse("""{"cmd":"rect","x":null,"w":10,"h":10,"vw":null}"""))
        // clamps
        assertEquals(Cmd.Rect(-NpCore.RECT_MAX, NpCore.RECT_MAX, NpCore.RECT_MAX, 5.0, 0.0, 0.0),
            NpCore.parse("""{"cmd":"rect","x":-1e9,"y":1e9,"w":1e12,"h":5,"vw":-3,"vh":0}"""))
        // bad values
        assertEquals(Cmd.Bad("rect"), NpCore.parse("""{"cmd":"rect","x":"10","w":10,"h":10}"""))
        assertEquals(Cmd.Bad("rect"), NpCore.parse("""{"cmd":"rect","w":true,"h":10}"""))
        assertEquals(Cmd.Bad("rect"), NpCore.parse("""{"cmd":"rect","w":10,"h":10,"vw":"1280"}"""))
        assertEquals(Cmd.Bad("rect"), NpCore.parse("""{"cmd":"rect","w":[1],"h":10}"""))
    }

    @Test fun rectBox() {
        fun r(x: Double, y: Double, w: Double, h: Double, vw: Double = 0.0, vh: Double = 0.0) = Cmd.Rect(x, y, w, h, vw, vh)
        // full / none / not laid out -> null
        assertNull(NpCore.rectBox(null, 0, 0, 1920, 1080, 2f, 1920, 1080))
        assertNull(NpCore.rectBox(r(0.0, 0.0, 0.0, 0.0), 0, 0, 1920, 1080, 2f, 1920, 1080))
        assertNull(NpCore.rectBox(r(10.0, 10.0, 100.0, 100.0), 0, 0, 1920, 1080, 2f, 0, 1080))
        // viewport size sent: scale = web px / vw (TV zoom, density, WebView scale all folded in)
        assertEquals(listOf(1440, 765, 420, 237),
            NpCore.rectBox(r(960.0, 510.0, 280.0, 158.0, 1280.0, 720.0), 0, 0, 1920, 1080, 2f, 1920, 1080)!!.toList())
        // no viewport size: CSS px x density
        assertEquals(listOf(200, 100, 640, 360),
            NpCore.rectBox(r(100.0, 50.0, 320.0, 180.0), 0, 0, 1920, 1080, 2f, 1920, 1080)!!.toList())
        // bad density -> 1
        assertEquals(listOf(100, 50, 320, 180),
            NpCore.rectBox(r(100.0, 50.0, 320.0, 180.0), 0, 0, 1920, 1080, Float.NaN, 1920, 1080)!!.toList())
        // WebView offset in root added
        assertEquals(listOf(110, 70, 320, 180),
            NpCore.rectBox(r(100.0, 50.0, 320.0, 180.0), 10, 20, 1900, 1060, 1f, 1920, 1080)!!.toList())
        // the whole viewport (or within 0.5 %) = full screen
        assertNull(NpCore.rectBox(r(0.0, 0.0, 1280.0, 720.0, 1280.0, 720.0), 0, 0, 1920, 1080, 1.5f, 1920, 1080))
        assertNull(NpCore.rectBox(r(2.0, 1.0, 1277.0, 718.0, 1280.0, 720.0), 0, 0, 1920, 1080, 1.5f, 1920, 1080))
        assertNull(NpCore.rectBox(r(-50.0, -50.0, 5000.0, 5000.0, 1280.0, 720.0), 0, 0, 1920, 1080, 1.5f, 1920, 1080))
        // just inside the margin is not full
        assertEquals(listOf(0, 0, 1900, 1080),
            NpCore.rectBox(r(0.0, 0.0, 1900.0, 1080.0, 1920.0, 1080.0), 0, 0, 1920, 1080, 1f, 1920, 1080)!!.toList())
        // clipped to the root
        assertEquals(listOf(1800, 1000, 120, 80),
            NpCore.rectBox(r(1800.0, 1000.0, 400.0, 300.0), 0, 0, 1920, 1080, 1f, 1920, 1080)!!.toList())
        // off screen: a 2 x 2 box at the edge, never full screen
        assertEquals(listOf(1918, 1078, 2, 2),
            NpCore.rectBox(r(3000.0, 3000.0, 100.0, 100.0), 0, 0, 1920, 1080, 1f, 1920, 1080)!!.toList())
        assertEquals(listOf(0, 0, 2, 2),
            NpCore.rectBox(r(-500.0, -500.0, 100.0, 100.0), 0, 0, 1920, 1080, 1f, 1920, 1080)!!.toList())
    }

    @Test fun aspectInBox() {
        assertEquals("fit", NpAspect.inBox("fill")); assertEquals("fit", NpAspect.inBox("zoom"))
        assertEquals("fit", NpAspect.inBox("fit")); assertEquals("stretch", NpAspect.inBox("stretch"))
        assertEquals("169", NpAspect.inBox("169")); assertEquals("43", NpAspect.inBox("43"))
    }

    @Test fun badCommands() {
        assertEquals(Cmd.Bad("empty"), NpCore.parse(null))
        assertEquals(Cmd.Bad("json"), NpCore.parse("not json"))
        assertEquals(Cmd.Bad("no_cmd"), NpCore.parse("{}"))
        assertEquals(Cmd.Bad("unknown_cmd"), NpCore.parse("""{"cmd":"exec"}"""))
        assertEquals(Cmd.Bad("seek_ms"), NpCore.parse("""{"cmd":"seek","ms":"10"}"""))
        assertEquals(Cmd.Bad("too_long"), NpCore.parse("{\"cmd\":\"play\",\"x\":\"" + "a".repeat(9000) + "\"}"))
        assertEquals(Cmd.Bad("kind"), NpCore.parse("""{"cmd":"open","path":"/api/x","kind":"youtube"}"""))
        assertEquals(Cmd.Bad("fmt"), NpCore.parse("""{"cmd":"open","path":"/api/x","fmt":"dash"}"""))
        assertEquals(Cmd.Bad("path"), NpCore.parse("""{"cmd":"open"}"""))
        assertEquals(Cmd.Bad("path"), NpCore.parse("""{"cmd":"open","path":"https://evil.example/api/x"}"""))
    }

    // --- origin check
    @Test fun pathRules() {
        assertTrue(NpCore.pathOk("/api/vod/movies/1/play?mode=direct&cap=v:h264,hevc;a:aac"))
        listOf(
            "api/x", "/static/x", "//evil.example/api/x", "/api//x", "/api/../admin", "/api/./x", "/api/x y",
            "/api/x\\y", "/api/x#f", "/api/x?dt=abc", "/api/x?a=1&st=sig", "/api/x?token=1", "/api/é",
            "https://zapp.example.org/api/x", "/api/" + "a".repeat(2100),
        ).forEach { assertFalse(it, NpCore.pathOk(it)) }
        assertTrue(NpCore.pathOk("/api/x?width=1")) // "dt=" only as a whole parameter name
    }

    @Test fun baseRules() {
        assertTrue(NpCore.baseOk(base))
        assertTrue(NpCore.baseOk("https://zapp.example.org:8443"))
        listOf(null, "", "http://zapp.example.org", "https://192.168.1.10", "https://192.168.1.10:9393",
            "http://192.168.1.10:9393", "https://[fd00::1]", "https://zapp", "ftp://zapp.example.org").forEach {
            assertFalse(it.toString(), NpCore.baseOk(it))
        }
    }

    @Test fun resolveAndAllowed() {
        assertEquals("$base/api/vod/movies/1/play?mode=direct", NpCore.resolve(base, "/api/vod/movies/1/play?mode=direct"))
        assertEquals("$base/api/x", NpCore.resolve("$base/", "/api/x"))
        assertNull(NpCore.resolve("http://zapp.example.org", "/api/x"))
        assertNull(NpCore.resolve(base, "//evil.example/api/x"))
        assertTrue(NpCore.allowed(base, "$base/api/live/1/seg/3.ts"))
        assertTrue(NpCore.allowed(base, "https://ZAPP.example.org:443/api/x"))
        assertFalse(NpCore.allowed(base, "https://zapp.example.org.evil.example/api/x"))
        assertFalse(NpCore.allowed(base, "http://zapp.example.org/api/x"))
        assertFalse(NpCore.allowed(base, "https://zapp.example.org:8443/api/x"))
        assertFalse(NpCore.allowed(base, "https://user@zapp.example.org/api/x"))
        assertFalse(NpCore.allowed(base, "https://www.youtube.com/x"))
        assertFalse(NpCore.allowed("http://192.168.1.10:9393", "http://192.168.1.10:9393/api/x"))
        assertFalse(NpCore.allowed(base, null))
    }

    // --- fallback counter
    @Test fun failCounter() {
        val h = 3600_000L
        var s: String? = null
        s = NpFails.add(s, 1_000 * h); assertFalse(NpFails.tripped(s, 1_000 * h))
        s = NpFails.add(s, 1_010 * h); assertFalse(NpFails.tripped(s, 1_010 * h))
        // first one is 25 h old by now: still only 2 in the window
        s = NpFails.add(s, 1_025 * h); assertEquals(2, NpFails.count(s, 1_025 * h)); assertFalse(NpFails.tripped(s, 1_025 * h))
        s = NpFails.add(s, 1_026 * h); assertTrue(NpFails.tripped(s, 1_026 * h))
        assertEquals(3, s.split(',').size)
        assertFalse(NpFails.tripped(s, 1_060 * h)) // a day later: forgotten
        assertEquals(0, NpFails.count("junk,,x", 5))
        assertTrue(NpFails.counts("decoder")); assertTrue(NpFails.counts("unsupported"))
        listOf("http", "network", "origin", "disabled", "behind_live", "source", "parse", "stuck").forEach { assertFalse(it, NpFails.counts(it)) }
    }

    // --- event JSON
    @Test fun eventJson() {
        assertEquals("""{"ev":"playing","id":7}""", NpEv.state("playing", 7))
        assertEquals("""{"ev":"ready","id":7,"dur":5400000,"live":false}""", NpEv.ready(7, 5_400_000, false))
        assertEquals("""{"ev":"pos","id":7,"pos":1500,"dur":-1,"seekStart":0,"seekEnd":-1,"rate":1,"at":1700000000000,"buf":-1,"edge":-1}""",
            NpEv.pos(7, 1500, -1, 0, -1, 1f, 1_700_000_000_000, -1))
        assertEquals("""{"ev":"size","id":1,"w":3840,"h":2160,"par":1}""", NpEv.size(1, 3840, 2160, 1f))
        assertEquals("""{"ev":"mode","id":1,"fps":23.976,"hdr":"hdr10","audio":"pass:eac3","vcodec":"video/hevc","acodec":"audio/eac3","dec":"","adec":"","fx":"","afr":"","hout":""}""",
            NpEv.mode(1, 23.976025f, "hdr10", "pass:eac3", "video/hevc", "audio/eac3", "", ""))
        assertEquals("""{"ev":"stopped","id":2,"why":"app"}""", NpEv.stopped(2, "app"))
        assertEquals("""{"ok":true}""", NpEv.reply(null))
        assertEquals("""{"ok":false,"err":"origin"}""", NpEv.reply("origin"))
        val e = NpEv.error(3, "http", 503, "{\"error\":\"busy\"}\n</script>", true, false, "ERROR_CODE_IO_BAD_HTTP_STATUS")
        val o = JSONObject(e)
        assertEquals("http", o.getString("code")); assertEquals(503, o.getInt("http"))
        assertEquals("{\"error\":\"busy\"}\n</script>", o.getString("body")); assertTrue(o.getBoolean("first"))
        assertFalse(e.contains("</")) // '<' escaped: safe inside the page script
        assertEquals(500, JSONObject(NpEv.error(1, "http", 500, "x".repeat(900), false, false, "")).getString("body").length)
        assertEquals("0", NpEv.f3(Float.NaN)); assertEquals("59.94", NpEv.f3(59.94006f))
    }

    @Test fun eventJsIsOneSafeStringArgument() {
        val js = NpEv.js(NpEv.state("paused", 1))
        assertEquals("window.zappNP&&window.zappNP.ev(\"{\\\"ev\\\":\\\"paused\\\",\\\"id\\\":1}\")", js)
        val weird = NpEv.js(NpEv.error(1, "http", 502, "a\u2028b'c\"", true, false, ""))
        assertFalse(weird.contains("\u2028"))
        assertTrue(weird.contains("\\\\u2028"))
    }

    // --- APK 0.8.1
    @Test fun openAudioTextRep() {
        val c = NpCore.parse("""{"cmd":"open","path":"/api/vod/episodes/3/play?mode=direct","kind":"episode","fmt":"file",
            "audio":2,"text":1.0,"rep":{"kind":"episode","id":12,"sid":34},"id":9}""") as Cmd.Open
        assertEquals(2, c.audio); assertEquals(1, c.text); assertEquals(NpCore.Rep("episode", 12, 34), c.rep)
        val m = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play","rep":{"kind":"movie","id":9007199254740991,"sid":null}}""") as Cmd.Open
        assertEquals(NpCore.Rep("movie", 9007199254740991, null), m.rep); assertNull(m.audio); assertNull(m.text)
        assertEquals(NpCore.Rep("movie", 5, null), NpCore.rep(JSONObject("""{"kind":"movie","id":5}""")))
        assertNull((NpCore.parse("""{"cmd":"open","path":"/api/x","rep":null}""") as Cmd.Open).rep)
        assertNull((NpCore.parse("""{"cmd":"open","path":"/api/x"}""") as Cmd.Open).rep)
    }

    @Test fun badRepIsNullNotError() {
        for (r in listOf("""{"kind":"dvr","id":1}""", """{"kind":"movie"}""", """{"kind":"movie","id":0}""",
            """{"kind":"movie","id":-3}""", """{"kind":"movie","id":1.5}""", """{"kind":"movie","id":"12"}""",
            """{"kind":"movie","id":9007199254740992}""", """{"kind":"movie","id":1,"sid":0}""",
            """{"kind":"movie","id":1,"sid":"x"}""", """{"kind":1,"id":1}""", "[1]", "\"movie\"", "7")) {
            val c = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play","rep":$r}""")
            assertTrue(r, c is Cmd.Open); assertNull(r, (c as Cmd.Open).rep)
        }
        // bad audio/text numbers: open stays ok, value null (0.8.0 rule)
        val c = NpCore.parse("""{"cmd":"open","path":"/api/x","audio":"2","text":true}""") as Cmd.Open
        assertNull(c.audio); assertNull(c.text)
        assertEquals(-1, (NpCore.parse("""{"cmd":"open","path":"/api/x","text":-1}""") as Cmd.Open).text)
    }

    private fun trk(type: Char, g: Int, t: Int, lang: String? = "en", label: String? = "", mime: String? = "audio/eac3",
                    ch: Int = 6, def: Boolean = false, forced: Boolean = false, sel: Boolean = false, ok: Boolean = true) =
        NpCore.Trk(type, g, t, lang, label, mime, ch, def, forced, sel, ok)

    @Test fun flattenOrderAndCaps() {
        val raw = listOf(trk('v', 0, 0), trk('a', 1, 0, lang = "und"), trk('t', 2, 0, lang = null, mime = null),
            trk('a', 3, 0, label = "L".repeat(150), ch = -1), trk('a', 3, 1, lang = "pt-br"))
        val (a, t) = NpCore.flatten(raw)
        assertEquals(listOf(1 to 0, 3 to 0, 3 to 1), a.map { it.group to it.track })
        assertEquals("", a[0].lang); assertEquals("pt-br", a[2].lang); assertEquals(100, a[1].label!!.length); assertEquals(-1, a[1].ch)
        assertEquals(1, t.size); assertEquals("", t[0].lang); assertEquals("", t[0].mime)
        val many = (0 until 80).map { trk('a', it, 0) } + (0 until 70).map { trk('t', 100 + it, 0) }
        val (ma, mt) = NpCore.flatten(many)
        assertEquals(64, ma.size); assertEquals(64, mt.size); assertEquals(63, ma.last().group)
    }

    @Test fun tracksEventJson() {
        val (a, t) = NpCore.flatten(listOf(
            trk('a', 0, 0, label = "English 5.1", def = true, sel = true),
            trk('t', 1, 0, mime = "application/x-subrip", ch = -1),
            trk('t', 2, 0, lang = "fr", label = "Forced \"FR\" </b>\u2028", mime = "application/pgs", forced = true, sel = true, ok = false)))
        val j = NpEv.tracks(7, a, t)
        assertEquals("""{"ev":"tracks","id":7,"audio":[{"lang":"en","label":"English 5.1","mime":"audio/eac3","ch":6,"def":true,"sel":true,"ok":true}],""" +
            """"text":[{"lang":"en","label":"","mime":"application/x-subrip","def":false,"forced":false,"sel":false,"ok":true},""" +
            """{"lang":"fr","label":"Forced \"FR\" \u003c/b>\u2028","mime":"application/pgs","def":false,"forced":true,"sel":true,"ok":false}]}""", j)
        assertEquals("Forced \"FR\" </b>\u2028", JSONObject(j).getJSONArray("text").getJSONObject(1).getString("label"))
        assertEquals("""{"ev":"tracks","id":1,"audio":[],"text":[]}""", NpEv.tracks(1, emptyList(), emptyList()))
        // caps also enforced by the event itself (unflattened input)
        val big = (0 until 70).map { trk('a', it, 0, label = "x".repeat(300)) }
        val o = JSONObject(NpEv.tracks(1, big, emptyList()))
        assertEquals(64, o.getJSONArray("audio").length()); assertEquals(100, o.getJSONArray("audio").getJSONObject(0).getString("label").length)
    }

    @Test fun posBufAndModeDecoders() {
        assertEquals("""{"ev":"pos","id":7,"pos":61500,"dur":5400000,"seekStart":0,"seekEnd":5400000,"rate":1,"at":5,"buf":65000,"edge":-1}""",
            NpEv.pos(7, 61500, 5_400_000, 0, 5_400_000, 1f, 5, 65000))
        assertEquals("""{"ev":"mode","id":7,"fps":23.976,"hdr":"sdr","audio":"pcm","vcodec":"video/hevc","acodec":"audio/eac3",""" +
            """"dec":"c2.x.hevc.decoder","adec":"OMX.\"a\"","fx":"","afr":"","hout":""}""",
            NpEv.mode(7, 23.976f, "sdr", "pcm", "video/hevc", "audio/eac3", "c2.x.hevc.decoder", "OMX.\"a\""))
    }

    @Test fun resumeBodyGuard() {
        val r = NpCore.Rep("episode", 12, 34)
        assertEquals("""{"kind":"episode","id":12,"sid":34,"pos":62,"dur":5400,"ev":"stop"}""", NpCore.resumeBody(r, 61_500, 5_400_000))
        assertEquals("""{"kind":"movie","id":5,"sid":null,"pos":1,"dur":90,"ev":"stop"}""", NpCore.resumeBody(NpCore.Rep("movie", 5, null), 1_000, 89_600))
        assertEquals("""{"kind":"movie","id":5,"sid":null,"pos":90,"dur":90,"ev":"stop"}""", NpCore.resumeBody(NpCore.Rep("movie", 5, null), 90_000, 90_000))
        assertNull(NpCore.resumeBody(null, 61_500, 5_400_000))   // no rep
        assertNull(NpCore.resumeBody(r, 61_500, -1))             // dur unknown
        assertNull(NpCore.resumeBody(r, 61_500, 0))
        assertNull(NpCore.resumeBody(r, 0, 5_400_000))           // pos 0
        assertNull(NpCore.resumeBody(r, 400, 5_400_000))         // rounds to 0
        assertNull(NpCore.resumeBody(r, -5, 5_400_000))
        assertNull(NpCore.resumeBody(r, 92_000, 90_000))         // pos > dur
        assertNull(NpCore.resumeBody(r, 100, 300))               // dur rounds to 0
        assertEquals(10, NpCore.VER) // 0.8.4
    }

    // --- 0.8.2: native default, buffer class, stall stats
    @Test fun nativeIsDefaultExplicitKept() {
        assertTrue(NpPref.wanted(null))    // never chosen (new install, 0.8.0/0.8.1 user who left Web default)
        assertTrue(NpPref.wanted(true))
        assertFalse(NpPref.wanted(false))  // explicit Web, or the 3-in-24 h auto-off
    }

    @Test fun bufferClassByRam() {
        val gb = 1_000_000_000L
        assertEquals("hi", NpBuf.plan(2_260_000_000L, false).cls)   // Sony
        assertEquals("hi", NpBuf.plan(1_880_000_000L, false).cls)   // onn
        assertEquals("lo", NpBuf.plan(1_260_000_000L, false).cls)   // Fire Stick 4K
        assertEquals("lo", NpBuf.plan(4 * gb, true).cls)           // lowRam flag wins
        assertEquals("lo", NpBuf.plan(0, false).cls)               // unknown
        val h = NpBuf.HI
        assertEquals(listOf(45_000, 60_000, 750, 1_500, 64 * 1024 * 1024), listOf(h.minMs, h.maxMs, h.playMs, h.rebufMs, h.bytes))
        val l = NpBuf.LO
        assertEquals(listOf(20_000, 30_000, 750, 1_500, 48 * 1024 * 1024), listOf(l.minMs, l.maxMs, l.playMs, l.rebufMs, l.bytes))
    }

    @Test fun stallStats() {
        val s = NpStats()
        s.open(1_000)
        assertFalse(s.waiting(1_100, false))          // start-up buffering is not a stall
        assertTrue(s.firstFrame(1_812)); assertEquals(812L, s.ff)
        assertFalse(s.firstFrame(2_000))              // once
        assertFalse(s.waiting(3_000, true))           // seek buffering is not a stall
        assertTrue(s.waiting(5_000, false)); assertEquals(1, s.n)
        assertFalse(s.waiting(5_200, false))          // same stall
        assertEquals(500L, s.stalledMs(5_500))        // running stall counted
        assertTrue(s.resumed(6_000)); assertFalse(s.resumed(6_100))
        assertTrue(s.waiting(9_000, false)); assertTrue(s.resumed(9_250))
        assertEquals(2, s.n); assertEquals(1_250L, s.stalledMs(20_000))
        s.open(30_000)                                 // new play resets
        assertEquals(-1L, s.ff); assertEquals(0, s.n); assertEquals(0L, s.stalledMs(31_000))
    }

    @Test fun statsEventJson() {
        val j = JSONObject(NpEv.stats(7, 2, 1250, 812, "hi"))
        assertEquals("stats", j.getString("ev")); assertEquals(7, j.getInt("id")); assertEquals(2, j.getInt("n"))
        assertEquals(1250, j.getInt("ms")); assertEquals(812, j.getInt("ff")); assertEquals("hi", j.getString("cls"))
        assertEquals("""{"ev":"stats","id":7,"n":0,"ms":0,"ff":-1,"cls":"lo"}""", NpEv.stats(7, 0, 0, -1, "lo"))
    }

    // --- 0.8.3: night + A/V delay
    @Test fun openNightAv() {
        val c = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play?mode=direct","night":"balanced","avdelay":250.9}""") as Cmd.Open
        assertEquals("balanced", c.night); assertEquals(250, c.avMs)
        val d = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play?mode=direct"}""") as Cmd.Open
        assertEquals("off", d.night); assertEquals(0, d.avMs)
        val e = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play?mode=direct","night":"loud","avdelay":9000}""") as Cmd.Open
        assertEquals("off", e.night); assertEquals(500, e.avMs)
        val f = NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play?mode=direct","night":null,"avdelay":-50}""") as Cmd.Open
        assertEquals("off", f.night); assertEquals(0, f.avMs)
    }

    @Test fun nightAvCmds() {
        assertEquals(Cmd.Night("night"), NpCore.parse("""{"cmd":"night","preset":"night"}"""))
        assertEquals(Cmd.Night("off"), NpCore.parse("""{"cmd":"night","preset":"off"}"""))
        assertEquals(Cmd.Bad("night"), NpCore.parse("""{"cmd":"night","preset":"loud"}"""))
        assertEquals(Cmd.Bad("night"), NpCore.parse("""{"cmd":"night"}"""))
        assertEquals(Cmd.Bad("night"), NpCore.parse("""{"cmd":"night","preset":true}"""))
        assertEquals(Cmd.AvDelay(200), NpCore.parse("""{"cmd":"avdelay","ms":200}"""))
        assertEquals(Cmd.AvDelay(500), NpCore.parse("""{"cmd":"avdelay","ms":1e6}"""))
        assertEquals(Cmd.AvDelay(0), NpCore.parse("""{"cmd":"avdelay","ms":-1}"""))
        assertEquals(Cmd.Bad("avdelay_ms"), NpCore.parse("""{"cmd":"avdelay","ms":"x"}"""))
        assertEquals(10, NpCore.VER)
    }

    @Test fun fxAndPassthroughRule() {
        assertEquals("", NpCore.fxState(false, "pass:eac3"))
        assertEquals("na", NpCore.fxState(true, "pass:dts"))
        assertEquals("pcm", NpCore.fxState(true, "pcm"))
        assertEquals("", NpCore.fxState(true, ""))
        assertFalse(NpCore.forcePcm(true, true, true, false)) // no decoder: never refuse passthrough
        assertTrue(NpCore.forcePcm(false, true, false, true))
        assertTrue(NpCore.forcePcm(false, false, true, true)) // setting Off (decode)
        assertTrue(NpCore.forcePcm(true, false, false, true)) // latched: stays PCM after night off
        assertFalse(NpCore.forcePcm(false, false, false, true)) // Auto, no effect: bitstream
        assertTrue(NpCore.ptOff("off")); assertFalse(NpCore.ptOff("auto")); assertFalse(NpCore.ptOff(null))
        assertEquals(""" "fx":"na","afr":"","hout":""}""".trim(), NpEv.mode(1, 0f, "sdr", "pass:dts", "", "", "", "", "na").substringAfter(",\"adec\":\"\","))
    }

    // --- 0.8.4: open.fps, mode.afr, npVer 5
    @Test fun openFps() {
        val o = { f: String -> (NpCore.parse("""{"cmd":"open","path":"/api/vod/movies/1/play?mode=direct"$f}""") as Cmd.Open).fps }
        assertEquals(23.976f, o(""","fps":23.976""")); assertEquals(25f, o(""","fps":25"""))
        assertNull(o("")); assertNull(o(""","fps":null""")); assertNull(o(""","fps":"24"""")); assertNull(o(""","fps":0"""))
        assertNull(o(""","fps":1""")); assertNull(o(""","fps":-24""")); assertNull(o(""","fps":240"""))
        assertEquals(10, NpCore.VER)
        assertEquals(""" "fx":"","afr":"switched:23.976","hout":""}""".trim(),
            NpEv.mode(1, 23.976f, "sdr", "pcm", "", "", "", "", "", "switched:23.976").substringAfter(",\"adec\":\"\","))
    }

    // --- 0.8.5: mode.hout = what the TV really shows, npVer 6
    @Test fun hdrOut() {
        val onn = setOf("hdr10", "hlg", "hdr10p"); val sony = setOf("dv", "hdr10", "hlg"); val none = emptySet<String>()
        val o = { c: String, b: String, dv: Boolean, d: Set<String>? -> NpCore.hdrOut(c, b, dv, d, null) }
        assertEquals("sdr", o("sdr", "", false, sony))
        assertEquals("dv", o("dv", "", true, sony))                // DV decoder + DV display
        assertEquals("tonemap", o("dv", "", true, onn))            // DV5 on onn: DV decoder, no DV display
        assertEquals("hdr10", o("dv", "hdr10", false, onn))        // DV8 on onn: Media3 HEVC fallback = base
        assertEquals("hdr10", o("dv", "", false, onn))             // base not signalled -> HDR10 (8.1)
        assertEquals("hlg", o("dv", "hlg", false, onn))            // 8.4
        assertEquals("sdr", o("dv", "sdr", false, onn))            // 8.2 / 9 SDR base
        assertEquals("hdr10", o("hdr10", "", false, onn)); assertEquals("hdr10", o("hdr10", "", false, setOf("hdr10p")))
        assertEquals("tonemap", o("hdr10", "", false, none))       // TV on but no HDR: box / TV maps it
        assertEquals("tonemap", o("hlg", "", false, setOf("hdr10"))); assertEquals("hlg", o("hlg", "", false, sony))
        assertEquals("", o("hdr10", "", false, null)); assertEquals("", o("dv", "", true, null)) // display unreadable
        assertEquals("sdr", o("sdr", "", false, null))
        assertEquals("tonemap", NpCore.hdrOut("hdr10", "", false, onn, "sdr"))  // Android 14 forced SDR output
        assertEquals("hdr10", NpCore.hdrOut("dv", "", true, sony, "hdr10"))     // forced HDR10: DV converted
        assertEquals("sdr", NpCore.hdrOut("sdr", "", false, sony, "sdr"))
        assertEquals(10, NpCore.VER)
        assertEquals(""" "fx":"","afr":"","hout":"tonemap"}""".trim(),
            NpEv.mode(1, 24f, "dv", "pcm", "", "", "", "", "", "", "tonemap").substringAfter(",\"adec\":\"\","))
    }

    // --- 0.9.0: live open (latency / latencyMax), cmd live, pos.edge, npVer 7
    @Test fun openLive() {
        val c = NpCore.parse("""{"cmd":"open","path":"/api/live/5/index.m3u8?v=ab&s=3","kind":"live","fmt":"hls","live":true,"latency":12000,"latencyMax":20000,"audio":null,"text":null,"night":"off","avdelay":0,"fps":null,"id":9}""") as Cmd.Open
        assertTrue(c.live); assertEquals("hls", c.fmt); assertEquals(12000L, c.latencyMs); assertEquals(20000L, c.latencyMaxMs)
        assertNull(c.rep); assertNull(c.fps); assertEquals(9L, c.id)
        val m = { f: String -> (NpCore.parse("""{"cmd":"open","path":"/api/live/5/index.m3u8","kind":"live","latency":12000$f}""") as Cmd.Open).latencyMaxMs }
        assertNull(m("")); assertNull(m(""","latencyMax":null""")); assertNull(m(""","latencyMax":"20000""""))
        assertNull(m(""","latencyMax":0""")); assertNull(m(""","latencyMax":-5""")); assertNull(m(""","latencyMax":999999"""))
        assertNull(m(""","latencyMax":8000"""))          // below the target: ignored
        assertEquals(12000L, m(""","latencyMax":12000""")); assertEquals(18000L, m(""","latencyMax":18000.9"""))
        assertEquals(30000L, NpCore.latencyMax(30000, null)); assertNull(NpCore.latencyMax(Double.NaN, null))
        assertTrue(NpCore.parse("""{"cmd":"live"}""") === Cmd.Live)
        assertEquals(10, NpCore.VER)
    }

    @Test fun posEdge() {
        assertEquals("""{"ev":"pos","id":9,"pos":110000,"dur":-1,"seekStart":0,"seekEnd":120000,"rate":1,"at":5,"buf":118500,"edge":108000}""",
            NpEv.pos(9, 110_000, -1, 0, 120_000, 1f, 5, 118_500, 108_000))
        assertTrue(NpEv.pos(9, 1, 2, 0, 2, 1f, 5, 2).endsWith(",\"buf\":2,\"edge\":-1}")) // VOD default
    }

    @Test fun liveRules() {
        // behind live window: once per 10 s
        assertTrue(NpLive.behindRetry(null, 1_000)); assertFalse(NpLive.behindRetry(1_000, 10_999)); assertTrue(NpLive.behindRetry(1_000, 11_000))
        // codec change / failover: live, after the first frame, decoder/parse/audio/unsupported; once per 30 s
        for (c in listOf("decoder", "parse", "audio", "unsupported")) assertTrue(c, NpLive.codecRetry(true, true, c, null, 5))
        for (c in listOf("http", "network", "source", "unknown", "origin", "behind_live")) assertFalse(c, NpLive.codecRetry(true, true, c, null, 5))
        assertFalse(NpLive.codecRetry(false, true, "decoder", null, 5))  // VOD
        assertFalse(NpLive.codecRetry(true, false, "decoder", null, 5))  // before the first frame -> normal error (web fallback)
        assertFalse(NpLive.codecRetry(true, true, "decoder", 1_000, 30_999)); assertTrue(NpLive.codecRetry(true, true, "decoder", 1_000, 31_000))
        // seek on live: clamped to the window
        assertEquals(0L, NpLive.clampSeek(-5, 120_000)); assertEquals(120_000L, NpLive.clampSeek(500_000, 120_000))
        assertEquals(60_000L, NpLive.clampSeek(60_000, 120_000)); assertEquals(500_000L, NpLive.clampSeek(500_000, -1))
    }

    @Test fun liveBufferSizes() {
        val mb = 1024 * 1024
        assertTrue(NpBuf.forItem(NpBuf.HI, false) === NpBuf.HI); assertTrue(NpBuf.forItem(NpBuf.LO, false) === NpBuf.LO) // VOD unchanged
        val h = NpBuf.forItem(NpBuf.HI, true); val l = NpBuf.forItem(NpBuf.LO, true)
        assertEquals(NpBuf.Plan("hi", 10_000, 15_000, 500, 1_500, 24 * mb), h) // 0.9.6: live start 750 -> 500 ms
        assertEquals(NpBuf.Plan("lo", 10_000, 15_000, 500, 1_500, 16 * mb), l)
        assertEquals(NpBuf.Plan("hi", 45_000, 60_000, 750, 1_500, 64 * mb), NpBuf.HI) // VOD sizes unchanged
        assertEquals(NpBuf.Plan("lo", 20_000, 30_000, 750, 1_500, 48 * mb), NpBuf.LO)
        // loading: below min loads (unless bytes reached), at max stops, between keeps the last decision
        assertTrue(NpBuf.keepLoading(h, 5_000_000, 1f, 0, false))
        assertFalse(NpBuf.keepLoading(h, 5_000_000, 1f, 24 * mb, true))
        assertFalse(NpBuf.keepLoading(h, 15_000_000, 1f, 0, true))
        assertTrue(NpBuf.keepLoading(h, 12_000_000, 1f, 0, true)); assertFalse(NpBuf.keepLoading(h, 12_000_000, 1f, 0, false))
        assertFalse(NpBuf.keepLoading(l, 12_000_000, 1f, 16 * mb, true))
        assertTrue(NpBuf.keepLoading(h, 400_000, 1f, 0, false))
        // start: 500 ms (0.9.6), 1.5 s after a rebuffer, at most half the live offset; bytes reached starts too
        assertFalse(NpBuf.startPlay(h, 450_000, 1f, false, NpBuf.UNSET, 0)); assertTrue(NpBuf.startPlay(h, 500_000, 1f, false, NpBuf.UNSET, 0))
        assertFalse(NpBuf.startPlay(h, 1_000_000, 1f, true, 12_000_000, 0)); assertTrue(NpBuf.startPlay(h, 1_500_000, 1f, true, 12_000_000, 0))
        assertTrue(NpBuf.startPlay(h, 500_000, 1f, true, 1_000_000, 0))  // offset 1 s -> 0.5 s enough
        assertTrue(NpBuf.startPlay(h, 0, 1f, false, NpBuf.UNSET, 24 * mb))
    }

    // 0.9.2: READY / BUFFERING flapping (stuck stream, ~25 / s) = one stall, no event per flap
    @Test fun stallFlapMerged() {
        val s = NpStats()
        s.open(0); s.firstFrame(500)
        assertTrue(s.waiting(1_000, false)); assertEquals(1, s.n)
        assertTrue(s.resumed(1_040))                         // first end of the stall: told
        var t = 1_040L
        repeat(600) { assertFalse(s.waiting(t + 2, false)); t += 40; assertFalse(s.resumed(t)) } // 24 s of flapping
        assertEquals(1, s.n)
        assertEquals(t - 1_000, s.stalledMs(t + 5_000))       // the short READYs count as stalled, ended at the last READY
        assertTrue(s.waiting(t + 1_000, false)); assertEquals(2, s.n) // 1 s later = a new stall
        assertTrue(s.resumed(t + 1_500, true))
        assertTrue(s.waiting(t + 1_600, false)); assertEquals(3, s.n) // after a hard end (pause / seek): new stall
    }

    @Test fun liveSeekClampToEdgeAndStartFloor() {
        assertEquals(71_086L, NpLive.clampSeek(90_000, 95_000, 71_086))   // past the live point -> live point
        assertEquals(60_000L, NpLive.clampSeek(60_000, 95_000, 71_086))
        assertEquals(0L, NpLive.clampSeek(-1, 95_000, 71_086))
        assertEquals(95_000L, NpLive.clampSeek(99_000, 95_000, -1))      // edge unknown: window end
        assertEquals(50_000L, NpLive.clampSeek(99_000, 50_000, 71_086))  // edge never above the window end
        assertEquals(80_000L, NpLive.clampSeek(80_000, -1, 90_000))
        val h = NpBuf.forItem(NpBuf.HI, true)
        assertFalse(NpBuf.startPlay(h, 0, 1f, true, 0, 0))                // target offset 0: no READY with nothing
        assertFalse(NpBuf.startPlay(h, 100_000, 1f, true, -2_000_000, 0))
        assertTrue(NpBuf.startPlay(h, 250_000, 1f, true, 0, 0))
        assertTrue(NpBuf.startPlay(h, 0, 1f, true, 0, 24 * 1024 * 1024)) // bytes reached still starts
        assertFalse(NpBuf.startPlay(h, 450_000, 1f, false, 6_000_000, 0)); assertTrue(NpBuf.startPlay(h, 500_000, 1f, false, 6_000_000, 0)) // normal target: plan start
        assertFalse(NpBuf.startPlay(h, 200_000, 1f, false, 400_000, 0)); assertTrue(NpBuf.startPlay(h, 250_000, 1f, false, 400_000, 0)) // floor 250 ms kept
        assertFalse(NpBuf.startPlay(NpBuf.HI, 700_000, 1f, false, NpBuf.UNSET, 0)); assertTrue(NpBuf.startPlay(NpBuf.HI, 750_000, 1f, false, NpBuf.UNSET, 0)) // VOD 750 ms unchanged
    }

    @Test fun stuckWatch() {
        val w = NpStuck()
        // healthy: moves every 2 s -> never acts
        var pos = 0L
        for (t in 0..120_000L step 2_000) { assertEquals(NpStuck.Act.NONE, w.check(t, pos, true)); pos += 2_000 }
        // frozen while it should play: RECOVER after 15 s
        w.open(); var t = 0L
        assertEquals(NpStuck.Act.NONE, w.check(t, 24_359, true))
        while (t < 14_000) { t += 2_000; assertEquals(NpStuck.Act.NONE, w.check(t, 24_359, true)) }
        t += 2_000; assertEquals(NpStuck.Act.RECOVER, w.check(t, 24_359, true))
        // stuck again within 60 s -> FAIL
        var a = NpStuck.Act.NONE
        while (a == NpStuck.Act.NONE) { t += 2_000; a = w.check(t, 71_086, true) }
        assertEquals(NpStuck.Act.NEXT, a); assertTrue(t <= 20_000 + NpStuck.STUCK_MS)
        // 1.5.1: stuck again after the next-source try -> FAIL
        a = NpStuck.Act.NONE
        while (a == NpStuck.Act.NONE) { t += 2_000; a = w.check(t, 71_086, true) }
        assertEquals(NpStuck.Act.FAIL, a)
        // paused / not watched: clock restarts; tiny jitter is not progress, 500 ms is
        w.open(); assertEquals(NpStuck.Act.NONE, w.check(0, 1_000, true))
        assertEquals(NpStuck.Act.NONE, w.check(14_000, 1_000, false))
        assertEquals(NpStuck.Act.NONE, w.check(28_000, 1_200, true)) // 14 s since the reset
        assertEquals(NpStuck.Act.RECOVER, w.check(29_000, 1_300, true))
        w.open(); w.check(0, 5_000, true); assertEquals(NpStuck.Act.NONE, w.check(14_000, 5_500, true))
        assertEquals(NpStuck.Act.NONE, w.check(28_000, 5_500, true))
        // a recovery long ago (> 60 s) -> RECOVER again, not FAIL
        w.open(); w.check(0, 0, true); assertEquals(NpStuck.Act.RECOVER, w.check(15_000, 0, true))
        w.reset(100_000, 0); assertEquals(NpStuck.Act.RECOVER, w.check(115_000, 0, true))
        // seek reset gives the full 15 s again
        w.open(); w.check(0, 0, true); w.reset(10_000, 40_000)
        assertEquals(NpStuck.Act.NONE, w.check(20_000, 40_000, true)); assertEquals(NpStuck.Act.RECOVER, w.check(25_000, 40_000, true))
        assertFalse(NpFails.counts("stuck")) // never counts for the 3-in-24 h auto-off
    }

    // --- 0.9.6 zap
    @Test fun zapKeepDecoders() {
        assertTrue(NpLive.keepDecoders(true, true, true, false, false))   // live -> live, playing
        assertFalse(NpLive.keepDecoders(false, true, true, false, false)) // -> VOD: full stop
        assertFalse(NpLive.keepDecoders(true, false, true, false, false)) // VOD -> live: full stop
        assertFalse(NpLive.keepDecoders(true, true, false, false, false)) // after Back / stop / error (inactive)
        assertFalse(NpLive.keepDecoders(true, true, true, true, false))   // idle player
        assertFalse(NpLive.keepDecoders(true, true, true, false, true))   // error pending
    }

    @Test fun zapStartRetries() {
        assertEquals(listOf(0L, 250L, 500L, 1_000L, 1_000L, 1_000L), (1..6).map { NpRetry.startDelayMs(it) })
        assertEquals(0L, NpRetry.startDelayMs(0))
        assertEquals(5, NpRetry.START_RETRIES)
        // total patience before an error stays about Media3's (0 + 1 + 2 s = 3 s for 3 retries)
        assertEquals(2_750L, (1..NpRetry.START_RETRIES).sumOf { NpRetry.startDelayMs(it) })
    }

    @Test fun zapTimeline() {
        val z = NpZap()
        z.open(1_000, true)
        assertEquals("""{"keep":true,"pl":-1,"seg":-1,"vinit":-1,"ready":-1,"ff":-1}""", z.json())
        z.playlist(1_300); z.playlist(1_900); z.segment(1_500); z.ready(1_800); z.ready(2_500)
        assertTrue(z.frame(1_850)); assertFalse(z.frame(3_000))
        z.decoder(1_900) // after the first frame: not a start decoder
        assertEquals("""{"keep":true,"pl":300,"seg":500,"vinit":-1,"ready":800,"ff":850}""", z.json())
        assertEquals(850L, JSONObject(z.json()).getLong("ff"))
        z.open(5_000, false); z.decoder(5_200); z.frame(4_000) // clock never negative
        assertEquals("""{"keep":false,"pl":-1,"seg":-1,"vinit":200,"ready":-1,"ff":0}""", z.json())
    }

    @Test fun serverErr() {
        val d = NpServerErr.parse("{\"error\":\"provider error\",\"code\":\"provider_down\",\"message\":\"Provider is down\"}")!!
        assertEquals("provider_down", d.code); assertEquals("Provider is down", d.message); assertFalse(d.ask)
        val t = NpServerErr.parse("{\"code\":\"provider_down\",\"message\":\"m\",\"hint\":{\"code\":\"try_another\",\"sources\":[]}}")!!
        assertEquals("try_another", t.code); assertTrue(t.ask)
        assertNull(NpServerErr.parse("")); assertNull(NpServerErr.parse("<html>")); assertNull(NpServerErr.parse("{\"reason\":\"busy\"}"))
        assertFalse(NpFails.counts("provider_down", "", false, false))
        assertTrue(NpEv.error(1, "try_another", 502, "{}", true, false, "", "hi", true).contains("\"ask\":true"))
        assertFalse(NpEv.error(1, "http", 502, "{}", true, false, "").contains("msg"))
    }

    @Test fun adaptBuffer() {
        val a = NpAdapt.forCls("lo")
        assertEquals(0L, a.extraMs); assertEquals(NpBuf.LIVE_LO, a.plan(NpBuf.LIVE_LO))
        a.onStall(0); assertEquals(3_000L, a.extraMs)
        assertEquals(13_000, a.plan(NpBuf.LIVE_LO).minMs); assertEquals(NpBuf.LIVE_LO.bytes, a.plan(NpBuf.LIVE_LO).bytes)
        repeat(5) { a.onStall(1) }; assertEquals(NpAdapt.CAP_LO, a.extraMs) // capped
        val h = NpAdapt.forCls("hi"); repeat(9) { h.onStall(0) }; assertEquals(NpAdapt.CAP_HI, h.extraMs)
        // decay: one step per stable stretch
        a.onStable(1 + NpAdapt.DECAY_EVERY_MS - 1); assertEquals(NpAdapt.CAP_LO, a.extraMs)
        a.onStable(1 + NpAdapt.DECAY_EVERY_MS); assertEquals(NpAdapt.CAP_LO - NpAdapt.STEP_MS, a.extraMs)
    }
}
