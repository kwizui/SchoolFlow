package app.schoolflow.data

import app.schoolflow.domain.MAX_LESSONS
import app.schoolflow.domain.dateOrNull
import app.schoolflow.domain.monday
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Shape of the pre-1.3.1 storage format. Existing databases and JSON backups are read
 * through these types and then collapsed into the single weekly schedule.
 */
@Serializable
internal data class LegacySubject(val id: String, val name: String)

@Serializable
internal data class LegacyOverride(
    val id: String,
    val epochDay: Long,
    val dayOff: Boolean = false,
    val bellId: String? = null
)

@Serializable
internal data class LegacyLesson(
    val id: String,
    val subjectId: String,
    val weekday: Int,
    val week: Int = 1,
    val position: Int,
    val room: String = "",
    val teacher: String = "",
    val notes: String = "",
    val startMinute: Int? = null,
    val endMinute: Int? = null,
    val overrideId: String? = null,
    val breakStartMinute: Int? = null,
    val breakEndMinute: Int? = null
)

@Serializable
internal data class LegacySlot(
    val bellId: String,
    val position: Int,
    val startMinute: Int,
    val endMinute: Int,
    val breakStartMinute: Int? = null,
    val breakEndMinute: Int? = null
)

@Serializable
internal data class LegacyBellDay(val weekday: Int, val week: Int, val bellId: String)

@Serializable
internal data class LegacySchoolData(
    val subjects: List<LegacySubject> = emptyList(),
    val overrides: List<LegacyOverride> = emptyList(),
    val lessons: List<LegacyLesson> = emptyList(),
    val slots: List<LegacySlot> = emptyList(),
    val bellDays: List<LegacyBellDay> = emptyList(),
    val gradeTypes: List<GradeTypeEntity> = standardTypes,
    val grades: List<GradeEntity> = emptyList(),
    val years: List<AcademicYearEntity> = emptyList(),
    val periods: List<AcademicPeriodEntity> = emptyList(),
    val holidays: List<HolidayEntity> = emptyList(),
    val homework: List<HomeworkEntity> = emptyList(),
    val config: AppConfig = AppConfig()
)

internal data class UpgradedSchedule(
    val subjects: List<SubjectEntity>,
    val overrides: List<ScheduleOverrideEntity>,
    val lessons: List<LessonEntity>,
    val archive: List<ArchivedLesson>,
    /** Old lesson id -> surviving lesson id; null means the grade keeps its subject but loses the row. */
    val lessonIds: Map<String, String?>
)

internal fun LegacySchoolData.upgrade(): SchoolData {
    val schedule = upgradeSchedule(grades.map { it.id to it.lessonId })
    return SchoolData(
        subjects = schedule.subjects,
        overrides = schedule.overrides,
        lessons = schedule.lessons,
        gradeTypes = gradeTypes.ifEmpty { standardTypes },
        grades = grades.map { grade ->
            grade.lessonId?.let { old ->
                grade.copy(lessonId = if (schedule.lessonIds.containsKey(old)) schedule.lessonIds[old] else old)
            } ?: grade
        },
        years = years,
        periods = periods,
        holidays = holidays,
        homework = homework,
        config = config.copy(scheduleArchive = config.scheduleArchive + schedule.archive)
    )
}

