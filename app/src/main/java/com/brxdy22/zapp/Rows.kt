package com.brxdy22.zapp

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Android TV launcher rows (0.4.0): Watch Next ("Continue watching") + a "Zapp favourites" preview channel, from
 * GET /api/tv/rows (docs/DEVICE_API.md). Rows belong to the device's PROFILE (one main + one kid profile for the
 * household): when the profile changes every old row goes first, so a kid TV never keeps main-profile rows.
 * Blocking: call from a worker thread only (RowsWorker). Unsupported TV (Fire OS, Android < 8, no TvProvider):
 * nothing happens. Art is downloaded with the token and served by ArtProvider (no token in the launcher DB).
 *
 * 0.9.5 (rows v2): one preview channel per row: "fav" (channel id under the old prefs key "chan", so the existing
 * row on a TV is reused) + each server `rows` entry (key -> channel id "chan:<rowId>", ids in "rows"). Rows not in
 * the answer (or empty) go. Cards: live, now/next text, programme start/end; intent zapp://live/<cid>/full when
 * the server sends full=1. Extra rows ask requestChannelBrowsable too: the launcher decides (the system dialog
 * needs an Activity, a worker has none; else the user adds them via "Customize channels"). Rows need an https
 * hostname base (Nav.rowsBase); else skipped quietly.
 */
object Rows {
    private const val TAG = "ZappRows"
    private const val MAX_ART = 2 * 1024 * 1024
    private val lock = Any()

    @Volatile private var ok: Boolean? = null

    /** Android 8+ with a TvProvider, not Fire OS. Checked once per process (cheap after that, main thread safe). */
    fun supported(ctx: Context): Boolean = ok ?: probe(ctx).also { ok = it }

