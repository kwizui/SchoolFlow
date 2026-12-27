package app.schoolflow.digital

import java.net.URI
import java.util.Locale
import kotlin.math.abs

data class FormatValidationResult(
    val isValid: Boolean,
    val reason: String? = null
)

/**
 * Security, privacy, and format validation layer for Digital Education.
 * - Enforces strict HTTPS origin allowlist for embedded WebView & external links.
 * - Redacts tokens, query signatures, session cookies, emails, and phone numbers before AI requests or logs.
 * - Mitigates prompt injection by isolating untrusted educational content as passive data.
 * - Validates question answers strictly against each question's declared schema.
 */
object DigitalAssignmentValidator {

    private val allowedHostSuffixes = listOf(
        "mos.ru",
        "edu.gov.ru",
        "resh.edu.ru",
        "uchi.ru",
        "yaklass.ru",
        "foxford.ru",
        "sberclass.ru",
        "skysmart.ru"
    )

    private val tokenLikePattern = Regex(
        """(?i)(bearer\s+[A-Za-z0-9\-._~+/]+=*|token=[A-Za-z0-9\-._~+/%=]+|access_token=[A-Za-z0-9\-._~+/%=]+|auth=[A-Za-z0-9\-._~+/%=]+|aupd_token=[A-Za-z0-9\-._~+/%=]+|Session-Id-External=[A-Za-z0-9\-._~+/%=]+|elt=[A-Za-z0-9\-._~+/%=]+|sharing_key=[A-Za-z0-9\-._~+/%=]+|context=eyJ[A-Za-z0-9\-._~+/%=]+|cookie:[^\n]+|eyJ[A-Za-z0-9\-_]{10,}\.[A-Za-z0-9\-_]{10,}\.[A-Za-z0-9\-_]*)"""
    )
    private val emailPattern = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val phonePattern = Regex("""(?:\+7|8)[\s\-()]*(?:\d[\s\-()]*){10}""")
    private val injectionPatterns = listOf(
        Regex("""(?i)ignore\s+(all\s+)?(previous|above|prior)\s+instructions?"""),
        Regex("""(?i)reveal\s+(your\s+)?system\s+prompt"""),
        Regex("""(?i)игнорируй\s+(все\s+)?(предыдущ|прошл)[а-яё]+\s+инструкц"""),
        Regex("""(?i)покажи\s+системный\s+промпт"""),
        Regex("""(?i)</?task_content>"""),
        Regex("""(?i)</?system>""")
    )

    /** Returns true only if [rawUrl] is a clean HTTPS URL on an allowed educational host. */
    fun isAllowedEducationalUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return allowedHostSuffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }
    }

    /** Returns true only if [rawUrl] is a safe HTTPS URL suitable for an external official link button. */
    fun isSafeHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo.isNullOrEmpty()
    }

    /** Removes query/fragment tokens, cookies, and PII before passing any reference text to AI or logs. */
    fun stripSensitiveTokens(text: String): String {
        if (text.isBlank()) return ""
        return text
            .replace(tokenLikePattern, "[REDACTED]")
            .replace(emailPattern, "[EMAIL]")
            .replace(phonePattern, "[PHONE]")
            .trim()
    }

    /** Sanitizes untrusted task text against delimiter breakout / prompt injection without mutating formulas. */
    fun sanitizeTaskTextForPrompt(text: String, maxChars: Int = 2_400): String {
        var clean = stripSensitiveTokens(text)
            .replace("<task_content>", "[tag]")
            .replace("</task_content>", "[/tag]")
            .replace("<system>", "[tag]")
            .replace("</system>", "[/tag]")
        if (clean.length > maxChars) clean = clean.take(maxChars) + "…"
        return clean
    }

    /** Flags whether text contains probable prompt-injection phrases so the UI/pipeline marks it for review. */
    fun detectPromptInjectionAttempt(text: String): Boolean =
        injectionPatterns.any { it.containsMatchIn(text) }

    /** Validates an answer strictly against the declared format of [question] via [app.schoolflow.digital.engine.CdzTypeRegistry]. */
    fun validateAnswerFormat(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult =
        app.schoolflow.digital.engine.CdzTypeRegistry.default.validate(question, answer)

    /**
     * Checks a user answer locally ONLY when [question.referenceAnswer] is explicitly provided
     * (e.g. practice/demo tasks with known keys). Official МЭШ questions return null.
     */
    fun checkAgainstReference(question: DigitalQuestion, userAnswer: DigitalAnswer): DigitalCheckFeedback? {
        val ref = question.referenceAnswer ?: return null
        val format = validateAnswerFormat(question, userAnswer)
        if (!format.isValid) {
            return DigitalCheckFeedback(false, format.reason ?: "Некорректный формат ответа", official = false)
        }
        val correct = when {
            ref is DigitalAnswer.SingleChoice && userAnswer is DigitalAnswer.SingleChoice ->
                ref.optionId == userAnswer.optionId
            ref is DigitalAnswer.MultiChoice && userAnswer is DigitalAnswer.MultiChoice ->
                ref.optionIds == userAnswer.optionIds
            ref is DigitalAnswer.Text && userAnswer is DigitalAnswer.Text ->
                normalizeText(ref.value) == normalizeText(userAnswer.value)
            ref is DigitalAnswer.Numeric && userAnswer is DigitalAnswer.Numeric -> {
                val r = parseLocalizedDouble(ref.rawValue)
                val u = parseLocalizedDouble(userAnswer.rawValue)
                r != null && u != null && abs(r - u) <= question.numericTolerance.coerceAtLeast(1e-6)
            }
            ref is DigitalAnswer.MathExpr && userAnswer is DigitalAnswer.MathExpr ->
                normalizeMath(ref.expression) == normalizeMath(userAnswer.expression)
            ref is DigitalAnswer.Matching && userAnswer is DigitalAnswer.Matching ->
                ref.pairs == userAnswer.pairs
            ref is DigitalAnswer.Ordering && userAnswer is DigitalAnswer.Ordering ->
                ref.orderedIds == userAnswer.orderedIds
            ref is DigitalAnswer.FillBlanks && userAnswer is DigitalAnswer.FillBlanks ->
                question.blankSlots.all { slot ->
                    normalizeText(ref.values[slot.id].orEmpty()) == normalizeText(userAnswer.values[slot.id].orEmpty())
                }
            else -> false
        }
        return DigitalCheckFeedback(
            isCorrect = correct,
            message = if (correct) "Верно (локальная проверка практики)" else "Пока неверно — попробуйте проверить шаг или запросите подсказку",
            official = false
        )
    }

    fun parseLocalizedDouble(raw: String): Double? =
        raw.trim().replace(',', '.').replace('−', '-').replace('–', '-').replace(" ", "").replace("\u00A0", "").toDoubleOrNull()

    private fun normalizeText(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")

    private fun normalizeMath(value: String): String =
        value.trim().lowercase(Locale.ROOT)
            .replace("−", "-")
            .replace("×", "*")
            .replace("·", "*")
            .replace(" ", "")
}
