package my.noveldokusha.core.utils

/**
 * Lightweight subset-YAML parser returning a `Map<String, Any>` tree (nested maps,
 * lists, strings, booleans, numbers), replacing SnakeYAML for repository indexes,
 * language manifests, and legacy plugin settings migration.
 */
fun parseYamlMap(raw: String): Map<String, Any>? {
    val cleaned = raw.removePrefix("\uFEFF")
    if (cleaned.isBlank()) return null
    val lines = parseYamlLines(cleaned)
    if (lines.isEmpty()) return null
    val parser = YamlParser(lines)
    val root = parser.parseRoot()
    @Suppress("UNCHECKED_CAST")
    return root as? Map<String, Any>
}

private data class YamlLine(
    val indent: Int,
    val content: String,
)

private fun parseYamlLines(text: String): List<YamlLine> {
    val rawLines = text.split('\n')
    val result = ArrayList<YamlLine>(rawLines.size)
    for (rawLine in rawLines) {
        val noCr = rawLine.trimEnd('\r')
        var indent = 0
        while (indent < noCr.length && noCr[indent] == ' ') indent++
        if (indent < noCr.length && noCr[indent] == '\t') {
            // Normalize leading tabs softly to spaces
            val expanded = noCr.replace("\t", "  ")
            indent = expanded.indexOfFirst { it != ' ' }.let { if (it < 0) expanded.length else it }
            result.add(YamlLine(indent, expanded.substring(indent)))
        } else {
            result.add(YamlLine(indent, noCr.substring(indent)))
        }
    }
    return result
}

private class YamlParser(private val lines: List<YamlLine>) {
    private var idx = 0

    fun parseRoot(): Any? {
        skipBlankAndComments(allowDocMarkers = true)
        if (idx >= lines.size) return null
        val first = lines[idx]
        val stripped = stripInlineComment(first.content).trim()
        if (stripped.startsWith("{") || stripped.startsWith("[")) {
            idx++
            return parseFlowValue(stripped)
        }
        if (isSequenceItem(stripped)) {
            return parseBlockSequence(first.indent)
        }
        return parseBlockMap(first.indent)
    }

