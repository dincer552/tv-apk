package com.dincer552.tvremote

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File

class DailyLogCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result = runCatching {
        DailyLogStore(File(applicationContext.filesDir, "daily-logs")).use { store ->
            store.runCleanupNow()
        }
        Result.success()
    }.getOrElse { Result.retry() }
}
