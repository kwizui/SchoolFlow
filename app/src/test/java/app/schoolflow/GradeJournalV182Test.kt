package app.schoolflow

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.schoolflow.data.*
import app.schoolflow.domain.*
import app.schoolflow.ui.amoledColors
import app.schoolflow.ui.averageContainer
import app.schoolflow.ui.averageTone
import app.schoolflow.ui.grade
import app.schoolflow.ui.gradeContainer
import app.schoolflow.ui.lightColors
import app.schoolflow.ui.score
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class GradeJournalV182Test {
    private val today = LocalDate.of(2026, 12, 14)

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val hi = maxOf(fg.luminance(), bg.luminance())
        val lo = minOf(fg.luminance(), bg.luminance())
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun gradeSquareAndAveragePillColorsFollowPaletteAndContrastInAmoledAndLight() {
        listOf(amoledColors, lightColors).forEach { palette ->
            // Grade square semantic colors
            assertEquals(palette.green, palette.grade(5))
            assertEquals(palette.green, palette.grade(4))
            assertEquals(palette.amber, palette.grade(3))
            assertEquals(palette.red, palette.grade(2))
            assertEquals(palette.red, palette.grade(1))

            for (v in 1..5) {
                val ratio = contrastRatio(palette.grade(v), palette.gradeContainer(v))
                assertTrue("Grade $v contrast ($ratio) must be >= 4.5 (isLight=${palette.isLight})", ratio >= 4.5)
            }

            // Average pill semantic colors (4.00..5.00 green, 3.00..3.99 amber, <3.00 red)
            assertEquals(palette.green, palette.averageTone(5.0))
            assertEquals(palette.green, palette.averageTone(4.75))
            assertEquals(palette.green, palette.averageTone(4.0))
            assertEquals(palette.green, palette.averageTone(3.996)) // displays as 4,00 -> green
            assertEquals(palette.amber, palette.averageTone(3.99))
            assertEquals(palette.amber, palette.averageTone(3.80))
            assertEquals(palette.amber, palette.averageTone(3.0))
            assertEquals(palette.amber, palette.averageTone(2.996)) // displays as 3,00 -> amber
            assertEquals(palette.red, palette.averageTone(2.99))
            assertEquals(palette.red, palette.averageTone(2.75))
            assertEquals(palette.red, palette.averageTone(1.50))

            listOf(5.0, 4.0, 3.80, 3.0, 2.75, 1.5).forEach { avg ->
                val ratio = contrastRatio(palette.averageTone(avg), palette.averageContainer(avg))
                assertTrue("Avg $avg contrast ($ratio) must be >= 4.5 (isLight=${palette.isLight})", ratio >= 4.5)
            }
        }
    }

    @Test
    fun averageCalculationVerificationExampleEditDeleteAndFiftyGrades() {
        val algebra = styledSubject("Алгебра")
        val day = today.toEpochDay()
        val grades = listOf(2, 5, 3, 4, 5).mapIndexed { i, v ->
            GradeEntity(id = "g$i", subjectId = algebra.id, value = v, weight = 1.0, typeId = "answer", epochDay = day - i)
        }
        // Spec verification example: [2, 5, 3, 4, 5] -> 3,80
        val avg = average(grades, weighted = false)!!
        assertEquals(3.80, avg, 0.0001)
        assertEquals("3,80", score(avg, 2))

        // After editing grade "2" to "5": [5, 5, 3, 4, 5] -> 4,40
        val edited = grades.map { if (it.id == "g0") it.copy(value = 5) else it }
        assertEquals(4.40, average(edited, weighted = false)!!, 0.0001)

        // After deleting grade "3": [5, 5, 4, 5] -> 4,75
        val afterDelete = edited.filterNot { it.id == "g2" }
        assertEquals(4.75, average(afterDelete, weighted = false)!!, 0.0001)

        // Empty subject -> null average
        assertNull(average(emptyList(), weighted = false))

        // 50 grades stress check (25x5 and 25x4 -> 4.50)
        val fifty = (0 until 50).map { i ->
            GradeEntity(id = "bulk$i", subjectId = algebra.id, value = if (i % 2 == 0) 5 else 4, weight = 1.0, typeId = "answer", epochDay = day)
        }
        assertEquals(4.50, average(fifty, weighted = false)!!, 0.0001)
    }

    @Test
    fun unknownDateGradesValidateSerializeFilterAndStayOutOfPeriodSpans() {
        val algebra = styledSubject("Алгебра")
        val dated = GradeEntity("g-dated", algebra.id, 5, 1.0, "exam", today.toEpochDay())
        val undated = GradeEntity("g-undated", algebra.id, 4, 1.0, "answer", UNKNOWN_GRADE_EPOCH_DAY)

        assertTrue(dated.hasKnownDate)
        assertEquals(today, dated.knownDate())
        assertFalse(undated.hasKnownDate)
        assertNull(undated.knownDate())

        val data = SchoolData(subjects = listOf(algebra), grades = listOf(dated, undated)).validate()
        // Backup round-trip preserves unknown date without error
        val restored = BackupFormat.decode(BackupFormat.encode(data))
        assertEquals(data, restored)

        // Period span excludes unknown-date grade; ALL includes both
        val week = data.ranges(RangeKind.WEEK, today).current
        val inWeek = data.grades.during(week)
        assertEquals(listOf("g-dated"), inWeek.map { it.id })
        assertEquals(4.5, average(data.grades, weighted = false)!!, 0.0001)
    }
}
