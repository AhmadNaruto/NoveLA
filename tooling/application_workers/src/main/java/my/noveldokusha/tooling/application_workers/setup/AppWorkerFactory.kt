package my.noveldokusha.tooling.application_workers.setup

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.coreui.states.NotificationsCenter
import my.noveldokusha.data.AppRemoteRepository
import my.noveldokusha.data.AppRepository
import my.noveldokusha.data.CoverRepository
import my.noveldokusha.interactor.LibraryUpdatesInteractions
import my.noveldokusha.scraper.LuaSourceProvider
import my.noveldokusha.scraper.Scraper
import my.noveldokusha.tooling.application_workers.AutoBackupWorker
import my.noveldokusha.tooling.application_workers.DatabaseMaintenanceWorker
import my.noveldokusha.tooling.application_workers.LibraryUpdatesWorker
import my.noveldokusha.tooling.application_workers.UpdatesCheckerWorker
import my.noveldokusha.tooling.application_workers.notifications.LibraryUpdateNotification
import my.noveldokusha.tooling.backup_create.BackupArchiveCreator
import timber.log.Timber
import javax.inject.Inject

class AppWorkerFactory @Inject internal constructor(
    private val appPreferences: AppPreferences,
    private val appRemoteRepository: AppRemoteRepository,
    private val notificationsCenter: NotificationsCenter,
    private val libraryUpdateNotification: LibraryUpdateNotification,
    private val libraryUpdatesInteractions: LibraryUpdatesInteractions,
    private val luaSourceProvider: LuaSourceProvider,
    private val backupArchiveCreator: BackupArchiveCreator,
    private val appRepository: AppRepository,
    private val appFileResolver: AppFileResolver,
    private val coverRepository: CoverRepository,
    private val scraper: Scraper,
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? {
        Timber.d("AppWorkerFactory: createWorker called for '$workerClassName'")
        return when (workerClassName) {
            UpdatesCheckerWorker::class.java.name -> {
                Timber.d("AppWorkerFactory: creating UpdatesCheckerWorker")
                UpdatesCheckerWorker(
                    context = appContext,
                    workerParameters = workerParameters,
                    appRemoteRepository = appRemoteRepository,
                    notificationsCenter = notificationsCenter
                )
            }
            LibraryUpdatesWorker::class.java.name -> {
                Timber.d("AppWorkerFactory: creating LibraryUpdatesWorker")
                LibraryUpdatesWorker(
                    context = appContext,
                    workerParameters = workerParameters,
                    appPreferences = appPreferences,
                    libraryUpdateNotification = libraryUpdateNotification,
                    libraryUpdatesInteractions = libraryUpdatesInteractions,
                    luaSourceProvider = luaSourceProvider,
                )
            }
            AutoBackupWorker::class.java.name -> {
                Timber.d("AppWorkerFactory: creating AutoBackupWorker")
                AutoBackupWorker(
                    context = appContext,
                    workerParameters = workerParameters,
                    appPreferences = appPreferences,
                    backupArchiveCreator = backupArchiveCreator,
                    appRepository = appRepository,
                    appFileResolver = appFileResolver,
                    coverRepository = coverRepository,
                    scraper = scraper,
                )
            }
            DatabaseMaintenanceWorker::class.java.name -> {
                Timber.d("AppWorkerFactory: creating DatabaseMaintenanceWorker")
                DatabaseMaintenanceWorker(
                    context = appContext,
                    workerParameters = workerParameters,
                )
            }
            else -> {
                Timber.w("AppWorkerFactory: unknown worker '$workerClassName', returning null")
                null
            }
        }
    }
}