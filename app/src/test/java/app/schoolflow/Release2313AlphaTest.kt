package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LOCAL_HOMEWORK_DONE
import app.schoolflow.data.LOCAL_HOMEWORK_UNDONE
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.ScheduleOverrideEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.ExternalGrade
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.domain.DynamicsRange
import app.schoolflow.domain.average
import app.schoolflow.domain.computePerformanceDynamics
import app.schoolflow.domain.resolveGradeTeacher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate

class Release2313AlphaTest {

    @Test
    fun versionIs2313Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun resolveGradeTeacherSupportsPastLinkedLessonsAndNonNumericGradesWithoutSubjectGuessing() {
        val pastDate = LocalDate.of(2026, 10, 12)
        val today = LocalDate.of(2026, 12, 22)
        val math = SubjectEntity(id = "math", name = "Алгебра")
        val eng = SubjectEntity(id = "eng", name = "Английский язык")
        val linkedPastLesson = LessonEntity(
            id = "l-past-math",
            subjectId = math.id,
            weekday = pastDate.dayOfWeek.value,
            position = 1,
            teacher = "Иванова Елена Сергеевна",
            overrideId = null,
            startMinute = 510,
            endMinute = 555
        )
        val engLessonA = LessonEntity(
            id = "l-eng-a",
            subjectId = eng.id,
            weekday = pastDate.dayOfWeek.value,
            position = 2,
            teacher = "Смирнова А.А.",
            overrideId = null,
            startMinute = 570,
            endMinute = 615
        )
        val engLessonB = LessonEntity(
            id = "l-eng-b",
            subjectId = eng.id,
            weekday = pastDate.dayOfWeek.value,
            position = 3,
            teacher = "Петров В.В.",
            overrideId = null,
            startMinute = 630,
            endMinute = 675
        )
        val nvLinkedGrade = GradeEntity(
            id = "g-nv",
            subjectId = math.id,
            value = 0,
            weight = 1.0,
            textValue = "НВ",
            typeId = "answer",
            epochDay = pastDate.toEpochDay(),
            teacherName = null,
            lessonId = linkedPastLesson.id
        )
        val smDirectGrade = GradeEntity(
            id = "g-sm",
            subjectId = eng.id,
            value = 0,
            weight = 1.0,
            textValue = "СМ",
            typeId = "answer",
            epochDay = pastDate.toEpochDay(),
            teacherName = "Козлова М.И."
        )
        val unlinkedConflicting = GradeEntity(
            id = "g-ambig",
            subjectId = eng.id,
            value = 5,
            weight = 1.0,
            typeId = "answer",
            epochDay = pastDate.toEpochDay(),
            teacherName = null,
            lessonId = null
        )
        val unlinkedPastTemplateOnly = GradeEntity(
            id = "g-template",
            subjectId = math.id,
            value = 4,
            weight = 1.0,
            typeId = "answer",
            epochDay = pastDate.toEpochDay(),
            teacherName = null,
            lessonId = null
        )
        val data = SchoolData(
            subjects = listOf(math, eng),
            lessons = listOf(linkedPastLesson, engLessonA, engLessonB),
            overrides = listOf(ScheduleOverrideEntity("today-ovr", today.toEpochDay(), dayOff = false)),
            grades = listOf(nvLinkedGrade, smDirectGrade, unlinkedConflicting, unlinkedPastTemplateOnly)
        )
        assertEquals("Иванова Елена Сергеевна", resolveGradeTeacher(data, nvLinkedGrade, readOnly = true))
        assertEquals("Козлова М.И.", resolveGradeTeacher(data, smDirectGrade, readOnly = true))
        assertNull(resolveGradeTeacher(data, unlinkedConflicting, readOnly = true))
        assertNull("Unlinked past template-only grade must not guess historical teacher", resolveGradeTeacher(data, unlinkedPastTemplateOnly, readOnly = true))
    }

    @Test
    fun mergerPreservesLongTeacherCommentsAndNeverOverwritesWithBlankAndGpaIgnoresStatuses() {
        val longComment = "Подробный разбор контрольной работы по теме логарифмы. ".repeat(14).trim() + " Итоговая рекомендация."
        assertTrue(longComment.length > 600)
        val account = DiaryAccountEntity(
            id = "acc-1", ownerKey = "local", providerId = DiaryProviderId.MESH.wireId,
            externalStudentId = "101", displayName = "Тест", active = true
        )
        val firstBundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            liveGradeFeed = true,
            grades = listOf(
                ExternalGrade(
                    externalId = "m-1", subjectExternalId = "alg", subjectName = "Алгебра",
                    value = 0, textValue = "НВ", dateIso = "2026-12-10",
                    comment = longComment, teacherName = "Соколова О.П."
                ),
                ExternalGrade(
                    externalId = "m-2", subjectExternalId = "alg", subjectName = "Алгебра",
                    value = 5, dateIso = "2026-12-11"
                ),
                ExternalGrade(
                    externalId = "m-3", subjectExternalId = "alg", subjectName = "Алгебра",
                    value = 4, dateIso = "2026-12-12"
                ),
                ExternalGrade(
                    externalId = "m-4", subjectExternalId = "alg", subjectName = "Алгебра",
                    value = 0, textValue = "СМ", dateIso = "2026-12-13"
                )
            )
        )
        val merged1 = DiaryBundleMerger.merge(
            account = account, bundle = firstBundle, current = SchoolData(),
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList()
        )
        val savedNv = merged1.nextData.grades.first { it.textValue == "НВ" }
        assertEquals(longComment, savedNv.comment)
        assertEquals(4.5, merged1.nextData.average(merged1.nextData.grades)!!, 0.001)
        val dynamics = merged1.nextData.computePerformanceDynamics(
            subjectGrades = merged1.nextData.grades,
            orderedPeriods = emptyList(),
            today = LocalDate.of(2026, 12, 22),
            range = DynamicsRange.MONTH,
            weighted = false
        )
        assertEquals(2, dynamics.series.sumOf { it.points.size })

