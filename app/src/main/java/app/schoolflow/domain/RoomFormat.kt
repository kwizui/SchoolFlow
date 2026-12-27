package app.schoolflow.domain

/**
 * Unified sanitization and human-friendly formatting for school rooms/locations.
 * Supports numeric rooms ("204"), alphanumeric ("204А", "Б-201", "3-12"),
 * multi-building/campus ("корп. 2, 105"), and named venues ("Спортзал", "Лаборатория физики").
 * Strictly strips technical sentinels ("null", "undefined", "none", "—", etc.).
 */
object RoomFormat {
    const val MAX_ROOM_LENGTH = 64

    private val sentinelValues = setOf(
        "null", "undefined", "none", "nil", "nan", "n/a", "na",
        "нет", "не указан", "не указано", "неизвестно", "без кабинета",
        "-", "—", "–", "?", "...", "—"
    )

    private val leadingRoomPrefixRegex = Regex(
        """(?iu)^(?:кабинет|каб\.?|аудитория|ауд\.?|комната|ком\.?|room|rm\.?|№)\s*(?:№\s*)?"""
    )

    private val namedLocationKeywords = listOf(
        "спорт", "зал", "лаб", "корп", "мастерск", "бассейн", "стадион",
        "библиотек", "дистант", "онлайн", "актов", "кафедр", "лектор",
        "столов", "холл", "музей", "тир", "кванториум", "коворкинг",
        "медиатек", "манеж", "площадк", "кабинет", "аудитор", "здани", "корпус"
    )

    fun sanitizeRoom(raw: String?): String {
        if (raw == null) return ""
        var s = raw
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim(' ', ',', ';', '.', ':', '-', '–', '—')
        if (s.isEmpty()) return ""
        if (s.lowercase() in sentinelValues) return ""

        // Strip redundant "каб." / "кабинет" prefix when followed by an actual identifier or room name
        if (leadingRoomPrefixRegex.containsMatchIn(s)) {
            val stripped = leadingRoomPrefixRegex.replace(s, "").trim(' ', '.', ':', '-')
            if (stripped.isEmpty() || stripped.lowercase() in sentinelValues) return ""
            s = stripped
        }
        // Final check in case stripping revealed a sentinel or empty value
        if (s.isEmpty() || s.lowercase() in sentinelValues) return ""
        return s.take(MAX_ROOM_LENGTH).trim()
    }

    fun isNamedRoom(cleanRoom: String): Boolean {
        if (cleanRoom.isBlank()) return false
        val low = cleanRoom.lowercase()
        if (namedLocationKeywords.any { it in low }) return true
        // Multi-letter word (3+ letters) like "Фойе", "Теплица", "Кабинет" doesn't need "Каб." prefix
        val letterRun = Regex("""[А-Яа-яЁёA-Za-z]{3,}""")
        return letterRun.containsMatchIn(cleanRoom)
    }

    /** Short card display: "Каб. 204А" for room codes, or "Спортзал" / "корп. 2, 105" directly for named rooms. */
    fun formatRoomShort(raw: String?): String {
        val clean = sanitizeRoom(raw)
        if (clean.isEmpty()) return ""
        return if (isNamedRoom(clean)) clean else "Каб. $clean"
    }

    /** Full detail display: "Кабинет 204А" for room codes, or "Спортзал" / "Лаборатория физики" directly. */
    fun formatRoomFull(raw: String?): String {
        val clean = sanitizeRoom(raw)
        if (clean.isEmpty()) return ""
        return if (isNamedRoom(clean)) clean else "Кабинет $clean"
    }

    /** Compact raw identifier without prefix (ideal for tight widget columns). */
    fun formatRoomCompact(raw: String?): String = sanitizeRoom(raw)
}
