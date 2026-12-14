package com.brxdy22.zapp

import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * 0.9.1 adb test aid; the receiver (ZappTestReceiver) is in debug builds only.
 * Pure parts (JVM tested): command check, key name, clip, log line.
 * `am broadcast -a com.brxdy22.zapp.TEST --es cmd <state|eval|key|np|focus|native|prefs> [--es arg <v>]`; output = logcat tag ZappTest.
 * 0.9.3: `native` arg on|off|reset (np pref + clears np_fails / np_auto_off), `prefs` (np, np_auto_off, np_fails).
 */
object ZappTestCore {
    const val TAG = "ZappTest"
    const val ACTION = "com.brxdy22.zapp.TEST"
    const val MAX_OUT = 4096      // eval / focus result cap
    const val MAX_ARG = 16_384    // longer args refused
    const val LOG_CHUNK = 3_500   // logcat line limit is ~4 KB
    val CMDS = setOf("state", "eval", "key", "np", "focus", "native", "prefs")
    private val NEEDS_ARG = setOf("eval", "key", "np", "native")
    val NATIVE_ARGS = setOf("on", "off", "reset")
    private val KEY = Regex("^[A-Z][A-Z0-9_]{0,39}$")

    /** null = ok, else the error text. */
    fun check(cmd: String?, arg: String?): String? = when {
        cmd == null || cmd !in CMDS -> "bad cmd (state|eval|key|np|focus|native|prefs)"
        cmd in NEEDS_ARG && arg.isNullOrBlank() -> "arg needed"
        cmd == "native" && nativeArg(arg) == null -> "arg on|off|reset"
        arg != null && arg.length > MAX_ARG -> "arg too long"
        else -> null
    }

    /** 0.9.3: `native` arg -> "on" / "off" / "reset"; else null. */
    fun nativeArg(arg: String?): String? = arg?.trim()?.lowercase()?.takeIf { it in NATIVE_ARGS }

    /** "dpad_down" / "KEYCODE_DPAD_DOWN" / "20" -> "KEYCODE_DPAD_DOWN" / "20"; else null. */
    fun keyName(arg: String?): String? {
        val a = arg?.trim()?.uppercase() ?: return null
        if (a.isEmpty()) return null
        if (a.all { it.isDigit() }) return a.takeIf { it.length <= 3 && it.toInt() in 1..400 }
        val n = a.removePrefix("KEYCODE_")
        return if (KEY.matches(n)) "KEYCODE_$n" else null
    }

    fun clip(s: String?, max: Int = MAX_OUT): String = when {
        s == null -> ""
        s.length <= max -> s
        else -> s.take(max) + "...(${s.length})"
    }

    /** One JSON line: {"cmd":..,"ok":..,<k>:<v>} (v may be a JSONObject or a string). */
    fun line(cmd: String?, ok: Boolean, k: String, v: Any?): String =
        JSONObject().put("cmd", cmd ?: "").put("ok", ok).put(k, v ?: JSONObject.NULL).toString()

    /** 0.9.2: "Class: message @ File.kt:12 method < ... " (top [frames] frames), for `_err` fields and failed lines. */
    fun err(t: Throwable, frames: Int = 3): String {
        val head = "${t.javaClass.name}: ${t.message ?: ""}".take(300)
        val st = try { t.stackTrace.take(frames) } catch (_: Throwable) { emptyList() }
        if (st.isEmpty()) return head
        return head + " @ " + st.joinToString(" < ") { "${it.fileName ?: it.className.substringAfterLast('.')}:${it.lineNumber} ${it.methodName}" }
    }

    /** Split for logcat (each part under ~4 KB). */
    fun chunks(s: String, n: Int = LOG_CHUNK): List<String> =
        if (s.length <= n) listOf(s) else s.chunked(n).let { p -> p.mapIndexed { i, c -> "[${i + 1}/${p.size}] $c" } }
}

/**
 * 0.9.2: put one test-aid field; a throw while reading it becomes "<k>_err" (ZappTestCore.err) instead of failing
 * the whole state line. Test aid only.
 */
inline fun JSONObject.safe(k: String, v: () -> Any?): JSONObject {
    try { put(k, v() ?: JSONObject.NULL) } catch (t: Throwable) { try { put(k + "_err", ZappTestCore.err(t)) } catch (_: Throwable) {} }
    return this
}

/** Live activity for the receiver; weak, cleared on destroy. Nothing else is kept. */
object ZappTestHook {
    @Volatile var act: WeakReference<MainActivity>? = null
}
