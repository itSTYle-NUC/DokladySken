package sk.dokladysken.app.upload

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sk.dokladysken.app.storage.AppConfig
import sk.dokladysken.app.storage.PendingQueue
import sk.dokladysken.app.storage.QueuedDoc
import sk.dokladysken.app.storage.UploadSettings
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

        // Ochrana proti nekonecnemu behu na pozadi pri vypadku siete alebo servera
        if (runAttemptCount > MAX_AUTO_RETRIES) {
            return@withContext Result.failure(
                workDataOf(KEY_ERROR to "Odoslanie zastavené po $MAX_AUTO_RETRIES automatických pokusoch. Skús odoslať manuálne.")
            )
        }

        val docs = PendingQueue.listPendingOldestFirst(applicationContext)
        if (docs.isEmpty()) {
            return@withContext Result.success(workDataOf(KEY_UPLOADED to 0))
        }

        var uploadedCount = 0
        var lastRetryableError: String? = null

        for (doc in docs) {
            if (isStopped) break
            if (!doc.file.exists()) continue

            when (val outcome = processSingleDocument(settings, doc)) {
                is UploadOutcome.Success -> {
                    uploadedCount++
                }
                is UploadOutcome.AuthError -> {
                    releaseMemoryAfterFile()
                    return@withContext Result.failure(workDataOf(KEY_ERROR to outcome.message))
                }
                is UploadOutcome.RetryableError -> {
                    lastRetryableError = outcome.message
                }
            }

            // Okamzite uvolnenie alokovanej pamate po kazdom jednom subore
            releaseMemoryAfterFile()
        }

        return@withContext if (lastRetryableError != null) {
            if (runAttemptCount >= MAX_AUTO_RETRIES) {
                Result.failure(
                    workDataOf(KEY_ERROR to "Odoslanie zlyhalo po $MAX_AUTO_RETRIES pokusoch: $lastRetryableError")
                )
            } else {
                Result.retry()
            }
        } else {
            Result.success(workDataOf(KEY_UPLOADED to uploadedCount))
        }
    }

    private fun processSingleDocument(settings: UploadSettings, doc: QueuedDoc): UploadOutcome {
        val outcome = DriveWebhookClient.uploadPdf(settings, doc.file)
        if (outcome is UploadOutcome.Success) {
            // Lokalnu kopiu zmazeme AZ po potvrdeni ulozenia na Google Disku
            PendingQueue.delete(doc.file)
        }
        return outcome
    }

    private fun releaseMemoryAfterFile() {
        System.runFinalization()
        Runtime.getRuntime().gc()
    }

    companion object {
        const val UNIQUE_WORK_NAME = "doklady_drive_upload"
        const val KEY_ERROR = "error"
        const val KEY_UPLOADED = "uploaded"
        private const val MAX_AUTO_RETRIES = 2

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
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun cancelAll(context: Context) {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
            workManager.cancelAllWork()
            workManager.pruneWork()
        }
    }
}
