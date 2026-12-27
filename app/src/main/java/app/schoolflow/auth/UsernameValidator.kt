package app.schoolflow.auth

/**
 * Local mirror of Skull Flow Account 1.0 @username & password validation rules.
 * The server ALWAYS enforces the authoritative check; this provides instant UI feedback
 * and protects against homoglyphs, reserved names, and weak passwords before hitting the network.
 */
object UsernameValidator {
    private const val MIN_LEN = 3
    private const val MAX_LEN = 24
    private val ASCII_HANDLE = Regex("^[a-z][a-z0-9_.]{2,23}$")
    private val EMAIL_RE = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,24}$")

    private val RESERVED = setOf(
        "admin", "administrator", "root", "system", "sysadmin", "support", "help", "helpdesk",
        "moderator", "mod", "staff", "official", "verified", "security", "safety", "privacy",
        "abuse", "billing", "payments", "subscription", "subscriptions",
        "skullflow", "schoolflow", "skull_flow", "school_flow", "skull.flow", "school.flow",
        "skullflow_ai", "schoolflow_ai", "skullflow_bot", "schoolflow_bot", "sf_admin", "sf_support",
        "bot", "ai", "assistant", "mesh", "mes", "mosru", "gosuslugi", "google", "apple",
        "api", "auth", "login", "register", "signup", "signin", "logout", "account", "accounts",
        "profile", "profiles", "settings", "connect", "chats", "chat", "friends", "friend",
        "messages", "message", "schedule", "homework", "grades", "widgets", "media", "cloud",
        "null", "none", "undefined", "anonymous", "deleted", "unknown", "everyone", "all", "me", "self"
    )

    private val PROTECTED_SKELETONS = setOf(
        "admin", "administrator", "root", "system", "support", "moderator",
        "skuiifiow", "schooifiow", "skuiifiowofficiai", "schooifiowofficiai",
        "skuiifiowsupport", "schooifiowsupport", "skuiifiowadmin", "schooifiowadmin",
        "security", "officiai", "staff"
    )

    data class ValidationResult(
        val valid: Boolean,
        val normalized: String = "",
        val error: String? = null
    )

    private fun skeleton(asciiLower: String): String {
        val replaced = asciiLower.replace("rn", "m").replace("vv", "w")
        val sb = StringBuilder(replaced.length)
        for (ch in replaced) {
            when (ch) {
                '0' -> sb.append('o')
                '1', 'l' -> sb.append('i')
                '3' -> sb.append('e')
                '4' -> sb.append('a')
                '5' -> sb.append('s')
                '7' -> sb.append('t')
                '8' -> sb.append('b')
                '_', '.' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun validateUsername(raw: String): ValidationResult {
        val trimmed = raw.trim().removePrefix("@")
        if (trimmed.isEmpty()) return ValidationResult(false, error = "Введите логин")
        for (ch in trimmed) {
            if (ch.code > 127 || Character.isISOControl(ch) || Character.isWhitespace(ch)) {
                return ValidationResult(
                    false,
                    error = "Допустимы только латинские буквы (a–z), цифры, «_» и «.»"
                )
            }
        }
        val clean = trimmed.lowercase()
        if (clean.length !in MIN_LEN..MAX_LEN) {
            return ValidationResult(false, error = "Длина логина: от $MIN_LEN до $MAX_LEN символов")
        }
        if (!ASCII_HANDLE.matches(clean)) {
            return ValidationResult(false, error = "Логин должен начинаться с латинской буквы (a–z)")
        }
        if (clean.endsWith('.') || clean.endsWith('_')) {
            return ValidationResult(false, error = "Логин не может заканчиваться точкой или «_»")
        }
        if (".." in clean || "__" in clean || "._" in clean || "_." in clean) {
            return ValidationResult(false, error = "Нельзя ставить два спецсимвола подряд")
        }
        if (clean in RESERVED || skeleton(clean) in PROTECTED_SKELETONS) {
            return ValidationResult(false, error = "Этот логин зарезервирован системой")
        }
        return ValidationResult(true, normalized = clean)
    }

    fun validatePassword(password: String, confirm: String? = null): String? {
        if (password.length < 8 || password.length > 128) {
            return "Пароль должен содержать от 8 до 128 символов"
        }
        val hasLetter = password.any { it.isLetter() }
        val hasDigitOrSym = password.any { it.isDigit() || !it.isLetterOrDigit() }
        if (!hasLetter || !hasDigitOrSym) {
            return "Добавьте хотя бы одну букву и одну цифру или символ"
        }
        if (confirm != null && password != confirm) {
            return "Пароли не совпадают"
        }
        return null
    }

    fun validateRecoveryEmail(raw: String): String? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        if (clean.length > 160 || !EMAIL_RE.matches(clean)) {
            return "Некорректный адрес электронной почты"
        }
        return null
    }
}
