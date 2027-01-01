package my.noveldokusha.tooling.backup_restore

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import my.noveldokusha.coreui.states.NotificationsCenter
import my.noveldokusha.coreui.states.removeProgressBar
import my.noveldokusha.coreui.states.text
import my.noveldokusha.coreui.states.title
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.backup.SettingsBackupCodec
import my.noveldokusha.core.isCoverValid
import my.noveldokusha.data.AppRepository
import my.noveldokusha.data.BookChaptersRepository
import my.noveldokusha.data.ChapterBodyRepository
import my.noveldokusha.data.DownloaderRepository
import my.noveldokusha.data.LibraryBooksRepository
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.core.AppCoroutineScope
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.tryAsResponse
import my.noveldokusha.core.utils.Extra_Boolean
import my.noveldokusha.core.utils.Extra_Uri
import my.noveldokusha.feature.local_database.AppDatabase
import java.util.concurrent.atomic.AtomicBoolean
import my.noveldokusha.feature.local_database.tables.Book
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.inject.Inject
import my.noveldokusha.strings.R

@AndroidEntryPoint
class RestoreDataService : Service() {
    @Inject
    @ApplicationContext
    lateinit var context: Context

    @Inject
    lateinit var appDatabase: AppDatabase

    @Inject
    lateinit var appRepository: AppRepository

    @Inject
    lateinit var appFileResolver: AppFileResolver

    @Inject
    lateinit var notificationsCenter: NotificationsCenter

    @Inject
    lateinit var appCoroutineScope: AppCoroutineScope

    @Inject
    lateinit var downloaderRepository: DownloaderRepository

    @Inject
    lateinit var networkClient: NetworkClient

    @Inject
    lateinit var appPreferences: AppPreferences

    private class IntentData : Intent {
        var uri by Extra_Uri()
        var overwritePlugins by Extra_Boolean()

        constructor(intent: Intent) : super(intent)
        constructor(ctx: Context, uri: Uri, overwritePlugins: Boolean) : super(ctx, RestoreDataService::class.java) {
            this.uri = uri
            this.overwritePlugins = overwritePlugins
        }
    }

    private fun getHeapUsedPercent(): Double {
        val max = Runtime.getRuntime().maxMemory()
        val used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        return used.toDouble() / max * 100
    }

    private suspend fun <T> processInChunks(
        total: Int,
        initialChunkSize: Int,
        label: String,
        fetchChunk: suspend (limit: Int, offset: Int) -> List<T>,
        processChunk: suspend (List<T>) -> Unit,
    ) {
        var chunkSize = initialChunkSize
        var offset = 0
        while (offset < total) {
            val actualSize = minOf(chunkSize, total - offset)
            val chunk = fetchChunk(actualSize, offset)
            if (chunk.isEmpty()) break
            processChunk(chunk)
            offset += chunk.size

            val usedPercent = getHeapUsedPercent()
            when {
                usedPercent > 85 -> {
                    delay(100)
                    if (chunkSize > 50) {
                        chunkSize = maxOf(50, chunkSize / 2)
                        Timber.w("processInChunks($label): heap ${"%.1f".format(usedPercent)}%, chunk reduced to $chunkSize")
                    }
                }
                usedPercent > 70 -> {
                    delay(50)
                }
            }
        }
    }

    companion object {
        private val isServiceActive = AtomicBoolean(false)

        // Identity and stage of the running restore attempt, used to explain
        // why a repeated start request gets dropped instead of relaunched.
        @Volatile
        private var activeUri: Uri? = null

        @Volatile
        private var activeStage: String = "idle"

        fun start(ctx: Context, uri: Uri, overwritePlugins: Boolean = true) {
            if (!isRunning()) {
                ContextCompat.startForegroundService(ctx, IntentData(ctx, uri, overwritePlugins))
            } else {
                Timber.w("RestoreDataService: start dropped, restore already active (uri=$activeUri, stage=$activeStage), requested uri=$uri")
            }
        }

        private fun isRunning(): Boolean = isServiceActive.get()
    }

