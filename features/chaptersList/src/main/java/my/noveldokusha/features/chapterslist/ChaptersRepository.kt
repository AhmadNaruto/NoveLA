package my.noveldokusha.features.chapterslist

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import my.noveldokusha.data.AppRepository
import my.noveldokusha.data.DownloaderRepository
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.core.appPreferences.TernaryState
import my.noveldokusha.feature.local_database.DAOs.ChapterBodyDao
import my.noveldokusha.feature.local_database.tables.Book
import my.noveldokusha.core.utils.normalizeBookUrl
import dagger.hilt.android.scopes.ViewModelScoped
import java.util.Locale
import javax.inject.Inject

@ViewModelScoped
internal class ChaptersRepository @Inject constructor(
    private val appRepository: AppRepository,
    private val downloaderRepository: DownloaderRepository,
    private val appPreferences: AppPreferences,
    private val chapterBodyDao: ChapterBodyDao,
) {

    suspend fun downloadBookMetadata(bookUrl: String, bookTitle: String) = coroutineScope {
        val normalizedUrl = normalizeBookUrl(bookUrl)
        val coverUrl = async { downloaderRepository.bookCoverImageUrl(bookUrl = normalizedUrl) }
        val description = async { downloaderRepository.bookDescription(bookUrl = normalizedUrl) }

        appRepository.libraryBooks.upsertCanonical(
            Book(
                title = bookTitle,
                url = normalizedUrl,
                coverImageUrl = coverUrl.await().toSuccessOrNull()?.data ?: "",
                description = description.await().toSuccessOrNull()?.data ?: ""
            )
        )
    }


    fun getChaptersSortedFlow(bookUrl: String) = combine(
        appRepository.bookChapters.getChaptersWithContextFlow(bookUrl = bookUrl),
        chapterBodyDao.getDownloadedUrlsFlow(bookUrl),
    ) { chapters, downloadedUrls ->
        val downloadedSet = downloadedUrls.toSet()
        if (downloadedSet.isEmpty()) chapters
        else chapters.map { if (it.chapter.url in downloadedSet) it.copy(downloaded = true) else it }
    }
        .combine(appPreferences.CHAPTERS_SORT_ASCENDING.flow()) { chapters, sorted ->
            when (sorted) {
                TernaryState.Active -> chapters.sortedBy { it.chapter.position }
                TernaryState.Inverse -> chapters.sortedByDescending { it.chapter.position }
                TernaryState.Inactive -> chapters
            }
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    suspend fun getLastReadChapter(bookUrl: String): String? =
        appRepository.libraryBooks.get(bookUrl)?.lastReadChapter

    /**
     * Размеры скачанных глав новеллы из БД.
     */
    fun getChapterSizesFlow(bookUrl: String): Flow<Map<String, ChapterSize>> =
        chapterBodyDao.getSizesByBookUrls(listOf(bookUrl))
            .map { sizes -> sizes.associate { it.url to ChapterSize(it.sizeBytes) } }
            .distinctUntilChanged()
}

/** Размер главы для UI-лейбла. `null` — размер неизвестен (лейбл скрыт). */
data class ChapterSize(val sizeBytes: Long? = null)

private const val KB = 1024.0
private const val MB = KB * 1024

internal fun formatBytes(bytes: Long): String = when {
    bytes >= MB -> "%.1f MB".format(Locale.US, bytes / MB)
    bytes >= KB -> "%.0f KB".format(Locale.US, bytes / KB)
    else -> "$bytes B"
}