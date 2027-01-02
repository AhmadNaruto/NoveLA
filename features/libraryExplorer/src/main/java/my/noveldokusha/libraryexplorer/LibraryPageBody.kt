package my.noveldokusha.libraryexplorer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import my.noveldokusha.coreui.icons.filled.Book
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.appPreferences.SourceStripPosition
import my.noveldokusha.core.utils.refererFor
import my.noveldokusha.strings.R
import my.noveldokusha.coreui.components.BookImageButtonView
import my.noveldokusha.coreui.components.BookRatingBadge
import my.noveldokusha.core.rememberResolvedBookImagePath
import my.noveldokusha.feature.local_database.BookWithContext

@Composable
internal fun LibraryPageBody(
    list: List<BookWithContext>,
    onClick: (BookWithContext) -> Unit,
    onLongClick: (BookWithContext) -> Unit,
    getSourceName: (String) -> String,
    // Количество колонок: от 2 до 6, дефолт 3
    gridColumns: Int = 3,
    // Позиция полосы источника: кромка обложки (OnCover), плашка под обложкой (BelowCover) или чистая карточка (InfoPanel)
    sourceStripPosition: SourceStripPosition = SourceStripPosition.InfoPanel,
    selectedBooks: Map<String, Boolean> = emptyMap(),
    isSelectionMode: Boolean = false,
    pendingRemoval: Set<String> = emptySet(),
    gridState: LazyGridState = rememberLazyGridState(),
    // bookUrl → переведённое название новеллы (берётся из BookTranslation).
    // Пустая/отсутствующая запись = показываем оригинал.
    translatedTitles: Map<String, String> = emptyMap(),
) {
    if (list.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Filled.Book,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.no_books_in_library),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(gridColumns.coerceIn(2, 6)),
            contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp, start = 4.dp, end = 4.dp),
        ) {
            items(
                items = list,
                key = { it.book.url },
                contentType = { "book" }
            ) {
                val isSelected = selectedBooks[it.book.url] ?: false
                val isRemoving = it.book.url in pendingRemoval
                if (!isRemoving) {
                    Box(modifier = Modifier.animateItem()) {
                        val bookUrl = it.book.url
                        val rating = it.book.rating
                        val notReadCount = (it.chaptersCount - it.chaptersReadCount).coerceAtLeast(0)
                        val itemOnClick = remember(bookUrl, onClick) { { onClick(it) } }
                        val itemOnLongClick = remember(bookUrl, onLongClick) { { onLongClick(it) } }
                        BookImageButtonView(
                            title = translatedTitles[bookUrl]?.takeIf { t -> t.isNotBlank() } ?: it.book.title,
                            coverImageModel = rememberResolvedBookImagePath(
                                bookUrl = bookUrl,
                                imagePath = it.book.coverImageUrl
                            ),
                            onClick = itemOnClick,
                            onLongClick = itemOnLongClick,
                            sourceStripUnreadCount = notReadCount,
                            sourceStripSourceName = getSourceName(bookUrl),
                            sourceStripPosition = sourceStripPosition,
                            fadeInDurationMillis = 150,
                            topRightBadge = { BookRatingBadge(rating = rating) },
                            forceCache = true
                        )

                        // Selection overlay
                        if (isSelectionMode && isSelected) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = stringResource(R.string.selected),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .size(48.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
        // Prefetch next images while scrolling to avoid decode spikes
        // ponytail: track all disposables — previous code leaked 4 of 5 prefetch requests
        val context = LocalContext.current
        val imageLoader = SingletonImageLoader.get(context)
        val appFileResolver = remember(context) { AppFileResolver(context) }
        val latestList by rememberUpdatedState(list)
        val clampedColumns = gridColumns.coerceIn(2, 6)
        val prefetchWidthPx = remember(context, clampedColumns) {
            (context.resources.displayMetrics.widthPixels / clampedColumns).coerceAtLeast(1)
        }
        val prefetchHeightPx = remember(prefetchWidthPx) {
            (prefetchWidthPx * 1.45f).toInt().coerceAtLeast(1)
        }
        LaunchedEffect(gridState, prefetchWidthPx, prefetchHeightPx) {
            val pendingPrefetch = mutableListOf<coil3.request.Disposable>()
            snapshotFlow {
                gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            }.collect { lastVisibleIndex ->
                pendingPrefetch.forEach { it.dispose() }
                pendingPrefetch.clear()
                val currentList = latestList
                val prefetchCount = 5
                val startIndex = lastVisibleIndex + 1
                val endIndex = minOf(startIndex + prefetchCount, currentList.size)
                for (i in startIndex until endIndex) {
                    val book = currentList[i]
                    val request = ImageRequest.Builder(context)
                        .data(appFileResolver.resolvedBookImagePath(
                            bookUrl = book.book.url,
                            imagePath = book.book.coverImageUrl
                        ))
                        .size(prefetchWidthPx, prefetchHeightPx)
                        .precision(Precision.INEXACT)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .apply {
                            val url = book.book.coverImageUrl
                            val referer = url.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let(::refererFor)
                            if (!referer.isNullOrEmpty()) {
                                httpHeaders(
                                    NetworkHeaders.Builder()
                                        .set("Referer", referer)
                                        .build()
                                )
                            }
                        }
                        .build()
                    pendingPrefetch.add(imageLoader.enqueue(request))
                }
            }
        }
    }
}


