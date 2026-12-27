package app.schoolflow

import app.schoolflow.data.AttendanceRecordEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.AttendanceStatus
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.ExternalAttendance
import app.schoolflow.diary.ExternalGrade
import app.schoolflow.diary.ExternalHomework
import app.schoolflow.diary.ExternalLesson
import app.schoolflow.diary.ExternalPeriodGrade
import app.schoolflow.diary.ExternalStudyMaterial
import app.schoolflow.diary.ExternalSubject
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.domain.validate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiaryBundleMergerTest {

    private fun testAccount(ownerKey: String = "user:42") = DiaryAccountEntity(
        id = "acc-mesh-1",
        ownerKey = ownerKey,
        providerId = DiaryProviderId.MESH.wireId,
        externalStudentId = "stu-1",
        displayName = "Тест Ученик",
        regionLabel = "Москва"
    )

    @Test
    fun mergeDeduplicatesSubjectCatalogAliasesAndManualSubjectsWithoutValidationError() {
        val account = testAccount()
        val existingManual = SchoolData(
            subjects = listOf(
                SubjectEntity(id = "manual-pe", name = "Физкультура", color = 0, icon = "book", catalogId = null),
                SubjectEntity(id = "manual-eng", name = "Английский язык", color = 0, icon = "book", catalogId = null)
            )
        )
        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("stu-1", "Иван Иванов", "10А", "Школа №1"),
            subjects = listOf(
                ExternalSubject("s1", "Физическая культура"),
                ExternalSubject("s2", "Физкультура"),
                ExternalSubject("s3", "Иностранный язык"),
                ExternalSubject("s4", "Английский язык"),
                ExternalSubject("s5", "Информатика и ИКТ"),
                ExternalSubject("s6", "Информатика"),
                ExternalSubject("s7", "Изобразительное искусство"),
                ExternalSubject("s8", "ИЗО"),
                ExternalSubject("s9", "Основы безопасности жизнедеятельности"),
                ExternalSubject("s10", "ОБЖ"),
                ExternalSubject("s11", "Труд"),
                ExternalSubject("s12", "Труды")
            ),
            lessons = listOf(
                ExternalLesson("l1", "s1", "Физическая культура", "2026-12-14", 1, 1, 510, 555),
                ExternalLesson("l2", "s3", "Иностранный язык", "2026-12-14", 1, 2, 565, 610),
                ExternalLesson("l3", "s5", "Информатика и ИКТ", "2026-12-14", 1, 3, 620, 665)
            ),
            grades = listOf(
                ExternalGrade("g1", "s1", "Физическая культура", 5, 1.0, "2026-12-10", "answer"),
                ExternalGrade("g2", "s2", "Физкультура", 4, 2.0, "2026-12-11", "exam"),
                ExternalGrade("g3", "s3", "Иностранный язык", 5, 1.0, "2026-12-12", "answer"),
                ExternalGrade("g4", "s6", "Информатика", 5, 1.5, "2026-12-12", "test")
            ),
            homework = listOf(
                ExternalHomework("hw1", "s1", "Физическая культура", "Кросс 2 км", "", "2026-12-15", false, false),
                ExternalHomework("hw2", "s5", "Информатика и ИКТ", "Решить задачи", "", "2026-12-16", false, true)
            )
        )

        val result = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = existingManual,
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList(),
            now = 1_766_200_000_000L
        )

        // Must strictly pass SchoolData.validate() (no duplicate names or broken FKs!)
        result.nextData.validate()

        // Manual subjects must be reused, not duplicated!
        val lowerNames = result.nextData.subjects.map { it.name.trim().lowercase() }
        assertEquals(lowerNames.size, lowerNames.distinct().size)
        assertTrue(result.nextData.grades.filter { it.subjectId == "manual-pe" }.size == 2)
        assertTrue(result.nextData.grades.any { it.subjectId == "manual-eng" })

        // Zero duplicate (accountId, entityType, externalId) link rows!
        val linkKeys = result.links.map { Triple(it.accountId, it.entityType, it.externalId) }
        assertEquals(linkKeys.size, linkKeys.distinct().size)
    }

    @Test
    fun mergeHandlesPathologicalPayloadsStaleOwnersAndIdempotentResync() {
        val account = testAccount(ownerKey = "user:42")
        val longName = "Очень длинное название учебного модуля " + "А".repeat(250)
        val futureClock = 2_000_000_000_000L
        val now = 1_766_200_000_000L

        val initial = SchoolData(
            subjects = listOf(SubjectEntity(id = "alg-1", name = "Алгебра", color = 9, icon = "subject_algebra", catalogId = "algebra")),
            grades = listOf(
                GradeEntity(
                    id = "g-skew",
                    subjectId = "alg-1",
                    value = 4,
                    weight = 1.0,
                    typeId = "answer",
                    epochDay = 20_790L,
                    createdAt = futureClock,
                    updatedAt = futureClock
                )
            )
        )
        val staleAttendance = listOf(
            AttendanceRecordEntity(
                id = "att-old-id",
                accountId = account.id,
                ownerKey = "local",
                externalId = "att-1",
                epochDay = 20_790L,
                status = AttendanceStatus.PRESENT.name
            )
        )
        val staleFinals = listOf(
            PeriodFinalGradeEntity(
                id = "fin-old-id",
                accountId = account.id,
                ownerKey = "local",
                externalId = "pg-1",
                subjectId = "alg-1",
                subjectName = "Алгебра",
                periodName = "1 четверть",
                periodKind = PeriodGradeKind.QUARTER.name
            )
        )
        val staleMaterials = listOf(
            StudyMaterialEntity(
                id = "mat-old-id",
                accountId = account.id,
                ownerKey = "local",
                externalId = "mat-1",
                title = "Старый материал",
                materialType = StudyMaterialType.CDZ.name
            )
        )

        val crowdedLessons = (0 until 15).map { idx ->
            ExternalLesson(
                externalId = if (idx == 2) "dup-l" else "l-$idx",
                subjectExternalId = "alg-ext",
                subjectName = "Алгебра",
                dateIso = "2026-12-14",
                weekday = 1,
                position = idx + 1,
                startMinute = 500 + idx * 50,
                endMinute = 545 + idx * 50
            )
        } + listOf(
            // Overlapping lesson, duplicate externalId, out-of-range times, invalid weekday
            ExternalLesson("dup-l", "alg-ext", "Алгебра", "2026-12-14", 1, 1, 500, 545),
            ExternalLesson("l-overlap", "alg-ext", "Алгебра", "2026-12-14", 1, 2, 510, 560),
            ExternalLesson("l-late", "alg-ext", "Алгебра", "2026-12-15", 2, 1, 1440, 1500),
            ExternalLesson("l-bad-day", "alg-ext", "Алгебра", "2026-12-15", 8, 1, 500, 545)
        )

        val bundle = DiarySyncBundle(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("stu-1", "Максим", "11А", "Школа №2"),
            subjects = listOf(
                ExternalSubject("long-sub", longName),
                ExternalSubject("long-sub", longName),
                ExternalSubject("alg-ext", "Алгебра")
            ),
            lessons = crowdedLessons,
            grades = listOf(
                ExternalGrade("g-nan", "long-sub", longName, 5, Double.NaN, "1800-01-01", "unknown_type"),
                ExternalGrade("g-neg", "alg-ext", "Алгебра", 4, -3.0, "2500-12-31", "exam"),
                ExternalGrade("g-bad-date", "alg-ext", "Алгебра", 5, 1.0, "not-a-date", "answer"),
                ExternalGrade("g-nan", "long-sub", longName, 5, Double.NaN, "1800-01-01", "unknown_type")
            ),
            homework = listOf(
                ExternalHomework("hw-blank", "alg-ext", "Алгебра", "   ", "", "2500-01-01", false, true),
                ExternalHomework("hw-blank", "alg-ext", "Алгебра", "   ", "", "2500-01-01", false, true)
            ),
            materials = listOf(
                ExternalStudyMaterial("mat-1", "alg-ext", "Алгебра", homeworkExternalId = "missing-hw", title = "Новый материал", materialType = StudyMaterialType.CDZ),
                ExternalStudyMaterial("mat-1", "alg-ext", "Алгебра", homeworkExternalId = "missing-hw", title = "Новый материал", materialType = StudyMaterialType.CDZ)
            ),
            attendance = listOf(
                ExternalAttendance("att-1", "2026-12-14", status = AttendanceStatus.LATE),
                ExternalAttendance("att-1", "2026-12-14", status = AttendanceStatus.LATE)
            ),
            periodFinalGrades = listOf(
                ExternalPeriodGrade("pg-1", "alg-ext", "Алгебра", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 4.9),
                ExternalPeriodGrade("pg-1", "alg-ext", "Алгебра", "1 четверть", PeriodGradeKind.QUARTER, gradeValue = 5, weightedAverage = 4.9)
            )
        )

        val first = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = initial,
            initialLinks = emptyList(),
            existingAttendanceRows = staleAttendance,
            existingFinalRows = staleFinals,
            existingMaterialRows = staleMaterials,
            now = now
        )

        first.nextData.validate()
        // Stale ownerKey rows must keep their original PK id (never create a duplicate secondary-index insert!)
        assertEquals("att-old-id", first.attendance.single().id)
        assertEquals("user:42", first.attendance.single().ownerKey)
        assertEquals("fin-old-id", first.periodFinalGrades.single().id)
        assertEquals("mat-old-id", first.studyMaterials.single().id)
        assertEquals(null, first.studyMaterials.single().homeworkId)

        // Idempotent second sync skips unchanged grades/homework and still passes validate()
        val second = DiaryBundleMerger.merge(
            account = account,
            bundle = bundle,
            current = first.nextData,
            initialLinks = first.links,
            existingAttendanceRows = first.attendance,
            existingFinalRows = first.periodFinalGrades,
            existingMaterialRows = first.studyMaterials,
            now = now + 10_000L
        )
        second.nextData.validate()
        assertEquals(0, second.outcome.gradesAdded)
        assertEquals(0, second.outcome.homeworkAdded)
        assertTrue(second.outcome.unchangedSkipped >= 4)
    }

    @Test
    fun parserToMergerPipelineProducesValidatedSchoolDataForRealisticMeshJson() {
        val raw = """
            {
              "profile": {
                "profile": {"id": 100},
                "children": [{"id": 200, "first_name": "Артём", "last_name": "Соколов", "class_name": "9А"}]
              },
              "events": [
                {"id": "e1", "subject_id": 1, "subject_name": "Физическая культура", "start_at": "2026-12-14T08:30:00+03:00", "finish_at": "2026-12-14T09:15:00+03:00", "marks": [{"id": "m1", "value": "5.", "weight": 1}]},
                {"id": "e2", "subject_id": 2, "subject_name": "Физкультура", "start_at": "2026-12-14T09:25:00+03:00", "finish_at": "2026-12-14T10:10:00+03:00", "homework": {"id": "hw-e2", "description": "Форма"}}
              ],
              "marks": [
                {"id": "m2", "subject_id": 3, "subject_name": "Информатика и ИКТ", "value": "4*", "weight": 2, "date": "2026-12-12"}
              ],
              "subject_marks": [
                {"subject_id": 4, "subject_name": "Информатика", "year_mark": "5", "average_by_all": "4,75"}
              ],
              "homeworks": [
                {"homework_entry_student_id": "h1", "subject_id": 4, "subject_name": "Информатика", "description": "Тест", "date": "2026-12-16"}
              ]
            }
        """.trimIndent()
        val parsed = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        val merged = DiaryBundleMerger.merge(
            account = testAccount(),
            bundle = parsed,
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList(),
            now = 1_766_200_000_000L
        )
        merged.nextData.validate()
        assertEquals(2, merged.nextData.subjects.size)
        assertEquals(2, merged.nextData.lessons.size)
        assertEquals(2, merged.nextData.grades.size)
        assertEquals(2, merged.nextData.homework.size)
        val linkKeys = merged.links.map { Triple(it.accountId, it.entityType, it.externalId) }
        assertEquals(linkKeys.size, linkKeys.distinct().size)
    }
}
