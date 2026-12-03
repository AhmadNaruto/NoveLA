package my.noveldokusha.features.reader.domain

internal fun indexOfReaderItem(
    list: List<ReaderItem>,
    chapterIndex: Int,
    chapterItemPosition: Int,
): Int {
    if (chapterIndex < 0) return -1
    return if (list.size < 128) {
        indexOfReaderItemLinearSearch(
            list = list,
            chapterIndex = chapterIndex,
            chapterItemPosition = chapterItemPosition,
        )
    } else {
        indexOfReaderItemBinarySearch(
            list = list,
            chapterIndex = chapterIndex,
            chapterItemPosition = chapterItemPosition,
        )
    }
}

/**
 * O(n) search
 */
internal fun indexOfReaderItemLinearSearch(
    list: List<ReaderItem>,
    chapterIndex: Int,
    chapterItemPosition: Int
) = list.indexOfFirst {
    it.chapterIndex == chapterIndex &&
            it is ReaderItem.Position &&
            it.chapterItemPosition == chapterItemPosition
}

/**
 * O(log2(n)) search
 */
internal fun indexOfReaderItemBinarySearch(
    list: List<ReaderItem>,
    chapterIndex: Int,
    chapterItemPosition: Int
): Int {
    var low = 0
    var high = list.lastIndex

    while (low <= high) {
        var mid = low + (high - low) / 2
        val it = list[mid]
        val compare = when (val compareChapter = it.chapterIndex.compareTo(chapterIndex)) {
            0 -> when (it) {
                is ReaderItem.Position -> it.chapterItemPosition.compareTo(chapterItemPosition)
                else -> {
                    // Landed on a non-position item in the target chapter; probe forward
                    // within mid..high without allocating a subList.
                    var posIndex = -1
                    for (i in mid..high) {
                        val candidate = list[i]
                        if (candidate.chapterIndex != chapterIndex) break
                        if (candidate is ReaderItem.Position) {
                            posIndex = i
                            break
                        }
                    }
                    if (posIndex == -1) {
                        +1
                    } else {
                        mid = posIndex
                        val item = list[mid] as ReaderItem.Position
                        item.chapterItemPosition.compareTo(chapterItemPosition)
                    }
                }
            }
            else -> compareChapter
        }
        when {
            compare < 0 -> low = mid + 1
            compare > 0 -> high = mid - 1
            else -> return mid
        }
    }
    return -1
}