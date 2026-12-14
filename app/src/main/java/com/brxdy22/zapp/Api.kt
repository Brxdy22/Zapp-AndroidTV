package com.brxdy22.zapp

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Zapp device API (docs/DEVICE_API.md in the server repo). Blocking calls: run off the main thread. */
object Api {
    class Pair(val code: String, val pollId: String, val approveUrl: String, val expiresIn: Int, val interval: Int)
    sealed class Poll {
        object Pending : Poll()
        object Expired : Poll()
        class Approved(val token: String) : Poll()
    }

    class Res(val status: Int, val body: String, val retryAfter: Int = 0)

    private fun call(method: String, url: String, token: String? = null): Res {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("X-Zapp-App", Nav.appHeader(BuildConfig.VERSION_NAME))
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            if (method == "POST") { c.doOutput = true; c.outputStream.close() }
            val st = c.responseCode
            val s = (if (st < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            return Res(st, s, c.getHeaderField("Retry-After")?.toIntOrNull() ?: 0)
        } finally { c.disconnect() }
    }

    fun start(base: String): Pair {
        val r = call("POST", "$base/api/device/pair/start")
        if (r.status == 429) throw RateLimited(r.retryAfter)
        if (r.status != 200) throw RuntimeException("start ${r.status}")
        val j = JSONObject(r.body)
        return Pair(j.getString("code"), j.getString("poll_id"), j.getString("approve_url"),
            j.optInt("expires_in", 600), j.optInt("interval", 3))
    }

    fun poll(base: String, pollId: String): Poll {
        val r = call("GET", "$base/api/device/pair/poll?poll_id=${java.net.URLEncoder.encode(pollId, "UTF-8")}")
        if (r.status != 200) throw RuntimeException("poll ${r.status}")
        val j = JSONObject(r.body)
        return when (j.optString("status")) {
            "approved" -> Poll.Approved(j.getString("token"))
            "expired" -> Poll.Expired
            else -> Poll.Pending
        }
    }

    /** true = token valid, false = revoked/unknown (401), exception = network trouble (keep the token). */
    fun valid(base: String, token: String): Boolean {
        val r = call("GET", "$base/api/device/me", token)
        return r.status != 401
    }

    class RateLimited(val wait: Int) : RuntimeException("rate limited")
}
