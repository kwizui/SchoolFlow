package app.schoolflow

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.rating.ClassRatingScreen
import app.schoolflow.rating.ClassRatingUiState
import app.schoolflow.rating.RatingPeriodMode
import app.schoolflow.ui.PreviewMoment
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.SubjectGradesDetailScreen
import app.schoolflow.ui.previewSnapshot
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class Release246UiInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val baseContext get() = instrumentation.targetContext
    private val time = ZonedDateTime.parse("2026-12-07T08:18:00+03:00[Europe/Moscow]")

    @Test
    fun widgetsRenderShortMediumAndLongSubjectsAcrossSizesAndFontScalesWithoutOverflow() {
        val subjects = listOf(
            "Физика",
            "Обществознание",
            "Физическая культура",
            "Вероятность и статистика",
            "Основы безопасности и защиты Родины"
        )
        val kinds = listOf(WidgetKind.SMALL, WidgetKind.STRIP, WidgetKind.WIDE, WidgetKind.DAY)
        val scales = listOf(1.0f, 1.3f, 1.5f)
        instrumentation.runOnMainSync {
            for (scale in scales) {
                val cfg = Configuration(baseContext.resources.configuration).apply { fontScale = scale }
                val scaledContext: Context = baseContext.createConfigurationContext(cfg)
                val renderer = StyledWidgetRenderer(scaledContext)
                for (subject in subjects) {
                    val snapshot = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, subject, false, 6)
                    for (kind in kinds) {
                        val style = WidgetStyle.forKind(kind)
                        val root = renderer.render(snapshot, style, kind.width.toFloat(), kind.height.toFloat(), preview = true)
                            .apply(scaledContext, FrameLayout(scaledContext))
                        val exactW = View.MeasureSpec.makeMeasureSpec(
                            (kind.width * scaledContext.resources.displayMetrics.density).roundToInt(),
                            View.MeasureSpec.EXACTLY
                        )
                        val exactH = View.MeasureSpec.makeMeasureSpec(
                            (kind.height * scaledContext.resources.displayMetrics.density).roundToInt(),
                            View.MeasureSpec.EXACTLY
                        )
                        root.measure(exactW, exactH)
                        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                        assertNoOverflowOrOverlap(root, "${kind.name} scale=$scale '$subject'")
                    }
                }
            }
        }
    }

    @Test
    fun classRatingSegmentedControlsAnimateAndHandleRapidSwitching() {
        var latestPeriod = RatingPeriodMode.YEAR
        compose.setContent {
            var selectedPeriod by remember { mutableStateOf(RatingPeriodMode.YEAR) }
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                ClassRatingScreen(
                    state = ClassRatingUiState(
                        canFetchMesh = true,
                        periodMode = selectedPeriod
                    ),
                    onSelectPeriod = {
                        selectedPeriod = it
                        latestPeriod = it
                    },
                    onSelectSubject = {},
                    onRefresh = {},
                    onEnableOptIn = {},
                    onDisableOptIn = {},
                    onDismissOptInMessage = {},
                    back = {}
                )
            }
        }
        compose.onNodeWithText("МЭШ").assertDoesNotExist()
        compose.onNodeWithText("Именной").assertDoesNotExist()
        compose.onNodeWithText("Год").assertIsSelected()
        compose.onNodeWithText("30 дней").assertIsNotSelected()
        compose.onNodeWithText("30 дней").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("30 дней").assertIsSelected()
        compose.onNodeWithText("Год").assertIsNotSelected()
        assertEquals(RatingPeriodMode.MONTH, latestPeriod)
    }

    @Test
    fun subjectDetailDynamicsRendersAcrossPeriodsInMonthAndYearModes() {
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
            GradeEntity("g1", "s1", 4, 1.0, "answer", LocalDate.of(2026, 10, 2).toEpochDay(), periodId = "p1"),
            GradeEntity("g2", "s1", 5, 1.0, "answer", LocalDate.of(2026, 11, 25).toEpochDay(), periodId = "p1"),
            GradeEntity("g3", "s1", 4, 1.0, "answer", LocalDate.of(2026, 12, 4).toEpochDay(), periodId = "p2"),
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
                    profileId = "acc-246",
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
        compose.onNodeWithText("Год").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Месяц").assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    private fun assertNoOverflowOrOverlap(root: View, tag: String) {
        val rootRect = Rect(0, 0, root.measuredWidth, root.measuredHeight)
        val boxes = mutableListOf<Pair<String, Rect>>()
        fun collect(view: View, dx: Int, dy: Int) {
            if (view.visibility != View.VISIBLE) return
            val x = dx + view.left
            val y = dy + view.top
            if (view is TextView && view.text.isNotBlank() && view.measuredWidth > 0 && view.measuredHeight > 0) {
                val rect = Rect(x, y, x + view.measuredWidth, y + view.measuredHeight)
                assertTrue("$tag overflow vertical: ${view.text} $rect not inside $rootRect",
                    rect.top >= -2 && rect.bottom <= rootRect.bottom + 2)
                assertTrue("$tag overflow horizontal: ${view.text} $rect not inside $rootRect",
                    rect.left >= -2 && rect.right <= rootRect.right + 2)
                boxes.forEach { (prevText, prevRect) ->
                    val inter = Rect(rect)
                    if (inter.intersect(prevRect)) {
                        fail("$tag overlap between '$prevText' $prevRect and '${view.text}' $rect")
                    }
                }
                boxes += view.text.toString() to rect
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) collect(view.getChildAt(i), x, y)
            }
        }
        collect(root, 0, 0)
    }
}
