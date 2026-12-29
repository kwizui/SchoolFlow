package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.digital.*
import app.schoolflow.digital.engine.CdzRequestCoordinator
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** All HTTP responses are constructed locally. The interceptor never calls proceed. */
class CdzRecoveryTest {
    private val school = "https://school.invalid"
    private val library = "https://library.invalid"
    private val page = "$library/exam/challenge/1"
    private val coordinator = RequestCoordinator.shared
    private val source = object : MeshCdzTokenSource {
        override suspend fun acquire(ownerKey: String, forceRefresh: Boolean, failedToken: String?) =
            Result.success(DiaryAccountEntity(id = "test", providerId = "mesh", externalStudentId = "test", displayName = "Test") to
                DiaryOAuthTokens(DiaryProviderId.MESH, "fixture-value"))
    }

    @Before fun init() { coordinator.clearRestrictionsForTests() }
    @After fun reset() { coordinator.clearRestrictionsForTests() }

    private fun client(reply: (Request) -> Pair<Int, String>): MeshCdzApiClient {
        val http = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .header("Retry-After", "90").message("test").body(body.toResponseBody()).build()
        }.build()
        return MeshCdzApiClient(http, MeshCdzSessionManager(http, source, school, library), library, school)
    }

    @Test fun libraryOutageIsNotExpiredLogin() = runBlocking {
        var calls = 0
        val api = client { calls++; if (it.url.host == "school.invalid") 503 to "offline" else 401 to "{}" }
        val error = runCatching { api.ensureSession("test", page) }.exceptionOrNull()
        assertTrue(error is MeshCdzServiceUnavailableException && error.httpCode == 503)
        assertEquals(1, calls)
    }

    @Test fun rateLimitDuringConnectionStopsImmediatelyAndHonorsPause() = runBlocking {
        var calls = 0
        val api = client { calls++; if (it.url.host == "school.invalid") 429 to "pause" else 401 to "{}" }
        repeat(2) {
            val error = runCatching { api.ensureSession("test", page) }.exceptionOrNull()
            assertTrue(error is MeshCdzServiceUnavailableException && error.httpCode == 429)
        }
        assertEquals(1, calls)
        assertTrue(coordinator.remainingBackoffSeconds(school) in 1..90)
    }

    @Test fun rateLimitArrivingWhileWaitingPreventsAnotherAttempt() = runBlocking {
        var calls = 0
        val requests = CdzRequestCoordinator(delayFn = { coordinator.recordRateLimit(library, "90") })
        val result = requests.withTransientRetry<Unit>(hostOrUrl = library) {
            calls++
            Result.failure(MeshCdzNetworkException("offline"))
        }
        assertEquals(1, calls)
        assertEquals(429, (result.exceptionOrNull() as MeshCdzServiceUnavailableException).httpCode)
    }

    @Test fun wrappedCancellationDoesNotTurnIntoUserError() = runBlocking {
        val cancellation = CancellationException("screen closed")
        val caught = runCatching {
            CdzRequestCoordinator().withTransientRetry<Unit> { Result.failure(cancellation) }
        }.exceptionOrNull()
        assertSame(cancellation, caught)
    }

    @Test fun concurrentMetadataLookupsShareOneLibraryRenewal() = runBlocking {
        val refresh = AtomicInteger()
        val lookups = AtomicInteger()
        val bothStarted = CountDownLatch(2)
        val firstRetried = CountDownLatch(1)
        val api = client { req ->
            when {
                req.url.host == "school.invalid" -> 200 to "<html></html>"
                req.url.encodedPath.endsWith("/refresh") -> {
                    val generation = refresh.incrementAndGet()
                    200 to """{"accessTokenEom":"test-$generation"}"""
                }
                req.url.encodedPath.endsWith("/info") -> {
                    val index = lookups.incrementAndGet()
                    if (index <= 2) {
                        bothStarted.countDown()
                        check(bothStarted.await(5, TimeUnit.SECONDS))
                        // A late second response must not evict the already-renewed session.
                        if (index == 2) check(firstRetried.await(5, TimeUnit.SECONDS))
                        401 to "{}"
                    } else {
                        firstRetried.countDown()
                        200 to """{"allowed_tries":1}"""
                    }
                }
                else -> error("Unexpected call")
            }
        }
        val results = List(2) { async(Dispatchers.IO) { api.challengeInfo("test", "1", page) } }.awaitAll()
        assertTrue(results.all { it.containsKey("allowed_tries") })
        assertEquals(4, lookups.get())
        assertEquals(2, refresh.get())
    }

    @Test fun deniedResultDoesNotStartNewSessionOrAttempt() = runBlocking {
        val calls = mutableListOf<String>()
        val api = client { req ->
            calls += req.url.encodedPath
            when {
                req.url.host == "school.invalid" -> 200 to "<html></html>"
                req.url.encodedPath.endsWith("/refresh") -> 200 to """{"accessTokenEom":"test"}"""
                else -> 403 to "{}"
            }
        }
        val error = runCatching { api.attemptResult("test", "1", 2L, page) }.exceptionOrNull()
        assertTrue(error is MeshCdzServerLockedException && error.httpCode == 403)
        assertEquals(1, calls.count { it.endsWith("/refresh") })
        assertEquals(3, calls.size)
    }

    @Test fun expiredLoginWhileSavingKeepsDraftAndDoesNotSubmit() {
        val assignment = DigitalAssignment("local", "demo", "material", "subject", "test", "title",
            sourceKind = DigitalSourceKind.MESH_LIVE)
        val session = DigitalAssignmentSession(assignment.id, "test",
            progress = DigitalAssignmentProgress(answers = mapOf("q" to DigitalAnswer.Text("draft"))))
        val screen = DigitalAssignmentUiState(assignment = assignment, session = session)
        val updated = screen.afterLiveFailure(MeshCdzAuthRequiredException("Войдите снова"), "Ошибка")
        assertTrue(updated.needsMeshLogin)
        assertSame(session, updated.session)
        assertTrue(updated.session!!.serverSyncedQuestionIds.isEmpty())
        assertFalse(requireNotNull(updated.session).progress.localCompleted)
        assertFalse(screen.afterLiveFailure(MeshCdzNetworkException("offline"), "Ошибка").needsMeshLogin)
        assertFalse(screen.afterLiveFailure(MeshCdzServiceUnavailableException(503, "позже"), "Ошибка").needsMeshLogin)
    }

    @Test fun sensitiveErrorsAreReplacedWithActionableFallback() {
        val fallback = "Не удалось обновить задание."
        for (detail in listOf("cookie: a=private", "refresh_token=private", """{"accessToken":"private"}""")) {
            assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage(detail, fallback))
        }
        assertEquals("Повторите вход.", DelayedSubmitTimer.sanitizeUserMessage("Повторите вход.", fallback))
    }
}
