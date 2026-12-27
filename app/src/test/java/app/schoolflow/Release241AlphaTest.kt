package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.JournalLinkRow
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.diary.AttendanceStatus
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryDateRange
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.ExternalAcademicPeriod
import app.schoolflow.diary.ExternalAttendance
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.domain.DynamicsRange
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.average
import app.schoolflow.domain.computePerformanceDynamics
import app.schoolflow.domain.currentAcademicPeriod
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.GradeForecast
import app.schoolflow.ui.SubjectSortOrder
import app.schoolflow.ui.findLessonAbsence
import app.schoolflow.ui.journalStats
import app.schoolflow.ui.score
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class Release241AlphaTest {

    @Test
    fun versionIs241Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun periodsKeepSecondAttestationPeriodWithoutDuplicateKindsOrOverwrite() {
        val periodsSchedules = Json.parseToJsonElement(
            """
            [
              {
                "periods": [
                  {"id": 11, "name": "1 полугодие", "begin_date": "2026-09-01", "end_date": "2026-12-30", "is_vacation": false, "number": 1},
                  {"id": 12, "name": "2 полугодие", "begin_date": "2026-12-30", "end_date": "2027-05-31", "is_vacation": false, "number": 2}
                ]
              }
            ]
            """.trimIndent()
        ).jsonArray
        val subjectMarks = Json.parseToJsonElement(
            """
            [
              {
                "subject_id": 10,
                "subject_name": "Алгебра",
                "periods": [
                  {"id": 11, "title": "Период 1", "value": "4,50", "marks": [{"id": 1, "value": 5, "weight": "1,5", "date": "2026-10-10"}]},
                  {"id": 12, "title": "Период 2", "weighted_average": "4,75", "marks": [{"id": 2, "value": 4, "weight": "2,0", "date": "2027-02-10"}]}
                ]
              }
            ]
            """.trimIndent()
        ).jsonArray

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            periodsSchedulesArray = periodsSchedules,
            subjectMarksArray = subjectMarks
        )
        // Both periods survive with real dates & no QUARTER vs HALF duplication.
        assertEquals(2, bundle.academicPeriods.size)
        assertTrue(bundle.academicPeriods.all { it.kind == PeriodGradeKind.SEMESTER })
        // Comma weights & comma averages parsed accurately.
        val g1 = bundle.grades.first { it.externalId == "1" }
        assertEquals(1.5, g1.weight, 1e-6)
        assertEquals(4.75, bundle.periodFinalGrades.first { it.periodExternalId == "12" }.weightedAverage!!, 1e-6)

        val account = DiaryAccountEntity(
            id = "acc-1", ownerKey = "local", providerId = "mesh",
            externalStudentId = "101", displayName = "Тест", active = true
        )
        val merged = DiaryBundleMerger.merge(
            account = account, bundle = bundle, current = SchoolData(),
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList()
        )
        val ordered = merged.nextData.orderedAcademicPeriods(LocalDate.of(2027, 2, 1))
        assertEquals("Both attestation periods must survive merge even when boundary day touches", 2, ordered.size)
        assertEquals("2 полугодие", merged.nextData.currentAcademicPeriod(LocalDate.of(2027, 2, 1))?.name)
        assertEquals("1 полугодие", merged.nextData.currentAcademicPeriod(LocalDate.of(2026, 10, 1))?.name)
        // Non-overlapping invariant holds strictly.
        assertTrue(ordered[0].endDay < ordered[1].startDay)
        // Exact period final grade lookup still finds period 2 even after boundary adjustment.
        val fin2 = findFinalGradeForPeriod(merged.periodFinalGrades, merged.nextData.subjects.first().id, ordered[1], 1)
        assertNotNull(fin2)
        assertEquals(4.75, fin2!!.weightedAverage!!, 1e-6)
    }

    @Test
    fun gpaMathWeightedUnweightedPeriodIsolationAndJournalStatsConsistency() {
        val p1 = AcademicPeriodEntity("p1", "y1", PeriodKind.QUARTER, "1 четверть", 100L, 150L, orderIndex = 1)
        val p2 = AcademicPeriodEntity("p2", "y1", PeriodKind.QUARTER, "2 четверть", 151L, 200L, orderIndex = 2)
        val y1 = AcademicYearEntity("y1", 100L, 200L)
        val g1 = GradeEntity("g1", "alg", 4, weight = 1.0, typeId = "a", epochDay = 110L, periodId = "p1")
        val g2 = GradeEntity("g2", "alg", 5, weight = 2.0, typeId = "c", epochDay = 120L, periodId = "p1")
        val absMark = GradeEntity("g-abs", "alg", 0, textValue = "Н", weight = 3.0, typeId = "a", epochDay = 125L, periodId = "p1")
        val p2Mark = GradeEntity("g3", "alg", 3, weight = 1.0, typeId = "a", epochDay = 160L, periodId = "p2")

        val data = SchoolData(years = listOf(y1), periods = listOf(p1, p2), grades = listOf(g1, g2, absMark, p2Mark))
        // Empty list
        assertNull(average(emptyList(), weighted = true))
        assertNull(average(listOf(absMark), weighted = true))
        // Weighted vs unweighted without premature rounding
        val p1Marks = data.gradesForPeriod(p1)
        assertEquals(3, p1Marks.size)
        assertEquals(14.0 / 3.0, average(p1Marks, weighted = true)!!, 1e-9)
        assertEquals(4.5, average(p1Marks, weighted = false)!!, 1e-9)
        assertEquals("4,67", score(average(p1Marks, weighted = true)!!, 2))
        // Period 2 strictly isolated from Period 1
        val p2Marks = data.gradesForPeriod(p2)
        assertEquals(1, p2Marks.size)
        assertEquals(3.0, average(p2Marks, weighted = true)!!, 1e-9)

        // Official mean 4.49 vs local mean 4.50 must NOT claim "Reached" target 5!
        val borderGrades = listOf(
            GradeEntity("b1", "alg", 4, weight = 1.0, typeId = "a", epochDay = 110L, periodId = "p1"),
            GradeEntity("b2", "alg", 5, weight = 1.0, typeId = "a", epochDay = 111L, periodId = "p1")
        )
        val official449 = PeriodFinalGradeEntity(
            accountId = "acc", externalId = "f1", subjectId = "alg", subjectName = "Алгебра",
            periodName = "1 четверть", periodKind = "QUARTER", gradeValue = 4, weightedAverage = 4.49
        )
        val stats = journalStats(borderGrades, official449, listOf(1.5, 2.5, 3.5, 4.5), weighted = true)
        assertEquals(4.49, stats.mean!!, 1e-6)
        assertEquals(5, stats.target)
        assertFalse("4.49 must never report target 4.50 as Reached", stats.forecast is GradeForecast.Reached)
    }

    @Test
    fun subjectSortOrderUsesNumericValuesAndPlacesNullsLast() {
        assertEquals(SubjectSortOrder.AVG_DESC, SubjectSortOrder.fromWire("avg_desc"))
        assertEquals(SubjectSortOrder.AVG_ASC, SubjectSortOrder.fromWire("avg_asc"))
        assertEquals(SubjectSortOrder.DEFAULT, SubjectSortOrder.fromWire("unknown"))

        val items = listOf(
            "Физика" to null,
            "Алгебра" to 4.9,
            "История" to 4.10,
            "Биология" to 5.0
        )
        val desc = items.sortedWith(
            compareBy<Pair<String, Double?>> { it.second == null }
                .thenByDescending { it.second ?: Double.NEGATIVE_INFINITY }
                .thenBy { it.first }
        )
        assertEquals(listOf("Биология", "Алгебра", "История", "Физика"), desc.map { it.first })

        val asc = items.sortedWith(
            compareBy<Pair<String, Double?>> { it.second == null }
                .thenBy { it.second ?: Double.POSITIVE_INFINITY }
                .thenBy { it.first }
        )
        assertEquals(listOf("История", "Алгебра", "Биология", "Физика"), asc.map { it.first })
    }

    @Test
    fun dynamicsCombinesSameDayWeightedMarksAndMatchesFinalAverage() {
        val today = LocalDate.of(2026, 12, 23)
        val d1 = today.minusDays(10).toEpochDay()
        val d2 = today.minusDays(3).toEpochDay()
        val marks = listOf(
            GradeEntity("m1", "s1", 3, weight = 1.0, typeId = "a", epochDay = d1),
            GradeEntity("m2", "s1", 5, weight = 2.0, typeId = "c", epochDay = d1),
            GradeEntity("m3", "s1", 4, weight = 1.0, typeId = "a", epochDay = d2),
            GradeEntity("mn", "s1", 0, textValue = "Н", weight = 5.0, typeId = "a", epochDay = d2)
        )
        val model = SchoolData().computePerformanceDynamics(marks, emptyList(), today, DynamicsRange.MONTH, weighted = true)
        val pts = model.allPoints
        assertEquals(2, pts.size)
        assertEquals(13.0 / 3.0, pts[0].value, 1e-9)
        assertEquals(2, pts[0].gradeCount)
        assertEquals(17.0 / 4.0, pts[1].value, 1e-9)
        assertEquals(average(marks, weighted = true)!!, pts.last().value, 1e-9)
    }

    @Test
    fun absenceParsingDistinguishesPlannedAndTeacherConfirmedAndReconcilesRetractions() {
        val today = LocalDate.now()
        val tomorrow = today.plusDays(1)
        val events = Json.parseToJsonElement(
            """
            [
              {"id": 501, "subject_id": 10, "subject_name": "Алгебра", "start_at": "${today}T08:30:00+03:00", "finish_at": "${today}T09:15:00+03:00", "is_missed_lesson": true, "absence_reason_id": 0},
              {"id": 502, "subject_id": 10, "subject_name": "Алгебра", "start_at": "${today}T09:30:00+03:00", "finish_at": "${today}T10:15:00+03:00", "is_missed_lesson": false}
            ]
            """.trimIndent()
        ).jsonArray
        val attendanceApi = Json.parseToJsonElement(
            """
            [
              {
                "date": "$tomorrow",
                "notified": true,
                "description": "По заявлению родителей",
                "lessons": [{"schedule_item_id": 601, "subject_id": 10, "subject_name": "Алгебра", "notified": true}]
              }
            ]
            """.trimIndent()
        ).jsonArray
        val visits = Json.parseToJsonElement(
            """[{"date": "$today", "status": "UNRECOGNIZED_STATUS"}]"""
        ).jsonArray

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            eventsArray = events,
            visitsArray = visits,
            attendanceArray = attendanceApi
        )
        // Unknown visits status must NOT silently become PRESENT!
        assertTrue(bundle.attendance.none { it.status == AttendanceStatus.PRESENT })
        val missed = bundle.attendance.first { it.externalId == "ev-abs-501" }
        assertEquals(AttendanceStatus.ABSENT, missed.status)
        assertFalse(missed.isPlanned)
        assertEquals("501", missed.lessonExternalId)
        assertFalse("absence_reason_id=0 must not be labeled excused", missed.reason.contains("Уважительная"))
        val planned = bundle.attendance.first { it.status == AttendanceStatus.PLANNED }
        assertTrue(planned.isPlanned)
        assertEquals("601", planned.lessonExternalId)

        // Retracted absence inside fetched schedule window must appear in removedAttendanceIds.
        val account = DiaryAccountEntity("acc-1", "local", "mesh", "101", "Тест", active = true)
        val staleMissed = AttendanceRecordEntity(
            id = "stale-1", accountId = "acc-1", ownerKey = "local",
            externalId = "ev-abs-999", epochDay = today.toEpochDay(),
            status = AttendanceStatus.ABSENT.name, source = "event_missed"
        )
        val merged = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle.copy(scheduleWindow = DiaryDateRange(today, today, scheduleOnly = true)),
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = listOf(staleMissed),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        assertEquals(listOf("stale-1"), merged.removedAttendanceIds)

        // Exact lesson matching on double lessons of the same subject.
        val l1 = LessonEntity("local-1", "subj-alg", today.dayOfWeek.value, 1, startMinute = 510, endMinute = 555)
        val l2 = LessonEntity("local-2", "subj-alg", today.dayOfWeek.value, 2, startMinute = 570, endMinute = 615)
        val row1 = TimedLesson(l1, 510, 555, null)
        val row2 = TimedLesson(l2, 570, 615, null)
        val links = listOf(
            JournalLinkRow("acc-1", "local", "lesson", "local-1", "501"),
            JournalLinkRow("acc-1", "local", "lesson", "local-2", "502")
        )
        val absRec = AttendanceRecordEntity(
            id = "a1", accountId = "acc-1", ownerKey = "local",
            externalId = "ev-abs-501", epochDay = today.toEpochDay(),
            subjectId = "subj-alg", status = AttendanceStatus.ABSENT.name,
            lessonExternalId = "501", source = "event_missed"
        )
        assertNotNull(findLessonAbsence(listOf(absRec), links, row1, today, listOf(row1, row2)))
        assertNull("Double lesson #2 must not inherit absence from lesson #1", findLessonAbsence(listOf(absRec), links, row2, today, listOf(row1, row2)))
    }

    @Test
    fun homeworkFallbackIdsAreStableAcrossReorderingAndNotificationEntriesHaveStableKeys() {
        val hwA = """{"subject_id": 10, "subject_name": "Алгебра", "date_prepared_for": "2026-12-24", "description": "№ 101"}"""
        val hwB = """{"subject_id": 20, "subject_name": "Физика", "date_prepared_for": "2026-12-24", "description": "§ 5"}"""
        val b1 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            homeworksArray = Json.parseToJsonElement("[$hwA,$hwB]").jsonArray
        )
        val b2 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            homeworksArray = Json.parseToJsonElement("[$hwB,$hwA]").jsonArray
        )
        assertEquals(b1.homework.map { it.externalId }.toSet(), b2.homework.map { it.externalId }.toSet())
        val account = DiaryAccountEntity("acc-1", "local", "mesh", "101", "Тест", active = true)
        val merged = DiaryBundleMerger.merge(
            account = account, bundle = b1, current = SchoolData(),
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList()
        )
        assertEquals(2, merged.outcome.newHomeworkEntries.size)
        assertTrue(merged.outcome.newHomeworkEntries.all { it.first.startsWith("diary_hw:acc-1:hw-h-") })
    }
}
