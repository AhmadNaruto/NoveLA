package my.noveldokusha.coreui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lightweight Compose scrollbar overlay for a [LazyListState], supporting
 * auto-fade visibility and vertical thumb drag scrolling.
 */
@Composable
fun LazyColumnScrollbar(
    state: LazyListState,
    modifier: Modifier = Modifier,
    thumbWidth: Dp = 6.dp,
    touchWidth: Dp = 24.dp,
    thumbColor: Color = MaterialTheme.colorScheme.primary,
    thumbUnselectedAlpha: Float = 0.45f,
) {
    val metrics by remember(state) {
        derivedStateOf {
            val layoutInfo = state.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            val visibleItems = layoutInfo.visibleItemsInfo
            if (totalItems == 0 || visibleItems.isEmpty()) return@derivedStateOf null

            val canScroll = state.canScrollForward || state.canScrollBackward
            if (!canScroll) return@derivedStateOf null

            val first = visibleItems.first()
            val firstSize = first.size.coerceAtLeast(1)
            val fractionalFirst = first.index + (-first.offset).coerceAtLeast(0).toFloat() / firstSize

            val last = visibleItems.last()
            val lastVisibleRatio = ((layoutInfo.viewportEndOffset - last.offset)
                .coerceIn(0, last.size).toFloat() / last.size.coerceAtLeast(1))
            val visibleCount = (visibleItems.size - 1).coerceAtLeast(0) + lastVisibleRatio

            val thumbFraction = (visibleCount / totalItems.toFloat()).coerceIn(0.06f, 1f)
            val maxIndex = (totalItems - visibleCount).coerceAtLeast(0.01f)
            val progress = (fractionalFirst / maxIndex).coerceIn(0f, 1f)
            ScrollbarMetrics(thumbFraction, progress, totalItems)
        }
    }

    var isDragging by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(state.isScrollInProgress, isDragging) {
        if (state.isScrollInProgress || isDragging) {
            visible = true
        } else {
            delay(900)
            visible = false
        }
    }

    val alpha by animateFloatAsState(
        targetValue = if (visible) (if (isDragging) 0.9f else thumbUnselectedAlpha) else 0f,
        animationSpec = tween(durationMillis = if (visible) 120 else 350),
        label = "scrollbarAlpha",
    )

    val currentMetrics = metrics ?: return
    val scope = rememberCoroutineScope()
    var containerHeightPx by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerHeightPx = it.height.toFloat() },
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(touchWidth)
                .pointerInput(currentMetrics.totalItems) {
                    detectVerticalDragGestures(
                        onDragStart = { isDragging = true },
                        onDragEnd = { isDragging = false },
                        onDragCancel = { isDragging = false },
                        onVerticalDrag = { change, _ ->
                            change.consume()
                            val h = containerHeightPx
                            if (h > 0f) {
                                val fraction = (change.position.y / h).coerceIn(0f, 1f)
                                val targetIndex = (fraction * (currentMetrics.totalItems - 1))
                                    .toInt()
                                    .coerceIn(0, currentMetrics.totalItems - 1)
                                scope.launch { state.scrollToItem(targetIndex) }
                            }
                        },
                    )
                },
        ) {
            Canvas(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(thumbWidth + 4.dp),
            ) {
                if (alpha <= 0.01f) return@Canvas
                val thumbPx = thumbWidth.toPx()
                val minThumbHeight = 28.dp.toPx()
                val thumbHeight = (size.height * currentMetrics.thumbFraction)
                    .coerceIn(minThumbHeight, size.height)
                val top = (size.height - thumbHeight) * currentMetrics.progress
                drawRoundRect(
                    color = thumbColor.copy(alpha = alpha),
                    topLeft = Offset(x = size.width - thumbPx - 2.dp.toPx(), y = top),
                    size = Size(width = thumbPx, height = thumbHeight),
                    cornerRadius = CornerRadius(thumbPx / 2f, thumbPx / 2f),
                )
            }
        }
    }
}

private data class ScrollbarMetrics(
    val thumbFraction: Float,
    val progress: Float,
    val totalItems: Int,
)
