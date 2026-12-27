package app.schoolflow

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.AppConfig
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.rating.ClassRatingGrouper
import app.schoolflow.rating.ClassRatingMember
import app.schoolflow.rating.ClassRatingOptInState
import app.schoolflow.rating.ClassRatingScreen
import app.schoolflow.rating.ClassRatingSnapshot
import app.schoolflow.rating.ClassRatingSubjectOption
import app.schoolflow.rating.ClassRatingUiState
import app.schoolflow.rating.OptInRatingEntry
import app.schoolflow.rating.RankTrend
import app.schoolflow.rating.RatingPeriodMode
import app.schoolflow.ui.MeshScheduleScreen
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.dateFull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release240InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun saveScreenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.waitForIdleSync()
        Thread.sleep(300)
        val dir = File(inst.targetContext.getExternalFilesDir(null), "qa240")
        dir.mkdirs()
        val bmp: Bitmap = inst.uiAutomation.takeScreenshot() ?: return
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    @Test
    fun meshScheduleScreenHorizontalSwipeCrossesMonthAndYearWithoutSpammingFetch() {
        val today = LocalDate.of(2026, 12, 31)
        val nextDay = LocalDate.of(2027, 1, 1)
        val math = SubjectEntity("m1", "Алгебра")
        val phys = SubjectEntity("p1", "Физика")
        val data = SchoolData(
            subjects = listOf(math, phys),
            lessons = listOf(
                LessonEntity("lm", math.id, today.dayOfWeek.value, 1, startMinute = 510, endMinute = 555),
                LessonEntity("lp", phys.id, nextDay.dayOfWeek.value, 1, startMinute = 510, endMinute = 555)
            ),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )
        val fetchCount = AtomicInteger(0)

        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                Box(Modifier.background(Color.Black).statusBarsPadding()) {
                    MeshScheduleScreen(
                        data = data,
                        homework = emptyList(),
                        loadedDays = setOf(today.toEpochDay(), nextDay.toEpochDay()),
                        accountId = "acc-mesh",
                        fetchWeek = { _, _ ->
                            fetchCount.incrementAndGet()
                            true
                        },
                        today = today,
                        requestedDate = null,
                        consumeDate = {},
                        openLesson = { _, _, _ -> }
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(dateFull(today)).assertIsDisplayed()
        assertEquals("Initial week fetch should happen exactly once", 1, fetchCount.get())

        // Swipe left -> 2027-01-01 (next day across month & year boundary, SAME ISO week!)
        composeRule.onNodeWithText("Алгебра").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(dateFull(nextDay)).assertIsDisplayed()
        assertEquals("Swiping inside the same week must NOT trigger extra network calls", 1, fetchCount.get())

        // Swipe right -> back to 2026-12-31
        composeRule.onNodeWithText("Физика").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(dateFull(today)).assertIsDisplayed()
        assertEquals(1, fetchCount.get())
    }

    @Test
    fun classRatingScreenRendersAmoledLeaderboardAndSwitchesPeriodSubjectAndOptInSheet() {
        val members = listOf(
            ClassRatingMember("a1", rankPlace = 1, averageMark = 4.92, trend = RankTrend.UP),
            ClassRatingMember("a2", rankPlace = 2, averageMark = 4.74, trend = RankTrend.STABLE),
            ClassRatingMember("a3", rankPlace = 2, averageMark = 4.74, trend = RankTrend.STABLE),
            ClassRatingMember("me", rankPlace = 3, averageMark = 4.62, trend = RankTrend.UP, isCurrentUser = true, displayName = "Артём"),
            ClassRatingMember("a4", rankPlace = 4, averageMark = 4.30, trend = RankTrend.DOWN)
        )
        val (rows, grouped) = ClassRatingGrouper.buildDisplayRows(members, RatingPeriodMode.YEAR, myDisplayName = "Артём")
        var selectedPeriod = RatingPeriodMode.YEAR
        var selectedSubject: Long? = null

        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.background(Color.Black).statusBarsPadding()) {
                    ClassRatingScreen(
                        state = ClassRatingUiState(
                            canFetchMesh = true,
                            isSignedIntoSkullFlow = true,
                            offlineFallback = true,
                            subjects = listOf(
                                ClassRatingSubjectOption(10L, "Алгебра"),
                                ClassRatingSubjectOption(20L, "Физика")
                            ),
                            snapshot = ClassRatingSnapshot(
                                ownerKey = "local",
                                accountId = "acc-1",
                                classScopeHash = "a".repeat(64),
                                members = members,
                                myRankPlace = 3,
                                myAverageMark = 4.62,
                                myTrend = RankTrend.UP,
                                totalInClass = members.size,
                                fetchedAtMs = System.currentTimeMillis() - 60_000L
                            ),
                            displayRows = rows,
                            isAnonymousGrouped = grouped,
                            optIn = ClassRatingOptInState(enabled = true, displayName = "Артём"),
                            optInEntries = listOf(
                                OptInRatingEntry(isCurrentUser = false, displayName = "Мария", rankPlace = 1, averageMark = 4.92, trend = RankTrend.UP),
                                OptInRatingEntry(isCurrentUser = true, displayName = "Артём", rankPlace = 3, averageMark = 4.62, trend = RankTrend.UP)
                            )
                        ),
                        onSelectPeriod = { selectedPeriod = it },
                        onSelectSubject = { selectedSubject = it },
                        onRefresh = {},
                        onEnableOptIn = {},
                        onDisableOptIn = {},
                        onDismissOptInMessage = {},
                        back = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        saveScreenshot("class_rating_amoled")

        composeRule.onNodeWithText("Рейтинг класса").assertIsDisplayed()
        composeRule.onNodeWithText("3 место в классе").assertIsDisplayed()
        composeRule.onNodeWithText("Рейтинг МЭШ (анонимный)").assertIsDisplayed()
        composeRule.onNodeWithText("Офлайн · данные", substring = true).assertIsDisplayed()

        composeRule.onNodeWithText("30 дней").performClick()
        assertEquals(RatingPeriodMode.MONTH, selectedPeriod)

        composeRule.onNodeWithText("Алгебра").performClick()
        assertEquals(10L, selectedSubject)

        composeRule.onNodeWithContentDescription("Именной рейтинг").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Добровольно", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Участвую в рейтинге").assertIsDisplayed()
        assertTrue(true)
    }
}
