package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.UNKNOWN_GRADE_EPOCH_DAY
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.domain.average
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.trend
import app.schoolflow.domain.validate
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class Release215GradesTest {
    @Test
    fun marksPreserveTextAndMetadataWithoutInventingDatesOrIncludingTextInMean() {
        val provider = DiaryProviderId.MESH
        val student = DiaryStudentProfile("student", "Ученик")
        val payload = Json.parseToJsonElement("""
            [
              {"id":"a","subject_id":"math","subject_name":"Алгебра","value":"Зачёт","weight":2,
               "control_form_name":"Практикум","teacher_name":"Иван Петров","lesson_topic":"Функции"},
              {"id":"b","subject_id":"math","subject_name":"Алгебра","value":3,"weight":1,"date":"2026-12-10"},
              {"id":"c","subject_id":"math","subject_name":"Алгебра","value":"5","weight":3,"date":"2026-12-11"},
              {"id":"bad","subject_id":"math","subject_name":"Алгебра","value":{"bad":true}}
            ]
        """.trimIndent()).jsonArray
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(provider, student, marksArray = payload)
        val account = DiaryAccountEntity(providerId = provider.wireId, externalStudentId = student.externalStudentId,
            displayName = student.displayName)
        val state = DiaryBundleMerger.merge(account, bundle, SchoolData(), emptyList(), emptyList(), emptyList(), emptyList())
            .nextData.validate()
        val text = state.grades.single { it.textValue != null }
        assertEquals("Зачёт", text.displayValue)
        assertNull(text.numericValue)
        assertEquals(UNKNOWN_GRADE_EPOCH_DAY, text.epochDay)
        assertEquals("Практикум", text.workLabel)
        assertEquals("Иван Петров", text.teacherName)
        assertEquals("Функции", text.lessonTopic)
        assertEquals(3, state.grades.size)
        assertEquals(4.5, average(state.grades, weighted = true)!!, 0.0001)
        assertEquals(listOf(3.0, 4.5), trend(state.grades, weighted = true))
        assertNull(average(listOf(text), weighted = true, perSubject = true))
    }

    @Test
    fun corruptedDateAndWeightDoNotCrashJournalCalculations() {
        val grade = GradeEntity(subjectId = "subject", value = 5, weight = Double.POSITIVE_INFINITY,
            typeId = "answer", epochDay = Long.MAX_VALUE)
        assertNull(grade.knownDate())
        assertNull(average(listOf(grade), weighted = true))
        assertTrue(trend(listOf(grade), weighted = true).isEmpty())
    }

    @Test
    fun datedOfficialFinalCannotBeReusedForAnotherSchoolYear() {
        val start = LocalDate.of(2026, 9, 1).toEpochDay()
        val current = AcademicPeriodEntity(yearId = "current", kind = PeriodKind.QUARTER, name = "I четверть",
            startDay = start, endDay = start + 80, externalId = "current-period", orderIndex = 1)
        val previous = PeriodFinalGradeEntity(accountId = "account", subjectId = "math", subjectName = "Алгебра",
            externalId = "mark", periodName = current.name, periodKind = "QUARTER", gradeValue = 5,
            startEpochDay = start - 365, endEpochDay = start - 285, periodExternalId = "previous-period")
        assertNull(findFinalGradeForPeriod(listOf(previous), "math", current, 0))
        val currentMark = previous.copy(periodExternalId = current.externalId,
            startEpochDay = current.startDay, endEpochDay = current.endDay, gradeValue = null, textValue = "Н/А")
        assertEquals("Н/А", findFinalGradeForPeriod(listOf(previous, currentMark), "math", current, 0)?.displayValue)
    }
}
