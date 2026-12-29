package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalMaterialLoadState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Explicit finite state machine for the Universal CDZ Engine lifecycle.
 *
 * Core invariants:
 * - Network / auth / parse / unexpected errors NEVER become [CdzState.EmptyAssignment].
 * - Stale events carrying an old [sessionEpoch] or mismatched [assignmentId] are ignored.
 * - Redundant [CdzEvent.SubmitStarted] while [CdzState.Validating] or [CdzState.Completed] is rejected.
 * - Locally entered answers live separately in [CdzProgressManager] and are never wiped on transient errors.
 */
sealed interface CdzState {
    val assignmentId: String
    val sessionEpoch: Long

    data class Idle(
        override val assignmentId: String = "",
        override val sessionEpoch: Long = 0L
    ) : CdzState

    data class Loading(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String = ""
    ) : CdzState

    data class Ready(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val interactiveCount: Int
    ) : CdzState

    data class InProgress(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val answeredCount: Int,
        val totalCount: Int
    ) : CdzState

    data class Validating(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val totalCount: Int
    ) : CdzState

    data class Completed(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val isOfficial: Boolean,
        val scoreText: String? = null
    ) : CdzState

    data class EmptyAssignment(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val reason: String = "В этом задании нет интерактивных вопросов."
    ) : CdzState

    data class InformationalMaterial(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val reason: String = "Учебный материал для изучения — интерактивный тест отсутствует."
    ) : CdzState

    data class UnsupportedFormat(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val reason: String = "Формат задания пока не поддерживается нативно.",
        val externalUrl: String = ""
    ) : CdzState

    data class NetworkError(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String
    ) : CdzState

    data class SessionExpired(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String
    ) : CdzState

    data class ParsingError(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String
    ) : CdzState

    data class UnexpectedError(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String
    ) : CdzState
}

sealed interface CdzEvent {
    val assignmentId: String
    val sessionEpoch: Long

    data class Reset(
        override val assignmentId: String = "",
        override val sessionEpoch: Long = 0L
    ) : CdzEvent

    data class LoadStarted(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val message: String = ""
    ) : CdzEvent

    data class LoadedReady(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val interactiveCount: Int,
        val answeredCount: Int = 0
    ) : CdzEvent

    data class ProgressChanged(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val answeredCount: Int,
        val totalCount: Int
    ) : CdzEvent

    data class SubmitStarted(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val totalCount: Int
    ) : CdzEvent

    data class SubmitSucceeded(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val isOfficial: Boolean,
        val scoreText: String? = null
    ) : CdzEvent

    data class SubmitFailed(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val error: CdzError,
        val answeredCount: Int,
        val totalCount: Int
    ) : CdzEvent

    data class LoadFailed(
        override val assignmentId: String,
        override val sessionEpoch: Long,
        val error: CdzError,
        val preserveInProgress: Boolean = false,
        val answeredCount: Int = 0,
        val totalCount: Int = 0
    ) : CdzEvent
}

object CdzStateMachine {

