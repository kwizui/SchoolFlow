package app.schoolflow

import app.schoolflow.data.AcademicPeriodEntity
import app.schoolflow.data.AcademicYearEntity
import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.PeriodKind
import app.schoolflow.data.ScheduleOverrideEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.diary.DiaryAuthCapability
import app.schoolflow.diary.DiaryAuthExchangeResult
import app.schoolflow.diary.DiaryAuthPreparation
import app.schoolflow.diary.DiaryAuthProvider
import app.schoolflow.diary.DiaryBundleMerger
import app.schoolflow.diary.DiaryOAuthManager
import app.schoolflow.diary.DiaryOAuthTokens
import app.schoolflow.diary.DiaryProviderId
import app.schoolflow.diary.DiaryStudentProfile
import app.schoolflow.diary.DiarySyncBundle
import app.schoolflow.diary.DiaryTokenStorage
import app.schoolflow.diary.ExternalAcademicPeriod
import app.schoolflow.diary.ExternalGrade
import app.schoolflow.diary.ExternalLesson
import app.schoolflow.diary.MeshAuthorizedHttp
import app.schoolflow.diary.OctoDiaryCompatibleParser
import app.schoolflow.diary.PendingOAuthHandshake
import app.schoolflow.diary.PeriodGradeKind
import app.schoolflow.domain.UNKNOWN_GRADE_TEACHER_LABEL
import app.schoolflow.domain.average
import app.schoolflow.domain.gradeTeacherLabel
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.resolveGradeTeacher
import app.schoolflow.workbook.MeshWorkbookClient
import app.schoolflow.workbook.WorkLoadOutcome
import app.schoolflow.workbook.WorkbookCacheSanitizer
import app.schoolflow.workbook.WorkbookCacheStore
import app.schoolflow.workbook.WorkbookErrorKind
import app.schoolflow.workbook.WorkbookFileValidator
import app.schoolflow.workbook.WorkbookRetry
import app.schoolflow.workbook.WorkbookSubject
import app.schoolflow.workbook.WorkbookWorkDetail
import app.schoolflow.workbook.WorkbookWorkSummary
import app.schoolflow.workbook.WorkbookWorkType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

class Release295Rc1Test {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val student = DiaryStudentProfile("101", "Тестовый Ученик", "10А", "Школа")
    private val account = DiaryAccountEntity(
        id = "acc-mesh-295",
        ownerKey = "local",
        providerId = DiaryProviderId.MESH.wireId,
        externalStudentId = "101",
        displayName = "Тестовый Ученик",
        active = true
    )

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

    private fun testHttp(baseUrl: String): MeshAuthorizedHttp {
        val store = InMemoryTokenStorage()
        store.saveTokens(
            account.id,
            DiaryOAuthTokens(
                providerId = DiaryProviderId.MESH,
                accessToken = "fake-token-295",
                profileId = "101",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L
            )
        )
        val mgr = DiaryOAuthManager({ if (it == DiaryProviderId.MESH) FakeMeshAuthProvider() else null }, store)
        return MeshAuthorizedHttp(store, mgr, OkHttpClient()).apply {
            baseUrlOverride = baseUrl
            oauthManagerOverride = mgr
        }
    }

    private fun testCtx() = MeshAuthorizedHttp.MeshStudentContext(
        accountId = account.id,
        profileId = 101L,
        studentId = 101L,
        personGuid = "person-guid-295"
    )

    private fun src(rel: String): String =
        File("src/main/java/app/schoolflow/$rel").let { if (it.isFile) it else File("app/src/main/java/app/schoolflow/$rel") }.readText()

    private fun arr(raw: String): JsonArray = json.parseToJsonElement(raw) as JsonArray

