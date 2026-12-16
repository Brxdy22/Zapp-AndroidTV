package com.brxdy22.zapp

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * 1.2 background update: the TV app updates from the paired Zapp server without being open. Every 15 min (WorkManager
 * minimum, network connected, Doze respected: no alarms, no wake lock of our own, no foreground service) one GET /me;
 * only when Zapp asks for an update does it download, check and install (SelfUpdate.background). While it waits for
 * approval or an idle moment it plans one short follow-up ("selfupdate-next", REPLACE) instead of staying open.
 */
class UpdateWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        val next = try { SelfUpdate.background(applicationContext) } catch (e: Throwable) { null }
        if (next != null) try { later(applicationContext, next) } catch (_: Throwable) {}
        return Result.success() // best effort: the periodic job looks again anyway
    }

    companion object {
        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** App start, boot, package replace. KEEP: an existing schedule stays as it is. */
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("selfupdate", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<UpdateWorker>(SelfUpdateCore.BG_EVERY_MIN, TimeUnit.MINUTES).setConstraints(net).build())
        }

        private fun later(ctx: Context, delayMs: Long) {
            WorkManager.getInstance(ctx).enqueueUniqueWork("selfupdate-next", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<UpdateWorker>().setInitialDelay(delayMs, TimeUnit.MILLISECONDS).setConstraints(net).build())
        }
    }
}
