package app.schoolflow.domain

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import java.time.LocalDate

internal fun List<HomeworkEntity>.meshHomeworkForLesson(row: TimedLesson, date: LocalDate, dayLessons: List<TimedLesson> = listOf(row)): List<HomeworkEntity> =
    filter { homework ->
        !homework.archived && homework.subjectId == row.lesson.subjectId && homework.dueDay == date.toEpochDay() &&
            (homework.diaryLessonStartMinute == null || homework.diaryLessonStartMinute == row.start ||
                dayLessons.count { it.lesson.subjectId == homework.subjectId } == 1)
    }.sortedWith(compareBy({ it.diaryAssignedAt }, { it.createdAt }, { it.id }))

internal enum class LessonHomeworkRelation { ASSIGNED_HERE, DUE_HERE }

internal fun HomeworkEntity.meshLessonRelation(date: LocalDate): LessonHomeworkRelation? = when {
    diaryAssignedAt?.take(10) == date.toString() -> LessonHomeworkRelation.ASSIGNED_HERE
    dueDay == date.toEpochDay() -> LessonHomeworkRelation.DUE_HERE
    else -> null
}

internal fun List<HomeworkEntity>.meshHomeworkForLessonPage(
    row: TimedLesson,
    date: LocalDate,
    dayLessons: List<TimedLesson>
): List<HomeworkEntity> {
    val due = meshHomeworkForLesson(row, date, dayLessons)
    val assigned = if (dayLessons.count { it.lesson.subjectId == row.lesson.subjectId } == 1) {
        filter { !it.archived && it.subjectId == row.lesson.subjectId && it.meshLessonRelation(date) == LessonHomeworkRelation.ASSIGNED_HERE }
    } else emptyList()
    return (due + assigned).distinctBy { it.id }.sortedWith(compareBy({ it.diaryAssignedAt }, { it.createdAt }, { it.id }))
}

internal fun HomeworkEntity.meshHomeworkBody(): String {
    val body = text.trim().ifBlank { displayTitle }
    val description = notes.substringBefore("\nМатериалы: ").trim().takeUnless { it.startsWith("Материалы: ") }.orEmpty()
    return listOf(body, description).filter { it.isNotBlank() }.distinct().joinToString("\n")
}

internal fun SchoolData.meshScheduleFor(owner: String, accountId: String): SchoolData {
    val linksByEntity = journalLinks.groupBy { it.entityType to it.localEntityId }
    fun visible(type: String, id: String): Boolean = linksByEntity[type to id]?.any {
        it.ownerKey == owner && it.accountId == accountId
    } ?: true
    val overrides = overrides.filter { visible("override", it.id) }
    val dayIds = overrides.mapTo(hashSetOf()) { it.id }
    return copy(
        overrides = overrides,
        lessons = lessons.filter { visible("lesson", it.id) && (it.overrideId == null || it.overrideId in dayIds) },
        grades = grades.filter { visible("grade", it.id) }
    )
}
