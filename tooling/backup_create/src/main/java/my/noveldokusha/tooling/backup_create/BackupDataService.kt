package my.noveldokusha.tooling.backup_create

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import my.noveldokusha.coreui.states.NotificationsCenter
import my.noveldokusha.coreui.states.text
import my.noveldokusha.coreui.states.title
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.tryAsResponse
import my.noveldokusha.core.utils.Extra_Boolean
import my.noveldokusha.core.utils.Extra_Int
import my.noveldokusha.core.utils.Extra_Uri
import my.noveldokusha.core.utils.Extra_String
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import my.noveldokusha.strings.R

@AndroidEntryPoint
class BackupDataService : Service() {

    @Inject
    lateinit var notificationsCenter: NotificationsCenter

    @Inject
    lateinit var appPreferences: AppPreferences

    @Inject
    lateinit var backupArchiveCreator: BackupArchiveCreator

    private val channelName by lazy { getString(R.string.notification_channel_name_backup) }
    private val channelId = "Backup"
    private val notificationId: Int = channelId.hashCode()

    private class IntentData : Intent {
        var uri by Extra_Uri()
        var backupImages by Extra_Boolean()
        var backupSettings by Extra_Boolean()
        var backupPlugins by Extra_Boolean()
        var isAutoBackup by Extra_Boolean()
        var directoryUri by Extra_String()
        var maxCount by Extra_Int()

        constructor(intent: Intent) : super(intent)
        constructor(
            ctx: Context,
            uri: Uri,
            backupImages: Boolean,
            backupSettings: Boolean = true,
            backupPlugins: Boolean = true,
            isAutoBackup: Boolean = false,
            directoryUri: String = "",
            maxCount: Int = 5
        ) : super(
            ctx,
            BackupDataService::class.java
        ) {
            this.uri = uri
            this.backupImages = backupImages
            this.backupSettings = backupSettings
            this.backupPlugins = backupPlugins
            this.isAutoBackup = isAutoBackup
            this.directoryUri = directoryUri
            this.maxCount = maxCount
        }
    }

    companion object {
        private val isServiceActive = AtomicBoolean(false)

        fun start(
            ctx: Context,
            uri: Uri,
            backupImages: Boolean,
            backupSettings: Boolean = true,
            backupPlugins: Boolean = true
        ) {
            if (!isRunning())
                ContextCompat.startForegroundService(ctx, IntentData(ctx, uri, backupImages, backupSettings, backupPlugins))
        }

        fun startAutoBackup(
            ctx: Context,
            directoryUri: String,
            backupImages: Boolean,
            maxCount: Int,
            backupSettings: Boolean = true,
            backupPlugins: Boolean = true
        ) {
            if (!isRunning()) {
                val pattern = "yyyyMMdd_HHmmss"
                val timestamp = SimpleDateFormat(pattern, Locale.US).format(Date())
                val fileName = "${BackupArchiveCreator.AUTO_BACKUP_PREFIX}$timestamp.zip"

                val treeUri = Uri.parse(directoryUri)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                )
                val createUri = DocumentsContract.createDocument(
                    ctx.contentResolver,
                    docUri,
                    "application/zip",
                    fileName
                )

                if (createUri != null) {
                    ContextCompat.startForegroundService(ctx, IntentData(
                        ctx = ctx,
                        uri = createUri,
                        backupImages = backupImages,
                        backupSettings = backupSettings,
                        backupPlugins = backupPlugins,
                        isAutoBackup = true,
                        directoryUri = directoryUri,
                        maxCount = maxCount
                    ))
                } else {
                    Timber.e("BackupDataService: Failed to create auto backup file")
                }
            }
        }

        private fun isRunning(): Boolean = isServiceActive.get()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationBuilder = notificationsCenter.showNotification(
            channelId = channelId,
            channelName = channelName,
            notificationId = notificationId
        )
    }

    override fun onDestroy() {
        isServiceActive.set(false)
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(notificationId, notificationBuilder.build())
        if (intent == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!isServiceActive.compareAndSet(false, true)) {
            Timber.w("BackupDataService: backup already active, dropping duplicate request")
            return START_NOT_STICKY
        }
        val intentData = IntentData(intent)

        job = scope.launch {
            try {
                tryAsResponse {
                    backupData(intentData.uri, intentData.backupImages, intentData.backupSettings, intentData.backupPlugins)
                }.onError {
                    Timber.e(it.exception)
                    notificationsCenter.showNotification(
                        notificationId = "Backup failed".hashCode(),
                        channelId = channelId,
                        channelName = channelName
                    ) {
                        title = getString(R.string.backup)
                        text = getString(R.string.failed_to_make_backup)
                    }
                }.onSuccess {
                    if (intentData.isAutoBackup && intentData.directoryUri.isNotEmpty()) {
                        try {
                            backupArchiveCreator.rotateAutoBackups(intentData.directoryUri, intentData.maxCount)
                        } catch (e: Exception) {
                            Timber.e(e, "BackupDataService: Failed to rotate auto backups")
                        }
                    }
                }
            } finally {
                isServiceActive.set(false)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun backupData(
        uri: Uri,
        backupImages: Boolean,
        backupSettings: Boolean = true,
        backupPlugins: Boolean = true
    ) {
        notificationsCenter.showNotification(
            notificationId = notificationId,
            channelName = channelName,
            channelId = channelId
        ) {
            title = getString(R.string.backup)
            text = getString(R.string.creating_backup)
            setProgress(100, 0, true)
        }

        backupArchiveCreator.createBackupArchive(
            uri = uri,
            backupImages = backupImages,
            backupSettings = backupSettings,
            backupPlugins = backupPlugins,
            onStageChanged = { stage ->
                val textRes = when (stage) {
                    BackupArchiveCreator.Stage.CLEANING_DATABASE -> R.string.cleaning_database
                    BackupArchiveCreator.Stage.COPYING_DATABASE -> R.string.copying_database
                    BackupArchiveCreator.Stage.SAVING_SETTINGS -> R.string.backup_saving_settings
                    BackupArchiveCreator.Stage.COPYING_PLUGINS -> R.string.copying_plugins
                    BackupArchiveCreator.Stage.COPYING_IMAGES -> R.string.copying_images
                }
                notificationsCenter.modifyNotification(
                    notificationBuilder,
                    notificationId = notificationId
                ) {
                    text = getString(textRes)
                }
            },
        )

        notificationsCenter.showNotification(
            notificationId = "Backup saved success".hashCode(),
            channelId = channelId,
            channelName = channelName
        ) {
            title = getString(R.string.backup_saved)
        }

        appPreferences.BACKUP_AUTO_LAST_TIMESTAMP.value = System.currentTimeMillis()
    }
}