package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.domain.MeshProtection
import app.schoolflow.domain.MeshReadOnly
import app.schoolflow.domain.day
import app.schoolflow.domain.isActiveMesh
import app.schoolflow.domain.meshHomeworkBody
import app.schoolflow.domain.meshHomeworkForLesson
import app.schoolflow.domain.preserveMeshData
import app.schoolflow.domain.requireMeshReadOnly
import app.schoolflow.domain.TimedLesson
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class Release218AlphaTest {
    private val date = LocalDate.of(2026, 12, 21)
    private val account = DiaryAccountEntity(id = "mesh", providerId = "mesh", externalStudentId = "1", displayName = "Ученик")
    private val lesson = LessonEntity(id = "lesson", subjectId = "math", weekday = 1, position = 1, startMinute = 540, endMinute = 585)
    private val homework = HomeworkEntity(id = "hw", subjectId = "math", text = "Задание МЭШ", dueDay = date.toEpochDay())
    private val personal = homework.copy(id = "local-task", text = "Личное задание")
    private val mark = GradeEntity(id = "mark", subjectId = "math", lessonId = lesson.id, value = 5, weight = 1.0, typeId = "answer", epochDay = date.toEpochDay())
    private val seed = SchoolData(subjects = listOf(SubjectEntity(id = "math", name = "Алгебра")),
        lessons = listOf(lesson), homework = listOf(homework, personal), grades = listOf(mark))
    private val protection = MeshProtection(setOf(homework.id), setOf("math"))

    @Test
    fun onlyConnectedMeshForTheCurrentOwnerEnablesReadOnly() {
        assertTrue(account.isActiveMesh("local"))
        assertFalse(account.isActiveMesh("other"))
        assertFalse(account.copy(active = false).isActiveMesh("local"))
        assertFalse(account.copy(isSyntheticDemo = true).isActiveMesh("local"))
        assertFalse(account.copy(providerId = "file_import").isActiveMesh("local"))
    }

    @Test
    fun manualGradeAndScheduleWritesAndOfficialHomeworkEditsAreRejected() {
        val prohibited = listOf(
            seed.copy(grades = seed.grades + mark.copy(id = "new")),
            seed.copy(grades = emptyList()),
            seed.copy(grades = listOf(mark.copy(value = 4, weight = 2.0))),
            seed.copy(lessons = emptyList()),
            seed.copy(lessons = seed.lessons + lesson.copy(id = "new", position = 2, startMinute = 600, endMinute = 645)),
            seed.copy(lessons = listOf(lesson.copy(startMinute = 550, breakStartMinute = 585, breakEndMinute = 600))),
            seed.copy(homework = listOf(homework.copy(text = "Новый текст"), personal)),
            seed.copy(homework = listOf(personal)),
            seed.copy(subjects = seed.subjects.map { it.copy(name = "Другое название") })
        )
        prohibited.forEach { candidate ->
            assertThrows(MeshReadOnly::class.java) { candidate.requireMeshReadOnly(seed, protection) }
        }
        seed.copy(homework = listOf(homework, personal.copy(text = "Личная правка")))
            .requireMeshReadOnly(seed, protection)
    }

    @Test
    fun cloudWritesKeepMeshDataAndPermitUnrelatedChanges() {
        val remote = seed.copy(
            subjects = listOf(SubjectEntity(id = "other", name = "Другой предмет")),
            homework = listOf(homework.copy(text = "Изменено в облаке"), personal.copy(subjectId = "other", done = true)),
            lessons = emptyList(),
            grades = emptyList(),
            config = seed.config.copy(haptics = !seed.config.haptics)
        )
        val result = remote.preserveMeshData(seed, protection)
        assertEquals(seed.grades, result.grades)
        assertEquals(seed.lessons, result.lessons)
        assertEquals(homework, result.homework.single { it.id == homework.id })
        assertTrue(result.homework.single { it.id == personal.id }.done)
        assertEquals(remote.config.haptics, result.config.haptics)
        assertEquals(setOf("math", "other"), result.subjects.map { it.id }.toSet())
    }

    @Test
    fun homeworkUsesTheWholeSourceBodyAndMatchesTheActualLessonSlot() {
        val body = "Упражнения:\\n" + "Показать ход решения каждой задачи. ".repeat(20)
        val input = """
            {"homeworks":[{"homework_entry_student_id":"h1","subject_id":11,"subject_name":"Алгебра",
              "homework":"$body","description":"В отдельной тетради","date":"2026-12-19","updated_at":"2026-12-20T14:50:00",
              "date_prepared_for":"2026-12-21","lesson_date_time":"2026-12-21T09:00:00",
              "materials":[{"uuid":"test-1","title":"Контрольный тест","type":"test","urls":["https://uchebnik.mos.ru/test/1"]}]}]}
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.parseImportedText(input, providerId = DiaryProviderId.MESH).getOrThrow()
        val merged = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
        val task = merged.nextData.homework.single()
        assertTrue(task.meshHomeworkBody().contains("Упражнения:\nПоказать"))
        assertTrue(task.meshHomeworkBody().length > 500)
        assertTrue(task.meshHomeworkBody().endsWith("В отдельной тетради"))
        assertEquals("2026-12-19", task.diaryAssignedAt)
        assertEquals("2026-12-20T14:50", task.diaryModifiedAt)
        assertEquals(540, task.diaryLessonStartMinute)
        assertEquals(task.id, merged.studyMaterials.single().homeworkId)
        val row = TimedLesson(lesson.copy(subjectId = task.subjectId), 540, 585)
        assertEquals(listOf(task), listOf(task).meshHomeworkForLesson(row, date))
        assertTrue(listOf(task).meshHomeworkForLesson(row.copy(start = 600), date, listOf(row, row.copy(start = 600))).isEmpty())
        assertTrue(listOf(task).meshHomeworkForLesson(row, date.minusDays(1)).isEmpty())
    }

    @Test
    fun meshTopicsStayOnTheirOwnDateInsteadOfAppearingInTheWeeklyTemplate() {
        val json = """
            {"events":[
              {"id":"l1","subject_id":"math","subject_name":"Алгебра","start_at":"2026-12-14T09:00:00",
               "finish_at":"2026-12-14T09:45:00","lesson_theme":"Степени","room_number":"305","teacher_name":"Иванов"},
              {"id":"l2","subject_id":"math","subject_name":"Алгебра","start_at":"2026-12-21T09:00:00",
               "finish_at":"2026-12-21T09:45:00","lesson_theme":"Функции","room_number":"305","teacher_name":"Иванов"}]}
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.parseImportedText(json, providerId = DiaryProviderId.MESH).getOrThrow()
        val result = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList()).nextData
        assertEquals("Степени", result.day(date.minusWeeks(1)).single().lesson.notes)
        assertEquals("Функции", result.day(date).single().lesson.notes)
        assertEquals("", result.day(date.plusWeeks(1)).single().lesson.notes)
    }
}
