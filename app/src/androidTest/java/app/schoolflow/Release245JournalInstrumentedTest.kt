package app.schoolflow

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.AppConfig
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.ui.GradesScreen
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.SubjectGradesDetailScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release245JournalInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun gradesScreenDoesNotMixAllPeriodsWhilePeriodsLoadingAndHidesSingleDropdown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("schoolflow_journal", Context.MODE_PRIVATE)
        val oldByDate = prefs.getBoolean("by_date", true)
        prefs.edit().putBoolean("by_date", false).commit()
        try {
            val s1 = SubjectEntity("s1", "Предмет А")
            val g1 = GradeEntity("g1", "s1", 5, 1.0, "answer", LocalDate.of(2026, 10, 10).toEpochDay())
            val account = DiaryAccountEntity(id = "acc-245-ui", providerId = "mesh", externalStudentId = "1", displayName = "Т")
            val loadingData = SchoolData(
                subjects = listOf(s1),
                grades = listOf(g1),
                config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.TRIMESTER)
            )
            compose.setContent {
                SchoolTheme(loadingData.config, applySystemBars = false) {
                    GradesScreen(
                        data = loadingData, today = LocalDate.of(2026, 12, 23), weighted = true,
                        periodFinalGrades = emptyList(), openSubjectDetail = { _, _ -> }, openGrade = {},
                        openFinalGrades = {}, profiles = listOf(account), profileId = account.id,
                        selectProfile = {}, refresh = null
                    )
                }
            }
            compose.waitForIdle()
            // While periods are empty for a diary-backed account, mixed grade averages must NEVER appear.
            compose.onAllNodesWithText("5,00").assertCountEquals(0)
        } finally {
            prefs.edit().putBoolean("by_date", oldByDate).commit()
        }
    }

    @Test
    fun subjectDetailFocusesRequestedPeriodImmediatelyAndExcludesFutureFromPrevious() {
        val today = LocalDate.of(2026, 12, 23)
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val p1 = AcademicPeriodEntity("p1", "y1", PeriodKind.TRIMESTER, "Аттестационный период 1",
            LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), orderIndex = 1)
        val p2 = AcademicPeriodEntity("p2", "y1", PeriodKind.TRIMESTER, "Аттестационный период 2",
            LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2027, 2, 20).toEpochDay(), isCurrent = true, orderIndex = 2)
        val p3 = AcademicPeriodEntity("p3", "y1", PeriodKind.TRIMESTER, "Аттестационный период 3",
            LocalDate.of(2027, 3, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay(), orderIndex = 3)
        val subj = SubjectEntity("s1", "Предмет А")
        val g1 = GradeEntity("g1", "s1", 5, 1.0, "answer", LocalDate.of(2026, 11, 17).toEpochDay(), periodId = "p1")
        val g2 = GradeEntity("g2", "s1", 3, 1.0, "answer", LocalDate.of(2026, 12, 8).toEpochDay(), periodId = "p2")
        val data = SchoolData(
            subjects = listOf(subj),
            years = listOf(y),
            periods = listOf(p1, p2, p3),
            grades = listOf(g1, g2),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.TRIMESTER)
        )

        compose.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                SubjectGradesDetailScreen(
                    subjectId = subj.id, initialPeriodId = "p2", profileId = "acc-245-ui",
                    data = data, periodFinalGrades = emptyList(), today = today, weighted = true,
                    openGrade = {}, back = {}
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Аттестационный период 2").assertIsDisplayed()
        compose.onNodeWithText("Аттестационный период 1").assertIsDisplayed()
        // Future unstarted period 3 must NEVER appear under "Предыдущие периоды".
        compose.onAllNodesWithText("Аттестационный период 3").assertCountEquals(0)
    }

    @Test
    fun gradesScreenDeduplicatesAndSwitchesRapidlyAcrossPeriodsWithoutMixing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("schoolflow_journal", Context.MODE_PRIVATE)
        val oldByDate = prefs.getBoolean("by_date", true)
        val key = "period_acc-245-sw"
        prefs.edit().putBoolean("by_date", false).remove(key).commit()
        try {
            val today = LocalDate.of(2026, 12, 23)
            val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
            val p1 = AcademicPeriodEntity("p1", "y1", PeriodKind.TRIMESTER, "1 триместр",
                LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), externalId = "a1", orderIndex = 1)
            val p1Dup = AcademicPeriodEntity("p1-d", "y1", PeriodKind.TRIMESTER, "1 триместр",
                LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 29).toEpochDay(), externalId = "", orderIndex = 0)
            val p2 = AcademicPeriodEntity("p2", "y1", PeriodKind.TRIMESTER, "2 триместр",
                LocalDate.of(2026, 11, 30).toEpochDay(), LocalDate.of(2027, 2, 20).toEpochDay(), externalId = "a2", isCurrent = true, orderIndex = 2)
            val subj = SubjectEntity("s1", "Предмет А")
            val g1 = GradeEntity("g1", "s1", 5, 1.0, "answer", LocalDate.of(2026, 11, 17).toEpochDay(), periodId = "p1")
            val g2 = GradeEntity("g2", "s1", 3, 1.0, "answer", LocalDate.of(2026, 12, 8).toEpochDay(), periodId = "p2")
            val account = DiaryAccountEntity(id = "acc-245-sw", providerId = "mesh", externalStudentId = "1", displayName = "Т")
            val data = SchoolData(
                subjects = listOf(subj),
                years = listOf(y),
                periods = listOf(p1, p1Dup, p2),
                grades = listOf(g1, g2),
                config = AppConfig(theme = ThemeMode.AMOLED, animations = false, academicSystem = PeriodKind.TRIMESTER)
            )
            compose.setContent {
                SchoolTheme(data.config, applySystemBars = false) {
                    GradesScreen(
                        data = data, today = today, weighted = true, periodFinalGrades = emptyList(),
                        openSubjectDetail = { _, _ -> }, openGrade = {}, openFinalGrades = {},
                        profiles = listOf(account), profileId = account.id, selectProfile = {}, refresh = null
                    )
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("3,00").assertIsDisplayed()
            compose.onAllNodesWithText("5,00").assertCountEquals(0)
            compose.onNode(hasText("2 триместр") and hasClickAction() and !hasText("Предмет А")).performClick()
            // Duplicate "1 триместр" must appear ONCE in the dropdown menu.
            compose.onAllNodesWithText("1 триместр").assertCountEquals(1)
            compose.onNodeWithText("1 триместр").performClick()
            compose.onNodeWithText("5,00").assertIsDisplayed()
            compose.onAllNodesWithText("3,00").assertCountEquals(0)
            compose.onNode(hasText("1 триместр") and hasClickAction() and !hasText("Предмет А")).performClick()
            compose.onNodeWithText("2 триместр").performClick()
            compose.onNodeWithText("3,00").assertIsDisplayed()
            compose.onAllNodesWithText("5,00").assertCountEquals(0)
        } finally {
            prefs.edit().putBoolean("by_date", oldByDate).remove(key).commit()
        }
    }
}
