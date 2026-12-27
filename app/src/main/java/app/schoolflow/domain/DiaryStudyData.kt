package app.schoolflow.domain

import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

internal val meshScheduleZone: ZoneId = ZoneId.of("Europe/Moscow")

internal fun diaryActivityKind(vararg values: String): String? {
    val normalized = values.map { it.trim().uppercase(Locale.ROOT).replace('-', '_').replace(' ', '_') }
        .filter { it.isNotEmpty() && it != "NULL" }
    return when {
        normalized.any { it in setOf("EC", "AE", "EXTRACURRICULAR", "EXTRACURRICULAR_ACTIVITY", "EXTRACURRICULAR_ACTIVITIES",
            "ADDITIONAL_EDUCATION", "OFF_COURSE", "OUT_OF_COURSE", "ВНЕУРОЧНАЯ_ДЕЯТЕЛЬНОСТЬ", "ВНЕУРОЧНЫЕ_ЗАНЯТИЯ",
            "ДОПОЛНИТЕЛЬНОЕ_ОБРАЗОВАНИЕ", "ДОПОЛНИТЕЛЬНЫЕ_ЗАНЯТИЯ") } -> "extra"
        normalized.any { it in setOf("OO", "CURRICULAR", "GENERAL_EDUCATION") } -> "regular"
        else -> null
    }
}

internal fun SchoolData.scheduleTime(now: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime =
    if (meshScheduleClock) now.withZoneSameInstant(meshScheduleZone) else now

internal enum class LessonTiming { FINISHED, CURRENT, UPCOMING }

internal fun TimedLesson.timingOn(date: LocalDate, now: ZonedDateTime): LessonTiming = when {
    date < now.toLocalDate() -> LessonTiming.FINISHED
    date > now.toLocalDate() -> LessonTiming.UPCOMING
    now >= endAt(now) -> LessonTiming.FINISHED
    now >= startAt(now) -> LessonTiming.CURRENT
    else -> LessonTiming.UPCOMING
}

/**
 * Grade presence is the attestation evidence of a subject: a genuinely curricular subject keeps its
 * schedule slot even when its name matches an extracurricular pattern (тз 2.1.11 §7).
 */
private fun SchoolData.attestedSubjectIds(): Set<String> = buildSet {
    grades.forEach { grade ->
        if (grade.numericValue != null || !grade.textValue.isNullOrBlank()) add(grade.subjectId)
    }
}

private fun SchoolData.isHiddenLesson(lesson: LessonEntity, attested: Set<String>): Boolean = when (lesson.diaryActivityKind) {
    "extra" -> true
    // The official "Разговоры о важном" course is extracurricular by regulation; a generic curricular
    // category in the server payload must not override that while the subject shows no attestation.
    "regular" -> lesson.subjectId !in attested && subject(lesson.subjectId)?.name?.let(::isMandatoryNonAttestedName) == true
    else -> lesson.subjectId in managedSubjectIds &&
        subject(lesson.subjectId)?.name?.let(::isNonAttestedName) == true
}

internal fun SchoolData.presentationData(widgetAttestations: Set<String> = emptySet()): SchoolData {
    val attested = attestedSubjectIds() + widgetAttestations
    val hiddenLessons = lessons.filter { isHiddenLesson(it, attested) }
    val hiddenLessonIds = hiddenLessons.mapTo(hashSetOf()) { it.id }
    val visibleLessonSubjects = lessons.asSequence().filterNot { it.id in hiddenLessonIds }.map { it.subjectId }.toSet()
    val explicitlyRegular = grades.filter { it.diaryActivityKind == "regular" }.map { it.subjectId } +
        homework.filter { it.diaryActivityKind == "regular" }.map { it.subjectId }
    val explicitlyExtra = grades.filter { it.diaryActivityKind == "extra" }.map { it.subjectId } +
        homework.filter { it.diaryActivityKind == "extra" }.map { it.subjectId }
    val mandatoryExtraSubjects = subjects.filter {
        it.id !in attested && isMandatoryNonAttestedName(it.name)
    }.map { it.id }.toSet()
    val nonExtraGradedSubjects = grades.asSequence()
        .filter { it.diaryActivityKind != "extra" && it.lessonId !in hiddenLessonIds && (it.numericValue != null || !it.textValue.isNullOrBlank()) }
        .map { it.subjectId }
        .toSet()
    val hiddenSubjects = (hiddenLessons.map { it.subjectId } + explicitlyExtra + subjects.filter {
        it.id in managedSubjectIds && isNonAttestedName(it.name)
    }.map { it.id }).toSet() - visibleLessonSubjects - explicitlyRegular.toSet() - nonExtraGradedSubjects.filterNot { id ->
        subject(id)?.name?.let(::isGradesExcludedNonAttestedName) == true
    }.toSet() + mandatoryExtraSubjects
    val sanitized = if (hiddenLessonIds.isEmpty()) lessons else lessons.groupBy { it.overrideId to it.weekday }.values.flatMap { group ->
        val ordered = group.sortedBy { it.position }
        if (ordered.none { it.id in hiddenLessonIds }) group else {
            var position = 0
            ordered.mapIndexedNotNull { index, lesson ->
                if (lesson.id in hiddenLessonIds) return@mapIndexedNotNull null
                val nextWasHidden = ordered.getOrNull(index + 1)?.id in hiddenLessonIds
                lesson.copy(
                    position = ++position,
                    breakStartMinute = lesson.breakStartMinute.takeUnless { nextWasHidden },
                    breakEndMinute = lesson.breakEndMinute.takeUnless { nextWasHidden }
                )
            }
        }
    }
    return copy(
        lessons = sanitized,
        grades = grades.filterNot { it.diaryActivityKind == "extra" || it.subjectId in hiddenSubjects || it.lessonId in hiddenLessonIds },
        homework = homework.filterNot { it.subjectId in hiddenSubjects || it.diaryActivityKind == "extra" },
        hiddenDiarySubjectIds = hiddenSubjects
    )
}
