package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentRepository
import app.schoolflow.digital.DigitalAssignmentSession

/**
 * Coordinates active CDZ session lifecycle (owner isolation, minimizing/restoring, safe draft close,
 * and state machine synchronization) on top of [DigitalAssignmentRepository].
 */
class CdzSessionManager(
    private val repository: DigitalAssignmentRepository,
    val stateStore: CdzStateStore = CdzStateStore()
) {
    suspend fun activateSession(
        ownerKey: String,
        assignment: DigitalAssignment,
        isRunning: Boolean
    ): DigitalAssignmentSession {
        val session = repository.setSessionMinimizedState(
            ownerKey = ownerKey,
            assignmentId = assignment.id,
            sessionActive = true,
            isMinimized = false,
            statusText = repository.getCurrentSession(ownerKey, assignment.id)?.sessionStatusText.orEmpty(),
            processedCount = repository.getCurrentSession(ownerKey, assignment.id)?.activeRunProcessedCount ?: 0,
            totalCount = assignment.questions.size,
            isRunning = isRunning,
            cachedAssignmentSnapshot = assignment
        )
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.SESSION,
            code = "ACTIVATED",
            detail = "epoch=${session.sessionEpoch} attempt=${session.meshAttemptId ?: 0L}",
            assignmentId = assignment.id,
            emitToLogcat = false
        )
        return session
    }

    suspend fun minimize(
        ownerKey: String,
        assignment: DigitalAssignment,
        statusText: String,
        processedCount: Int,
        isRunning: Boolean
    ): DigitalAssignmentSession = repository.setSessionMinimizedState(
        ownerKey = ownerKey,
        assignmentId = assignment.id,
        sessionActive = true,
        isMinimized = true,
        statusText = statusText,
        processedCount = processedCount,
        totalCount = assignment.questions.size,
        isRunning = isRunning,
        cachedAssignmentSnapshot = assignment
    )

    suspend fun closeDraft(ownerKey: String, assignmentId: String): DigitalAssignmentSession {
        val updated = repository.closeDraftSession(ownerKey, assignmentId)
        stateStore.dispatch(CdzEvent.Reset(assignmentId, updated.sessionEpoch))
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.SESSION,
            code = "CLOSED_DRAFT",
            detail = "epoch=${updated.sessionEpoch}",
            assignmentId = assignmentId,
            emitToLogcat = false
        )
        return updated
    }
}