    private fun probe(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val pm = ctx.packageManager
        if (pm.hasSystemFeature("amazon.hardware.fire_tv")) return false // Fire OS: Amazon launcher, no app rows
        return try {
            ctx.contentResolver.acquireContentProviderClient(TvContractCompat.AUTHORITY)?.let { it.close(); true } ?: false
        } catch (e: Exception) { Log.i(TAG, "no TvProvider: ${e.javaClass.simpleName}"); false }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("zapp_rows", Context.MODE_PRIVATE)
    @Volatile private var warned = false

    /** The rows base: the server's https hostname, or null (no server yet / http / IP / localhost: rows skipped). */
    fun base(ctx: Context): String? {
        val e = Nav.effective(ctx.getSharedPreferences("zapp", Context.MODE_PRIVATE).getString("url", null), BuildConfig.ZAPP_URL)
            ?: return null
        val r = Nav.rowsBase(e)
        if (r == null && !warned) { warned = true; Log.i(TAG, "rows off: server is not an https hostname") }
        return r
    }

    /** One sync. Never throws. Returns the next programme boundary (epoch s) of a fresh answer, else 0. */
    fun sync(ctx: Context): Long = synchronized(lock) {
        if (!supported(ctx)) return 0L
        try {
            val tok = Store(ctx).token
            if (tok == null) { clearAll(ctx); return 0L }
            val p = prefs(ctx)
            val b = base(ctx) ?: return 0L
            val c = URL("$b/api/tv/rows").openConnection() as HttpURLConnection
            val body: String
            val etag: String?
            try {
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Authorization", "Bearer $tok")
                c.setRequestProperty("X-Zapp-App", Nav.appHeader(BuildConfig.VERSION_NAME))
                p.getString("etag", null)?.let { c.setRequestProperty("If-None-Match", it) }
                when (c.responseCode) {
                    200 -> {}
                    // unchanged; rows gone from the launcher (data cleared): the next run asks for the full answer
                    304 -> { if (!rowsIntact(ctx)) p.edit().remove("etag").apply(); return 0L }
                    401 -> { clearAll(ctx); return 0L } // revoked: the app pairs again
                    else -> return 0L // old server (404) or trouble: keep what is there
                }
                body = c.inputStream.bufferedReader().readText()
                etag = c.getHeaderField("ETag")
            } finally { c.disconnect() }
            val j = JSONObject(body)
            val prof = j.optInt("p", 1)
            if (p.getInt("p", -1) != prof) clearAll(ctx) // profile changed: no old row may stay (kid TV)
            p.edit().putInt("p", prof).remove("etag").apply()
            val used = HashSet<String>()
            watchNext(ctx, b, tok, j.optJSONArray("watch") ?: JSONArray(), used)
            val full = j.optInt("full") == 1
            previewRow(ctx, b, tok, RowsCore.FAV, "Zapp favourites", j.optJSONArray("fav") ?: JSONArray(), used, full)
            // extra rows (new servers only; old servers: no "rows" = none)
            val extra = ArrayList<Triple<String, String, JSONArray>>()
            val seen = HashSet<String>()
            j.optJSONArray("rows")?.let { a ->
                for (i in 0 until a.length()) {
                    val r = a.optJSONObject(i) ?: continue
                    val id = RowsCore.rowId(r.optString("k", "")) ?: continue
                    val items = r.optJSONArray("items") ?: continue
                    if (items.length() == 0 || !seen.add(id)) continue
                    extra.add(Triple(id, r.optString("name", "").ifBlank { "Zapp" }.take(60), items))
                }
            }
            val d = RowsCore.rowDiff(p.getStringSet("rows", emptySet()) ?: emptySet(), extra.map { it.first })
            for (id in d.remove) dropRow(ctx, id)
            for ((id, name, items) in extra) previewRow(ctx, b, tok, id, name, items, used, full)
            p.edit().putStringSet("rows", HashSet(extra.map { it.first })).apply()
            dropStrays(ctx)
            pruneArt(ctx, used)
            val wake = j.optLong("wake", 0L)
            p.edit().putString("etag", etag).putLong("wake", wake).apply() // only after every row is written
            return wake
        } catch (e: Exception) {
            Log.w(TAG, "sync: ${e.javaClass.simpleName}")
        }
        return 0L
    }

    private fun chanKey(id: String) = if (id == RowsCore.FAV) "chan" else "chan:$id"

    /** Every channel id we keep in prefs (favourites + extra rows). */
    private fun ourChannels(ctx: Context): List<Long> {
        val p = prefs(ctx)
        val ids = ArrayList<String>()
        ids.add(RowsCore.FAV); p.getStringSet("rows", emptySet())?.let { ids.addAll(it) }
        return ids.map { p.getLong(chanKey(it), -1L) }.filter { it >= 0 }
    }

    private fun channelExists(ctx: Context, ch: Long): Boolean = try {
        ctx.contentResolver.query(TvContractCompat.buildChannelUri(ch), arrayOf(TvContractCompat.Channels._ID), null, null, null)
            ?.use { it.count > 0 } ?: false
    } catch (e: Exception) { Log.w(TAG, "rows check: ${e.javaClass.simpleName}"); true }

    /** Our launcher rows are where we left them (the user may clear app data / the launcher may drop them). */
    private fun rowsIntact(ctx: Context): Boolean = ourChannels(ctx).all { channelExists(ctx, it) }

    /** Channels of this app (the provider lists only our own) that prefs do not know (e.g. killed mid-insert). */
    private fun dropStrays(ctx: Context) {
        try {
            val known = ourChannels(ctx).toHashSet()
            val cr = ctx.contentResolver
            cr.query(TvContractCompat.Channels.CONTENT_URI, arrayOf(TvContractCompat.Channels._ID), null, null, null)?.use { cur ->
                while (cur.moveToNext()) { val id = cur.getLong(0); if (id !in known) cr.delete(TvContractCompat.buildChannelUri(id), null, null) }
            }
        } catch (e: Exception) { Log.w(TAG, "strays: ${e.javaClass.simpleName}") }
    }

    // ---------- Watch Next ----------
    private class Old(val id: Long, val browsable: Boolean, val eng: Long)

    private fun ownWatchNext(ctx: Context): Map<String, Old> {
        val out = HashMap<String, Old>()
        ctx.contentResolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, WatchNextProgram.PROJECTION, null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                val w = WatchNextProgram.fromCursor(cur)
                val k = w.internalProviderId ?: continue
                out[k] = Old(w.id, w.isBrowsable, w.lastEngagementTimeUtcMillis)
            }
        }
        return out
    }

    private fun watchNext(ctx: Context, b: String, tok: String, a: JSONArray, used: MutableSet<String>) {
        val cr = ctx.contentResolver
        val old = ownWatchNext(ctx)
        val keep = HashSet<String>()
        for (i in 0 until a.length()) {
            val x = a.optJSONObject(i) ?: continue
            val k = x.optString("k")
            val id = x.optLong("id")
            if (id <= 0 || (k != "movie" && k != "episode")) continue
            val sid = x.optLong("sid", 0L)
            val key = if (k == "movie") "m$id" else if (sid > 0) "s$sid" else "e$id"
            if (!keep.add(key)) continue
            val eng = x.optLong("u") * 1000L
            val o = old[key]
            val art = art(ctx, b, tok, x.optString("img", ""), used)
            if (o != null && !o.browsable && o.eng >= eng) continue // removed on the launcher: back once it changes
            val pos = x.optInt("pos") * 1000
            val next = x.optInt("next") == 1 || pos <= 0
            val bd = WatchNextProgram.Builder()
                .setWatchNextType(if (next) TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
                    else TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(eng)
                .setType(if (k == "movie") TvContractCompat.PreviewPrograms.TYPE_MOVIE else TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE)
                .setTitle(x.optString("t"))
                .setDurationMillis(x.optInt("dur") * 1000)
                .setIntentUri(Uri.parse("zapp://vod/$k/$id/play"))
                .setInternalProviderId(key)
            if (!next) bd.setLastPlaybackPositionMillis(pos)
            if (k == "episode") {
                x.optString("sub", "").takeIf { it.isNotEmpty() }?.let { bd.setEpisodeTitle(it) }
                if (x.has("s")) bd.setSeasonNumber(x.optInt("s"))
                if (x.has("e")) bd.setEpisodeNumber(x.optInt("e"))
            }
            if (art != null) {
                bd.setPosterArtUri(art)
                bd.setPosterArtAspectRatio(if (x.optInt("ar") == 0) TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9
                    else TvContractCompat.PreviewPrograms.ASPECT_RATIO_2_3)
            }
            val v = bd.build().toContentValues()
            if (o != null) {
                v.put(TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE, 1)
                cr.update(TvContractCompat.buildWatchNextProgramUri(o.id), v, null, null)
            } else cr.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, v)
        }
        for ((k, o) in old) if (k !in keep) cr.delete(TvContractCompat.buildWatchNextProgramUri(o.id), null, null)
    }

    // ---------- preview channels (favourites + extra rows) ----------
    /** One launcher row: channel per row id (created once), its programs replaced (small rows, <= 30). Empty = gone. */
    private fun previewRow(ctx: Context, b: String, tok: String, id: String, name: String, a: JSONArray,
                           used: MutableSet<String>, full: Boolean) {
        if (a.length() == 0) { dropRow(ctx, id); return }
        val cr = ctx.contentResolver
        val p = prefs(ctx)
        val key = chanKey(id)
        var ch = p.getLong(key, -1L)
        if (ch >= 0 && !channelExists(ctx, ch)) ch = -1L
        if (ch < 0) {
            val c = Channel.Builder().setType(TvContractCompat.Channels.TYPE_PREVIEW)
                .setDisplayName(name)
                .setAppLinkIntentUri(Uri.parse("zapp://live"))
                .setInternalProviderId(id).build()
            val u = cr.insert(TvContractCompat.Channels.CONTENT_URI, c.toContentValues()) ?: return
            ch = android.content.ContentUris.parseId(u)
            p.edit().putLong(key, ch).putString("name:$id", name).apply()
            try {
                BitmapFactory.decodeResource(ctx.resources, R.drawable.ic_launcher)?.let { ChannelLogoUtils.storeChannelLogo(ctx, ch, it) }
            } catch (e: Exception) { Log.w(TAG, "channel logo: ${e.javaClass.simpleName}") }
            // favourites = first channel: shown silently. Extra rows: the launcher decides (may need "Customize channels")
            try { TvContractCompat.requestChannelBrowsable(ctx, ch) }
            catch (e: Exception) { Log.w(TAG, "browsable: ${e.javaClass.simpleName}") }
        } else if (p.getString("name:$id", null) != name) {
            val v = ContentValues().apply { put(TvContractCompat.Channels.COLUMN_DISPLAY_NAME, name) }
            try { cr.update(TvContractCompat.buildChannelUri(ch), v, null, null) } catch (e: Exception) { Log.w(TAG, "rename: ${e.javaClass.simpleName}") }
            p.edit().putString("name:$id", name).apply()
        }
        cr.query(TvContractCompat.buildPreviewProgramsUriForChannel(ch), arrayOf(TvContractCompat.PreviewPrograms._ID), null, null, null)?.use { cur ->
            while (cur.moveToNext()) cr.delete(TvContractCompat.buildPreviewProgramUri(cur.getLong(0)), null, null)
        }
        val is24 = android.text.format.DateFormat.is24HourFormat(ctx)
        val n = a.length()
        val dup = HashSet<Long>()
        for (i in 0 until n) {
            val x = a.optJSONObject(i) ?: continue
            val cid = x.optLong("id")
            if (cid <= 0 || cid > 999_999_999L || !dup.add(cid)) continue
            val now = x.optJSONObject("now")
            val nx = x.optJSONObject("nx")
            val bd = PreviewProgram.Builder().setChannelId(ch)
                .setType(TvContractCompat.PreviewPrograms.TYPE_CHANNEL)
                .setTitle(x.optString("n"))
                .setLive(true)
                .setIntentUri(Uri.parse(RowsCore.liveUri(cid, full)))
                .setInternalProviderId("c$cid")
                .setWeight(n - i)
            RowsCore.cardText(x.optString("d", "").ifEmpty { null }, now?.optString("t", ""), now?.optLong("e", 0L) ?: 0L,
                nx?.optString("t", ""), if (x.has("num")) x.optString("num") else null, is24)?.let { bd.setDescription(it) }
            if (now != null) {
                val st = now.optLong("s", 0L); val en = now.optLong("e", 0L)
                if (st > 0) bd.setStartTimeUtcMillis(st * 1000L)
                if (en > st && en > 0) bd.setEndTimeUtcMillis(en * 1000L)
            }
            art(ctx, b, tok, x.optString("img", ""), used)?.let {
                bd.setPosterArtUri(it); bd.setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_1_1)
            }
            cr.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, bd.build().toContentValues())
        }
    }

    private fun dropRow(ctx: Context, id: String) {
        val p = prefs(ctx)
        val ch = p.getLong(chanKey(id), -1L)
        if (ch >= 0) try { ctx.contentResolver.delete(TvContractCompat.buildChannelUri(ch), null, null) }
        catch (e: Exception) { Log.w(TAG, "drop channel: ${e.javaClass.simpleName}") }
        p.edit().remove(chanKey(id)).remove("name:$id").apply()
    }

    /** Every launcher row of this app goes (unpaired, revoked, profile changed). Blocking. */
    fun clearAll(ctx: Context): Unit = synchronized(lock) {
        if (!supported(ctx)) return
        try {
            for (o in ownWatchNext(ctx).values) ctx.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(o.id), null, null)
        } catch (e: Exception) { Log.w(TAG, "clear: ${e.javaClass.simpleName}") }
        try {
            for (ch in ourChannels(ctx)) ctx.contentResolver.delete(TvContractCompat.buildChannelUri(ch), null, null)
        } catch (e: Exception) { Log.w(TAG, "clear channel: ${e.javaClass.simpleName}") }
        prefs(ctx).edit().clear().apply()
        dropStrays(ctx) // prefs empty now: every channel of ours goes
    }

    // ---------- art ----------
    private val NAME = Regex("^[0-9a-f]{20}$")
    fun artDir(ctx: Context) = File(ctx.cacheDir, "art")
    fun validName(n: String) = NAME.matches(n)

    /** content:// URI of a server image (downloaded once with the token), or null. path must be /api/... */
    private fun art(ctx: Context, b: String, tok: String, path: String, used: MutableSet<String>): Uri? {
        if (!path.startsWith("/api/vod/") && !path.startsWith("/api/logo/")) return null
        val name = MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
        val dir = artDir(ctx).apply { mkdirs() }
        val f = File(dir, name)
        if (!f.exists()) {
            try {
                val c = URL(b + path).openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 8000; c.readTimeout = 10000
                    c.setRequestProperty("Authorization", "Bearer $tok")
                    c.setRequestProperty("X-Zapp-App", Nav.appHeader(BuildConfig.VERSION_NAME))
                    if (c.responseCode != 200) return null
                    val tmp = File(dir, "$name.tmp")
                    c.inputStream.use { inp ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(16384); var total = 0
                            while (true) {
                                val r = inp.read(buf); if (r < 0) break
                                total += r; if (total > MAX_ART) { tmp.delete(); return null }
                                out.write(buf, 0, r)
                            }
                        }
                    }
                    if (!tmp.renameTo(f)) { tmp.delete(); return null }
                } finally { c.disconnect() }
            } catch (e: Exception) { Log.w(TAG, "art: ${e.javaClass.simpleName}"); return null }
        }
        used.add(name)
        return Uri.parse("content://${ArtProvider.AUTHORITY}/$name")
    }

    private fun pruneArt(ctx: Context, used: Set<String>) {
        artDir(ctx).listFiles()?.forEach { if (it.name !in used) it.delete() }
    }
}
