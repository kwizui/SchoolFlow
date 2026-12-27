package app.schoolflow.domain

import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.data.styledSubject
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
internal enum class SetupStep { KIND, DAYS, COUNTS, TIMES, BREAKS, SUBJECTS, REVIEW }

@Serializable
internal data class ScheduleDraft(
    val step: SetupStep = SetupStep.KIND,
    val kind: SessionKind = SessionKind.LESSONS,
    val selectedDays: Set<Int> = emptySet(),
    val days: Map<Int, SetupDay> = emptyMap(),
    val activeWeekday: Int? = null,
    val open: Boolean = true
) {
    fun day(weekday: Int) = days[weekday] ?: SetupDay()

    fun editDay(weekday: Int, change: (SetupDay) -> SetupDay) =
        copy(days = days + (weekday to change(day(weekday))))

    fun copyDay(from: Int, destinations: Set<Int>): ScheduleDraft {
        val copy = day(from)
        return copy(days = days + destinations.intersect(selectedDays).associateWith { copy })
    }

    fun canContinue(): Boolean = validThrough(step)

    fun validThrough(stage: SetupStep): Boolean {
        if (stage == SetupStep.KIND) return true
        if (selectedDays.isEmpty() || selectedDays.any { it !in 1..7 }) return false
        if (stage == SetupStep.DAYS) return true
        val selected = selectedDays.map(::day)
        if (selected.any { it.count == null }) return false
        if (stage == SetupStep.COUNTS) return true
        if (selected.any { it.timetable(includeBreaks = false) == null }) return false
        if (stage == SetupStep.TIMES) return true
        if (selected.any { it.timetable() == null }) return false
        if (stage == SetupStep.BREAKS) return true
        return selected.all { day ->
            (0 until checkNotNull(day.count)).all { day.subject(it).trim().length in 1..200 }
        }
    }

    fun applyTo(data: SchoolData): SchoolData {
        if (!validThrough(SetupStep.REVIEW)) throw InvalidData(Issue.VALUE)
        val subjects = data.subjects.toMutableList()
        var result = data
        for (weekday in selectedDays.sorted()) {
            val day = day(weekday)
            val timeline = checkNotNull(day.timetable())
            val names = timeline.indices.map { index ->
                val name = day.subject(index).trim()
                SubjectCatalog.existing(subjects, name) ?: styledSubject(name).also(subjects::add)
            }
            val previous = result.template(weekday)
            val claimed = mutableSetOf<String>()
            val reusable = names.mapIndexed { index, subject ->
                previous.firstOrNull { it.position == index + 1 && it.subjectId == subject.id }
                    ?.also { claimed.add(it.id) }
            }
            val rows = names.mapIndexed { index, subject ->
                val time = timeline[index]
                val row = reusable[index] ?: previous.firstOrNull {
                    it.subjectId == subject.id && it.id !in claimed
                }?.also { claimed.add(it.id) }
                (row ?: LessonEntity(subjectId = subject.id, weekday = weekday, position = index + 1))
                    .copy(startMinute = time.start, endMinute = time.end,
                        breakStartMinute = time.end.takeIf { time.breakMinutes > 0 },
                        breakEndMinute = (time.end + time.breakMinutes).takeIf { time.breakMinutes > 0 })
            }
            result = result.replaceDay(weekday, null, rows)
        }
        return result.copy(subjects = subjects,
            config = data.config.copy(studyDays = selectedDays, sessionKind = kind))
    }
}

@Serializable
internal data class SetupDay(
    val countText: String = "6",
    val start: String = "08:30",
    val minutes: String = "45",
    val differentLengths: Boolean = false,
    val lengths: Map<Int, String> = emptyMap(),
    val breakMinutes: String = "10",
    val differentBreaks: Boolean = false,
    val breaks: Map<Int, String> = emptyMap(),
    val subjects: Map<Int, String> = emptyMap()
) {
    val count get() = countText.trim().toIntOrNull()?.takeIf { it in 1..MAX_LESSONS }
    fun length(index: Int) = lengths[index] ?: minutes
    fun pause(index: Int) = breaks[index] ?: breakMinutes
    fun subject(index: Int) = subjects[index].orEmpty()

    fun timetable(includeBreaks: Boolean = true): List<SetupMeeting>? {
        val size = count ?: return null
        var position = parseMinute(start)?.takeIf { it < 1440 } ?: return null
        val meetings = mutableListOf<SetupMeeting>()
        repeat(size) { index ->
            val duration = (if (differentLengths) length(index) else minutes)
                .toIntOrNull()?.takeIf { it in 1..1440 } ?: return null
            val pause = if (index == size - 1 || !includeBreaks) 0 else
                (if (differentBreaks) pause(index) else breakMinutes)
                    .toIntOrNull()?.takeIf { it in 0..1440 } ?: return null
            val end = position + duration
            if (end + pause > 1440) return null
            meetings += SetupMeeting(position, end, pause)
            position = end + pause
        }
        return meetings
    }
}

internal data class SetupMeeting(val start: Int, val end: Int, val breakMinutes: Int)

internal fun SchoolData.newScheduleDraft(today: LocalDate): ScheduleDraft {
    val existing = (1..7).mapNotNull { weekday ->
        val rows = resolve(template(weekday))
        if (rows.isEmpty()) return@mapNotNull null
        val lengths = rows.map { it.duration.toString() }
        val breaks = rows.zipWithNext { meeting, next -> (next.start - meeting.end).toString() }
        weekday to SetupDay(countText = rows.size.toString(), start = minuteText(rows.first().start),
            minutes = lengths.first(), differentLengths = lengths.distinct().size > 1, lengths = lengths.indexed(),
            breakMinutes = breaks.firstOrNull() ?: "10", differentBreaks = breaks.distinct().size > 1,
            breaks = breaks.indexed(), subjects = rows.map { subject(it.lesson.subjectId)?.name.orEmpty() }.indexed())
    }.toMap()
    return ScheduleDraft(kind = config.sessionKind, selectedDays = config.studyDays, days = existing)
}

private fun List<String>.indexed() = withIndex().associate { it.index to it.value }
