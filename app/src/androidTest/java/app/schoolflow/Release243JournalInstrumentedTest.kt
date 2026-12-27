package app.schoolflow

import android.content.Context
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SchoolDatabase
import app.schoolflow.data.SchoolRepository
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.ui.GradesScreen
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.data.ThemeMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release243JournalInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun roomReopenAndResyncKeepThreeTrimesterRowsAndSelectedTrimester() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "release243-journal.db"
        val account = DiaryAccountEntity(id = "journal-243", providerId = "mesh", externalStudentId = "600", displayName = "Тест")
        val prefs = context.getSharedPreferences("schoolflow_journal", Context.MODE_PRIVATE)
        val byDate = prefs.getBoolean("by_date", true)
        val selectedKey = "period_${account.id}"
        val today = LocalDate.of(2026, 12, 15)
        fun arr(json: String) = Json.parseToJsonElement(json).jsonArray
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile("600", "Тест"),
            periodsSchedulesArray = arr("""[
                {"id":"p1","name":"1 триместр","start":"2026-09-01","end":"2026-11-20"},
                {"id":"p2","name":"2 триместр","start":"2026-11-21","end":"2027-02-28"},
                {"id":"p3","name":"3 триместр","start":"2027-03-01","end":"2027-05-31"}
            ]"""),
            marksArray = arr("""[
                {"id":"m1","value":5,"weight":2,"date":"2026-10-10","subject_id":7,"subject_name":"Алгебра"},
                {"id":"m2","value":3,"date":"2026-12-01","period_id":"p1","subject_id":7,"subject_name":"Алгебра"},
                {"id":"m3","value":4,"date":"2027-04-02","subject_id":7,"subject_name":"Алгебра"}
            ]"""),
            subjectMarksArray = arr("""[
                {"subject_id":7,"subject_name":"Алгебра","periods":[
                    {"id":"p2","title":"2 триместр","value":"3,00","fixed_value":"3",
                     "marks":[{"id":"m2","value":3,"date":"2026-12-01"}]}
                ]}
            ]""")
        ).copy(liveGradeFeed = true)

        fun openJournal(sync: Boolean): SchoolData = runBlocking {
            val db = Room.databaseBuilder(context, SchoolDatabase::class.java, name).build()
            try {
                val repository = SchoolRepository(db)
                if (sync) db.withTransaction {
                    db.diary().putAccount(account)
                    val result = DiaryBundleMerger.merge(
                        account, bundle, repository.snapshot(), db.diary().linksForAccount(account.id),
                        emptyList(), db.diary().periodFinalGradesForAccount(account.id), emptyList()
                    )
                    repository.editFromDiary { result.nextData }
                    db.diary().putLinks(result.links)
                    db.diary().putPeriodFinalGrades(result.periodFinalGrades)
                }
                repository.displaySnapshot()
            } finally {
                db.close()
            }
        }

        fun launch(data: SchoolData) = ActivityScenario.launch(MainActivity::class.java).apply {
            onActivity { activity ->
                activity.setContent {
                    SchoolTheme(data.config.copy(theme = ThemeMode.AMOLED)) {
                        GradesScreen(
                            data = data, today = today, weighted = true, periodFinalGrades = data.journalFinalGrades,
                            openSubjectDetail = { _, _ -> }, openGrade = {}, openFinalGrades = {},
                            profiles = listOf(account), profileId = account.id, selectProfile = {}, refresh = null
                        )
                    }
                }
            }
        }

        fun choose(from: Int, to: Int) {
            compose.onNode(hasText("$from триместр") and hasClickAction() and !hasText("Алгебра")).performClick()
            compose.onNodeWithText("$to триместр").performClick()
        }

        context.deleteDatabase(name)
        prefs.edit().putBoolean("by_date", false).remove(selectedKey).commit()
        try {
            val first = openJournal(sync = true)
            assertEquals(3, first.grades.size)
            assertEquals("3", first.journalFinalGrades.single().displayValue)
            launch(first).use {
                compose.onNodeWithText("3,00").assertIsDisplayed()
                choose(2, 1)
                compose.onNodeWithText("5,00").assertIsDisplayed()
                compose.onAllNodesWithText("3,00").assertCountEquals(0)
                choose(1, 3)
                compose.onNodeWithText("4,00").assertIsDisplayed()
                choose(3, 1)
                compose.onNodeWithText("5,00").assertIsDisplayed()
            }
            val reopened = openJournal(sync = false)
            assertEquals(first.grades.map { it.id }.toSet(), reopened.grades.map { it.id }.toSet())
            assertEquals(first.periods.map { it.id }.toSet(), reopened.periods.map { it.id }.toSet())
            assertEquals(first.journalFinalGrades.single().id, reopened.journalFinalGrades.single().id)
            launch(reopened).use {
                compose.onNodeWithText("5,00").assertIsDisplayed()
                choose(1, 2)
                compose.onNodeWithText("3,00").assertIsDisplayed()
            }
            val refreshed = openJournal(sync = true)
            assertEquals(reopened.grades, refreshed.grades)
            assertEquals(reopened.periods, refreshed.periods)
            assertEquals(reopened.journalFinalGrades.single().id, refreshed.journalFinalGrades.single().id)
        } finally {
            prefs.edit().putBoolean("by_date", byDate).remove(selectedKey).commit()
            context.deleteDatabase(name)
        }
    }
}
