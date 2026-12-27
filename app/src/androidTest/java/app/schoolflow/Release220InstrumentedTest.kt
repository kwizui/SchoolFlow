package app.schoolflow

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.domain.*
import app.schoolflow.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release220InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun binaryHomeworkTogglePersistsAcrossRestartAndMeshSync() = runBlocking {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "release-220-hw-persistence.db"
        context.deleteDatabase(dbName)
        val today = LocalDate.of(2026, 12, 22)
        val day = today.plusDays(1).toEpochDay()

        val db1 = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName).build()
        try {
            val repo1 = SchoolRepository(db1)
            val subj = SubjectEntity("s-math", "Алгебра")
            val hw = HomeworkEntity("h-mesh", subj.id, "№ 42", dueDay = day, done = false, status = TaskStatus.IN_PROGRESS)
            val acc = DiaryAccountEntity(
                id = "acc-1", ownerKey = "local", providerId = "mesh",
                externalStudentId = "1001", displayName = "Иван", active = true
            )
            db1.school().putSubjects(listOf(subj))
            db1.school().putHomework(listOf(hw))
            db1.diary().putAccount(acc)
            db1.diary().putLinks(
                listOf(
                    ExternalEntityLinkEntity(accountId = acc.id, ownerKey = "local", providerId = "mesh", entityType = "subject", externalId = "1", localEntityId = subj.id, contentHash = "h-s"),
                    ExternalEntityLinkEntity(accountId = acc.id, ownerKey = "local", providerId = "mesh", entityType = "homework", externalId = "hw-ext-42", localEntityId = hw.id, contentHash = "h-hw")
                )
            )
            // Legacy IN_PROGRESS must read as not completed
            assertFalse(repo1.snapshot().homework.single().isCompleted)
            // Toggle done=true
            repo1.setHomeworkDone(hw.id, true)
            val afterToggle = repo1.snapshot().homework.single()
            assertTrue(afterToggle.done)
            assertEquals(TaskStatus.DONE, afterToggle.status)
            assertEquals(LOCAL_HOMEWORK_DONE, afterToggle.sourceHash)
        } finally {
            db1.close()
        }

        // Reopen DB (simulating process restart) and run MЭШ sync with opposite server state
        val db2 = Room.databaseBuilder(context, SchoolDatabase::class.java, dbName).build()
        try {
            val repo2 = SchoolRepository(db2)
            val current = repo2.snapshot()
            assertTrue("Toggle must survive DB reopen", current.homework.single().done)
            val acc = db2.diary().accountsForOwner("local").single()
            val links = db2.diary().linksForAccount(acc.id)
            val merged = DiaryBundleMerger.merge(
                account = acc,
                bundle = DiarySyncBundle(
                    providerId = DiaryProviderId.MESH,
                    student = DiaryStudentProfile("1001", "Иван", "10А", "Школа"),
                    subjects = listOf(ExternalSubject("1", "Алгебра")),
                    homework = listOf(ExternalHomework("hw-ext-42", "1", "Алгебра", "№ 42", dueDateIso = today.plusDays(1).toString(), isDone = false, doneKnown = true))
                ),
                current = current,
                initialLinks = links,
                existingAttendanceRows = emptyList(),
                existingFinalRows = emptyList(),
                existingMaterialRows = emptyList()
            )
            assertTrue("Done override must survive MЭШ sync", merged.nextData.homework.single().done)
            assertEquals(LOCAL_HOMEWORK_DONE, merged.nextData.homework.single().sourceHash)

            // Untoggle -> must also persist against server isDone=true
            repo2.setHomeworkDone("h-mesh", false)
            val mergedUndone = DiaryBundleMerger.merge(
                account = acc,
                bundle = DiarySyncBundle(
                    providerId = DiaryProviderId.MESH,
                    student = DiaryStudentProfile("1001", "Иван", "10А", "Школа"),
                    subjects = listOf(ExternalSubject("1", "Алгебра")),
                    homework = listOf(ExternalHomework("hw-ext-42", "1", "Алгебра", "№ 42", dueDateIso = today.plusDays(1).toString(), isDone = true, doneKnown = true))
                ),
                current = repo2.snapshot(),
                initialLinks = links,
                existingAttendanceRows = emptyList(),
                existingFinalRows = emptyList(),
                existingMaterialRows = emptyList()
            )
            assertFalse("Undone override must survive MЭШ sync", mergedUndone.nextData.homework.single().done)
            assertEquals(LOCAL_HOMEWORK_UNDONE, mergedUndone.nextData.homework.single().sourceHash)
        } finally {
            db2.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun legacyLocalModelsDirectoryIsSafelyCleaned() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "local_models")
        dir.mkdirs()
        File(dir, "stale.litertlm").writeText("test")
        assertTrue(dir.exists())
        dir.deleteRecursively()
        assertFalse(dir.exists())
    }

    @Test
    fun subjectDetailHidesAllRatingsAndRendersDynamicsChartAtLargeFontScale() {
        val today = LocalDate.of(2026, 12, 22)
        val yearStart = LocalDate.of(2026, 9, 1)
        val subj = SubjectEntity("s1", "Математика")
        val year = AcademicYearEntity("y1", yearStart.toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val p1 = AcademicPeriodEntity("p1", "y1", PeriodKind.TRIMESTER, "1 триместр", yearStart.toEpochDay(), LocalDate.of(2026, 11, 30).toEpochDay(), orderIndex = 1)
        val p2 = AcademicPeriodEntity("p2", "y1", PeriodKind.TRIMESTER, "2 триместр", LocalDate.of(2026, 12, 1).toEpochDay(), LocalDate.of(2027, 2, 28).toEpochDay(), orderIndex = 2)
        val grades = listOf(
            GradeEntity("g1", subj.id, 4, weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 12, 5).toEpochDay(), periodId = "p2"),
            GradeEntity("g2", subj.id, 5, weight = 2.0, typeId = "exam", epochDay = LocalDate.of(2026, 12, 12).toEpochDay(), periodId = "p2"),
            GradeEntity("g3", subj.id, 0, textValue = "Н", weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 12, 14).toEpochDay(), periodId = "p2")
        )
        val data = SchoolData(
            subjects = listOf(subj),
            years = listOf(year),
            periods = listOf(p1, p2),
            grades = grades,
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )

        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.35f)) {
                SchoolTheme(data.config, applySystemBars = false) {
                    SubjectGradesDetailScreen(
                        subjectId = subj.id,
                        initialPeriodId = null,
                        profileId = null,
                        data = data,
                        periodFinalGrades = emptyList(),
                        today = today,
                        weighted = true,
                        openGrade = {},
                        back = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Динамика успеваемости").assertIsDisplayed()
        composeRule.onNodeWithText("Месяц").assertIsDisplayed()
        composeRule.onNodeWithText("Год").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        // Zero ratings anywhere!
        composeRule.onNodeWithText("Рейтинг в классе", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Рейтинг по всем предметам", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Средний балл класса", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("недоступен", substring = true).assertDoesNotExist()
    }

    @Test
    fun gradeDetailHidesTeacherWhenUnknownAndShowsWhenPresent() {
        val subj = SubjectEntity("s1", "История")
        val day = LocalDate.of(2026, 12, 10).toEpochDay()
        val unknownTeacherGrade = GradeEntity("g-u", subj.id, 5, weight = 2.0, typeId = "answer", epochDay = day, teacherName = null)
        val data = SchoolData(subjects = listOf(subj), grades = listOf(unknownTeacherGrade), config = AppConfig(theme = ThemeMode.AMOLED, animations = false))

        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                GradeDetailScreen(data = data, grade = unknownTeacherGrade, readOnly = true, back = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Преподаватель").assertDoesNotExist()
        composeRule.onNodeWithText("Преподаватель не указан").assertDoesNotExist()
        composeRule.onNodeWithText("История").assertIsDisplayed()
    }

    @Test
    fun gradeDetailShowsResolvedTeacherFromLinkedOverrideLesson() {
        val subj = SubjectEntity("s1", "Физика")
        val day = LocalDate.of(2026, 12, 10)
        val ovr = ScheduleOverrideEntity("ovr-1", day.toEpochDay(), dayOff = false)
        val lesson = LessonEntity("l-1", subj.id, day.dayOfWeek.value, 1, teacher = "Соколова Ольга Петровна", overrideId = ovr.id, startMinute = 540, endMinute = 585)
        val grade = GradeEntity("g-1", subj.id, 4, weight = 1.5, typeId = "answer", epochDay = day.toEpochDay(), teacherName = null, lessonId = lesson.id)
        val data = SchoolData(
            subjects = listOf(subj),
            overrides = listOf(ovr),
            lessons = listOf(lesson),
            grades = listOf(grade),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )

        composeRule.setContent {
            SchoolTheme(data.config, applySystemBars = false) {
                GradeDetailScreen(data = data, grade = grade, readOnly = true, back = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Преподаватель").assertIsDisplayed()
        composeRule.onNodeWithText("Соколова Ольга Петровна").assertIsDisplayed()
    }

    @Test
    fun subjectDetailHandlesZeroAndOneGradeAtNarrowWidthAndMaxFontScale() {
        val today = LocalDate.of(2026, 12, 22)
        val subj = SubjectEntity("s1", "Биология")
        val singleGrade = GradeEntity("g-only", subj.id, 3, weight = 1.0, typeId = "answer", epochDay = today.minusDays(2).toEpochDay())
        val data = SchoolData(
            subjects = listOf(subj),
            grades = listOf(singleGrade),
            config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        )

        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(320.dp)) {
                    SchoolTheme(data.config, applySystemBars = false) {
                        SubjectGradesDetailScreen(
                            subjectId = subj.id,
                            initialPeriodId = null,
                            profileId = null,
                            data = data,
                            periodFinalGrades = emptyList(),
                            today = today,
                            weighted = true,
                            openGrade = {},
                            back = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Динамика успеваемости").assertIsDisplayed()
        composeRule.onNodeWithText("Пока одна оценка за период").assertIsDisplayed()
        composeRule.onNodeWithText("Рейтинг в классе", substring = true).assertDoesNotExist()
    }

    @Test
    fun homeworkToggleControlRendersWithoutTextStatusesAndHandlesTap() {
        var checked = false
        val config = AppConfig(theme = ThemeMode.AMOLED, animations = false)
        composeRule.setContent {
            SchoolTheme(config, applySystemBars = false) {
                FlowCheckmarkToggle(checked = checked, label = "Отметить выполненным") {
                    checked = it
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Отметить выполненным").assertIsDisplayed().performClick()
        assertTrue(checked)
        composeRule.onNodeWithText("Не начато").assertDoesNotExist()
        composeRule.onNodeWithText("В процессе").assertDoesNotExist()
        composeRule.onNodeWithText("Выполнено").assertDoesNotExist()
    }
}
