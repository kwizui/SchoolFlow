package app.schoolflow

import app.schoolflow.data.DiaryAccountEntity
import app.schoolflow.diary.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class DiaryIntegrationV18Test {

    @Test
    fun pkceGeneratorProducesRfc7636CompliantS256Challenge() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val challenge = PkceGenerator.computeS256Challenge(verifier)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", challenge)

        val generated1 = PkceGenerator.generateVerifier(64)
        val generated2 = PkceGenerator.generateVerifier(64)
        assertEquals(64, generated1.length)
        assertNotEquals(generated1, generated2)
        assertNotEquals(PkceGenerator.generateState(), PkceGenerator.generateState())
    }

    @Test
    fun meshDynamicRegistrationIsReadyByDefaultAndDisabledModeRequiresClientId() {
        val http = OkHttpClient()
        val meshDefault = MeshOAuthAuthenticator(http)
        assertEquals(DiaryAuthCapability.AUTHORIZED_READY, meshDefault.availability())

        val meshDisabled = MeshOAuthAuthenticator(http).apply {
            dynamicRegistrationEnabled = false
            clientIdOverride = ""
        }
        val mySchoolAuth = MySchoolOAuthAuthenticator(http).apply { clientIdOverride = "" }

        assertEquals(DiaryAuthCapability.REQUIRES_OFFICIAL_CLIENT_REGISTRATION, meshDisabled.availability())
        assertEquals(DiaryAuthCapability.REQUIRES_OFFICIAL_CLIENT_REGISTRATION, mySchoolAuth.availability())

        val meshPrep = meshDisabled.prepareOfficialAuthorization()
        val mySchoolPrep = mySchoolAuth.prepareOfficialAuthorization()
        assertTrue(meshPrep is DiaryAuthPreparation.NotConfigured)
        assertTrue(mySchoolPrep is DiaryAuthPreparation.NotConfigured)
        assertTrue(meshDisabled.availabilityExplanation().contains("schoolflow://oauth/mesh"))
        assertTrue(mySchoolAuth.availabilityExplanation().contains("schoolflow://oauth/myschool"))
    }

    @Test
    fun octoDiaryCompatibleParserParsesFullMesJsonIncludingBreaksWeightsCdzAttendanceAndFinals() {
        val sampleJson = """
        {
          "profile": {
            "children": [{
              "id": 98765,
              "first_name": "Алексей",
              "last_name": "Волков",
              "class_name": "10Б",
              "school": { "short_name": "Школа № 1514" }
            }]
          },
          "events": [
            {
              "id": 1001,
              "subject_id": 10,
              "subject_name": "Алгебра",
              "start_at": "2026-12-14T08:30:00+03:00",
              "finish_at": "2026-12-14T09:15:00+03:00",
              "room_number": "204",
              "lesson_theme": "Логарифмы",
              "cancelled": false,
              "is_missed_lesson": false
            },
            {
              "id": 1002,
              "subject_id": 20,
              "subject_name": "Физика",
              "start_at": "2026-12-14T09:35:00+03:00",
              "finish_at": "2026-12-14T10:20:00+03:00",
              "room_number": "301",
              "lesson_theme": "Электродинамика",
              "cancelled": false,
              "is_missed_lesson": true
            }
          ],
          "marks": [
            {
              "id": 5001,
              "subject_id": 10,
              "subject_name": "Алгебра",
              "value": "5",
              "weight": 2,
              "date": "2026-12-14",
              "control_form_name": "Контрольная работа",
              "comment": "Отличное решение"
            }
          ],
          "subject_marks": [
            {
              "subject_id": 10,
              "subject_name": "Алгебра",
              "average": "4.80",
              "average_by_all": "4.75",
              "year_mark": "5",
              "periods": [
                {
                  "title": "1 четверть",
                  "value": "4.80",
                  "fixed_value": "5",
                  "start_iso": "2026-09-01",
                  "end_iso": "2026-10-25",
                  "marks": []
                }
              ]
            }
          ],
          "homeworks": [
            {
              "homework_entry_student_id": 7001,
              "subject_id": 10,
              "subject_name": "Алгебра",
              "homework": "Решить номера 12-16",
              "description": "С проверкой ОДЗ",
              "date_prepared_for": "2026-12-15",
              "is_done": false,
              "type": "DIGITAL_TEST",
              "materials": [
                {
                  "uuid": "mat-uuid-1",
                  "title": "ЦДЗ: Логарифмические неравенства",
                  "type": "test_spec_binding",
                  "type_name": "ЦДЗ тест",
                  "selected_mode": "cdz",
                  "action_name": "Назначено",
                  "urls": ["https://uchebnik.mos.ru/test/1"]
                }
              ]
            }
          ],
          "visits": [
            {
              "date": "2026-12-14",
              "visits": [{ "in": "08:18", "out": "14:10" }]
            }
          ]
        }
        """.trimIndent()

        val bundle = OctoDiaryCompatibleParser.parseImportedText(sampleJson, "mesh_export.json").getOrThrow()
        assertEquals("98765", bundle.student.externalStudentId)
        assertEquals("Волков Алексей", bundle.student.displayName)
        assertEquals("10Б", bundle.student.className)
        assertEquals("Школа № 1514", bundle.student.schoolName)

        // Schedule + automatic 20-min break detection between 09:15 (555) and 09:35 (575)!
        assertEquals(2, bundle.lessons.size)
        assertEquals(510, bundle.lessons[0].startMinute)
        assertEquals(555, bundle.lessons[0].endMinute)
        assertEquals(555, bundle.lessons[0].breakStartMinute)
        assertEquals(575, bundle.lessons[0].breakEndMinute)
        assertEquals("204", bundle.lessons[0].room)
        assertNull(bundle.lessons[1].breakStartMinute)

        // Weighted grade
        assertEquals(1, bundle.grades.size)
        assertEquals(5, bundle.grades[0].value)
        assertEquals(2.0, bundle.grades[0].weight, 0.001)
        assertEquals("exam", bundle.grades[0].typeName)

        // Homework + ЦДЗ + Material
        assertEquals(1, bundle.homework.size)
        assertTrue(bundle.homework[0].isDigitalCdz)
        assertEquals(1, bundle.materials.size)
        assertEquals(StudyMaterialType.CDZ, bundle.materials[0].materialType)

        // Attendance (both turnstile visit + missed physics lesson!)
        assertEquals(2, bundle.attendance.size)
        assertTrue(bundle.attendance.any { it.status == AttendanceStatus.PRESENT && it.arrivalTime == "08:18" })
        assertTrue(bundle.attendance.any { it.status == AttendanceStatus.ABSENT && it.subjectName == "Физика" })

        // Quarter & Annual final grades
        assertEquals(2, bundle.periodFinalGrades.size)
        assertTrue(bundle.periodFinalGrades.any { it.periodKind == PeriodGradeKind.QUARTER && it.gradeValue == 5 })
        assertTrue(bundle.periodFinalGrades.any { it.periodKind == PeriodGradeKind.YEAR && it.gradeValue == 5 })
    }

    @Test
    fun fileImportProviderParsesStructuredCsvWithBreaksWeightsCdzAndFinals() {
        val csv = """
            type;subject;col3;col4;col5;col6
            lesson;Алгебра;2026-12-14;08:30;09:15;204;Иванова
            lesson;Физика;2026-12-14;09:30;10:15;301;Петров
            grade;Алгебра;5;2.0;2026-12-14;Контрольная
            homework;Физика;Параграф 18;2026-12-15;cdz
            attendance;2026-12-14;LATE;Опоздание 5 мин
            final;Алгебра;1 четверть;5;4.85
        """.trimIndent()

        val res = FileImportProvider().parseFromText(csv, "export.csv")
        assertTrue("Expected CSV parse success: $res", res is DiaryFetchResult.Success)
        val bundle = (res as DiaryFetchResult.Success).bundle
        assertEquals(2, bundle.lessons.size)
        assertEquals(555, bundle.lessons[0].breakStartMinute)
        assertEquals(570, bundle.lessons[0].breakEndMinute)
        assertEquals(1, bundle.grades.size)
        assertEquals(2.0, bundle.grades[0].weight, 0.001)
        assertTrue(bundle.homework.single().isDigitalCdz)
        assertEquals(AttendanceStatus.LATE, bundle.attendance.single().status)
        assertEquals(5, bundle.periodFinalGrades.single().gradeValue)
    }

    @Test
    fun mockProviderGeneratesCompleteSyntheticDatasetExplicitlyFlaggedAsDemo() = runBlocking {
        val mock = MockProvider()
        assertEquals(DiaryAuthCapability.SYNTHETIC_DEMO_ONLY, mock.descriptor.authCapability)
        val dummyAcc = app.schoolflow.data.DiaryAccountEntity(
            providerId = DiaryProviderId.MOCK.wireId,
            externalStudentId = "mock-student-10a",
            displayName = "Demo"
        )
        val res = mock.fetchBundle(dummyAcc, DiaryDateRange(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
        assertTrue(res is DiaryFetchResult.Success)
        val bundle = (res as DiaryFetchResult.Success).bundle
        assertTrue("MockProvider MUST explicitly mark synthetic bundles", bundle.isSyntheticDemo)
        assertTrue(bundle.subjects.size >= 8)
        assertTrue(bundle.lessons.size >= 20)
        assertTrue(bundle.lessons.any { it.breakStartMinute != null && it.breakEndMinute != null })
        assertTrue(bundle.grades.any { it.weight > 1.0 })
        assertTrue(bundle.homework.any { it.isDigitalCdz })
        assertTrue(bundle.materials.any { it.materialType == StudyMaterialType.CDZ })
        assertTrue(bundle.attendance.isNotEmpty())
        assertTrue(bundle.periodFinalGrades.any { it.periodKind == PeriodGradeKind.QUARTER })
        assertTrue(bundle.periodFinalGrades.any { it.periodKind == PeriodGradeKind.YEAR })
    }

    @Test
    fun buildMosOAuthUrlStringUsesUnencodedPlusScopesAndPkceS256() {
        val url = MeshOAuthAuthenticator.buildMosOAuthUrlString(
            authEndpoint = "https://login.mos.ru/sps/oauth/ae",
            clientId = "schoolflow-registered-id",
            redirectUri = "schoolflow://oauth/mesh",
            state = "state-182",
            codeChallenge = "challenge-s256"
        )
        assertTrue(url.startsWith("https://login.mos.ru/sps/oauth/ae?"))
        assertTrue(url.contains("scope=openid+profile+snils+birthday+contacts"))
        assertFalse("Scopes MUST NOT encode spaces as %20", url.contains("%20"))
        assertFalse("Scopes MUST NOT encode plus as %2B", url.contains("%2B"))
        assertTrue(url.contains("access_type=offline"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("prompt=login"))
        assertTrue(url.contains("code_challenge=challenge-s256"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("redirect_uri=schoolflow%3A%2F%2Foauth%2Fmesh"))
        assertFalse("NEVER uses hijacked third-party scheme", url.contains("dnevnik-mes"))
    }

    @Test
    fun aupdErrorMapperHandlesDocumentedCodesAndHttp499() {
        val e1105 = MeshOAuthAuthenticator.mapAupdErrorMessage(499, """{"error":"E1105"}""")
        assertTrue(e1105.contains("СНИЛС"))
        assertFalse(e1105.contains("E1105"))

        val e1112 = MeshOAuthAuthenticator.mapAupdErrorMessage(499, """{"error":"E1112"}""")
        assertTrue(e1112.contains("не найдена"))
        assertFalse(e1112.contains("E1112"))

        val e1110 = MeshOAuthAuthenticator.mapAupdErrorMessage(499, """{"error":"E1110"}""")
        assertTrue(e1110.contains("ограничен"))
        assertFalse(e1110.contains("E1110"))

        val unknown = MeshOAuthAuthenticator.mapAupdErrorMessage(499, """{"error":"E1107"}""")
        assertTrue(unknown.contains("МЭШ отклонил вход"))
        assertFalse(unknown.contains("E1107") || unknown.contains("499") || unknown.contains("HTTP"))
    }

    @Test
    fun diaryTokenUtilsParsesJwtClaimsAndExpiryAccurately() {
        fun makeJwt(payloadJson: String): String {
            val enc = java.util.Base64.getUrlEncoder().withoutPadding()
            val hdr = enc.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray(Charsets.UTF_8))
            val body = enc.encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
            return "$hdr.$body.sig-placeholder-123456"
        }

        val futureSec = (System.currentTimeMillis() / 1000L) + 3600L
        val pastSec = (System.currentTimeMillis() / 1000L) - 120L
        val freshJwt = makeJwt("""{"exp":$futureSec,"sub":"user-sub-1234567890","person_id":"11112222-3333-4444-5555-666677778888","rls":"1:{student},2:{parent}"}""")
        val expiredJwt = makeJwt("""{"exp":$pastSec,"sub":"user-sub-expired"}""")

        assertFalse(DiaryTokenUtils.isJwtExpired(freshJwt))
        assertTrue(DiaryTokenUtils.isTokenValidAndNotExpired(freshJwt))
        assertEquals(listOf("1", "2"), DiaryTokenUtils.extractRoleIds(freshJwt))
        assertEquals("user-sub-1234567890", DiaryTokenUtils.extractSub(freshJwt))
        assertEquals("11112222-3333-4444-5555-666677778888", DiaryTokenUtils.extractPersonGuid(freshJwt))

        assertTrue(DiaryTokenUtils.isJwtExpired(expiredJwt))
        assertFalse(DiaryTokenUtils.isTokenValidAndNotExpired(expiredJwt))

        val expiredTokens = DiaryOAuthTokens(DiaryProviderId.MESH, accessToken = expiredJwt, expiresAtEpochMs = System.currentTimeMillis() + 999999L)
        assertTrue("JWT exp MUST trigger expiry even if local expiresAt is stale", expiredTokens.isExpired())
    }

    @Test
    fun meshOAuthExchangesViaSudirAuthAndSupportsTwoTierRefreshWithFallback() = runBlocking {
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        fun jwtWithExp(deltaSec: Long, tag: String): String {
            val exp = (System.currentTimeMillis() / 1000L) + deltaSec
            val h = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
            val p = enc.encodeToString("""{"exp":$exp,"sub":"$tag-0123456789abcdef","rls":"1:{student}"}""".toByteArray())
            return "$h.$p.signature12345678"
        }

        val tier1Allow = java.util.concurrent.atomic.AtomicBoolean(true)
        val tier2Allow = java.util.concurrent.atomic.AtomicBoolean(true)
        val sawSudirPayload = java.util.concurrent.atomic.AtomicBoolean(false)
        val sawBasicAuth = java.util.concurrent.atomic.AtomicBoolean(false)
        val sawAclActivation = java.util.concurrent.atomic.AtomicBoolean(false)

        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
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
                        val lines = hdrBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                        val first = lines.first().split(" ")
                        val path = first[1]
                        val headers = mutableMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(len)
                        if (len > 0) java.io.DataInputStream(input).readFully(bodyBytes)
                        val bodyStr = String(bodyBytes, Charsets.UTF_8)

                        val (code, respBody) = when {
                            path == "/sps/oauth/te" && bodyStr.contains("grant_type=authorization_code") -> {
                                if (headers["authorization"]?.startsWith("Basic ") == true) sawBasicAuth.set(true)
                                200 to """{"access_token":"mos-access-1","refresh_token":"mos-refresh-1","expires_in":3600}"""
                            }
                            path == "/sps/oauth/te" && bodyStr.contains("grant_type=refresh_token") -> {
                                if (!tier2Allow.get()) 400 to """{"error":"invalid_grant"}"""
                                else 200 to """{"access_token":"mos-access-2","refresh_token":"mos-refresh-2","expires_in":3600}"""
                            }
                            path == "/v3/auth/sudir/auth" -> {
                                if (bodyStr.contains("user_authentication_for_mobile_request") && bodyStr.contains("mos_access_token")) {
                                    sawSudirPayload.set(true)
                                }
                                val jwt = jwtWithExp(3600, if (bodyStr.contains("mos-access-2")) "mesh-tier2" else "mesh-initial")
                                200 to """{"user_authentication_for_mobile_response":{"mesh_access_token":"$jwt","mesh_refresh_token":"mesh-ref-1","profile_id":"4242"}}"""
                            }
                            path == "/v3/token/refresh" -> {
                                if (!tier1Allow.get()) 401 to """{"error":"expired"}"""
                                else {
                                    val jwt = jwtWithExp(3600, "mesh-tier1")
                                    200 to """{"mesh_access_token":"$jwt","mesh_refresh_token":"mesh-ref-2"}"""
                                }
                            }
                            path == "/api/ej/acl/v1/mod-acl/users/profile_info" -> {
                                if (headers["partner-source-id"] == "MOBILE") sawAclActivation.set(true)
                                200 to """[{"id":4242,"type":"StudentProfile"}]"""
                            }
                            path == "/api/family/mobile/v1/profile" -> {
                                200 to """{"profile":{"id":4242},"children":[{"id":77701,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"Иван","last_name":"Петров","class_name":"10А","school":{"short_name":"Лицей № 1580"}}]}"""
                            }
                            else -> 404 to "{}"
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(hdr.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                clientIdOverride = "schoolflow-registered-client"
                clientSecretOverride = "schoolflow-confidential-secret"
                redirectUriOverride = "schoolflow://oauth/mesh"
                authBaseUrl = baseUrl
                schoolApiBaseUrl = baseUrl
            }
            val hs = PendingOAuthHandshake(DiaryProviderId.MESH, "st-1", "ver-1", "schoolflow://oauth/mesh")

            // 1. Exchange authorization code -> mos.ru Basic Auth -> school.mos.ru/v3/auth/sudir/auth
            val exchanged = auth.exchangeAuthorizationCode("auth-code-123", hs)
            assertTrue("Expected exchange success: $exchanged", exchanged is DiaryAuthExchangeResult.Success)
            val initialTokens = (exchanged as DiaryAuthExchangeResult.Success).tokens
            assertTrue("Expected HTTP Basic auth when secret is configured", sawBasicAuth.get())
            assertTrue("Expected official user_authentication_for_mobile_request payload", sawSudirPayload.get())
            assertEquals("mesh-ref-1", initialTokens.meshRefreshToken)
            assertEquals("mos-refresh-1", initialTokens.mosRefreshToken)
            assertEquals("4242", initialTokens.profileId)

            // 2. Profile activation via mod-acl/users/profile_info + family/mobile/v1/profile
            val profile = auth.fetchVerifiedProfile(initialTokens)
            assertNotNull(profile)
            assertTrue("Expected Partner-Source-Id: MOBILE activation call", sawAclActivation.get())
            assertEquals("77701", profile!!.externalStudentId)
            assertEquals("Петров Иван", profile.displayName)
            assertEquals("10А", profile.className)

            // 3. Tier 1 refresh (school.mos.ru/v3/token/refresh)
            val tier1 = auth.refreshAccessToken(initialTokens)
            assertTrue("Expected Tier 1 refresh success: $tier1", tier1 is DiaryAuthExchangeResult.Success)
            val tier1Tokens = (tier1 as DiaryAuthExchangeResult.Success).tokens
            assertEquals("mesh-ref-2", tier1Tokens.meshRefreshToken)
            assertTrue(DiaryTokenUtils.extractSub(tier1Tokens.accessToken)?.startsWith("mesh-tier1") == true)

            // 4. Tier 2 fallback refresh (v3/token/refresh fails 401 -> mos.ru oauth/te -> sudir/auth!)
            tier1Allow.set(false)
            val tier2 = auth.refreshAccessToken(tier1Tokens)
            assertTrue("Expected Tier 2 mos.ru fallback refresh success: $tier2", tier2 is DiaryAuthExchangeResult.Success)
            val tier2Tokens = (tier2 as DiaryAuthExchangeResult.Success).tokens
            assertEquals("mos-refresh-2", tier2Tokens.mosRefreshToken)
            assertTrue(DiaryTokenUtils.extractSub(tier2Tokens.accessToken)?.startsWith("mesh-tier2") == true)

            // 5. Both tiers revoked -> clean Unauthorized (SessionExpired)
            tier2Allow.set(false)
            val revoked = auth.refreshAccessToken(tier2Tokens)
            assertTrue(revoked is DiaryAuthExchangeResult.Failure)
            assertTrue((revoked as DiaryAuthExchangeResult.Failure).error is DiaryProviderError.Unauthorized)
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
    }

    @Test
    fun diaryNetworkErrorsClassifiesVpnEpermCleanly() {
        val eperm = java.io.IOException("sendto failed: EPERM (Operation not permitted)")
        val mapped = DiaryNetworkErrors.toNetworkUnavailable(eperm, "fallback")
        assertFalse(mapped.message.contains("EPERM"))
        assertTrue(mapped.message.contains("VPN"))

        val plain = java.io.IOException("Unable to resolve host")
        assertEquals("fallback", DiaryNetworkErrors.toNetworkUnavailable(plain, "fallback").message)
    }

    @Test
    fun meshDynamicRegistrationRegistersReRegistersOnInvalidClientAndSupportsCollegeScopes() = runBlocking {
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        fun jwtWithExp(deltaSec: Long): String {
            val exp = (System.currentTimeMillis() / 1000L) + deltaSec
            val h = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
            val p = enc.encodeToString("""{"exp":$exp,"sub":"dyn-user-0123456789","rls":"1:{student}"}""".toByteArray())
            return "$h.$p.sig1234567890"
        }

        val registerCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val sawDnevnikMes = java.util.concurrent.atomic.AtomicBoolean(false)
        val sawDiaryPo = java.util.concurrent.atomic.AtomicBoolean(false)
        val tokenCalls = java.util.concurrent.atomic.AtomicInteger(0)

        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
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
                        val lines = hdrBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                        val first = lines.first().split(" ")
                        val path = first[1]
                        val headers = mutableMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                        val len = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(len)
                        if (len > 0) java.io.DataInputStream(input).readFully(bodyBytes)
                        val bodyStr = String(bodyBytes, Charsets.UTF_8)

                        val (code, respBody) = when {
                            path == "/sps/oauth/register" -> {
                                val n = registerCalls.incrementAndGet()
                                if (bodyStr.contains("\"software_id\":\"dnevnik-mes\"")) sawDnevnikMes.set(true)
                                if (bodyStr.contains("\"software_id\":\"diary-po\"")) sawDiaryPo.set(true)
                                200 to """{"client_id":"dyn-cid-$n","client_secret":"dyn-sec-$n"}"""
                            }
                            path.startsWith("/sps/oauth/ae") -> 200 to "<html>login</html>"
                            path == "/sps/oauth/te" -> {
                                val callNum = tokenCalls.incrementAndGet()
                                if (callNum == 1) 401 to """{"error":"invalid_client"}"""
                                else 200 to """{"access_token":"mos-dyn-tok","refresh_token":"mos-dyn-ref","expires_in":3600}"""
                            }
                            path == "/v3/auth/sudir/auth" -> {
                                val jwt = jwtWithExp(3600)
                                200 to """{"user_authentication_for_mobile_response":{"mesh_access_token":"$jwt","mesh_refresh_token":"mesh-dyn-ref","profile_id":"888"}}"""
                            }
                            else -> 404 to "{}"
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(hdr.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val auth = MeshOAuthAuthenticator(OkHttpClient()).apply {
                clientIdOverride = null
                dynamicRegistrationEnabled = true
                authBaseUrl = baseUrl
                schoolApiBaseUrl = baseUrl
            }

            // School dynamic registration
            val schoolPrep = auth.prepareOfficialAuthorizationAsync(isCollege = false)
            assertTrue(schoolPrep is DiaryAuthPreparation.Ready)
            val schoolReady = schoolPrep as DiaryAuthPreparation.Ready
            assertTrue(sawDnevnikMes.get())
            assertTrue(schoolReady.launchSpec.authorizeUrl.contains("dnevnik-mes%3A%2F%2Foauth2redirect"))
            assertTrue(schoolReady.launchSpec.authorizeUrl.contains("blitz_qr_auth"))

            // First token exchange gets invalid_client -> auto re-registers and succeeds!
            val exchange = auth.exchangeAuthorizationCode("code-123", schoolReady.launchSpec.handshake)
            assertTrue("Expected exchange success after re-register: $exchange", exchange is DiaryAuthExchangeResult.Success)
            assertTrue("Expected re-registration on invalid_client", registerCalls.get() >= 2)
            assertEquals("888", (exchange as DiaryAuthExchangeResult.Success).tokens.profileId)

            // College dynamic registration
            val collegePrep = auth.prepareOfficialAuthorizationAsync(isCollege = true)
            assertTrue(collegePrep is DiaryAuthPreparation.Ready)
            val collegeReady = collegePrep as DiaryAuthPreparation.Ready
            assertTrue(sawDiaryPo.get())
            assertTrue(collegeReady.launchSpec.handshake.isCollege)
            assertEquals("diary-po://oauth2redirect", collegeReady.launchSpec.handshake.redirectUri)
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
    }

    @Test
    fun meshRefreshInvalidationCookieJarSyncAndAntiFraudGuardWork() {
        assertTrue(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(401, ""))
        assertTrue(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(404, """{"msg":"token_expired"}"""))
        assertFalse(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(404, """{"msg":"other_error"}"""))
        assertFalse(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(503, ""))

        val jarHeader = MeshCookieRefresh.parseJar("aupd_token=old; Ltpatoken2=abc123")
        assertEquals("old", jarHeader["aupd_token"])
        assertEquals("abc123", jarHeader["Ltpatoken2"])

        val synced = MeshOAuthAuthenticator.syncAupdCookieIfPresent(MeshCookieRefresh.jarToJson(jarHeader), "Bearer new-jwt-token")
        assertEquals("new-jwt-token", MeshCookieRefresh.parseJar(synced)["aupd_token"])
        assertEquals("abc123", MeshCookieRefresh.parseJar(synced)["Ltpatoken2"])

        val browserExport = """[{"name":"aupd_token","value":"exp1"},{"name":"session-cookie","value":"s1"}]"""
        assertEquals("exp1", MeshCookieRefresh.parseJar(browserExport)["aupd_token"])

        MeshAntiFraudGuard.resetForTests()
        assertTrue(MeshAntiFraudGuard.isSuspiciousOrBlocked(429, ""))
        assertTrue(MeshAntiFraudGuard.isSuspiciousOrBlocked(200, "Please solve SmartCaptcha"))
        assertFalse(MeshAntiFraudGuard.isSuspiciousOrBlocked(200, """{"ok":true}"""))
        MeshAntiFraudGuard.recordCookieRefreshFailure(nowMs = 1_000L, hardBlock = false)
        assertFalse(MeshAntiFraudGuard.canAttemptCookieRefresh(nowMs = 2_000L))
        MeshAntiFraudGuard.recordCookieRefreshSuccess()
        assertTrue(MeshAntiFraudGuard.canAttemptCookieRefresh(nowMs = 2_000L))
    }

    @Test
    fun parserHandlesPointCorrectedMarksEmbeddedEventHomeworkSubjectMarksAndCdzAttachments() {
        val raw = """
            {
              "profile": {
                "profile": {"id": 100},
                "children": [{"id": 200, "first_name": "Анна", "last_name": "Смирнова", "class_name": "9Б"}]
              },
              "events": [
                {
                  "id": "ev-1",
                  "subject_id": 10,
                  "subject_name": "Алгебра",
                  "start_at": "2026-12-07T08:30:00+03:00",
                  "finish_at": "2026-12-07T09:15:00+03:00",
                  "marks": [{"id": "m-pt", "value": "5.", "weight": 2, "control_form_name": "Контрольная работа"}],
                  "homework": {"id": "evhw-1", "description": "Решить №12-15"},
                  "homeworks": [{"homework_entry_id": "evhw-2", "text": "ЦДЗ: повторить квадратные уравнения"}]
                }
              ],
              "marks": [
                {"id": "m-corr", "subject_id": 11, "subject_name": "Физика", "value": "4*", "weight": 1, "date": "2026-12-05"}
              ],
              "subject_marks": [
                {
                  "subject_id": 12,
                  "subject_name": "История",
                  "year_mark": "5",
                  "average_by_all": "4,67",
                  "marks": [{"id": "sm-m1", "value": "5", "date": "2026-12-01"}]
                }
              ],
              "homeworks": [
                {
                  "homework_entry_student_id": "hw-short-1",
                  "subject_id": 10,
                  "subject_name": "Алгебра",
                  "description": "Выполнить тест",
                  "lesson_date_time": "2026-12-10T09:00:00",
                  "materials_amount": {"test_spec_binding": 1},
                  "attachments": [{"file_id": "att-1", "name": "памятка.pdf", "url": "https://school.mos.ru/file/1"}],
                  "is_done": false
                }
              ]
            }
        """.trimIndent()

        val bundle = OctoDiaryCompatibleParser.parseImportedText(raw, providerId = DiaryProviderId.MESH).getOrThrow()

        val gradeValuesById = bundle.grades.associate { it.externalId to it.value }
        assertEquals(5, gradeValuesById["m-pt"])
        assertEquals(4, gradeValuesById["m-corr"])
        assertEquals(5, gradeValuesById["sm-m1"])

        val hwById = bundle.homework.associateBy { it.externalId }
        assertTrue(hwById.containsKey("evhw-1"))
        assertTrue(hwById.getValue("evhw-2").isDigitalCdz)
        val shortHw = hwById.getValue("hw-short-1")
        assertEquals("2026-12-10", shortHw.dueDateIso)
        assertTrue(shortHw.isDigitalCdz)
        assertEquals(1, shortHw.materials.size)
        assertEquals("памятка.pdf", shortHw.materials.first().title)

        val yearHistory = bundle.periodFinalGrades.firstOrNull { it.subjectName == "История" && it.periodKind == PeriodGradeKind.YEAR }
        assertNotNull(yearHistory)
        assertEquals(5, yearHistory!!.gradeValue)
    }

    @Test
    fun meshProviderFetchesShortEndpointsWithAcademicRangeAndFallsBackToWeb() = runBlocking {
        val requestedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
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
                        val first = hdrBuf.toString().split("\r\n").first().split(" ")
                        val rawTarget = first[1]
                        requestedPaths += rawTarget
                        val path = rawTarget.substringBefore('?')
                        val (code, respBody) = when (path) {
                            "/api/family/mobile/v1/profile" ->
                                200 to """{"profile":{"id":500},"children":[{"id":600,"contingent_guid":"11112222-3333-4444-5555-666677778888","first_name":"Олег","last_name":"Иванов","class_name":"11А"}]}"""
                            "/api/eventcalendar/v1/api/events" ->
                                200 to """{"response":[]}"""
                            "/api/family/mobile/v1/marks" -> 500 to "{}"
                            "/api/family/web/v1/marks" ->
                                200 to """{"payload":[{"id":"wm-1","subject_id":7,"subject_name":"Математика","value":"5","date":"2026-10-01"}]}"""
                            "/api/family/mobile/v1/subject_marks/short" ->
                                200 to """{"payload":[{"subject_id":7,"subject_name":"Математика","count":3,"year_mark":"5","marks":[{"id":"wm-1","value":"5","date":"2026-10-01"}]}]}"""
                            "/api/family/mobile/v1/subject_marks/for_subject" ->
                                200 to """{"subject_id":7,"subject_name":"Математика","periods":[{"title":"1 четверть","fixed_value":"5","value":"4.8","marks":[{"id":"fs-1","value":"4","date":"2026-09-15"}]}]}"""
                            "/api/family/mobile/v1/homeworks/short" -> 500 to "{}"
                            "/api/family/web/v1/homeworks/short" ->
                                200 to """{"payload":[{"homework_entry_student_id":"whw-1","subject_id":7,"subject_name":"Математика","description":"§5, №10","date":"2026-12-12"}]}"""
                            "/api/family/web/v1/homeworks" ->
                                200 to """{"payload":[]}"""
                            else -> 404 to "{}"
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(hdr.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val today = LocalDate.now()
            val startYear = if (today.monthValue >= 8) today.year else today.year - 1
            val expectedMarksFrom = "from=$startYear-08-01"
            val expSec = (System.currentTimeMillis() / 1000L) + 3600L
            val enc = java.util.Base64.getUrlEncoder().withoutPadding()
            val jwt = enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
                enc.encodeToString("""{"exp":$expSec,"sub":"sync-test-0123456789","rls":"1:{student}"}""".toByteArray()) +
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
            val account = DiaryAccountEntity(
                id = "acc-sync-1",
                ownerKey = "local",
                providerId = DiaryProviderId.MESH.wireId,
                externalStudentId = "600",
                displayName = "Test",
                regionLabel = "Москва"
            )
            tokenStore.saveTokens(
                account.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = jwt,
                    expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                    profileId = "500",
                    roleId = "1"
                )
            )
            val result = provider.fetchBundle(account, DiaryDateRange(today, today.plusDays(7)))
            assertTrue("Expected Success: $result", result is DiaryFetchResult.Success)
            val bundle = (result as DiaryFetchResult.Success).bundle

            assertTrue("Expected full academic year marks range ($expectedMarksFrom): $requestedPaths", requestedPaths.any { it.startsWith("/api/family/mobile/v1/marks?") && it.contains(expectedMarksFrom) })
            assertTrue("Expected web marks fallback: $requestedPaths", requestedPaths.any { it.startsWith("/api/family/web/v1/marks?") })
            assertTrue("Expected subject_marks/short call: $requestedPaths", requestedPaths.any { it.startsWith("/api/family/mobile/v1/subject_marks/short?") })
            assertTrue("Expected subject_marks/for_subject enrichment: $requestedPaths", requestedPaths.any { it.startsWith("/api/family/mobile/v1/subject_marks/for_subject?") })
            assertTrue("Expected homeworks/short call: $requestedPaths", requestedPaths.any { it.startsWith("/api/family/mobile/v1/homeworks/short?") })
            assertTrue("Expected web homeworks/short fallback: $requestedPaths", requestedPaths.any { it.startsWith("/api/family/web/v1/homeworks/short?") })

            val gradeIds = bundle.grades.map { it.externalId }.toSet()
            assertTrue("Expected web mark wm-1", "wm-1" in gradeIds)
            assertTrue("Expected enriched mark fs-1", "fs-1" in gradeIds)
            assertTrue("Expected fallback homework whw-1", bundle.homework.any { it.externalId == "whw-1" })
            assertTrue("Expected year_mark preserved after for_subject merge", bundle.periodFinalGrades.any { it.periodKind == PeriodGradeKind.YEAR && it.gradeValue == 5 })
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
    }

    @Test
    fun meshProviderHandles403WebFallbackCollegePrefixesAndAllFailedError() = runBlocking {
        val requestedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failAllCore = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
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
                        val first = hdrBuf.toString().split("\r\n").first().split(" ")
                        val rawTarget = first[1]
                        requestedPaths += rawTarget
                        val path = rawTarget.substringBefore('?')
                        val (code, respBody) = when {
                            path == "/api/profeducation/acl/v1/mod-acl/users/profile_info" ->
                                200 to """[{"id":900,"type":"StudentProfile"}]"""
                            path == "/api/profeducation/family/mobile/v1/profile" -> 403 to """{"error":"forbidden"}"""
                            path == "/api/profeducation/family/web/v1/profile" ->
                                200 to """{"profile":{"id":900},"children":[{"id":901,"contingent_guid":"aaaa2222-3333-4444-5555-666677778888","first_name":"Максим","last_name":"Волков","class_name":"ИС-21"}]}"""
                            failAllCore.get() -> 500 to "{}"
                            path == "/api/profeducation/eventcalendar/v1/api/events" ->
                                200 to """{"response":[]}"""
                            path == "/api/profeducation/family/mobile/v1/marks" -> 403 to "{}"
                            path == "/api/profeducation/family/web/v1/marks" ->
                                200 to """{"payload":[{"id":"cm-1","subject_id":5,"subject_name":"Программирование","value":"5","date":"2026-11-10"}]}"""
                            path == "/api/profeducation/family/mobile/v1/subject_marks/short" -> 403 to "{}"
                            path == "/api/profeducation/family/web/v1/subject_marks/short" ->
                                200 to """{"payload":[]}"""
                            path == "/api/profeducation/family/mobile/v1/homeworks/short" -> 403 to "{}"
                            path == "/api/profeducation/family/web/v1/homeworks/short" ->
                                200 to """{"payload":[{"homework_entry_student_id":"chw-1","subject_id":5,"subject_name":"Программирование","description":"Лаба 3","date":"2026-12-15"}]}"""
                            else -> 404 to "{}"
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(hdr.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val expSec = (System.currentTimeMillis() / 1000L) + 3600L
            val enc = java.util.Base64.getUrlEncoder().withoutPadding()
            val jwt = enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." +
                enc.encodeToString("""{"exp":$expSec,"sub":"college-test-01234567","rls":"32:{student}"}""".toByteArray()) +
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
            val account = DiaryAccountEntity(
                id = "acc-college-1",
                ownerKey = "local",
                providerId = DiaryProviderId.MESH.wireId,
                externalStudentId = "901",
                displayName = "College",
                regionLabel = "Москва"
            )
            tokenStore.saveTokens(
                account.id,
                DiaryOAuthTokens(
                    providerId = DiaryProviderId.MESH,
                    accessToken = jwt,
                    expiresAtEpochMs = System.currentTimeMillis() + 3600_000L,
                    profileId = "",
                    roleId = "32",
                    isCollege = true
                )
            )
            val today = LocalDate.now()
            val ok = provider.fetchBundle(account, DiaryDateRange(today, today.plusDays(7)))
            assertTrue("Expected Success after 403 web fallbacks: $ok", ok is DiaryFetchResult.Success)
            val bundle = (ok as DiaryFetchResult.Success).bundle
            assertTrue(requestedPaths.any { it.startsWith("/api/profeducation/acl/v1/mod-acl/users/profile_info") })
            assertTrue(requestedPaths.any { it.startsWith("/api/profeducation/family/web/v1/profile") })
            assertTrue(requestedPaths.any { it.startsWith("/api/profeducation/family/web/v1/marks?") })
            assertTrue(bundle.grades.any { it.externalId == "cm-1" })
            assertTrue(bundle.homework.any { it.externalId == "chw-1" })

            failAllCore.set(true)
            val failed = provider.fetchBundle(account, DiaryDateRange(today, today.plusDays(7)))
            assertTrue("Expected Failure when all core endpoints fail: $failed", failed is DiaryFetchResult.Failure)
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
    }
}
