package com.brxdy22.zapp

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pure helpers for the launcher rows (no Android types, unit-tested on the JVM). */
object RowsCore {
    /** Row id of the favourites channel (its channel id stays under the old prefs key "chan": same row as 0.4-0.9.4). */
    const val FAV = "fav"
    /** WorkManager periodic interval (s) and the floor for a boundary refresh (s). */
    const val PERIOD_S = 15 * 60L
    const val MIN_WAKE_S = 5 * 60L
    const val WAKE_SLACK_S = 30L
    const val MAX_DESC = 100

    /**
     * Server row key ("g:<group>", "c:<uuid>", "live"; opaque) -> a safe id for prefs keys / internalProviderId:
     * "r" + 16 hex of SHA-1. Never "fav". Null for a blank key.
     */
    fun rowId(key: String?): String? {
        if (key.isNullOrBlank()) return null
        return "r" + MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }

    class Diff(val add: List<String>, val remove: List<String>, val keep: List<String>)

    /** Rows we have vs rows the answer wants (wanted order kept; duplicates once). */
    fun rowDiff(have: Collection<String>, want: List<String>): Diff {
        val w = LinkedHashSet(want)
        val h = HashSet(have)
        return Diff(w.filter { it !in h }, have.filter { it !in w }.distinct(), w.filter { it in h })
    }

    /**
     * Delay (s) of the one-off refresh at the next programme boundary, or null = none (no wake, wake already passed,
     * or the periodic run comes first). wake / now: epoch s. Never below MIN_WAKE_S.
     */
    fun wakeDelay(wake: Long, now: Long, period: Long = PERIOD_S): Long? {
        if (wake <= 0L || wake <= now) return null
        val d = maxOf(MIN_WAKE_S, wake - now + WAKE_SLACK_S)
        return if (d >= period) null else d
    }

    /** "9:30 PM" / "21:30" in the device zone. */
    fun clock(epochS: Long, is24: Boolean, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String =
        SimpleDateFormat(if (is24) "H:mm" else "h:mm a", locale).apply { timeZone = zone }.format(Date(epochS * 1000L))

    /**
     * Card description: the server's d if set; else "<now> · until <end>" (+ " · Next: <next>" while it fits in
     * MAX_DESC); else "Next: <next>"; else "Channel <num>" (old server); else null.
     */
    fun cardText(d: String?, nowT: String?, nowE: Long, nxT: String?, num: String?, is24: Boolean,
                 zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String? {
        if (!d.isNullOrBlank()) return d
        val nx = nxT?.takeIf { it.isNotBlank() }
        if (!nowT.isNullOrBlank()) {
            val base = if (nowE > 0) "$nowT · until ${clock(nowE, is24, zone, locale)}" else nowT
            val more = nx?.let { "$base · Next: $it" }
            return if (more != null && more.length <= MAX_DESC) more else base
        }
        if (nx != null) return "Next: $nx"
        return num?.takeIf { it.isNotBlank() }?.let { "Channel $it" }
    }

    /** Launcher card intent: full-screen shape only when the server says it knows it (old servers: plain). */
    fun liveUri(cid: Long, full: Boolean) = if (full) "zapp://live/$cid/full" else "zapp://live/$cid"
}