    private val channelName by lazy { getString(R.string.notification_channel_name_restore_backup) }
    private val channelId = "Restore backup"
    private val notificationId = channelId.hashCode()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationBuilder = notificationsCenter.showNotification(
            notificationId = notificationId,
            channelId = channelId,
            channelName = channelName
        )
    }

    override fun onDestroy() {
        isServiceActive.set(false)
        activeStage = "idle"
        activeUri = null
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(notificationId, notificationBuilder.build())
        if (intent == null) {
            Timber.e("RestoreDataService: intent is null")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val intentData = IntentData(intent)

        if (job?.isActive == true || !isServiceActive.compareAndSet(false, true)) {
            Timber.w("RestoreDataService: job already active (uri=$activeUri, stage=$activeStage), dropping duplicate request")
            return START_NOT_STICKY
        }
        activeUri = intentData.uri
        activeStage = "starting"
        job = scope.launch {
            try {
                tryAsResponse {
                    Timber.d("RestoreDataService: Starting restore from URI: ${intentData.uri}")
                    val restored = restoreData(intentData.uri, intentData.overwritePlugins)
                    if (restored) {
                        appRepository.eventDataRestored.emit(Unit)
                        Timber.d("RestoreDataService: Restore completed successfully")
                    } else {
                        // restoreData already reported the failure to the user
                        Timber.w("RestoreDataService: Restore did not complete, skipping data-restored event")
                    }
                }.onError {
                    Timber.e(it.exception, "RestoreDataService: Restore failed with error")
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore failure".hashCode()
                    ) {
                        removeProgressBar()
                        title = getString(R.string.failed_to_restore_cant_access_file)
                        text = getString(R.string.failed_to_restore_error, it.exception.message?.take(100) ?: "Unknown error")
                    }
                }
            } finally {
                activeStage = "idle"
                activeUri = null
                isServiceActive.set(false)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Restore data function. Restores the library, images, plugins, and settings.
     * Returns true only when the restore completed, false on any handled failure.
     */
    private suspend fun restoreData(uri: Uri, overwritePlugins: Boolean = true): Boolean = withContext(Dispatchers.IO) {

        Timber.d("restoreData: Starting restore process (overwritePlugins=$overwritePlugins)")
        activeStage = "validating file"
        notificationsCenter.modifyNotification(
            notificationBuilder,
            notificationId = notificationId
        ) {
            title = getString(R.string.restore_data)
            text = getString(R.string.loading_data)
            setProgress(100, 0, true)
        }

        val inputStream = context.contentResolver.openInputStream(uri)
        if (inputStream == null) {
            Timber.e("restoreData: Failed to open input stream from URI: $uri")
            notificationsCenter.showNotification(
                channelName = channelName,
                channelId = channelId,
                notificationId = "Backup restore failure".hashCode()
            ) {
                text = getString(R.string.failed_to_restore_cant_access_file)
            }
            return@withContext false
        }

        // Close the source on every exit path: returns, errors, cancellation
        try {
            // Declared size of the backup file — logged when the archive turns out truncated
            val backupFileSize: Long? = try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
                }
            } catch (e: Exception) {
                Timber.w(e, "restoreData: Failed to query backup file size")
                null
            }

            // Read ZIP header to verify file format
            val bufferedStream = inputStream.buffered()
            bufferedStream.mark(8192)
            val header = ByteArray(4)
            var bytesRead = 0
            try {
                // Pipe-backed providers may return fewer bytes than requested,
                // keep reading until the full header or the end of the file
                while (bytesRead < header.size) {
                    val n = bufferedStream.read(header, bytesRead, header.size - bytesRead)
                    if (n <= 0) break
                    bytesRead += n
                }
            } catch (e: Exception) {
                bytesRead = -1
            }

            if (bytesRead < 4) {
                Timber.e("restoreData: Backup file is empty or too short (read=$bytesRead bytes, fileSize=$backupFileSize bytes)")
                notificationsCenter.showNotification(
                    channelName = channelName,
                    channelId = channelId,
                    notificationId = "Backup restore failure - invalid format".hashCode()
                ) {
                    removeProgressBar()
                    text = getString(R.string.failed_to_restore_backup_too_short)
                }
                return@withContext false
            }

            val isZipMagic = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
            val isZipEndOfCentralDirectory = header[2] == 0x05.toByte() && header[3] == 0x06.toByte()
            when {
                // PK\x05\x06 — end of central directory as the first record means no entries at all
                isZipMagic && isZipEndOfCentralDirectory -> {
                    Timber.e("restoreData: Backup archive is empty (end-of-central-directory record)")
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore failure - invalid format".hashCode()
                    ) {
                        removeProgressBar()
                        text = getString(R.string.failed_to_restore_backup_empty_archive)
                    }
                    return@withContext false
                }
                isZipMagic && header[2] == 0x03.toByte() -> Unit
                else -> {
                    Timber.e("restoreData: File is not a valid ZIP file")
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore failure - invalid format".hashCode()
                    ) {
                        removeProgressBar()
                        text = getString(R.string.failed_to_restore_invalid_format)
                    }
                    return@withContext false
                }
            }

            try { bufferedStream.reset() } catch (e: Exception) {
                Timber.e(e, "restoreData: Failed to reset stream")
            }

            suspend fun mergeToDatabase(dbInputStream: InputStream) {
                tryAsResponse {
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.loading_database)
                    }

                    // ponytail: Room caches DB instances by filename — reuse of
                    // "temp_restore_database.db" returns a stale instance with phantom
                    // row counts from a prior failed restore. Use a unique name each time.
                    context.cacheDir.listFiles()
                        ?.filter { it.name.startsWith("temp_restore_database") }
                        ?.forEach { it.delete() }
                    val tempDbFile = File(context.cacheDir, "temp_restore_database_${System.currentTimeMillis()}.db")
                    try {
                        tempDbFile.outputStream().use { output -> dbInputStream.copyTo(output) }
                        Timber.d("mergeToDatabase: Wrote database to temp file, size: ${tempDbFile.length()}")
                    } catch (e: Exception) {
                        Timber.e(e, "mergeToDatabase: Failed to write temp database file")
                        throw e
                    }

                    val backupDatabase = object {
                        val newDatabase = try {
                            AppDatabase.createRoom(context, tempDbFile.absolutePath)
                        } catch (e: Exception) {
                            Timber.e(e, "mergeToDatabase: Failed to open Room database")
                            tempDbFile.delete()
                            throw e
                        }
                        val bookChapters = BookChaptersRepository(chapterDao = newDatabase.chapterDao(), appDatabase = newDatabase)
                        val chapterBody = ChapterBodyRepository(
                            chapterBodyDao = newDatabase.chapterBodyDao(),
                            appDatabase = newDatabase,
                            chapterTranslationDao = newDatabase.chapterTranslationDao(),
                            bookChaptersRepository = bookChapters,
                            downloaderRepository = downloaderRepository,
                        )
                        val libraryBooks = LibraryBooksRepository(
                            libraryDao = newDatabase.libraryDao(),
                            chapterDao = newDatabase.chapterDao(),
                            chapterBodyDao = newDatabase.chapterBodyDao(),
                            chapterTranslationDao = newDatabase.chapterTranslationDao(),
                            appDatabase = newDatabase,
                            context = context,
                            appFileResolver = appFileResolver,
                            appCoroutineScope = appCoroutineScope,
                            appPreferences = AppPreferences(context),
                        )
                        fun close() = newDatabase.closeDatabase()
                        fun delete() {
                            try {
                                tempDbFile.delete()
                                File(tempDbFile.absolutePath + "-shm").delete()
                                File(tempDbFile.absolutePath + "-wal").delete()
                            } catch (e: Exception) {
                                Timber.e(e, "mergeToDatabase: Error cleaning up temp database")
                            }
                        }
                    }

                    // Verify backup database integrity
                    val backupIntegrity = backupDatabase.newDatabase.integrityCheck()
                    if (backupIntegrity != "ok") {
                        backupDatabase.close()
                        backupDatabase.delete()
                        throw Exception("Backup database integrity check failed: $backupIntegrity")
                    }
                    Timber.d("mergeToDatabase: Backup database integrity OK")

                    // Restore library books — chunked
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.adding_books)
                    }
                    val restoredBookUrls = mutableSetOf<String>()
                    val totalBooks = backupDatabase.libraryBooks.count()
                    Timber.d("mergeToDatabase: Backup contains $totalBooks total books")
                    // ponytail: load existing books to preserve local categories and avoid downgrades
                    val existingBooks = appRepository.libraryBooks.getAll().associateBy { it.url }
                    processInChunks(
                        total = totalBooks, initialChunkSize = 500, label = "books",
                        fetchChunk = { limit, offset -> backupDatabase.libraryBooks.getChunk(limit, offset) },
                        processChunk = { chunk ->
                            val valid = chunk
                                .filter { it.inLibrary }
                                .filter { it.url.matches("""^(https?|local)://.*""".toRegex()) }

                            val toInsert = mutableListOf<Book>()
                            val toUpdate = mutableListOf<Book>()

                            for (book in valid) {
                                val existing = existingBooks[book.url]
                                if (existing == null) {
                                    toInsert.add(book)
                                } else if (!existing.inLibrary) {
                                    toUpdate.add(book.copy(category = existing.category))
                                } else {
                                    val localCount = appRepository.bookChapters.countByBookUrl(book.url)
                                    val backupCount = backupDatabase.newDatabase.chapterDao().countByBookUrl(book.url)
                                    if (backupCount > localCount) {
                                        toUpdate.add(book.copy(category = existing.category))
                                    }
                                }
                            }

                            if (toInsert.isNotEmpty()) {
                                try {
                                    appRepository.libraryBooks.insertReplace(toInsert)
                                } catch (e: Exception) {
                                    Timber.e(e, "mergeToDatabase: Bulk book insert failed, trying individual")
                                    toInsert.forEach { book ->
                                        try { appRepository.libraryBooks.insertReplace(listOf(book)) }
                                        catch (bookError: Exception) {
                                            Timber.w(bookError, "Failed to insert book: ${book.title}")
                                        }
                                    }
                                }
                                toInsert.forEach { restoredBookUrls.add(it.url) }
                            }

                            if (toUpdate.isNotEmpty()) {
                                try {
                                    toUpdate.forEach { appRepository.libraryBooks.update(it) }
                                } catch (e: Exception) {
                                    Timber.e(e, "mergeToDatabase: Book update failed")
                                }
                                toUpdate.forEach { restoredBookUrls.add(it.url) }
                            }
                        }
                    )

                    // Restore chapters — chunked
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.adding_chapters)
                    }
                    val restoredChapterUrls = mutableSetOf<String>()
                    val totalChapters = backupDatabase.bookChapters.count()
                    Timber.d("mergeToDatabase: Backup contains $totalChapters total chapters")
                    processInChunks(
                        total = totalChapters, initialChunkSize = 5000, label = "chapters",
                        fetchChunk = { limit, offset -> backupDatabase.bookChapters.getChunk(limit, offset) },
                        processChunk = { chunk ->
                            val valid = chunk.filter { chapter ->
                                chapter.bookUrl in restoredBookUrls &&
                                chapter.url.matches("""^(https?|local)://.*""".toRegex())
                            }
                            if (valid.isNotEmpty()) {
                                try {
                                    appRepository.bookChapters.insert(valid)
                                } catch (e: Exception) {
                                    valid.forEach { chapter ->
                                        try { appRepository.bookChapters.insert(listOf(chapter)) }
                                        catch (chapterError: Exception) {
                                            Timber.w(chapterError, "Failed to insert chapter: ${chapter.title}")
                                        }
                                    }
                                }
                                valid.forEach { restoredChapterUrls.add(it.url) }
                            }
                        }
                    )

                    // Restore chapter bodies — chunked
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.adding_chapters_text)
                    }
                    val totalBodies = backupDatabase.chapterBody.count()
                    Timber.d("mergeToDatabase: Backup contains $totalBodies total chapter bodies")
                    processInChunks(
                        total = totalBodies, initialChunkSize = 500, label = "bodies",
                        fetchChunk = { limit, offset -> backupDatabase.chapterBody.getChunk(limit, offset) },
                        processChunk = { chunk ->
                            val valid = chunk.filter { it.url in restoredChapterUrls }
                            if (valid.isNotEmpty()) {
                                try {
                                    appRepository.chapterBody.insertReplace(valid)
                                } catch (e: Exception) {
                                    valid.forEach { body ->
                                        try { appRepository.chapterBody.insertReplace(listOf(body)) }
                                        catch (bodyError: Exception) {
                                            Timber.w(bodyError, "Failed to insert chapter body")
                                        }
                                    }
                                }
                            }
                        }
                    )

                    // Restore chapter translations — chunked
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.adding_chapters_text)
                    }
                    val totalTranslations = backupDatabase.newDatabase.chapterTranslationDao().count()
                    Timber.d("mergeToDatabase: Backup contains $totalTranslations total chapter translations")
                    processInChunks(
                        total = totalTranslations, initialChunkSize = 500, label = "translations",
                        fetchChunk = { limit, offset ->
                            backupDatabase.newDatabase.chapterTranslationDao().getChunk(limit, offset)
                        },
                        processChunk = { chunk ->
                            val valid = chunk.filter { it.chapterUrl in restoredChapterUrls }
                            if (valid.isNotEmpty()) {
                                try {
                                    appDatabase.chapterTranslationDao().insertReplace(valid)
                                } catch (e: Exception) {
                                    valid.forEach { translation ->
                                        try { appDatabase.chapterTranslationDao().insertReplace(translation) }
                                        catch (translationError: Exception) {
                                            Timber.w(translationError, "Failed to insert chapter translation")
                                        }
                                    }
                                }
                            }
                        }
                    )

                    // Restore book translations — chunked
                    val totalBookTranslations = backupDatabase.newDatabase.bookTranslationDao().count()
                    Timber.d("mergeToDatabase: Backup contains $totalBookTranslations total book translations")
                    processInChunks(
                        total = totalBookTranslations, initialChunkSize = 500, label = "book_translations",
                        fetchChunk = { limit, offset ->
                            backupDatabase.newDatabase.bookTranslationDao().getChunk(limit, offset)
                        },
                        processChunk = { chunk ->
                            val valid = chunk.filter { it.bookUrl in restoredBookUrls }
                            if (valid.isNotEmpty()) {
                                try {
                                    appDatabase.bookTranslationDao().insertReplace(valid)
                                } catch (e: Exception) {
                                    valid.forEach { bt ->
                                        try { appDatabase.bookTranslationDao().insertReplace(bt) }
                                        catch (btError: Exception) {
                                            Timber.w(btError, "Failed to insert book translation")
                                        }
                                    }
                                }
                            }
                        }
                    )

                    // Restore extensions (plugins)
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.restoring_plugins)
                    }

                    val backupExtensions = backupDatabase.newDatabase.extensionDao().getAll()
                    if (backupExtensions.isNotEmpty()) {
                        Timber.d("mergeToDatabase: Found ${backupExtensions.size} extensions in backup, overwritePlugins=$overwritePlugins")
                        if (overwritePlugins) {
                            backupExtensions.forEach { backupExt ->
                                val current = appDatabase.extensionDao().get(backupExt.id)
                                if (current == null || compareVersions(backupExt.version, current.version) > 0) {
                                    appDatabase.extensionDao().insert(backupExt)
                                }
                            }
                            Timber.d("mergeToDatabase: Processed ${backupExtensions.size} extensions with version check")
                        } else {
                            Timber.d("mergeToDatabase: Skipping all extensions (overwritePlugins=false)")
                        }
                    } else {
                            Timber.d("mergeToDatabase: No extensions in backup")
                        }

                        // Restore reading history — chunked
                        val totalHistory = backupDatabase.newDatabase.readingHistoryDao().count()
                        processInChunks(
                            total = totalHistory, initialChunkSize = 500, label = "reading_history",
                            fetchChunk = { limit, offset ->
                                backupDatabase.newDatabase.readingHistoryDao().getChunk(limit, offset)
                            },
                            processChunk = { chunk ->
                                if (chunk.isNotEmpty()) {
                                    appDatabase.readingHistoryDao().upsert(chunk)
                                }
                            }
                        )

                        backupDatabase.close()
                        backupDatabase.delete()
                        Timber.d("mergeToDatabase: Database merge completed successfully")

                }.onError {
                    Timber.e(it.exception, "mergeToDatabase: Failed to merge database")
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore failure - invalid database".hashCode()
                    ) {
                        removeProgressBar()
                        text = getString(R.string.failed_to_restore_invalid_backup_database) +
                                ": ${it.exception.message?.take(100)}"
                    }
                }.onSuccess {
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore success".hashCode()
                    ) {
                        title = getString(R.string.backup_restored)
                    }
                }
            }

            suspend fun mergeToSettings(settingsInputStream: InputStream) {
                tryAsResponse {
                    notificationsCenter.modifyNotification(
                        notificationBuilder,
                        notificationId = notificationId
                    ) {
                        text = getString(R.string.restoring_settings)
                    }

                    val settingsString = settingsInputStream.bufferedReader().readText()
                    SettingsBackupCodec.decodeAndMerge(JSONObject(settingsString), appPreferences)
                }.onError {
                    Timber.e(it.exception, "mergeToSettings: Failed to merge settings")
                }
            }

            fun mergeToBookFolder(entry: ZipEntry, entryInputStream: InputStream) {
                try {
                    val baseDir = appRepository.settings.folderBooks.parentFile ?: return
                    val canonicalBase = baseDir.canonicalFile
                    val file = File(baseDir, entry.name).canonicalFile
                    if (!file.path.startsWith(canonicalBase.path + File.separator)) {
                        Timber.w("mergeToBookFolder: Zip slip attempt blocked for ${entry.name}")
                        return
                    }
                    if (file.isDirectory) return
                    file.parentFile?.mkdirs()
                    if (file.parentFile?.exists() != true) {
                        Timber.w("mergeToBookFolder: Cannot create parent dir for ${entry.name}")
                        return
                    }
                    file.outputStream().use { output ->
                        entryInputStream.copyTo(output)
                    }
                } catch (e: Exception) {
                    Timber.e(e, "mergeToBookFolder: Error processing entry: ${entry.name}")
                }
            }

            suspend fun mergeToLuaExtensions(entry: ZipEntry, entryInputStream: InputStream) {
                try {
                    val luaDir = File(context.filesDir, "lua_extensions")
                    luaDir.mkdirs()
                    val fileName = entry.name.removePrefix("lua_extensions/")
                    if (fileName.isNotEmpty() && !fileName.contains("/")) {
                        val file = File(luaDir, fileName)
                        file.outputStream().use { output ->
                            entryInputStream.copyTo(output)
                        }
                        Timber.d("mergeToLuaExtensions: Restored $fileName")
                    }
                } catch (e: Exception) {
                    Timber.e(e, "mergeToLuaExtensions: Error processing entry ${entry.name}")
                }
            }

            notificationsCenter.modifyNotification(
                notificationBuilder,
                notificationId = notificationId
            ) {
                text = getString(R.string.adding_images)
            }

            var databaseTempFile: File? = null
            var currentEntryName: String? = null

            // A failed attempt must not leave the temp database behind for the next one
            fun cleanupTempDatabase() {
                val temp = databaseTempFile ?: File(context.cacheDir, "restore_db_temp")
                if (temp.exists() && !temp.delete()) Timber.w("restoreData: failed to delete temp db file")
            }

            // Bytes actually pulled from the archive — reported when it turns out truncated
            var archiveBytesRead = 0L
            val countingStream = object : FilterInputStream(bufferedStream) {
                override fun read(): Int {
                    val b = `in`.read()
                    if (b >= 0) archiveBytesRead += 1
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = `in`.read(b, off, len)
                    if (n > 0) archiveBytesRead += n
                    return n
                }
            }

            activeStage = "reading archive entries"
            try {
                ZipInputStream(countingStream).use { zipStream ->
                    // End of archive is null; a read error on a later entry must not be
                    // swallowed here, otherwise restore "succeeds" with partial data.
                    while (true) {
                        val entry = zipStream.nextEntry ?: break
                        if (entry.isDirectory) continue
                        currentEntryName = entry.name
                        activeStage = "processing entry: ${entry.name}"
                        try {
                            when {
                                entry.name == "database.sqlite3" -> {
                                    val f = File(context.cacheDir, "restore_db_temp")
                                    try {
                                        f.outputStream().use { zipStream.copyTo(it) }
                                    } catch (e: Exception) {
                                        // Drop the partial temp file, a later attempt must not pick it up
                                        if (!f.delete()) Timber.w("restoreData: failed to delete partial temp db file")
                                        throw e
                                    }
                                    // Assigned only after the entry was copied successfully
                                    databaseTempFile = f
                                }
                                entry.name == "settings.json" -> mergeToSettings(zipStream)
                                entry.name.startsWith("lua_extensions/") && overwritePlugins -> mergeToLuaExtensions(entry, zipStream)
                                entry.name.startsWith("lua_extensions/") -> Timber.d("restoreData: Skipping plugin (overwritePlugins=false): ${entry.name}")
                                entry.name.startsWith("books/") -> mergeToBookFolder(entry, zipStream)
                                else -> Timber.w("restoreData: Skipping unknown entry: ${entry.name}")
                            }
                            zipStream.closeEntry()
                        } catch (e: Exception) {
                            // Truncated entry data surfaces as EOF/IOException and goes to the
                            // outer handler; other per-entry errors are logged and skipped.
                            if (e is IOException) throw e
                            Timber.e(e, "restoreData: Error processing entry ${entry.name}")
                        }
                    }
                }
            } catch (e: Exception) {
                // A database copied before the failure would otherwise stay in cache
                cleanupTempDatabase()
                if (e is IOException) {
                    Timber.e(e, "restoreData: Backup file is incomplete or corrupted (entry=$currentEntryName, fileSize=$backupFileSize bytes, read=$archiveBytesRead bytes)")
                    notificationsCenter.showNotification(
                        channelName = channelName,
                        channelId = channelId,
                        notificationId = "Backup restore failure - invalid zip".hashCode()
                    ) {
                        removeProgressBar()
                        text = getString(R.string.failed_to_restore_backup_incomplete)
                    }
                    return@withContext false
                }
                Timber.e(e, "restoreData: Failed to read ZIP file (entry=$currentEntryName, read=$archiveBytesRead bytes)")
                notificationsCenter.showNotification(
                    channelName = channelName,
                    channelId = channelId,
                    notificationId = "Backup restore failure - invalid zip".hashCode()
                ) {
                    removeProgressBar()
                    text = getString(R.string.failed_to_restore_read_error, e.message ?: "")
                }
                return@withContext false
            }


            // A file cut off right at an entry boundary makes nextEntry return null
            // instead of failing, so verify the archive really ends with its central
            // directory before reporting success.
            if (backupFileSize != null && isArchiveTruncated(uri, backupFileSize, archiveBytesRead)) {
                Timber.e("restoreData: Backup archive is cut off before the central directory (fileSize=$backupFileSize bytes, read=$archiveBytesRead bytes)")
                cleanupTempDatabase()
                notificationsCenter.showNotification(
                    channelName = channelName,
                    channelId = channelId,
                    notificationId = "Backup restore failure - invalid zip".hashCode()
                ) {
                    removeProgressBar()
                    text = getString(R.string.failed_to_restore_backup_incomplete)
                }
                return@withContext false
            }

            // Without the database entry there is nothing to merge — a foreign ZIP
            // would otherwise be reported as a successful restore.
            if (databaseTempFile == null) {
                Timber.e("restoreData: Backup archive has no database.sqlite3 entry (fileSize=$backupFileSize bytes, read=$archiveBytesRead bytes)")
                cleanupTempDatabase()
                notificationsCenter.showNotification(
                    channelName = channelName,
                    channelId = channelId,
                    notificationId = "Backup restore failure - invalid zip".hashCode()
                ) {
                    removeProgressBar()
                    text = getString(R.string.failed_to_restore_backup_missing_database)
                }
                return@withContext false
            }

            // ponytail: merge database AFTER all files (covers, plugins) are on disk
            // so Room observers see valid local covers and don't fetch from network.
            activeStage = "merging database"
            databaseTempFile?.let { f ->
                try {
                    f.inputStream().buffered().use { stream ->
                        mergeToDatabase(stream)
                    }
                } finally {
                    if (!f.delete()) Timber.w("restoreData: failed to delete temp db file")
                }
            }

            // Validate restored covers: any corrupt/non-image cover file is deleted so the DB
            // never points at a broken image. Valid covers keep their new last-modified timestamp,
            // which (together with addLastModifiedToFileCacheKey in the ImageLoader) invalidates Coil.
            try {
                val booksDir = appRepository.settings.folderBooks
                if (booksDir.exists()) {
                    booksDir.walkTopDown()
                        .filter { it.isFile && it.name == AppFileResolver.COVER_PATH_RELATIVE_TO_BOOK }
                        .forEach { cover ->
                            if (!isCoverValid(cover)) {
                                Timber.w("restoreData: deleting corrupt restored cover ${cover.absolutePath}")
                                cover.delete()
                            }
                        }
                }
            } catch (e: Exception) {
                Timber.e(e, "restoreData: cover validation failed")
            }

            File(context.cacheDir, "image_cache").deleteRecursively()

            // Clear source cache to force LuaSourceProvider to reload from restored lua_extensions/
            try {
                val sourceCacheFile = File(context.filesDir, "source_cache.json")
                if (sourceCacheFile.exists()) {
                    sourceCacheFile.delete()
                    Timber.d("restoreData: Cleared source_cache.json")
                }
            } catch (e: Exception) {
                Timber.e(e, "restoreData: Failed to clear source cache")
            }

            notificationsCenter.modifyNotification(
                notificationBuilder,
                notificationId = notificationId
            ) {
                removeProgressBar()
                text = getString(R.string.data_restored)
            }

            // ponytail: activity restart removed — it caused NPE in deliverResultsIfNeeded
            // and killed the ViewModel subscription to the Room Flow.
            // Cache/source cleanup above handles everything the restart was meant to.
            true
        } finally {
            inputStream.close()
        }
    }

    /**
     * True only when the file is verified to end without its end-of-central-directory
     * record, i.e. it was cut off after the last entry.
     *
     * ZipInputStream buffers up to 512 bytes ahead, so after a clean end of entries
     * the unread delta (`fileSize - archiveBytesRead`) can be 0 even for a complete
     * archive. The delta is therefore only a trigger: it is checked against the
     * minimum central directory tail size, and then the file end is re-read to look
     * for the EOCD signature. If the end cannot be re-read the check is skipped
     * rather than blocking a valid restore.
     */
    private fun isArchiveTruncated(uri: Uri, fileSize: Long, archiveBytesRead: Long): Boolean {
        // Minimum central directory tail left unread after a complete read: CEN (46+) + EOCD (22)
        val unread = fileSize - archiveBytesRead
        if (unread < 0 || unread >= 64) return false
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                var toSkip = fileSize - 22
                while (toSkip > 0) {
                    val skipped = stream.skip(toSkip)
                    if (skipped <= 0) break
                    toSkip -= skipped
                }
                val tail = ByteArray(22)
                var read = 0
                while (read < tail.size) {
                    val n = stream.read(tail, read, tail.size - read)
                    if (n <= 0) break
                    read += n
                }
                read < tail.size ||
                    tail[0] != 0x50.toByte() || tail[1] != 0x4B.toByte() ||
                    tail[2] != 0x05.toByte() || tail[3] != 0x06.toByte()
            } ?: false
        } catch (e: Exception) {
            Timber.w(e, "restoreData: Failed to verify archive end, skipping truncation check")
            false
        }
    }

    private fun compareVersions(v1: String, v2: String): Int {
        val parts1 = v1.split(".").map { it.toIntOrNull() ?: 0 }
        val parts2 = v2.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(parts1.size, parts2.size)) {
            val cmp = (parts1.getOrElse(i) { 0 }).compareTo(parts2.getOrElse(i) { 0 })
            if (cmp != 0) return cmp
        }
        return 0
    }
}