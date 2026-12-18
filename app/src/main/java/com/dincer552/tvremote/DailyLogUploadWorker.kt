package com.dincer552.tvremote

import android.content.Context
import androidx.work.Data
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Durable WorkManager wrapper around the resumable archive uploader.
 * WorkManager can restart this worker after process death; the uploader reuses
 * its app-private staged GZIP and asks the VM only for missing chunk indexes.
 */
class DailyLogUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    @Volatile private var activeClient: TicketApiClient? = null

    override fun doWork(): Result {
        val date = inputData.getString(KEY_DATE)
            ?: return Result.failure(errorData("Günlük log tarihi bulunamadı."))
        val diagnostics = (applicationContext as? TvRemoteApplication)?.wifiDiagnostics
            ?: return Result.failure(errorData("Tanılama altyapısı başlatılamadı."))

        val client = TicketApiClient(applicationContext)
        activeClient = client
        val completed = CountDownLatch(1)
        var upload: VerifiedLogUpload? = null
        var failure: TicketApiException? = null
        return try {
            client.uploadDailyLogArchive(
                diagnostics = diagnostics,
                date = date,
                onProgress = { sent, total ->
                    setProgressAsync(
                        Data.Builder()
                            .putInt("sent_chunks", sent)
                            .putInt("total_chunks", total)
                            .putString("date", date)
                            .build()
                    )
                },
                callback = object : TicketApiClient.Callback<VerifiedLogUpload> {
                    override fun onSuccess(data: VerifiedLogUpload) {
                        upload = data
                        completed.countDown()
                    }

                    override fun onFailure(error: TicketApiException) {
                        failure = error
                        completed.countDown()
                    }
                }
            )

            if (!completed.await(8, TimeUnit.MINUTES)) {
                return Result.retry()
            }

            val verified = upload
            if (verified != null) {
                Result.success(
                    Data.Builder()
                        .putString("upload_id", verified.uploadId)
                        .putString("date", verified.localDate)
                        .putLong("compressed_bytes", verified.compressedBytes)
                        .putLong("uncompressed_bytes", verified.uncompressedBytes)
                        .putLong("accepted_events", verified.acceptedEvents)
                        .putString("sha256", verified.sha256)
                        .putBoolean("verified", true)
                        .build()
                )
            } else {
                val error = failure ?: TicketApiException("Günlük arşiv yüklemesi tamamlanamadı.")
                val code = error.httpCode
                if (code == null || code == 408 || code == 429 || code >= 500) {
                    Result.retry()
                } else {
                    Result.failure(errorData(error.message ?: "Günlük arşiv doğrulanamadı."))
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Result.retry()
        } catch (error: Exception) {
            Result.retry()
        } finally {
            activeClient = null
            client.close()
        }
    }

    override fun onStopped() {
        activeClient?.close()
        activeClient = null
        super.onStopped()
    }

    private fun errorData(message: String): Data =
        Data.Builder().putString("error", message.take(300)).build()

    companion object {
        const val KEY_DATE = "daily_log_date"
    }
}
