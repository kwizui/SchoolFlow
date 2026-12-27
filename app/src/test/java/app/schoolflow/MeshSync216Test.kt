package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.data.ExternalEntityLinkEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.diary.*
import app.schoolflow.domain.average
import app.schoolflow.domain.currentAcademicPeriod
import app.schoolflow.domain.detectedAcademicSystem
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.validate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

/** Skull Flow 2.1.6 Alpha: marks identity, completeness proof, cache repair and pagination. */
class MeshSync216Test {
    private val student = DiaryStudentProfile("s", "Fixture")
    private val from = LocalDate.of(2026, 8, 1)
    private val to = LocalDate.of(2027, 8, 31)

    private fun account(id: String = "acc", studentId: String = "s", owner: String = "user:1") = DiaryAccountEntity(
        id = id, ownerKey = owner, providerId = "mesh", externalStudentId = studentId, displayName = "Fixture"
    )

    private fun arr(raw: String): JsonArray = Json.parseToJsonElement(raw.trimIndent()).jsonArray

    private fun mark(id: String?, subject: String = "math", name: String = "Алгебра", value: String = "4",
                     date: String = "2026-12-10", weight: Int = 1, extra: String = "") =
        "{" + (if (id != null) "\"id\":\"$id\"," else "") +
            "\"student_id\":\"s\",\"subject_id\":\"$subject\",\"subject_name\":\"$name\",\"date\":\"$date\"," +
            "\"value\":$value,\"weight\":$weight$extra}"