internal fun LegacySchoolData.upgradeSchedule(gradeLinks: List<Pair<String, String?>>): UpgradedSchedule {
    val subjectRows = subjects.map { subject ->
        val style = SubjectCatalog.styleFor(subject.name)
        SubjectEntity(subject.id, subject.name, style.color, style.icon, SubjectCatalog.presetFor(subject.name)?.id)
    }
    val subjectById = subjectRows.associateBy { it.id }
    val overrideRows = overrides.map { ScheduleOverrideEntity(it.id, it.epochDay, it.dayOff) }
    val overridesById = overrides.associateBy { it.id }
    val gradesByLesson = gradeLinks.groupBy({ it.second }, { it.first })
    val slotIndex = slots.associateBy { it.bellId to it.position }
    val dayBells = bellDays.associateBy { it.weekday to it.week }
    val ids = mutableMapOf<String, String?>()
    val archive = mutableListOf<ArchivedLesson>()
    val recurring = mutableListOf<LessonEntity>()

    fun archive(row: LessonEntity, date: Long? = null) {
        archive += ArchivedLesson(row, subjectById[row.subjectId]?.name.orEmpty(), date, gradesByLesson[row.id].orEmpty())
        ids[row.id] = null
    }

    fun dayBell(weekday: Int, week: Int) =
        dayBells[weekday to week]?.bellId ?: dayBells[weekday to 0]?.bellId

    fun overrideBell(override: LegacyOverride): String? {
        override.bellId?.let { return it }
        val date = override.epochDay.dateOrNull() ?: return null
        val year = years.firstOrNull { override.epochDay in it.startDay..it.endDay }
        val start = year?.startDay?.dateOrNull()?.monday() ?: LocalDate.of(1970, 1, 5)
        val week = Math.floorMod(ChronoUnit.WEEKS.between(start, date.monday()), 2L).toInt() + 1
        return dayBell(date.dayOfWeek.value, week)
    }

    fun resolve(rows: List<LegacyLesson>, bellId: String?): List<LessonEntity> {
        val ordered = rows.map { source ->
            val slot = slotIndex[bellId to source.position]
            val fallback = (480 + (source.position - 1).coerceIn(0, MAX_LESSONS - 1) * 50).coerceAtMost(1395)
            val start = (source.startMinute ?: slot?.startMinute ?: fallback).coerceIn(0, 1439)
            val end = (source.endMinute ?: slot?.endMinute ?: start + 45).coerceIn(start + 1, 1440)
            source to LessonEntity(
                source.id, source.subjectId, source.weekday, source.position,
                source.room, source.teacher, source.notes, start, end, source.overrideId
            )
        }.sortedWith(compareBy({ it.second.startMinute }, { it.first.position }, { it.first.id }))
        return ordered.mapIndexed { index, (source, row) ->
            val next = ordered.getOrNull(index + 1)?.first
            val inherited = slotIndex[bellId to source.position]?.takeIf {
                next != null && source.startMinute == null && next.startMinute == null &&
                    next.position == source.position + 1
            }
            val own = source.breakStartMinute != null && source.breakEndMinute != null
            row.copy(
                breakStartMinute = if (own) source.breakStartMinute else inherited?.breakStartMinute,
                breakEndMinute = if (own) source.breakEndMinute else inherited?.breakEndMinute
            )
        }
    }

    fun install(rows: List<LessonEntity>, date: Long? = null) {
        val accepted = mutableListOf<LessonEntity>()
        rows.forEach { row ->
            val rowStart = row.startMinute
            if (rowStart == null || accepted.size == MAX_LESSONS || (accepted.lastOrNull()?.endMinute ?: 0) > rowStart) {
                archive(row, date)
            } else {
                accepted += row
            }
        }
        accepted.forEachIndexed { index, row ->
            val next = accepted.getOrNull(index + 1)
            val start = row.breakStartMinute
            val end = row.breakEndMinute
            val rowEnd = row.endMinute
            val nextStart = next?.startMinute
            val validBreak = nextStart != null && rowEnd != null && start != null && end != null &&
                start >= rowEnd && start < end && end <= nextStart
            if (!validBreak && (start != null || end != null)) {
                archive(row, date)
                ids.remove(row.id)
            }
            recurring += row.copy(position = index + 1,
                breakStartMinute = start.takeIf { validBreak }, breakEndMinute = end.takeIf { validBreak })
        }
    }

    lessons.filter { it.overrideId == null }.groupBy { it.weekday }.toSortedMap().forEach { (weekday, rows) ->
        val days = rows.groupBy { it.week }.toSortedMap().map { (week, weekRows) ->
            resolve(weekRows, dayBell(weekday, week))
        }
        val primary = days.first()
        install(primary)
        val installed = recurring.filter { it.overrideId == null && it.weekday == weekday }.mapTo(mutableSetOf()) { it.id }
        val identical = primary.filter { it.id in installed }.associateBy { it.copy(id = "") }
        days.drop(1).flatten().forEach { row ->
            val equivalent = identical[row.copy(id = "")]
            if (equivalent == null) archive(row) else ids[row.id] = equivalent.id
        }
    }
    lessons.filter { it.overrideId != null }.groupBy { it.overrideId }.forEach { (id, rows) ->
        val override = overridesById[id]
        val resolved = resolve(rows, override?.let(::overrideBell))
        if (override == null) resolved.forEach { archive(it) }
        else install(resolved, override.epochDay)
    }
    return UpgradedSchedule(subjectRows, overrideRows, recurring, archive, ids)
}
