package my.noveldokusha.features.reader.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.models.RegexRule
import my.noveldokusha.core.utils.STRIP_HTML_TAGS
import my.noveldokusha.features.reader.domain.ImgEntry
import my.noveldokusha.features.reader.domain.ReaderItem
import timber.log.Timber

private val IMG_TAG_REGEX = Regex("<img\\b", RegexOption.IGNORE_CASE)
private val IMG_ATTR_REGEX = Regex("""([a-zA-Z_:][-a-zA-Z0-9_.:]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""")
private val HTML_ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]*);")
private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")
private val compiledRegexCache = boundedLruMap<String, Regex>(64)

internal suspend fun textToItemsConverter(
    chapterUrl: String,
    chapterIndex: Int,
    chapterItemPositionDisplacement: Int,
    text: String,
    userRegexRules: List<RegexRule> = emptyList(),
    sentenceSplittingEnabled: Boolean = false
): List<ReaderItem> = withContext(Dispatchers.Default) {

    Timber.d("convert[%d] start: text.length=%d, displacement=%d", chapterIndex, text.length, chapterItemPositionDisplacement)

    val items = mutableListOf<ReaderItem>()
    var itemPosition = chapterItemPositionDisplacement
    var cursor = 0
    var imgMatchCount = 0

    while (cursor < text.length) {
        val match = IMG_TAG_REGEX.find(text, cursor) ?: break
        imgMatchCount++

        val tagStart = match.range.first
        if (tagStart > cursor && hasNonWhitespace(text, cursor, tagStart)) {
            val chunk = text.substring(cursor, tagStart)
            val bodyItems = buildBodyItems(
                text = chunk,
                chapterUrl = chapterUrl,
                chapterIndex = chapterIndex,
                startPosition = itemPosition,
                userRegexRules = userRegexRules,
                sentenceSplittingEnabled = sentenceSplittingEnabled
            )
            items.addAll(bodyItems)
            itemPosition += bodyItems.size
        }

        val endIdx = text.indexOf('>', tagStart)
        if (endIdx >= 0) {
            val imgTag = extractImgTag(text, tagStart, endIdx)
            if (imgTag != null) {
                val (src, yrel) = imgTag
                items.add(ReaderItem.Image(
                    chapterUrl = chapterUrl,
                    chapterIndex = chapterIndex,
                    chapterItemPosition = itemPosition++,
                    location = ReaderItem.Location.MIDDLE,
                    text = "<img src=\"$src\" yrel=\"${"%.2f".format(yrel)}\">",
                    image = ImgEntry(path = src, yrel = yrel)
                ))
            }
            cursor = endIdx + 1
        } else {
            cursor = text.length
        }
    }

    Timber.d("convert[%d] after loop: remainingLen=%d, items.size=%d, imgMatchCount=%d",
        chapterIndex, (text.length - cursor).coerceAtLeast(0), items.size, imgMatchCount)

    if (cursor < text.length && hasNonWhitespace(text, cursor, text.length)) {
        val tail = if (cursor == 0) text else text.substring(cursor)
        val bodyItems = buildBodyItems(
            text = tail,
            chapterUrl = chapterUrl,
            chapterIndex = chapterIndex,
            startPosition = itemPosition,
            userRegexRules = userRegexRules,
            sentenceSplittingEnabled = sentenceSplittingEnabled
        )
        items.addAll(bodyItems)
    }

    // Assign locations
    if (items.isNotEmpty()) {
        items[0] = items[0].let {
            when (it) {
                is ReaderItem.Body -> it.copy(location = ReaderItem.Location.FIRST)
                is ReaderItem.Image -> it.copy(location = ReaderItem.Location.FIRST)
                else -> it
            }
        }
        val lastIdx = items.lastIndex
        items[lastIdx] = items[lastIdx].let {
            when (it) {
                is ReaderItem.Body -> it.copy(location = ReaderItem.Location.LAST)
                is ReaderItem.Image -> it.copy(location = ReaderItem.Location.LAST)
                else -> it
            }
        }
        Timber.d("convert[%d] locations: items.size=%d", chapterIndex, items.size)
    } else {
        Timber.d("convert[%d] locations: items IS EMPTY", chapterIndex)
    }

    items
}

private fun hasNonWhitespace(s: CharSequence, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (!s[i].isWhitespace()) return true
    }
    return false
}

