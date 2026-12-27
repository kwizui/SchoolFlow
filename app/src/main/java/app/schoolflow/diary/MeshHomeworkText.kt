package app.schoolflow.diary

private val markup = Regex("<(?:/?[A-Za-z][^>]*|!--.*?--)>", RegexOption.DOT_MATCHES_ALL)
private val token = Regex("<(?:/?[A-Za-z][^>]*|!--.*?--)>|[^<]+|<", RegexOption.DOT_MATCHES_ALL)
private val entity = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
private val listStart = Regex("""\bstart\s*=\s*['"]?(-?\d+)""", RegexOption.IGNORE_CASE)
private val namedEntities = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "ensp" to " ", "emsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…",
    "laquo" to "«", "raquo" to "»", "times" to "×", "divide" to "÷", "minus" to "−",
    "deg" to "°", "copy" to "©", "sup2" to "²", "sup3" to "³"
)

private fun decodeEntities(value: String): String = entity.replace(value) { match ->
    val name = match.groupValues[1]
    val point = when {
        name.startsWith("#x", true) -> name.drop(2).toIntOrNull(16)
        name.startsWith("#") -> name.drop(1).toIntOrNull()
        else -> null
    }
    when {
        point != null && Character.isValidCodePoint(point) && point !in 0xD800..0xDFFF -> String(Character.toChars(point))
        else -> namedEntities[name] ?: match.value
    }
}

internal fun meshHomeworkPlainText(raw: String): String {
    val value = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (!markup.containsMatchIn(value)) return decodeEntities(value)
    val out = StringBuilder()
    val lists = mutableListOf<Int?>()
    var ignoredTag: String? = null
    var preformatted = false
    fun newline(count: Int) {
        while (out.endsWith(' ')) out.setLength(out.length - 1)
        if (out.isNotEmpty()) {
            val trailing = out.takeLast(count).count { it == '\n' }
            repeat(count - trailing) { out.append('\n') }
        }
    }
    token.findAll(value).forEach { match ->
        val text = match.value
        if (!text.startsWith('<') || text == "<") {
            if (ignoredTag == null) {
                val decoded = decodeEntities(text)
                if (preformatted) out.append(decoded)
                else {
                    val compact = decoded.replace(Regex("[\\t\\n ]+"), " ")
                    out.append(if (out.isEmpty() || out.endsWith('\n') || out.endsWith(' ')) compact.trimStart() else compact)
                }
            }
            return@forEach
        }
        val close = text.startsWith("</")
        val tag = text.trimStart('<', '/').takeWhile { it.isLetterOrDigit() }.lowercase()
        if (ignoredTag != null) {
            if (close && tag == ignoredTag) ignoredTag = null
            return@forEach
        }
        when (tag) {
            "script", "style" -> if (!close) ignoredTag = tag
            "br" -> out.append('\n')
            "p", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6" -> newline(2)
            "div", "tr", "hr" -> newline(1)
            "td", "th" -> if (close) out.append(' ')
            "pre" -> { newline(1); preformatted = !close }
            "ol", "ul" -> {
                newline(1)
                if (close) {
                    if (lists.isNotEmpty()) lists.removeAt(lists.lastIndex)
                } else lists += if (tag == "ol") listStart.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 1 else null
            }
            "li" -> {
                newline(1)
                if (!close) {
                    repeat((lists.size - 1).coerceIn(0, 8)) { out.append("  ") }
                    val ordinal = lists.lastOrNull()
                    if (ordinal == null) out.append("• ") else {
                        out.append(ordinal).append(". ")
                        lists[lists.lastIndex] = ordinal + 1
                    }
                }
            }
        }
    }
    return out.toString().trim()
}
