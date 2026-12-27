package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodFinalGradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.ExternalLesson
import app.schoolflow.domain.GradeForecast
import app.schoolflow.domain.attestationGroupKey
import app.schoolflow.domain.average
import app.schoolflow.domain.calculateGradeForecast
import app.schoolflow.domain.journalSubjectGroups
import app.schoolflow.domain.journalSubjectIds
import app.schoolflow.domain.journalYearChartRange
import app.schoolflow.domain.validate
import app.schoolflow.ui.journalStats
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class Release217AlphaTest {
    private val thresholds = listOf(1.5, 2.5, 3.5, 4.5)
    private fun grade(value: Int, weight: Double = 1.0, subject: String = "math", text: String? = null) =
        GradeEntity(subjectId = subject, value = value, weight = weight, typeId = "answer",
            epochDay = LocalDate.of(2026, 12, 14).toEpochDay(), textValue = text)

    private fun forecast(grades: List<GradeEntity>, target: Double, future: Double? = null, weighted: Boolean = true) =
        calculateGradeForecast(grades, weighted, target, thresholds, future)

    @Test
    fun exactTargetReachedAndEmptyJournalNeedsOnlyOneFutureGrade() {
        val existing = forecast(listOf(grade(4, 2.0), grade(5, 2.0)), 4.5) as GradeForecast.Reached
        assertEquals(4.5, existing.currentAverage, 0.00001)
        val empty = forecast(listOf(grade(0, text = "Зачёт"), grade(3, Double.NaN)), 5.0) as GradeForecast.Achievable
        assertEquals(1.toBigInteger(), empty.plans.single().fives)
        assertEquals(5, empty.resultingGrade)
    }

    @Test
    fun exactFiveIsImpossibleWithAnyLowerGradeAndHasBoundedEstimate() {
        val impossible = forecast(listOf(grade(4, 2.0)), 5.0) as GradeForecast.Impossible
        assertEquals(60, impossible.maxFuture)
        assertEquals(304.0 / 61, impossible.bestAchievable, 0.00001)
    }

    @Test
    fun producesMinimalFivesFoursAndValidMixedAlternatives() {
        val result = forecast(List(4) { grade(2) }, 3.5) as GradeForecast.Achievable
        assertTrue(result.plans.size in 3..4)
        assertEquals(4.toBigInteger(), result.plans.first { it.fours.signum() == 0 }.fives)
        assertEquals(12.toBigInteger(), result.plans.first { it.fives.signum() == 0 }.fours)
        assertTrue(result.plans.any { it.fives.signum() > 0 && it.fours.signum() > 0 })
        assertTrue(result.plans.all { (8 + 5.0 * it.fives.toDouble() + 4.0 * it.fours.toDouble()) / (4 + it.total.toDouble()) >= 3.5 })
        assertEquals(result.plans.sortedBy { it.total }, result.plans)
        assertEquals(3.5, result.projectedAverage, 0.00001)
        assertEquals(4, result.resultingGrade)
    }

    @Test
    fun recomputesFromNewWeightsOrRemovedGradesAndSupportsUnweightedMode() {
        val initial = listOf(grade(3, 3.0), grade(4))
        fun fives(grades: List<GradeEntity>, future: Double? = null, weighted: Boolean = true) =
            (forecast(grades, 4.0, future, weighted) as GradeForecast.Achievable).plans.single().fives
        assertEquals(2.toBigInteger(), fives(initial))
        assertEquals(3.toBigInteger(), fives(initial, 1.0))
        assertEquals(1.toBigInteger(), fives(initial, 3.0))
        assertEquals(1.toBigInteger(), fives(initial, weighted = false))
        assertEquals(1.toBigInteger(), fives(listOf(initial.first().copy(weight = 1.0), initial.last())))
        assertEquals(3.toBigInteger(), fives(listOf(grade(3, 2.0), grade(3), grade(3))))
        assertTrue(forecast(listOf(initial.last()), 4.0) is GradeForecast.Reached)
    }

    @Test
    fun conflictingOfficialAverageSuppressesLocalForecast() {
        val marks = listOf(grade(3, 3.0), grade(4))
        val stats = journalStats(marks, final("math").copy(weightedAverage = 4.2), thresholds, true)
        assertEquals(4.2, stats.mean!!, 0.00001)
        assertNull(stats.forecast)
        assertNull(journalStats(marks, final("math").copy(weightedAverage = 4.8), thresholds, true).forecast)
        assertNotNull(journalStats(marks, null, thresholds, true).forecast)
    }

    @Test
    fun filtersNonAttestedNamesBySubstringAndKeepsEvidenceOfAttestation() {
        val labels = listOf("7-Л Разговоры о важном", "Внеурочная деятельность", "Классный час",
            "Профориентация", "Факультатив", "Неаттестуемый курс", "Физика")
        val subjects = labels.mapIndexed { index, name -> SubjectEntity(id = index.toString(), name = name) }
        assertEquals(setOf("6"), journalSubjectIds(subjects, listOf(grade(0, subject = "0", text = "Зачёт")), emptyList()))
        assertEquals(setOf("1", "3", "6"), journalSubjectIds(subjects, listOf(grade(5, subject = "1")), listOf(final("3"))))
    }

    @Test
    fun combinesTechnologySubjectsWithoutChangingTheMarkIdentities() {
        val subjects = listOf(SubjectEntity(id = "a", name = "7-Л Труд"),
            SubjectEntity(id = "b", name = "Технология"), SubjectEntity(id = "c", name = "Черчение"))
        assertEquals(attestationGroupKey("Труд"), attestationGroupKey("7-Л Труд"))
        val grades = listOf(grade(5, subject = "a"), grade(4, subject = "b"), grade(3, subject = "c"))
        val group = journalSubjectGroups(subjects, grades, listOf(final("b"))).single()
        assertEquals("b", group.primaryId)
        val grouped = grades.filter { it.subjectId in group.memberIds }
        assertEquals(grades.map { it.id }, grouped.map { it.id })
        assertEquals(4.0, average(grouped, true)!!, 0.00001)
    }

    @Test
    fun separatelyAttestedDraftingAndMultipleOfficialFinalsStaySeparate() {
        val subjects = listOf(SubjectEntity(id = "a", name = "Труд"),
            SubjectEntity(id = "b", name = "Технология"), SubjectEntity(id = "c", name = "Черчение"))
        val drafting = journalSubjectGroups(subjects, emptyList(), listOf(final("c")))
        assertEquals(setOf("c"), drafting.single { it.primaryId == "c" }.memberIds)
        assertEquals(setOf("a", "b"), drafting.single { it.primaryId != "c" }.memberIds)
        assertEquals(3, journalSubjectGroups(subjects, emptyList(), listOf(final("a"), final("b"))).size)
    }

    @Test
    fun yearGraphOpensOnlyAfterAnAttestationPeriodEndsAndUsesAcademicDates() {
        val start = LocalDate.of(2026, 9, 1)
        val end = LocalDate.of(2027, 5, 31)
        val p = AcademicPeriodEntity(id = "p", yearId = "y", kind = PeriodKind.TRIMESTER, name = "1 триместр",
            startDay = start.toEpochDay(), endDay = start.plusDays(75).toEpochDay())
        val data = SchoolData(years = listOf(AcademicYearEntity("y", start.toEpochDay(), end.toEpochDay())), periods = listOf(p))
        assertNull(data.journalYearChartRange(listOf(p), start.plusDays(75)))
        assertNull(data.journalYearChartRange(emptyList(), start.plusDays(76)))
        assertEquals(start.toEpochDay()..start.plusDays(76).toEpochDay(), data.journalYearChartRange(listOf(p), start.plusDays(76)))
        assertEquals(start.toEpochDay()..end.toEpochDay(), data.journalYearChartRange(listOf(p), end.plusDays(10)))
    }

    @Test
    fun selectsLatestCompleteWeeklyTemplateWithoutGeneratingAnEmptyFutureOverride() {
        val complete = lesson("old", "2026-12-07", "304", "Тестовый преподаватель")
        val latestComplete = lesson("middle", "2026-12-14", "305", "Учитель математики")
        val future = lesson("future", "2026-12-21", "", "")
        val data = mergeLessons(complete, latestComplete, future)
        val weekly = data.lessons.single { it.overrideId == null }
        assertEquals("305", weekly.room)
        assertEquals("Учитель математики", weekly.teacher)
        assertTrue(data.overrides.none { it.epochDay == LocalDate.parse(future.dateIso).toEpochDay() })
    }

    @Test
    fun fillsOnlyMissingFieldsFromTheSameWeekdaySlotAndSubject() {
        val donor = lesson("old", "2026-12-14", "", "Учитель математики")
        val latest = lesson("latest", "2026-12-21", "305", "")
        val otherSubject = lesson("physics", "2026-12-07", "", "Учитель физики").copy(
            subjectExternalId = "physics", subjectName = "Физика")
        val weekly = mergeLessons(otherSubject, donor, latest).lessons.single { it.overrideId == null }
        assertEquals("305", weekly.room)
        assertEquals("Учитель математики", weekly.teacher)
        val onlyOther = mergeLessons(otherSubject, latest).lessons.single { it.overrideId == null }
        assertEquals("", onlyOther.teacher)
    }

    private fun lesson(id: String, date: String, room: String, teacher: String) =
        ExternalLesson(id, "math", "Алгебра", date, 1, 1, 540, 585, room = room, teacher = teacher)

    private fun mergeLessons(vararg lessons: ExternalLesson): SchoolData {
        val provider = DiaryProviderId.MESH
        val student = DiaryStudentProfile("fixture", "Тестовый ученик")
        val account = DiaryAccountEntity(providerId = provider.wireId, externalStudentId = student.externalStudentId,
            displayName = student.displayName)
        return DiaryBundleMerger.merge(account, DiarySyncBundle(provider, student = student, lessons = lessons.toList()),
            SchoolData(), emptyList(), emptyList(), emptyList(), emptyList()).nextData.validate()
    }

    private fun final(subject: String) = PeriodFinalGradeEntity(accountId = "account", subjectId = subject,
        subjectName = subject, externalId = "final-$subject", periodName = "1 триместр", periodKind = "TRIMESTER", gradeValue = 4)
}