    private fun skipBlankAndComments(allowDocMarkers: Boolean = false) {
        while (idx < lines.size) {
            val trimmed = lines[idx].content.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") ||
                (allowDocMarkers && (trimmed == "---" || trimmed == "..."))
            ) {
                idx++
            } else {
                break
            }
        }
    }

    private fun peekEffectiveLine(): YamlLine? {
        var i = idx
        while (i < lines.size) {
            val trimmed = lines[i].content.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed == "---" || trimmed == "...") {
                i++
            } else {
                return lines[i]
            }
        }
        return null
    }

    private fun parseBlockMap(expectedIndent: Int): Map<String, Any> {
        val map = LinkedHashMap<String, Any>()
        while (true) {
            skipBlankAndComments(allowDocMarkers = true)
            if (idx >= lines.size) break
            val line = lines[idx]
            if (line.indent < expectedIndent) break
            if (line.indent > expectedIndent) break
            val content = stripInlineComment(line.content).trimEnd()
            if (isSequenceItem(content)) break
            val colonIdx = findKeyValueSeparator(content) ?: break

            val rawKey = content.substring(0, colonIdx).trim()
            val key = parseKey(rawKey)
            val rest = content.substring(colonIdx + 1).trim()
            idx++

            val value: Any? = parseMapEntryValue(rest, expectedIndent)
            if (value != null) {
                map[key] = value
            }
        }
        return map
    }

    private fun parseMapEntryValue(rest: String, keyIndent: Int): Any? {
        if (rest.isNotEmpty()) {
            return when {
                isBlockScalarHeader(rest) -> parseBlockScalar(rest, keyIndent)
                rest.startsWith("{") || rest.startsWith("[") -> parseFlowValue(rest)
                else -> parseScalar(rest)
            }
        }
        val next = peekEffectiveLine() ?: return null
        val nextTrimmed = stripInlineComment(next.content).trimStart()
        return when {
            next.indent > keyIndent && isSequenceItem(nextTrimmed) -> parseBlockSequence(next.indent)
            next.indent == keyIndent && isSequenceItem(nextTrimmed) -> parseBlockSequence(next.indent)
            next.indent > keyIndent -> parseBlockMap(next.indent)
            else -> null
        }
    }

    private fun parseBlockSequence(expectedIndent: Int): List<Any> {
        val list = ArrayList<Any>()
        while (true) {
            skipBlankAndComments(allowDocMarkers = true)
            if (idx >= lines.size) break
            val line = lines[idx]
            if (line.indent != expectedIndent) break
            val content = stripInlineComment(line.content).trimEnd()
            if (!isSequenceItem(content)) break

            val afterDash = if (content.length > 1) content.substring(2).trimStart() else ""
            val itemIndent = line.indent + 2 +
                (if (content.length > 2) content.substring(2).takeWhile { it == ' ' }.length else 0)
            idx++

            val value: Any? = parseSequenceItemValue(afterDash, expectedIndent, itemIndent)
            if (value != null) {
                list.add(value)
            }
        }
        return list
    }

    private fun parseSequenceItemValue(afterDash: String, dashIndent: Int, itemIndent: Int): Any? {
        if (afterDash.isEmpty()) {
            val next = peekEffectiveLine() ?: return null
            if (next.indent <= dashIndent) return null
            val nextTrimmed = stripInlineComment(next.content).trimStart()
            return if (isSequenceItem(nextTrimmed)) {
                parseBlockSequence(next.indent)
            } else {
                parseBlockMap(next.indent)
            }
        }

        if (isBlockScalarHeader(afterDash)) {
            return parseBlockScalar(afterDash, dashIndent)
        }
        if (afterDash.startsWith("{") || afterDash.startsWith("[")) {
            return parseFlowValue(afterDash)
        }

        val colonIdx = findKeyValueSeparator(afterDash)
        if (colonIdx != null) {
            // Inline map entry on sequence item line, e.g.: "- id: foo" followed by indented keys
            val map = LinkedHashMap<String, Any>()
            val firstKey = parseKey(afterDash.substring(0, colonIdx).trim())
            val firstRest = afterDash.substring(colonIdx + 1).trim()
            val firstVal = parseMapEntryValue(firstRest, itemIndent)
            if (firstVal != null) map[firstKey] = firstVal

            val next = peekEffectiveLine()
            if (next != null && next.indent >= itemIndent && !isSequenceItem(next.content.trimStart())) {
                map.putAll(parseBlockMap(next.indent))
            }
            return map
        }

        return parseScalar(afterDash)
    }

    private fun parseBlockScalar(header: String, parentIndent: Int): String {
        val folded = header.startsWith(">")
        val chompStrip = header.contains("-")
        val chompKeep = header.contains("+")

        val collected = ArrayList<Pair<Int, String>>()
        var contentIndent = -1

        while (idx < lines.size) {
            val line = lines[idx]
            if (line.content.isBlank()) {
                collected.add(0 to "")
                idx++
                continue
            }
            if (contentIndent < 0) {
                if (line.indent <= parentIndent) break
                contentIndent = line.indent
            }
            if (line.indent < contentIndent) break
            val extraSpaces = " ".repeat(line.indent - contentIndent)
            collected.add(line.indent to (extraSpaces + line.content))
            idx++
        }

        while (collected.isNotEmpty() && collected.last().second.isEmpty() && !chompKeep) {
            collected.removeAt(collected.lastIndex)
        }

        if (collected.isEmpty()) return ""
        val joined = if (!folded) {
            collected.joinToString("\n") { it.second }
        } else {
            val sb = StringBuilder()
            for (i in collected.indices) {
                val cur = collected[i].second
                if (i > 0) {
                    val prev = collected[i - 1].second
                    sb.append(if (cur.isEmpty() || prev.isEmpty()) '\n' else ' ')
                }
                sb.append(cur)
            }
            sb.toString()
        }
        return if (chompStrip || joined.isEmpty()) joined else "$joined\n"
    }
}

private fun isSequenceItem(trimmedStart: String): Boolean =
    trimmedStart == "-" || trimmedStart.startsWith("- ")

private fun isBlockScalarHeader(s: String): Boolean {
    if (s.isEmpty() || (s[0] != '|' && s[0] != '>')) return false
    return s.length == 1 || s.drop(1).all { it == '-' || it == '+' || it.isDigit() }
}

