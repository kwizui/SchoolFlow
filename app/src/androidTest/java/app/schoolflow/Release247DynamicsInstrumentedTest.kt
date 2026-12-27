package app.schoolflow

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.SubjectGradesDetailScreen
import app.schoolflow.ui.dateFull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release247DynamicsInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private fun isAccentBlue(c: Color): Boolean =
        c.blue > 0.65f && c.blue > c.red + 0.30f

    private fun columnHasBlue(pixels: androidx.compose.ui.graphics.PixelMap, x: Int, h: Int): Boolean {
        val safeX = x.coerceIn(0, pixels.width - 1)
        return (0 until h).any { y -> isAccentBlue(pixels[safeX, y]) }
    }

    private fun columnBlueBand(pixels: androidx.compose.ui.graphics.PixelMap, x: Int, h: Int): IntRange? {
        val safeX = x.coerceIn(0, pixels.width - 1)
        val ys = (0 until h).filter { y -> isAccentBlue(pixels[safeX, y]) }
        return if (ys.isEmpty()) null else ys.first()..ys.last()
    }

    @Test
    fun singleGradeDrawsHorizontalLineAcrossFullWidthWithOneRealPoint() {
        val today = LocalDate.of(2026, 12, 26)
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val p1 = AcademicPeriodEntity(
            "p1", "y1", PeriodKind.TRIMESTER, "1 триместр",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), orderIndex = 1
        )
        val p2 = AcademicPeriodEntity(
            "p2", "y1", PeriodKind.TRIMESTER, "2 триместр",
            LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2027, 2, 20).toEpochDay(), isCurrent = true, orderIndex = 2
        )
        val subj = SubjectEntity("s1", "Физика")
        val singleDate = LocalDate.of(2026, 12, 12)
        val data = SchoolData(
            subjects = listOf(subj),
            years = listOf(y),
            periods = listOf(p1, p2),
            grades = listOf(GradeEntity("g1", "s1", 4, 1.0, "answer", singleDate.toEpochDay(), periodId = "p2")),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.TRIMESTER)
        )

        compose.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                SubjectGradesDetailScreen(
                    subjectId = subj.id,
                    initialPeriodId = "p2",
                    profileId = "acc-247",
                    data = data,
                    periodFinalGrades = emptyList(),
                    today = today,
                    weighted = true,
                    openGrade = {},
                    back = {}
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Пока одна оценка за период").assertIsDisplayed()

        val monthChart = compose.onNodeWithContentDescription("График динамики успеваемости. Точек: 1")
            .performScrollTo()
        val monthImg = monthChart.captureToImage().toPixelMap()
        val leftBandM = columnBlueBand(monthImg, (monthImg.width * 0.08f).toInt(), monthImg.height)
        val rightBandM = columnBlueBand(monthImg, (monthImg.width * 0.92f).toInt(), monthImg.height)
        assertTrue("Month single-grade chart must extend left", leftBandM != null)
        assertTrue("Month single-grade chart must span center", columnHasBlue(monthImg, monthImg.width / 2, monthImg.height))
        assertTrue("Month single-grade chart must extend right", rightBandM != null)
        val leftMidM = (leftBandM!!.first + leftBandM.last) / 2
        val rightMidM = (rightBandM!!.first + rightBandM.last) / 2
        assertTrue("Single-grade line must remain horizontal ($leftMidM vs $rightMidM)", kotlin.math.abs(leftMidM - rightMidM) <= 3)

        compose.onNodeWithText("Год").performScrollTo().performClick()
        compose.waitForIdle()
        val yearChart = compose.onNodeWithContentDescription("График динамики успеваемости. Точек: 1")
            .performScrollTo()
        val yearImg = yearChart.captureToImage().toPixelMap()
        val leftBandY = columnBlueBand(yearImg, (yearImg.width * 0.08f).toInt(), yearImg.height)
        val rightBandY = columnBlueBand(yearImg, (yearImg.width * 0.92f).toInt(), yearImg.height)
        assertTrue("Year single-grade chart must extend left", leftBandY != null)
        assertTrue("Year single-grade chart must span center", columnHasBlue(yearImg, yearImg.width / 2, yearImg.height))
        assertTrue("Year single-grade chart must extend right", rightBandY != null)
        val leftMidY = (leftBandY!!.first + leftBandY.last) / 2
        val rightMidY = (rightBandY!!.first + rightBandY.last) / 2
        assertTrue("Year single-grade line must remain horizontal ($leftMidY vs $rightMidY)", kotlin.math.abs(leftMidY - rightMidY) <= 3)
    }

    @Test
    fun multipleGradesExtendToEdgesCrossPeriodsShowMarkersAndSupportTap() {
        val today = LocalDate.of(2026, 12, 26)
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val p1 = AcademicPeriodEntity(
            "p1", "y1", PeriodKind.TRIMESTER, "1 триместр",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), orderIndex = 1
        )
        val p2 = AcademicPeriodEntity(
            "p2", "y1", PeriodKind.TRIMESTER, "2 триместр",
            LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2027, 2, 20).toEpochDay(), isCurrent = true, orderIndex = 2
        )
        val subj = SubjectEntity("s1", "Алгебра")
        val grades = listOf(
            GradeEntity("g1", "s1", 4, 1.0, "answer", LocalDate.of(2026, 10, 5).toEpochDay(), periodId = "p1"),
            GradeEntity("g2", "s1", 5, 1.0, "answer", LocalDate.of(2026, 11, 20).toEpochDay(), periodId = "p1"),
            GradeEntity("g3", "s1", 3, 1.0, "answer", LocalDate.of(2026, 12, 4).toEpochDay(), periodId = "p2"),
            GradeEntity("g4", "s1", 5, 1.0, "answer", LocalDate.of(2026, 12, 20).toEpochDay(), periodId = "p2")
        )
        val data = SchoolData(
            subjects = listOf(subj),
            years = listOf(y),
            periods = listOf(p1, p2),
            grades = grades,
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.TRIMESTER)
        )

        compose.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                SubjectGradesDetailScreen(
                    subjectId = subj.id,
                    initialPeriodId = "p2",
                    profileId = "acc-247",
                    data = data,
                    periodFinalGrades = emptyList(),
                    today = today,
                    weighted = true,
                    openGrade = {},
                    back = {}
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Год").performScrollTo().performClick()
        compose.waitForIdle()

        val chart = compose.onNodeWithContentDescription("График динамики успеваемости. Точек: 4")
            .performScrollTo()
        val pixels = chart.captureToImage().toPixelMap()
        assertTrue("Multi-grade chart must extend left", columnHasBlue(pixels, (pixels.width * 0.08f).toInt(), pixels.height))
        assertTrue("Multi-grade chart must be continuous across period boundary", columnHasBlue(pixels, (pixels.width * 0.72f).toInt(), pixels.height))
        assertTrue("Multi-grade chart must extend right", columnHasBlue(pixels, (pixels.width * 0.94f).toInt(), pixels.height))

        // Interactive tap near the last point displays its date & average metadata
        chart.performTouchInput { click(Offset(width * 0.90f, height * 0.50f)) }
        compose.waitForIdle()
        compose.onNodeWithText(dateFull(LocalDate.of(2026, 12, 20))).assertIsDisplayed()
    }

    @Test
    fun emptyGradesShowNoDataState() {
        val today = LocalDate.of(2026, 12, 26)
        val subj = SubjectEntity("s1", "История")
        val data = SchoolData(
            subjects = listOf(subj),
            grades = emptyList(),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )
        compose.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                SubjectGradesDetailScreen(
                    subjectId = subj.id,
                    initialPeriodId = null,
                    profileId = "acc-247",
                    data = data,
                    periodFinalGrades = emptyList(),
                    today = today,
                    weighted = true,
                    openGrade = {},
                    back = {}
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("За последний месяц числовых оценок нет").assertIsDisplayed()
    }
}