private fun extractImgTag(text: String, tagStart: Int, tagEnd: Int): Pair<String, Float>? {
    var src: String? = null
    var dataSrc: String? = null
    var yrelRaw: String? = null
    val tag = text.substring(tagStart, tagEnd + 1)
    for (match in IMG_ATTR_REGEX.findAll(tag)) {
        val name = match.groupValues[1]
        val value = match.groupValues[2].ifEmpty { match.groupValues[3].ifEmpty { match.groupValues[4] } }
        when {
            name.equals("src", ignoreCase = true) -> src = value
            name.equals("data-src", ignoreCase = true) -> dataSrc = value
            name.equals("yrel", ignoreCase = true) -> yrelRaw = value
        }
    }
    val rawSrc = (src?.takeIf { it.isNotBlank() } ?: dataSrc?.takeIf { it.isNotBlank() }) ?: return null
    val resolvedSrc = if (rawSrc.contains('&')) unescapeHtmlEntities(rawSrc) else rawSrc
    val yrel = yrelRaw?.toFloatOrNull()?.takeIf { it >= 0.01f } ?: 1.45f
    return Pair(resolvedSrc, yrel)
}

private fun unescapeHtmlEntities(input: String): String =
    HTML_ENTITY_REGEX.replace(input) { match ->
        val token = match.groupValues[1]
        when {
            token.startsWith("#x", ignoreCase = true) -> {
                val code = token.substring(2).toIntOrNull(16)
                codePointToString(code) ?: match.value
            }
            token.startsWith("#") -> {
                val code = token.substring(1).toIntOrNull(10)
                codePointToString(code) ?: match.value
            }
            token == "amp" -> "&"
            token == "lt" -> "<"
            token == "gt" -> ">"
            token == "quot" -> "\""
            token == "apos" -> "'"
            token == "nbsp" -> "\u00A0"
            else -> match.value
        }
    }

private fun codePointToString(code: Int?): String? {
    if (code == null || code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) return null
    return String(Character.toChars(code))
}

private fun normalizeBodyText(raw: String): String {
    val stripped = if (raw.indexOf('<') >= 0) raw.replace(STRIP_HTML_TAGS, "") else raw
    // Быстрая проверка: если нет <, >, \r\n, NBSP или двойных пробелов — возвращаем без аллокаций.
    var needsNormalization = false
    var prevWasSpace = false
    var i = 0
    while (i < stripped.length) {
        val c = stripped[i]
        if (c == '<' || c == '>' || c == '\u00A0' || (c == '\r' && i + 1 < stripped.length && stripped[i + 1] == '\n')) {
            needsNormalization = true
            break
        }
        if (c == ' ') {
            if (prevWasSpace) {
                needsNormalization = true
                break
            }
            prevWasSpace = true
        } else {
            prevWasSpace = false
        }
        i++
    }
    if (!needsNormalization) return stripped

    val sb = StringBuilder(stripped.length)
    var idx = 0
    val len = stripped.length
    while (idx < len) {
        val c = stripped[idx]
        when {
            c == '<' -> sb.append('⟨')
            c == '>' -> sb.append('⟩')
            c == '\r' && idx + 1 < len && stripped[idx + 1] == '\n' -> {
                sb.append('\n')
                idx++
            }
            c == ' ' || c == '\u00A0' -> {
                sb.append(' ')
                while (idx + 1 < len && (stripped[idx + 1] == ' ' || stripped[idx + 1] == '\u00A0')) {
                    idx++
                }
            }
            else -> sb.append(c)
        }
        idx++
    }
    return sb.toString()
}

private fun buildBodyItems(
    text: String,
    chapterUrl: String,
    chapterIndex: Int,
    startPosition: Int,
    userRegexRules: List<RegexRule>,
    sentenceSplittingEnabled: Boolean = false
): List<ReaderItem.Body> {
    val cleanText = normalizeBodyText(text)
    val processedText = if (userRegexRules.isEmpty()) cleanText else applyUserRegexRules(cleanText, userRegexRules)
    val blocks = processTextIntoLogicalBlocks(processedText, splitLongParagraphs = !sentenceSplittingEnabled)
    val paragraphs = if (sentenceSplittingEnabled) blocks.flatMap { SentenceSplitter.splitParagraph(it) } else blocks

    val bodies = ArrayList<ReaderItem.Body>(paragraphs.size)
    var pos = startPosition
    for (para in paragraphs) {
        val trimmed = para.trim()
        if (trimmed.isEmpty()) continue
        bodies.add(
            ReaderItem.Body(
                chapterUrl = chapterUrl,
                chapterIndex = chapterIndex,
                chapterItemPosition = pos++,
                text = trimmed,
                location = ReaderItem.Location.MIDDLE
            )
        )
    }
    return bodies
}

