package my.noveldokusha.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.Response
import my.noveldokusha.core.isLocalUri
import my.noveldokusha.core.isValidChapterContent
import my.noveldokusha.core.chapterContentIssue
import my.noveldokusha.core.map
import my.noveldokusha.core.utils.decodePages
import my.noveldokusha.data.DownloaderRepository
import my.noveldokusha.feature.local_database.AppDatabase
import my.noveldokusha.feature.local_database.DAOs.ChapterBodyDao
import my.noveldokusha.feature.local_database.DAOs.ChapterTranslationDao
import my.noveldokusha.feature.local_database.tables.ChapterBody
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ChapterBodyRepository @Inject constructor(
    private val chapterBodyDao: ChapterBodyDao,
    private val chapterTranslationDao: ChapterTranslationDao,
    private val appDatabase: AppDatabase,
    private val bookChaptersRepository: BookChaptersRepository,
    private val downloaderRepository: DownloaderRepository,
) {
    suspend fun getAll() = chapterBodyDao.getAll()
    suspend fun insertReplace(chapterBodies: List<ChapterBody>) =
        chapterBodyDao.insertReplace(chapterBodies)

    private suspend fun insertReplace(chapterBody: ChapterBody) =
        chapterBodyDao.insertReplace(chapterBody)

    suspend fun removeRows(chaptersUrl: List<String>) {
        appDatabase.transaction {
            chaptersUrl.chunked(500).forEach { chunk ->
                chapterBodyDao.removeChapterRows(chunk)
                chunk.forEach { chapterUrl ->
                    chapterTranslationDao.deleteChapterTranslations(chapterUrl)
                }
            }
        }
    }

    /**
     * Скачивание главы для оффлайн-доступа (текстовая глава + сохранение тела в кэш).
     * Ошибка: [Response.Error] — DownloadManager ретраит.
     */
    suspend fun fetchChapterForDownload(
        urlChapter: String,
    ): Response<String> {
        if (urlChapter.isLocalUri) {
            return fetchBody(urlChapter, tryCache = true)
        }
        return withContext(Dispatchers.IO) {
            downloaderRepository.bookChapter(urlChapter)
        }.let { response ->
            when (response) {
                is Response.Success -> {
                    val download = response.data
                    if (download.body.isNotBlank() && isValidChapterContent(download.body)) {
                        insertWithTitle(
                            ChapterBody(url = urlChapter, body = download.body),
                            title = download.title
                        )
                        Response.Success(download.body)
                    } else {
                        Timber.w("fetchChapterForDownload: rejected body url=$urlChapter issue=${chapterContentIssue(download.body)}")
                        Response.Error("Empty content for $urlChapter", Exception())
                    }
                }
                is Response.Error -> response
            }
        }
    }

    private suspend fun insertWithTitle(chapterBody: ChapterBody, title: String?) = appDatabase.transaction {
        insertReplace(chapterBody)
        // Название приходит из списка глав, а не из тела: пустой/пробельный
        // title не должен затирать сохранённое (регресс 5f96c931).
        if (!title.isNullOrBlank()) bookChaptersRepository.updateTitle(chapterBody.url, title)
    }

    suspend fun count() = chapterBodyDao.count()
    suspend fun getChunk(limit: Int, offset: Int) = chapterBodyDao.getChunk(limit, offset)

    suspend fun clearAllCache(): Int {
        return appDatabase.transaction {
            val c = chapterBodyDao.deleteAll()
            chapterTranslationDao.deleteAllTranslations()
            c
        }
    }

    suspend fun getCacheSizeBytes(): Long =
        chapterBodyDao.getCacheSizeBytes()

    suspend fun getCachedBody(urlChapter: String): String? {
        return chapterBodyDao.get(urlChapter)?.body?.takeIf { it.isNotBlank() && isValidChapterContent(it) }
    }

    suspend fun fetchBody(urlChapter: String, tryCache: Boolean = true): Response<String> {
        Timber.d("FetchBody: url=$urlChapter tryCache=$tryCache isLocal=${urlChapter.isLocalUri}")
        if (tryCache) chapterBodyDao.get(urlChapter)?.let {
            Timber.d("FetchBody: cache HIT url=$urlChapter bodyLen=${it.body.length}")
            // Локальные главы (fb2/epub) не имеют сетевого источника для перезагрузки:
            // Cloudflare-валидация к ним неприменима, а удаление записи необратимо.
            // Возвращаем тело как есть, даже короткое.
            if (urlChapter.isLocalUri) return@fetchBody Response.Success(it.body)
            // Возвращаем из кэша только валидный контент
            val cachedIssue = chapterContentIssue(it.body)
            if (cachedIssue == null) return@fetchBody Response.Success(it.body)
            // Удаляем невалидную запись чтобы не мешала следующим попыткам
            Timber.w("FetchBody: removed invalid cached body url=$urlChapter issue=$cachedIssue bodyLen=${it.body.length}")
            chapterBodyDao.removeChapterRows(listOf(urlChapter))
        }

        Timber.d("FetchBody: cache MISS url=$urlChapter")

        if (urlChapter.isLocalUri) {
            Timber.e("FetchBody: LOCAL ERROR — тело отсутствует в БД url=$urlChapter. Возможная причина: тело удалено старой версией или не вставлено при импорте. Нужен переимпорт книги.")
            return Response.Error(
                """
                Unable to load chapter from url:
                $urlChapter
                
                Source is local but chapter content missing.
            """.trimIndent(), Exception()
            )
        }

        // Сетевой вызов — явно переключаемся на Dispatchers.IO
        return withContext(Dispatchers.IO) {
            downloaderRepository.bookChapter(urlChapter)
        }.onSuccess {
            Timber.d("FetchBody: network url=$urlChapter bodyLen=${it.body.length} valid=${it.body.isNotBlank() && isValidChapterContent(it.body)}")
            chapterContentIssue(it.body)?.let { issue ->
                Timber.w("FetchBody: rejected network body url=$urlChapter issue=$issue")
            }
        }.onError {
            Timber.w("FetchBody: network ERROR url=$urlChapter error=${it.message}")
        }.map {
            // Сохраняем в БД только валидный контент
            if (it.body.isNotBlank() && isValidChapterContent(it.body)) {
                insertWithTitle(
                    chapterBody = ChapterBody(url = urlChapter, body = it.body),
                    title = it.title
                )
            }
            it.body
        }
    }
}
