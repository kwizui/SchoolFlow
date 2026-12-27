package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.diary.*
import app.schoolflow.domain.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Release214Test {

    // ==================== 1 & 2. CALENDAR CLASSIFICATION, HOLIDAYS, VACATIONS & HOMEWORK COPY ====================

    @Test
    fun calendarClassifierRespectsWeekendsHolidaysVacationsAndNeverGuessesVacationFromEmptyLessons() {
        val mondayStudyEmpty = LocalDate.of(2026, 10, 12) // Monday, 0 lessons configured
        val saturdayWeekend = LocalDate.of(2026, 10, 17)  // Saturday (outside 5-day week)
        val publicHolidayDate = LocalDate.of(2026, 11, 4) // День народного единства
        val vacationDate = LocalDate.of(2026, 10, 28)     // Осенние каникулы
        val workingSaturday = LocalDate.of(2026, 10, 24)  // Date override making Saturday a study day
        val dayOffWednesday = LocalDate.of(2026, 10, 14)  // Date override making Wednesday a day off

        val data = SchoolData(
            lessons = emptyList(), // Intentionally empty! Must NEVER trigger VACATION!
            holidays = listOf(
                HolidayEntity(
                    id = "hol-vac",
                    name = "Осенние каникулы",
                    startDay = LocalDate.of(2026, 10, 26).toEpochDay(),
                    endDay = LocalDate.of(2026, 11, 1).toEpochDay(),
                    kind = HolidayKind.VACATION
                ),
                HolidayEntity(
                    id = "hol-pub",
                    name = "День народного единства",
                    startDay = publicHolidayDate.toEpochDay(),
                    endDay = publicHolidayDate.toEpochDay(),
                    kind = HolidayKind.PUBLIC
                )
            ),
            overrides = listOf(
                ScheduleOverrideEntity(id = "ovr-work-sat", epochDay = workingSaturday.toEpochDay(), dayOff = false),
                ScheduleOverrideEntity(id = "ovr-off-wed", epochDay = dayOffWednesday.toEpochDay(), dayOff = true)
            ),
            config = AppConfig(studyDays = setOf(1, 2, 3, 4, 5))
        )

        // Study day with 0 lessons -> strictly STUDY_DAY (never false VACATION!)
        val studyInfo = data.classifyCalendarDay(mondayStudyEmpty)
        assertEquals(CalendarDayKind.STUDY_DAY, studyInfo.kind)
        val studyCopyToday = homeworkEmptyCopy(studyInfo, today = mondayStudyEmpty)
        assertEquals("На сегодня заданий нет", studyCopyToday.title)
        assertNull(studyCopyToday.subtitle)

        // Weekend -> exact required copy for today & adapted copy for tomorrow
        val weekendInfo = data.classifyCalendarDay(saturdayWeekend)
        assertEquals(CalendarDayKind.WEEKEND, weekendInfo.kind)
        val weekendToday = homeworkEmptyCopy(weekendInfo, today = saturdayWeekend)
        assertEquals("Сегодня выходной", weekendToday.title)
        assertEquals("Заданий на сегодня нет. Заходите позже.", weekendToday.subtitle)
        val weekendTomorrow = homeworkEmptyCopy(weekendInfo, today = saturdayWeekend.minusDays(1))
        assertEquals("Завтра выходной", weekendTomorrow.title)
        assertEquals("Заданий на завтра нет. Заходите позже.", weekendTomorrow.subtitle)

        // Public holiday -> exact required copy for today & named copy on future dates
        val pubInfo = data.classifyCalendarDay(publicHolidayDate)
        assertEquals(CalendarDayKind.PUBLIC_HOLIDAY, pubInfo.kind)
        val pubToday = homeworkEmptyCopy(pubInfo, today = publicHolidayDate)
        assertEquals("Сегодня выходной", pubToday.title)
        assertEquals("Заданий на сегодня нет. Заходите позже.", pubToday.subtitle)
        val pubFuture = homeworkEmptyCopy(pubInfo, today = mondayStudyEmpty)
        assertEquals("День народного единства", pubFuture.title)

        // Vacation -> exact required copy for today & adapted copy for other dates
        val vacInfo = data.classifyCalendarDay(vacationDate)
        assertEquals(CalendarDayKind.VACATION, vacInfo.kind)
        val vacToday = homeworkEmptyCopy(vacInfo, today = vacationDate)
        assertEquals("Сегодня каникулы", vacToday.title)
        assertEquals("Заданий на сегодня нет. Заходите позже.", vacToday.subtitle)
        val vacTomorrow = homeworkEmptyCopy(vacInfo, today = vacationDate.minusDays(1))
        assertEquals("Завтра каникулы", vacTomorrow.title)

        // Schedule overrides
        assertEquals(CalendarDayKind.STUDY_DAY, data.classifyCalendarDay(workingSaturday).kind)
        assertEquals(CalendarDayKind.WEEKEND, data.classifyCalendarDay(dayOffWednesday).kind)
    }

    @Test
    fun homeworkAssignedOnWeekendOrVacationIsStrictlyIndexedByDueDateAndNeverHidden() {
        val raw = """
            {
              "homeworks": [
                {
                  "homework_entry_student_id": "hw-due-sat",
                  "subject_id": 10,
                  "subject_name": "Алгебра",
                  "description": "Повторить формулы",
                  "date": "2026-10-12",
                  "date_prepared_for": "2026-10-17",
                  "is_done": false
                }
              ]
            }
        """.trimIndent()
        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        assertEquals("Due date must use date_prepared_for, not publication date", "2026-10-17", bundle.homework.single().dueDateIso)

        val acc = DiaryAccountEntity(id = "acc-hw", ownerKey = "local", providerId = "mesh", externalStudentId = "1", displayName = "Test")
        val merged = DiaryBundleMerger.merge(
            account = acc,
            bundle = bundle,
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val validated = merged.nextData.validate()
        val saturdayEpoch = LocalDate.of(2026, 10, 17).toEpochDay()
        assertEquals(CalendarDayKind.WEEKEND, validated.classifyCalendarDay(LocalDate.of(2026, 10, 17)).kind)
        assertEquals(1, validated.homework.count { !it.archived && it.dueDay == saturdayEpoch })
    }

    // ==================== 3. AUTO-IMPORT OF FULL TEACHER ФИО, ROOMS, MULTI-TEACHER & SUBSTITUTIONS ====================

    @Test
    fun meshImportExtractsFullTeacherFioRoomsMultipleTeachersPerSubjectAndDateSubstitutions() {
        val raw = """
            {
              "events": [
                {
                  "id": "ev-mon-1",
                  "subject_id": 20,
                  "subject_name": "Английский язык",
                  "start_at": "2026-10-05T08:30:00+03:00",
                  "finish_at": "2026-10-05T09:15:00+03:00",
                  "room_number": "218",
                  "teacher": {"last_name": "Соколова", "first_name": "Мария", "middle_name": "Ивановна"}
                },
                {
                  "id": "ev-mon-2",
                  "subject_id": 20,
                  "subject_name": "Английский язык",
                  "start_at": "2026-10-05T09:25:00+03:00",
                  "finish_at": "2026-10-05T10:10:00+03:00",
                  "room_number": "305",
                  "teacher": {"last_name": "Белов", "first_name": "Андрей", "middle_name": "Петрович"}
                },
                {
                  "id": "ev-mon-3",
                  "subject_id": 21,
                  "subject_name": "Физкультура",
                  "start_at": "2026-10-05T10:30:00+03:00",
                  "finish_at": "2026-10-05T11:15:00+03:00"
                },
                {
                  "id": "ev-next-mon-1",
                  "subject_id": 20,
                  "subject_name": "Английский язык",
                  "start_at": "2026-10-12T08:30:00+03:00",
                  "finish_at": "2026-10-12T09:15:00+03:00",
                  "room_number": "412",
                  "replaced": true,
                  "replacement": {
                    "teacher": {"last_name": "Орлова", "first_name": "Елена", "middle_name": "Сергеевна"},
                    "room_number": "412"
                  }
                }
              ]
            }
        """.trimIndent()

        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        assertEquals(4, bundle.lessons.size)

        val acc = DiaryAccountEntity(id = "acc-sch", ownerKey = "local", providerId = "mesh", externalStudentId = "1", displayName = "Test")
        val merged = DiaryBundleMerger.merge(
            account = acc,
            bundle = bundle,
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val data = merged.nextData.validate()

        // Regular Monday template (from clean date 2026-10-05) preserves two DIFFERENT teachers and rooms for the same subject
        val regularMonday = data.day(LocalDate.of(2026, 10, 5))
        assertEquals(3, regularMonday.size)
        assertEquals("Соколова Мария Ивановна", regularMonday[0].lesson.teacher)
        assertEquals("218", regularMonday[0].lesson.room)
        assertEquals("Белов Андрей Петрович", regularMonday[1].lesson.teacher)
        assertEquals("305", regularMonday[1].lesson.room)
        // Missing teacher/room on Физкультура must NOT be fabricated
        assertEquals("", regularMonday[2].lesson.teacher)
        assertEquals("", regularMonday[2].lesson.room)

        // Substitution Monday (2026-10-12) automatically gets a date-specific ScheduleOverrideEntity
        val subMonday = data.day(LocalDate.of(2026, 10, 12))
        assertEquals(1, subMonday.size)
        assertTrue(subMonday[0].lesson.replaced)
        assertEquals("Орлова Елена Сергеевна", subMonday[0].lesson.teacher)
        assertEquals("412", subMonday[0].lesson.room)
        assertTrue(subMonday[0].lesson.replacementNote.isNotBlank())
    }

    // ==================== 4. GRADES OVERHAUL: TRIMESTERS, QUARTERS & STRICT PERIOD ISOLATION ====================

    @Test
    fun trimesterSystemStrictlyIsolatesPeriodGradesWeightedAverageAndFinals() {
        val raw = """
            {
              "periods_schedules": [
                {
                  "name": "Учебный график (триместры)",
                  "periods": [
                    {"id": "tr-1", "name": "1 триместр", "begin_date": "2026-09-01", "end_date": "2026-11-30", "type": "trimester"},
                    {"id": "tr-2", "name": "2 триместр", "begin_date": "2026-12-01", "end_date": "2027-02-28", "type": "trimester"},
                    {"id": "tr-3", "name": "3 триместр", "begin_date": "2027-03-01", "end_date": "2027-05-31", "type": "trimester"}
                  ],
                  "holidays": [
                    {"id": "h-autumn", "name": "Осенние каникулы", "begin_date": "2026-10-05", "end_date": "2026-10-11"}
                  ]
                }
              ],
              "marks": [
                {"id": "m-t1-1", "subject_id": 100, "subject_name": "Физика", "value": "3", "weight": 2, "date": "2026-10-15", "control_form_name": "Контрольная работа"},
                {"id": "m-t1-2", "subject_id": 100, "subject_name": "Физика", "value": "3", "weight": 1, "date": "2026-11-10", "control_form_name": "Ответ на уроке"},
                {"id": "m-t2-1", "subject_id": 100, "subject_name": "Физика", "value": "5", "weight": 2, "date": "2026-12-10", "control_form_name": "Контрольная работа"},
                {"id": "m-t2-2", "subject_id": 100, "subject_name": "Физика", "value": "4", "weight": 1, "date": "2026-12-16", "control_form_name": "Домашнее задание"}
              ],
              "subject_marks": [
                {
                  "subject_id": 100,
                  "subject_name": "Физика",
                  "periods": [
                    {
                      "id": "tr-1",
                      "title": "1 триместр",
                      "start_iso": "2026-09-01",
                      "end_iso": "2026-11-30",
                      "fixed_value": "3",
                      "value": "3.00",
                      "marks": [
                        {"id": "m-t1-1", "value": "3", "weight": 2, "date": "2026-10-15"},
                        {"id": "m-t1-2", "value": "3", "weight": 1, "date": "2026-11-10"}
                      ]
                    },
                    {
                      "id": "tr-2",
                      "title": "2 триместр",
                      "start_iso": "2026-12-01",
                      "end_iso": "2027-02-28",
                      "value": "4.67",
                      "marks": [
                        {"id": "m-t2-1", "value": "5", "weight": 2, "date": "2026-12-10"},
                        {"id": "m-t2-2", "value": "4", "weight": 1, "date": "2026-12-16"}
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()
        assertEquals(PeriodGradeKind.TRIMESTER, bundle.academicSystem)
        assertEquals(3, bundle.academicPeriods.size)
        assertEquals(1, bundle.holidays.size)

        val acc = DiaryAccountEntity(id = "acc-tr", ownerKey = "local", providerId = "mesh", externalStudentId = "1", displayName = "Test")
        val merged = DiaryBundleMerger.merge(
            account = acc,
            bundle = bundle,
            current = SchoolData(),
            initialLinks = emptyList(),
            existingAttendanceRows = emptyList(),
            existingFinalRows = emptyList(),
            existingMaterialRows = emptyList()
        )
        val data = merged.nextData.validate()
        val today = LocalDate.of(2026, 12, 20) // Inside 2nd trimester
        val physics = data.subjects.single { it.name == "Физика" }

        assertEquals(PeriodKind.TRIMESTER, data.detectedAcademicSystem(today))
        val ordered = data.orderedAcademicPeriods(today)
        assertEquals(3, ordered.size)
        assertEquals(listOf("1 триместр", "2 триместр", "3 триместр"), ordered.mapIndexed { i, p -> p.switcherLabel(i) })

        // Current period defaults strictly to 2nd trimester
        val current = data.currentAcademicPeriod(today)
        assertNotNull(current)
        assertEquals("2 триместр", current?.name)

        // Weighted average of 2nd trimester = (5*2 + 4*1) / 3 = 4.6667 — Trimester 1 grades (3, 3) MUST NOT leak!
        val t2Grades = data.gradesForPeriod(ordered[1], physics.id)
        assertEquals(2, t2Grades.size)
        val t2Avg = average(t2Grades, weighted = true)
        assertNotNull(t2Avg)
        assertEquals(4.6667, t2Avg!!, 0.001)

        // Switching to 1st trimester shows ONLY Trimester 1 grades (3.00) and final grade 3
        val t1Grades = data.gradesForPeriod(ordered[0], physics.id)
        assertEquals(2, t1Grades.size)
        assertEquals(3.0, average(t1Grades, weighted = true)!!, 0.001)
        val t1Final = findFinalGradeForPeriod(merged.periodFinalGrades, physics.id, ordered[0], 0)
        assertNotNull(t1Final)
        assertEquals(3, t1Final?.gradeValue)

        // Switching to 3rd trimester shows 0 grades
        assertTrue(data.gradesForPeriod(ordered[2], physics.id).isEmpty())

        // Imported autumn vacation is classified as VACATION
        assertEquals(CalendarDayKind.VACATION, data.classifyCalendarDay(LocalDate.of(2026, 10, 7)).kind)
    }

    @Test
    fun quarterSystemProducesFourOrderedQuarterSwitcherLabels() {
        val y = AcademicYearEntity(
            id = "yr-q",
            startDay = LocalDate.of(2026, 9, 1).toEpochDay(),
            endDay = LocalDate.of(2027, 5, 31).toEpochDay()
        )
        val periods = listOf(
            AcademicPeriodEntity("q1", y.id, PeriodKind.QUARTER, "1 четверть", LocalDate.of(2026, 9, 1).toEpochDay(), LocalDate.of(2026, 10, 25).toEpochDay(), orderIndex = 1),
            AcademicPeriodEntity("q2", y.id, PeriodKind.QUARTER, "2 четверть", LocalDate.of(2026, 11, 2).toEpochDay(), LocalDate.of(2026, 12, 28).toEpochDay(), orderIndex = 2),
            AcademicPeriodEntity("q3", y.id, PeriodKind.QUARTER, "3 четверть", LocalDate.of(2027, 1, 11).toEpochDay(), LocalDate.of(2027, 3, 21).toEpochDay(), orderIndex = 3),
            AcademicPeriodEntity("q4", y.id, PeriodKind.QUARTER, "4 четверть", LocalDate.of(2027, 3, 29).toEpochDay(), LocalDate.of(2027, 5, 31).toEpochDay(), orderIndex = 4)
        )
        val data = SchoolData(years = listOf(y), periods = periods, config = AppConfig(academicSystem = PeriodKind.QUARTER)).validate()
        val today = LocalDate.of(2026, 12, 20)
        val ordered = data.orderedAcademicPeriods(today)
        assertEquals(listOf("1 четверть", "2 четверть", "3 четверть", "4 четверть"), ordered.mapIndexed { i, p -> p.switcherLabel(i) })
        assertEquals("q2", data.currentAcademicPeriod(today)?.id)
    }

    // ==================== 5. SYNC OPTIMIZATION: CACHING, ETAG/304 & 401 MUTEX DEDUPLICATION ====================

    @Test
    fun meshSyncEliminatesDuplicateRequestsUsesTtlAndEtag304AndSerializes401Refresh() = runBlocking {
        val totalRequests = AtomicInteger(0)
        val notModified304Count = AtomicInteger(0)
        val requestedPaths = Collections.synchronizedList(mutableListOf<String>())
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)

        val thread = Thread {
            while (running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val input = sock.getInputStream().buffered()
                        var marker = 0
                        val hdrBuf = StringBuilder()
                        while (marker != 0x0D0A0D0A) {
                            val b = input.read()
                            if (b < 0) return@use
                            marker = (marker shl 8) or b
                            hdrBuf.append(b.toChar())
                        }
                        val lines = hdrBuf.toString().split("\r\n")
                        val rawTarget = lines.first().split(" ")[1]
                        val ifNoneMatch = lines.firstOrNull { it.startsWith("If-None-Match:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()
                        val path = rawTarget.substringBefore('?')
                        totalRequests.incrementAndGet()
                        requestedPaths += path

                        val etag = "\"etag-${path.hashCode()}\""
                        if (ifNoneMatch == etag) {
                            notModified304Count.incrementAndGet()
                            val hdr304 = "HTTP/1.1 304 Not Modified\r\nETag: $etag\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().apply {
                                write(hdr304.toByteArray(Charsets.UTF_8))
                                flush()
                            }
                            return@use
                        }

                        val (code, body) = when (path) {
                            "/api/family/mobile/v1/profile" ->
                                200 to """{"profile":{"id":500},"children":[{"id":600,"contract_id":777,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"Иван","last_name":"Смирнов","class_name":"10А"}]}"""
                            "/api/family/mobile/v1/periods_schedules" ->
                                200 to """{"payload":[{"name":"Триместры","periods":[{"id":"p1","name":"1 триместр","begin_date":"2026-09-01","end_date":"2026-11-30","type":"trimester"}]}]}"""
                            "/api/eventcalendar/v1/api/events" ->
                                200 to """{"response":[{"id":"e1","subject_id":7,"subject_name":"Алгебра","start_at":"2026-12-14T08:30:00+03:00","finish_at":"2026-12-14T09:15:00+03:00","room_number":"204","teacher":{"last_name":"Иванова","first_name":"Ольга","middle_name":"Петровна"}}]}"""
                            "/api/family/mobile/v1/marks" ->
                                200 to """{"payload":[{"id":"m1","subject_id":7,"subject_name":"Алгебра","value":"5","weight":2,"date":"2026-10-10"}]}"""
                            "/api/family/mobile/v1/subject_marks/short" ->
                                200 to """{"payload":[{"subject_id":7,"subject_name":"Алгебра","count":1,"periods":[{"id":"p1","title":"1 триместр","marks":[{"id":"m1","value":"5","date":"2026-10-10"}]}]}]}"""
                            "/api/family/mobile/v1/homeworks/short" ->
                                200 to """{"payload":[{"homework_entry_student_id":"hw1","subject_id":7,"subject_name":"Алгебра","description":"№12","date_prepared_for":"2026-12-15"}]}"""
                            "/api/family/mobile/v1/visits" ->
                                200 to """{"payload":[]}"""
                            else -> 404 to "{}"
                        }
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nETag: $etag\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(hdr.toByteArray(Charsets.UTF_8))
                            write(bytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val expSec = (System.currentTimeMillis() / 1000L) + 3600L
            val enc = Base64.getUrlEncoder().withoutPadding()
            val jwt = enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
                enc.encodeToString("""{"exp":$expSec,"sub":"bench-sync-0123456789","rls":"1:{student}"}""".toByteArray()) +
                ".sig123456789"
            val tokenStore = object : DiaryTokenStorage {
                private val map = mutableMapOf<String, DiaryOAuthTokens>()
                override fun saveTokens(accountId: String, tokens: DiaryOAuthTokens) { map[accountId] = tokens }
                override fun loadTokens(accountId: String): DiaryOAuthTokens? = map[accountId]
                override fun removeTokens(accountId: String) { map.remove(accountId) }
                override fun savePendingHandshake(handshake: PendingOAuthHandshake) = Unit
                override fun consumePendingHandshake(state: String): PendingOAuthHandshake? = null
                override fun clearAll() { map.clear() }
            }
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                clientIdOverride = "cid"
                authBaseUrl = baseUrl
                schoolApiBaseUrl = baseUrl
            }
            val provider = MeshProvider(auth, tokenStore, OkHttpClient()).apply {
                apiBaseOverride = "$baseUrl/api"
                secondaryBaseOverride = baseUrl
            }
            val acc = DiaryAccountEntity(id = "acc-bench", ownerKey = "local", providerId = "mesh", externalStudentId = "600", displayName = "Bench")
            tokenStore.saveTokens(
                acc.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = jwt,
                    expiresAtEpochMs = expSec * 1000L,
                    externalUserId = "600",
                    profileId = "500",
                    roleId = "1"
                )
            )
            val range = DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20))

            // Sync #1 (cold): no redundant /family/web/v1/homeworks call & no redundant /family/mobile/v1/schedule call since teacher present!
            val t0 = System.nanoTime()
            val r1 = provider.fetchBundle(acc, range)
            val coldMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Sync #1 must succeed: $r1", r1 is DiaryFetchResult.Success)
            val coldRequests = provider.lastSyncNetworkRequestCount
            assertFalse("Must NOT unconditionally call duplicate /family/web/v1/homeworks", requestedPaths.contains("/api/family/web/v1/homeworks"))
            assertFalse("Must NOT fetch /family/mobile/v1/schedule when events already have teacher", requestedPaths.contains("/api/family/mobile/v1/schedule"))
            assertEquals("Cold sync should make exactly 7 calls (profile+periods+events+marks+subject_marks+hw+visits)", 7, coldRequests)

            // Sync #2 (warm): profile, periods_schedules, visits hit TTL cache (0 HTTP requests); dynamic endpoints hit HTTP 304!
            val t1 = System.nanoTime()
            val r2 = provider.fetchBundle(acc, range)
            val warmMs = (System.nanoTime() - t1) / 1_000_000L
            assertTrue("Sync #2 must succeed: $r2", r2 is DiaryFetchResult.Success)
            val warmRequests = provider.lastSyncNetworkRequestCount
            assertTrue("Warm sync must reduce network requests via TTL cache (cold=$coldRequests, warm=$warmRequests)", warmRequests < coldRequests)
            assertEquals("Warm sync should make only 4 conditional requests (events+marks+subject_marks+hw)", 4, warmRequests)
            assertEquals("All 4 conditional warm requests must return 304 Not Modified", 4, notModified304Count.get())
            println("BENCH_SYNC_214: cold_requests=$coldRequests cold_ms=$coldMs warm_requests=$warmRequests warm_ms=$warmMs not_modified_304=${notModified304Count.get()}")
        } finally {
            running.set(false)
            runCatching { server.close() }
            thread.join(1000)
        }
    }

    // ==================== 6. BACKWARD COMPATIBILITY & ROOM SCHEMA V11 ====================

    @Test
    fun legacy213BackupDecodesCleanlyWithSafeDefaultsForNew214Fields() {
        val legacyBackupJson = """
            {
              "version": 5,
              "data": {
                "subjects": [{"id": "s1", "name": "Математика", "color": 0, "icon": "math"}],
                "overrides": [],
                "lessons": [{"id": "l1", "subjectId": "s1", "weekday": 1, "position": 1, "room": "204", "teacher": "Иванова", "notes": "", "startMinute": 510, "endMinute": 555}],
                "gradeTypes": [
                  {"id": "answer", "name": "answer", "standard": true},
                  {"id": "homework", "name": "homework", "standard": true},
                  {"id": "independent", "name": "independent", "standard": true},
                  {"id": "exam", "name": "exam", "standard": true},
                  {"id": "practical", "name": "practical", "standard": true},
                  {"id": "laboratory", "name": "laboratory", "standard": true},
                  {"id": "test", "name": "test", "standard": true},
                  {"id": "project", "name": "project", "standard": true},
                  {"id": "other", "name": "other", "standard": true}
                ],
                "grades": [{"id": "g1", "subjectId": "s1", "value": 5, "weight": 1.0, "typeId": "answer", "epochDay": 20700, "comment": "", "createdAt": 1000, "updatedAt": 1000}],
                "years": [{"id": "y1", "startDay": 20697, "endDay": 20969}],
                "periods": [{"id": "p1", "yearId": "y1", "kind": "QUARTER", "name": "1 четверть", "startDay": 20697, "endDay": 20755}],
                "holidays": [],
                "homework": [{"id": "h1", "subjectId": "s1", "text": "§1", "dueDay": 20705, "priority": "NORMAL", "notes": "", "done": false}],
                "config": {}
              }
            }
        """.trimIndent()
        val restored = BackupFormat.decode(legacyBackupJson)
        assertEquals(1, restored.lessons.size)
        assertFalse(restored.lessons.single().replaced)
        assertEquals("", restored.lessons.single().replacementNote)
        assertNull(restored.grades.single().periodId)
        assertEquals("", restored.periods.single().externalId)
        assertFalse(restored.periods.single().isCurrent)
        assertEquals(0, restored.periods.single().orderIndex)
        assertNull(restored.config.academicSystem)
    }

    @Test
    fun roomSchemaV11ExportExistsWithAllAdditiveMigrationColumns() {
        val schema11 = File("schemas/app.schoolflow.data.SchoolDatabase/11.json")
        assertTrue("Room schema 11.json must exist at ${schema11.absolutePath}", schema11.isFile)
        val text = schema11.readText()
        assertTrue(text.contains("\"replaced\""))
        assertTrue(text.contains("\"replacementNote\""))
        assertTrue(text.contains("\"periodId\""))
        assertTrue(text.contains("\"externalId\""))
        assertTrue(text.contains("\"isCurrent\""))
        assertTrue(text.contains("\"orderIndex\""))
    }
}
