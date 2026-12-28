package app.schoolflow.debug.widgets

import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.ThemeMode
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.status
import app.schoolflow.widget.WidgetSnapshot
import java.time.LocalDate
import java.time.ZoneId

internal enum class FixtureScenario(val key: String, val title: String) {
    ACTIVE("active", "Идёт урок"),
    LONG_NAMES("long", "Длинные названия"),
    BREAK("break", "Перемена"),
    BEFORE("before", "До уроков"),
    FINISHED("finished", "Уроки закончились"),
    WEEKEND("weekend", "Выходной"),
    EMPTY("empty", "Без расписания"),
    THREE_LESSONS("three", "Короткий день (3 урока)")
}

internal object WidgetPreviewFixtures {
    private val zone = ZoneId.of("Europe/Moscow")
    private val monday = LocalDate.of(2026, 12, 7)

    fun snapshot(scenario: FixtureScenario): WidgetSnapshot {
        val baseSubjects = if (scenario == FixtureScenario.LONG_NAMES) {
            listOf(
                styledSubject("Основы безопасности и защиты Родины"),
                styledSubject("Вероятность и статистика"),
                styledSubject("Изобразительное искусство"),
                styledSubject("Информатика и ИКТ"),
                styledSubject("Физическая культура"),
                styledSubject("Русский язык"),
                styledSubject("Иностранный язык (английский)")
            )
        } else {
            listOf(
                styledSubject("Алгебра"),
                styledSubject("Физика"),
                styledSubject("История"),
                styledSubject("Английский язык"),
                styledSubject("Русский язык"),
                styledSubject("Литература"),
                styledSubject("Информатика")
            )
        }

        val rooms = if (scenario == FixtureScenario.LONG_NAMES) {
            listOf("112", "304", "405", "208", "Спортзал", "211", "319")
        } else {
            listOf("304", "215", "118", "319", "211", "211", "208")
        }

        val scheduleCount = when (scenario) {
            FixtureScenario.EMPTY -> 0
            FixtureScenario.THREE_LESSONS -> 3
            else -> 7
        }

        val mondayLessons = (0 until scheduleCount).map { i ->
            val start = 540 + i * 55 // 09:00, 09:55, 10:50, 11:45, 12:40, 13:35, 14:30
            LessonEntity(
                subjectId = baseSubjects[i % baseSubjects.size].id,
                weekday = 1,
                position = i + 1,
                room = rooms.getOrElse(i) { "" },
                startMinute = start,
                endMinute = start + 45
            )
        }
        val tuesdayLessons = if (scenario == FixtureScenario.EMPTY) emptyList() else listOf(
            LessonEntity(
                subjectId = baseSubjects[1].id,
                weekday = 2,
                position = 1,
                room = "215",
                startMinute = 510, // 08:30
                endMinute = 555
            ),
            LessonEntity(
                subjectId = baseSubjects[0].id,
                weekday = 2,
                position = 2,
                room = "304",
                startMinute = 565,
                endMinute = 610
            )
        )

        val grades = if (scenario == FixtureScenario.EMPTY) emptyList() else listOf(
            GradeEntity(subjectId = baseSubjects[0].id, value = 5, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay()),
            GradeEntity(subjectId = baseSubjects[1].id, value = 4, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay()),
            GradeEntity(subjectId = baseSubjects[2].id, value = 5, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay()),
            GradeEntity(subjectId = baseSubjects[0].id, value = 5, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay()),
            GradeEntity(subjectId = baseSubjects[3].id, value = 4, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay())
        )

        val hw = if (scenario == FixtureScenario.EMPTY) emptyList() else listOf(
            HomeworkEntity(subjectId = baseSubjects[0].id, text = "§14, № 412–415", dueDay = monday.toEpochDay() + 1)
        )

        val data = SchoolData(
            subjects = baseSubjects,
            lessons = mondayLessons + tuesdayLessons,
            grades = grades,
            homework = hw,
            config = AppConfig(theme = ThemeMode.AMOLED, sessionKind = SessionKind.LESSONS, decimals = 2)
        )

        val now = when (scenario) {
            FixtureScenario.ACTIVE -> monday.atTime(9, 18, 18).atZone(zone) // 26:42 left of lesson 1 (40% elapsed)
            FixtureScenario.LONG_NAMES -> monday.atTime(9, 18, 18).atZone(zone)
            FixtureScenario.THREE_LESSONS -> monday.atTime(9, 18, 18).atZone(zone)
            FixtureScenario.BREAK -> monday.atTime(9, 47, 42).atZone(zone) // 07:18 left of 10-min break
            FixtureScenario.BEFORE -> monday.atTime(8, 38, 0).atZone(zone) // 22:00 until lesson 1
            FixtureScenario.FINISHED -> monday.atTime(16, 15, 0).atZone(zone) // After all lessons
            FixtureScenario.WEEKEND -> monday.minusDays(1).atTime(14, 20, 0).atZone(zone) // Sunday
            FixtureScenario.EMPTY -> monday.atTime(9, 18, 0).atZone(zone)
        }
        return WidgetSnapshot(data, data.status(now))
    }
}
