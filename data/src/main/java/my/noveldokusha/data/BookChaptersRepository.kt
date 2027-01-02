package my.noveldokusha.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.feature.local_database.AppDatabase
import my.noveldokusha.feature.local_database.DAOs.ChapterDao
import my.noveldokusha.feature.local_database.tables.Chapter

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BookChaptersRepository @Inject constructor(
    private val chapterDao: ChapterDao,
    private val appDatabase: AppDatabase,
) {
    suspend fun update(chapter: Chapter) = chapterDao.update(chapter)
    suspend fun updatePosition(chapterUrl: String, lastReadPosition: Int, lastReadOffset: Int) =
        chapterDao.updatePosition(
            chapterUrl = chapterUrl,
            lastReadPosition = lastReadPosition,
            lastReadOffset = lastReadOffset
        )

    suspend fun setAsRead(chapterUrl: String, read: Boolean) =
        chapterDao.setAsRead(chapterUrl, read)

    suspend fun get(url: String) = chapterDao.get(url)
    suspend fun hasChapters(bookUrl: String) = chapterDao.hasChapters(bookUrl)
    suspend fun getAll() = chapterDao.getAll()
    suspend fun count() = chapterDao.count()
    suspend fun countByBookUrl(bookUrl: String) = chapterDao.countByBookUrl(bookUrl)
    suspend fun countReadByBookUrl(bookUrl: String) = chapterDao.countReadByBookUrl(bookUrl)
    suspend fun getChunk(limit: Int, offset: Int) = chapterDao.getChunk(limit, offset)
    suspend fun updateTitle(url: String, title: String) =
        chapterDao.updateTitle(url, title)

    suspend fun setAsRead(chaptersUrl: List<String>) =
        chaptersUrl.chunked(500).forEach { chapterDao.setAsRead(it) }

    suspend fun setAsUnread(chaptersUrl: List<String>) =
        chaptersUrl.chunked(500).forEach { chapterDao.setAsUnread(it) }

    suspend fun setAllAsReadByBookUrl(bookUrl: String) =
        chapterDao.setAllAsReadByBookUrl(bookUrl)

    suspend fun setAllAsUnreadByBookUrl(bookUrl: String) =
        chapterDao.setAllAsUnreadByBookUrl(bookUrl)

    suspend fun insert(chapters: List<Chapter>) =
        chapterDao.insert(chapters.filter(::isValid))

    private suspend fun insertReplace(chapters: List<Chapter>) =
        chapterDao.insertReplace(chapters.filter(::isValid))

    suspend fun removeAllFromBook(bookUrl: String) = chapterDao.removeAllFromBook(bookUrl)
    suspend fun chapters(bookUrl: String) = chapterDao.chapters(bookUrl)
    suspend fun getChapterUrls(bookUrl: String) = chapterDao.getChapterUrls(bookUrl)
    suspend fun getFirstChapter(bookUrl: String) = chapterDao.getFirstChapter(bookUrl)
    fun getChaptersWithContextFlow(bookUrl: String) =
        chapterDao.getChaptersWithContextFlow(bookUrl)

    suspend fun merge(newChapters: List<Chapter>, bookUrl: String) = withContext(Dispatchers.IO) {
        val currentByUrl = chapters(bookUrl).associateBy { it.url }
        val toUpsert = mutableListOf<Chapter>()

        for (chapter in newChapters) {
            val existing = currentByUrl[chapter.url]
            if (existing == null) {
                toUpsert.add(chapter)
            } else {
                val merged = existing.copy(
                    title = chapter.title.ifBlank { existing.title },
                    position = chapter.position,
                    uploaded = chapter.uploaded ?: existing.uploaded,
                    volume = chapter.volume ?: existing.volume
                )
                if (merged != existing) {
                    toUpsert.add(merged)
                }
            }
        }

        appDatabase.transaction {
            if (toUpsert.isNotEmpty()) {
                insertReplace(toUpsert)
            }

            if (newChapters.isNotEmpty() && newChapters.size >= currentByUrl.size * 0.3) {
                val newUrls = newChapters.mapTo(HashSet(newChapters.size)) { it.url }
                val removedUrls = currentByUrl.keys.filter { it !in newUrls }
                if (removedUrls.isNotEmpty()) {
                    removedUrls.chunked(500).forEach { chunk ->
                        chapterDao.removeByUrls(chunk)
                    }
                }
            }
        }
    }
}