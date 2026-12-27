package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignmentProgress
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentSession
import app.schoolflow.digital.DigitalQuestion

/**
 * Snapshot key persisted across configuration changes / process death so the runner restores
 * the exact assignment, question index, and session epoch without losing local drafts.
 */
data class CdzRestoreKey(
    val ownerKey: String,
    val assignmentId: String,
    val questionIndex: Int,
    val attemptId: Long? = null,
    val sessionEpoch: Long = 0L
)

/**
 * Encapsulates owner-scoped draft persistence, attempt-isolation guards, and progress snapshots
 * on top of [DigitalAssignmentRepository].
 */
class CdzProgressManager(
    private val repository: DigitalAssignmentRepository
) {
    suspend fun ensureLoaded(ownerKey: String) {
        repository.ensureLoaded(ownerKey)
    }

    suspend fun saveAnswerDraft(
        ownerKey: String,
        assignmentId: String,
        questionId: String,
        answer: DigitalAnswer,
        expectedSessionEpoch: Long? = null,
        expectedAttemptId: Long? = null
    ): DigitalAssignmentSession {
        val next = repository.updateProgress(
            ownerKey = ownerKey,
            assignmentId = assignmentId,
            invalidateServerSyncedQuestionId = questionId,
            expectedSessionEpoch = expectedSessionEpoch,
            expectedAttemptId = expectedAttemptId
        ) { progress ->
            progress.copy(
                answers = progress.answers + (questionId to answer),
                checkedFeedback = progress.checkedFeedback - questionId
            )
        }
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.PROGRESS,
            code = "DRAFT_SAVED",
            detail = "answered=${next.progress.answeredCount}",
            assignmentId = assignmentId,
            emitToLogcat = false
        )
        return next
    }

    suspend fun saveCurrentQuestionIndex(
        ownerKey: String,
        assignmentId: String,
        index: Int,
        questionCount: Int
    ): DigitalAssignmentSession {
        val clamped = if (questionCount <= 0) 0 else index.coerceIn(0, questionCount - 1)
        return repository.updateProgress(ownerKey, assignmentId) { progress ->
            progress.copy(currentQuestionIndex = clamped)
        }
    }

    fun currentProgress(ownerKey: String, assignmentId: String): CdzProgress? =
        repository.getCurrentSession(ownerKey, assignmentId)?.toCdzSessionState()?.progress

    fun buildRestoreKey(ownerKey: String, assignmentId: String): CdzRestoreKey? {
        val session = repository.getCurrentSession(ownerKey, assignmentId) ?: return null
        return CdzRestoreKey(
            ownerKey = ownerKey,
            assignmentId = assignmentId,
            questionIndex = session.progress.currentQuestionIndex,
            attemptId = session.meshAttemptId,
            sessionEpoch = session.sessionEpoch
        )
    }

    fun computeAnsweredCount(session: DigitalAssignmentSession?, questions: List<DigitalQuestion>): Int {
        if (session == null) return 0
        return if (questions.isNotEmpty()) {
            session.computeUnifiedSnapshot(questions).savedAnsweredCount
        } else {
            session.progress.answeredCount
        }
    }
}
