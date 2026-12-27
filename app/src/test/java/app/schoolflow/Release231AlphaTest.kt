package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.digital.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import kotlin.io.path.createTempDirectory

class Release231AlphaTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun versionAndFlagsMatchAlpha231() {
        assertEquals(93, BuildConfig.VERSION_CODE)
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertTrue(DigitalEducationFlags.LIVE_MESH_CDZ_ENABLED)
        assertTrue(DigitalEducationFlags.OFFICIAL_RESULT_SUBMIT_ENABLED)
        assertTrue(DigitalEducationFlags.AI_HINTS_ENABLED)
        assertTrue(DigitalEducationFlags.AI_FULL_REVIEW_ENABLED)
    }

    @Test
    fun urlDerivationAndChallengeExtractionHandleLauncherCmsAndSpecUrls() {
        val launcher = "https://uchebnik.mos.ru/launcher/v2/launch?activity_url=https%3A%2F%2Fuchebnik.mos.ru%2Fexam%2Fchallenge%2F123456&registration=reg-1&context=ctx-1"
        val derived = MeshCdzApiClient.derivePageUrl(launcher)
        assertNotNull(derived)
        assertTrue(derived!!.startsWith("https://uchebnik.mos.ru/exam/challenge/123456?"))
        assertTrue("registration=reg-1" in derived)
        assertEquals("123456", MeshCdzApiClient.challengeOf(derived))
        assertEquals(
            "https://uchebnik.mos.ru/launcher/v2/url?activity_url=https%3A%2F%2Fuchebnik.mos.ru%2Fexam%2Fchallenge%2F123456&registration=reg-1&context=ctx-1",
            MeshCdzApiClient.launcherUrlEndpoint(launcher)
        )
        assertEquals(
            "https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/launch?foo=1",
            MeshCdzApiClient.cmsMaterialLaunchCandidate("https://uchebnik.mos.ru/cms/materials/11111111-2222-3333-4444-555555555555/view?foo=1")
        )
        assertEquals(
            "https://uchebnik.mos.ru/webtests/exam/rest/secure/challenge/specification/7788/preview?mode=default",
            MeshCdzApiClient.previewEndpointForSpecOrTask("https://uchebnik.mos.ru/specification/7788")
        )
        assertTrue(MeshCdzApiClient.isFizikonUrl("https://mes-physicon.mos.ru/player?id=1"))
        assertTrue(MeshCdzApiClient.isResolvableNativeUrl(launcher))
        assertFalse(MeshCdzApiClient.isResolvableNativeUrl("https://example.com/static.pdf"))
        assertEquals(
            "https://uchebnik.mos.ru/exam/challenge/998877",
            MeshCdzApiClient.extractNativeTargetFromBody("""{"challenge_id": 998877}""", "https://uchebnik.mos.ru/")
        )
    }

    @Test
    fun parseAttemptTasksAndRoundTripAllSupportedMeshAnswerFormats() {
        val attemptRaw = """
        {
          "challenge_attempt_id": 42001,
          "challenge_test_groups": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 101,
                  "task_order": 0,
                  "question_elements": [
                    {"type": "content/text", "text": "H2O — формула воды", "text_styles": [{"position": 1, "offset": 1, "content": ["SUB"]}]},
                    {"type": "content/math", "content": "\\frac{x^{2}}{2} + \\sqrt{4}"}
                  ],
                  "answer": {
                    "answer.type": "answer/single",
                    "options": [{"id": "o1", "text": "Вода"}, {"id": "o2", "text": "Азот"}]
                  },
                  "user_answer": {"@answer_type": "answer/single", "id": "o1"}
                },
                {
                  "id": 102,
                  "task_order": 1,
                  "question_elements": [{"type": "content/text", "text": "Выберите чётные"}],
                  "answer": {
                    "answer.type": "answer/multiple",
                    "options": [{"id": "m1", "text": "2"}, {"id": "m2", "text": "3"}, {"id": "m3", "text": "4"}]
                  }
                },
                {
                  "id": 103,
                  "task_order": 2,
                  "question_elements": [{"type": "content/text", "text": "Вычислите 1,5 + 2"}],
                  "answer": {"answer.type": "answer/number"}
                },
                {
                  "id": 104,
                  "task_order": 3,
                  "question_elements": [{"type": "content/text", "text": "Интервал"}],
                  "answer": {"answer.type": "answer/number/interval"}
                },
                {
                  "id": 105,
                  "task_order": 4,
                  "question_elements": [{"type": "content/text", "text": "Сопоставьте"}],
                  "answer": {
                    "answer.type": "answer/match",
                    "options": [
                      {"id": "s1", "type": "option_type/match/source", "text": "2+2"},
                      {"id": "t1", "type": "option_type/match/target", "text": "4"},
                      {"id": "t2", "type": "option_type/match/target", "text": "5"}
                    ]
                  }
                },
                {
                  "id": 106,
                  "task_order": 5,
                  "question_elements": [{"type": "content/text", "text": "Распределите"}],
                  "answer": {
                    "answer.type": "answer/groups",
                    "options": [
                      {"id": "g1", "type": "option_type/group", "text": "Металлы"},
                      {"id": "g2", "type": "option_type/group", "text": "Неметаллы"},
                      {"id": "i1", "text": "Fe"},
                      {"id": "i2", "text": "O"}
                    ]
                  }
                },
                {
                  "id": 107,
                  "task_order": 6,
                  "question_elements": [{"type": "content/text", "text": "Заполните таблицу"}],
                  "answer": {
                    "answer.type": "answer/table",
                    "table": {
                      "rows": 2,
                      "columns": 2,
                      "columnHeaders": true,
                      "cells": {
                        "0": {"0": {"text": "x"}, "1": {"text": "x^2"}},
                        "1": {"0": {"text": "3"}, "1": {"text": ""}}
                      }
                    },
                    "cell_types": {"1": {"1": "CELL_INPUT"}}
                  }
                },
                {
                  "id": 108,
                  "task_order": 7,
                  "question_elements": [{"type": "content/text", "text": "Сетка"}],
                  "answer": {
                    "answer.type": "answer/grid",
                    "cells": [
                      {"row": 1, "column": 1, "is_header": true, "text": "Признак"},
                      {"row": 1, "column": 2, "type": "cell/input", "input_type": "cell-input/single-select", "options": [{"id": "c1", "text": "Да"}, {"id": "c2", "text": "Нет"}]}
                    ]
                  }
                },
                {
                  "id": 109,
                  "task_order": 8,
                  "question_elements": [{"type": "content/text", "text": "Вставьте слово"}],
                  "answer": {
                    "answer.type": "answer/gap/text/input",
                    "text_position": [{"position_id": "p1", "text_id": "txt1", "position": 5}]
                  }
                },
                {
                  "id": 110,
                  "task_order": 9,
                  "question_elements": [{"type": "content/text", "text": "Выберите пропуск"}],
                  "answer": {
                    "answer.type": "answer/inline/choice/single",
                    "text_position": [
                      {"position_id": "ip1", "text_id": "txt2", "position": 2, "options": [{"id": "optA", "text": "жи"}, {"id": "optB", "text": "жы"}]}
                    ]
                  }
                },
                {
                  "id": 111,
                  "task_order": 10,
                  "question_elements": [{"type": "content/text", "text": "Будущий тип"}],
                  "answer": {"answer.type": "answer/future_3d_canvas"}
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val parsed = MeshCdzParser.parseAttemptTasks(json.parseToJsonElement(attemptRaw).jsonObject)
        assertEquals(42001L, MeshCdzParser.extractAttemptId(json.parseToJsonElement(attemptRaw).jsonObject))
        assertEquals(11, parsed.size)

        // Single choice + rich span + formula + restored serverSavedAnswer
        val q1 = parsed[0]
        assertEquals(DigitalQuestionType.SINGLE_CHOICE, q1.type)
        assertEquals(1, q1.promptSpans.size)
        assertEquals(setOf("SUB"), q1.promptSpans[0].tokens)
        assertTrue(q1.blocks.any { it is DigitalContentBlock.FormulaBlock })
        assertEquals(DigitalAnswer.SingleChoice("o1"), q1.serverSavedAnswer)
        assertEquals("o1", MeshCdzParser.serializeAnswer(q1, DigitalAnswer.SingleChoice("o1"))!!["id"]!!.jsonPrimitive.content)

        // Multiple choice
        val q2 = parsed[1]
        assertEquals(DigitalQuestionType.MULTI_CHOICE, q2.type)
        assertEquals(listOf("m1", "m3"), MeshCdzParser.serializeAnswer(q2, DigitalAnswer.MultiChoice(setOf("m1", "m3")))!!["ids"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Number serializes as numeric JSON array
        val q3 = parsed[2]
        assertEquals(DigitalQuestionType.NUMERIC_INPUT, q3.type)
        val numPayload = MeshCdzParser.serializeAnswer(q3, DigitalAnswer.Numeric("3,5"))!!
        assertEquals(3.5, numPayload["number"]!!.jsonArray[0].jsonPrimitive.content.toDouble(), 0.001)
        assertEquals(DigitalAnswer.Numeric("3.5"), MeshCdzParser.deserializeAnswer(q3, numPayload))

        // Interval
        val q4 = parsed[3]
        assertEquals(DigitalQuestionType.MATH_EXPRESSION, q4.type)
        assertEquals("[1; 5)", MeshCdzParser.serializeAnswer(q4, DigitalAnswer.MathExpr("[1; 5)"))!!["number"]!!.jsonPrimitive.content)

        // Matching with unequal distractor targets
        val q5 = parsed[4]
        assertEquals(DigitalQuestionType.MATCHING, q5.type)
        assertEquals(1, q5.matchingSources.size)
        assertEquals(2, q5.matchingTargets.size)
        assertTrue(DigitalAssignmentValidator.validateAnswerFormat(q5, DigitalAnswer.Matching(mapOf("s1" to "t1"))).isValid)
        val matchJson = MeshCdzParser.serializeAnswer(q5, DigitalAnswer.Matching(mapOf("s1" to "t1")))!!
        assertEquals("t1", matchJson["match"]!!.jsonObject["s1"]!!.jsonArray[0].jsonPrimitive.content)

        // Groups
        val q6 = parsed[5]
        assertEquals(DigitalQuestionType.GROUPS, q6.type)
        assertEquals(2, q6.groupHeaders.size)
        val grpAns = DigitalAnswer.Groups(mapOf("g1" to setOf("i1"), "g2" to setOf("i2")))
        assertTrue(DigitalAssignmentValidator.validateAnswerFormat(q6, grpAns).isValid)
        assertEquals(grpAns, MeshCdzParser.deserializeAnswer(q6, MeshCdzParser.serializeAnswer(q6, grpAns)))

        // Table
        val q7 = parsed[6]
        assertEquals(DigitalQuestionType.TABLE_INPUT, q7.type)
        val tblAns = DigitalAnswer.TableCells(mapOf("1:1" to "9"))
        assertTrue(DigitalAssignmentValidator.validateAnswerFormat(q7, tblAns).isValid)
        assertEquals(tblAns, MeshCdzParser.deserializeAnswer(q7, MeshCdzParser.serializeAnswer(q7, tblAns)))

        // Grid
        val q8 = parsed[7]
        assertEquals(DigitalQuestionType.GRID_INPUT, q8.type)
        val gridAns = DigitalAnswer.GridCells(mapOf("1:2" to DigitalGridCellValue(optionIds = listOf("c1"))))
        assertTrue(DigitalAssignmentValidator.validateAnswerFormat(q8, gridAns).isValid)
        assertEquals(gridAns, MeshCdzParser.deserializeAnswer(q8, MeshCdzParser.serializeAnswer(q8, gridAns)))

        // Gap text input
        val q9 = parsed[8]
        assertEquals(DigitalQuestionType.FILL_BLANKS, q9.type)
        val gapAns = DigitalAnswer.FillBlanks(mapOf("p1" to "вода"))
        assertEquals(gapAns, MeshCdzParser.deserializeAnswer(q9, MeshCdzParser.serializeAnswer(q9, gapAns)))

        // Inline choice
        val q10 = parsed[9]
        assertEquals(DigitalQuestionType.INLINE_CHOICE, q10.type)
        val inlineAns = DigitalAnswer.FillBlanks(mapOf("ip1" to "optA"))
        assertTrue(DigitalAssignmentValidator.validateAnswerFormat(q10, inlineAns).isValid)
        assertEquals(inlineAns, MeshCdzParser.deserializeAnswer(q10, MeshCdzParser.serializeAnswer(q10, inlineAns)))

        // Unsupported type degrades safely
        val q11 = parsed[10]
        assertEquals(DigitalQuestionType.UNSUPPORTED, q11.type)
        assertNull(MeshCdzParser.serializeAnswer(q11, DigitalAnswer.Text("x")))
    }

    @Test
    fun parseOfficialResultHonorsHideCorrectAnswerAndUsesServerScoresOnly() {
        val raw = """
        {
          "attempt_info": {
            "got_score": 2.0,
            "max_score": 3.0,
            "time_duration": 125000,
            "complete_attempt": "2026-12-22T11:30:00Z",
            "attempt_num": 1,
            "amount_correct_answer": 2,
            "amount_wrong_answer": 1
          },
          "results": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 101,
                  "task_order": 0,
                  "score": 1.0,
                  "max_score": 1.0,
                  "status": "CHECKED",
                  "question_elements": [{"type": "content/text", "text": "2+2?"}],
                  "answer": {"answer.type": "answer/single", "options": [{"id": "a", "text": "4"}]},
                  "user_answer": {"id": "a"},
                  "answer_feedback": {"correctness": "CORRECT", "hideCorrectAnswer": true, "correct_answer": {"id": "a"}, "comment": "Отлично"}
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val summary = MeshCdzParser.parseOfficialAttemptResult("555", 901L, json.parseToJsonElement(raw).jsonObject)
        assertEquals("2/3", summary.scoreText)
        assertEquals("2:05", summary.durationText)
        assertEquals(2, summary.amountCorrect)
        assertEquals(1, summary.amountWrong)
        assertEquals("4", summary.tasks[0].userAnswerText)
        // hideCorrectAnswer=true MUST suppress correctAnswerText!
        assertEquals("", summary.tasks[0].correctAnswerText)
        assertEquals("Отлично", summary.tasks[0].feedbackText)
    }

    @Test
    fun mockHttpClientExecutesFullLifecycleWithoutRealCredentials() = runBlocking {
        val fakeJwtPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"usr":"u-7","prf":[{"id":"p-9","type":"student"}]}""".toByteArray(Charsets.UTF_8)
        )
        val fakeEomJwt = "header.$fakeJwtPayload.signatureThatIsLongEnoughToPassCheck"
        val pathsSeen = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                pathsSeen += "${req.method} $path"
                val body = when {
                    path.endsWith("/acl/api/session/v2/refresh") ->
                        """{"accessTokenEom":"$fakeEomJwt","profileId":"p-9"}"""
                    path.endsWith("/challenge/777/info") ->
                        """{"number_of_attempt":0,"allowed_tries":3}"""
                    path.endsWith("/challenge/777/assignments/my") ->
                        """{"assignment":{"assignment_context_id":42}}"""
                    path.endsWith("/context/42/result") ->
                        """{"user_results":[]}"""
                    path.endsWith("/challenge/777/start-attempt") ->
                        """{"challenge_attempt_id":8888,"challenge_test_groups":[{"test_group_num":1,"challenge_tasks":[{"id":501,"task_order":0,"question_elements":[{"type":"content/text","text":"3+3?"}],"answer":{"answer.type":"answer/number"}}]}]}"""
                    path.endsWith("/challenge/task/answer") ->
                        """{"ok":true}"""
                    path.endsWith("/challenge/777/complete_attempt") ->
                        """{"ok":true}"""
                    path.endsWith("/challenge/777/attempt/8888/result") ->
                        """{"attempt_info":{"got_score":1.0,"max_score":1.0,"attempt_num":1,"complete_attempt":"2026-12-22T12:00:00Z","amount_correct_answer":1},"results":[{"test_group_num":1,"challenge_tasks":[{"id":501,"score":1.0,"max_score":1.0,"status":"CHECKED","question_elements":[{"type":"content/text","text":"3+3?"}],"answer":{"answer.type":"answer/number"},"user_answer":{"number":[6]},"answer_feedback":{"correctness":"CORRECT"}}]}]}"""
                    else -> """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Set-Cookie", "Session-Id-External=sid-test; Path=/; Secure")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val fakeTokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
                Result.success(
                    DiaryAccountEntity(id = "acc-1", ownerKey = ownerKey, providerId = DiaryProviderId.MESH.wireId, externalStudentId = "stud-1", displayName = "Тест") to
                        DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = fakeEomJwt, profileId = "p-9")
                )
        }
        val sessionMgr = MeshCdzSessionManager(client, fakeTokenSource, "https://mock.school.local", "https://mock.eom.local")
        val api = MeshCdzApiClient(client, sessionMgr, "https://mock.eom.local")
        val ds = DefaultDigitalAssignmentDataSource(api)
        val dir = createTempDirectory("sf231_repo_").toFile()
        try {
            val repo = DigitalAssignmentRepository(dir, ds)
            val hw = HomeworkEntity(id = "hw-1", subjectId = "s-1", title = "ЦДЗ Алгебра", text = "Выполнить тест", dueDay = 20_500L)
            val mat = StudyMaterialEntity(
                id = "mat-1", accountId = "acc-1", ownerKey = "u1", externalId = "assigned:hw-1:m1",
                homeworkId = "hw-1", title = "Тест 777", materialType = StudyMaterialType.CDZ.name,
                url = "https://mock.eom.local/exam/challenge/777"
            )
            val data = SchoolData(homework = listOf(hw))
            val (base, _) = repo.loadAssignment("u1", hw, data, listOf(mat)).getOrThrow()
            assertEquals(DigitalSourceKind.MESH_LIVE, base.sourceKind)
            assertEquals("777", base.challengeId)

            val (liveMeta, _) = repo.refreshLiveMetadata("u1", base).getOrThrow()
            assertEquals(3, liveMeta.allowedTries)
            assertEquals(0, liveMeta.attemptCount)

            val (started, sAfterStart) = repo.startOrResumeLiveAttempt("u1", liveMeta).getOrThrow()
            assertEquals(8888L, sAfterStart.meshAttemptId)
            assertEquals(1, started.questions.size)

            val q = started.questions[0]
            val sAfterSave = repo.syncAnswerToServer("u1", started, 8888L, q, DigitalAnswer.Numeric("6")).getOrThrow()
            assertTrue(q.id in sAfterSave.serverSyncedQuestionIds)

            val (official, sAfterDone) = repo.completeOfficialAttempt("u1", started, 8888L, "idem-key-1").getOrThrow()
            assertEquals("1/1", official?.scoreText)
            assertTrue("idem-key-1" in sAfterDone.submissionKeys)

            // Idempotent repeat does not call complete_attempt twice!
            val beforeCount = pathsSeen.count { it.endsWith("/complete_attempt") }
            repo.completeOfficialAttempt("u1", started, 8888L, "idem-key-1").getOrThrow()
            assertEquals(beforeCount, pathsSeen.count { it.endsWith("/complete_attempt") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validatorRedactsMeshSessionCookiesAndLaunchSecrets() {
        val leaked = "https://uchebnik.mos.ru/launcher?aupd_token=abc.def.ghi&Session-Id-External=sid123&elt=oneTime&sharing_key=sk99&context=eyJhbGciOiJIUzI1NiJ9.eyJtaSI6IjEyMyJ9.sig"
        val clean = DigitalAssignmentValidator.stripSensitiveTokens(leaked)
        assertFalse("abc.def.ghi" in clean)
        assertFalse("sid123" in clean)
        assertFalse("oneTime" in clean)
        assertFalse("sk99" in clean)
        assertFalse("eyJ" in clean)
    }

    @Test
    fun authRequired401NeverFabricatesDemoQuestions() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
        val fakeTokenSource = object : MeshCdzTokenSource {
            override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
                Result.failure<Pair<DiaryAccountEntity, DiaryOAuthTokens>>(MeshCdzAuthRequiredException("reauth required"))
        }
        val sessionMgr = MeshCdzSessionManager(client, fakeTokenSource, "https://mock.school.local", "https://mock.eom.local")
        val api = MeshCdzApiClient(client, sessionMgr, "https://mock.eom.local")
        val ds = DefaultDigitalAssignmentDataSource(api)
        val assignment = DigitalAssignment(
            id = "cdz:live-1", homeworkId = "hw-1", materialExternalId = "assigned:hw-1:1",
            subjectId = "s-1", subjectName = "Алгебра", title = "ЦДЗ",
            sourceKind = DigitalSourceKind.MESH_LIVE,
            officialUrl = "https://mock.eom.local/exam/challenge/999",
            challengeId = "999",
            resolvedLaunchUrl = "https://mock.eom.local/exam/challenge/999"
        )
        val res = ds.loadLiveChallengeMetadata("u1", assignment).getOrThrow()
        assertTrue(res.requiresEomAuth)
        assertTrue(res.questions.isEmpty())
    }
}
