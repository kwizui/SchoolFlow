package app.schoolflow

import app.schoolflow.data.StudyMaterialEntity
import app.schoolflow.diary.StudyMaterialType
import app.schoolflow.diary.session.RequestCoordinator
import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignmentProgress
import app.schoolflow.digital.DigitalAssignmentResult
import app.schoolflow.digital.DigitalExecutionMode
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalOfficialAttemptSummary
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.engine.CdzClassificationCoordinator
import app.schoolflow.digital.engine.CdzClassificationErrorKind
import app.schoolflow.digital.engine.CdzContentClassification
import app.schoolflow.digital.engine.CdzContentClassifier
import app.schoolflow.ui.DYNAMICS_MAX_GRADE
import app.schoolflow.ui.DYNAMICS_MIN_GRADE
import app.schoolflow.ui.computeDynamicsLineBounds
import app.schoolflow.ui.dynamicsYFraction
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class Release252FinalFixesTest {

    @Test
    fun versionIs252AlphaV85() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    @Test
    fun gradeDynamicsScaleIsFixed2To5WithAccurateFractionalMappingAndSafeClamping() {
        assertEquals(2, DYNAMICS_MIN_GRADE)
        assertEquals(5, DYNAMICS_MAX_GRADE)
        assertEquals(1.0f, dynamicsYFraction(2.0), 0.0001f)
        assertEquals(2f / 3f, dynamicsYFraction(3.0), 0.0001f)
        assertEquals(1f / 3f, dynamicsYFraction(4.0), 0.0001f)
        assertEquals(0.0f, dynamicsYFraction(5.0), 0.0001f)
        // Fractional average 3.5 lies cleanly at midpoint of 2..5 scale.
        assertEquals(0.5f, dynamicsYFraction(3.5), 0.0001f)
        // Out-of-range grades clamp visually without mutating source data.
        assertEquals(1.0f, dynamicsYFraction(1.0), 0.0001f)
        assertEquals(0.0f, dynamicsYFraction(6.0), 0.0001f)

        // Single grade 2 and single grade 5 extend horizontally across plot at bottom/top.
        val plotH = 140f
        val padY = 12f
        val y2 = padY + dynamicsYFraction(2.0) * (plotH - 2 * padY)
        val y5 = padY + dynamicsYFraction(5.0) * (plotH - 2 * padY)
        val bounds2 = computeDynamicsLineBounds(listOf(Offset(80f, y2)), 12f, 300f)!!
        val bounds5 = computeDynamicsLineBounds(listOf(Offset(80f, y5)), 12f, 300f)!!
        assertEquals(plotH - padY, bounds2.startY, 0.001f)
        assertEquals(padY, bounds5.startY, 0.001f)
    }

    @Test
    fun hasUnfinishedSessionDistinguishesActiveUnstartedAndCompletedSessions() {
        val unstarted = DigitalAssignmentSession(assignmentId = "cdz:1", ownerKey = "acc-a")
        assertFalse(unstarted.hasUnfinishedSession(officialCompleted = false))

        val activeDraft = unstarted.copy(
            progress = DigitalAssignmentProgress(
                currentQuestionIndex = 2,
                answers = mapOf("q1" to DigitalAnswer.Numeric("42")),
                mode = DigitalExecutionMode.AI_HINTS
            )
        )
        assertTrue(activeDraft.hasUnfinishedSession(officialCompleted = false))
        assertEquals(DigitalExecutionMode.AI_HINTS, activeDraft.progress.mode)
        assertFalse("Official completed must not be reopened as unfinished", activeDraft.hasUnfinishedSession(officialCompleted = true))

        val activeAttempt = unstarted.copy(meshAttemptId = 777L)
        assertTrue(activeAttempt.hasUnfinishedSession(officialCompleted = false))

        val activeAi = unstarted.copy(
            aiResult = DigitalAssignmentResult(assignmentId = "cdz:1", completedAtEpochMs = 100L)
        )
        assertTrue(activeAi.hasUnfinishedSession(officialCompleted = false))

        val localDone = activeDraft.copy(progress = activeDraft.progress.copy(localCompleted = true))
        assertFalse(localDone.hasUnfinishedSession(officialCompleted = false))

        val serverDone = activeDraft.copy(
            officialResult = DigitalOfficialAttemptSummary(
                challengeId = "10", attemptId = 777L, completedAt = "2026-12-26T10:00:00Z"
            )
        )
        assertFalse(serverDone.hasUnfinishedSession(officialCompleted = false))
    }

    @Test
    fun coordinatorPerformsBoundedAutomaticRetryOnTransientErrorAndStopsOn429() = runBlocking {
        val rc = RequestCoordinator()
        val coord = CdzClassificationCoordinator(rc, maxTransientRetries = 1, baseBackoffMs = 1L, delayFn = {})
        val mat = StudyMaterialEntity(
            id = "m-auto", accountId = "a1", ownerKey = "local", homeworkId = "hw-1",
            subjectId = "math", subjectName = "Алгебра", externalId = "assigned:1:auto",
            title = "Тест", materialType = StudyMaterialType.CDZ.name, status = "Пройти",
            url = "https://uchebnik.mos.ru/cms/materials/12341234-1234-1234-1234-123412341234/launch"
        )
        val fp = CdzContentClassifier.fingerprint(mat)

        val calls = AtomicInteger(0)
        val recovered = coord.classifyOnce("local", mat) {
            if (calls.incrementAndGet() == 1) throw MeshCdzNetworkException("glitch", IOException("reset"))
            CdzContentClassification.Interactive(questionCount = 2, contentFingerprint = fp)
        }
        assertEquals(2, calls.get())
        assertTrue(recovered is CdzContentClassification.Interactive)

        // HTTP 429 must NOT auto-retry!
        val rlMat = mat.copy(id = "m-rl", externalId = "assigned:1:rl", url = "https://uchebnik.mos.ru/cms/materials/56785678-5678-5678-5678-567856785678/launch")
        val rlCalls = AtomicInteger(0)
        val rlRes = coord.classifyOnce("local", rlMat) {
            rlCalls.incrementAndGet()
            throw MeshCdzServiceUnavailableException(429, "rate limited")
        }
        assertEquals(1, rlCalls.get())
        assertTrue(rlRes is CdzContentClassification.Error)
        assertEquals(CdzClassificationErrorKind.RATE_LIMITED, (rlRes as CdzContentClassification.Error).kind)
    }
}
