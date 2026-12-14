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

/** Launcher rows refresh: every 15 min (WorkManager minimum; one small GET, 304 most times) and once a few
 *  seconds after the user leaves the app (the player's last position report has landed by then). 0.9.5: once more
 *  just after the next programme boundary (server `wake`) when that comes before the periodic run ("rows-wake",
 *  REPLACE: at most one pending, >= 5 min apart; separate from the onPause "rows-now"). */
class RowsWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        val wake = Rows.sync(applicationContext)
        RowsCore.wakeDelay(wake, System.currentTimeMillis() / 1000L)?.let { wakeAt(applicationContext, it) }
        return Result.success()
    }

    companion object {
        /** One boundary refresh in delayS (RowsCore.wakeDelay). Called from the worker thread. */
        fun wakeAt(ctx: Context, delayS: Long) {
            if (!Rows.supported(ctx)) return
            WorkManager.getInstance(ctx).enqueueUniqueWork("rows-wake", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<RowsWorker>().setInitialDelay(delayS, TimeUnit.SECONDS).setConstraints(net).build())
        }

        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(ctx: Context) {
            if (!Rows.supported(ctx)) return
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("rows", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RowsWorker>(15, TimeUnit.MINUTES).setConstraints(net).build())
        }

        fun soon(ctx: Context, delayS: Long = 5) {
            if (!Rows.supported(ctx)) return
            WorkManager.getInstance(ctx).enqueueUniqueWork("rows-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<RowsWorker>().setInitialDelay(delayS, TimeUnit.SECONDS).setConstraints(net).build())
        }
    }
}