private fun stripInlineComment(line: String): String {
    var quote: Char? = null
    var escaped = false
    for (i in line.indices) {
        val ch = line[i]
        if (quote != null) {
            if (quote == '"' && escaped) {
                escaped = false
            } else if (quote == '"' && ch == '\\') {
                escaped = true
            } else if (quote == '\'' && ch == '\'' && i + 1 < line.length && line[i + 1] == '\'') {
                // Skip escaped single quote ''
            } else if (ch == quote && !(quote == '\'' && i > 0 && line[i - 1] == '\'')) {
                quote = null
            }
        } else {
            if (ch == '"' || ch == '\'') {
                quote = ch
            } else if (ch == '#' && (i == 0 || line[i - 1].isWhitespace())) {
                return line.substring(0, i)
            }
        }
    }
    return line
}

private fun findKeyValueSeparator(text: String): Int? {
    var quote: Char? = null
    var escaped = false
    for (i in text.indices) {
        val ch = text[i]
        if (quote != null) {
            if (quote == '"' && escaped) {
                escaped = false
            } else if (quote == '"' && ch == '\\') {
                escaped = true
            } else if (ch == quote) {
                quote = null
            }
        } else {
            if (ch == '"' || ch == '\'') {
                quote = ch
            } else if (ch == ':' && (i + 1 == text.length || text[i + 1].isWhitespace())) {
                return i
            }
        }
    }
    return null
}

private fun parseKey(raw: String): String =
    parseQuotedOrNull(raw) ?: raw

private fun parseFlowValue(raw: String): Any? {
    val trimmed = raw.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        val map = LinkedHashMap<String, Any>()
        if (inner.isEmpty()) return map
        for (part in splitFlowElements(inner)) {
            val colon = findKeyValueSeparator(part) ?: continue
            val k = parseKey(part.substring(0, colon).trim())
            val v = parseFlowValue(part.substring(colon + 1))
            if (v != null) map[k] = v
        }
        return map
    }
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        val list = ArrayList<Any>()
        if (inner.isEmpty()) return list
        for (part in splitFlowElements(inner)) {
            val v = parseFlowValue(part)
            if (v != null) list.add(v)
        }
        return list
    }
    return parseScalar(trimmed)
}

private fun splitFlowElements(inner: String): List<String> {
    val parts = ArrayList<String>()
    var quote: Char? = null
    var escaped = false
    var depth = 0
    var start = 0
    for (i in inner.indices) {
        val ch = inner[i]
        if (quote != null) {
            if (quote == '"' && escaped) escaped = false
            else if (quote == '"' && ch == '\\') escaped = true
            else if (ch == quote) quote = null
        } else {
            when (ch) {
                '"', '\'' -> quote = ch
                '{', '[' -> depth++
                '}', ']' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    parts.add(inner.substring(start, i))
                    start = i + 1
                }
            }
        }
    }
    if (start <= inner.length) {
        parts.add(inner.substring(start))
    }
    return parts
}

private fun parseScalar(raw: String): Any? {
    val s = raw.trim()
    parseQuotedOrNull(s)?.let { return it }
    return when (s) {
        "", "~", "null", "Null", "NULL" -> null
        "true", "True", "TRUE" -> true
        "false", "False", "FALSE" -> false
        else -> s.toIntOrNull()
            ?: s.toLongOrNull()
            ?: (if (s.contains('.') || s.contains('e', ignoreCase = true)) s.toDoubleOrNull() else null)
            ?: s
    }
}

private fun parseQuotedOrNull(s: String): String? {
    if (s.length < 2) return null
    if (s.first() == '"' && s.last() == '"') {
        val inner = s.substring(1, s.length - 1)
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                when (next) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'u' -> {
                        val hex = if (i + 5 < inner.length) inner.substring(i + 2, i + 6).toIntOrNull(16) else null
                        if (hex != null) {
                            sb.append(hex.toChar())
                            i += 6
                        } else {
                            sb.append(ch); i++
                        }
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
    if (s.first() == '\'' && s.last() == '\'') {
        return s.substring(1, s.length - 1).replace("''", "'")
    }
    return null
}
