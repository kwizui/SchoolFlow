package app.schoolflow

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.schoolflow.data.AppConfig
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.ThemeMode
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import app.schoolflow.ui.MeshLessonScreen
import app.schoolflow.ui.SchoolTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class Release251LessonUiInstrumentedTest {

    @get:Rule
    val rule = createComposeRule()

    private val testDate = LocalDate.of(2026, 12, 24)
    private val subject = SubjectEntity(id = "hist", name = "История", color = 0)
    private val lesson = LessonEntity(
        id = "les-1",
        subjectId = "hist",
        weekday = testDate.dayOfWeek.value,
        position = 1,
        startMinute = 540,
        endMinute = 585
    )
    private val schoolData = SchoolData(
        subjects = listOf(subject),
        lessons = listOf(lesson)
    )

    @Test
    fun singleViewOnlyLessonMaterialShowsSingularButtonAndNoCdzLaunch() {
        val mat = StudyMaterialEntity(
            id = "m1", accountId = "a1", ownerKey = "local", homeworkId = null,
            lessonId = "les-1", dueEpochDay = testDate.toEpochDay(),
            subjectId = "hist", subjectName = "История", externalId = "assigned:1:1",
            title = "Презентация по XVI веку", materialType = StudyMaterialType.CDZ.name, status = "Изучить",
            url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
        )
        val cls = mapOf(
            CdzContentClassifier.canonicalKey(mat) to CdzContentClassification.ViewOnly(
                hasPresentation = true, contentUrl = mat.url, contentFingerprint = CdzContentClassifier.fingerprint(mat)
            )
        )
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                MeshLessonScreen(
                    data = schoolData, id = "les-1", date = testDate,
                    homework = emptyList(), materials = listOf(mat),
                    initialTaskId = null, homeworkLoaded = true,
                    classifications = cls,
                    fetchTopic = null, loadAttachment = { error("unused") },
                    openGrade = {}, back = {}
                )
            }
        }
        rule.onNodeWithText("Посмотреть материал к уроку").assertIsDisplayed()
        rule.onNodeWithText("Пройти ЦДЗ").assertDoesNotExist()
        rule.onNodeWithText("Цифровые задания").assertDoesNotExist()
    }

    @Test
    fun multipleViewOnlyMaterialsShowPluralButtonAndSeparateInteractiveCdz() {
        val m1 = StudyMaterialEntity(
            id = "m1", accountId = "a1", ownerKey = "local", homeworkId = null,
            lessonId = "les-1", dueEpochDay = testDate.toEpochDay(),
            subjectId = "hist", subjectName = "История", externalId = "assigned:1:1",
            title = "Конспект", materialType = StudyMaterialType.CDZ.name, status = "Изучить",
            url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
        )
        val m2 = m1.copy(
            id = "m2", externalId = "assigned:1:2", title = "Видеоурок",
            url = "https://uchebnik.mos.ru/cms/materials/22222222-2222-3333-4444-555555555555/launch"
        )
        val mQuiz = m1.copy(
            id = "m3", externalId = "assigned:1:3", title = "Тест по теме", status = "Пройти",
            url = "https://uchebnik.mos.ru/exam/challenge/55555"
        )
        val hw = HomeworkEntity(
            id = "hw-1", subjectId = "hist", dueDay = testDate.toEpochDay(), text = "Читать параграф 16"
        )
        val cls = mapOf(
            CdzContentClassifier.canonicalKey(m1) to CdzContentClassification.ViewOnly(hasDocument = true, contentUrl = m1.url, contentFingerprint = CdzContentClassifier.fingerprint(m1)),
            CdzContentClassifier.canonicalKey(m2) to CdzContentClassification.ViewOnly(hasVideo = true, contentUrl = m2.url, contentFingerprint = CdzContentClassifier.fingerprint(m2)),
            CdzContentClassifier.canonicalKey(mQuiz) to CdzContentClassification.Interactive(questionCount = 3, challengeId = "55555", sourceUrl = mQuiz.url, contentFingerprint = CdzContentClassifier.fingerprint(mQuiz))
        )
        rule.setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = true), applySystemBars = false) {
                MeshLessonScreen(
                    data = schoolData, id = "les-1", date = testDate,
                    homework = listOf(hw), materials = listOf(m1, m2, mQuiz),
                    initialTaskId = null, homeworkLoaded = true,
                    classifications = cls,
                    fetchTopic = null, loadAttachment = { error("unused") },
                    openGrade = {}, back = {}
                )
            }
        }
        rule.onNodeWithText("Посмотреть материалы к уроку").assertIsDisplayed()
        rule.onNodeWithText("Цифровые задания").assertIsDisplayed()
        rule.onNodeWithText("Пройти ЦДЗ").assertIsDisplayed()
        rule.onNodeWithText("Читать параграф 16").assertIsDisplayed()
    }
}
