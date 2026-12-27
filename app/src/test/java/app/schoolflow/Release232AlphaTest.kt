package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.io.path.createTempDirectory

class Release232AlphaTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun versionMatchesAlpha232() {
        assertEquals(93, BuildConfig.VERSION_CODE)
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
    }

    @Test
    fun detectsCdzWithEmptyOrArbitraryDescriptionWithoutKeywords() {
        val hwEmpty = HomeworkEntity(id = "hw-empty", subjectId = "s-1", title = "", text = "", dueDay = 20_500L)
        val hwPlain = HomeworkEntity(id = "hw-plain", subjectId = "s-1", title = "Повторить параграф 14", text = "Устно ответить на вопросы", dueDay = 20_500L)

        // Material stored even as LINK/DOCUMENT with launcher URL must be detected as MESH_LIVE!
        val linkMat = StudyMaterialEntity(
            id = "m-1", accountId = "a-1", ownerKey = "u1", externalId = "homework:hw-empty:1",
            homeworkId = "hw-empty", title = "Вариант 1", materialType = StudyMaterialType.LINK.name,
            url = "https://uchebnik.mos.ru/launcher/v2/launch?activity_url=https%3A%2F%2Fuchebnik.mos.ru%2Fexam%2Fchallenge%2F555001"
        )
        val docMat = StudyMaterialEntity(
            id = "m-2", accountId = "a-1", ownerKey = "u1", externalId = "homework:hw-plain:2",
            homeworkId = "hw-plain", title = "Карточка урока", materialType = StudyMaterialType.DOCUMENT.name,
            url = "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/view"
        )

        val summariesEmpty = DigitalAssignmentMapper.buildSummaries(hwEmpty, "Алгебра", listOf(linkMat), emptyMap())
        assertEquals(1, summariesEmpty.size)
        assertEquals(DigitalSourceKind.MESH_LIVE, summariesEmpty[0].sourceKind)
        assertEquals("555001", summariesEmpty[0].challengeId)

        val summariesPlain = DigitalAssignmentMapper.buildSummaries(hwPlain, "Физика", listOf(docMat), emptyMap())
        assertEquals(1, summariesPlain.size)
        assertEquals(DigitalSourceKind.MESH_LIVE, summariesPlain[0].sourceKind)
    }

    @Test
    fun keywordAloneWithoutStructuredMaterialDoesNotTriggerFalsePositive() {
        val hwKeywordOnly = HomeworkEntity(
            id = "hw-kw", subjectId = "s-1",
            title = "Прочитать параграф про ЦДЗ и сделать конспект",
            text = "Цифровое домашнее задание обсудим в классе",
            dueDay = 20_500L
        )
        assertFalse(DigitalAssignmentMapper.isDigitalHomework(hwKeywordOnly, emptyList()))
        assertTrue(DigitalAssignmentMapper.buildSummaries(hwKeywordOnly, "Информатика", emptyList(), emptyMap()).isEmpty())
    }

    @Test
    fun supportsMultipleDigitalAssignmentsAndDeduplicatesIdenticalChallengeIds() {
        val hw = HomeworkEntity(id = "hw-multi", subjectId = "s-1", title = "Самостоятельная работа", text = "", dueDay = 20_500L)
        val m1 = StudyMaterialEntity(
            id = "m1", accountId = "a-1", ownerKey = "u1", externalId = "assigned:hw-multi:1",
            homeworkId = "hw-multi", title = "Часть 1", materialType = StudyMaterialType.CDZ.name,
            url = "https://uchebnik.mos.ru/exam/challenge/1001"
        )
        val m1Dup = StudyMaterialEntity(
            id = "m1d", accountId = "a-1", ownerKey = "u1", externalId = "homework:hw-multi:dup",
            homeworkId = "hw-multi", title = "Часть 1 (копия)", materialType = StudyMaterialType.LINK.name,
            url = "https://uchebnik.mos.ru/launcher/v2/launch?activity_url=https%3A%2F%2Fuchebnik.mos.ru%2Fexam%2Fchallenge%2F1001&registration=xyz"
        )
        val m2 = StudyMaterialEntity(
            id = "m2", accountId = "a-1", ownerKey = "u1", externalId = "assigned:hw-multi:2",
            homeworkId = "hw-multi", title = "Часть 2", materialType = StudyMaterialType.CDZ.name,
            url = "https://uchebnik.mos.ru/exam/challenge/1002"
        )
        val summaries = DigitalAssignmentMapper.buildSummaries(hw, "Алгебра", listOf(m1, m1Dup, m2), emptyMap())
        assertEquals(2, summaries.size)
        assertEquals(setOf("1001", "1002"), summaries.map { it.challengeId }.toSet())

        val data = SchoolData(homework = listOf(hw))
        val second = DigitalAssignmentMapper.mapFromHomework(hw, data, listOf(m1, m1Dup, m2), targetAssignmentId = "cdz:m2")
        assertEquals("1002", second.challengeId)
        assertEquals("Часть 2", second.title)
    }

    @Test
    fun parserExtractsEmptyBodyHomeworkWithEomOrChallengeMaterials() {
        val hwJson = """
        [
          {
            "homework_entry_student_id": "9901",
            "subject_id": "55",
            "subject_name": "Химия",
            "date_prepared_for": "2026-12-23",
            "homework": "",
            "materials": [
              {
                "uuid": "mat-eom-1",
                "title": "Окисление",
                "type": "eom",
                "for_lesson": true,
                "urls": [{"url": "https://uchebnik.mos.ru/exam/challenge/778899"}]
              },
              {
                "uuid": "mat-eom-2",
                "title": "Упражнение 2",
                "type": "game_app",
                "launch_url": "https://uchebnik.mos.ru/cms/materials/aaaa-bbbb-cccc/launch"
              }
            ]
          }
        ]
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = DiaryStudentProfile(externalStudentId = "st-1", displayName = "Тест"),
            homeworksArray = json.parseToJsonElement(hwJson).jsonArray
        )
        assertEquals(1, bundle.homework.size)
        assertTrue(bundle.homework[0].isDigitalCdz)
        assertEquals(2, bundle.homework[0].materials.size)
        assertTrue(bundle.homework[0].materials.all { it.materialType == StudyMaterialType.CDZ })
        assertTrue(bundle.homework[0].materials.all { it.externalId.startsWith("assigned:") })
    }

    @Test
    fun parserBuildsInlineBlankTemplateAndBlockSpansForInlineChoice() {
        val attemptRaw = """
        {
          "challenge_attempt_id": 55,
          "challenge_test_groups": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 301,
                  "task_order": 0,
                  "question_elements": [
                    {
                      "type": "content/text",
                      "text": "Формула воды: H2O, а газ — O2.",
                      "text_styles": [
                        {"text_block_index": 0, "position": 15, "offset": 1, "content": ["SUB"]}
                      ]
                    }
                  ],
                  "answer": {
                    "answer.type": "answer/inline/choice/single",
                    "text_position": [
                      {
                        "position_id": "gap1",
                        "text_id": "t1",
                        "position": 19,
                        "options": [
                          {"id": "o1", "text": "H₂O"},
                          {"id": "o2", "text": "CO₂"}
                        ]
                      }
                    ]
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val tasks = MeshCdzParser.parseAttemptTasks(json.parseToJsonElement(attemptRaw).jsonObject)
        assertEquals(1, tasks.size)
        val q = tasks[0]
        assertEquals(DigitalQuestionType.INLINE_CHOICE, q.type)
        assertTrue(q.blankTemplate.contains("{gap1}"))
        assertEquals(1, q.promptSpans.size)
        assertEquals(setOf("SUB"), q.promptSpans[0].tokens)
    }

    @Test
    fun mediaCachePersistsBytesAndIsolatesOwners() = runBlocking {
        val dir = createTempDirectory("sf232_media_").toFile()
        var downloads = 0
        try {
            val ds = object : DigitalAssignmentDataSource {
                override suspend fun loadForHomework(task: HomeworkEntity, data: SchoolData, materials: List<StudyMaterialEntity>, targetAssignmentId: String?) =
                    Result.failure<DigitalAssignment>(IllegalStateException())
                override fun summarizeAll(data: SchoolData, materials: List<StudyMaterialEntity>, sessions: Map<String, DigitalAssignmentSession>) = emptyMap<String, DigitalAssignmentSummary>()
                override suspend fun downloadMediaBytes(ownerKey: String, url: String): ByteArray {
                    downloads++
                    return "bytes-$ownerKey".toByteArray(Charsets.UTF_8)
                }
            }
            val repo = DigitalAssignmentRepository(dir, ds)
            val first = repo.loadAuthorizedMedia("u1", "https://uchebnik.mos.ru/img/1.png")
            val cached = repo.loadAuthorizedMedia("u1", "https://uchebnik.mos.ru/img/1.png")
            val otherOwner = repo.loadAuthorizedMedia("u2", "https://uchebnik.mos.ru/img/1.png")

            assertArrayEquals("bytes-u1".toByteArray(), first)
            assertArrayEquals("bytes-u1".toByteArray(), cached)
            assertArrayEquals("bytes-u2".toByteArray(), otherOwner)
            assertEquals(2, downloads) // second call for u1 hit disk cache!
        } finally {
            dir.deleteRecursively()
        }
    }
}