        // Follow-up live summary feed omits comment & teacher -> must NOT wipe existing valid values.
        val sparseRefresh = firstBundle.copy(
            grades = listOf(
                ExternalGrade(
                    externalId = "m-1", subjectExternalId = "alg", subjectName = "Алгебра",
                    value = 0, textValue = "НВ", dateIso = "2026-12-10",
                    comment = "", teacherName = null
                )
            )
        )
        val merged2 = DiaryBundleMerger.merge(
            account = account, bundle = sparseRefresh, current = merged1.nextData,
            initialLinks = merged1.links, existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList()
        )
        val refreshedNv = merged2.nextData.grades.first { it.id == savedNv.id }
        assertEquals(longComment, refreshedNv.comment)
        assertEquals("Соколова О.П.", refreshedNv.teacherName)
    }

    @Test
    fun parserDetectsDigitalFlagsAndPreservesSummaryMaterialsDuringDedup() {
        val eventsJson = Json.parseToJsonElement(
            """
            {"response":[
              {"id":100,"subject_id":7,"subject_name":"Вероятность и статистика",
               "start_at":"2026-12-22T09:00:00","finish_at":"2026-12-22T09:45:00",
               "homework":{"description":"выполнить ЦДЗ","materials":[{"uuid":"mat-sum-7","title":"Статистика ЦДЗ","type":"test","urls":["https://uchebnik.mos.ru/exam/challenge/7001"]}]}}
            ]}
            """.trimIndent()
        ).jsonObject.getValue("response").jsonArray
        val hwJson = Json.parseToJsonElement(
            """
            {"payload":[
              {"homework_entry_student_id":999,"subject_id":7,"subject_name":"Вероятность и статистика",
               "homework":"выполнить ЦДЗ","date_prepared_for":"2026-12-22",
               "has_digital_homework":true,"materials":[]}
            ]}
            """.trimIndent()
        ).jsonObject.getValue("payload").jsonArray

        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("101", "Тест", "10А", "Школа"),
            eventsArray = eventsJson,
            homeworksArray = hwJson
        )
        assertEquals(1, bundle.homework.size)
        val hw = bundle.homework.single()
        assertTrue(hw.isDigitalCdz)
        assertTrue("Summary material must survive standalone homework dedup", hw.materials.any { it.url.contains("7001") })

        val account = DiaryAccountEntity(
            id = "acc-1", ownerKey = "local", providerId = DiaryProviderId.MESH.wireId,
            externalStudentId = "101", displayName = "Тест", active = true
        )
        val merged = DiaryBundleMerger.merge(
            account = account, bundle = bundle, current = SchoolData(),
            initialLinks = emptyList(), existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(), existingMaterialRows = emptyList()
        )
        val mergedHw = merged.nextData.homework.single()
        assertEquals("digital_homework", mergedHw.diaryActivityKind)
        val tempDir = Files.createTempDirectory("cdz2313").toFile()
        try {
            val repo = DigitalAssignmentRepository(tempDir, DefaultDigitalAssignmentDataSource())
            val grouped = repo.summarizeAllGrouped(merged.nextData, merged.studyMaterials)
            val list = grouped[mergedHw.id].orEmpty()
            assertEquals("Вероятность и статистика ЦДЗ must show even without 'N вопросов' text", 1, list.size)
            assertEquals(DigitalSourceKind.MESH_LIVE, list.first().sourceKind)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mapperShowsAssignedAndStructuredMeshTasksAndExposesOfficialOriginalFallbackSeparately() {
        val hw = HomeworkEntity(
            id = "hw-prob", subjectId = "prob", dueDay = 20450L, text = "выполнить ЦДЗ",
            diaryActivityKind = "digital_homework"
        )
        val assignedNoCount = StudyMaterialEntity(
            id = "m-assigned", accountId = "acc-1", ownerKey = "local", homeworkId = hw.id,
            subjectId = "prob", subjectName = "Вероятность и статистика",
            externalId = "assigned:999:abc", title = "Комбинаторика",
            materialType = StudyMaterialType.CDZ.name, status = "mode:execute",
            url = "https://uchebnik.mos.ru/exam/challenge/88801"
        )
        val fizikon = StudyMaterialEntity(
            id = "m-fiz", accountId = "acc-1", ownerKey = "local", homeworkId = hw.id,
            subjectId = "prob", subjectName = "Вероятность и статистика",
            externalId = "ext-fiz", title = "Облако знаний",
            materialType = StudyMaterialType.CDZ.name, status = "",
            url = "https://education.fizikon.ru/module/42"
        )
        val assignedSummary = DigitalAssignmentMapper.buildSummary(hw, "Вероятность и статистика", listOf(assignedNoCount), null)!!
        assertEquals(DigitalAvailabilityState.UNVERIFIED, assignedSummary.availabilityState)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(assignedSummary))
        assertFalse(DigitalAssignmentMapper.isOfficialOriginalOnly(assignedSummary))

        val fizSummary = DigitalAssignmentMapper.buildSummary(hw, "Вероятность и статистика", listOf(fizikon), null)!!
        assertEquals(DigitalSourceKind.OFFICIAL_LINK_ONLY, fizSummary.sourceKind)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(fizSummary))
        assertTrue(DigitalAssignmentMapper.isOfficialOriginalOnly(fizSummary))

        assertTrue(LOCAL_HOMEWORK_DONE != LOCAL_HOMEWORK_UNDONE)
    }
}