    fun reduce(current: CdzState, event: CdzEvent): CdzState {
        if (event is CdzEvent.Reset) {
            return CdzState.Idle(event.assignmentId, event.sessionEpoch)
        }
        // Reject stale async events belonging to an older assignment or superseded session epoch.
        if (event !is CdzEvent.LoadStarted &&
            current.assignmentId.isNotBlank() &&
            (event.assignmentId != current.assignmentId || event.sessionEpoch < current.sessionEpoch)
        ) {
            return current
        }

        return when (event) {
            is CdzEvent.LoadStarted ->
                CdzState.Loading(event.assignmentId, event.sessionEpoch, event.message)

            is CdzEvent.LoadedReady -> {
                if (event.interactiveCount <= 0) {
                    CdzState.EmptyAssignment(event.assignmentId, event.sessionEpoch)
                } else if (event.answeredCount > 0) {
                    CdzState.InProgress(
                        event.assignmentId,
                        event.sessionEpoch,
                        event.answeredCount.coerceAtMost(event.interactiveCount),
                        event.interactiveCount
                    )
                } else {
                    CdzState.Ready(event.assignmentId, event.sessionEpoch, event.interactiveCount)
                }
            }

            is CdzEvent.ProgressChanged -> {
                if (current is CdzState.Validating || current is CdzState.Completed) current
                else if (event.totalCount <= 0) CdzState.EmptyAssignment(event.assignmentId, event.sessionEpoch)
                else CdzState.InProgress(
                    event.assignmentId,
                    event.sessionEpoch,
                    event.answeredCount.coerceIn(0, event.totalCount),
                    event.totalCount
                )
            }

            is CdzEvent.SubmitStarted -> {
                // Prevent duplicate submission attempts while validating or already completed.
                if (current is CdzState.Validating || current is CdzState.Completed) current
                else if (event.totalCount <= 0) CdzState.EmptyAssignment(event.assignmentId, event.sessionEpoch)
                else CdzState.Validating(event.assignmentId, event.sessionEpoch, event.totalCount)
            }

            is CdzEvent.SubmitSucceeded ->
                CdzState.Completed(event.assignmentId, event.sessionEpoch, event.isOfficial, event.scoreText)

            is CdzEvent.SubmitFailed -> {
                // Never turn submission errors into EmptyAssignment or Completed; return user to InProgress.
                if (event.totalCount > 0) {
                    CdzState.InProgress(event.assignmentId, event.sessionEpoch, event.answeredCount, event.totalCount)
                } else {
                    mapErrorState(event.assignmentId, event.sessionEpoch, event.error)
                }
            }

            is CdzEvent.LoadFailed -> {
                // Preserve local answers / active runner if we already loaded interactive questions.
                if (event.preserveInProgress && event.totalCount > 0 && event.error.retryable) {
                    CdzState.InProgress(event.assignmentId, event.sessionEpoch, event.answeredCount, event.totalCount)
                } else {
                    mapErrorState(event.assignmentId, event.sessionEpoch, event.error)
                }
            }

            is CdzEvent.Reset -> CdzState.Idle(event.assignmentId, event.sessionEpoch)
        }
    }

    private fun mapErrorState(assignmentId: String, epoch: Long, error: CdzError): CdzState = when (error) {
        is CdzError.Network -> CdzState.NetworkError(assignmentId, epoch, error.userMessage)
        is CdzError.ServiceUnavailable -> CdzState.NetworkError(assignmentId, epoch, error.userMessage)
        is CdzError.SessionExpired -> CdzState.SessionExpired(assignmentId, epoch, error.userMessage)
        is CdzError.ServerLocked -> CdzState.UnsupportedFormat(assignmentId, epoch, error.userMessage)
        is CdzError.InvalidLaunchLink -> CdzState.UnsupportedFormat(assignmentId, epoch, error.userMessage)
        is CdzError.Parsing -> CdzState.ParsingError(assignmentId, epoch, error.userMessage)
        is CdzError.EmptyAssignment -> CdzState.EmptyAssignment(assignmentId, epoch, error.userMessage)
        is CdzError.InformationalOnly -> CdzState.InformationalMaterial(assignmentId, epoch, error.userMessage)
        is CdzError.UnsupportedFormat -> CdzState.UnsupportedFormat(assignmentId, epoch, error.userMessage, error.externalUrl)
        is CdzError.Unexpected -> CdzState.UnexpectedError(assignmentId, epoch, error.userMessage)
    }

    fun toLegacyLoadState(state: CdzState): DigitalMaterialLoadState = when (state) {
        is CdzState.Idle,
        is CdzState.Ready,
        is CdzState.InProgress,
        is CdzState.Validating,
        is CdzState.Completed -> DigitalMaterialLoadState.READY
        is CdzState.Loading -> DigitalMaterialLoadState.LOADING
        is CdzState.EmptyAssignment -> DigitalMaterialLoadState.EMPTY_MATERIALS
        is CdzState.InformationalMaterial,
        is CdzState.UnsupportedFormat -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
        is CdzState.NetworkError -> DigitalMaterialLoadState.NETWORK_ERROR
        is CdzState.SessionExpired -> DigitalMaterialLoadState.AUTH_ERROR
        is CdzState.ParsingError -> DigitalMaterialLoadState.PARSE_ERROR
        is CdzState.UnexpectedError -> DigitalMaterialLoadState.SERVICE_UNAVAILABLE
    }
}

/** Reactive holder backed by [StateFlow] for UI and ViewModel consumption. */
class CdzStateStore(initial: CdzState = CdzState.Idle()) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<CdzState> = _state.asStateFlow()

    fun dispatch(event: CdzEvent): CdzState {
        val before = _state.value
        val next = CdzStateMachine.reduce(before, event)
        if (next != before) {
            _state.value = next
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.STATE_MACHINE,
                code = "${before::class.simpleName}->${next::class.simpleName}",
                assignmentId = next.assignmentId,
                emitToLogcat = false
            )
        }
        return next
    }
}
