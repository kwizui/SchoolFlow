package app.schoolflow.ai

import java.security.MessageDigest

enum class BetaAccessRole(val displayName: String) {
    DEVELOPER("Beta Premium Lifetime (Developer)"),
    BETA_TESTER("Beta Premium Lifetime")
}

data class BetaKeyHash(
    val role: BetaAccessRole,
    val salt: String,
    val sha256: String
)

data class BetaActivationResult(
    val valid: Boolean,
    val role: BetaAccessRole? = null,
    val keyFingerprint: String = "",
    val message: String
)

/**
 * Closed-Alpha local verification registry for Beta Tester activation keys.
 * Stores ONLY salted SHA-256 digests (never plaintext keys).
 * NOTE: Local verification is strictly for closed Alpha testing; move activation
 * and single-use revocation to the School Flow backend before public release.
 */
object BetaAccessRegistry {
    const val LICENSE_STATUS_TITLE = "Beta Premium Lifetime"

    internal val hashes: List<BetaKeyHash> = emptyList() // Redacted from public source; manage keys server-side.

    private val cyrillicHomoglyphs = mapOf(
        'А' to 'A', 'В' to 'B', 'С' to 'C', 'Е' to 'E', 'Н' to 'H', 'К' to 'K',
        'М' to 'M', 'О' to 'O', 'Р' to 'P', 'Т' to 'T', 'Х' to 'X', 'У' to 'Y'
    )
    private val keyPattern = Regex("""SF-(?:DEV|BETA)-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}""")

    fun normalize(raw: String): String {
        val mapped = buildString(raw.length) {
            for (ch in raw.trim().uppercase()) {
                val latin = cyrillicHomoglyphs[ch] ?: ch
                when {
                    latin in 'A'..'Z' || latin in '0'..'9' -> append(latin)
                    latin == '-' || latin == '–' || latin == '—' || latin == '−' || latin == '_' || latin.isWhitespace() -> append('-')
                }
            }
        }.replace(Regex("-+"), "-").trim('-')

        // Directly extract a full key even if pasted from a numbered list (e.g. "1. SF-BETA-XXXX-XXXX-XXXX")
        keyPattern.find(mapped)?.let { return it.value }

        // Support typing or pasting without hyphens (e.g. "SFBETASWNE6RHRZ626" / "SFDEVTAHCQ79WCYMW")
        val compact = mapped.replace("-", "")
        val betaIdx = compact.indexOf("SFBETA")
        if (betaIdx >= 0 && compact.length >= betaIdx + 18) {
            val body = compact.substring(betaIdx + 6, betaIdx + 18)
            return "SF-BETA-${body.substring(0, 4)}-${body.substring(4, 8)}-${body.substring(8, 12)}"
        }
        val devIdx = compact.indexOf("SFDEV")
        if (devIdx >= 0 && compact.length >= devIdx + 17) {
            val body = compact.substring(devIdx + 5, devIdx + 17)
            return "SF-DEV-${body.substring(0, 4)}-${body.substring(4, 8)}-${body.substring(8, 12)}"
        }

        return mapped
    }

    fun verify(rawKey: String): BetaActivationResult {
        val norm = normalize(rawKey)
        if (norm.length < 10) {
            return BetaActivationResult(false, message = "Неверный формат ключа активации. Пример: SF-BETA-XXXX-XXXX-XXXX")
        }
        for (entry in hashes) {
            val candidate = sha256Hex("${entry.salt}:$norm")
            if (constantTimeEquals(candidate, entry.sha256)) {
                return BetaActivationResult(
                    valid = true,
                    role = entry.role,
                    keyFingerprint = entry.sha256.take(12),
                    message = "Активирован доступ: $LICENSE_STATUS_TITLE"
                )
            }
        }
        return BetaActivationResult(false, message = "Ключ активации не найден или введён неверно.")
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}
