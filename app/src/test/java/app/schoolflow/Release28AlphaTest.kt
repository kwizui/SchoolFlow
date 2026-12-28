package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.TaskStatus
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
import app.schoolflow.meals.MealMenuClassification
import app.schoolflow.meals.MealMenuKind
import app.schoolflow.meals.MealOrderScope
import app.schoolflow.meals.MealTransactionKind
import app.schoolflow.meals.MealsMenuStatus
import app.schoolflow.meals.MeshMealsClient
import app.schoolflow.ui.Tab
import app.schoolflow.ui.stableHomeworkOrder
import app.schoolflow.ui.stableHomeworkSearchOrder
import app.schoolflow.workbook.MeshWorkbookClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate

class Release28AlphaTest {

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

    private fun testHttp(): MeshAuthorizedHttp {
        val store = InMemoryTokenStorage()
        val mgr = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) FakeMeshAuthProvider() else null }, store)
        return MeshAuthorizedHttp(store, mgr, OkHttpClient())
    }

    @Test
    fun versionIs281AlphaBuild92() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun bottomNavigationHasFiveTabsWithSchoolBetweenTasksAndSettings() {
        assertEquals(
            listOf(Tab.SCHEDULE, Tab.GRADES, Tab.TASKS, Tab.SCHOOL, Tab.SETTINGS),
            Tab.entries
        )
    }

    @Test
    fun homeworkSortingNeverMovesItemWhenCompletionChanges() {
        val day = LocalDate.of(2026, 12, 28).toEpochDay()
        val hw1 = HomeworkEntity(id = "a", subjectId = "s1", text = "Task 1", dueDay = day, createdAt = 100L, done = false, status = TaskStatus.NOT_STARTED)
        val hw2 = HomeworkEntity(id = "b", subjectId = "s2", text = "Task 2", dueDay = day, createdAt = 200L, done = false, status = TaskStatus.NOT_STARTED)
        val hw3 = HomeworkEntity(id = "c", subjectId = "s3", text = "Task 3", dueDay = day, createdAt = 300L, done = false, status = TaskStatus.NOT_STARTED)

        val initial = listOf(hw3, hw1, hw2).sortedWith(stableHomeworkOrder).map { it.id }
        assertEquals(listOf("a", "b", "c"), initial)

        // Marking first item DONE must keep exact original order!
        val afterFirstDone = listOf(hw3, hw1.copy(done = true, status = TaskStatus.DONE), hw2)
            .sortedWith(stableHomeworkOrder)
            .map { it.id }
        assertEquals(listOf("a", "b", "c"), afterFirstDone)

        // Marking middle item DONE and first undone keeps exact order!
        val afterMiddleDone = listOf(hw3, hw1.copy(done = false, status = TaskStatus.NOT_STARTED), hw2.copy(done = true, status = TaskStatus.DONE))
            .sortedWith(stableHomeworkOrder)
            .map { it.id }
        assertEquals(listOf("a", "b", "c"), afterMiddleDone)

        // Search order also strictly ignores completion state.
        val hwNextDay = HomeworkEntity(id = "d", subjectId = "s1", text = "Task 4", dueDay = day + 1, createdAt = 50L, done = false)
        val searchOrder = listOf(hwNextDay, hw2.copy(done = true, status = TaskStatus.DONE), hw1)
            .sortedWith(stableHomeworkSearchOrder)
            .map { it.id }
        assertEquals(listOf("a", "b", "d"), searchOrder)
    }

    @Test
    fun mealsMenuNeverInfersPreferentialFromZeroOrMissingPriceAndNeverSubstitutes() {
        val client = MeshMealsClient(testHttp())
        val payload = json.parseToJsonElement(
            """
            {
              "items": [
                {
                  "id": "paid-1",
                  "name": "Обед стандарт",
                  "price": 24000,
                  "isPaid": true,
                  "complexItems": [
                    {"name": "Борщ", "mass": 250, "kcal": 180.0, "proteins": 6.5, "fats": 7.0, "carbohydrates": 22.0},
                    {"name": "Котлета", "mass": 100}
                  ]
                },
                {
                  "id": "pref-1",
                  "name": "Завтрак льготный",
                  "isPreferential": true,
                  "complexItems": [
                    {"name": "Каша овсяная"},
                    {"name": "Чай"}
                  ]
                },
                {
                  "id": "ambiguous-1",
                  "name": "Обед без цены и флагов",
                  "price": 0,
                  "complexItems": [{"name": "Суп"}]
                }
              ]
            }
            """.trimIndent()
        )
        val complexes = client.parseComplexes(payload, "2026-12-28")
        assertEquals(3, complexes.size)

        val paid = complexes.first { it.id == "paid-1" }
        assertEquals(MealMenuClassification.PAID, paid.classification)
        assertEquals("Обед", paid.mealType)
        assertEquals(240.0, paid.priceRub!!, 0.001)
        assertEquals("250 г", paid.dishes[0].weight)
        assertEquals("180 ккал", paid.dishes[0].calories)
        assertTrue(paid.dishes[0].proteins.startsWith("Б "))

        val pref = complexes.first { it.id == "pref-1" }
        assertEquals(MealMenuClassification.PREFERENTIAL, pref.classification)
        assertEquals("Завтрак", pref.mealType)
        assertEquals(2, pref.dishCount)

        // CRITICAL: missing/zero price without explicit flag MUST remain UNKNOWN, never PREFERENTIAL!
        val ambiguous = complexes.first { it.id == "ambiguous-1" }
        assertEquals(MealMenuClassification.UNKNOWN, ambiguous.classification)

        val paidView = client.filterMenuByKind(complexes, "2026-12-28", MealMenuKind.PAID, 1000L)
        assertEquals(1, paidView.complexes.size)
        assertEquals("paid-1", paidView.complexes[0].id)
        assertEquals(1, paidView.unknownComplexCount)
        assertEquals(MealsMenuStatus.PARTIAL, paidView.status)

        val prefView = client.filterMenuByKind(complexes, "2026-12-28", MealMenuKind.PREFERENTIAL, 1000L)
        assertEquals(1, prefView.complexes.size)
        assertEquals("pref-1", prefView.complexes[0].id)

        // When only paid exists, preferential view MUST be NO_PREFERENTIAL (never substituted with paid!).
        val onlyPaid = listOf(paid)
        val prefEmpty = client.filterMenuByKind(onlyPaid, "2026-12-28", MealMenuKind.PREFERENTIAL, 1000L)
        assertTrue(prefEmpty.complexes.isEmpty())
        assertEquals(MealsMenuStatus.NO_PREFERENTIAL, prefEmpty.status)
    }

    @Test
    fun mealsMenuParsesLiveMeshV3PaymentTypesKindAndNestedDishSchema() {
        val client = MeshMealsClient(testHttp())
        val payload = json.parseToJsonElement(
            """
            [
              {
                "onDate": "2026-12-24",
                "address": {"id": 1, "organizationName": "Школа", "text": "Адрес"},
                "items": [
                  {
                    "id": 1001,
                    "name": "выбор",
                    "price": null,
                    "kind": 0,
                    "paymentTypes": [1],
                    "complexItems": [
                      {
                        "dish": {
                          "id": 501,
                          "name": "Сырники",
                          "price": 12000,
                          "ingredients": "Творог, мука, сахар",
                          "calories": 240,
                          "weight": 150,
                          "protein": 14.5,
                          "fat": 9.0,
                          "carbohydrates": 25.0
                        }
                      },
                      {
                        "dish": {
                          "id": 509,
                          "name": "Вода питьевая",
                          "price": 3700,
                          "ingredients": "Вода питьевая",
                          "calories": 0,
                          "weight": 500,
                          "protein": 0,
                          "fat": 0,
                          "carbohydrates": 0
                        }
                      }
                    ]
                  },
                  {
                    "id": 1002,
                    "name": "завтрак+5-11",
                    "price": 19376,
                    "kind": 0,
                    "paymentTypes": [1, 0],
                    "complexItems": [
                      {"dish": {"id": 502, "name": "Каша овсяная", "weight": 200, "calories": 190}},
                      {"dish": {"id": 503, "name": "Чай", "weight": 200, "calories": 40}}
                    ]
                  },
                  {
                    "id": 1003,
                    "name": "обед+5-11",
                    "price": 36310,
                    "kind": 2,
                    "paymentTypes": [1, 0],
                    "complexItems": [
                      {"dish": {"id": 504, "name": "Суп", "weight": 250, "calories": 120}}
                    ]
                  },
                  {
                    "id": 1004,
                    "name": "обед+5-11 платный",
                    "price": 33310,
                    "kind": 2,
                    "paymentTypes": [1],
                    "complexItems": [
                      {"dish": {"id": 505, "name": "Плов", "weight": 220, "calories": 350}}
                    ]
                  }
                ]
              }
            ]
            """.trimIndent()
        )

        val complexes = client.parseComplexes(payload, "2026-12-24")
        assertEquals(4, complexes.size)

        // Paid build-your-own choice with price == null MUST stay PAID only (never PREFERENTIAL).
        val choice = complexes.first { it.id == "1001" }
        assertEquals(setOf(MealMenuClassification.PAID), choice.effectiveClassifications)
        assertEquals("Завтрак", choice.mealType)
        assertNull(choice.priceRub)
        assertEquals(2, choice.dishes.size)
        val dish = choice.dishes[0]
        assertEquals("Сырники", dish.name)
        assertEquals(120.0, dish.priceRub!!, 0.001)
        assertEquals("Творог, мука, сахар", dish.ingredients)
        assertEquals("150 г", dish.weight)
        assertEquals("240 ккал", dish.calories)
        assertEquals("Б 14,5 г", dish.proteins)
        assertEquals("Ж 9 г", dish.fats)
        assertEquals("У 25 г", dish.carbohydrates)

        val water = choice.dishes[1]
        assertEquals("Вода питьевая", water.name)
        assertEquals("500 г", water.weight)
        assertEquals("", water.calories)
        assertEquals("", water.proteins)
        assertEquals("", water.fats)
        assertEquals("", water.carbohydrates)

        val paidView = client.filterMenuByKind(complexes, "2026-12-24", MealMenuKind.PAID, 1000L)
        assertEquals(MealsMenuStatus.LOADED, paidView.status)
        assertEquals(0, paidView.unknownComplexCount)
        assertEquals(listOf("1001", "1002", "1003", "1004"), paidView.complexes.map { it.id })

        val prefView = client.filterMenuByKind(complexes, "2026-12-24", MealMenuKind.PREFERENTIAL, 1000L)
        assertEquals(MealsMenuStatus.LOADED, prefView.status)
        assertEquals(0, prefView.unknownComplexCount)
        assertEquals(listOf("1002", "1003"), prefView.complexes.map { it.id })
        assertEquals("Завтрак", prefView.complexes[0].mealType)
        assertEquals(2, prefView.complexes[0].dishCount)
        assertEquals("Обед", prefView.complexes[1].mealType)
        assertEquals(1, prefView.complexes[1].dishCount)
    }

    @Test
    fun mealsTransactionsSeparateCanteenFromBuffet() {
        val client = MeshMealsClient(testHttp())
        val orders = json.parseToJsonElement(
            """
            {
              "orders": [
                {
                  "orderId": 10,
                  "orderType": 0,
                  "price": 0,
                  "deliveredAt": "2026-12-28T09:10:00",
                  "items": [{"complex": {"name": "Завтрак 1–4 классы", "complexItems": [{"name": "Сырники"}]}}]
                },
                {
                  "orderId": 11,
                  "orderType": 1,
                  "price": 12000,
                  "deliveredAt": "2026-12-28T12:20:00",
                  "items": [{"dish": {"name": "Сок яблочный", "amount": 2, "price": 6000}}]
                }
              ]
            }
            """.trimIndent()
        )
        val parsed = client.parseTransactions(orders)
        assertEquals(2, parsed.size)
        val buffet = parsed.first { it.id == "11" }
        assertEquals(MealOrderScope.BUFFET, buffet.scope)
        assertEquals(MealTransactionKind.PURCHASE, buffet.kind)
        assertEquals(120.0, buffet.amountRub, 0.001)

        val canteen = parsed.first { it.id == "10" }
        assertEquals(MealOrderScope.CANTEEN, canteen.scope)
        assertEquals(MealTransactionKind.PREFERENTIAL, canteen.kind)
        assertEquals("Завтрак", canteen.mealType)
        assertEquals("Получено", canteen.statusLabel)
    }

    @Test
    fun mealsWeekendReturnsWeekendStatusWithoutNetwork() = runBlocking {
        val client = MeshMealsClient(testHttp())
        val account = DiaryAccountEntity(id = "a1", providerId = "mesh", externalStudentId = "1", displayName = "Test")
        val menu = client.fetchDayMenu(account, LocalDate.of(2026, 12, 27), MealMenuKind.PAID) // Sunday
        assertEquals(MealsMenuStatus.WEEKEND_OR_HOLIDAY, menu.status)
        assertTrue(menu.complexes.isEmpty())
    }

    @Test
    fun workbookParserExtractsOptionalMarkWeight() {
        val client = MeshWorkbookClient(testHttp())
        val arr = json.parseToJsonElement(
            """
            [
              {
                "studentWorkId": 9,
                "lessonScheduleItemId": 200,
                "lessonDate": "2026-12-24",
                "workType": "CONTROL_WORK",
                "marks": [{"id": 55, "weight": 2.0, "values": [{"gradeOrigin": "5"}]}]
              }
            ]
            """.trimIndent()
        ) as JsonArray
        val list = client.parseWorkSummaries(arr)
        assertEquals(1, list.size)
        assertEquals(2.0, list[0].marks[0].weight!!, 0.001)
    }

    @Test
    fun stringsXmlRebrandedToSchoolFlow() {
        val stringsFile = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml")
        ).firstOrNull { it.isFile }
        assertNotNull(stringsFile)
        val xml = stringsFile!!.readText(Charsets.UTF_8)
        assertTrue(xml.contains("""<string name="app_name">SchoolFlow</string>"""))
        assertTrue(xml.contains("""<string name="nav_school">Школа</string>"""))
        assertFalse("Stale Skull Flow string in strings.xml", xml.contains("Skull Flow", ignoreCase = true))
    }
}
