package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignmentValidator
import app.schoolflow.digital.DigitalCheckFeedback
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.FormatValidationResult

/**
 * Unified validation facade delegating schema/type validation to [CdzTypeRegistry] and
 * security/origin/PII/reference checks to [DigitalAssignmentValidator].
 */
class CdzAnswerValidator(
    private val registry: CdzTypeRegistry = CdzTypeRegistry.default
) {
    fun validateFormat(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult =
        registry.validate(question, answer)

    fun validateFormat(question: CdzQuestion, answer: DigitalAnswer): FormatValidationResult =
        registry.validate(question.toLegacyQuestion(), answer)

    fun checkAgainstReference(question: DigitalQuestion, userAnswer: DigitalAnswer): DigitalCheckFeedback? {
        val format = validateFormat(question, userAnswer)
        if (!format.isValid) {
            return if (question.referenceAnswer != null) {
                DigitalCheckFeedback(false, format.reason ?: "Некорректный формат ответа", official = false)
            } else null
        }
        return DigitalAssignmentValidator.checkAgainstReference(question, userAnswer)
    }

    fun isSafeEducationalUrl(url: String): Boolean =
        DigitalAssignmentValidator.isAllowedEducationalUrl(url)

    fun sanitizeForAi(text: String, maxChars: Int = 2_400): String =
        DigitalAssignmentValidator.sanitizeTaskTextForPrompt(text, maxChars)

    companion object {
        val default: CdzAnswerValidator = CdzAnswerValidator()
    }
}
