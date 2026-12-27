package app.schoolflow.ai

import kotlin.math.ceil

/**
 * Enforces effective token context budgets when constructing outbound AI requests (Section 5).
 *
 * - Free tier: strictly capped at 24,000 effective tokens (system prompt + extra instructions +
 *   dialog history + latest user message + images + framing overhead + response reserve).
 * - Paid tiers (Lite / Pro / Ultra) & Developer: use the model's higher configured window.
 * - Trimming is completely local (zero extra AI summarization API calls) and preserves system
 *   instructions, the latest user message, and as many recent turns as fit, optionally prepending
 *   a compact local digest of dropped turns and returning a clear UI notice when trimmed.
 */
object ContextBudgetManager {
    const val FREE_MAX_CONTEXT_TOKENS = 24_000
    const val PAID_DEFAULT_CONTEXT_TOKENS = 128_000
    const val DEVELOPER_MAX_CONTEXT_TOKENS = 1_000_000

    private const val REQUEST_FRAMING_OVERHEAD_TOKENS = 180
    private const val PER_MESSAGE_OVERHEAD_TOKENS = 16
    private const val TOKENS_PER_IMAGE = 258
    private const val DEFAULT_FREE_RESPONSE_RESERVE = 2_048

    data class ContextFitResult(
        val messages: List<AiChatInputMessage>,
        val systemPrompt: String,
        val estimatedInputTokens: Int,
        val responseReserveTokens: Int,
        val effectiveTotalTokens: Int,
        val maxContextTokens: Int,
        val wasTrimmed: Boolean,
        val droppedMessageCount: Int,
        val notice: String?
    )

