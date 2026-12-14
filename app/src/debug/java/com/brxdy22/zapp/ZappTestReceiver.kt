package com.brxdy22.zapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Debug builds only (debug source set + debug manifest; release builds do not contain it). Exported, but only
 * senders holding android.permission.DUMP (adb shell) may send. Main thread; never
 * throws; no state, no network. Without a broadcast nothing here runs.
 */
class ZappTestReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        var cmd: String? = null
        try {
            if (i.action != ZappTestCore.ACTION) return
            cmd = i.getStringExtra("cmd")?.trim()?.lowercase()
            val arg = i.getStringExtra("arg")
            ZappTestCore.check(cmd, arg)?.let { out(ZappTestCore.line(cmd, false, "err", it)); return }
            val a = ZappTestHook.act?.get()
            if (a == null || a.isFinishing || a.isDestroyed) { out(ZappTestCore.line(cmd, false, "err", "no activity")); return }
            val c = cmd!!
            val run = Runnable {
                try { a.testCmd(c, arg) { out(it) } }
                catch (t: Throwable) { out(ZappTestCore.line(c, false, "err", ZappTestCore.err(t))) }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) run.run() else Handler(Looper.getMainLooper()).post(run)
        } catch (t: Throwable) {
            out(ZappTestCore.line(cmd, false, "err", ZappTestCore.err(t)))
        }
    }

    private fun out(s: String) {
        try { for (p in ZappTestCore.chunks(s)) Log.i(ZappTestCore.TAG, p) } catch (_: Throwable) {}
    }
}
