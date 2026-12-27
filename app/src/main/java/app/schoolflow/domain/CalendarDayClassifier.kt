package app.schoolflow.domain

import app.schoolflow.data.HolidayKind
import app.schoolflow.data.SchoolData
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class CalendarDayKind {
    STUDY_DAY,
    WEEKEND,
    PUBLIC_HOLIDAY,
    VACATION
}

data class CalendarDayInfo(
    val date: LocalDate,
    val kind: CalendarDayKind,
    val label: String = ""
) {
    val isNonStudyDay: Boolean get() = kind != CalendarDayKind.STUDY_DAY
}

data class HomeworkEmptyCopy(
    val title: String,
    val subtitle: String? = null
)

/**
 * Classifies any calendar date strictly using the school calendar (imported МЭШ vacations/holidays,
 * user-configured holidays, date-specific day-off overrides, and configured study weekdays).
 *
 * NEVER guesses vacations solely from an absence of scheduled lessons.
 */
fun SchoolData.classifyCalendarDay(date: LocalDate): CalendarDayInfo {
    val epochDay = date.toEpochDay()
    val matchingHolidays = holidays.filter { epochDay in it.startDay..it.endDay }

    // 1. Explicit academic calendar entries take highest precedence (VACATION > PUBLIC > DAY_OFF)
    matchingHolidays.firstOrNull { it.kind == HolidayKind.VACATION }?.let { vacation ->
        return CalendarDayInfo(date, CalendarDayKind.VACATION, vacation.name.trim())
    }
    matchingHolidays.firstOrNull { it.kind == HolidayKind.PUBLIC }?.let { holiday ->
        return CalendarDayInfo(date, CalendarDayKind.PUBLIC_HOLIDAY, holiday.name.trim())
    }
    matchingHolidays.firstOrNull { it.kind == HolidayKind.DAY_OFF }?.let { dayOff ->
        return CalendarDayInfo(date, CalendarDayKind.WEEKEND, dayOff.name.trim())
    }

    // 2. Date-specific schedule override (explicit dayOff or working-day override on a weekend)
    val override = overrides.firstOrNull { it.epochDay == epochDay }
    if (override != null) {
        return if (override.dayOff) {
            CalendarDayInfo(date, CalendarDayKind.WEEKEND)
        } else {
            CalendarDayInfo(date, CalendarDayKind.STUDY_DAY)
        }
    }

    // 3. Regular weekly study days (e.g. Sat/Sun off for 5-day week, Sun off for 6-day week)
    if (date.dayOfWeek.value !in config.studyDays) {
        return CalendarDayInfo(date, CalendarDayKind.WEEKEND)
    }

    // 4. Regular study day (even if schedule lessons are not filled yet — never fabricate vacation!)
    return CalendarDayInfo(date, CalendarDayKind.STUDY_DAY)
}

private val ruLocale: Locale = Locale.forLanguageTag("ru-RU")
private val dayMonthFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM", ruLocale)
private val dayMonthYearFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", ruLocale)

/**
 * Produces exact minimalist empty-state text for a calendar day in the Homework screen.
 * Adapted for today, tomorrow, yesterday, and arbitrary calendar dates.
 */
fun homeworkEmptyCopy(info: CalendarDayInfo, today: LocalDate): HomeworkEmptyCopy {
    val date = info.date
    val formattedDate = if (date.year == today.year) {
        date.format(dayMonthFormatter)
    } else {
        date.format(dayMonthYearFormatter)
    }
    val delta = date.toEpochDay() - today.toEpochDay()
    val holidaySuffix = info.label.takeIf { it.isNotBlank() && !it.equals("Каникулы", ignoreCase = true) && !it.equals("Выходной", ignoreCase = true) }

    return when (info.kind) {
        CalendarDayKind.VACATION -> when (delta) {
            0L -> HomeworkEmptyCopy(
                title = "Сегодня каникулы",
                subtitle = "Заданий на сегодня нет. Заходите позже."
            )
            1L -> HomeworkEmptyCopy(
                title = "Завтра каникулы",
                subtitle = "Заданий на завтра нет. Заходите позже."
            )
            -1L -> HomeworkEmptyCopy(
                title = "Вчера были каникулы",
                subtitle = "Заданий на этот день нет."
            )
            else -> HomeworkEmptyCopy(
                title = if (holidaySuffix != null) "Каникулы · $holidaySuffix" else "Каникулы",
                subtitle = "Заданий на $formattedDate нет."
            )
        }
        CalendarDayKind.WEEKEND, CalendarDayKind.PUBLIC_HOLIDAY -> when (delta) {
            0L -> HomeworkEmptyCopy(
                title = "Сегодня выходной",
                subtitle = "Заданий на сегодня нет. Заходите позже."
            )
            1L -> HomeworkEmptyCopy(
                title = "Завтра выходной",
                subtitle = "Заданий на завтра нет. Заходите позже."
            )
            -1L -> HomeworkEmptyCopy(
                title = "Вчера был выходной",
                subtitle = "Заданий на этот день нет."
            )
            else -> {
                val title = when {
                    info.kind == CalendarDayKind.PUBLIC_HOLIDAY && holidaySuffix != null -> holidaySuffix
                    info.kind == CalendarDayKind.PUBLIC_HOLIDAY -> "Праздничный день"
                    else -> "Выходной день"
                }
                HomeworkEmptyCopy(
                    title = title,
                    subtitle = "Заданий на $formattedDate нет."
                )
            }
        }
        CalendarDayKind.STUDY_DAY -> when (delta) {
            0L -> HomeworkEmptyCopy(title = "На сегодня заданий нет")
            1L -> HomeworkEmptyCopy(title = "На завтра заданий нет")
            -1L -> HomeworkEmptyCopy(title = "На вчера заданий нет")
            else -> HomeworkEmptyCopy(title = "На $formattedDate заданий нет")
        }
    }
}