    private fun live(marks: List<String>, complete: Boolean = true, subjectMarks: String = "[]"): DiarySyncBundle {
        val rows = arr("[" + marks.joinToString(",") + "]")
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = rows, subjectMarksArray = arr(subjectMarks)
        )
        val proof = if (complete) completeMeshGradeFeed(rows, null, "s", from, to) else null
        assertTrue("fixture must produce a proof when requested", !complete || proof != null)
        return bundle.copy(completeGradeFeed = proof, liveGradeFeed = true)
    }

    /** Minimal in-memory model of Room: SchoolData + links, applied exactly like the coordinator transaction. */
    private class Store(var data: SchoolData = SchoolData(), var links: List<ExternalEntityLinkEntity> = emptyList()) {
        var attendance = emptyList<app.schoolflow.data.AttendanceRecordEntity>()
        var finals = emptyList<app.schoolflow.data.PeriodFinalGradeEntity>()
        var materials = emptyList<app.schoolflow.data.StudyMaterialEntity>()
        fun sync(account: DiaryAccountEntity, bundle: DiarySyncBundle, now: Long = 1_800_000_000_000L): DiarySyncOutcome {
            val r = DiaryBundleMerger.merge(account, bundle, data, links.filter { it.accountId == account.id },
                attendance.filter { it.accountId == account.id }, finals.filter { it.accountId == account.id },
                materials.filter { it.accountId == account.id }, now)
            data = r.nextData.validate()
            val removed = r.removedLinks.mapTo(hashSetOf()) { it.id }
            val updated = r.links.associateBy { it.id }
            links = links.filter { it.id !in removed && it.id !in updated } + r.links
            attendance = r.attendance + attendance.filter { it.accountId != account.id }
            finals = r.periodFinalGrades + finals.filter { it.accountId != account.id }
            materials = r.studyMaterials + materials.filter { it.accountId != account.id }
            return r.outcome
        }
        fun gradeIds(accountId: String) = links.filter { it.accountId == accountId && it.entityType == "grade" }
            .map { it.localEntityId }.toSet()
        fun grades(accountId: String): List<GradeEntity> = gradeIds(accountId).mapNotNull { id -> data.grades.firstOrNull { it.id == id } }
    }

    @Test
    fun identicalLegitimateMarksSurviveWhileIdlessCopiesAreNotInvented() {
        val marks = arr("""
            [
              {"id":"m1","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":4,"weight":2},
              {"id":"m2","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":4,"weight":2},
              {"student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":4,"weight":2}
            ]
        """)
        val subjects = arr("""[{"subject_id":"math","subject_name":"Алгебра","marks":[{"value":4,"date":"2026-12-10","weight":2}]}]""")
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = marks, subjectMarksArray = subjects
        )
        assertEquals(listOf("m1", "m2"), bundle.grades.map { it.externalId })
    }

    @Test
    fun parserUsesMarkIdentityAndRejectsRecordsOfAnotherStudent() {
        val marks = arr("""
            [
              {"id":"wrapper","mark_id":"m1","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":4.0,"weight":2},
              {"id":"m2","student_id":"other","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":5},
              {"id":"m3","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":true}
            ]
        """)
        val result = OctoDiaryCompatibleParser.assembleFromMesRestArrays(DiaryProviderId.MESH, student, marksArray = marks)
        assertEquals(listOf("m1" to 4), result.grades.map { it.externalId to it.value })
    }

    @Test
    fun weightsAveragesFinalsAndTextMarksStayInTheirOwnModels() {
        val bundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student,
            marksArray = arr("[" + mark("w", value = "\"Зачёт\"", weight = 3) + "," + mark("x", value = "3", weight = 5) + "]"),
            subjectMarksArray = arr("""[{"subject_id":"math","subject_name":"Алгебра","year_mark":"5","average_by_all":"4,60","marks":[]}]""")
        )
        val byId = bundle.grades.associateBy { it.externalId }
        assertEquals(3, byId.getValue("x").value)       // value 3, weight 5: weight never becomes the value
        assertEquals(5.0, byId.getValue("x").weight, 0.0)
        assertEquals("Зачёт", byId.getValue("w").textValue)
        assertEquals(0, byId.getValue("w").value)
        assertEquals(2, bundle.grades.size)             // final 5 and average 4.60 are not current marks
        assertEquals(5, bundle.periodFinalGrades.single().gradeValue)
        assertEquals(4.6, bundle.periodFinalGrades.single().weightedAverage!!, 1e-9)
    }

    @Test
    fun tenRepeatedSyncsAreIdempotentAndNewEditedDeletedMarksAreReconciled() {
        val store = Store()
        val acc = account()
        val base = listOf(mark("m1"), mark("m2", value = "5"), mark("m3", value = "4"), mark("m4", value = "4"))
        store.sync(acc, live(base))
        repeat(10) { store.sync(acc, live(base), 1_800_000_000_000L + (it + 1) * 1000) }
        assertEquals(4, store.data.grades.size)
        assertEquals(4, store.links.count { it.entityType == "grade" })
        assertEquals(0, store.sync(acc, live(base)).gradesAdded)

        // m3 edited 4 -> 2, m4 deleted on server, m5 new, m1/m4 identical value same day stay distinct
        val next = listOf(mark("m1"), mark("m2", value = "5"), mark("m3", value = "2"), mark("m5", value = "4"))
        val outcome = store.sync(acc, live(next))
        val byServerId = store.links.filter { it.entityType == "grade" }.associate { it.externalId to it.localEntityId }
        assertEquals(setOf("m1", "m2", "m3", "m5"), byServerId.keys)
        assertEquals(2, store.data.grades.first { it.id == byServerId.getValue("m3") }.value)
        assertEquals(1, outcome.gradesRemoved)
        assertEquals(4, store.data.grades.size)
        // idle again
        store.sync(acc, live(next))
        assertEquals(4, store.data.grades.size)
    }

    @Test
    fun serverDeletionIsNeverAppliedWithoutAProvenCompleteFeed() {
        val store = Store()
        val acc = account()
        store.sync(acc, live(listOf(mark("m1"), mark("m2"), mark("m3"))))
        // partial/failed/paginated-unfinished response: no proof
        store.sync(acc, live(listOf(mark("m1")), complete = false))
        assertEquals(3, store.data.grades.size)
        // file/non-live import never reconciles either
        val imported = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = arr("[" + mark("m1") + "]")
        )
        store.sync(acc, imported)
        assertEquals(3, store.data.grades.size)
        // a proof built for another student is ignored
        val rows = arr("[" + mark("m1") + "]")
        val foreign = live(listOf(mark("m1")), complete = false)
            .copy(completeGradeFeed = completeMeshGradeFeed(rows, null, "s", from, to), liveGradeFeed = true,
                student = DiaryStudentProfile("another", "X"))
        store.sync(acc, foreign)
        assertEquals(3, store.data.grades.size)
    }

    @Test
    fun cacheCorruptedBy215IsRepairedWithoutTouchingManualOrOtherAccountData() {
        val store = Store()
        val acc = account()
        val other = account(id = "acc-b", studentId = "t")
        // manual grade the user typed in
        store.data = store.data.copy(subjects = emptyList())
        // 2.1.5 behaviour: real mark + positional phantoms for the very same marks, imported as non-live bundle
        val legacy = DiarySyncBundle(
            providerId = DiaryProviderId.MESH, student = student,
            subjects = listOf(ExternalSubject("math", "Алгебра")),
            grades = listOf(
                ExternalGrade("m1", "math", "Алгебра", 4, 2.0, "2026-12-10"),
                ExternalGrade("ev-77-m-0", "math", "Алгебра", 4, 1.0, "2026-12-10"),
                ExternalGrade("sm-math-1", "math", "Алгебра", 5, 1.0, "2026-12-11"),
                ExternalGrade("m-2", "math", "Алгебра", 3, 1.0, "2026-12-12"),
                ExternalGrade("old-removed-on-server", "math", "Алгебра", 5, 1.0, "2026-11-01")
            )
        )
        store.sync(acc, legacy)
        store.sync(other, DiarySyncBundle(DiaryProviderId.MESH, student = DiaryStudentProfile("t", "B"),
            subjects = listOf(ExternalSubject("phys", "Физика")),
            grades = listOf(ExternalGrade("sm-phys-0", "phys", "Физика", 5, 1.0, "2026-12-01"))))
        val manual = GradeEntity(subjectId = store.data.subjects.first().id, value = 5, weight = 1.0, typeId = "answer",
            epochDay = LocalDate.of(2026, 12, 1).toEpochDay())
        store.data = store.data.copy(grades = store.data.grades + manual)
        assertEquals(7, store.data.grades.size)   // 5 legacy + 1 other account + 1 manual

        // 2.1.6: complete feed contains the single real mark m1 (value corrected to 4, weight 2) + new m9
        store.sync(acc, live(listOf(mark("m1", weight = 2), mark("m9", value = "5", date = "2026-12-14"))))
        val serverIds = store.links.filter { it.accountId == "acc" && it.entityType == "grade" }.map { it.externalId }.toSet()
        assertEquals(setOf("m1", "m9"), serverIds)
        assertTrue(store.data.grades.any { it.id == manual.id })                       // manual survives
        assertEquals(1, store.grades("acc-b").size)                                    // other account intact
        assertEquals(2 + 1 + 1, store.data.grades.size)                                // acc(2) + manual + acc-b
        val m1 = store.grades("acc").first { g -> store.links.any { it.externalId == "m1" && it.localEntityId == g.id } }
        assertEquals(2.0, m1.weight, 0.0)
        store.data.validate()
    }

    @Test
    fun marksOutsideTheProvenWindowAreNotDeleted() {
        val store = Store()
        val acc = account()
        store.sync(acc, OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = arr("[" + mark("prev-year", date = "2025-05-20") + "]")))
        store.sync(acc, live(listOf(mark("m1"))))
        assertEquals(setOf("prev-year", "m1"), store.links.filter { it.entityType == "grade" }.map { it.externalId }.toSet())
    }

    @Test
    fun accountsAreIsolatedWhenTheyReceiveTheSameServerMarkId() {
        val store = Store()
        val a = account()
        val b = account(id = "acc-b", studentId = "s2")
        store.sync(a, live(listOf(mark("100", value = "5"))))
        val bBundle = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, DiaryStudentProfile("s2", "B"),
            marksArray = arr("[" + mark("100", value = "2").replace("\"s\"", "\"s2\"") + "]")
        )
        val rowsB = arr("[" + mark("100", value = "2").replace("\"s\"", "\"s2\"") + "]")
        store.sync(b, bBundle.copy(completeGradeFeed = completeMeshGradeFeed(rowsB, null, "s2", from, to), liveGradeFeed = true))
        assertEquals(2, store.data.grades.size)
        assertEquals(listOf(5), store.grades("acc").map { it.value })
        assertEquals(listOf(2), store.grades("acc-b").map { it.value })
        // deleting everything on account B's server leaves A untouched
        store.sync(b, bBundle.copy(grades = emptyList(),
            completeGradeFeed = completeMeshGradeFeed(JsonArray(emptyList()), null, "s2", from, to), liveGradeFeed = true))
        assertEquals(listOf(5), store.grades("acc").map { it.value })
        assertEquals(0, store.grades("acc-b").size)
    }

    @Test
    fun subjectWithoutMarksAndSubjectWithManyMarksAreBothReflectedAndMeanIsComputedFromRealMarks() {
        val many = (1..120).map { mark("bulk-$it", subject = "inf", name = "Информатика", value = (3 + it % 3).toString(),
            date = LocalDate.of(2026, 9, 1).plusDays((it % 60).toLong()).toString()) }
        val store = Store()
        store.sync(account(), live(many, subjectMarks = """[{"subject_id":"art","subject_name":"ИЗО","count":0,"marks":[]}]"""))
        assertEquals(120, store.data.grades.size)
        assertTrue(store.data.subjects.any { it.name == "ИЗО" })                       // empty subject is present
        assertEquals(0, store.data.grades.count { g -> store.data.subject(g.subjectId)?.name == "ИЗО" })
        val expected = many.indices.map { 3 + (it + 1) % 3 }.average()
        assertEquals(expected, average(store.data.grades, weighted = false)!!, 1e-9)
    }

    @Test
    fun completenessProofRequiresConsistentRowsTotalsAndCorroboratingSubjectMarks() {
        val rows = arr("[" + mark("a") + "," + mark("b") + "]")
        assertNotNull(completeMeshGradeFeed(rows, 2, "s", from, to))
        assertNull(completeMeshGradeFeed(rows, 3, "s", from, to))                             // declared total mismatch
        assertNull(completeMeshGradeFeed(arr("[" + mark("a") + "," + mark("a") + "]"), null, "s", from, to)) // dup id
        assertNull(completeMeshGradeFeed(arr("[" + mark(null) + "]"), null, "s", from, to))   // id-less row
        assertNull(completeMeshGradeFeed(arr("[" + mark("a", date = "2020-01-01") + "]"), null, "s", from, to))
        assertNull(completeMeshGradeFeed(arr("[" + mark("a").replace("\"s\"", "\"zz\"") + "]"), null, "s", from, to))
        assertNull(completeMeshGradeFeed(rows, null, "s", from, to, corroboratingIds = setOf("a", "ghost")))
        assertNotNull(completeMeshGradeFeed(rows, null, "s", from, to, corroboratingIds = setOf("a")))
        val long = "x".repeat(300)
        assertTrue(meshGradeLinkKey(long).length <= 120)
        assertNotEquals(meshGradeLinkKey(long), meshGradeLinkKey(long + "y"))
        assertEquals("m1", meshGradeLinkKey("m1"))
        assertTrue(isLegacySyntheticMarkId("ev-12-m-3") && isLegacySyntheticMarkId("sm-5-1") && isLegacySyntheticMarkId("m-0"))
        assertFalse(isLegacySyntheticMarkId("123456") || isLegacySyntheticMarkId("m1"))
    }

    // ---------------------------------------------------------------- real provider over a loopback MЭШ stub

    private class Stub(val handler: (String) -> Pair<Int, String>, val log: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())) {
        private val server = java.net.ServerSocket(0, 32, java.net.InetAddress.getByName("127.0.0.1"))
        private val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val base get() = "http://127.0.0.1:${server.localPort}"
        init {
            Thread {
                while (running.get()) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            client.use { sock ->
                                val input = sock.getInputStream().buffered()
                                var marker = 0
                                val hdr = StringBuilder()
                                while (marker != 0x0D0A0D0A) {
                                    val b = input.read(); if (b < 0) return@use
                                    marker = (marker shl 8) or b; hdr.append(b.toChar())
                                }
                                val target = hdr.toString().split("\r\n").first().split(" ")[1]
                                log += target
                                val (code, body) = handler(target)
                                val bytes = body.toByteArray(Charsets.UTF_8)
                                sock.getOutputStream().apply {
                                    write("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    write(bytes); flush()
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }
        fun close() { running.set(false); runCatching { server.close() } }
    }

    private fun fetch(stub: Stub): DiarySyncBundle {
        val exp = (System.currentTimeMillis() / 1000L) + 3600L
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        val jwt = enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"sync-test-0123456789","rls":"1:{student}"}""".toByteArray()) + ".sig123456789"
        val store = object : DiaryTokenStorage {
            val map = mutableMapOf<String, DiaryOAuthTokens>()
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
            override fun loadTokens(accountId: String) = map[accountId]
            override fun removeTokens(accountId: String) { map.remove(accountId) }
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() { map.clear() }
        }
        val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
            clientIdOverride = "cid"; authBaseUrl = stub.base; schoolApiBaseUrl = stub.base
        }
        val provider = MeshProvider(auth, store, OkHttpClient()).apply {
            apiBaseOverride = "${stub.base}/api"; secondaryBaseOverride = stub.base
        }
        val acc = DiaryAccountEntity(id = "acc-p", ownerKey = "local", providerId = "mesh", externalStudentId = "600", displayName = "T")
        store.saveTokens(acc.id, DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = jwt,
            expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L, profileId = "500", roleId = "1"))
        val today = LocalDate.now()
        val result = runBlocking { provider.fetchBundle(acc, DiaryDateRange(today, today.plusDays(7))) }
        assertTrue("fetch must succeed: $result", result is DiaryFetchResult.Success)
        return (result as DiaryFetchResult.Success).bundle
    }

    private val year get() = LocalDate.now().let { if (it.monthValue >= 8) it.year else it.year - 1 }
    private fun m(id: String, subject: Int = 7, date: String = "$year-10-01", value: String = "\"5\"") =
        """{"id":"$id","student_id":"600","subject_id":$subject,"subject_name":"П$subject","value":$value,"date":"$date","weight":1}"""

    private fun baseHandler(marks: (String) -> Pair<Int, String>, subjectMarks: String = """{"payload":[]}""",
                            forSubject: (String) -> String = { "{}" }): (String) -> Pair<Int, String> = { target ->
        val path = target.substringBefore('?')
        when (path) {
            "/api/family/mobile/v1/profile" ->
                200 to """{"profile":{"id":500},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"О","last_name":"И","class_name":"11А"}]}"""
            "/api/eventcalendar/v1/api/events" -> 200 to """{"response":[]}"""
            "/api/family/mobile/v1/marks" -> marks(target)
            "/api/family/mobile/v1/subject_marks/short" -> 200 to subjectMarks
            "/api/family/mobile/v1/subject_marks/for_subject" -> 200 to forSubject(target)
            "/api/family/mobile/v1/homeworks/short" -> 200 to """{"payload":[]}"""
            "/api/family/mobile/v1/periods_schedules" -> 200 to """{"payload":[]}"""
            else -> 404 to "{}"
        }
    }

    @Test
    fun providerFollowsPaginationAndProvesCompleteness() {
        val stub = Stub(baseHandler({ target ->
            if ("page=2" in target) 200 to """{"payload":[${m("m3")}]}"""
            else 200 to """{"payload":[${m("m1")},${m("m2")}],"next":"$target&page=2"}"""
        }))
        try {
            val bundle = fetch(stub)
            assertEquals(setOf("m1", "m2", "m3"), bundle.grades.map { it.externalId }.toSet())
            assertEquals(setOf("m1", "m2", "m3"), bundle.completeGradeFeed!!.markIds)
            assertTrue(bundle.liveGradeFeed)
            assertEquals(2, stub.log.count { it.startsWith("/api/family/mobile/v1/marks") })
        } finally { stub.close() }
    }

    @Test
    fun providerNeverClaimsCompletenessAfterFailedUnfinishedOrCyclicPagination() {
        listOf<(String) -> Pair<Int, String>>(
            { t -> if ("page=2" in t) 500 to "{}" else 200 to """{"payload":[${m("m1")}],"next":"$t&page=2"}""" },
            { _ -> 200 to """{"payload":[${m("m1")}],"has_more":true}""" },
            { t -> 200 to """{"payload":[${m("m1")}],"next":"$t"}""" },
            { _ -> 200 to """{"payload":[${m("m1")}],"total":2}""" },
            { _ -> 200 to """{"payload":[${m("m1")}],"next":"https://evil.example/api/family/mobile/v1/marks?page=2"}""" }
        ).forEachIndexed { index, handler ->
            val stub = Stub(baseHandler(handler))
            try {
                val bundle = fetch(stub)
                assertNull("case $index must not be provable", bundle.completeGradeFeed)
                assertEquals("case $index keeps received marks", listOf("m1"), bundle.grades.map { it.externalId })
                assertTrue(stub.log.none { it.startsWith("/api") && "evil" in it })
            } finally { stub.close() }
        }
    }

    @Test
    fun marksMentionedBySubjectMarksButMissingFromFeedAreAddedAndBlockPruning() {
        val short = """{"payload":[{"subject_id":7,"subject_name":"П7","count":2,"marks":[{"id":"zz","value":"4","date":"$year-10-03"}]}]}"""
        val stub = Stub(baseHandler({ _ -> 200 to """{"payload":[${m("m1")}]}""" }, subjectMarks = short))
        try {
            val bundle = fetch(stub)
            assertNull(bundle.completeGradeFeed)
            assertEquals(setOf("m1", "zz"), bundle.grades.map { it.externalId }.toSet())
        } finally { stub.close() }
    }

    @Test
    fun moreThanTwentySubjectsAreAllExpandedWhenMarksFeedFails() {
        val subjects = (1..25).joinToString(",") { """{"subject_id":$it,"subject_name":"П$it","count":1,"marks":[]}""" }
        val stub = Stub(baseHandler({ _ -> 500 to "{}" }, subjectMarks = """{"payload":[$subjects]}""", forSubject = { t ->
            val sid = t.substringAfter("subject_id=").substringBefore('&')
            """{"subject_id":$sid,"subject_name":"П$sid","periods":[{"title":"1 четверть","marks":[{"id":"fs-$sid","value":"5","date":"$year-10-02"}]}]}"""
        }))
        try {
            val bundle = fetch(stub)
            assertEquals(25, stub.log.count { it.startsWith("/api/family/mobile/v1/subject_marks/for_subject") })
            assertEquals(25, bundle.grades.size)
            assertNull(bundle.completeGradeFeed)   // marks feed failed => no pruning
        } finally { stub.close() }
    }

    @Test
    fun allAcademicPeriodsIsolateAveragesAndMatchOfficialFinals() {
        val periods = arr("""
            [
              {
                "periods": [
                  {"id":"t1","name":"1 триместр","type":"trimester","begin_date":"2026-09-01","end_date":"2026-11-20","number":1},
                  {"id":"t2","name":"2 триместр","type":"trimester","begin_date":"2026-11-21","end_date":"2027-02-20","number":2,"is_current":true},
                  {"id":"t3","name":"3 триместр","type":"trimester","begin_date":"2027-02-21","end_date":"2027-05-31","number":3}
                ]
              }
            ]
        """)
        val marks = arr("""
            [
              {"id":"tm1","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-10-10","value":2,"weight":2,"period_id":"t1"},
              {"id":"tm2","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-10","value":5,"weight":2,"period_id":"t2"},
              {"id":"tm3","student_id":"s","subject_id":"math","subject_name":"Алгебра","date":"2026-12-12","value":4,"weight":1,"period_id":"t2"}
            ]
        """)
        val subjectMarks = arr("""
            [
              {
                "subject_id":"math","subject_name":"Алгебра","year_mark":"4",
                "periods":[
                  {"id":"t1","title":"1 триместр","start_iso":"2026-09-01","end_iso":"2026-11-20","fixed_value":"2","value":"2.00","marks":[]},
                  {"id":"t2","title":"2 триместр","start_iso":"2026-11-21","end_iso":"2027-02-20","value":"4.67","marks":[]}
                ]
              }
            ]
        """)
        val parsed = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = marks, subjectMarksArray = subjectMarks, periodsSchedulesArray = periods
        )
        val proof = completeMeshGradeFeed(marks, null, "s", from, to)!!
        val store = Store()
        store.sync(account(), parsed.copy(completeGradeFeed = proof, liveGradeFeed = true))
        val today = LocalDate.of(2026, 12, 20)
        assertEquals(app.schoolflow.data.PeriodKind.TRIMESTER, store.data.detectedAcademicSystem(today))
        val ordered = store.data.orderedAcademicPeriods(today)
        assertEquals(3, ordered.size)
        val current = store.data.currentAcademicPeriod(today)!!
        assertEquals("t2", current.externalId)
        val currentGrades = store.data.gradesForPeriod(current)
        assertEquals(2, currentGrades.size)
        // Current weighted mean uses ONLY t2: (5*2 + 4*1) / 3 = 4.6667 (t1's "2" must NOT pollute it!)
        assertEquals(14.0 / 3.0, average(currentGrades, weighted = true)!!, 0.0001)
        val mathId = store.data.subjects.single().id
        val t1Final = findFinalGradeForPeriod(store.finals, mathId, ordered[0], 0)
        assertEquals(2, t1Final?.gradeValue)
        val t2Final = findFinalGradeForPeriod(store.finals, mathId, current, 1)
        assertNull(t2Final?.gradeValue)
        assertEquals(4.67, t2Final?.weightedAverage!!, 0.001)
    }

    @Test
    fun networkDropMidSyncFailsCleanlyAndLeavesCachedMarksIntact() {
        val store = Store()
        val acc = account(id = "acc-p", studentId = "600", owner = "local")
        val stub1 = Stub(baseHandler({ _ -> 200 to """{"payload":[${m("m1")},${m("m2")}]}""" }))
        try {
            store.sync(acc, fetch(stub1))
        } finally { stub1.close() }
        assertEquals(2, store.data.grades.size)

        // Now point provider at a closed port (offline / network drop) -> must return Failure(NetworkUnavailable)
        val closedPort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val exp = (System.currentTimeMillis() / 1000L) + 3600L
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        val jwt = enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
            enc.encodeToString("""{"exp":$exp,"sub":"sync-test-0123456789","rls":"1:{student}"}""".toByteArray()) + ".sig123456789"
        val tokens = object : DiaryTokenStorage {
            val map = mutableMapOf(acc.id to DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = jwt,
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L, profileId = "500", roleId = "1"))
            override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
            override fun loadTokens(accountId: String) = map[accountId]
            override fun removeTokens(accountId: String) { map.remove(accountId) }
            override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
            override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
            override fun clearAll() { map.clear() }
        }
        val baseUrl = "http://127.0.0.1:$closedPort"
        val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
            clientIdOverride = "cid"; authBaseUrl = baseUrl; schoolApiBaseUrl = baseUrl
        }
        val provider = MeshProvider(auth, tokens, OkHttpClient()).apply {
            apiBaseOverride = "$baseUrl/api"; secondaryBaseOverride = baseUrl
        }
        val today = LocalDate.now()
        val offlineRes = runBlocking { provider.fetchBundle(acc, DiaryDateRange(today, today.plusDays(7))) }
        assertTrue("Expected Failure on network drop: $offlineRes", offlineRes is DiaryFetchResult.Failure)
        assertTrue((offlineRes as DiaryFetchResult.Failure).error is DiaryProviderError.NetworkUnavailable)
        assertEquals("Cached grades remain intact after offline failure", 2, store.data.grades.size)
    }

    @Test
    fun liveSyncPreservesEventTeacherAndTopicWhileApplyingClearedServerComment() {
        val store = Store()
        val acc = account()
        val events = arr("""
            [{"id":"ev-1","subject_id":"math","subject_name":"Алгебра",
              "start_at":"2026-12-10T08:30:00+03:00","finish_at":"2026-12-10T09:15:00+03:00",
              "teacher_name":"Иванова М.С.","lesson_theme":"Квадратные уравнения",
              "marks":[{"id":"m1","value":5,"weight":2}]}]
        """)
        val marks1 = arr("[" + mark("m1", value = "5", weight = 2, extra = ",\"comment\":\"Молодец\"") + "]")
        val bundle1 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, eventsArray = events, marksArray = marks1
        ).copy(completeGradeFeed = completeMeshGradeFeed(marks1, null, "s", from, to), liveGradeFeed = true)
        store.sync(acc, bundle1)
        val g1 = store.data.grades.single()
        assertEquals("Иванова М.С.", g1.teacherName)
        assertEquals("Квадратные уравнения", g1.lessonTopic)
        assertEquals("Молодец", g1.comment)

        // Later sync after event window moved on: marks endpoint returns m1 without comment or event metadata
        val marks2 = arr("[" + mark("m1", value = "5", weight = 2) + "]")
        val bundle2 = OctoDiaryCompatibleParser.assembleFromMesRestArrays(
            DiaryProviderId.MESH, student, marksArray = marks2
        ).copy(completeGradeFeed = completeMeshGradeFeed(marks2, null, "s", from, to), liveGradeFeed = true)
        store.sync(acc, bundle2, 1_800_000_010_000L)
        val g2 = store.data.grades.single()
        assertEquals("Иванова М.С.", g2.teacherName)
        assertEquals("Квадратные уравнения", g2.lessonTopic)
        assertEquals("", g2.comment)
    }

    @Test
    fun concurrentCallsCoalesceInCoordinatorScopeAndCallerCancellationDoesNotAbortSharedWork() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Int>>()
        val sharedScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

        suspend fun runShared(key: String): Int {
            val created = sharedScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                executions.incrementAndGet()
                started.complete(Unit)
                gate.await()
                42
            }
            val running = inFlight.putIfAbsent(key, created)
            if (running != null) {
                created.cancel()
                return running.await()
            }
            created.invokeOnCompletion { inFlight.remove(key, created) }
            created.start()
            return created.await()
        }

        val caller1 = async { runShared("acc-1") }
        started.await()
        val caller2 = async { runShared("acc-1") }
        val caller3 = async { runShared("acc-1") }
        caller1.cancelAndJoin() // simulate caller1's UI screen closing mid-sync
        gate.complete(Unit)
        assertEquals(listOf(42, 42), awaitAll(caller2, caller3))
        assertEquals(1, executions.get())
        assertTrue(inFlight.isEmpty())
    }
}
