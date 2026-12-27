package app.schoolflow

import app.schoolflow.ai.AutoRequestRouter
import app.schoolflow.ai.AutoTaskCategory
import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.MeshAntiFraudGuard
import app.schoolflow.diary.MeshCookieRefresh
import app.schoolflow.diary.MeshOAuthAuthenticator
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.diary.session.RequestGateResult
import app.schoolflow.diary.session.SessionDiagnostics
import app.schoolflow.diary.teacherRefsCompatible
import app.schoolflow.digital.engine.CdzClassificationCoordinator
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import app.schoolflow.domain.extractPeriodOrdinal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class Release290BetaTest {

    private fun projectRoot(): File =
        if (File("app/src/main/AndroidManifest.xml").isFile) File(".") else File("..")

    @Test
    fun versionIs290BetaBuild93() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun meshCookieRefreshEnforcesStrictHttpsMosHostAllowlist() {
        assertTrue(MeshCookieRefresh.isAllowedAuthUrl("https://school.mos.ru/v3/auth/sudir/login"))
        assertTrue(MeshCookieRefresh.isAllowedAuthUrl("https://login.mos.ru/sps/oauth/ae"))
        assertTrue(MeshCookieRefresh.isAllowedAuthUrl("https://mos.ru/"))
        assertFalse(MeshCookieRefresh.isAllowedAuthUrl("http://school.mos.ru/v3/auth/sudir/login"))
        assertFalse(MeshCookieRefresh.isAllowedAuthUrl("https://mos.ru.evil.example/steal"))
        assertFalse(MeshCookieRefresh.isAllowedAuthUrl("https://login.mos.ru@evil.example/steal"))
        assertFalse(MeshCookieRefresh.isAllowedAuthUrl("https://school.mos.ru:8443/v3/auth"))
        assertFalse(MeshCookieRefresh.isAllowedAuthUrl("https://evil.example/callback"))
        assertTrue(
            MeshCookieRefresh.isAllowedAuthUrl(
                "http://127.0.0.1:8080/v3/auth/sudir/callback?code=1",
                schoolBaseUrl = "http://127.0.0.1:8080"
            )
        )
    }

    @Test
    fun requestCoordinatorAndAntiFraudGuardIsolateAccountsAndHosts() {
        val rc = RequestCoordinator()
        rc.recordAccountRestriction("school.mos.ru", retryAfterHeader = "120", nowMs = 1_000L, accountId = "acc-a")
        assertTrue(rc.checkAllowed("school.mos.ru", nowMs = 2_000L, accountId = "acc-a") is RequestGateResult.Blocked)
        assertTrue(rc.checkAllowed("school.mos.ru", nowMs = 2_000L, accountId = "acc-b") is RequestGateResult.Allowed)

        rc.recordRateLimit("https://authedu.mosreg.ru/api/test", retryAfterHeader = "60", nowMs = 1_000L, accountId = "acc-c")
        assertTrue(rc.checkAllowed("https://authedu.mosreg.ru/api/test", nowMs = 2_000L, accountId = "acc-c") is RequestGateResult.Blocked)
        assertTrue(rc.checkAllowed("https://school.mos.ru/api/test", nowMs = 2_000L, accountId = "acc-c") is RequestGateResult.Allowed)

        MeshAntiFraudGuard.resetForTests()
        MeshAntiFraudGuard.recordCookieRefreshFailure(nowMs = 1_000L, hardBlock = true, accountId = "acc-1")
        assertFalse(MeshAntiFraudGuard.canAttemptCookieRefresh(nowMs = 2_000L, accountId = "acc-1"))
        assertTrue(MeshAntiFraudGuard.canAttemptCookieRefresh(nowMs = 2_000L, accountId = "acc-2"))
        MeshAntiFraudGuard.resetForTests()
    }

    @Test
    fun meshRefreshTokenDoesNotInvalidateOnOpaque403() {
        assertFalse(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(403, "<html>WAF Forbidden</html>"))
        assertTrue(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(401, ""))
        assertTrue(MeshOAuthAuthenticator.shouldInvalidateMeshRefreshToken(403, """{"error":"invalid_grant"}"""))
    }

    @Test
    fun autoRequestRouterAvoidsSubstringFalsePositives() {
        val lit = AutoRequestRouter.classify("Объясни подробно, кто такой Пушкин")
        assertNotEquals(AutoTaskCategory.MATH_PROBLEM, lit.category)

        val promo = AutoRequestRouter.classify("Где ввести промокод для подписки")
        assertNotEquals(AutoTaskCategory.PROGRAMMING, promo.category)

        val schoolProg = AutoRequestRouter.classify("Какая школьная программа в 9 классе")
        assertNotEquals(AutoTaskCategory.PROGRAMMING, schoolProg.category)

        val math = AutoRequestRouter.classify("Реши уравнение 2x + 3 = 7")
        assertEquals(AutoTaskCategory.MATH_PROBLEM, math.category)

        val code = AutoRequestRouter.classify("Напиши код на python для сортировки списка")
        assertEquals(AutoTaskCategory.PROGRAMMING, code.category)
    }

    @Test
    fun periodOrdinalPrefersDigitAdjacentToPeriodNoun() {
        assertEquals(1, extractPeriodOrdinal("Модуль 2, 1 полугодие"))
        assertEquals(2, extractPeriodOrdinal("2 триместр"))
        assertEquals(3, extractPeriodOrdinal("III четверть"))
    }

    @Test
    fun teacherRefsAllowPartialCoTeacherSubsets() {
        assertTrue(teacherRefsCompatible("teacher||123", "teacher||123,456"))
        assertFalse(teacherRefsCompatible("teacher||789", "teacher||123,456"))
    }

    @Test
    fun cdzClassificationCoordinatorIsolatesOwners() = runBlocking {
        val rc = RequestCoordinator()
        val coord = CdzClassificationCoordinator(rc)
        val mat = StudyMaterialEntity(
            id = "m1",
            ownerKey = "ownerA",
            accountId = "acc1",
            homeworkId = "hw1",
            lessonId = null,
            materialType = "CDZ",
            externalId = "ext1",
            title = "Тест",
            url = "https://uchebnik.mos.ru/exam/test/1",
            status = "",
            updatedAt = 1L
        )
        val fp = CdzContentClassifier.fingerprint(mat)
        val key = CdzContentClassifier.canonicalKey(mat)
        val interactive = CdzContentClassification.Interactive(
            questionCount = 5,
            contentFingerprint = fp
        )
        coord.seed(key, interactive, ownerKey = "ownerA")
        coord.seed(key, interactive, ownerKey = "ownerB")
        assertEquals(interactive, coord.get(key, ownerKey = "ownerA"))
        assertEquals(interactive, coord.get(key, ownerKey = "ownerB"))

        coord.clearOwner("ownerA")
        assertNull(coord.get(key, ownerKey = "ownerA"))
        assertEquals(interactive, coord.get(key, ownerKey = "ownerB"))
    }

    @Test
    fun releaseHygieneDefaultsAreHardened() {
        val root = projectRoot()
        assertFalse(SessionDiagnostics.logcatEnabled)

        val filePaths = File(root, "app/src/main/res/xml/file_paths.xml").readText(Charsets.UTF_8)
        assertFalse(filePaths.contains("social_media"))

        val proguard = File(root, "app/proguard-rules.pro").readText(Charsets.UTF_8)
        assertFalse(proguard.contains("-keep class androidx.credentials.** { *; }"))
        assertFalse(proguard.contains("-keep class com.google.android.libraries.identity.googleid.** { *; }"))

        listOf(
            "widget_small_info.xml",
            "widget_strip_info.xml",
            "widget_wide_info.xml",
            "widget_day_info.xml",
            "widget_grades_info.xml"
        ).forEach { name ->
            val xml = File(root, "app/src/main/res/xml/$name").readText(Charsets.UTF_8)
            assertTrue("$name must set updatePeriodMillis=\"0\"", xml.contains("updatePeriodMillis=\"0\""))
        }
    }
}
