package app.schoolflow

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.digital.*
import app.schoolflow.domain.day
import app.schoolflow.ui.SchoolTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release234InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aiAssistantScreenShowsOnlyHumanFriendlyStagesWithZeroTechnicalInfo() {
        val assignment = DigitalAssignment(
            id = "cdz:234", homeworkId = "hw-234", materialExternalId = "m-234",
            subjectId = "alg", subjectName = "Алгебра", title = "ЦДЗ: Логарифмы",
            sourceKind = DigitalSourceKind.DEMO_PRACTICE, isGraded = false,
            challengeId = "999111222",
            questions = DigitalAssignmentMapper.demoPracticeQuestions("cdz:234", "Логарифмы")
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    DigitalAiAssistantScreen(
                        assignment = assignment,
                        result = null,
                        runState = DigitalAiRunState(
                            stage = DigitalAiStage.FORMING_SOLUTIONS,
                            processedCount = 1,
                            totalCount = 4,
                            elapsedMs = 1_200L
                        ),
                        activeMode = DigitalExecutionMode.AI_FULL_REVIEW,
                        notice = null,
                        onDismissNotice = {},
                        onSwitchMode = {},
                        onStartOrRetryAll = {},
                        onStop = {},
                        onRetryQuestion = {},
                        onEditAnswer = { _, _, _ -> },
                        onApplyDrafts = {},
                        onReturnToSolo = {},
                        onOpenQuestion = {},
                        onConfirmSubmit = {},
                        back = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1. Анализ задания").assertIsDisplayed()
        composeRule.onNodeWithText("2. Изучение вопросов").assertIsDisplayed()
        composeRule.onNodeWithText("3. Подготовка решений").assertIsDisplayed()
        composeRule.onNodeWithText("4. Проверка ответов").assertIsDisplayed()
        composeRule.onNodeWithText("5. Решение готово").assertIsDisplayed()
        composeRule.onNodeWithText("999111222", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("2.3.4", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("HTTP", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("API", substring = true).assertDoesNotExist()
    }

    @Test
    fun unsupportedQuestionFallbackHidesInternalTypeNameAndApiMentions() {
        val q = DigitalQuestion(
            id = "u234", index = 0, type = DigitalQuestionType.UNSUPPORTED,
            prompt = "Интерактивный график",
            rawTypeName = "answer/internal/weird_widget_v9",
            externalUrl = "https://uchebnik.mos.ru/"
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    DigitalQuestionRenderer(q, DigitalAnswer.Empty, {}, {})
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Формат не поддерживается нативно").assertIsDisplayed()
        composeRule.onNodeWithText("weird_widget", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("API", substring = true).assertDoesNotExist()
    }

    @Test
    fun localToMeshReplacementWithCollidingOverrideDateCommitsAtomicallyAndPersistsSource() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "schoolflow-234-fk.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName).build()
        try {
            val repo = SchoolRepository(db)
            val today = LocalDate.now()
            val pastDay = today.minusDays(2)

            // Seed manual LOCAL schedule WITH a manual override on pastDay (same epochDay MЭШ will sync).
            repo.edit {
                val localSubj = SubjectEntity(id = "loc-s", name = "Черчение")
                val localOvr = ScheduleOverrideEntity(id = "loc-ovr", epochDay = pastDay.toEpochDay(), dayOff = false)
                SchoolData(
                    subjects = listOf(localSubj),
                    overrides = listOf(localOvr),
                    lessons = listOf(
                        LessonEntity(id = "loc-w", subjectId = "loc-s", weekday = 6, position = 1, startMinute = 510, endMinute = 555),
                        LessonEntity(id = "loc-o", subjectId = "loc-s", weekday = pastDay.dayOfWeek.value, position = 1, startMinute = 510, endMinute = 555, overrideId = "loc-ovr")
                    ),
                    config = AppConfig(studyDays = setOf(1, 2, 3, 4, 5, 6), scheduleSource = ScheduleSource.LOCAL),
                    scheduleSource = ScheduleSource.LOCAL
                )
            }
            val acc = DiaryAccountEntity(
                id = "acc-234", ownerKey = "local", providerId = DiaryProviderId.MESH.wireId,
                externalStudentId = "s234", displayName = "Тест", className = "10А", schoolName = "Школа",
                active = true, autoSyncEnabled = false, createdAt = 1L, updatedAt = 1L
            )
            db.diary().putAccount(acc)
            val bundle = DiarySyncBundle(
                providerId = DiaryProviderId.MESH,
                student = DiaryStudentProfile("s234", "Тест", "10А", "Школа"),
                subjects = listOf(ExternalSubject("10", "Алгебра", listed = true)),
                lessons = listOf(
                    ExternalLesson(
                        externalId = "mesh-past", subjectExternalId = "10", subjectName = "Алгебра",
                        dateIso = pastDay.toString(), weekday = pastDay.dayOfWeek.value, position = 1,
                        startMinute = 510, endMinute = 555, room = "301", teacher = "Петрова Ольга",
                        replaced = true, replacementNote = "Замена"
                    ),
                    ExternalLesson(
                        externalId = "mesh-today", subjectExternalId = "10", subjectName = "Алгебра",
                        dateIso = today.toString(), weekday = today.dayOfWeek.value, position = 1,
                        startMinute = 510, endMinute = 555, room = "301", teacher = "Иванова Анна"
                    )
                ),
                liveGradeFeed = true
            )
            repo.editFromDiary { curr ->
                DiaryBundleMerger.merge(acc, bundle, curr, emptyList(), emptyList(), emptyList(), emptyList(), 2L).nextData
            }
            val snap = repo.snapshot()
            assertEquals(ScheduleSource.MESH, snap.scheduleSource)
            assertEquals(ScheduleSource.MESH, snap.config.scheduleSource)
            assertTrue("Old local weekly lesson must be removed", snap.lessons.none { it.id == "loc-w" })
            assertTrue("Old local override must be removed", snap.overrides.none { it.id == "loc-ovr" })
            assertEquals("Петрова Ольга", snap.day(pastDay).single().lesson.teacher)
            assertEquals("Иванова Анна", snap.day(today).single().lesson.teacher)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
