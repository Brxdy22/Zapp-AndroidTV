package com.brxdy22.zapp

import java.net.URI

/** Pure helpers (no Android types, unit-tested on the JVM): server URL parse, navigation lock, update check. */
object Nav {
    /** Build-time placeholder: no real server built in, the first run asks for one. */
    const val PLACEHOLDER = "http://zapp.example.invalid"

    /**
     * A typed / intent server address -> "scheme://host[:port]" (no path, query, fragment, user info), or null.
     * No scheme = http. Only http / https.
     */
    fun parseServer(input: String?): String? {
        var s = input?.trim() ?: return null
        if (s.isEmpty() || s.length > 200 || s.any { it.isWhitespace() }) return null
        if (!s.contains("://")) s = "http://$s"
        val u = try { URI(s) } catch (e: Exception) { return null }
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (u.rawUserInfo != null || u.rawQuery != null || u.rawFragment != null) return null
        val host = u.host?.lowercase() ?: return null
        if (host.isEmpty()) return null
        if (u.rawPath != null && u.rawPath != "" && u.rawPath != "/") return null
        val port = u.port
        if (port == 0 || port > 65535) return null
        return "$scheme://$host" + if (port > 0) ":$port" else ""
    }

    /** The saved / build URL to use, or null = ask (first run). */
    fun effective(saved: String?, build: String): String? =
        parseServer(saved) ?: build.takeIf { it != PLACEHOLDER }?.let { parseServer(it) }

    /**
     * Base for the launcher rows (0.9.5): only an https Zapp HOSTNAME (user rule: no LAN IP:port, Zapp has no open
     * ports). http, IPv4 / IPv6 literals and localhost give null (rows skipped). The web app itself is unaffected.
     */
    fun rowsBase(url: String?): String? {
        val b = parseServer(url) ?: return null
        if (!b.startsWith("https://")) return null
        val host = b.removePrefix("https://").let { if (it.startsWith("[")) return null else it.substringBefore(':') }
        if (host.isEmpty() || host.contains(':') || host.endsWith(".")) return null
        val last = host.substringAfterLast('.')
        // IPv4 dotted or any numeric / hex form (no real top-level domain is numeric)
        if (last.all { it.isDigit() } || Regex("^0x[0-9a-f]*$").matches(last)) return null
        if (host == "localhost" || host.endsWith(".localhost")) return null
        return b
    }

    /** Same scheme + host + port as the server base (default ports filled in). */
    fun sameOrigin(base: String, url: String?): Boolean {
        val b = origin(base) ?: return false
        return origin(url ?: return false) == b
    }

    private fun origin(s: String): Triple<String, String, Int>? {
        val u = try { URI(s) } catch (e: Exception) { return null }
        val sc = u.scheme?.lowercase() ?: return null
        if (sc != "http" && sc != "https") return null
        if (u.rawUserInfo != null) return null
        val h = u.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val p = if (u.port > 0) u.port else if (sc == "https") 443 else 80
        return Triple(sc, h, p)
    }

    enum class Go { STAY, EXTERNAL, BLOCK }

    /** Main-frame navigation: Zapp's own host stays in the WebView; other web links open outside; the rest is blocked. */
    fun decide(base: String, url: String?): Go {
        if (sameOrigin(base, url)) return Go.STAY
        val sc = url?.substringBefore(':', "")?.lowercase()
        return if ((sc == "http" || sc == "https") && origin(url) != null) Go.EXTERNAL else Go.BLOCK
    }

    /**
     * Back key at the end of the web steps: go back in WebView history only when the previous entry is the Zapp
     * server's own origin. about:blank (server switch, unpair), another server's page (goBack skips the navigation
     * lock) or no entry = false (the caller exits the app instead).
     */
    fun backOk(base: String?, prev: String?): Boolean = base != null && sameOrigin(base, prev)

    /** Header value sent on every native request and the page load: app name + versionName. */
    fun appHeader(versionName: String) = "ZappTV/$versionName"

    /** "v0.6.1" / "0.6.1" -> [0, 6, 1]; null if not a plain dotted version (pre-releases are ignored). */
    fun ver(s: String?): List<Int>? {
        val t = s?.trim()?.removePrefix("v")?.removePrefix("V") ?: return null
        if (!Regex("^\\d{1,4}(\\.\\d{1,4}){0,3}$").matches(t)) return null
        return t.split('.').map { it.toInt() }
    }

    /** true when `latest` is a newer version than `current`. `latest` must be a plain release (pre-releases never
     *  nag); `current` may carry a pre-release suffix ("1.0-rc1"), which is lower than the same plain version. */
    fun newer(latest: String?, current: String?): Boolean {
        val a = ver(latest) ?: return false
        val cur = current?.trim()
        val pre = cur?.let { Regex("^(.+?)-[A-Za-z0-9.]{1,16}$").matchEntire(it) }
        val b = ver(pre?.groupValues?.get(1) ?: cur) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return pre != null
    }
}