    private fun startServer(handler: (String, AtomicInteger) -> Pair<Int, ByteArray>): Pair<HttpServer, AtomicInteger> {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.rawPath
            val (code, bytes) = handler(path, hits)
            ex.responseHeaders.add("Content-Type", if (path.endsWith(".jpg")) "image/jpeg" else "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to hits
    }

    @Test fun versionIs295Rc1Code97() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.7-rc3-dev" else "2.9.7-rc3"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(99, BuildConfig.VERSION_CODE)
        val gradle = File("build.gradle.kts").let { if (it.isFile) it else File("app/build.gradle.kts") }.readText()
        assertTrue(gradle.contains("versionCode = 99"))
        assertTrue(gradle.contains("""versionName = "2.9.7-rc3""""))
    }

    @Test fun retryUsesExponentialBackoffAndStopsOnNonRetryableErrors() = runBlocking {
        // Delays scale exponentially and respect maxDelayMs cap.
        assertEquals(800L, WorkbookRetry.delayBeforeAttempt(1))
        assertEquals(1600L, WorkbookRetry.delayBeforeAttempt(2))
        assertEquals(3200L, WorkbookRetry.delayBeforeAttempt(3))
        assertEquals(8000L, WorkbookRetry.delayBeforeAttempt(10))

        // Transient failure recovers on attempt 3 with recorded delays [800, 1600].
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val value = WorkbookRetry.withBackoff(
            maxAttempts = 3,
            sleep = { sleeps += it }
        ) {
            attempts++
            if (attempts < 3) throw UnknownHostException("offline")
            "ok"
        }
        assertEquals("ok", value)
        assertEquals(3, attempts)
        assertEquals(listOf(800L, 1600L), sleeps)

        // Timeout is transient and bounded at maxAttempts.
        val timeoutAttempts = AtomicInteger(0)
        val failed = runCatching {
            WorkbookRetry.withBackoff(maxAttempts = 3, sleep = {}) {
                timeoutAttempts.incrementAndGet()
                throw SocketTimeoutException("timeout")
            }
        }.exceptionOrNull()
        assertTrue(failed is SocketTimeoutException)
        assertEquals(3, timeoutAttempts.get())

        // Non-retryable HTTP 4xx / 401 / 403 / 429 fail immediately on attempt 1.
        for (nonRetry in listOf(
            MeshWorkbookClient.WorkbookHttpException(WorkbookErrorKind.SESSION_EXPIRED, "401", retryable = false),
            MeshWorkbookClient.WorkbookHttpException(WorkbookErrorKind.FORBIDDEN, "403", retryable = false),
            MeshWorkbookClient.WorkbookHttpException(WorkbookErrorKind.RATE_LIMITED, "429", retryable = false),
            MeshWorkbookClient.WorkbookHttpException(WorkbookErrorKind.NETWORK_ERROR, "400", retryable = false)
        )) {
            val count = AtomicInteger(0)
            runCatching {
                WorkbookRetry.withBackoff(maxAttempts = 3, sleep = {}) {
                    count.incrementAndGet()
                    throw nonRetry
                }
            }
            assertEquals("Must not auto-retry ${nonRetry.message}", 1, count.get())
        }

        // CancellationException propagates immediately without retry.
        val cancelCount = AtomicInteger(0)
        val cancelled = runCatching {
            WorkbookRetry.withBackoff(maxAttempts = 3, sleep = {}) {
                cancelCount.incrementAndGet()
                throw CancellationException("stop")
            }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(1, cancelCount.get())
    }

    @Test fun workbookClientDistinguishes500Error404EmptyMalformedJsonAndRecoversAfterOutage() = runBlocking {
        val mode = AtomicInteger(0) // 0=500, 1=503 then 200, 2=404, 3=malformed200, 4=empty200, 5=400
        val (server, hits) = startServer { path, counter ->
            val n = counter.incrementAndGet()
            when (mode.get()) {
                0 -> 500 to """{"error":"boom"}""".toByteArray()
                1 -> if (n == 1) 503 to """{"error":"temp"}""".toByteArray()
                     else 200 to """{"studentWorkId":55,"lessonScheduleItemId":700,"workType":"INDEPENDENT_WORK","subjectName":"Физика"}""".toByteArray()
                2 -> 404 to """{"error":"not found"}""".toByteArray()
                3 -> 200 to "not-json{".toByteArray()
                4 -> 200 to "{}".toByteArray()
                5 -> 400 to """{"error":"bad request"}""".toByteArray()
                else -> 404 to ByteArray(0)
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = MeshWorkbookClient(testHttp(base))
            val ctx = testCtx()

            // HTTP 500 must throw a retryable NETWORK_ERROR (NOT return null / Empty).
            mode.set(0)
            val err500 = runCatching { client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK) }.exceptionOrNull()
            assertTrue("Expected WorkbookHttpException for 500, got $err500", err500 is MeshWorkbookClient.WorkbookHttpException)
            assertTrue((err500 as MeshWorkbookClient.WorkbookHttpException).retryable)

            // Temporary 503 followed by 200 succeeds via retry backoff.
            mode.set(1)
            hits.set(0)
            val recovered = WorkbookRetry.withBackoff(sleep = {}) {
                client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK)
            }
            assertNotNull(recovered)
            assertEquals(55L, recovered?.studentWorkId)
            assertEquals(2, hits.get())

            // Definitive 404 returns null (Empty).
            mode.set(2)
            assertNull(client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK))

            // Malformed JSON on 200 throws retryable error instead of silently returning null.
            mode.set(3)
            val errBad = runCatching { client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK) }.exceptionOrNull()
            assertTrue(errBad is MeshWorkbookClient.WorkbookHttpException && errBad.retryable)

            // Empty JSON object with no workId/content returns null (never persisted).
            mode.set(4)
            assertNull(client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK))

            // HTTP 400 is non-retryable.
            mode.set(5)
            val err400 = runCatching { client.fetchWorkDetail(account, ctx, 700L, WorkbookWorkType.INDEPENDENT_WORK) }.exceptionOrNull()
            assertTrue(err400 is MeshWorkbookClient.WorkbookHttpException && !err400.retryable)
        } finally {
            server.stop(0)
        }