    /**
     * Conservative model-aware token estimator tuned for mixed Russian/Cyrillic & code/Latin BPE.
     * Cyrillic text encodes denser (~0.48 tok/char) than English (~0.27 tok/char); we err slightly
     * conservatively so effective requests never silently overflow the 24,000-token Free cap.
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var sum = 0.0
        for (ch in text) {
            sum += when {
                ch.code in 0x0400..0x052F -> 0.50 // Cyrillic
                ch.code > 0x052F -> 0.65          // CJK / emoji / math unicode
                ch.isWhitespace() -> 0.20
                ch.isLetterOrDigit() -> 0.28      // ASCII / Latin / digits
                else -> 0.42                      // punctuation / JSON / code operators
            }
        }
        return ceil(sum).toInt().coerceAtLeast(1)
    }

    fun estimateMessageTokens(msg: AiChatInputMessage): Int =
        PER_MESSAGE_OVERHEAD_TOKENS +
            estimateTokens(msg.content) +
            msg.imagePaths.size * TOKENS_PER_IMAGE

    fun fitContext(
        messages: List<AiChatInputMessage>,
        systemPrompt: String,
        maxContextTokens: Int,
        requestedMaxOutputTokens: Int,
        extraInstructions: String = ""
    ): ContextFitResult {
        val fullSystem = buildString {
            append(systemPrompt.trim())
            if (extraInstructions.isNotBlank()) {
                append("\n\n").append(extraInstructions.trim())
            }
        }
        val reserveCap = (maxContextTokens / 4).coerceIn(512, 8_192)
        val responseReserve = requestedMaxOutputTokens.coerceIn(512, reserveCap)
        val systemTokens = estimateTokens(fullSystem)
        val fixedBudget = systemTokens + REQUEST_FRAMING_OVERHEAD_TOKENS + responseReserve
        val availableForMessages = (maxContextTokens - fixedBudget).coerceAtLeast(512)

        if (messages.isEmpty()) {
            val total = fixedBudget
            return ContextFitResult(
                messages = emptyList(),
                systemPrompt = fullSystem,
                estimatedInputTokens = systemTokens + REQUEST_FRAMING_OVERHEAD_TOKENS,
                responseReserveTokens = responseReserve,
                effectiveTotalTokens = total,
                maxContextTokens = maxContextTokens,
                wasTrimmed = false,
                droppedMessageCount = 0,
                notice = null
            )
        }

        // Always keep the latest message (user's current turn), truncating only if it alone exceeds budget
        val latest = messages.last()
        var latestAdjusted = latest
        var latestTokens = estimateMessageTokens(latestAdjusted)
        var latestTruncated = false
        if (latestTokens > availableForMessages) {
            val imageTok = latest.imagePaths.size * TOKENS_PER_IMAGE + PER_MESSAGE_OVERHEAD_TOKENS
            val textBudget = (availableForMessages - imageTok).coerceAtLeast(200)
            latestAdjusted = latest.copy(content = truncateToTokenBudget(latest.content, textBudget))
            latestTokens = estimateMessageTokens(latestAdjusted)
            latestTruncated = true
        }

        val keptPrior = ArrayDeque<AiChatInputMessage>()
        val dropped = mutableListOf<AiChatInputMessage>()
        var usedTokens = latestTokens

        // Prioritize newest prior turns first (walk backwards from index size-2 down to 0)
        for (i in messages.size - 2 downTo 0) {
            val candidate = messages[i]
            val tok = estimateMessageTokens(candidate)
            if (dropped.isEmpty() && usedTokens + tok <= availableForMessages) {
                keptPrior.addFirst(candidate)
                usedTokens += tok
            } else {
                dropped += candidate
            }
        }

        val wasTrimmed = dropped.isNotEmpty() || latestTruncated
        var finalSystem = fullSystem
        var extraSummaryTokens = 0

        // Build compact zero-API-cost local summary of dropped turns when budget allows
        if (dropped.isNotEmpty()) {
            val digestBudget = (availableForMessages - usedTokens).coerceAtMost(420)
            if (digestBudget >= 80) {
                val digest = buildLocalDigest(dropped.reversed(), digestBudget)
                if (digest.isNotBlank()) {
                    finalSystem = "$fullSystem\n\n$digest"
                    extraSummaryTokens = estimateTokens(digest) + 4
                }
            }
        }

        val finalMessages = buildList {
            addAll(keptPrior)
            add(latestAdjusted)
        }
        val inputTokens = systemTokens + extraSummaryTokens + REQUEST_FRAMING_OVERHEAD_TOKENS + usedTokens
        val effectiveTotal = inputTokens + responseReserve

        val notice = if (wasTrimmed) {
            "Часть ранних сообщений диалога скрыта для поддержания скорости и точности ответов."
        } else null

        return ContextFitResult(
            messages = finalMessages,
            systemPrompt = finalSystem,
            estimatedInputTokens = inputTokens,
            responseReserveTokens = responseReserve,
            effectiveTotalTokens = effectiveTotal,
            maxContextTokens = maxContextTokens,
            wasTrimmed = wasTrimmed,
            droppedMessageCount = dropped.size,
            notice = notice
        )
    }

    private fun truncateToTokenBudget(text: String, tokenBudget: Int): String {
        if (estimateTokens(text) <= tokenBudget) return text
        // Binary search safe character cut preserving clean readability
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (estimateTokens(text.substring(0, mid)) <= tokenBudget - 12) lo = mid else hi = mid - 1
        }
        val cut = text.substring(0, lo.coerceAtLeast(1)).trimEnd()
        return "$cut…"
    }

    private fun buildLocalDigest(droppedChronological: List<AiChatInputMessage>, tokenBudget: Int): String {
        val topics = droppedChronological
            .filter { it.role == "user" && it.content.isNotBlank() }
            .takeLast(4)
            .map { msg ->
                msg.content.replace(Regex("\\s+"), " ").trim().take(90)
            }
        if (topics.isEmpty()) return ""
        val raw = "Краткое содержание ранее обсуждённых тем диалога: " + topics.joinToString("; ")
        return truncateToTokenBudget(raw, tokenBudget)
    }

    fun recommendedFreeResponseReserve(requested: Int): Int =
        requested.coerceIn(512, DEFAULT_FREE_RESPONSE_RESERVE)
}

/**
 * Local zero-quota chat title generator from the user's first message (Section 4.2).
 */
object ChatTitleFormatter {
    private val greetingPrefix = Regex(
        """^(?:привет|здравствуй(?:те)?|добрый\s+(?:день|вечер|утро)|подскажи(?:те)?|помоги(?:те)?(?:\s+пожалуйста)?|можешь(?:\s+пожалуйста)?|объясни(?:\s+пожалуйста)?)\s*[,!.:—-]*\s*""",
        RegexOption.IGNORE_CASE
    )
    private val markdownNoise = Regex("""[`*_#>\[\]]+""")
    private val multiSpace = Regex("""\s+""")

    fun generate(firstMessage: String, maxLength: Int = 46): String {
        val cleaned = firstMessage
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .replace(markdownNoise, "")
            .replace(multiSpace, " ")
            .trim()
        if (cleaned.isEmpty()) return "Новый чат"

        var stripped = cleaned
        repeat(3) {
            val next = stripped.replaceFirst(greetingPrefix, "").trim()
            if (next == stripped) return@repeat
            stripped = next
        }
        val candidate = if (stripped.length >= 6) stripped else cleaned
        val capitalized = candidate.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase() else ch.toString()
        }
        if (capitalized.length <= maxLength) return capitalized.trimEnd('.', ',', ';', ':')

        val slice = capitalized.substring(0, maxLength)
        val lastSpace = slice.lastIndexOf(' ')
        val trimmed = if (lastSpace >= maxLength / 2) slice.substring(0, lastSpace) else slice
        return trimmed.trimEnd('.', ',', ';', ':', ' ') + "…"
    }
}
