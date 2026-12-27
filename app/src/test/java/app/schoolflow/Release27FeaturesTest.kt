package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.diary.DiaryAuthCapability
import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryAuthPreparation
import app.schoolflow.diary.DiaryAuthProvider
import app.schoolflow.diary.DiaryOAuthManager
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.MeshAuthorizedHttp
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.meals.MealTransactionKind
import app.schoolflow.meals.MeshMealsClient
import app.schoolflow.olympiads.MeshOlympiadsClient
import app.schoolflow.olympiads.OlympiadStatus
import app.schoolflow.workbook.DraftFileStatus
import app.schoolflow.workbook.MeshWorkbookClient
import app.schoolflow.workbook.WorkbookDraftFile
import app.schoolflow.workbook.WorkbookLimits
import app.schoolflow.workbook.WorkbookWorkType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

class Release27FeaturesTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private class InMemoryTokenStorage : DiaryTokenStorage {
        private val tokens = mutableMapOf<String, DiaryOAuthTokens>()
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { this.tokens[accountId] = tokens }
        override fun loadTokens(accountId: String): DiaryOAuthTokens? = tokens[accountId]
        override fun removeTokens(accountId: String) { tokens.remove(accountId) }
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
        override fun clearAll() { tokens.clear() }
    }

    private class FakeMeshAuthProvider : DiaryAuthProvider {
        override val providerId: DiaryProviderId = DiaryProviderId.MESH
        override val officialPortalUrl: String = "https://school.mos.ru"
        override fun availability(): DiaryAuthCapability = DiaryAuthCapability.AUTHORIZED_READY
        override fun availabilityExplanation(): String = ""
        override fun prepareOfficialAuthorization(): DiaryAuthPreparation = error("unused")
        override suspend fun exchangeAuthorizationCode(code: String, handshake: PendingOAuthHandshake): DiaryAuthExchangeResult = error("unused")
        override suspend fun refreshAccessToken(current: DiaryOAuthTokens): DiaryAuthExchangeResult = DiaryAuthExchangeResult.Success(current)
    }

    private fun testHttp(): Pair<MeshAuthorizedHttp, InMemoryTokenStorage> {
        val store = InMemoryTokenStorage()
        val mgr = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) FakeMeshAuthProvider() else null }, store)
        val http = MeshAuthorizedHttp(store, mgr, OkHttpClient())
        return http to store
    }

    @Test
    fun versionIs27AlphaBuild90() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun workbookIdResolutionAndLimitsWork() {
        val links = listOf(
            ExternalEntityLinkEntity(
                accountId = "acc1",
                ownerKey = "u1",
                providerId = "mesh",
                entityType = "lesson",
                externalId = "ev_1234567_0",
                localEntityId = "local-lesson-1",
                contentHash = "h",
                updatedAt = 0L
            ),
            ExternalEntityLinkEntity(
                accountId = "acc1",
                ownerKey = "u1",
                providerId = "mesh",
                entityType = "grade",
                externalId = "9876543",
                localEntityId = "local-grade-1",
                contentHash = "h",
                updatedAt = 0L
            )
        )
        assertEquals(1234567L, WorkbookLimits.resolveLessonScheduleItemId("local-lesson-1", links))
        assertEquals(456789L, WorkbookLimits.resolveLessonScheduleItemId("schedule_item:456789:0", emptyList<app.schoolflow.data.JournalLinkRow>()))
        assertEquals(24681357L, WorkbookLimits.resolveLessonScheduleItemId("ovr:2026-12-25:24681357", emptyList<app.schoolflow.data.JournalLinkRow>()))
        assertNull(WorkbookLimits.resolveLessonScheduleItemId("custom-local-id", emptyList<app.schoolflow.data.JournalLinkRow>()))
        val grade = GradeEntity(
            id = "local-grade-1",
            subjectId = "s1",
            value = 5,
            weight = 1.0,
            typeId = "answer",
            epochDay = LocalDate.of(2026, 12, 26).toEpochDay(),
            createdAt = 0L
        )
        assertEquals(9876543L, WorkbookLimits.resolveMarkId(grade, links))
        assertEquals(WorkbookLimits.MAX_IMAGE_SIZE_BYTES, WorkbookLimits.maxSizeFor("jpg", "image/jpeg"))
        assertEquals(WorkbookLimits.MAX_DOCUMENT_SIZE_BYTES, WorkbookLimits.maxSizeFor("pdf", "application/pdf"))
    }

    @Test
    fun workbookParsersHandleDetailsAndArchivedFiles() {
        val (http, _) = testHttp()
        val client = MeshWorkbookClient(http)
        val summaryArr = json.parseToJsonElement(
            """
            [
              {
                "studentWorkId": 42,
                "lessonScheduleItemId": 100500,
                "lessonDate": "2026-12-20",
                "lessonTopic": "Квадратные уравнения",
                "subject": {"id": 7, "name": "Алгебра"},
                "workType": "CONTROL_WORK",
                "marks": [{"id": 777, "values": [{"gradeOrigin": "5", "criterionName": "Точность"}]}]
              }
            ]
            """.trimIndent()
        ) as JsonArray
        val summaries = client.parseWorkSummaries(summaryArr)
        assertEquals(1, summaries.size)
        assertEquals(WorkbookWorkType.CONTROL_WORK, summaries[0].workType)
        assertEquals(777L, summaries[0].marks[0].id)

        val detailObj = json.parseToJsonElement(
            """
            {
              "studentWorkId": 42,
              "lessonScheduleItemId": 100500,
              "workType": "INDEPENDENT_WORK",
              "teacherComment": "Отличное решение!",
              "statusName": "Проверено",
              "workFiles": [
                {"fileUuid": "u1", "fileName": "page1.jpg", "size": 2048, "extension": "jpg", "orderNumber": 1, "fileLink": "https://school.mos.ru/f/1", "isArchived": false}
              ],
              "taskFiles": []
            }
            """.trimIndent()
        ) as JsonObject
        val detail = client.parseWorkDetail(detailObj)
        assertFalse(detail.isArchived)
        assertEquals("Отличное решение!", detail.teacherComment)
        assertEquals("Проверено", detail.statusLabel)
        assertEquals(1, detail.workFiles.size)
        assertTrue(detail.hasDisplayableContent)

        val archivedObj = json.parseToJsonElement(
            """
            {
              "studentWorkId": 43,
              "lessonScheduleItemId": 100501,
              "workFiles": [{"fileUuid": "u2", "fileName": "old.pdf", "isArchived": true}]
            }
            """.trimIndent()
        ) as JsonObject
        val archived = client.parseWorkDetail(archivedObj)
        assertTrue(archived.isArchived)
        assertTrue(archived.workFiles.isEmpty())
    }

    @Test
    fun workbookFourStepUploadHitsVerifiedEndpointsInOrder() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port"

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            calls += "${ex.requestMethod} $path"
            val resp = when {
                ex.requestMethod == "POST" && path == "/api/ej/attachments/v1/student_work" -> {
                    assertTrue(body.contains("\"lesson_schedule_item_id\":100500"))
                    assertTrue(body.contains("\"student_profile_id\":55"))
                    """{"id": 9001}"""
                }
                ex.requestMethod == "PUT" && path == "/api/ej/attachments/v1/student_work/9001/variant" -> {
                    assertTrue(body.contains("\"variant\":2"))
                    """{"ok": true}"""
                }
                ex.requestMethod == "POST" && path == "/api/ej/attachments/v1/files/by_student_work/9001/storage_access" -> {
                    """{"file_uuid":"uuid-abc","file_link":"$base/upload/slot1","token":"upload-tok"}"""
                }
                ex.requestMethod == "POST" && path == "/upload/slot1" -> {
                    assertEquals("Bearer upload-tok", ex.requestHeaders.getFirst("Authorization"))
                    assertTrue(body.contains("name=\"content\""))
                    """{"stored":true}"""
                }
                ex.requestMethod == "POST" && path == "/api/ej/attachments/v1/files/by_student_work/9001" -> {
                    assertTrue(body.contains("\"file_uuid\":\"uuid-abc\""))
                    assertTrue(body.contains("\"file_name\":\"solution.jpg\""))
                    """{"attached":1}"""
                }
                else -> "{}"
            }
            val bytes = resp.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val (http, store) = testHttp()
            http.baseUrlOverride = base
            val account = DiaryAccountEntity(
                id = "acc-test",
                providerId = "mesh",
                externalStudentId = "55",
                displayName = "Тест Ученик"
            )
            val enc = java.util.Base64.getUrlEncoder().withoutPadding()
            val futureExp = (System.currentTimeMillis() / 1000L) + 3600L
            val jwt = "${enc.encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())}." +
                "${enc.encodeToString("""{"sub":"55","exp":$futureExp}""".toByteArray())}.sig"
            store.saveTokens(
                account.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = jwt,
                    expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                    profileId = "55"
                )
            )
            val ctx = MeshAuthorizedHttp.MeshStudentContext(
                accountId = account.id,
                profileId = 55L,
                studentId = 55L,
                personGuid = "00000000-0000-0000-0000-000000000001"
            )
            val client = MeshWorkbookClient(http)
            val workId = client.createStudentWork(account, ctx, 100500L, WorkbookWorkType.INDEPENDENT_WORK, 2)
            assertEquals(9001L, workId)
            client.updateStudentWorkVariant(account, ctx, workId, 2)
            val access = client.requestStorageAccess(account, ctx, workId)
            assertEquals("uuid-abc", access.fileUuid)
            client.uploadBytes(access, "solution.jpg", "image/jpeg", byteArrayOf(1, 2, 3, 4))
            client.attachUploadedFiles(
                account,
                ctx,
                workId,
                listOf(
                    WorkbookDraftFile(
                        localId = "l1",
                        localPath = "/tmp/solution.jpg",
                        fileName = "solution.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = 4L,
                        extension = "jpg",
                        status = DraftFileStatus.UPLOADED,
                        uploadedFileUuid = access.fileUuid
                    )
                )
            )
            assertEquals(
                listOf(
                    "POST /api/ej/attachments/v1/student_work",
                    "PUT /api/ej/attachments/v1/student_work/9001/variant",
                    "POST /api/ej/attachments/v1/files/by_student_work/9001/storage_access",
                    "POST /upload/slot1",
                    "POST /api/ej/attachments/v1/files/by_student_work/9001"
                ),
                calls.toList()
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun mealsParsersSeparateAccountParseKopecksOrdersPreordersMenuAndVisits() {
        val (http, _) = testHttp()
        val client = MeshMealsClient(http)

        val balance = client.parseBalance(
            json.parseToJsonElement(
                """[{"contractId": "123456789", "balance": 124550, "expenseConstraints": {"expenseDayLimit": 350.0, "balanceThreshold": 100.0}}]"""
            ),
            1000L
        )
        assertEquals("123456789", balance.contractId)
        assertEquals(1245.50, balance.balanceRub!!, 0.001)
        assertEquals(350.0, balance.dailyLimitRub!!, 0.001)

        val txs = client.parseTransactions(
            json.parseToJsonElement(
                """
                {
                  "orders": [
                    {
                      "orderId": 1, "orderType": 1, "price": 18500, "deliveredAt": "2026-12-26T10:15:00",
                      "items": [{"complex": {"name": "Обед", "complexItems": [{"name": "Борщ", "amount": 1, "price": 8500}]}}]
                    },
                    {
                      "orderId": 2, "orderType": 0, "price": 0, "deliveredAt": "2026-12-25T09:05:00",
                      "items": [{"dish": {"name": "Каша", "amount": 1, "price": 0}}]
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        assertEquals(2, txs.size)
        assertEquals(MealTransactionKind.PURCHASE, txs[0].kind)
        assertEquals(185.0, txs[0].amountRub, 0.001)
        assertEquals("10:15", txs[0].timeLabel)
        assertEquals("Борщ", txs[0].items[0].name)
        assertEquals(MealTransactionKind.PREFERENTIAL, txs[1].kind)

        val preorders = client.parsePreorders(
            json.parseToJsonElement(
                """
                {
                  "orders": [
                    {"orderId": 10, "status": 1, "onDate": "2026-12-28", "price": 21000, "items": [{"complex": {"name": "Завтрак", "complexItems": [{"name": "Сырники"}]}}]},
                    {"orderId": 11, "status": 4, "onDate": "2026-12-29", "price": 21000, "items": []}
                  ]
                }
                """.trimIndent()
            )
        )
        assertEquals(1, preorders.size)
        assertEquals("Завтрак", preorders[0].title)
        assertEquals(210.0, preorders[0].priceRub, 0.001)

        val menuOut = mutableListOf<app.schoolflow.meals.MealMenuItem>()
        client.parseMenuJson(
            json.parseToJsonElement(
                """{"items": [{"id": "m1", "name": "Обед стандарт", "price": 24000, "mass": 450, "kcal": 620.0, "complexItems": [{"name": "Суп"}, {"name": "Котлета"}]}]}"""
            ),
            "Комплекс",
            menuOut
        )
        assertEquals(1, menuOut.size)
        assertEquals(240.0, menuOut[0].priceRub!!, 0.001)
        assertEquals("Суп, Котлета", menuOut[0].description)
        assertEquals("450 г", menuOut[0].weight)
        assertEquals("620 ккал", menuOut[0].calories)

        val visits = client.parseVisits(
            json.parseToJsonElement(
                """[{"date": "2026-12-26", "in": "2026-12-26T08:12:00", "out": "2026-12-26T14:30:00", "duration_minutes": 378, "buildingName": "Главный корпус"}]"""
            )
        )
        assertEquals(1, visits.size)
        assertEquals("08:12", visits[0].timeIn)
        assertEquals("14:30", visits[0].timeOut)
        assertEquals("6 ч 18 мин", visits[0].durationLabel)

        val payloadVisits = client.parseVisits(
            json.parseToJsonElement(
                """{"payload": [{"date": "2026-12-25", "visits": [{"in": "08:15", "out": "14:40", "duration": "6 ч 25 мин", "isIncomplete": false}]}]}"""
            )
        )
        assertEquals(1, payloadVisits.size)
        assertEquals("2026-12-25", payloadVisits[0].dateIso)
        assertEquals("08:15", payloadVisits[0].timeIn)
        assertEquals("14:40", payloadVisits[0].timeOut)
        assertEquals("6 ч 25 мин", payloadVisits[0].durationLabel)
    }

    @Test
    fun olympiadsParserClassifiesMergesRewardsAndFiltersUrls() {
        val (http, _) = testHttp()
        val client = MeshOlympiadsClient(http)
        val events = json.parseToJsonElement(
            """
            {
              "data": [
                {
                  "id": 101,
                  "name": "Всероссийская олимпиада школьников по математике",
                  "typeCode": 8,
                  "startDate": "2026-12-20",
                  "endDate": "2026-12-22",
                  "subjects": [{"value": "Математика"}],
                  "levelOlympiad": {"value": "Школьный"},
                  "olympiadResult": [{"nameContest": "Школьный этап", "contestScore": 45, "maxContestScore": 50}],
                  "source": {"code": 12},
                  "organizators": "565",
                  "result": "45.0",
                  "url": "https://vos.olimpiada.ru/2026"
                },
                {
                  "id": 102,
                  "name": "МОШ по физике",
                  "typeCode": 1,
                  "startDate": "2027-01-15",
                  "endDate": "2027-01-15",
                  "registrationEndDate": "2027-01-10",
                  "url": "http://insecure.example.com"
                },
                {
                  "id": 103,
                  "name": "Школьный концерт",
                  "typeCode": 2,
                  "startDate": "2026-12-10"
                }
              ]
            }
            """.trimIndent()
        ) as JsonObject
        val rewards = json.parseToJsonElement(
            """
            {
              "data": [
                {"id": 500, "entityId": "101", "rewardType": {"value": "Призёр"}, "statusReward": {"value": "Утверждена"}, "source": {"code": 12}},
                {"id": 501, "name": "Олимпиада по информатике — финал", "date": "2026-11-01", "rewardType": {"value": "Победитель"}}
              ]
            }
            """.trimIndent()
        ) as JsonObject
        val list = client.parseOlympiads(events, rewards, LocalDate.of(2026, 12, 26))
        assertEquals(3, list.size) // excludes "Школьный концерт"
        assertEquals("МОШ по физике", list[0].title) // upcoming sorted before completed
        assertEquals(OlympiadStatus.UPCOMING, list[0].status)
        assertNull(list[0].officialUrl) // non-https rejected
        assertEquals("2027-01-10", list[0].registrationDeadline)

        val math = list.first { it.id == 101L }
        assertEquals(OlympiadStatus.COMPLETED, math.status)
        assertEquals("Призёр", math.rewardName)
        assertTrue(math.isVerified)
        assertEquals(45.0, math.score!!, 0.001)
        assertEquals("", math.organization)
        assertEquals("45", math.resultText)
        assertEquals("https://vos.olimpiada.ru/2026", math.officialUrl)

        val standalone = list.first { it.title.contains("информатике") }
        assertEquals("Победитель", standalone.rewardName)
    }
}