        // After server stops (simulated offline), error is classified as transient (not cached as empty).
        val offlineClient = MeshWorkbookClient(testHttp("http://127.0.0.1:${server.address.port}"))
        val offlineErr = runCatching { offlineClient.fetchWorkDetail(account, testCtx(), 700L, WorkbookWorkType.INDEPENDENT_WORK) }.exceptionOrNull()
        assertNotNull(offlineErr)
        val outcome = WorkbookRetry.classify(offlineErr!!)
        assertTrue(outcome.transient)
        assertEquals(WorkbookErrorKind.NETWORK_ERROR, outcome.kind)
    }

    @Test fun cacheSanitizerAndFileValidatorRecoverCorruptAndStaleEntries() {
        val now = 1_800_000_000_000L
        val validDetail = WorkbookWorkDetail(studentWorkId = 10L, lessonScheduleItemId = 100L, cachedAtMs = now - 60_000L)
        val emptyCorrupt = WorkbookWorkDetail(studentWorkId = 0L, lessonScheduleItemId = 101L, cachedAtMs = now)
        val futureSkewed = WorkbookWorkDetail(studentWorkId = 11L, lessonScheduleItemId = 102L, cachedAtMs = now + 86_400_000L)

        // Legacy v1 cache: drops corrupt empty entry, keeps valid entry with cachedAtMs=0 for forced refresh.
        val legacy = WorkbookCacheStore(
            schemaVersion = 1,
            detailsByKey = mapOf("a|100" to validDetail, "a|101" to emptyCorrupt),
            subjectsByAccount = mapOf("k1" to listOf(WorkbookSubject(1L, "Алгебра")), "k2" to emptyList()),
            subjectsCachedAtByAccount = mapOf("k1" to now),
            worksBySubjectKey = mapOf("w1" to listOf(WorkbookWorkSummary(1L, 100L)), "w2" to emptyList()),
            worksCachedAtBySubjectKey = mapOf("w1" to now)
        )
        val repairedLegacy = WorkbookCacheSanitizer.sanitize(legacy, nowMs = now)
        assertEquals(WorkbookCacheSanitizer.CURRENT_SCHEMA, repairedLegacy.schemaVersion)
        assertNull(repairedLegacy.detailsByKey["a|101"])
        assertEquals(0L, repairedLegacy.detailsByKey["a|100"]?.cachedAtMs)
        assertEquals(1, repairedLegacy.subjectsByAccount.size)
        assertTrue(repairedLegacy.subjectsCachedAtByAccount.isEmpty())
        assertEquals(1, repairedLegacy.worksBySubjectKey.size)
        assertTrue(repairedLegacy.worksCachedAtBySubjectKey.isEmpty())

        // Current v2 cache: valid timestamp kept, future timestamp reset to 0L.
        val v2 = WorkbookCacheStore(
            schemaVersion = WorkbookCacheSanitizer.CURRENT_SCHEMA,
            detailsByKey = mapOf("a|100" to validDetail, "a|102" to futureSkewed),
            subjectsByAccount = mapOf("k1" to listOf(WorkbookSubject(1L, "Физика"))),
            subjectsCachedAtByAccount = mapOf("k1" to now + 999_999L)
        )
        val repairedV2 = WorkbookCacheSanitizer.sanitize(v2, nowMs = now)
        assertEquals(now - 60_000L, repairedV2.detailsByKey["a|100"]?.cachedAtMs)
        assertEquals(0L, repairedV2.detailsByKey["a|102"]?.cachedAtMs)
        assertTrue(repairedV2.subjectsCachedAtByAccount.isEmpty())

        // Magic-byte validation catches HTML error pages, JSON bodies, and 0-byte files saved as images/PDF.
        val dir = Files.createTempDirectory("sf_wb_val_").toFile()
        try {
            val html = File(dir, "bad.jpg").apply { writeText("<!DOCTYPE html><html><body>502</body></html>") }
            val jsonErr = File(dir, "bad2.png").apply { writeText("""{"error":"unauthorized"}""") }
            val empty = File(dir, "empty.jpg").apply { writeBytes(ByteArray(0)) }
            val jpeg = File(dir, "ok.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)) }
            val pdf = File(dir, "ok.pdf").apply { writeBytes("%PDF-1.7\n".toByteArray()) }

            assertFalse(WorkbookFileValidator.isPlausible(html, "jpg"))
            assertFalse(WorkbookFileValidator.isPlausible(jsonErr, "png"))
            assertFalse(WorkbookFileValidator.isPlausible(empty, "jpg"))
            assertTrue(WorkbookFileValidator.isPlausible(jpeg, "jpg"))
            assertTrue(WorkbookFileValidator.isPlausible(pdf, "pdf"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun downloadToFileRejectsEmptyAndTruncatedBodies() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/empty.jpg") { ex ->
            ex.sendResponseHeaders(200, 0L)
            ex.responseBody.close()
        }
        server.createContext("/trunc.jpg") { ex ->
            ex.responseHeaders.add("Content-Type", "image/jpeg")
            ex.sendResponseHeaders(200, 200L) // promises 200 bytes, sends only 4
            ex.responseBody.use { it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())) }
        }
        server.createContext("/good.jpg") { ex ->
            val data = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
            ex.responseHeaders.add("Content-Type", "image/jpeg")
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
        }
        server.start()
        val dir = Files.createTempDirectory("sf_dl_").toFile()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val http = testHttp(base)

            val emptyDest = File(dir, "empty.jpg")
            assertTrue(http.downloadToFile(account, "$base/empty.jpg", emptyDest).isFailure)
            assertFalse(emptyDest.exists())

            val truncDest = File(dir, "trunc.jpg")
            assertTrue(http.downloadToFile(account, "$base/trunc.jpg", truncDest).isFailure)
            assertFalse(truncDest.exists())
            assertFalse(File(dir, "trunc.jpg.part").exists())

            val goodDest = File(dir, "good.jpg")
            val ok = http.downloadToFile(account, "$base/good.jpg", goodDest)
            assertTrue(ok.isSuccess)
            assertTrue(WorkbookFileValidator.isPlausible(goodDest, "jpg"))
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test fun markAuthorFieldsOverrideSubjectTeacherAndBackfillOldGradesWithoutGuessing() {
        // 1. Mark with explicit author/created_by + mark referencing subject_marks directory id.
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            providerId = DiaryProviderId.MESH,
            student = student,
            marksArray = arr("""[
                {"id":"m-author","subject_id":10,"subject_name":"Алгебра","value":"5","date":"2026-12-10","lesson_schedule_item_id":"501",
                 "author":{"id":888,"last_name":"Морозов","first_name":"Артём","middle_name":"Сергеевич"}},
                {"id":"m-created","subject_id":10,"subject_name":"Алгебра","value":"4","date":"2026-12-11",
                 "created_by_name":"Кузнецова Ирина Павловна"},
                {"id":"m-dir","subject_id":10,"subject_name":"Алгебра","value":"5","date":"2026-12-12","teacher_id":"777"},
                {"id":"m-conflict-id","subject_id":10,"subject_name":"Алгебра","value":"3","date":"2026-12-10","lesson_schedule_item_id":"501","teacher_id":"999"},
                {"id":"m-none","subject_id":20,"subject_name":"История","value":"4","date":"2026-12-12"}
            ]"""),
            scheduleItemsArray = arr("""[
                {"lesson":{"schedule_item_id":"501","subject_id":10,"date":"2026-12-10","begin_time":"09:00",
                 "teacher":{"id":111,"last_name":"Иванова","first_name":"Мария","middle_name":"Петровна"}}}
            ]"""),
            subjectMarksArray = arr("""[
                {"subject_id":10,"subject_name":"Алгебра",
                 "teachers":[{"id":777,"last_name":"Белов","first_name":"Николай","middle_name":"Олегович"}]}
            ]""")
        )
        val byExt = bundle.grades.associateBy { it.externalId }
        assertEquals("Морозов Артём Сергеевич", byExt["m-author"]?.teacherName)
        assertEquals("Кузнецова Ирина Павловна", byExt["m-created"]?.teacherName)
        assertEquals("Белов Николай Олегович", byExt["m-dir"]?.teacherName)
        assertTrue("Conflicting explicit teacher_id must not inherit wrong lesson teacher", byExt["m-conflict-id"]?.teacherName.isNullOrBlank())
        assertTrue("Grade without author/lesson metadata must stay blank", byExt["m-none"]?.teacherName.isNullOrBlank())

        // 2. Old grade stored without teacherName (or with legacy placeholder) gets backfilled once lesson teacher arrives.
        val firstMerge = DiaryBundleMerger.merge(
            account = account,
            bundle = DiarySyncBundle(
                providerId = DiaryProviderId.MESH,
                student = student,
                grades = listOf(
                    ExternalGrade("g-old", "10", "Алгебра", 5, dateIso = "2026-12-15", lessonExternalId = "601", teacherName = null),
                    ExternalGrade("g-keep", "10", "Алгебра", 4, dateIso = "2026-12-15", lessonExternalId = "601", teacherName = "Автор Оценки")
                )
            ),
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val oldId = firstMerge.nextData.grades.first { it.value == 5 }.id
        val keepId = firstMerge.nextData.grades.first { it.value == 4 }.id
        assertNull(firstMerge.nextData.grades.first { it.id == oldId }.teacherName)
        assertEquals(UNKNOWN_GRADE_TEACHER_LABEL, gradeTeacherLabel(firstMerge.nextData, firstMerge.nextData.grades.first { it.id == oldId }, readOnly = true))

        // Follow-up schedule-only sync delivers the replaced lesson teacher for 601.
        val scheduleMerge = DiaryBundleMerger.merge(
            account = account,
            bundle = DiarySyncBundle(
                providerId = DiaryProviderId.MESH,
                student = student,
                lessons = listOf(
                    ExternalLesson(
                        externalId = "601", subjectExternalId = "10", subjectName = "Алгебра",
                        dateIso = "2026-12-15", weekday = 2, position = 1,
                        startMinute = 540, endMinute = 585, room = "204",
                        teacher = "Замещающий Учитель", replaced = true, scheduleItemId = "601"
                    )
                ),
                scheduleWindow = app.schoolflow.diary.DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20))
            ),
            current = firstMerge.nextData,
            initialLinks = firstMerge.links,
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val backfilled = scheduleMerge.nextData.grades.first { it.id == oldId }
        val preserved = scheduleMerge.nextData.grades.first { it.id == keepId }
        assertEquals("Замещающий Учитель", backfilled.teacherName)
        assertEquals("Автор Оценки", preserved.teacherName)
    }

    @Test fun periodSwitchBetweenQuartersAndTrimestersPreservesTeachersAndGpaWithoutDuplicates() {
        val subj = SubjectEntity("s1", "Математика", 0xFF7BA7F7.toInt(), "MATH")
        val y = AcademicYearEntity("y1", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay())
        val q1 = AcademicPeriodEntity("q1", "y1", PeriodKind.QUARTER, "1 четверть", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 10, 31).toEpochDay())
        val q2 = AcademicPeriodEntity("q2", "y1", PeriodKind.QUARTER, "2 четверть", LocalDate.of(2026, 11, 1).toEpochDay(), LocalDate.of(2026, 12, 31).toEpochDay())
        val t1 = AcademicPeriodEntity("t1", "y1", PeriodKind.TRIMESTER, "1 триместр", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 11, 30).toEpochDay())
        val t2 = AcademicPeriodEntity("t2", "y1", PeriodKind.TRIMESTER, "2 триместр", LocalDate.of(2026, 12, 1).toEpochDay(), LocalDate.of(2027, 2, 28).toEpochDay())

        val g1 = GradeEntity(id = "g1", subjectId = "s1", value = 5, weight = 2.0, typeId = "answer", epochDay = LocalDate.of(2026, 10, 10).toEpochDay(), teacherName = "Смирнова А.В.", periodId = "q1")
        val g2 = GradeEntity(id = "g2", subjectId = "s1", value = 4, weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 11, 15).toEpochDay(), teacherName = "Петров И.Н.", periodId = "q2")
        val g3 = GradeEntity(id = "g3", subjectId = "s1", value = 3, weight = 1.0, typeId = "answer", epochDay = LocalDate.of(2026, 12, 10).toEpochDay(), teacherName = null, periodId = "q2")

        val data = SchoolData(subjects = listOf(subj), years = listOf(y), periods = listOf(q1, q2, t1, t2), grades = listOf(g1, g2, g3))
        val q1Marks = data.gradesForPeriod(q1)
        val q2Marks = data.gradesForPeriod(q2)
        val t1Marks = data.gradesForPeriod(t1)
        val t2Marks = data.gradesForPeriod(t2)

        assertEquals(listOf("g1"), q1Marks.map { it.id })
        assertEquals(listOf("g2", "g3"), q2Marks.map { it.id })
        assertEquals(listOf("g1", "g2"), t1Marks.map { it.id })
        assertEquals(listOf("g3"), t2Marks.map { it.id })
        assertEquals(3, (q1Marks + q2Marks).distinctBy { it.id }.size)
        assertEquals(3, (t1Marks + t2Marks).distinctBy { it.id }.size)

        // Weighted average for T1: (5*2 + 4*1) / (2+1) = 14/3
        assertEquals(14.0 / 3.0, data.copy(config = data.config.copy(weighted = true)).average(t1Marks)!!, 0.0001)
        assertEquals(4.5, data.copy(config = data.config.copy(weighted = false)).average(t1Marks)!!, 0.0001)

        // Teachers preserved across period views; unknown resolves to null in domain & fallback label in UI.
        assertEquals("Смирнова А.В.", gradeTeacherLabel(data, t1Marks.first { it.id == "g1" }, readOnly = true))
        assertEquals("Петров И.Н.", gradeTeacherLabel(data, t1Marks.first { it.id == "g2" }, readOnly = true))
        assertNull(resolveGradeTeacher(data, t2Marks.single(), readOnly = true))
        assertEquals(UNKNOWN_GRADE_TEACHER_LABEL, gradeTeacherLabel(data, t2Marks.single(), readOnly = true))
    }

    @Test fun uiContractsCoverWorkbookRetry() {
        val workbookUi = src("ui/WorkbookScreens.kt")
        val workbookLessonUi = src("ui/WorkbookLessonUi.kt")

        // Explicit retry & load state handling in workbook screens.
        assertTrue(workbookUi.contains("WorkbookLoadPhase.EMPTY"))
        assertTrue(workbookUi.contains("state.stale"))
        assertTrue(workbookLessonUi.contains("onRetryLoad"))
    }
}
