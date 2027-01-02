package my.noveldokusha.tooling.backup_create

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.backup.SettingsBackupCodec
import my.noveldokusha.data.AppRepository
import my.noveldokusha.data.CoverRepository
import my.noveldokusha.data.backfillCovers
import my.noveldokusha.feature.local_database.AppDatabase
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared coordinator that creates validated backup ZIP archives (DB snapshot, settings,
 * Lua extensions, and library images) and rotates SAF auto-backup files.
 */
@Singleton
class BackupArchiveCreator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appDatabase: AppDatabase,
    private val appRepository: AppRepository,
    private val appPreferences: AppPreferences,
    private val appFileResolver: AppFileResolver,
    private val coverRepository: CoverRepository,
) {
    enum class Stage {
        CLEANING_DATABASE,
        COPYING_DATABASE,
        SAVING_SETTINGS,
        COPYING_PLUGINS,
        COPYING_IMAGES,
    }

    suspend fun createBackupArchive(
        uri: Uri,
        backupImages: Boolean,
        backupSettings: Boolean = true,
        backupPlugins: Boolean = true,
        prepareCovers: (suspend () -> Unit)? = null,
        onStageChanged: (Stage) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val tempDbFile = File(context.cacheDir, "backup_vacuum_into_${System.currentTimeMillis()}.db")
        try {
            onStageChanged(Stage.CLEANING_DATABASE)
            Timber.d("BackupArchiveCreator: Cleaning non-library data before backup")
            appRepository.settings.clearNonLibraryData()

            val sourceIntegrity = appDatabase.integrityCheck()
            if (sourceIntegrity != "ok") {
                throw IllegalStateException("Source database integrity check failed: $sourceIntegrity")
            }

            appDatabase.vacuumInto(tempDbFile.absolutePath)
            Timber.d("BackupArchiveCreator: VACUUM INTO completed (${tempDbFile.length()} bytes)")

            val snapshotIntegrity = AppDatabase.checkFileIntegrity(context, tempDbFile.absolutePath)
            if (snapshotIntegrity != "ok") {
                throw IllegalStateException("Backup snapshot integrity check failed: $snapshotIntegrity")
            }

            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("BackupArchiveCreator: failed to open output stream for $uri")

            stream.use { outputStream ->
                val zip = ZipOutputStream(outputStream)

                onStageChanged(Stage.COPYING_DATABASE)
                run {
                    val entry = ZipEntry("database.sqlite3").apply { method = ZipOutputStream.DEFLATED }
                    tempDbFile.inputStream().use {
                        zip.putNextEntry(entry)
                        it.copyTo(zip)
                    }
                    zip.closeEntry()
                }

                if (backupSettings) {
                    onStageChanged(Stage.SAVING_SETTINGS)
                    val entry = ZipEntry("settings.json").apply { method = ZipOutputStream.DEFLATED }
                    val settingsJson = SettingsBackupCodec.encodeToJson(appPreferences).toString()
                    zip.putNextEntry(entry)
                    zip.write(settingsJson.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }

                if (backupPlugins) {
                    onStageChanged(Stage.COPYING_PLUGINS)
                    val luaDir = File(context.filesDir, "lua_extensions")
                    if (luaDir.exists() && luaDir.isDirectory) {
                        luaDir.listFiles()
                            ?.filter { it.isFile && it.extension == "lua" }
                            ?.forEach { file ->
                                val entry = ZipEntry("lua_extensions/${file.name}")
                                    .apply { method = ZipOutputStream.DEFLATED }
                                file.inputStream().use {
                                    zip.putNextEntry(entry)
                                    it.copyTo(zip)
                                }
                                zip.closeEntry()
                            }
                    }
                }

                if (backupImages) {
                    try {
                        if (prepareCovers != null) {
                            prepareCovers()
                        } else {
                            val books = appRepository.libraryBooks.getAllInLibrary()
                            backfillCovers(books, appFileResolver, coverRepository)
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "BackupArchiveCreator: cover backfill failed, continuing backup")
                    }

                    onStageChanged(Stage.COPYING_IMAGES)
                    val libraryBooks = appRepository.libraryBooks.getAllInLibrary()
                    val libraryFolderNames = libraryBooks
                        .map { book -> appFileResolver.getLocalBookFolderName(book.url) }
                        .toSet()

                    val basePath = appRepository.settings.folderBooks.toPath().parent
                    var imageCount = 0
                    appRepository.settings.folderBooks.walkBottomUp()
                        .filterNot { it.isDirectory }
                        .filter { file ->
                            val relativePath = basePath.relativize(file.toPath()).toString()
                            val bookFolder = relativePath.split("/", "\\").getOrNull(1) ?: ""
                            bookFolder in libraryFolderNames
                        }
                        .forEach { file ->
                            val name = basePath.relativize(file.toPath()).toString()
                            val entry = ZipEntry(name).apply { method = ZipOutputStream.DEFLATED }
                            file.inputStream().use {
                                zip.putNextEntry(entry)
                                it.copyTo(zip)
                            }
                            zip.closeEntry()
                            imageCount++
                        }
                    Timber.d("BackupArchiveCreator: $imageCount images backed up")
                }

                zip.close()
            }
        } catch (e: Exception) {
            Timber.e(e, "BackupArchiveCreator: Backup creation failed, deleting incomplete document")
            deleteBackupDocument(uri)
            throw e
        } finally {
            tempDbFile.delete()
        }

        try {
            validateBackupArchive(uri)
        } catch (e: Exception) {
            if (e is BackupValidationException || e is ZipException) {
                Timber.e(e, "BackupArchiveCreator: Backup archive rejected, deleting document")
                deleteBackupDocument(uri)
            } else {
                Timber.e(e, "BackupArchiveCreator: Verification failed with infrastructure error, keeping document")
            }
            throw e
        }
    }

    fun rotateAutoBackups(
        directoryUri: String,
        maxCount: Int,
        prefix: String = AUTO_BACKUP_PREFIX,
    ) {
        if (maxCount <= 0) return
        val treeUri = Uri.parse(directoryUri)
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)

        val backupFiles = mutableListOf<Pair<String, Long>>()
        try {
            context.contentResolver.query(childrenUri, null, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docIdChild = cursor.getString(
                        cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    )
                    val displayName = cursor.getString(
                        cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    )
                    val lastModified = cursor.getLong(
                        cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    )
                    if (displayName.startsWith(prefix) && displayName.endsWith(".zip")) {
                        backupFiles.add(docIdChild to lastModified)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "BackupArchiveCreator: Failed to list auto backup files")
            return
        }

        backupFiles.sortBy { it.second }
        if (backupFiles.size > maxCount) {
            val toDelete = backupFiles.size - maxCount
            for (i in 0 until toDelete) {
                val docIdToDelete = backupFiles[i].first
                try {
                    val deleteUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdToDelete)
                    if (!DocumentsContract.deleteDocument(context.contentResolver, deleteUri)) {
                        context.contentResolver.delete(deleteUri, null, null)
                    }
                } catch (e: Exception) {
                    Timber.e(e, "BackupArchiveCreator: Failed to delete old backup $docIdToDelete")
                }
            }
        }
    }

    fun deleteBackupDocument(uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Timber.e(e, "BackupArchiveCreator: Failed to delete backup document")
        }
    }

    private fun validateBackupArchive(uri: Uri) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot open backup document for validation")
        input.use { stream -> BackupArchiveValidator.validate(stream) }
    }

    companion object {
        const val AUTO_BACKUP_PREFIX = "auto_backup_"
    }
}
