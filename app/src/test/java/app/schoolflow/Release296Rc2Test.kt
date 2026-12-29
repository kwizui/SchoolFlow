package app.schoolflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class Release296Rc2Test {

    private fun src(rel: String): String =
        File("src/main/java/app/schoolflow/$rel").let { if (it.isFile) it else File("app/src/main/java/app/schoolflow/$rel") }.readText()

    @Test fun versionIs296Rc2Code98() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.7-rc3-dev" else "2.9.7-rc3"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(99, BuildConfig.VERSION_CODE)
        val gradle = File("build.gradle.kts").let { if (it.isFile) it else File("app/build.gradle.kts") }.readText()
        assertTrue(gradle.contains("versionCode = 99"))
        assertTrue(gradle.contains("""versionName = "2.9.7-rc3""""))
    }

    @Test fun gradesUiIsRestoredAndHasWorkbooksThirdItemAndFramelessEmptyState() {
        val grades = src("ui/GradesScreen.kt")
        val journal = src("ui/JournalComponents.kt")
        val subjectDetail = src("ui/SubjectGradesDetailScreen.kt")
        val gradeDetail = src("ui/GradeComponents.kt")
        val meshLesson = src("ui/MeshLessonScreen.kt")
        val today = src("ui/Today.kt")
        val root = src("ui/Root.kt")

        // Restored original grades card sizes/layouts.
        assertTrue(journal.contains("visualSize = 48.dp"))
        assertFalse(grades.contains("JournalPanel(open = open, compact = true)"))
        assertFalse(subjectDetail.contains("JournalPanel(compact = true)"))
        assertTrue(gradeDetail.contains("resolveGradeTeacher(data, grade, readOnly)"))
        assertFalse(gradeDetail.contains("gradeTeacherLabel("))
        assertFalse(grades.contains("gradeTeacherLabel("))
        assertFalse(meshLesson.contains("gradeTeacherLabel("))
        assertFalse(today.contains("gradeTeacherLabel("))

        // Electronic Notebooks is the 3rd link directly after Class Rating.
        val idxFinal = grades.indexOf("""item("final-grades")""")
        val idxRating = grades.indexOf("""item("class-rating")""")
        val idxWorkbooks = grades.indexOf("""item("workbooks")""")
        val idxOlympiads = grades.indexOf("""item("olympiads")""")
        assertTrue(idxFinal in 0 until idxRating)
        assertTrue(idxRating < idxWorkbooks)
        assertTrue(idxWorkbooks < idxOlympiads)
        assertTrue(grades.contains(""""Электронные тетради""""))
        assertTrue(root.contains("openWorkbooks = {"))

        // Empty week by date renders plain "Оценок нет" without a rectangular JournalMessage box.
        assertFalse(grades.contains("""JournalMessage("За эту неделю оценок нет")"""))
        assertTrue(grades.contains("""item("week-empty")"""))
        assertTrue(grades.contains(""""Оценок нет""""))
    }

    @Test fun lightThemeIsSupportedAcrossAllScreensWithoutForcedAmoledOverrides() {
        val root = src("ui/Root.kt")
        val journal = src("ui/JournalComponents.kt")
        val meshSchedule = src("ui/MeshScheduleScreen.kt")
        val classRating = src("rating/ClassRatingScreen.kt")
        val banner = src("ui/MeshConnectionBanner.kt")
        val schoolAccounts = src("ui/SchoolAccountsScreen.kt")
        val homework = src("ui/Homework.kt")
        val workbookScreens = src("ui/WorkbookScreens.kt")
        val workbookLesson = src("ui/WorkbookLessonUi.kt")
        val attachments = src("ui/MeshHomeworkAttachments.kt")
        val digitalScreen = src("digital/DigitalAssignmentScreen.kt")
        val digitalRenderer = src("digital/DigitalQuestionRenderer.kt")
        val delayedTimer = src("digital/DelayedSubmitTimer.kt")
        val cdzRenderer = src("digital/engine/CdzRenderer.kt")
        val theme = src("ui/Theme.kt")

        // Dynamic theme tokens rather than frozen AMOLED constants.
        assertFalse(root.contains("copy(theme = ThemeMode.AMOLED)"))
        assertFalse(root.contains("if (academicTheme) amoledColors"))
        assertFalse(journal.contains("copy(theme = ThemeMode.AMOLED)"))
        assertTrue(journal.contains("val JournalBackground: Color @Composable get() = LocalFlow.current.background"))
        assertTrue(meshSchedule.contains("val CurrentLessonTint: Color @Composable get() = LocalFlow.current.raised"))

        // No hardcoded black screen backgrounds in secondary modules.
        assertFalse(classRating.contains(".background(Color.Black)"))
        assertFalse(banner.contains("Color(0xFF000000)"))
        assertFalse(schoolAccounts.contains("Color(0xFF000000)"))
        assertFalse(homework.contains("Color(0xFF101012)"))
        assertFalse(workbookScreens.contains(".background(Color.Black)"))
        assertFalse(workbookLesson.contains(".background(Color.Black)"))
        assertFalse(attachments.contains(".background(Color.Black)"))
        assertFalse(digitalScreen.contains("Color(0xFF000000)"))
        assertFalse(digitalRenderer.contains("Color(0xFF101012)"))
        assertFalse(delayedTimer.contains("Color(0xFF000000)"))
        assertFalse(cdzRenderer.contains("Color(0xFF101012)"))

        // Window background updates live with theme changes.
        assertTrue(theme.contains("ColorDrawable(palette.background.toArgb())"))
    }
}
