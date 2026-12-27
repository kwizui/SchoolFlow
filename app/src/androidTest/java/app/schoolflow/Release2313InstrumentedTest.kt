package app.schoolflow

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.AppConfig
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalBlankSlot
import app.schoolflow.digital.DigitalMatchingPair
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionRenderer
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.ui.GradeDetailScreen
import app.schoolflow.ui.HomeworkHeaderBar
import app.schoolflow.ui.ScheduleScreenBody
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.ui.TaskDetailSheet
import app.schoolflow.ui.dateFull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs

class Release2313InstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun saveScreenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.waitForIdleSync()
        Thread.sleep(300)
        val dir = File(inst.targetContext.getExternalFilesDir(null), "qa2313")
        dir.mkdirs()
        val bmp: Bitmap = inst.uiAutomation.takeScreenshot() ?: return
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    @Test
    fun matchingInputSplitsWidthEquallyAndSupportsTwoTapRebind() {
        val q = DigitalQuestion(
            id = "m-eq",
            index = 0,
            type = DigitalQuestionType.MATCHING,
            prompt = "Установите соответствие между началом и окончанием предложения:",
            matchingPairs = listOf(
                DigitalMatchingPair("l1", "Short", "r1", "OK"),
                DigitalMatchingPair(
                    "l2",
                    "If I had known about the exam schedule earlier",
                    "r2",
                    "I would have revised every single topic carefully before the test started"
                ),
                DigitalMatchingPair("l3", "Third conditional", "r3", "Describes an unreal situation in the past with an imagined result")
            )
        )
        var currentAnswer by mutableStateOf<DigitalAnswer>(
            DigitalAnswer.Matching(
                mapOf(
                    "l1" to "r1",
                    "l2" to "r2"
                )
            )
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.background(Color.Black).statusBarsPadding().padding(16.dp)) {
                    DigitalQuestionRenderer(
                        question = q,
                        answer = currentAnswer,
                        onAnswerChange = { currentAnswer = it },
                        onOpenOfficialUrl = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        saveScreenshot("matching_wide_connected")

        val leftBounds = composeRule.onNodeWithText(
            "If I had known about the exam schedule earlier",
            useUnmergedTree = true
        ).getUnclippedBoundsInRoot()
        val rightBounds = composeRule.onAllNodesWithText(
            "I would have revised every single topic carefully before the test started",
            useUnmergedTree = true
        ).onFirst().getUnclippedBoundsInRoot()
        val leftWidth = (leftBounds.right - leftBounds.left).value
        val rightWidth = (rightBounds.right - rightBounds.left).value
        assertTrue("Left text must not collapse (leftWidth=$leftWidth dp)", leftWidth >= 100f)
        assertTrue("Left and right widths should be roughly equal (left=$leftWidth, right=$rightWidth)", abs(leftWidth - rightWidth) <= 16f)

        // Two-tap flow: select l3 -> tap r3; then rebind r1 from l1 -> l3 (no duplicate reuse!)
        composeRule.onNodeWithText("Third conditional").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Describes an unreal situation in the past with an imagined result").performClick()
        composeRule.waitForIdle()
        assertEquals("r3", (currentAnswer as DigitalAnswer.Matching).pairs["l3"])

        composeRule.onNodeWithText("Third conditional").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("OK", useUnmergedTree = true).onLast().performClick()
        composeRule.waitForIdle()
        val rebound = (currentAnswer as DigitalAnswer.Matching).pairs
        assertEquals("r1", rebound["l3"])
        assertEquals("Rebound target r1 must be removed from l1", null, rebound["l1"])
    }

    @Test
    fun matchingInputStacksVerticallyOnNarrowWidthAndLargeFontScale() {
        val q = DigitalQuestion(
            id = "m-narrow",
            index = 0,
            type = DigitalQuestionType.MATCHING,
            prompt = "Сопоставьте термины и определения:",
            matchingPairs = listOf(
                DigitalMatchingPair(
                    "l1",
                    "Длинная левая формулировка условия задания",
                    "r1",
                    "Не менее длинное пояснение правой части для проверки адаптивной вёрстки"
                )
            )
        )
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.4f)) {
                SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                    Box(Modifier.width(320.dp).background(Color.Black).statusBarsPadding().padding(12.dp)) {
                        DigitalQuestionRenderer(
                            question = q,
                            answer = DigitalAnswer.Matching(mapOf("l1" to "r1")),
                            onAnswerChange = {},
                            onOpenOfficialUrl = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        saveScreenshot("matching_narrow_fontscale")
        composeRule.onNodeWithText("↓").assertIsDisplayed()
        composeRule.onNodeWithText("→").assertDoesNotExist()
    }

    @Test
    fun fillBlanksPreviewPreventsWordFusionLikeIntohad() {
        val q = DigitalQuestion(
            id = "fb-2313",
            index = 0,
            type = DigitalQuestionType.FILL_BLANKS,
            prompt = "Put the verb in brackets into the right form.",
            blankTemplate = "If she into{p1} checked earlier, it would work.",
            blankTemplateReplacesPrompt = false,
            blankSlots = listOf(DigitalBlankSlot(id = "p1", textId = "s-1", position = 1))
        )
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.background(Color.Black).padding(16.dp)) {
                    DigitalQuestionRenderer(
                        question = q,
                        answer = DigitalAnswer.FillBlanks(mapOf("p1" to "had")),
                        onAnswerChange = {},
                        onOpenOfficialUrl = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Put the verb in brackets into the right form.").assertIsDisplayed()
        composeRule.onNodeWithText("into had", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("intohad", substring = true).assertDoesNotExist()
    }

    @Test
    fun gradeDetailShowsPermanentCommentSectionForNonNumericAndLongComment() {
        val subj = SubjectEntity("alg", "Алгебра")
        val day = LocalDate.of(2026, 12, 10)
        val lesson = LessonEntity("l-alg", subj.id, day.dayOfWeek.value, 1, teacher = "Соколова Ольга Петровна", startMinute = 510, endMinute = 555)
        val nvGrade = GradeEntity("g-nv", subj.id, 0, weight = 1.0, typeId = "answer", textValue = "НВ", epochDay = day.toEpochDay(), lessonId = lesson.id, comment = "")
        val data = SchoolData(
            subjects = listOf(subj),
            lessons = listOf(lesson),
            grades = listOf(nvGrade),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )
        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                GradeDetailScreen(data = data, grade = nvGrade, readOnly = true, back = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("НВ").assertIsDisplayed()
        composeRule.onNodeWithText("Соколова Ольга Петровна").assertIsDisplayed()
        composeRule.onNodeWithText("Комментарий преподавателя").assertIsDisplayed()
        composeRule.onNodeWithText("Комментарий отсутствует").assertIsDisplayed()
    }

    @Test
    fun meshReadOnlyHeaderHidesPlusButton() {
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                Box(Modifier.background(Color.Black)) {
                    HomeworkHeaderBar(
                        showSearch = false,
                        isSearching = false,
                        meshReadOnly = true,
                        onToggleSearch = {},
                        onOpenImport = {},
                        onAddHomework = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Новое задание").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Поиск").assertIsDisplayed()
    }

    @Test
    fun meshReadOnlyDetailSheetHidesEditArchiveDelete() {
        val subj = SubjectEntity("phys", "Физика")
        val hw = HomeworkEntity(id = "hw-ro", subjectId = subj.id, dueDay = 20_445L, title = "§ 12", text = "Решить № 1–3")
        composeRule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                TaskDetailSheet(
                    task = hw,
                    readOnly = true,
                    resources = emptyList(),
                    loadAttachment = { throw java.io.IOException() },
                    subject = subj,
                    close = {},
                    onEdit = {},
                    onToggleDone = {},
                    onToggleSubtask = {},
                    onArchiveToggle = {},
                    onDelete = {},
                    onPreviewPhoto = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Редактировать").assertDoesNotExist()
        composeRule.onNodeWithText("В архив").assertDoesNotExist()
        composeRule.onNodeWithText("Удалить").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Отметить выполненным").assertIsDisplayed()
    }

    @Test
    fun gradeDetailShowsFullLongMultiLineTeacherComment() {
        val tail = "Обязательно повторить свойства логарифмов к пятнице."
        val longComment = "Первая строка комментария.\n" + "Развёрнутый отзыв преподавателя по работе. ".repeat(12) + "\n" + tail
        val subj = SubjectEntity("alg", "Алгебра")
        val day = LocalDate.of(2026, 12, 10)
        val grade = GradeEntity("g-long", subj.id, 4, weight = 1.0, typeId = "answer", epochDay = day.toEpochDay(), comment = longComment)
        val data = SchoolData(
            subjects = listOf(subj),
            grades = listOf(grade),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )
        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                GradeDetailScreen(data = data, grade = grade, readOnly = true, back = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Комментарий преподавателя").assertIsDisplayed()
        composeRule.onNodeWithText(tail, substring = true).assertIsDisplayed()
    }

    @Test
    fun scheduleScreenHorizontalSwipeSwitchesDay() {
        val zone = ZoneId.of("Europe/Moscow")
        val today = LocalDate.of(2026, 12, 22)
        val now = ZonedDateTime.of(today.atTime(10, 0), zone)
        val math = SubjectEntity("m1", "Математика")
        val phys = SubjectEntity("p1", "Физика")
        val data = SchoolData(
            subjects = listOf(math, phys),
            lessons = listOf(
                LessonEntity("lm", math.id, today.dayOfWeek.value, 1, startMinute = 510, endMinute = 555),
                LessonEntity("lp", phys.id, today.plusDays(1).dayOfWeek.value, 1, startMinute = 510, endMinute = 555)
            ),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )
        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                ScheduleScreenBody(
                    data = data,
                    time = now,
                    requestedDate = null,
                    consumeDate = {},
                    openLesson = { _, _ -> }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(dateFull(today)).assertIsDisplayed()
        composeRule.onNodeWithText(dateFull(today)).performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(dateFull(today.plusDays(1))).assertIsDisplayed()
    }
}
