package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.SessionDiagnostics
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAssignmentMapper
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalAssignmentSummary
import app.schoolflow.digital.DigitalQuestionAvailability
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.engine.CdzClassificationCoordinator
import app.schoolflow.digital.engine.CdzClassificationErrorKind
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release251ContentClassifierTest {

    @Before
    fun setUp() {
        SessionDiagnostics.clear()
        SessionDiagnostics.logcatEnabled = false
        RequestCoordinator.shared.clearRestrictionsForTests()
    }

    @Test
    fun versionIs251AlphaV84() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun classifiesTheoryPresentationAndVideoMaterialsAsViewOnly() {
        val theory = CdzContentClassifier.classifyRawJson(
            """{"type":"lesson_material","type_name":"Учебный материал","theory":"Подробный теоретический конспект по теме уравнения."}""",
            sourceUrl = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
        )
        assertTrue(theory is CdzContentClassification.ViewOnly)
        assertFalse(theory.canLaunchCdz)
        assertTrue(theory.hasViewableContent)

        val presentation = CdzContentClassifier.classifyRawJson(
            """{"type":"presentation","type_name":"Презентация","slides":[{"title":"Слайд 1"}],"urls":[{"url":"https://uchebnik.mos.ru/files/deck.pptx"}]}"""
        )
        assertTrue(presentation is CdzContentClassification.ViewOnly)
        assertTrue((presentation as CdzContentClassification.ViewOnly).hasPresentation)
        assertFalse(presentation.canLaunchCdz)

        val video = CdzContentClassifier.classifyRawJson(
            """{"type":"video","type_name":"Видео","urls":[{"url":"https://uchebnik.mos.ru/media/lesson.mp4"}]}"""
        )
        assertTrue(video is CdzContentClassification.ViewOnly)
        assertTrue((video as CdzContentClassification.ViewOnly).hasVideo)
        assertFalse(video.canLaunchCdz)
    }

    @Test
    fun classifiesSingleQuestionMultiQuestionAndMixedMaterialsAccurately() {
        val singleQ = CdzContentClassifier.classifyRawJson(
            """{
              "challenge_test_groups": [{
                "test_group_num": 1,
                "challenge_tasks": [{
                  "id": 101,
                  "task_order": 1,
                  "question_elements": [{"type": "content/text", "text": "2+2?"}],
                  "answer": {"type": "answer/number"}
                }]
              }]
            }""",
            sourceUrl = "https://uchebnik.mos.ru/exam/challenge/1001"
        )
        assertTrue(singleQ is CdzContentClassification.Interactive)
        assertEquals(1, (singleQ as CdzContentClassification.Interactive).questionCount)
        assertTrue(singleQ.canLaunchCdz)

        val multiQ = CdzContentClassifier.classifyRawJson(
            """{
              "challenge_test_groups": [{
                "test_group_num": 1,
                "challenge_tasks": [
                  {"id": 201, "task_order": 1, "question_elements": [{"type":"content/text","text":"Q1"}], "answer": {"type":"answer/single","options":[{"id":"a","text":"1"}]}},
                  {"id": 202, "task_order": 2, "question_elements": [{"type":"content/text","text":"Q2"}], "answer": {"type":"answer/number"}}
                ]
              }]
            }""",
            sourceUrl = "https://uchebnik.mos.ru/exam/challenge/1002"
        )
        assertTrue(multiQ is CdzContentClassification.Interactive)
        assertEquals(2, (multiQ as CdzContentClassification.Interactive).questionCount)

        val mixed = CdzContentClassifier.classifyRawJson(
            """{
              "type": "lesson_material",
              "theory": "Теоретическое объяснение закона сохранения импульса.",
              "materials": [
                {"type": "video", "url": "https://uchebnik.mos.ru/media/clip.mp4"},
                {"answer": {"type": "answer/number"}, "question_elements": [{"type":"content/text","text":"p=?"}]}
              ]
            }""",
            sourceUrl = "https://uchebnik.mos.ru/cms/materials/aaaa1111-2222-3333-4444-555555555555/launch"
        )
        assertTrue(mixed is CdzContentClassification.Mixed)
        val mx = mixed as CdzContentClassification.Mixed
        assertEquals(1, mx.questionCount)
        assertTrue(mx.canLaunchCdz)
        assertTrue(mx.hasViewableContent)
        assertTrue(mx.theoryBlocks.isNotEmpty())
    }

    @Test
    fun handlesUnknownFormatParseErrorAndLoadErrorWithoutMisclassifyingAsViewOnly() {
        val unknown = CdzContentClassifier.classifyRawJson(
            """{"foo":"bar","baz":123}""",
            sourceUrl = "https://example.org/unknown-widget"
        )
        assertTrue(unknown is CdzContentClassification.Unsupported)
        assertFalse(unknown.canLaunchCdz)

        // Real live МЭШ CMS v5 CamelCase types captured during emulator verification:
        val lessonTemplate = CdzContentClassifier.classifyRawJson(
            """{"type":"LessonTemplate","business_type":"material","title":"Обобщение","urls":[{"url":"https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"}]}"""
        )
        assertTrue("LessonTemplate without questions must be ViewOnly", lessonTemplate is CdzContentClassification.ViewOnly)
        assertFalse(lessonTemplate.canLaunchCdz)

        val fizikonModule = CdzContentClassifier.classifyRawJson(
            """{"type":"FizikonModule","title":"Модуль","urls":[{"url":"https://uchebnik.mos.ru/cms/materials/22222222-2222-3333-4444-555555555555/launch"}]}"""
        )
        assertTrue("FizikonModule must be Unsupported(fizikon)", fizikonModule is CdzContentClassification.Unsupported)
        assertEquals("fizikon", (fizikonModule as CdzContentClassification.Unsupported).rawType)
        assertFalse(fizikonModule.canLaunchCdz)

        val parseErr = CdzContentClassifier.classifyRawJson("{not valid json")
        assertTrue(parseErr is CdzContentClassification.Error)
        assertEquals(CdzClassificationErrorKind.PARSE_ERROR, (parseErr as CdzContentClassification.Error).kind)
        assertFalse(parseErr.retryable)

        val netErr = CdzContentClassifier.classifyError(MeshCdzNetworkException("offline", IOException("timeout")))
        assertEquals(CdzClassificationErrorKind.NETWORK, netErr.kind)
        assertTrue(netErr.retryable)
    }

    @Test
    fun multipleMaterialsInOneLessonAreSeparatedConsistentlyWithHomework() {
        val hw = HomeworkEntity(id = "hw-1", subjectId = "phys", dueDay = LocalDate.of(2026, 12, 26).toEpochDay(), text = "Параграф 5")
        val viewMat = StudyMaterialEntity(
            id = "m-view", accountId = "a1", ownerKey = "local", homeworkId = hw.id,
            subjectId = "phys", subjectName = "Физика", externalId = "assigned:1:v",
            title = "Презентация к уроку", materialType = StudyMaterialType.CDZ.name, status = "Изучить",
            url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch"
        )
        val quizMat = StudyMaterialEntity(
            id = "m-quiz", accountId = "a1", ownerKey = "local", homeworkId = hw.id,
            subjectId = "phys", subjectName = "Физика", externalId = "assigned:1:q",
            title = "Тренировочный тест", materialType = StudyMaterialType.CDZ.name, status = "Пройти",
            url = "https://uchebnik.mos.ru/exam/challenge/44444"
        )
        val unknownMat = StudyMaterialEntity(
            id = "m-ext", accountId = "a1", ownerKey = "local", homeworkId = hw.id,
            subjectId = "phys", subjectName = "Физика", externalId = "assigned:1:e",
            title = "Внешний модуль", materialType = StudyMaterialType.CDZ.name, status = "Пройти",
            url = "https://education.fizikon.ru/module/99"
        )
        val classMap = mapOf(
            CdzContentClassifier.canonicalKey(viewMat) to CdzContentClassification.ViewOnly(
                hasPresentation = true, contentUrl = viewMat.url, contentFingerprint = CdzContentClassifier.fingerprint(viewMat)
            ),
            CdzContentClassifier.canonicalKey(quizMat) to CdzContentClassification.Interactive(
                questionCount = 4, challengeId = "44444", sourceUrl = quizMat.url, contentFingerprint = CdzContentClassifier.fingerprint(quizMat)
            )
        )
        val summaries = DigitalAssignmentMapper.buildSummaries(hw, "Физика", listOf(viewMat, quizMat, unknownMat), emptyMap(), classMap)
        val sView = summaries.first { it.assignmentId == "cdz:m-view" }
        val sQuiz = summaries.first { it.assignmentId == "cdz:m-quiz" }
        val sExt = summaries.first { it.assignmentId == "cdz:m-ext" }

        assertFalse(sView.canLaunchPassage)
        assertTrue(sView.isViewOnlyMaterial)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(sView))
        assertTrue(DigitalAssignmentMapper.isOfficialOriginalOnly(sView))

        assertTrue(sQuiz.canLaunchPassage)
        assertEquals(DigitalQuestionAvailability.QUESTIONS_PRESENT, sQuiz.questionAvailability)
        assertTrue(DigitalAssignmentMapper.isAvailableForList(sQuiz))

        assertFalse(sExt.canLaunchPassage)
        assertEquals(DigitalQuestionAvailability.UNSUPPORTED_FORMAT, sExt.questionAvailability)
        assertFalse(DigitalAssignmentMapper.isAvailableForList(sExt))
    }

    @Test
    fun coordinatorCachesReopensCoalescesParallelCallsAndPreservesInteractiveOnNetworkLoss() = runBlocking {
        val rc = RequestCoordinator()
        val coord = CdzClassificationCoordinator(rc)
        val mat = StudyMaterialEntity(
            id = "m-c1", accountId = "a1", ownerKey = "local", homeworkId = "hw-1",
            subjectId = "math", subjectName = "Алгебра", externalId = "assigned:9:c",
            title = "Тест", materialType = StudyMaterialType.CDZ.name, status = "Пройти",
            url = "https://uchebnik.mos.ru/cms/materials/99999999-2222-3333-4444-555555555555/launch"
        )
        val fp = CdzContentClassifier.fingerprint(mat)

        // 1. Simultaneous open from Lesson and Homework -> only 1 fetch!
        val calls = AtomicInteger(0)
        val parallel = (1..5).map {
            async {
                coord.classifyOnce("local", mat) {
                    calls.incrementAndGet()
                    delay(40)
                    CdzContentClassification.Interactive(questionCount = 3, contentFingerprint = fp)
                }
            }
        }.awaitAll()
        assertEquals(1, calls.get())
        assertTrue(parallel.all { it is CdzContentClassification.Interactive })

        // 2. Reopening previously classified material -> cache hit (0 extra fetches!).
        val reopened = coord.classifyOnce("local", mat) {
            calls.incrementAndGet()
            CdzContentClassification.ViewOnly(contentFingerprint = fp)
        }
        assertEquals(1, calls.get())
        assertTrue(reopened is CdzContentClassification.Interactive)

        // 3. Temporary network loss during forced recheck preserves previous confirmed Interactive!
        val afterNetErr = coord.classifyOnce("local", mat, forceRefresh = true) {
            throw MeshCdzNetworkException("offline", IOException("no internet"))
        }
        assertTrue("Confirmed Interactive must survive transient network error", afterNetErr is CdzContentClassification.Interactive)
    }

    @Test
    fun repositoryPersistsClassificationAcrossReopenAndReusesWithoutNetworkCall() = runBlocking {
        val dir = Files.createTempDirectory("cdz251").toFile()
        try {
            val remoteCalls = AtomicInteger(0)
            val mat = StudyMaterialEntity(
                id = "m-r1", accountId = "a1", ownerKey = "owner-1", homeworkId = "hw-r1",
                subjectId = "hist", subjectName = "История", externalId = "assigned:7:r",
                title = "Конспект", materialType = StudyMaterialType.CDZ.name, status = "Изучить",
                url = "https://uchebnik.mos.ru/cms/materials/77777777-2222-3333-4444-555555555555/launch"
            )
            val fakeDs = object : DigitalAssignmentDataSource {
                override suspend fun loadForHomework(task: HomeworkEntity, data: SchoolData, materials: List<StudyMaterialEntity>, targetAssignmentId: String?) =
                    DefaultDigitalAssignmentDataSource().loadForHomework(task, data, materials, targetAssignmentId)
                override suspend fun classifyMaterialContent(ownerKey: String, material: StudyMaterialEntity, session: DigitalAssignmentSession?): CdzContentClassification {
                    remoteCalls.incrementAndGet()
                    return CdzContentClassification.ViewOnly(
                        hasDocument = true, contentUrl = material.url, contentFingerprint = CdzContentClassifier.fingerprint(material)
                    )
                }
                override fun summarizeAll(data: SchoolData, materials: List<StudyMaterialEntity>, sessions: Map<String, DigitalAssignmentSession>): Map<String, DigitalAssignmentSummary> = emptyMap()
            }
            val repo1 = DigitalAssignmentRepository(dir, fakeDs)
            val first = repo1.classifyMaterial("owner-1", mat)
            assertTrue(first is CdzContentClassification.ViewOnly)
            assertEquals(1, remoteCalls.get())

            // Simulate process restart with brand new Repository reading persisted JSON.
            val repo2 = DigitalAssignmentRepository(dir, fakeDs)
            val second = repo2.classifyMaterial("owner-1", mat)
            assertTrue(second is CdzContentClassification.ViewOnly)
            assertEquals("Persisted classification must prevent redundant network call", 1, remoteCalls.get())
        } finally {
            dir.deleteRecursively()
        }
    }
}
