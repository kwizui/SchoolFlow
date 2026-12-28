package app.schoolflow

import app.schoolflow.diary.DiaryProviderError
import app.schoolflow.diary.decideConnectionNotice
import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DefaultDigitalAssignmentDataSource
import app.schoolflow.digital.DigitalAiStage
import app.schoolflow.digital.DigitalAiVisibleStage
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.toVisibleStage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class Release237AlphaTest {
    @Test
    fun versionMetadataMatches237Alpha() {
        val expectedVersion = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        assertEquals(expectedVersion, BuildConfig.VERSION_NAME)
        assertEquals(95, BuildConfig.VERSION_CODE)
    }

    @Test
    fun delayedSubmitTimerFormatsAndValidatesSeconds() {
        assertEquals("00:00", DelayedSubmitTimer.formatMmSs(""))
        assertEquals("00:05", DelayedSubmitTimer.formatMmSs("5"))
        assertEquals("02:15", DelayedSubmitTimer.formatMmSs("215"))
        assertEquals("12:30", DelayedSubmitTimer.formatMmSs("1230"))
        assertEquals("06:00", DelayedSubmitTimer.formatMmSs("600"))
        assertEquals("00:60", DelayedSubmitTimer.formatMmSs("60"))

        assertFalse(DelayedSubmitTimer.hasInvalidSeconds(""))
        assertFalse(DelayedSubmitTimer.hasInvalidSeconds("59"))
        assertTrue(DelayedSubmitTimer.hasInvalidSeconds("60"))
        assertTrue(DelayedSubmitTimer.hasInvalidSeconds("199"))
        assertFalse(DelayedSubmitTimer.hasInvalidSeconds("600"))

        assertEquals(125, DelayedSubmitTimer.digitsToDurationSeconds("205"))
        assertEquals(119, DelayedSubmitTimer.digitsToDurationSeconds("199"))
        assertEquals("205", DelayedSubmitTimer.durationSecondsToDigits(125))
        assertEquals("", DelayedSubmitTimer.durationSecondsToDigits(0))
        assertEquals("02:05", DelayedSubmitTimer.formatRemainingMillis(124_100L))
        assertEquals("00:00", DelayedSubmitTimer.formatRemainingMillis(0L))
    }

    @Test
    fun sanitizeUserMessageHidesTechnicalDetails() {
        val fallback = "Произошла ошибка. Попробуйте позже."
        assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage("HTTP 502 Bad Gateway", fallback))
        assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage("Invalid JSON from /v1beta/models", fallback))
        assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage("java.io.IOException: EPERM", fallback))
        assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage("profile_tier_locked", fallback))
        assertEquals(fallback, DelayedSubmitTimer.sanitizeUserMessage("Ошибка 429 limit", fallback))
        assertEquals("Проверьте подключение к интернету.", DelayedSubmitTimer.sanitizeUserMessage("Проверьте подключение к интернету.", fallback))
    }

    @Test
    fun visibleAiStagesMapStrictlyToFiveRequestedStages() {
        assertEquals(
            listOf("Анализ задания", "Изучение вопросов", "Подготовка решений", "Проверка ответов", "Решение готово"),
            DigitalAiVisibleStage.entries.map { it.label }
        )
        assertEquals(DigitalAiVisibleStage.ANALYZE_ASSIGNMENT, DigitalAiStage.LOADING_ASSIGNMENT.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.STUDY_QUESTIONS, DigitalAiStage.ANALYZING_STRUCTURE.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.STUDY_QUESTIONS, DigitalAiStage.ANALYZING_CONTENT.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.PREPARE_SOLUTIONS, DigitalAiStage.FORMING_SOLUTIONS.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.CHECK_ANSWERS, DigitalAiStage.CHECKING_ANSWERS.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.CHECK_ANSWERS, DigitalAiStage.PREPARING_RESULTS.toVisibleStage())
        assertEquals(DigitalAiVisibleStage.DONE, DigitalAiStage.REVIEW_AND_CONFIRM.toVisibleStage())
        assertNull(DigitalAiStage.IDLE.toVisibleStage())
    }

    @Test
    fun vpnBannerUsesExactCopyAndDoesNotLeakMosRu() {
        val notice = decideConnectionNotice(
            errorType = DiaryProviderError.NetworkUnavailable("offline"),
            vpn = true,
            internet = true,
            lastShownMs = 0L,
            nowMs = 10_000L
        )
        assertNotNull(notice)
        assertTrue(notice!!.vpnRelated)
        assertEquals("Рекомендуем отключить VPN", notice.title)
        assertEquals(
            "VPN может влиять на стабильность подключения к МЭШ. При возникновении проблем попробуйте временно отключить его, если это безопасно.",
            notice.text
        )
        assertFalse(notice.text.contains("mos.ru", ignoreCase = true))
    }

    @Test
    fun repositoryPersistsLastDelayAndTimestampAcrossReload() = runBlocking {
        val dir = Files.createTempDirectory("sf_237_delay").toFile()
        try {
            val repo1 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            repo1.setDelayedSubmitPreference("u1", "cdz:1", durationSeconds = 185, startCountdownNow = false)
            assertEquals(185, repo1.lastDelayDurationSeconds.value)

            val before = System.currentTimeMillis()
            val afterSolve = repo1.saveAiResult(
                "u1",
                "cdz:1",
                DigitalAssignmentResult(assignmentId = "cdz:1"),
                startDelayCountdownFromMs = before
            )
            assertEquals(185, afterSolve.delayedSubmitDurationSeconds)
            assertEquals(before + 185_000L, afterSolve.delayedSubmitReadyAtEpochMs)

            // Simulate process restart with new repository instance
            val repo2 = DigitalAssignmentRepository(dir, DefaultDigitalAssignmentDataSource())
            repo2.ensureLoaded("u1")
            assertEquals(185, repo2.lastDelayDurationSeconds.value)
            val restored = repo2.sessions.value["cdz:1"]
            assertNotNull(restored)
            assertEquals(before + 185_000L, restored!!.delayedSubmitReadyAtEpochMs)

            val cancelled = repo2.cancelDelayedSubmitTimer("u1", "cdz:1")
            assertEquals(0, cancelled.delayedSubmitDurationSeconds)
            assertNull(cancelled.delayedSubmitReadyAtEpochMs)
            // Last-used value remains saved for future convenience
            assertEquals(185, repo2.lastDelayDurationSeconds.value)
        } finally {
            dir.deleteRecursively()
        }
    }
}
