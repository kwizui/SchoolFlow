package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.rating.ClassRatingMember
import app.schoolflow.rating.ClassRatingSnapshot
import app.schoolflow.rating.ClassRosterEntry
import app.schoolflow.rating.ClassmateIdentityCorrelator
import app.schoolflow.rating.IdentityConfidence
import app.schoolflow.rating.IdentitySource
import app.schoolflow.rating.MeshRatingClient
import app.schoolflow.rating.NamedRatingStats
import app.schoolflow.rating.OptInRatingEntry
import app.schoolflow.rating.RankTrend
import app.schoolflow.rating.RatingPeriodMode
import app.schoolflow.rating.ResolvedClassmateIdentity
import app.schoolflow.rating.hiddenSlotHash
import app.schoolflow.rating.sha256Hex
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class ClassmateIdentityCorrelatorTest {

    private class MemoryTokenStorage(private val tokens: DiaryOAuthTokens) : DiaryTokenStorage {
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) {}
        override fun loadTokens(accountId: String): DiaryOAuthTokens? = tokens
        override fun removeTokens(accountId: String) {}
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) {}
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
        override fun clearAll() {}
    }

    @Before
    fun resetCoordinator() {
        RequestCoordinator.shared.clearRestrictionsForTests()
    }

    @Test
    fun extractPersonNameHandlesLowercaseSnakeCamelAndNestedEnvelopes() {
        val json = Json { ignoreUnknownKeys = true }

        val lower = ClassmateIdentityCorrelator.extractPersonNameFromJson(
            json.parseToJsonElement("""{"lastname":"Петрова","firstname":"Мария","patronymic":"Ивановна"}""")
        )
        assertEquals("Мария Петрова", lower.displayName)
        assertEquals("Ивановна", lower.patronymic)

        val nested = ClassmateIdentityCorrelator.extractPersonNameFromJson(
            json.parseToJsonElement("""{"payload":{"last_name":"Волков","first_name":"Дмитрий"}}""")
        )
        assertEquals("Дмитрий Волков", nested.displayName)

        val camel = ClassmateIdentityCorrelator.extractPersonNameFromJson(
            json.parseToJsonElement("""{"person":{"firstName":"Алина","lastName":"Морозова"}}""")
        )
        assertEquals("Алина Морозова", camel.displayName)

        val fio = ClassmateIdentityCorrelator.extractPersonNameFromJson(
            json.parseToJsonElement("""{"data":{"fio":"Соколов Артём Сергеевич"}}""")
        )
        assertEquals("Соколов Артём Сергеевич", fio.displayName)
        assertTrue(fio.isUseful)
    }

    @Test
    fun mergeRosterDeduplicatesByIdAndChoosesFullerNamesWithoutEmptyKeyCollisions() {
        val merged = ClassmateIdentityCorrelator.mergeRoster(
            ratingItems = listOf(
                ClassRosterEntry(profileId = 101L, gamificationId = "ab12", firstName = "Артём", lastName = "С."),
                ClassRosterEntry(profileId = 0L, gamificationId = "", firstName = "Иван", lastName = "Иванов"),
                ClassRosterEntry(profileId = 0L, gamificationId = "", firstName = "Олег", lastName = "Смирнов")
            ),
            searchItems = listOf(
                ClassRosterEntry(profileId = 101L, gamificationId = "AB12", firstName = "Артём", lastName = "Соколов", isBirthdayToday = true),
                ClassRosterEntry(profileId = 102L, gamificationId = "CD34", firstName = "Дарья", lastName = "Васильева")
            )
        )
        assertEquals(4, merged.size)
        val artem = merged.single { it.profileId == 101L }
        assertEquals("AB12", artem.gamificationId)
        assertEquals("Соколов", artem.lastName)
        assertTrue(artem.isBirthdayToday)
    }

    @Test
    fun multiPassCorrelationResolvesIdsPersonDataUniquePartialAndGuardedBijection() {
        val members = listOf(
            ClassRatingMember("me", rankPlace = 1, averageMark = 4.95, isCurrentUser = true, displayName = "Артём Соколов"),
            ClassRatingMember("anon:1", rankPlace = 2, averageMark = 4.80),
            ClassRatingMember("anon:2", rankPlace = 3, averageMark = 4.70),
            ClassRatingMember("anon:3", rankPlace = 4, averageMark = 4.50),
            ClassRatingMember("anon:4", rankPlace = 5, averageMark = 4.20)
        )
        val roster = listOf(
            ClassRosterEntry(profileId = 1L, gamificationId = "ME01", firstName = "Артём", lastName = "Соколов"),
            ClassRosterEntry(profileId = 2L, gamificationId = "U002", firstName = "Мария", lastName = "Петрова"),
            ClassRosterEntry(profileId = 3L, gamificationId = "U003", firstName = "Егор", lastName = "Смирнов"),
            ClassRosterEntry(profileId = 4L, gamificationId = "U004", firstName = "Иван", lastName = "Кузнецов"),
            ClassRosterEntry(profileId = 5L, gamificationId = "U005", firstName = "Кирилл", lastName = "Новиков")
        )
        val lookups = mapOf(
            // ProfileHit with abbreviated last name completed via roster profileId join!
            "anon:1" to ClassmateIdentityCorrelator.LookupOutcome.ProfileHit(
                profileId = 2L, gamificationId = "u002", firstName = "Мария", lastName = "П."
            ),
            // PersonData in "Last First Patronymic" with ё/е difference reconciled with roster!
            "anon:2" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                ClassmateIdentityCorrelator.extractPersonNameFromJson(
                    Json.parseToJsonElement("""{"full_name":"Смирнов Егор Андреевич"}""")
                )
            ),
            // Partial abbreviated name uniquely matching Иван Кузнецов!
            "anon:3" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                ClassmateIdentityCorrelator.ParsedPersonName(fullNameFallback = "Иван К.")
            )
            // anon:4 has NO lookup result -> resolved strictly by 1:1 bijection on overall class rating!
        )

        val generalResult = ClassmateIdentityCorrelator.correlate(
            members = members,
            lookupResults = lookups,
            roster = roster,
            myDisplayName = "Артём Соколов",
            myProfileId = 1L,
            myGamificationId = "ME01",
            allowBijectionElimination = true,
            nowMs = 1000L
        )
        assertEquals("Артём Соколов", generalResult.identitiesBySlot["me"]?.displayName)
        assertEquals(IdentitySource.SELF, generalResult.identitiesBySlot["me"]?.source)
        assertEquals("Мария Петрова", generalResult.identitiesBySlot["anon:1"]?.displayName)
        assertEquals(IdentityConfidence.CONFIRMED, generalResult.identitiesBySlot["anon:1"]?.confidence)
        assertEquals("Егор Смирнов", generalResult.identitiesBySlot["anon:2"]?.displayName)
        assertEquals("Иван Кузнецов", generalResult.identitiesBySlot["anon:3"]?.displayName)
        assertEquals(IdentitySource.ROSTER_PARTIAL_MATCH, generalResult.identitiesBySlot["anon:3"]?.source)
        assertEquals("Кирилл Новиков", generalResult.identitiesBySlot["anon:4"]?.displayName)
        assertEquals(IdentitySource.UNIQUE_REMAINING, generalResult.identitiesBySlot["anon:4"]?.source)
        assertEquals(IdentityConfidence.INFERRED, generalResult.identitiesBySlot["anon:4"]?.confidence)
        assertEquals(5, generalResult.stats.resolvedCount)

        // Subgroup subject rating (allowBijectionElimination = false) MUST NOT guess anon:4!
        val subgroupResult = ClassmateIdentityCorrelator.correlate(
            members = members,
            lookupResults = lookups,
            roster = roster,
            myDisplayName = "Артём Соколов",
            myProfileId = 1L,
            myGamificationId = "ME01",
            allowBijectionElimination = false,
            nowMs = 1000L
        )
        assertEquals(IdentitySource.UNRESOLVED, subgroupResult.identitiesBySlot["anon:4"]?.source)
        assertEquals("Одноклассник", subgroupResult.identitiesBySlot["anon:4"]?.displayName)
    }

    @Test
    fun ambiguousNamesakesNeverMisattribute() {
        val members = listOf(
            ClassRatingMember("me", rankPlace = 1, averageMark = 5.0, isCurrentUser = true, displayName = "Александр Иванов"),
            ClassRatingMember("anon:1", rankPlace = 2, averageMark = 4.6),
            ClassRatingMember("anon:2", rankPlace = 3, averageMark = 4.2)
        )
        val roster = listOf(
            ClassRosterEntry(profileId = 10L, gamificationId = "ME", firstName = "Александр", lastName = "Иванов"),
            ClassRosterEntry(profileId = 11L, gamificationId = "O1", firstName = "Александр", lastName = "Петров"),
            ClassRosterEntry(profileId = 12L, gamificationId = "O2", firstName = "Александр", lastName = "Попов")
        )
        // "Александр П." matches BOTH Петров and Попов -> MUST NOT assign either!
        val res = ClassmateIdentityCorrelator.correlate(
            members = members,
            lookupResults = mapOf(
                "anon:1" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                    ClassmateIdentityCorrelator.ParsedPersonName(firstName = "Александр", lastName = "П.")
                )
            ),
            roster = roster,
            myDisplayName = "Александр Иванов",
            myProfileId = 10L,
            myGamificationId = "ME",
            allowBijectionElimination = true,
            nowMs = 1000L
        )
        assertEquals("Александр П", res.identitiesBySlot["anon:1"]?.displayName)
        assertEquals(IdentityConfidence.HIGH, res.identitiesBySlot["anon:1"]?.confidence)
        // 2 unclaimed roster entries + 1 unresolved slot -> MUST NOT guess bijection!
        assertEquals(IdentitySource.UNRESOLVED, res.identitiesBySlot["anon:2"]?.source)
    }

    @Test
    fun buildNamedProjectionProjects30DayModeKeepsTiesIndividualAndFusesOptIn() {
        val members = listOf(
            ClassRatingMember("me", rankPlace = 2, averageMark = 4.60, trend = RankTrend.UP, rankPlace30 = 1, averageMark30 = 4.90, trend30 = RankTrend.UP, isCurrentUser = true, displayName = "Артём"),
            ClassRatingMember("anon:1", rankPlace = 2, averageMark = 4.60, trend = RankTrend.STABLE, rankPlace30 = 2, averageMark30 = 4.70, trend30 = RankTrend.DOWN),
            ClassRatingMember("anon:2", rankPlace = 4, averageMark = 4.10, trend = RankTrend.DOWN, rankPlace30 = 3, averageMark30 = 4.40, trend30 = RankTrend.UP),
            ClassRatingMember("anon:3", rankPlace = 5, averageMark = 3.80, trend = RankTrend.STABLE, rankPlace30 = 4, averageMark30 = 3.90, trend30 = RankTrend.DOWN)
        )
        val identities = mapOf(
            "anon:1" to ResolvedClassmateIdentity("anon:1", "Мария Петрова", "Мария", "Петрова", IdentitySource.GAMIFICATION_PROFILE, IdentityConfidence.CONFIRMED)
        )
        val optIn = listOf(
            OptInRatingEntry(isCurrentUser = true, displayName = "Артём", rankPlace = 1, averageMark = 4.90),
            // Matches Maria by normalized reversed name -> badge "МЭШ · SF"
            OptInRatingEntry(isCurrentUser = false, displayName = "Петрова Мария", rankPlace = 2, averageMark = 4.70),
            // Matches unresolved anon:2 uniquely by (rankPlace=3, averageMark=4.40)!
            OptInRatingEntry(isCurrentUser = false, displayName = "Денис К.", rankPlace = 3, averageMark = 4.40),
            // Does not match any slot -> stays in optInOnlyEntries!
            OptInRatingEntry(isCurrentUser = false, displayName = "Никнейм", rankPlace = 9, averageMark = 3.11)
        )
        val proj = ClassmateIdentityCorrelator.buildNamedProjection(
            members = members,
            periodMode = RatingPeriodMode.MONTH,
            identitiesBySlot = identities,
            optInEntries = optIn,
            baseStats = NamedRatingStats(),
            myDisplayName = "Артём"
        )
        assertEquals(4, proj.rows.size)
        assertEquals(1, proj.rows[0].rankPlace)
        assertTrue(proj.rows[0].containsMe)
        assertEquals("Мария Петрова", proj.rows[1].title)
        assertEquals(null, proj.rows[1].sourceBadge)
        assertEquals(null, proj.rows[1].subtitle)
        assertEquals("Денис К.", proj.rows[2].title)
        assertEquals(null, proj.rows[2].sourceBadge)
        assertEquals(null, proj.rows[2].subtitle)
        assertEquals("Одноклассник", proj.rows[3].title)
        assertFalse(proj.rows[3].isNamed)
        assertEquals(null, proj.rows[3].subtitle)
        assertEquals(1, proj.optInOnlyEntries.size)
        assertEquals("Никнейм", proj.optInOnlyEntries.single().displayName)
        assertEquals(3, proj.stats.resolvedCount)
    }

    @Test
    fun fixedPointPropagationCascadesPartialAndBijectionAndHandlesHyphenatedSurnameNames() {
        val members = listOf(
            ClassRatingMember("me", rankPlace = 1, averageMark = 5.0, isCurrentUser = true, displayName = "Артём Соколов"),
            ClassRatingMember("anon:1", rankPlace = 2, averageMark = 4.8),
            ClassRatingMember("anon:2", rankPlace = 3, averageMark = 4.6),
            ClassRatingMember("anon:3", rankPlace = 4, averageMark = 4.4)
        )
        val roster = listOf(
            ClassRosterEntry(profileId = 1L, gamificationId = "ME", firstName = "Артём", lastName = "Соколов"),
            ClassRosterEntry(profileId = 2L, gamificationId = "G2", firstName = "Иван", lastName = "Петров"),
            ClassRosterEntry(profileId = 3L, gamificationId = "G3", firstName = "Иван", lastName = "Сидоров"),
            ClassRosterEntry(profileId = 4L, gamificationId = "G4", firstName = "Анна-Мария", lastName = "Ковалёва")
        )
        // anon:1 ("Иван") is initially ambiguous between Петров & Сидоров.
        // anon:2 ("Сидоров") is unique by surname only -> claims Сидоров in iteration 1!
        // In iteration 2, anon:1 ("Иван") now uniquely matches Петров!
        // anon:3 ("А. Ковалева") matches hyphenated Анна-Мария Ковалёва uniquely!
        val res = ClassmateIdentityCorrelator.correlate(
            members = members,
            lookupResults = mapOf(
                "anon:1" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                    ClassmateIdentityCorrelator.ParsedPersonName(firstName = "Иван")
                ),
                "anon:2" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                    ClassmateIdentityCorrelator.ParsedPersonName(lastName = "Сидоров")
                ),
                "anon:3" to ClassmateIdentityCorrelator.LookupOutcome.NameHit(
                    ClassmateIdentityCorrelator.ParsedPersonName(firstName = "А.", lastName = "Ковалева")
                )
            ),
            roster = roster,
            myDisplayName = "Артём Соколов",
            myProfileId = 1L,
            myGamificationId = "ME",
            allowBijectionElimination = false,
            nowMs = 1000L
        )
        assertEquals("Иван Сидоров", res.identitiesBySlot["anon:2"]?.displayName)
        assertEquals("Иван Петров", res.identitiesBySlot["anon:1"]?.displayName)
        assertEquals("Анна-Мария Ковалёва", res.identitiesBySlot["anon:3"]?.displayName)
        assertEquals(4, res.stats.resolvedCount)
    }

    @Test
    fun rosterExpandsAcademicYearAndRewardsPeersAndResolvesViaPersonsByGamifId() = runBlocking {
        val g1 = "55555555-5555-5555-5555-555555555555"
        val ratingQueries = java.util.concurrent.CopyOnWriteArrayList<String>()
        val byGamifHits = AtomicInteger(0)
        val pdHits = AtomicInteger(0)

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty()
            val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val body = when {
                path == "/api/gamification/v1/persons/rating" -> {
                    ratingQueries += reqBody
                    if (reqBody.contains("2026-09-01")) {
                        """{"totalItems":1,"content":[{"profileId":301,"gamificationId":"YR1","firstName":"Дарья","lastName":"Орлова"}]}"""
                    } else {
                        """{"totalItems":0,"content":[]}"""
                    }
                }
                path == "/api/gamification/v1/persons/search" -> "[]"
                path == "/api/gamification/v1/profiles/999/rewards" -> """
                    {"items":[{"from":{"id":302,"gamificationId":"RW1","firstName":"Никита","lastName":"Белов"},"to":{"id":999,"gamificationId":"ME","firstName":"Артём","lastName":"Соколов"}}]}
                """.trimIndent()
                path == "/api/gamification/v1/profiles" && query.contains(g1) -> {
                    """{"id":401,"gamificationId":"EX1","firstName":"Ольга","lastName":""}"""
                }
                path == "/api/gamification/v1/persons" && query.contains("EX1") -> {
                    byGamifHits.incrementAndGet()
                    """{"id":401,"gamificationId":"EX1","firstName":"Ольга","lastName":"Сорокина"}"""
                }
                path.startsWith("/api/persondata/v1/persons/") -> {
                    pdHits.incrementAndGet()
                    "{}"
                }
                else -> "{}"
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryTokenStorage(
                    DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = "tok", profileId = "701")
                ),
                baseHttpClient = OkHttpClient()
            ).apply { baseUrlOverride = "http://127.0.0.1:${srv.address.port}" }
            val account = DiaryAccountEntity(
                id = "acc-exp", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Артём Соколов", active = true
            )
            val meta = MeshRatingClient.ProfileMeta("me", "701", 10L, "Артём Соколов", "", classUid = "cls-1")
            val roster = client.fetchClassRoster(account, meta, LocalDate.of(2026, 12, 26), expectedClassSize = 3, myGamificationProfileId = 999L)
            assertEquals(2, ratingQueries.size)
            assertTrue(roster.entries.any { it.lastName == "Орлова" })
            assertTrue(roster.entries.any { it.lastName == "Белов" })

            val batch = client.resolveClassmateLookups(
                account = account,
                meta = meta,
                slotGuids = mapOf("anon:x" to g1),
                targetSlots = listOf("anon:x"),
                roster = roster.entries
            )
            assertEquals(1, byGamifHits.get())
            assertEquals(0, pdHits.get())
            val hit = batch.outcomes["anon:x"] as ClassmateIdentityCorrelator.LookupOutcome.ProfileHit
            assertEquals("Ольга", hit.firstName)
            assertEquals("Сорокина", hit.lastName)
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun meshRatingClientResolvesRosterShortCircuitsPersonDataAndRespectsCircuitBreakers() = runBlocking {
        val g1 = "11111111-1111-1111-1111-111111111111"
        val g2 = "22222222-2222-2222-2222-222222222222"
        val g3 = "33333333-3333-3333-3333-333333333333"
        val g4 = "44444444-4444-4444-4444-444444444444"
        val myGuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val pdHits = AtomicInteger(0)
        val pdPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val gamifProfileHits = AtomicInteger(0)

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.query.orEmpty()
            var code = 200
            val body = when {
                path == "/api/family/mobile/v1/profile" -> """
                    {"children":[{"id":701,"contingent_guid":"$myGuid","class_unit_id":555,"class_name":"8-Б","school":{"global_school_id":9001},"first_name":"Артём","last_name":"Соколов"}]}
                """.trimIndent()
                path == "/api/ej/rating/v1/rank/subjects" -> "[]"
                path == "/api/ej/rating/v1/rank/class" -> """
                    [
                      {"personId":"$myGuid","rank":{"rankPlace":1,"averageMarkFive":4.9,"rankStatus":"up"}},
                      {"personId":"$g1","rank":{"rankPlace":2,"averageMarkFive":4.7,"rankStatus":"stable"}},
                      {"personId":"$g2","rank":{"rankPlace":3,"averageMarkFive":4.5,"rankStatus":"down"}},
                      {"personId":"$g3","rank":{"rankPlace":4,"averageMarkFive":4.2,"rankStatus":"stable"}},
                      {"personId":"$g4","rank":{"rankPlace":5,"averageMarkFive":3.9,"rankStatus":"down"}}
                    ]
                """.trimIndent()
                path == "/api/gamification/v1/classes/search" -> """
                    [{"uid":"cls-8b","parallelId":8,"letter":"Б","name":"8-Б"}]
                """.trimIndent()
                path == "/api/gamification/v1/persons/rating" -> """
                    {"content":[{"profileId":201,"gamificationId":"GM1","firstName":"Мария","lastName":"Петрова"}]}
                """.trimIndent()
                path == "/api/gamification/v1/persons/search" -> """
                    [{"id":202,"gamificationId":"GM2","firstName":"Егор","lastName":"Смирнов"}]
                """.trimIndent()
                path == "/api/gamification/v1/profiles" -> {
                    gamifProfileHits.incrementAndGet()
                    when {
                        query.contains(g1) -> """{"id":201,"gamificationId":"GM1","firstName":"Мария","lastName":"П."}"""
                        query.contains(g2) -> { code = 404; """{"error":"not_found"}""" }
                        else -> { code = 404; """{"error":"not_found"}""" }
                    }
                }
                path.startsWith("/api/persondata/v1/persons/") -> {
                    pdHits.incrementAndGet()
                    pdPaths += path
                    when {
                        path.endsWith(g2) -> """{"lastname":"Смирнов","firstname":"Егор"}"""
                        else -> { code = 403; """{"error":"forbidden"}""" }
                    }
                }
                else -> { code = 404; "{}" }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryTokenStorage(
                    DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = "tok", profileId = "701")
                ),
                baseHttpClient = OkHttpClient()
            ).apply {
                baseUrlOverride = "http://127.0.0.1:${srv.address.port}"
            }
            val account = DiaryAccountEntity(
                id = "acc-test", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Артём Соколов", className = "8-Б", active = true
            )
            val meta = client.fetchProfileMeta(account)
            assertEquals("8-Б", meta.className)
            assertEquals(9001L, meta.globalSchoolId)

            val rating = client.fetchRating("local", account, null, RatingPeriodMode.YEAR, LocalDate.of(2026, 12, 26), cachedMeta = meta)
            assertFalse(Json.encodeToString(rating.snapshot).contains(g1))

            val rosterRes = client.fetchClassRoster(account, meta, LocalDate.of(2026, 12, 26))
            assertEquals("cls-8b", rosterRes.resolvedClassUid)
            assertEquals(2, rosterRes.entries.size)

            val slotGuids = client.getTransientGuids(account.id, "all")
            val slots = rating.snapshot.members.filter { !it.isCurrentUser }.map { it.anonymousSlotId }
            val batch = client.resolveClassmateLookups(
                account = account,
                meta = meta,
                slotGuids = slotGuids,
                targetSlots = slots,
                roster = rosterRes.entries
            )
            // g1 was matched in roster with full name -> persondata must be skipped for g1.
            // g2 resolved via lowercase persondata ("Смирнов"/"Егор").
            // gamification/profiles returned 404 -> gamificationAvailable flips false.
            assertFalse("persondata must not be called for roster-matched g1", pdPaths.any { it.endsWith(g1) })
            assertFalse(batch.gamificationAvailable)
            assertTrue("Expected <= 3 persondata hits, got ${pdHits.get()}", pdHits.get() <= 3)

            val corr = ClassmateIdentityCorrelator.correlate(
                members = rating.snapshot.members,
                lookupResults = batch.outcomes,
                roster = rosterRes.entries,
                myDisplayName = meta.myDisplayName,
                allowBijectionElimination = true
            )
            val names = corr.identitiesBySlot.values.map { it.displayName }
            assertTrue(names.contains("Мария Петрова"))
            assertTrue(names.contains("Егор Смирнов"))
            assertEquals(2, names.count { it == "Одноклассник" })
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun personDataCircuitBreakerStopsAfterRepeated403Responses() = runBlocking {
        val pdHits = AtomicInteger(0)
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            pdHits.incrementAndGet()
            val body = """{"error":"forbidden"}"""
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(403, body.toByteArray().size.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryTokenStorage(
                    DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = "tok", profileId = "701")
                ),
                baseHttpClient = OkHttpClient()
            ).apply {
                baseUrlOverride = "http://127.0.0.1:${srv.address.port}"
            }
            val account = DiaryAccountEntity(
                id = "acc-403", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Test", active = true
            )
            val slotGuids = (1..8).associate { "anon:$it" to "00000000-0000-0000-0000-00000000000$it" }
            val batch = client.resolveClassmateLookups(
                account = account,
                meta = MeshRatingClient.ProfileMeta("me", "701", 1L, "Test", ""),
                slotGuids = slotGuids,
                targetSlots = slotGuids.keys.toList(),
                roster = emptyList(),
                skipGamification = true
            )
            assertFalse(batch.personDataAvailable)
            assertFalse(batch.rateLimited)
            assertTrue("Circuit breaker should halt well before 8 calls, got ${pdHits.get()}", pdHits.get() in 2..4)
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun meshRatingClientStopsImmediatelyOnRateLimit429() = runBlocking {
        val g1 = "11111111-1111-1111-1111-111111111111"
        val g2 = "22222222-2222-2222-2222-222222222222"
        val g3 = "33333333-3333-3333-3333-333333333333"
        val hits = AtomicInteger(0)

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            hits.incrementAndGet()
            val body = """{"error":"too_many_requests"}"""
            ex.responseHeaders.add("Retry-After", "45")
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(429, body.toByteArray().size.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryTokenStorage(
                    DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = "tok", profileId = "701")
                ),
                baseHttpClient = OkHttpClient()
            ).apply {
                baseUrlOverride = "http://127.0.0.1:${srv.address.port}"
            }
            val account = DiaryAccountEntity(
                id = "acc-429", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Test", active = true
            )
            val batch = client.resolveClassmateLookups(
                account = account,
                meta = MeshRatingClient.ProfileMeta("me", "701", 1L, "Test", ""),
                slotGuids = mapOf("anon:1" to g1, "anon:2" to g2, "anon:3" to g3),
                targetSlots = listOf("anon:1", "anon:2", "anon:3"),
                roster = emptyList()
            )
            assertTrue(batch.rateLimited)
            assertTrue(batch.statusNote?.isNotBlank() == true)
            assertTrue(RequestCoordinator.shared.isBackoffActive("http://127.0.0.1:${srv.address.port}"))
        } finally {
            RequestCoordinator.shared.clearRestrictionsForTests()
            srv.stop(0)
        }
    }

    @Test
    fun hiddenSlotHashMatchesBackendSha256Contract() {
        val scope = "a".repeat(64)
        val guid = "AAAA-BBBB-CCCC-DDDD"
        val expected = sha256Hex("sf-hide-slot|$scope|aaaa-bbbb-cccc-dddd")
        assertEquals(expected, hiddenSlotHash(scope.uppercase(), guid))
        assertEquals(64, expected.length)
    }

    @Test
    fun hiddenSlotIdsLocksNonSelfRowDisablesBijectionAndPreservesSelfVisibility() {
        val members = listOf(
            ClassRatingMember("me", rankPlace = 1, averageMark = 5.0, isCurrentUser = true, displayName = "Артём Соколов"),
            ClassRatingMember("anon:hidden", rankPlace = 2, averageMark = 4.9),
            ClassRatingMember("anon:visible", rankPlace = 3, averageMark = 4.6)
        )
        val roster = listOf(
            ClassRosterEntry(profileId = 1L, gamificationId = "ME", firstName = "Артём", lastName = "Соколов"),
            ClassRosterEntry(profileId = 2L, gamificationId = "G2", firstName = "Иван", lastName = "Петров"),
            ClassRosterEntry(profileId = 3L, gamificationId = "G3", firstName = "Мария", lastName = "Орлова")
        )
        val cached = mapOf(
            "anon:hidden" to ResolvedClassmateIdentity(
                anonymousSlotId = "anon:hidden",
                displayName = "Иван Петров",
                firstName = "Иван",
                lastName = "Петров",
                source = IdentitySource.GAMIFICATION_PROFILE,
                confidence = IdentityConfidence.CONFIRMED,
                resolvedAtMs = 1000L
            )
        )
        // Even with cached confirmed name, lookup hit, and allowBijectionElimination = true,
        // hidden slot MUST stay "Скрыт" and bijection must NOT deduce anon:visible.
        val corr = ClassmateIdentityCorrelator.correlate(
            members = members,
            cachedIdentities = cached,
            lookupResults = mapOf(
                "anon:hidden" to ClassmateIdentityCorrelator.LookupOutcome.ProfileHit(2L, "G2", "Иван", "Петров")
            ),
            roster = roster,
            myDisplayName = "Артём Соколов",
            myProfileId = 1L,
            myGamificationId = "ME",
            allowBijectionElimination = true,
            hiddenSlotIds = setOf("anon:hidden", "me"),
            nowMs = 1000L
        )
        assertEquals(IdentitySource.HIDDEN, corr.identitiesBySlot["anon:hidden"]?.source)
        assertEquals("Скрыт", corr.identitiesBySlot["anon:hidden"]?.displayName)
        assertEquals(
            "Bijection elimination must stay disabled when hidden slots exist",
            IdentitySource.UNRESOLVED,
            corr.identitiesBySlot["anon:visible"]?.source
        )
        assertEquals("Одноклассник", corr.identitiesBySlot["anon:visible"]?.displayName)

        val proj = ClassmateIdentityCorrelator.buildNamedProjection(
            members = members,
            periodMode = RatingPeriodMode.YEAR,
            identitiesBySlot = corr.identitiesBySlot + cached,
            optInEntries = emptyList(),
            baseStats = corr.stats,
            myDisplayName = "Артём Соколов",
            myAvatarUrl = "https://example.invalid/me.png",
            hiddenSlotIds = setOf("anon:hidden", "me")
        )
        // Hidden classmate MUST completely disappear from non-developer rating list.
        assertTrue("Hidden slot must be omitted completely from rows", proj.rows.none { it.key.contains("anon:hidden") })

        val selfRow = proj.rows.first { it.containsMe }
        assertTrue(selfRow.title.contains("Артём Соколов"))
        assertTrue(selfRow.title.contains("(Вы)"))
        assertFalse(selfRow.isHidden)

        // Verified Developer view: paid-subscription hidden slot appears with real name and subtle subtitle.
        val devProj = ClassmateIdentityCorrelator.buildNamedProjection(
            members = members,
            periodMode = RatingPeriodMode.YEAR,
            identitiesBySlot = cached,
            optInEntries = emptyList(),
            baseStats = corr.stats,
            myDisplayName = "Артём Соколов",
            myAvatarUrl = "https://example.invalid/me.png",
            hiddenSlotIds = emptySet(),
            revealedHiddenSlotIds = setOf("anon:hidden")
        )
        val revealedRow = devProj.rows.first { it.key.startsWith("named-anon:hidden-") }
        assertEquals("Иван Петров", revealedRow.title)
        assertEquals("Скрыт от других", revealedRow.subtitle)
        assertTrue(revealedRow.isHiddenFromOthers)
        assertFalse(revealedRow.isHidden)
    }

    @Test
    fun meshRatingClientSkipsLookupsForHiddenSlotIds() = runBlocking {
        val gHidden = "99999999-9999-9999-9999-999999999999"
        val gVisible = "88888888-8888-8888-8888-888888888888"
        val hitPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            val pathAndQuery = ex.requestURI.path + "?" + ex.requestURI.query.orEmpty()
            hitPaths += pathAndQuery
            val body = if (pathAndQuery.contains(gVisible)) {
                """{"lastname":"Смирнов","firstname":"Олег"}"""
            } else "{}"
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryTokenStorage(
                    DiaryOAuthTokens(providerId = DiaryProviderId.MESH, accessToken = "tok", profileId = "701")
                ),
                baseHttpClient = OkHttpClient()
            ).apply {
                baseUrlOverride = "http://127.0.0.1:${srv.address.port}"
            }
            val account = DiaryAccountEntity(
                id = "acc-hide", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Test", active = true
            )
            val batch = client.resolveClassmateLookups(
                account = account,
                meta = MeshRatingClient.ProfileMeta("me", "701", 1L, "Test", ""),
                slotGuids = mapOf("anon:h" to gHidden, "anon:v" to gVisible),
                targetSlots = listOf("anon:h", "anon:v"),
                roster = emptyList(),
                skipGamification = true,
                skipSlotIds = setOf("anon:h")
            )
            assertFalse("Hidden classmate GUID must never be queried", hitPaths.any { it.contains(gHidden) })
            assertTrue(hitPaths.any { it.contains(gVisible) })
            assertNull(batch.outcomes["anon:h"])
            assertTrue(batch.outcomes["anon:v"] is ClassmateIdentityCorrelator.LookupOutcome.NameHit)
        } finally {
            srv.stop(0)
        }
    }
}
