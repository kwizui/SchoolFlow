package app.schoolflow.rating

/**
 * Pure ranking projection & tie-grouping engine.
 *
 * Adapted from MESH Expressive (`RatingScreen.kt` — `groupAndStackClassRanks` & `buildDisplayRanks`)
 * under the MIT License (Copyright (c) 2026 ametistik1337).
 */
object ClassRatingGrouper {

    fun pluralizeStudents(count: Int): String {
        val mod100 = count % 100
        val mod10 = count % 10
        return when {
            mod100 in 11..14 -> "учеников"
            mod10 == 1 -> "ученик"
            mod10 in 2..4 -> "ученика"
            else -> "учеников"
        }
    }

    /**
     * Projects raw class rank members for the selected [periodMode] into display rows:
     * - Handles tied average marks / equal `rankPlace` accurately without misattributing identities.
     * - Keeps every classmate whom МЭШ anonymizes strictly anonymous via grouped rank rows
     *   (e.g., "Вы и ещё 2", "3 ученика · Разделили место").
     * - Computes proportional bar widths using the same bounded formula as MESH Expressive.
     */
    fun buildDisplayRows(
        members: List<ClassRatingMember>,
        periodMode: RatingPeriodMode,
        fallbackMyRank: Int = 0,
        myDisplayName: String = "",
        myAvatarUrl: String = ""
    ): Pair<List<ClassRatingRow>, Boolean> {
        if (members.isEmpty()) return emptyList<ClassRatingRow>() to true

        val projected = members.map { m ->
            if (periodMode == RatingPeriodMode.MONTH) {
                m.copy(
                    rankPlace = m.rankPlace30,
                    averageMark = m.averageMark30,
                    trend = m.trend30
                )
            } else {
                m
            }
        }.filter { it.rankPlace > 0 || it.averageMark > 0.0 || it.isCurrentUser }

        if (projected.isEmpty()) return emptyList<ClassRatingRow>() to true

        val hasLegitOtherNames = projected.any { !it.isCurrentUser && isRealDisplayName(it.displayName) }
        val validMarks = projected.map { it.averageMark }.filter { it > 0.0 }
        val maxMark = validMarks.maxOrNull() ?: 5.0
        val minMark = validMarks.minOrNull() ?: 2.0

        fun widthFor(avg: Double): Float =
            if (avg > 0.0 && maxMark >= minMark) {
                (((avg - minMark) + 2.5) / ((maxMark - minMark) + 2.5)).toFloat().coerceIn(0.30f, 1f)
            } else {
                0.30f
            }

        if (!hasLegitOtherNames) {
            return groupAndStackAnonymousRanks(
                projected = projected,
                fallbackMyRank = fallbackMyRank,
                myDisplayName = myDisplayName,
                myAvatarUrl = myAvatarUrl,
                widthFor = ::widthFor
            ) to true
        }

        val sorted = projected.sortedWith(
            compareBy<ClassRatingMember> { if (it.rankPlace > 0) it.rankPlace else Int.MAX_VALUE }
                .thenByDescending { it.averageMark }
                .thenByDescending { it.isCurrentUser }
                .thenBy { it.displayName.lowercase() }
        )
        val hasExplicitMe = sorted.any { it.isCurrentUser }
        var assignedFallback = false
        val rows = sorted.mapIndexed { idx, item ->
            val isMe = if (item.isCurrentUser) true
            else if (!hasExplicitMe && !assignedFallback && fallbackMyRank > 0 && item.rankPlace == fallbackMyRank) {
                assignedFallback = true
                true
            } else false

            val name = if (isMe) {
                val base = item.displayName.takeIf(::isRealDisplayName)
                    ?: myDisplayName.takeIf(::isRealDisplayName)
                    ?: "Вы"
                if (base.equals("Вы", true) || base.contains("(Вы)", true)) base else "$base (Вы)"
            } else {
                item.displayName.takeIf(::isRealDisplayName) ?: "Одноклассник"
            }

            ClassRatingRow(
                key = if (isMe) "me-${item.anonymousSlotId}" else "${item.anonymousSlotId}-$idx",
                rankPlace = item.rankPlace.coerceAtLeast(0),
                averageMark = item.averageMark,
                studentCount = 1,
                containsMe = isMe,
                trend = item.trend,
                barFraction = widthFor(item.averageMark),
                title = name,
                subtitle = if (isMe) trendLabel(item.trend) else null,
                avatarUrl = if (isMe) item.avatarUrl.ifBlank { myAvatarUrl } else item.avatarUrl,
                isNamed = isRealDisplayName(name)
            )
        }
        return rows to false
    }

