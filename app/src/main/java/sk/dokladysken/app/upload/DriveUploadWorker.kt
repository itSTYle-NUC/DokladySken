package sk.dokladysken.app.upload

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sk.dokladysken.app.storage.AppConfig
import sk.dokladysken.app.storage.PendingQueue
import java.util.concurrent.TimeUnit

class DriveUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val settings = AppConfig.load(applicationContext)
        if (!settings.isConfigured) {
            return@withContext Result.failure(
                workDataOf(KEY_ERROR to "Najprv nastav URL a token v Nastaveniach (ikona ozubeného kolieska).")
            )
        }

        val docs = PendingQueue.listPendingOldestFirst(applicationContext)
        if (docs.isEmpty()) {
            return@withContext Result.success(workDataOf(KEY_UPLOADED to 0))
        }

        var uploadedCount = 0
        var lastRetryableError: String? = null

        for (doc in docs) {
            if (!doc.file.exists()) continue

            when (val outcome = DriveWebhookClient.uploadPdf(settings, doc.file)) {
                is UploadOutcome.Success -> {
                    // Lokálnu kópiu zmažeme AŽ po potvrdení uloženia na Google Disku
                    PendingQueue.delete(doc.file)
                    uploadedCount++
                }
                is UploadOutcome.AuthError -> {
                    return@withContext Result.failure(workDataOf(KEY_ERROR to outcome.message))
                }
                is UploadOutcome.RetryableError -> {
                    lastRetryableError = outcome.message
                }
            }
        }

        return@withContext if (lastRetryableError != null) {
            Result.retry()
        } else {
            Result.success(workDataOf(KEY_UPLOADED to uploadedCount))
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "doklady_drive_upload"
        const val KEY_ERROR = "error"
        const val KEY_UPLOADED = "uploaded"

        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
