package app.schoolflow

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.schoolflow.data.*
import app.schoolflow.diary.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * On-device Android 16 (API 36) instrumentation verification for Alpha 2.1.14:
 * exercises real MainActivity, DiaryOAuthRedirectActivity, WorkManager, Android Keystore,
 * Room DB, and Jetpack Compose UI against an embedded local HTTP MЭШ protocol mock.
 */
@RunWith(AndroidJUnit4::class)
class Release2114InstrumentedTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val device: UiDevice get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Before
    fun resetGuard() {
        MeshAntiFraudGuard.resetForTests()
    }

    private class LocalMockServer(
        private val handler: (method: String, path: String, headers: Map<String, String>, body: String) -> Triple<Int, Map<String, String>, String>
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}"
        private val running = AtomicBoolean(true)
        private val worker = thread(start = true, isDaemon = true) {
            while (running.get()) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(start = true, isDaemon = true) {
                    runCatching {
                        client.use { sock ->
                            sock.soTimeout = 10_000
                            val input = sock.getInputStream().buffered()
                            var marker = 0
                            val hdrBuf = StringBuilder()
                            while (marker != 0x0D0A0D0A) {
                                val b = input.read()
                                if (b < 0) return@use
                                marker = (marker shl 8) or b
                                hdrBuf.append(b.toChar())
                            }
                            val lines = hdrBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                            val first = lines.firstOrNull().orEmpty().split(" ")
                            val method = first.getOrElse(0) { "GET" }
                            val path = first.getOrElse(1) { "/" }
                            val headers = mutableMapOf<String, String>()
                            lines.drop(1).forEach { line ->
                                val idx = line.indexOf(':')
                                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                            val len = headers["content-length"]?.toIntOrNull() ?: 0
                            val reqBody = if (len > 0) {
                                val buf = ByteArray(len)
                                DataInputStream(input).readFully(buf)
                                String(buf, Charsets.UTF_8)
                            } else ""
                            val (code, extraHeaders, body) = handler(method, path, headers, reqBody)
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val reason = when (code) {
                                200 -> "OK"
                                302 -> "Found"
                                401 -> "Unauthorized"
                                429 -> "Too Many Requests"
                                503 -> "Service Unavailable"
                                else -> "Status"
                            }
                            val hdrStr = buildString {
                                append("HTTP/1.1 $code $reason\r\n")
                                if (!extraHeaders.keys.any { it.equals("Content-Type", true) }) {
                                    append("Content-Type: application/json; charset=utf-8\r\n")
                                }
                                extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                                append("Content-Length: ${bytes.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            sock.getOutputStream().apply {
                                write(hdrStr.toByteArray(Charsets.UTF_8))
                                write(bytes)
                                flush()
                            }
                        }
                    }
                }
            }
        }
        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(1_000) }
        }
    }

    private fun makeJwt(deltaSec: Long, sub: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val exp = (System.currentTimeMillis() / 1000L) + deltaSec
        val hdr = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val pl = enc.encodeToString("""{"exp":$exp,"sub":"$sub","rls":"1:{student}"}""".toByteArray())
        return "$hdr.$pl.sig2114"
    }

    @Suppress("UNCHECKED_CAST")
    private fun getPrivateField(target: Any, name: String): Any {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val f = runCatching { cls.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f.get(target)!!
            }
            cls = cls.superclass
        }
        error("Field $name not found on ${target.javaClass.name}")
    }

    private fun launchMainActivityClean() {
        val launch = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        context.startActivity(launch)
    }

    /**
     * Exact P0 reproduction scenario on real Android 16:
     * 1. Open Skull Flow -> onboarding appears
     * 2. Authorize in MЭШ via real DiaryOAuthRedirectActivity trampoline (with optional endpoints returning 401!)
     * 3. Wait for main interface ("Расписание") to open
     * 4. Do NOT touch anything for 15 seconds
     * 5. Assert: 0 crashes, WorkManager did NOT fire at t=0s (initialDelay=60m),
     *    no redundant syncScheduleWeek storm, no forced token refresh/wipe, session stays Authenticated
     * 6. Relaunch MainActivity (restart scenario) -> opens directly into main schedule, NOT onboarding/SessionExpired
     * 7. Sign out and re-authorize (re-auth scenario) -> clean session + 10s idle stability
     */
    @Test
    fun postAuthIdle15sRestartAndReAuthorizationRemainStableWithoutCrashOrReset() {
        val app = context.applicationContext as SchoolApp
        val coordinator = app.diaryCoordinator
        val registry = getPrivateField(coordinator, "registry") as DiaryProviderRegistry
        val tokenStorage = getPrivateField(coordinator, "tokenStorage") as DiaryTokenStorage
        val db = getPrivateField(coordinator, "db") as SchoolDatabase
        val prefs = InterfacePreferences(context)

        val meshProv = registry.mesh
        val meshAuth = meshProv.authProvider
        val origAuthBase = meshAuth.authBaseUrl
        val origSchoolApiBase = meshAuth.schoolApiBaseUrl
        val origApiOverride = meshProv.apiBaseOverride
        val origSecOverride = meshProv.secondaryBaseOverride
        val origSetup = runBlocking { prefs.readSetup() }

        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val jwtRef = AtomicReference(makeJwt(3600, "repro-2114-student"))
        val hits = CopyOnWriteArrayList<String>()
        val refreshHits = AtomicInteger(0)

        val server = LocalMockServer { method, path, _, _ ->
            hits += "$method $path"
            val clean = path.substringBefore('?')
            when {
                clean == "/sps/oauth/register" ->
                    Triple(200, emptyMap(), """{"client_id":"dyn-cid-2114","client_secret":"dyn-csec-2114"}""")
                clean == "/sps/oauth/te" ->
                    Triple(200, emptyMap(), """{"access_token":"mos-tok-2114","refresh_token":"mos-ref-2114","expires_in":3600}""")
                clean == "/v3/auth/sudir/auth" ->
                    Triple(200, emptyMap(), """{"user_authentication_for_mobile_response":{"mesh_access_token":"${jwtRef.get()}","mesh_refresh_token":"mesh-ref-2114","profile_id":"9001"}}""")
                clean == "/v3/token/refresh" -> {
                    refreshHits.incrementAndGet()
                    Triple(401, emptyMap(), """{"error":"invalid_grant"}""")
                }
                clean == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    Triple(200, emptyMap(), """[{"id":9001,"type":"StudentProfile"}]""")
                clean == "/api/family/mobile/v1/profile" ->
                    Triple(
                        200,
                        emptyMap(),
                        """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-repro-2114-0001","first_name":"Иван","last_name":"Петров","class_name":"10А","school":{"short_name":"Школа № 179"}}]}"""
                    )
                clean == "/api/eventcalendar/v1/api/events" ->
                    Triple(
                        200,
                        emptyMap(),
                        """{"response":[
                            {"id":"ev-y1","schedule_item_id":7001,"subject_id":101,"subject_name":"Алгебра","group_id":5,"start_at":"${yesterday}T08:30:00+03:00","finish_at":"${yesterday}T09:15:00+03:00"},
                            {"id":"ev-t1","schedule_item_id":7002,"subject_id":101,"subject_name":"Алгебра","group_id":5,"start_at":"${today}T08:30:00+03:00","finish_at":"${today}T09:15:00+03:00"},
                            {"id":"ev-t2","schedule_item_id":7003,"subject_id":102,"subject_name":"Физика","group_id":6,"start_at":"${today}T09:25:00+03:00","finish_at":"${today}T10:10:00+03:00"}
                        ]}"""
                    )
                clean == "/api/family/mobile/v1/schedule" ->
                    Triple(
                        200,
                        emptyMap(),
                        """{"date":"$today","activities":[
                            {"type":"LESSON","begin_time":"08:30","lesson":{"id":7002,"subject_id":101,"group_id":5,"teacher":{"user_id":51,"last_name":"Иванова","first_name":"Мария"}}},
                            {"type":"LESSON","begin_time":"09:25","lesson":{"id":7003,"subject_id":102,"group_id":6,"teacher":{"user_id":52,"last_name":"Сидоров","first_name":"Алексей"}}}
                        ]}"""
                    )
                // Optional web/enrichment endpoints return HTTP 401 (exact real-world MЭШ behavior!)
                clean == "/api/family/web/v1/schedule" ||
                    clean == "/api/family/mobile/v1/lesson_schedule_items" ||
                    clean.startsWith("/api/family/mobile/v1/lesson_schedule_items/") ||
                    clean == "/api/family/web/v1/homeworks" ||
                    clean == "/api/family/mobile/v1/visits" ->
                    Triple(401, emptyMap(), """{"message":"web subsystem requires web token"}""")
                clean == "/api/family/mobile/v1/marks" ->
                    Triple(
                        200,
                        emptyMap(),
                        """{"payload":[{"id":"m-1","student_id":9002,"subject_id":101,"subject_name":"Алгебра","value":5,"weight":1,"date":"$today","control_form_name":"Ответ на уроке"}]}"""
                    )
                clean == "/api/family/mobile/v1/subjects/list" ->
                    Triple(200, emptyMap(), """{"payload":[{"subject_id":101,"subject_name":"Алгебра"},{"subject_id":102,"subject_name":"Физика"}]}""")
                clean == "/api/family/mobile/v1/subject_marks/short" ->
                    Triple(200, emptyMap(), """{"payload":[{"subject_id":101,"subject_name":"Алгебра","count":1,"marks":[{"id":"m-1","value":5,"date":"$today"}]}]}""")
                clean == "/api/family/mobile/v1/homeworks/short" ->
                    Triple(200, emptyMap(), """{"payload":[{"homework_entry_student_id":"hw-1","subject_id":101,"subject_name":"Алгебра","description":"Решить №10–12","date_prepared_for":"$today"}]}""")
                else ->
                    Triple(200, emptyMap(), """{"payload":[]}""")
            }
        }

        try {
            runBlocking {
                db.diary().accountsForOwner("local").forEach {
                    coordinator.deleteImportedPersonalData(it.id, removeAccount = true)
                }
                tokenStorage.clearAll()
                prefs.writeSetup(SetupSession(welcomeDismissed = false, draft = null))
            }
            WorkManager.getInstance(context).cancelAllWork().result.get()

            meshAuth.authBaseUrl = server.baseUrl
            meshAuth.schoolApiBaseUrl = server.baseUrl
            meshProv.apiBaseOverride = "${server.baseUrl}/api"
            meshProv.secondaryBaseOverride = server.baseUrl
            meshAuth.clearClientCredentials(false)

            // 1. Launch MainActivity just like a user tapping the app icon
            launchMainActivityClean()
            assertTrue("Onboarding must appear on fresh launch", device.wait(Until.hasObject(By.text("Войти через МЭШ")), 12_000))

            // 2. Initial authorization via real DiaryOAuthRedirectActivity trampoline
            val prep1 = runBlocking {
                coordinator.beginOfficialAuthorizationAsync(context, DiaryProviderId.MESH, isCollege = false, launchBrowser = false)
            }
            assertTrue("Expected Ready prep: $prep1", prep1 is DiaryAuthPreparation.Ready)
            val hs1 = (prep1 as DiaryAuthPreparation.Ready).launchSpec.handshake
            val redirect1 = Uri.parse("${hs1.redirectUri}?code=code-repro-2114&state=${hs1.state}")
            context.startActivity(
                Intent(Intent.ACTION_VIEW, redirect1).apply {
                    setClass(context, DiaryOAuthRedirectActivity::class.java)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )

            // 3. Wait for main interface ("Расписание")
            assertTrue("Main interface must open after MЭШ redirect", device.wait(Until.hasObject(By.text("Расписание")), 15_000))

            // 4. Do NOT press anything for 15 seconds!
            SystemClock.sleep(15_000)

            // 5. Verify 0 crashes, 0 logout, 0 forced refresh, 0 WorkManager immediate run, 0 schedule storm
            assertTrue("Main interface must stay alive after 15s idle", device.hasObject(By.text("Расписание")))
            assertFalse("SessionExpired sheet must NOT appear", device.hasObject(By.text("Сессия МЭШ истекла")))
            assertTrue(
                "Session must remain Authenticated after 15s idle, was ${coordinator.sessionState.value}",
                coordinator.sessionState.value is DiarySessionState.Authenticated
            )
            assertEquals("Optional endpoint 401 must NOT trigger token refresh", 0, refreshHits.get())
            val eventCalendarHits = hits.count { it.contains("/api/eventcalendar/v1/api/events") }
            assertEquals("Initial login + MeshScheduleScreen open must NOT cause duplicate eventcalendar storm", 1, eventCalendarHits)

            val workInfos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(DiarySyncCoordinator.WORK_NAME).get()
            assertEquals("Periodic background worker must be scheduled once", 1, workInfos.size)
            assertEquals("Periodic worker must stay ENQUEUED (not run at t=0s)", WorkInfo.State.ENQUEUED, workInfos.single().state)
            assertEquals("Periodic worker must have 0 immediate run attempts after login", 0, workInfos.single().runAttemptCount)
            assertTrue(
                "Periodic worker initialDelayMillis must be >= 60 min, was ${workInfos.single().initialDelayMillis}",
                workInfos.single().initialDelayMillis >= 3_600_000L
            )

            val accounts = runBlocking { db.diary().accountsForOwner("local") }
            assertEquals("Account must persist", 1, accounts.size)
            val savedTok = tokenStorage.loadTokens(accounts.single().id)
            assertNotNull("Tokens must persist in real Keystore", savedTok)
            assertEquals("meshRefreshToken must remain intact", "mesh-ref-2114", savedTok!!.meshRefreshToken)
            assertEquals("mosRefreshToken must remain intact", "mos-ref-2114", savedTok.mosRefreshToken)

            // 6. App Restart scenario: press Home and relaunch MainActivity fresh
            device.pressHome()
            SystemClock.sleep(1_000)
            launchMainActivityClean()
            assertTrue("Restart must open main schedule directly", device.wait(Until.hasObject(By.text("Расписание")), 12_000))
            SystemClock.sleep(5_000)
            assertFalse("Restart must NOT reset to onboarding", device.hasObject(By.text("Добро пожаловать в Skull Flow")))
            assertFalse("Restart must NOT show SessionExpired", device.hasObject(By.text("Сессия МЭШ истекла")))
            assertTrue("Session must stay Authenticated after restart", coordinator.sessionState.value is DiarySessionState.Authenticated)

            // 7. Re-authorization scenario: voluntary sign-out -> clean re-login -> 10s idle
            runBlocking {
                coordinator.deleteImportedPersonalData(accounts.single().id, removeAccount = true)
            }
            assertTrue("Sign-out must transition to Unauthenticated", coordinator.sessionState.value is DiarySessionState.Unauthenticated)

            jwtRef.set(makeJwt(3600, "reauth-2114-student"))
            val prep2 = runBlocking {
                coordinator.beginOfficialAuthorizationAsync(context, DiaryProviderId.MESH, isCollege = false, launchBrowser = false)
            }
            assertTrue("Re-auth prep must succeed: $prep2", prep2 is DiaryAuthPreparation.Ready)
            val hs2 = (prep2 as DiaryAuthPreparation.Ready).launchSpec.handshake
            val redirect2 = Uri.parse("${hs2.redirectUri}?code=code-reauth-2114&state=${hs2.state}")
            context.startActivity(
                Intent(Intent.ACTION_VIEW, redirect2).apply {
                    setClass(context, DiaryOAuthRedirectActivity::class.java)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            assertTrue("Main interface must stay visible after re-auth", device.wait(Until.hasObject(By.text("Расписание")), 15_000))
            SystemClock.sleep(10_000)
            assertTrue("Session must be Authenticated after re-auth + 10s idle", coordinator.sessionState.value is DiarySessionState.Authenticated)
            assertEquals("Exactly 1 account after re-auth", 1, runBlocking { db.diary().accountsForOwner("local") }.size)
        } finally {
            meshAuth.authBaseUrl = origAuthBase
            meshAuth.schoolApiBaseUrl = origSchoolApiBase
            meshProv.apiBaseOverride = origApiOverride
            meshProv.secondaryBaseOverride = origSecOverride
            meshAuth.clearClientCredentials(false)
            runBlocking {
                db.diary().accountsForOwner("local").forEach {
                    coordinator.deleteImportedPersonalData(it.id, removeAccount = true)
                }
                tokenStorage.clearAll()
                prefs.writeSetup(origSetup)
            }
            WorkManager.getInstance(context).cancelAllWork().result.get()
            server.close()
        }
    }

    /**
     * Real Android Keystore + Room verification of:
     * - Internet loss & recovery (tokens preserved, cached Room data readable, auto recovery)
     * - Token expiration + concurrent grades/schedule/homework sync (single-flight refresh, 0 conflicts)
     * - Cold launch session restore (`restoreDiarySessionsOnLaunch`)
     */
    @Test
    fun offlineLossRecoveryTokenExpirationAndConcurrentSyncOnRealKeystoreAndRoom() {
        val app = context.applicationContext as SchoolApp
        val coordinator = app.diaryCoordinator
        val registry = getPrivateField(coordinator, "registry") as DiaryProviderRegistry
        val tokenStorage = getPrivateField(coordinator, "tokenStorage") as DiaryTokenStorage
        val db = getPrivateField(coordinator, "db") as SchoolDatabase
        val repo = app.repository
        val prefs = InterfacePreferences(context)

        val meshProv = registry.mesh
        val meshAuth = meshProv.authProvider
        val origAuthBase = meshAuth.authBaseUrl
        val origSchoolApiBase = meshAuth.schoolApiBaseUrl
        val origApiOverride = meshProv.apiBaseOverride
        val origSecOverride = meshProv.secondaryBaseOverride
        val origSetup = runBlocking { prefs.readSetup() }

        val today = LocalDate.now()
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val activeJwt = AtomicReference(makeJwt(3600, "ks-v1"))
        val refreshCount = AtomicInteger(0)
        val simulateOutage = AtomicBoolean(false)

        val server = LocalMockServer { _, path, headers, _ ->
            if (simulateOutage.get()) {
                return@LocalMockServer Triple(503, emptyMap(), """{"error":"service_unavailable"}""")
            }
            val clean = path.substringBefore('?')
            val bearer = headers["authorization"].orEmpty().removePrefix("Bearer ").trim()
            when {
                clean == "/v3/token/refresh" -> {
                    val n = refreshCount.incrementAndGet()
                    val next = makeJwt(3600, "ks-v${n + 1}")
                    activeJwt.set(next)
                    Triple(200, emptyMap(), """{"mesh_access_token":"$next","mesh_refresh_token":"ks-mesh-ref-$n"}""")
                }
                clean == "/api/ej/acl/v1/mod-acl/users/profile_info" ->
                    Triple(200, emptyMap(), """[{"id":9001,"type":"StudentProfile"}]""")
                clean == "/api/family/mobile/v1/profile" -> {
                    if (bearer != activeJwt.get()) Triple(401, emptyMap(), """{"error":"expired"}""")
                    else Triple(200, emptyMap(), """{"profile":{"id":9001},"children":[{"id":9002,"contingent_guid":"guid-ks-2114","first_name":"Иван","last_name":"Петров","class_name":"10А"}]}""")
                }
                clean == "/api/eventcalendar/v1/api/events" -> {
                    if (bearer != activeJwt.get()) Triple(401, emptyMap(), """{"error":"expired"}""")
                    else Triple(200, emptyMap(), """{"response":[{"id":"ev-ks-1","schedule_item_id":9101,"subject_id":101,"subject_name":"Алгебра","start_at":"${today}T08:30:00+03:00","finish_at":"${today}T09:15:00+03:00","teacher":{"user_id":9,"last_name":"Иванова","first_name":"Мария"}}]}""")
                }
                clean == "/api/family/mobile/v1/marks" -> {
                    if (bearer != activeJwt.get()) Triple(401, emptyMap(), """{"error":"expired"}""")
                    else Triple(200, emptyMap(), """{"payload":[{"id":"m-ks-1","student_id":9002,"subject_id":101,"subject_name":"Алгебра","value":5,"weight":1,"date":"$today"}]}""")
                }
                clean == "/api/family/mobile/v1/homeworks/short" -> {
                    if (bearer != activeJwt.get()) Triple(401, emptyMap(), """{"error":"expired"}""")
                    else Triple(200, emptyMap(), """{"payload":[{"homework_entry_student_id":"hw-ks-1","subject_id":101,"subject_name":"Алгебра","description":"Параграф 5","date_prepared_for":"$today"}]}""")
                }
                else -> Triple(200, emptyMap(), """{"payload":[]}""")
            }
        }

        try {
            runBlocking {
                db.diary().accountsForOwner("local").forEach {
                    coordinator.deleteImportedPersonalData(it.id, removeAccount = true)
                }
                tokenStorage.clearAll()
            }
            meshAuth.authBaseUrl = server.baseUrl
            meshAuth.schoolApiBaseUrl = server.baseUrl
            meshProv.apiBaseOverride = "${server.baseUrl}/api"
            meshProv.secondaryBaseOverride = server.baseUrl

            runBlocking {
                val accId = "acc-ks-2114"
                db.diary().putAccount(
                    DiaryAccountEntity(
                        id = accId,
                        ownerKey = "local",
                        providerId = DiaryProviderId.MESH.wireId,
                        externalStudentId = "9002",
                        displayName = "Иван Петров",
                        className = "10А",
                        schoolName = "Школа № 179",
                        active = true,
                        autoSyncEnabled = true
                    )
                )
                tokenStorage.saveTokensAtomic(
                    accId,
                    DiaryOAuthTokens(
                        providerId = DiaryProviderId.MESH,
                        accessToken = activeJwt.get(),
                        refreshToken = "ks-mos-ref-0",
                        meshRefreshToken = "ks-mesh-ref-0",
                        mosRefreshToken = "ks-mos-ref-0",
                        expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                        profileId = "9001",
                        roleId = "1"
                    ),
                    allowVersionReset = true
                )

                // Initial baseline sync into real Room DB
                val baseOutcome = coordinator.syncAccount(accId, notifyNew = false)
                assertTrue("Baseline sync must succeed: ${baseOutcome.error}", baseOutcome.isSuccess)
                val snapBefore = repo.snapshot()
                assertTrue("Grades must be cached in Room", snapBefore.grades.isNotEmpty())
                assertTrue("Homework must be cached in Room", snapBefore.homework.isNotEmpty())
                assertTrue("Lessons must be cached in Room", snapBefore.lessons.isNotEmpty())

                // 1. Internet loss (503 outage + unreachable socket)
                simulateOutage.set(true)
                meshProv.clearResponseCache(accId)
                val outageOutcome = coordinator.syncAccount(accId, notifyNew = false)
                assertFalse("Outage sync reports error", outageOutcome.isSuccess)
                assertTrue("Session must be TemporarilyUnavailable", coordinator.sessionState.value is DiarySessionState.TemporarilyUnavailable)
                assertNotNull("Real Keystore tokens must remain intact", tokenStorage.loadTokens(accId))
                assertTrue("Cached Room data must remain accessible offline", repo.snapshot().grades.isNotEmpty())

                // 2. Internet recovery
                simulateOutage.set(false)
                val recovered = coordinator.syncAccount(accId, notifyNew = false)
                assertTrue("Recovery sync must succeed: ${recovered.error}", recovered.isSuccess)
                assertTrue("Session must return to Authenticated", coordinator.sessionState.value is DiarySessionState.Authenticated)

                // 3. Token expiration + concurrent grades/schedule/homework sync
                val cur = tokenStorage.loadTokens(accId)!!
                tokenStorage.saveTokensAtomic(
                    accId,
                    cur.copy(accessToken = makeJwt(-120, "ks-expired"), expiresAtEpochMs = System.currentTimeMillis() - 120_000L),
                    expectedMinVersion = cur.tokenVersion
                )
                meshProv.clearResponseCache(accId)
                val concurrent = listOf(
                    async { coordinator.syncAccount(accId, notifyNew = false).isSuccess },
                    async { coordinator.syncAccount(accId, notifyNew = false).isSuccess },
                    async { coordinator.syncScheduleWeek(accId, monday, force = true) },
                    async { coordinator.syncScheduleWeek(accId, monday.plusWeeks(1), force = true) }
                ).awaitAll()
                assertTrue("All concurrent syncs after token expiration must succeed: $concurrent", concurrent.all { it })
                assertEquals("Single-flight refresh must run exactly once", 1, refreshCount.get())
                assertTrue("Session must stay Authenticated", coordinator.sessionState.value is DiarySessionState.Authenticated)

                // 4. Cold launch restore path (`restoreDiarySessionsOnLaunch`)
                val restoredOutcomes = coordinator.restoreDiarySessionsOnLaunch(minIntervalMs = 0L, notifyNew = false)
                assertTrue("Restore on launch must succeed: $restoredOutcomes", restoredOutcomes.all { it.isSuccess })
                assertTrue("Session must be Authenticated after restore", coordinator.sessionState.value is DiarySessionState.Authenticated)
            }
        } finally {
            meshAuth.authBaseUrl = origAuthBase
            meshAuth.schoolApiBaseUrl = origSchoolApiBase
            meshProv.apiBaseOverride = origApiOverride
            meshProv.secondaryBaseOverride = origSecOverride
            runBlocking {
                db.diary().accountsForOwner("local").forEach {
                    coordinator.deleteImportedPersonalData(it.id, removeAccount = true)
                }
                tokenStorage.clearAll()
                prefs.writeSetup(origSetup)
            }
            WorkManager.getInstance(context).cancelAllWork().result.get()
            server.close()
        }
    }
}
