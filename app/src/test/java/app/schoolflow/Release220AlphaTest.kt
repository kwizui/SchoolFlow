package app.schoolflow

import androidx.compose.ui.graphics.Color
import app.schoolflow.ai.AiMode
import app.schoolflow.ai.AiSettingsState
import app.schoolflow.ai.ModelRegistry
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.domain.*
import app.schoolflow.ui.amoledColors
import app.schoolflow.ui.grade
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class Release220AlphaTest {

    @Test
    fun versionIs220Alpha() {
        assertTrue(BuildConfig.VERSION_CODE >= 59)
        assertTrue(BuildConfig.VERSION_NAME.startsWith("2."))
    }

    @Test
    fun homeworkBinaryCompatibilityAndStatusCollapse() {
        val today = LocalDate.of(2026, 12, 22).toEpochDay()
        val doneLegacy = HomeworkEntity("h1", "s1", "Т", dueDay = today + 1, done = false, status = TaskStatus.DONE)
        assertTrue(doneLegacy.isCompleted)
        assertEquals(TaskDisplayStatus.DONE, doneLegacy.effectiveStatus(today))

        val inProgressLegacy = HomeworkEntity("h2", "s1", "Т", dueDay = today + 1, done = false, status = TaskStatus.IN_PROGRESS)
        assertFalse(inProgressLegacy.isCompleted)
        assertEquals(TaskDisplayStatus.NOT_STARTED, inProgressLegacy.effectiveStatus(today))

        val overdueInProgress = inProgressLegacy.copy(dueDay = today - 2)
        assertFalse(overdueInProgress.isCompleted)
        assertEquals(TaskDisplayStatus.OVERDUE, overdueInProgress.effectiveStatus(today))
    }

    @Test
    fun diaryMergerPreservesLocalBinaryHomeworkOverrideAcrossSyncs() {
        val today = LocalDate.of(2026, 12, 22)
        val dueIso = today.plusDays(1).toString()
        val account = DiaryAccountEntity(
            id = "acc-mesh", ownerKey = "local", providerId = "mesh",
            externalStudentId = "1001", displayName = "Тест", active = true
        )
        val subj = SubjectEntity(id = "sub-math", name = "Алгебра")
        val hwDoneLocal = HomeworkEntity(
            id = "hw-1", subjectId = subj.id, text = "Упр 1", dueDay = today.plusDays(1).toEpochDay(),
            done = true, status = TaskStatus.DONE, sourceHash = LOCAL_HOMEWORK_DONE
        )
        val hwUndoneLocal = HomeworkEntity(
            id = "hw-2", subjectId = subj.id, text = "Упр 2", dueDay = today.plusDays(1).toEpochDay(),
            done = false, status = TaskStatus.NOT_STARTED, sourceHash = LOCAL_HOMEWORK_UNDONE
        )
        val links = listOf(
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "local", providerId = "mesh", entityType = "subject", externalId = "1", localEntityId = subj.id, contentHash = "h-s"),
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "local", providerId = "mesh", entityType = "homework", externalId = "ext-1", localEntityId = hwDoneLocal.id, contentHash = "h-1"),
            ExternalEntityLinkEntity(accountId = account.id, ownerKey = "local", providerId = "mesh", entityType = "homework", externalId = "ext-2", localEntityId = hwUndoneLocal.id, contentHash = "h-2")
        )
        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("1001", "Иван", "10А", "Школа"),
            subjects = listOf(ExternalSubject("1", "Алгебра")),
            homework = listOf(
                ExternalHomework("ext-1", "1", "Алгебра", "Упр 1", dueDateIso = dueIso, isDone = false, doneKnown = true),
                ExternalHomework("ext-2", "1", "Алгебра", "Упр 2", dueDateIso = dueIso, isDone = true, doneKnown = true)
            )
        )
        val merged = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = SchoolData(subjects = listOf(subj), homework = listOf(hwDoneLocal, hwUndoneLocal)),
            initialLinks = links,
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val merged1 = merged.nextData.homework.first { it.id == "hw-1" }
        val merged2 = merged.nextData.homework.first { it.id == "hw-2" }
        assertTrue("Local done=true override must survive MЭШ sync", merged1.done)
        assertEquals(LOCAL_HOMEWORK_DONE, merged1.sourceHash)
        assertFalse("Local done=false override must survive MЭШ sync", merged2.done)
        assertEquals(LOCAL_HOMEWORK_UNDONE, merged2.sourceHash)
    }

    @Test
    fun performanceDynamicsComputesWeightedCumulativePerPeriodAndHandlesEdgeCases() {
        val yearStart = LocalDate.of(2026, 9, 1)
        val p1End = LocalDate.of(2026, 11, 30)
        val p2Start = LocalDate.of(2026, 12, 1)
        val today = LocalDate.of(2026, 12, 22)
        val year = AcademicYearEntity("y1", yearStart.toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val p1 = AcademicPeriodEntity("p1", "y1", PeriodKind.TRIMESTER, "1 триместр", yearStart.toEpochDay(), p1End.toEpochDay(), orderIndex = 1)
        val p2 = AcademicPeriodEntity("p2", "y1", PeriodKind.TRIMESTER, "2 триместр", p2Start.toEpochDay(), LocalDate.of(2027, 2, 28).toEpochDay(), orderIndex = 2)
        val data = SchoolData(years = listOf(year), periods = listOf(p1, p2))

        val marks = listOf(
            // Period 1
            GradeEntity("g1", "m", 3, weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 9, 10).toEpochDay(), periodId = "p1"),
            GradeEntity("g2", "m", 5, weight = 2.0, typeId = "exam", epochDay = LocalDate.of(2026, 10, 15).toEpochDay(), periodId = "p1"),
            // Duplicate ID should be ignored
            GradeEntity("g2", "m", 2, weight = 5.0, typeId = "exam", epochDay = LocalDate.of(2026, 10, 15).toEpochDay(), periodId = "p1"),
            // Non-numeric / letter mark should be excluded
            GradeEntity("g-letter", "m", 0, textValue = "Н", weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 10, 20).toEpochDay(), periodId = "p1"),
            // Invalid weight & unknown date excluded
            GradeEntity("g-zero-w", "m", 2, weight = 0.0, typeId = "answer", epochDay = LocalDate.of(2026, 10, 21).toEpochDay(), periodId = "p1"),
            GradeEntity("g-nodate", "m", 2, weight = 1.0, typeId = "answer", epochDay = UNKNOWN_GRADE_EPOCH_DAY, periodId = "p1"),
            // Period 2 (earlier than 30-day window + inside 30-day window)
            GradeEntity("g3", "m", 4, weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 11, 20).toEpochDay(), periodId = "p2"),
            GradeEntity("g4", "m", 5, weight = 2.0, typeId = "exam", epochDay = LocalDate.of(2026, 12, 10).toEpochDay(), periodId = "p2")
        )

        val yearModel = data.computePerformanceDynamics(marks, listOf(p1, p2), today, DynamicsRange.YEAR, weighted = true)
        assertTrue(yearModel.yearAvailable)
        assertEquals(2, yearModel.series.size)
        // Period 1: g1=3 (w=1) -> 3.00; g2=5 (w=2) -> (3 + 10) / 3 = 4.3333
        assertEquals(2, yearModel.series[0].points.size)
        assertEquals(3.0, yearModel.series[0].points[0].value, 1e-6)
        assertEquals(13.0 / 3.0, yearModel.series[0].points[1].value, 1e-6)
        // Period 2 resets cleanly: g3=4 (w=1) -> 4.00; g4=5 (w=2) -> (4 + 10) / 3 = 4.6667
        assertEquals(2, yearModel.series[1].points.size)
        assertEquals(4.0, yearModel.series[1].points[0].value, 1e-6)
        assertEquals(14.0 / 3.0, yearModel.series[1].points[1].value, 1e-6)

        // Month mode shows ONLY points in last 30 days, preserving cumulative weighted average from Period 2 start!
        val monthModel = data.computePerformanceDynamics(marks, listOf(p1, p2), today, DynamicsRange.MONTH, weighted = true)
        assertEquals(1, monthModel.series.size)
        assertEquals(1, monthModel.allPoints.size)
        assertEquals(LocalDate.of(2026, 12, 10).toEpochDay(), monthModel.allPoints.single().epochDay)
        assertEquals(14.0 / 3.0, monthModel.allPoints.single().value, 1e-6)

        // Period 1 alone still makes YEAR toggle available
        val p1OnlyData = SchoolData(years = listOf(year), periods = listOf(p1))
        val p1Year = p1OnlyData.computePerformanceDynamics(marks.take(1), listOf(p1), LocalDate.of(2026, 9, 15), DynamicsRange.YEAR, weighted = true)
        assertTrue(p1Year.yearAvailable)
        assertEquals(1, p1Year.allPoints.size)

        // Empty marks produce zero points (never fake points)
        val emptyModel = data.computePerformanceDynamics(emptyList(), listOf(p1, p2), today, DynamicsRange.MONTH, weighted = true)
        assertTrue(emptyModel.allPoints.isEmpty())
    }

    @Test
    fun octoDiaryParserAndMergerResolveMarkTeacherWithoutGuessingConflictingTeachers() {
        val dateIso = "2026-12-10"
        val responseJson = mapOf(
            "events" to """
                {"response":[
                    {
                        "id": 1001,
                        "subject_id": 10,
                        "subject_name": "Физика",
                        "start_at": "2026-12-10T09:00:00",
                        "finish_at": "2026-12-10T09:45:00",
                        "is_teacher_replaced": true,
                        "replacement_teacher": {"id": 55, "last_name": "Соколова", "first_name": "Ольга", "middle_name": "Петровна"}
                    },
                    {
                        "id": 2001,
                        "subject_id": 20,
                        "subject_name": "Английский язык",
                        "start_at": "2026-12-10T10:00:00",
                        "finish_at": "2026-12-10T10:45:00",
                        "teacher": {"id": 71, "last_name": "Иванов", "first_name": "Пётр"}
                    },
                    {
                        "id": 2002,
                        "subject_id": 20,
                        "subject_name": "Английский язык",
                        "start_at": "2026-12-10T11:00:00",
                        "finish_at": "2026-12-10T11:45:00",
                        "teacher": {"id": 72, "last_name": "Петрова", "first_name": "Анна"}
                    }
                ]}
            """.trimIndent(),
            "marks" to """
                {"payload":[
                    {"id": 9001, "subject_id": 10, "subject_name": "Физика", "value": 5, "date": "$dateIso", "lesson_id": 1001},
                    {"id": 9002, "subject_id": 10, "subject_name": "Физика", "value": 4, "date": "$dateIso", "teacher_id": 55},
                    {"id": 9003, "subject_id": 20, "subject_name": "Английский язык", "value": 5, "date": "$dateIso"}
                ]}
            """.trimIndent()
        )
        val eventsArr = Json.parseToJsonElement(responseJson.getValue("events")).jsonObject.getValue("response").jsonArray
        val marksArr = Json.parseToJsonElement(responseJson.getValue("marks")).jsonObject.getValue("payload").jsonArray
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("1001", "Иван", "10А", "Школа"),
            eventsArray = eventsArr,
            marksArray = marksArr
        )
        val m1 = bundle.grades.first { it.externalId == "9001" }
        val m2 = bundle.grades.first { it.externalId == "9002" }
        val m3 = bundle.grades.first { it.externalId == "9003" }
        assertEquals("Соколова Ольга Петровна", m1.teacherName)
        assertEquals("1001", m1.lessonExternalId)
        assertEquals("Соколова Ольга Петровна", m2.teacherName)
        assertTrue("Conflicting same-day teachers without lesson_id must stay blank", m3.teacherName.isNullOrBlank())

        // Merger links lessonId instead of hardcoding null and preserves substitute teacher
        val account = DiaryAccountEntity(
            id = "acc-1", ownerKey = "local", providerId = "mesh",
            externalStudentId = "1001", displayName = "Тест", active = true
        )
        val merged = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val physGrade = merged.nextData.grades.first { it.teacherName == "Соколова Ольга Петровна" && it.value == 5 }
        assertNotNull("Merged grade should retain linked lessonId", physGrade.lessonId)
        val engGrade = merged.nextData.grades.first { it.subjectId == merged.nextData.subjects.first { s -> s.name == "Английский язык" }.id }
        assertNull("Unknown/conflicting teacher must resolve to null so UI hides the field", resolveGradeTeacher(merged.nextData, engGrade, readOnly = true))
        assertEquals("Соколова Ольга Петровна", resolveGradeTeacher(merged.nextData, physGrade, readOnly = true))
    }

    @Test
    fun localModelsRemovedAndLegacyPreferencesCoercedToCloud() {
        val legacyLocal = AiSettingsState(selectedMode = AiMode.LOCAL)
        assertEquals(AiMode.CLOUD, legacyLocal.effectiveMode)
        assertTrue(ModelRegistry.cloudProfiles.isNotEmpty())
        assertTrue(ModelRegistry.cloudProfiles.all { it.id.isNotBlank() })
    }

    @Test
    fun amoledPaletteUsesStrictBlackAndUnifiedGradeColors() {
        assertEquals(Color.Black, amoledColors.background)
        assertEquals(amoledColors.red, amoledColors.grade(2))
        assertEquals(amoledColors.amber, amoledColors.grade(3))
        assertEquals(amoledColors.green, amoledColors.grade(4))
        assertEquals(amoledColors.green, amoledColors.grade(5))
    }
}
