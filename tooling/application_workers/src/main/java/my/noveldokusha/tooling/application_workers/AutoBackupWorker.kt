package my.noveldokusha.tooling.application_workers

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.data.AppRepository
import my.noveldokusha.data.CoverRepository
import my.noveldokusha.data.backfillCovers
import my.noveldokusha.scraper.Scraper
import my.noveldokusha.tooling.backup_create.BackupArchiveCreator
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val appPreferences: AppPreferences,
    private val backupArchiveCreator: BackupArchiveCreator,
    private val appRepository: AppRepository,
    private val appFileResolver: AppFileResolver,
    private val coverRepository: CoverRepository,
    private val scraper: Scraper,
) : CoroutineWorker(context, workerParameters) {

    companion object {
        const val TAG = "AutoBackup"
        internal const val TAG_AUTO = "AutoBackup:auto"
        private const val TAG_MANUAL = "AutoBackup:manual"
        private const val MIN_INTERVAL_MINUTES = 60L
        private const val AUTO_BACKUP_PREFIX = BackupArchiveCreator.AUTO_BACKUP_PREFIX

        fun cancelTask(context: Context) {
            Timber.d("cancelTask: cancelling periodic work")
            WorkManager.getInstance(context).cancelUniqueWork(TAG_AUTO)
        }

        fun setupTask(context: Context, intervalMinutes: Long) {
            val effectiveInterval = intervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES)
            Timber.d("setupTask: called with intervalMinutes=$intervalMinutes (effective=$effectiveInterval)")
            if (intervalMinutes > 0) {
                val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(
                    effectiveInterval, TimeUnit.MINUTES,
                    10, TimeUnit.MINUTES
                )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                    .addTag(TAG)
                    .setConstraints(Constraints(requiresBatteryNotLow = true))
                    .setInputData(workDataOf(IS_AUTO_BACKUP_KEY to true))
                    .build()

                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    TAG_AUTO, ExistingPeriodicWorkPolicy.UPDATE, request
                )
                Timber.d("setupTask: periodic work ENQUEUED, interval=$effectiveInterval min")
            } else {
                WorkManager.getInstance(context).cancelUniqueWork(TAG_AUTO)
                Timber.d("setupTask: periodic work CANCELLED")
            }
        }

        fun startNow(context: Context) {
            Timber.d("startNow: creating one-time request")
            val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .addTag(TAG_MANUAL)
                .setInputData(workDataOf(IS_AUTO_BACKUP_KEY to false))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                TAG_MANUAL, ExistingWorkPolicy.KEEP, request
            )
            Timber.d("startNow: one-time backup ENQUEUED")
        }

        fun isScheduled(context: Context): Boolean {
            val workInfos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(TAG_AUTO)
                .get()
            val scheduled = workInfos?.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
            } ?: false
            Timber.d("isScheduled: $scheduled (workInfos count=${workInfos?.size})")
            return scheduled
        }

        fun isManualJobRunning(context: Context): Boolean {
            val workInfos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(TAG_MANUAL)
                .get()
            val running = workInfos?.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
            } ?: false
            Timber.d("isManualJobRunning: $running")
            return running
        }

        fun isDirectoryAccessible(context: Context, directoryUri: String): Boolean {
            return try {
                val treeUri = Uri.parse(directoryUri)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                )
                val accessible = context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null
                )?.use { true } ?: false
                Timber.d("isDirectoryAccessible: $accessible")
                accessible
            } catch (e: Exception) {
                Timber.e(e, "isDirectoryAccessible: FAILED")
                false
            }
        }
    }

    override suspend fun doWork(): Result {
        Timber.d("AutoBackupWorker.doWork: STARTED")

        if (!appPreferences.BACKUP_AUTO_ENABLED.value) {
            Timber.d("doWork: auto backup DISABLED, skipping")
            return Result.success()
        }

        val directoryUri = appPreferences.BACKUP_AUTO_DIRECTORY_URI.value
        if (directoryUri.isEmpty()) {
            Timber.w("doWork: no directory selected, skipping")
            return Result.success()
        }

        if (!isDirectoryAccessible(context, directoryUri)) {
            Timber.e("doWork: directory NOT ACCESSIBLE — disabling auto backup")
            appPreferences.BACKUP_AUTO_ENABLED.value = false
            return Result.success()
        }

        val includeImages = appPreferences.BACKUP_AUTO_INCLUDE_IMAGES.value
        val includeSettings = appPreferences.BACKUP_AUTO_INCLUDE_SETTINGS.value
        val includePlugins = appPreferences.BACKUP_AUTO_INCLUDE_PLUGINS.value
        val maxCount = appPreferences.BACKUP_AUTO_MAX_COUNT.value
        val lastTimestamp = appPreferences.BACKUP_AUTO_LAST_TIMESTAMP.value
        val intervalMinutes = appPreferences.BACKUP_AUTO_INTERVAL_MINUTES.value

        val now = System.currentTimeMillis()
        val elapsed = now - lastTimestamp
        val intervalMs = intervalMinutes * 60 * 1000L

        if (elapsed < intervalMs && lastTimestamp > 0) {
            Timber.d("doWork: TOO SOON (elapsed=${elapsed}ms < interval=${intervalMs}ms), returning success")
            return Result.success()
        }

        val success = withContext(Dispatchers.IO) {
            try {
                performAutoBackup(directoryUri, includeImages, maxCount, includeSettings, includePlugins)
            } catch (e: Exception) {
                Timber.e(e, "doWork: BACKUP FAILED")
                false
            }
        }

        Timber.d("doWork: COMPLETED, success=$success")
        return if (success) Result.success() else Result.failure()
    }

    private suspend fun performAutoBackup(
        directoryUri: String,
        backupImages: Boolean,
        maxCount: Int,
        backupSettings: Boolean = true,
        backupPlugins: Boolean = true
    ): Boolean {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${AUTO_BACKUP_PREFIX}$timestamp.zip"

        val treeUri = Uri.parse(directoryUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val createUri = DocumentsContract.createDocument(
            context.contentResolver,
            docUri,
            "application/zip",
            fileName
        ) ?: run {
            Timber.e("performAutoBackup: FAILED to create backup file via SAF")
            return false
        }

        backupArchiveCreator.createBackupArchive(
            uri = createUri,
            backupImages = backupImages,
            backupSettings = backupSettings,
            backupPlugins = backupPlugins,
            prepareCovers = {
                try {
                    withTimeout(30_000L) { scraper.awaitLoaded() }
                } catch (e: Exception) {
                    Timber.w(e, "performAutoBackup: timed out waiting for Lua sources, referer falls back")
                }
                val books = appRepository.libraryBooks.getAllInLibrary()
                backfillCovers(books, appFileResolver, coverRepository, scraper)
            },
        )

        try {
            backupArchiveCreator.rotateAutoBackups(directoryUri, maxCount, AUTO_BACKUP_PREFIX)
        } catch (e: Exception) {
            Timber.e(e, "performAutoBackup: Rotation FAILED")
        }

        appPreferences.BACKUP_AUTO_LAST_TIMESTAMP.value = System.currentTimeMillis()
        Timber.d("performAutoBackup: COMPLETED successfully")
        return true
    }
}

private const val IS_AUTO_BACKUP_KEY = "is_auto_backup"