internal fun processTextIntoLogicalBlocks(text: String, splitLongParagraphs: Boolean = true): List<String> {
    val result = mutableListOf<String>()

    var splitResult = text.split(PARAGRAPH_BREAK).filter { it.isNotBlank() }

    if (splitResult.size <= 1 && text.contains("\n")) {
        splitResult = text.split("\n").filter { it.isNotBlank() }
    }

    for (paragraph in splitResult) {
        val trimmedParagraph = paragraph.trim()
        if (trimmedParagraph.isEmpty()) continue

        val firstNonSpace = paragraph.indexOfFirst { !it.isWhitespace() }
        val indentation = if (firstNonSpace > 0) paragraph.substring(0, firstNonSpace) else ""

        val subBlocks = if (splitLongParagraphs) splitParagraphRespectingLogicalBlocks(trimmedParagraph) else listOf(trimmedParagraph)

        if (subBlocks.isNotEmpty()) {
            result.add(indentation + subBlocks[0])
            if (subBlocks.size > 1) {
                result.addAll(subBlocks.subList(1, subBlocks.size))
            }
        }
    }
    return result
}

internal fun splitParagraphRespectingLogicalBlocks(paragraph: String): List<String> {
    if (paragraph.length <= 800) {
        return listOf(paragraph)
    }

    val result = mutableListOf<String>()
    var currentChunk = StringBuilder()

    var bracketDepth = 0
    var quoteState = false
    var safeSplitIndexInChunk = -1

    // ponytail: removed < > from brackets — HTML tags already stripped, <literal content> isn't bracket pairs
    val openingBrackets = setOf('[', '(', '{')
    val closingBrackets = setOf(']', ')', '}')
    val quotes = setOf('"', '«', '»', '“', '”', '„', '‘', '’')

    for (char in paragraph) {
        currentChunk.append(char)

        when (char) {
            in openingBrackets -> bracketDepth++
            in closingBrackets -> bracketDepth--
            in quotes -> quoteState = !quoteState
        }

        val isSafeZone = bracketDepth <= 0 && !quoteState

        if (isSafeZone) {
            if (char == '.' || char == '!' || char == '?' || char == ';' || char == ':') {
                safeSplitIndexInChunk = currentChunk.length
            }
            else if (char == ' ' && currentChunk.length >= 400) {
                safeSplitIndexInChunk = currentChunk.length
            }
        }

        if ((currentChunk.length >= 800 && safeSplitIndexInChunk != -1) || currentChunk.length >= 2000) {
            val splitAt = if (safeSplitIndexInChunk != -1) {
                safeSplitIndexInChunk.coerceAtMost(currentChunk.length)
            } else {
                val lastSpace = currentChunk.lastIndexOf(' ')
                if (lastSpace != -1) (lastSpace + 1).coerceAtMost(currentChunk.length) else currentChunk.length
            }

            val chunkToTake = if (splitAt > 0 && splitAt <= currentChunk.length) {
                currentChunk.substring(0, splitAt).trim()
            } else {
                currentChunk.toString().trim()
            }
            if (chunkToTake.isNotEmpty()) {
                result.add(chunkToTake)
            }

            val remaining = if (splitAt > 0 && splitAt < currentChunk.length) {
                currentChunk.substring(splitAt).trimStart()
            } else if (splitAt >= currentChunk.length) {
                ""
            } else {
                currentChunk.toString().trimStart()
            }

            currentChunk = StringBuilder(remaining)
            bracketDepth = countUnbalancedBrackets(remaining, openingBrackets, closingBrackets)
            quoteState = countQuotes(remaining, quotes) % 2 != 0
            safeSplitIndexInChunk = -1
        }
    }

    if (currentChunk.isNotBlank()) {
        result.add(currentChunk.toString().trim())
    }

    return if (result.isEmpty()) listOf(paragraph) else result
}

private fun countUnbalancedBrackets(str: String, open: Set<Char>, close: Set<Char>): Int {
    var depth = 0
    for (char in str) {
        if (char in open) depth++
        else if (char in close) depth--
    }
    return depth.coerceAtLeast(0)
}

private fun countQuotes(str: String, quotes: Set<Char>): Int = str.count { it in quotes }

internal fun applyUserRegexRules(text: String, rules: List<RegexRule>): String {
    var result = text
    for (rule in rules) {
        if (!rule.isEnabled) continue
        try {
            val pattern = rule.effectivePattern
            val regex = synchronized(compiledRegexCache) {
                compiledRegexCache.getOrPut(pattern) { Regex(pattern) }
            }
            result = result.replace(regex, rule.replacement)
        } catch (e: Exception) {
            println("Failed to apply user regex rule: ${e.message}, pattern: ${rule.effectivePattern}")
        }
    }
    return result
}