    private fun groupAndStackAnonymousRanks(
        projected: List<ClassRatingMember>,
        fallbackMyRank: Int,
        myDisplayName: String,
        myAvatarUrl: String,
        widthFor: (Double) -> Float
    ): List<ClassRatingRow> {
        val hasExplicitMe = projected.any { it.isCurrentUser }
        val grouped = linkedMapOf<Int, MutableList<ClassRatingMember>>()
        projected.forEach { member ->
            val key = if (member.rankPlace > 0) member.rankPlace else Int.MAX_VALUE
            grouped.getOrPut(key) { mutableListOf() }.add(member)
        }

        return grouped.entries.map { (placeKey, group) ->
            val me = group.firstOrNull { it.isCurrentUser }
            val containsMe = me != null || (!hasExplicitMe && fallbackMyRank > 0 && placeKey == fallbackMyRank)
            val avg = me?.averageMark?.takeIf { it > 0.0 }
                ?: group.maxOfOrNull { it.averageMark } ?: 0.0
            val count = group.size
            val place = if (placeKey == Int.MAX_VALUE) 0 else placeKey
            val myBaseName = myDisplayName.takeIf(::isRealDisplayName)
            val title = when {
                containsMe && count > 1 ->
                    if (myBaseName != null) "$myBaseName и ещё ${count - 1}" else "Вы и ещё ${count - 1}"
                containsMe -> myBaseName?.let { "$it (Вы)" } ?: "Вы"
                else -> "$count ${pluralizeStudents(count)}"
            }
            val trend = me?.trend ?: RankTrend.STABLE
            val subtitle = when {
                containsMe && count > 1 -> "Разделили место · ${trendLabel(trend)}"
                containsMe -> trendLabel(trend)
                count > 1 -> "Разделили место"
                else -> null
            }
            ClassRatingRow(
                key = "place-$placeKey",
                rankPlace = place,
                averageMark = avg,
                studentCount = count,
                containsMe = containsMe,
                trend = trend,
                barFraction = widthFor(avg),
                title = title,
                subtitle = subtitle,
                avatarUrl = if (containsMe) me?.avatarUrl.orEmpty().ifBlank { myAvatarUrl } else "",
                isNamed = containsMe && myBaseName != null
            )
        }.sortedWith(
            compareBy<ClassRatingRow> { if (it.rankPlace > 0) it.rankPlace else Int.MAX_VALUE }
                .thenByDescending { it.averageMark }
        )
    }

    internal fun trendLabel(trend: RankTrend): String = when (trend) {
        RankTrend.UP -> "Позиция выросла"
        RankTrend.DOWN -> "Позиция снизилась"
        RankTrend.STABLE -> "Без изменений"
    }

    private fun isRealDisplayName(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return false
        if (trimmed.equals("Одноклассник", true) || trimmed.equals("Ученик", true)) return false
        if (Regex("""^Ученик\s+\d+$""", RegexOption.IGNORE_CASE).matches(trimmed)) return false
        return true
    }

    /** Computes standard competition ranking (`1, 2, 2, 4`) for opted-in entries if server rankPlace is 0. */
    fun sortOptInEntries(entries: List<OptInRatingEntry>): List<OptInRatingEntry> {
        if (entries.isEmpty()) return emptyList()
        val sorted = entries.sortedWith(
            compareBy<OptInRatingEntry> { if (it.rankPlace > 0) it.rankPlace else Int.MAX_VALUE }
                .thenByDescending { it.averageMark }
                .thenBy { it.displayName.lowercase() }
        )
        var currentRank = 0
        var lastAvg = Double.NaN
        return sorted.mapIndexed { idx, entry ->
            if (entry.rankPlace > 0) {
                entry
            } else {
                if (lastAvg.isNaN() || kotlin.math.abs(entry.averageMark - lastAvg) > 1e-4) {
                    currentRank = idx + 1
                    lastAvg = entry.averageMark
                }
                entry.copy(rankPlace = currentRank)
            }
        }
    }
}
