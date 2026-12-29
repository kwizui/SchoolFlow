package app.schoolflow.digital.engine

import app.schoolflow.digital.DelayedSubmitTimer
import app.schoolflow.digital.DigitalAvailabilityState
import app.schoolflow.digital.DigitalMaterialLoadState
import app.schoolflow.digital.MeshCdzAuthRequiredException
import app.schoolflow.digital.MeshCdzEmptyMaterialsException
import app.schoolflow.digital.MeshCdzInvalidLaunchLinkException
import app.schoolflow.digital.MeshCdzNetworkException
import app.schoolflow.digital.MeshCdzParseException
import app.schoolflow.digital.MeshCdzServerLockedException
import app.schoolflow.digital.MeshCdzServiceUnavailableException
import app.schoolflow.digital.MeshCdzUnsupportedExternalException
import java.io.IOException

/**
 * Typed error taxonomy separating transient network/server faults, auth expiry, parse errors,
 * invalid/stale launch links, confirmed empty assignments, informational materials, and
 * unsupported formats — guaranteeing errors are NEVER misclassified as «нет вопросов».
 */
sealed interface CdzError {
    val userMessage: String
    val retryable: Boolean

    data class Network(
        override val userMessage: String = "Ошибка сети. Проверьте подключение и повторите попытку.",
        val causeMessage: String = ""
    ) : CdzError {
        override val retryable: Boolean = true
    }

    data class ServiceUnavailable(
        val httpCode: Int,
        override val userMessage: String = "Сервис МЭШ временно недоступен. Попробуйте позже."
    ) : CdzError {
        // HTTP 429 MUST NOT be auto-retried immediately — honor 2.4.8 Retry-After backoff instead!
        override val retryable: Boolean = httpCode in 500..599
    }

    data class SessionExpired(
        override val userMessage: String = "Сессия МЭШ истекла или доступ ограничен. Повторите вход."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class ServerLocked(
        val httpCode: Int,
        val serverCode: String = "",
        override val userMessage: String = "Задание закрыто или недоступно для прохождения на стороне МЭШ."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class InvalidLaunchLink(
        override val userMessage: String = "Ссылка на задание устарела. Обновите домашнее задание."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class Parsing(
        override val userMessage: String = "Не удалось разобрать ответ сервера МЭШ.",
        val detail: String = ""
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class EmptyAssignment(
        override val userMessage: String = "В этом задании нет интерактивных вопросов."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class InformationalOnly(
        override val userMessage: String = "Это учебный материал для изучения — интерактивного теста нет."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class UnsupportedFormat(
        val externalUrl: String = "",
        val rawTypes: Set<String> = emptySet(),
        override val userMessage: String = "Формат задания пока не поддерживается нативно."
    ) : CdzError {
        override val retryable: Boolean = false
    }

    data class Unexpected(
        override val userMessage: String = "Не удалось загрузить задание. Повторите попытку.",
        val detail: String = ""
    ) : CdzError {
        override val retryable: Boolean = false
    }
}

object CdzErrorHandler {

    fun classify(err: Throwable): CdzError {
        val safeMsg = err.message?.let { DelayedSubmitTimer.sanitizeUserMessage(it, "") }.orEmpty()
        return when (err) {
            is MeshCdzAuthRequiredException ->
                CdzError.SessionExpired(safeMsg.ifBlank { "Сессия МЭШ истекла или доступ ограничен. Повторите вход." })
            is MeshCdzServerLockedException ->
                CdzError.ServerLocked(
                    httpCode = err.httpCode,
                    serverCode = err.serverCode,
                    userMessage = safeMsg.ifBlank { "Задание закрыто или недоступно для прохождения на стороне МЭШ." }
                )
            is MeshCdzInvalidLaunchLinkException ->
                CdzError.InvalidLaunchLink(safeMsg.ifBlank { "Ссылка на задание устарела. Обновите домашнее задание." })
            is MeshCdzNetworkException, is IOException ->
                CdzError.Network(
                    userMessage = safeMsg.ifBlank { "Ошибка сети. Проверьте подключение и повторите попытку." },
                    causeMessage = CdzDiagnostics.redact(err.cause?.message ?: err.message.orEmpty())
                )
            is MeshCdzServiceUnavailableException ->
                CdzError.ServiceUnavailable(
                    httpCode = err.httpCode,
                    userMessage = safeMsg.ifBlank { "Сервис МЭШ временно недоступен. Попробуйте позже." }
                )
            is MeshCdzParseException ->
                CdzError.Parsing(
                    userMessage = safeMsg.ifBlank { "Не удалось разобрать ответ сервера МЭШ." },
                    detail = CdzDiagnostics.redact(err.cause?.message.orEmpty())
                )
            is MeshCdzEmptyMaterialsException ->
                CdzError.EmptyAssignment(safeMsg.ifBlank { "В этом задании нет интерактивных вопросов." })
            is MeshCdzUnsupportedExternalException ->
                CdzError.UnsupportedFormat(
                    externalUrl = err.externalUrl,
                    userMessage = safeMsg.ifBlank { "Формат задания пока не поддерживается нативно." }
                )
            else ->
                CdzError.Unexpected(
                    userMessage = safeMsg.ifBlank { "Не удалось загрузить задание. Повторите попытку." },
                    detail = CdzDiagnostics.redact(err::class.simpleName.orEmpty())
                )
        }
    }

    fun isRetryable(err: Throwable): Boolean = classify(err).retryable

    fun toLoadState(error: CdzError): DigitalMaterialLoadState = when (error) {
        is CdzError.SessionExpired -> DigitalMaterialLoadState.AUTH_ERROR
        is CdzError.ServerLocked -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
        is CdzError.Network -> DigitalMaterialLoadState.NETWORK_ERROR
        is CdzError.ServiceUnavailable,
        is CdzError.InvalidLaunchLink,
        is CdzError.Unexpected -> DigitalMaterialLoadState.SERVICE_UNAVAILABLE
        is CdzError.Parsing -> DigitalMaterialLoadState.PARSE_ERROR
        is CdzError.EmptyAssignment -> DigitalMaterialLoadState.EMPTY_MATERIALS
        is CdzError.InformationalOnly,
        is CdzError.UnsupportedFormat -> DigitalMaterialLoadState.UNSUPPORTED_FORMAT
    }

    fun toAvailabilityState(error: CdzError): DigitalAvailabilityState = when (error) {
        is CdzError.EmptyAssignment -> DigitalAvailabilityState.EMPTY
        is CdzError.InformationalOnly,
        is CdzError.UnsupportedFormat,
        is CdzError.ServerLocked -> DigitalAvailabilityState.UNSUPPORTED
        is CdzError.Network,
        is CdzError.ServiceUnavailable,
        is CdzError.SessionExpired,
        is CdzError.InvalidLaunchLink,
        is CdzError.Parsing,
        is CdzError.Unexpected -> DigitalAvailabilityState.TRANSIENT_ERROR
    }

    fun recordDiagnostic(error: CdzError, assignmentId: String? = null) {
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.ERROR,
            code = error::class.simpleName.orEmpty(),
            detail = "retryable=${error.retryable} ${error.userMessage}",
            assignmentId = assignmentId
        )
    }
}
