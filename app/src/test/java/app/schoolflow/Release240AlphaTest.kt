package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.rating.ClassRatingGrouper
import app.schoolflow.rating.ClassRatingMember
import app.schoolflow.rating.MeshRatingClient
import app.schoolflow.rating.OptInRatingEntry
import app.schoolflow.rating.RankTrend
import app.schoolflow.rating.RatingPeriodMode
import app.schoolflow.rating.anonymousSlotHash
import app.schoolflow.rating.hashClassScope
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release240AlphaTest {

    private class MemoryDiaryTokenStorage(private val tokens: DiaryOAuthTokens) : DiaryTokenStorage {
        override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) {}
        override fun loadTokens(accountId: String): DiaryOAuthTokens? = tokens
        override fun removeTokens(accountId: String) {}
        override fun savePendingHandshake(handshake: PendingOAuthHandshake) {}
        override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
        override fun clearAll() {}
    }

    @Test
    fun versionIs240Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun grouperHandlesTiesAndPreservesAnonymityAndProjects30DayMode() {
        val members = listOf(
            ClassRatingMember("a1", rankPlace = 1, averageMark = 4.90, trend = RankTrend.STABLE, rankPlace30 = 2, averageMark30 = 4.60, trend30 = RankTrend.DOWN),
            ClassRatingMember("a2", rankPlace = 2, averageMark = 4.70, trend = RankTrend.STABLE, rankPlace30 = 1, averageMark30 = 4.95, trend30 = RankTrend.UP),
            ClassRatingMember("me", rankPlace = 2, averageMark = 4.70, trend = RankTrend.UP, rankPlace30 = 1, averageMark30 = 4.95, trend30 = RankTrend.UP, isCurrentUser = true, displayName = "Артём"),
            ClassRatingMember("a3", rankPlace = 4, averageMark = 4.20, trend = RankTrend.DOWN, rankPlace30 = 4, averageMark30 = 4.10, trend30 = RankTrend.DOWN)
        )
        val (yearRows, yearAnon) = ClassRatingGrouper.buildDisplayRows(members, RatingPeriodMode.YEAR, myDisplayName = "Артём")
        assertTrue(yearAnon)
        assertEquals(3, yearRows.size)
        assertEquals("1 ученик", yearRows[0].title)
        assertEquals("Артём и ещё 1", yearRows[1].title)
        assertTrue(yearRows[1].containsMe)
        assertEquals(RankTrend.UP, yearRows[1].trend)
        assertEquals(2, yearRows[1].rankPlace)
        assertTrue(yearRows.all { it.barFraction in 0.30f..1.0f })

        val (monthRows, monthAnon) = ClassRatingGrouper.buildDisplayRows(members, RatingPeriodMode.MONTH, myDisplayName = "Артём")
        assertTrue(monthAnon)
        assertEquals(1, monthRows[0].rankPlace)
        assertTrue(monthRows[0].containsMe)
        assertEquals(4.95, monthRows[0].averageMark, 0.001)

        // Competition ranking for opted-in entries with rankPlace=0
        val sortedOptIn = ClassRatingGrouper.sortOptInEntries(
            listOf(
                OptInRatingEntry(displayName = "Борис", averageMark = 4.80),
                OptInRatingEntry(displayName = "Анна", averageMark = 4.80),
                OptInRatingEntry(displayName = "Вера", averageMark = 4.40)
            )
        )
        assertEquals(listOf(1, 1, 3), sortedOptIn.map { it.rankPlace })
        assertEquals(listOf("Анна", "Борис", "Вера"), sortedOptIn.map { it.displayName })
    }

    @Test
    fun meshRatingClientHashesClassmateGuidsAndNeverCallsCrossStudentLookup() = runBlocking {
        val secretClassmateGuid = "11111111-2222-3333-4444-555555555555"
        val myGuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val hits = AtomicInteger(0)
        val unexpectedPaths = mutableListOf<String>()

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            hits.incrementAndGet()
            val path = ex.requestURI.path
            val body = when {
                path == "/api/family/mobile/v1/profile" -> """
                    {"children":[{"id":701,"contingent_guid":"$myGuid","class_unit_id":555,"first_name":"Артём","last_name":"Соколов"}]}
                """.trimIndent()
                path == "/api/ej/rating/v1/rank/subjects" -> """
                    [{"subjectId":10,"subjectName":"Алгебра"},{"subjectId":20,"subjectName":"Физика"}]
                """.trimIndent()
                path == "/api/ej/rating/v1/rank/class" -> """
                    [
                      {"personId":"$secretClassmateGuid","rank":{"rankPlace":1,"averageMarkFive":4.92,"rankStatus":"up","rankPlace30":1,"averageMarkFive30":4.90,"rankStatus30":"stable"}},
                      {"personId":"$myGuid","rank":{"rankPlace":2,"averageMarkFive":4.62,"rankStatus":"up","rankPlace30":2,"averageMarkFive30":4.70,"rankStatus30":"up"}}
                    ]
                """.trimIndent()
                else -> {
                    unexpectedPaths += path
                    "{}"
                }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.start()
        try {
            val client = MeshRatingClient(
                tokenStorage = MemoryDiaryTokenStorage(
                    DiaryOAuthTokens(
                        providerId = DiaryProviderId.MESH,
                        accessToken = "test-tok",
                        profileId = "701"
                    )
                ),
                baseHttpClient = OkHttpClient()
            ).apply {
                baseUrlOverride = "http://127.0.0.1:${srv.address.port}"
            }
            val account = DiaryAccountEntity(
                id = "acc-mesh", ownerKey = "local", providerId = "mesh",
                externalStudentId = "701", displayName = "Артём Соколов", active = true
            )
            val result = client.fetchRating(
                ownerKey = "local",
                account = account,
                subjectId = null,
                periodMode = RatingPeriodMode.YEAR,
                today = LocalDate.of(2026, 12, 22)
            )
            assertTrue("No cross-student deanonymization paths allowed: $unexpectedPaths", unexpectedPaths.isEmpty())
            assertEquals(2, result.subjects.size)
            assertEquals(2, result.snapshot.myRankPlace)
            assertEquals(4.62, result.snapshot.myAverageMark, 0.001)
            assertEquals(RankTrend.UP, result.snapshot.myTrend)
            assertEquals(hashClassScope("mesh", 555L), result.snapshot.classScopeHash)
            assertEquals(64, result.snapshot.classScopeHash.length)

            // Verify zero raw classmate GUIDs or invented names survive in serialized snapshot!
            val serialized = Json.encodeToString(result.snapshot)
            assertFalse(serialized.contains(secretClassmateGuid))
            assertFalse(serialized.contains(myGuid))
            val classmate = result.snapshot.members.single { !it.isCurrentUser }
            assertEquals(anonymousSlotHash(secretClassmateGuid, 0), classmate.anonymousSlotId)
            assertEquals("", classmate.displayName)
            assertEquals("", classmate.avatarUrl)
            assertTrue(hits.get() >= 3)
        } finally {
            srv.stop(0)
        }
    }
}
