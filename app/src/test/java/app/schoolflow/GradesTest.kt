package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.time.LocalDate

class GradesTest {
    private val ref = LocalDate.of(2026, 12, 3)
    private fun grade(value: Int, weight: Double = 1.0, subject: String = "math", at: LocalDate = ref) =
        GradeEntity(subjectId = subject, value = value, weight = weight, typeId = "answer", epochDay = at.toEpochDay())

    @Test fun arithmeticAndWeightedMeans() {
        val rows = listOf(grade(3), grade(5, 3.0), grade(4, 2.0, "physics"))
        assertEquals(4.0, average(rows, false)!!, 0.0000001)
        assertEquals(26.0 / 6, average(rows, true)!!, 0.0000001)
        assertEquals(4.25, average(rows, true, perSubject = true)!!, 0.0000001)
        assertNull(average(emptyList(), true))
        assertEquals(4.0, average(listOf(grade(5, Double.MAX_VALUE), grade(3, Double.MAX_VALUE)), true)!!, .0001)
    }

    @Test fun datesIncludeBothEndsAndWeekBeginsMonday() {
        val range = SchoolData().ranges(RangeKind.WEEK, ref)
        assertEquals(LocalDate.of(2026, 11, 30), range.current?.start)
        assertEquals(LocalDate.of(2026, 12, 6), range.current?.end)
        assertEquals(LocalDate.of(2026, 11, 23), range.previous?.start)
        val entries = listOf(grade(3, at = LocalDate.of(2026, 11, 29)), grade(4, at = LocalDate.of(2026, 11, 30)),
            grade(5, at = LocalDate.of(2026, 12, 6)), grade(2, at = LocalDate.of(2026, 12, 7)))
        assertEquals(listOf(4, 5), entries.during(range.current).map { it.value })
        val month = SchoolData().ranges(RangeKind.MONTH, ref)
        assertEquals(LocalDate.of(2026, 11, 1), month.previous?.start)
        assertEquals(LocalDate.of(2026, 11, 30), month.previous?.end)
    }

    @Test fun academicRangesUseConfiguredDates() {
        fun date(m: Int, d: Int) = LocalDate.of(2026, m, d).toEpochDay()
        val year = AcademicYearEntity("year", date(9, 5), LocalDate.of(2027, 5, 20).toEpochDay())
        val q1 = AcademicPeriodEntity("q1", year.id, PeriodKind.QUARTER, "I", date(9, 5), date(10, 25))
        val q2 = AcademicPeriodEntity("q2", year.id, PeriodKind.QUARTER, "II", date(11, 3), date(12, 23))
        val half = AcademicPeriodEntity("h1", year.id, PeriodKind.HALF, "I", date(9, 5), date(12, 23))
        val data = SchoolData(years = listOf(year), periods = listOf(q1, q2, half)).validate()
        assertEquals(year.endDay, data.ranges(RangeKind.YEAR, ref).current?.end?.toEpochDay())
        val quarters = data.ranges(RangeKind.QUARTER, ref)
        assertEquals(q2.startDay, quarters.current?.start?.toEpochDay())
        assertEquals(q1.endDay, quarters.previous?.end?.toEpochDay())
        assertEquals(half.endDay, data.ranges(RangeKind.HALF, ref).current?.end?.toEpochDay())
    }

    @Test fun forecastForExactThresholdAndImpossibleChoices() {
        assertEquals(Forecast.Needed(BigInteger.valueOf(3)), neededGrades(listOf(grade(3)), false, 4.5, 5, 1.0))
        assertEquals(Forecast.Needed(BigInteger.valueOf(3)), neededGrades(listOf(grade(2, 2.0)), true, 4.0, 5, 1.5))
        assertEquals(Forecast.Impossible, neededGrades(listOf(grade(3)), false, 4.0, 4, 1.0))
        assertEquals(Forecast.Reached, neededGrades(listOf(grade(4)), false, 4.0, 4, 1.0))
        assertEquals(Forecast.Needed(BigInteger.ONE), neededGrades(emptyList(), false, 5.0, 5, 1.0))
        assertEquals(Forecast.Impossible, neededGrades(emptyList(), false, 5.0, 4, 1.0))
        assertEquals(4, predictedGrade(4.25, listOf(1.6, 2.6, 3.6, 4.6)))
    }

    @Test fun cumulativeTrendByDay() {
        val entries = listOf(grade(3, at = ref), grade(5, at = ref.plusDays(1)), grade(5, at = ref.plusDays(1)))
        assertEquals(listOf(3.0, 13.0 / 3), trend(entries, false))
    }
}
