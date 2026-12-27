package app.schoolflow.domain

import app.schoolflow.data.GradeEntity
import app.schoolflow.data.JournalLinkRow
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SubjectEntity
import java.util.Locale

internal data class JournalSubjectGroup(val primaryId: String, val displayName: String, val memberIds: Set<String>)

private val nonAttestedNames = listOf(
    "разговоры о важном", "героический район", "россия мои горизонты", "мои горизонты",
    "внеуроч", "классный час", "профориент", "факультатив", "электив", "кружок", "неаттестуем"
)
private val gradesExcludedNames = listOf(
    "разговоры о важном", "героический район", "россия мои горизонты", "мои горизонты",
    "внеуроч", "классный час", "факультатив", "электив", "кружок", "неаттестуем"
)
private val classPrefix = Regex("""^\d{1,2}(?:\s*[-–]\s*|\s*)[а-яa-z](?:\s+|:\s*)""")
private val spaces = Regex("""\s+""")
private val dashes = Regex("""[-–—]""")
private val technologyNames = setOf("труд", "труды", "трудовое обучение", "технология", "черчение")

private fun normalizeSubject(name: String): String =
    name.trim().lowercase(Locale.ROOT).replace('ё', 'е').replace(dashes, " ").replace(spaces, " ")

internal fun isKnownDiarySubjectName(name: String): Boolean {
    val normalized = normalizeSubject(name)
    return normalized.isNotBlank() && normalized !in setOf(
        "нету", "нет", "нет предмета", "предмет", "без предмета", "не указан", "не указано", "null", "none", "undefined", "n/a", "-", "–", "—"
    ) && !normalized.startsWith("предмет · ")
}

internal fun isNonAttestedName(name: String): Boolean {
    val normalized = normalizeSubject(name)
    return nonAttestedNames.any { it in normalized }
}

/**
 * The official "Разговоры о важном" course is mandatory extracurricular activity (внеурочная деятельность)
 * and is never attested by a numeric mark. A generic curricular category in the server payload does not
 * make it an assessed subject, so it stays filtered even when the payload marks it "regular" (тз 2.1.11 §7).
 */
internal fun isMandatoryNonAttestedName(name: String): Boolean = "разговоры о важном" in normalizeSubject(name)

/**
 * Extracurricular / non-attested courses excluded from Grades, averages, trends, forecasts, stats,
 * and final grades even if МЭШ omits the `extra` activity flag (while keeping schedule slots intact).
 */
internal fun isGradesExcludedNonAttestedName(name: String): Boolean {
    val normalized = normalizeSubject(name)
    return gradesExcludedNames.any { it in normalized }
}

internal fun attestationGroupKey(name: String): String? =
    normalizeSubject(name).replaceFirst(classPrefix, "").takeIf { it in technologyNames }?.let { "technology" }

internal fun isEnglishDisciplineName(name: String): Boolean =
    SubjectCatalog.normalize(normalizeSubject(name).replaceFirst(classPrefix, "")) in
        setOf("английский язык", "иностранный английский язык", "иностранный язык английский")

internal fun journalSubjectIds(
    subjects: List<SubjectEntity>,
    grades: List<GradeEntity>,
    finals: List<PeriodFinalGradeEntity>,
    confirmedRegular: Set<String> = emptySet()
): Set<String> {
    val attested = grades.filter { it.numericValue != null }.mapTo(hashSetOf()) { it.subjectId }
    finals.filter { it.gradeValue != null }.mapTo(attested) { it.subjectId }
    return subjects.filter {
        it.id in attested ||
            (!isGradesExcludedNonAttestedName(it.name) && (it.id in confirmedRegular || !isNonAttestedName(it.name)))
    }.mapTo(hashSetOf()) { it.id }
}

internal fun journalSubjectGroups(
    subjects: List<SubjectEntity>,
    grades: List<GradeEntity>,
    finals: List<PeriodFinalGradeEntity>,
    links: List<JournalLinkRow> = emptyList(),
    accountId: String? = null
): List<JournalSubjectGroup> {
    val individualFinals = finals.filter { it.displayValue != null }.mapTo(hashSetOf()) { it.subjectId }
    val counts = grades.groupingBy { it.subjectId }.eachCount()
    val eligible = subjects.filter { attestationGroupKey(it.name) != null }
    val finalCount = eligible.count { it.id in individualFinals }
    // A standalone drafting final is explicit evidence that drafting is attested separately.
    val candidates = if (finalCount > 1) emptyList() else eligible.filterNot {
        it.id in individualFinals && normalizeSubject(it.name).replaceFirst(classPrefix, "") == "черчение"
    }
    val group = candidates.takeIf { it.size > 1 }?.let { members ->
        val primary = members.sortedWith(
            compareByDescending<SubjectEntity> { it.id in individualFinals }
                .thenByDescending { counts[it.id] ?: 0 }
                .thenBy { normalizeSubject(it.name) }
                .thenBy { it.id }
        ).first()
        JournalSubjectGroup(primary.id, primary.name, members.mapTo(linkedSetOf()) { it.id })
    }
    val linkedIds = links.asSequence().filter { it.accountId == accountId && it.entityType == "subject" }
        .map { it.localEntityId }.toSet()
    val english = subjects.filter { it.id in linkedIds && isEnglishDisciplineName(it.name) }
    val englishFinals = english.filter { subject ->
        finals.any { it.subjectId == subject.id && it.accountId == accountId && it.displayValue != null }
    }
    // A named alias may share the display row only when the same diary supplies a single attesting subject.
    val englishGroup = if (english.size == 2 && englishFinals.size == 1) {
        val primary = englishFinals.single()
        val canonical = english.firstOrNull { normalizeSubject(it.name) == "английский язык" }
        if (canonical != null) JournalSubjectGroup(primary.id, canonical.name, english.mapTo(hashSetOf()) { it.id })
        else null
    } else null
    val groups = listOfNotNull(group, englishGroup)
    val grouped = groups.flatMapTo(hashSetOf()) { it.memberIds }
    return (subjects.filterNot { it.id in grouped }
        .map { JournalSubjectGroup(it.id, it.name, setOf(it.id)) } + groups)
        .sortedBy { normalizeSubject(it.displayName) }
}
