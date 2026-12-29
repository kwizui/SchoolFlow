package app.schoolflow.digital

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID

/**
 * Pure JVM `kotlinx.serialization` parser & answer serializer for official МЭШ ЦДЗ JSON payloads.
 *
 * Adapted under MIT License from `CdzModel.kt`, `CdzAnswers.kt`, and `CdzResultAnswers.kt`
 * in MESH Expressive (Copyright (c) 2026 ametistik1337). Preserves exact server structures
 * without fabricating answers or replacing official scores with local math.
 */
object MeshCdzParser {

    private const val EOM_BASE = "https://uchebnik.mos.ru"

    private val mathSubscript = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎',
        'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ',
        'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ',
        'v' to 'ᵥ', 'x' to 'ₓ'
    )

    private val mathSuperscript = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
        'a' to 'ᵃ', 'b' to 'ᵇ', 'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ',
        'f' to 'ᶠ', 'g' to 'ᵍ', 'h' to 'ʰ', 'i' to 'ⁱ', 'j' to 'ʲ',
        'k' to 'ᵏ', 'l' to 'ˡ', 'm' to 'ᵐ', 'n' to 'ⁿ', 'o' to 'ᵒ',
        'p' to 'ᵖ', 'r' to 'ʳ', 's' to 'ˢ', 't' to 'ᵗ', 'u' to 'ᵘ',
        'v' to 'ᵛ', 'w' to 'ʷ', 'x' to 'ˣ', 'y' to 'ʸ', 'z' to 'ᶻ'
    )

    private val mathSymbols = mapOf(
        "\\cdot" to "·", "\\times" to "×", "\\div" to "÷",
        "\\pm" to "±", "\\approx" to "≈", "\\le" to "≤", "\\ge" to "≥",
        "\\ne" to "≠", "\\rightarrow" to "→", "\\to" to "→",
        "\\leftarrow" to "←", "\\rightleftharpoons" to "⇌",
        "\\uparrow" to "↑", "\\downarrow" to "↓", "\\infty" to "∞",
        "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ",
        "\\delta" to "δ", "\\Delta" to "Δ", "\\epsilon" to "ε",
        "\\varepsilon" to "ε", "\\lambda" to "λ", "\\mu" to "μ",
        "\\pi" to "π", "\\rho" to "ρ", "\\sigma" to "σ",
        "\\theta" to "θ", "\\varphi" to "φ", "\\phi" to "φ",
        "\\omega" to "ω", "\\Omega" to "Ω", "\\degree" to "°",
        "\\circ" to "°"
    )

    private val answerKeys = setOf(
        "id", "ids", "options", "options_ids", "ids_order", "grouped_options",
        "input_strings", "text_input_answer", "text_position_answer", "position_ids", "position_answer",
        "answers", "groups", "strings", "values", "text", "value", "answer", "string", "number", "match", "cells"
    )

    private val textKeys = setOf("text", "caption", "description", "comment")

    /** Parses `start-attempt` response into sorted [DigitalQuestion] entries via Universal CDZ Engine. */
    fun parseAttemptTasks(attemptJson: JsonObject, fallbackLaunchUrl: String = ""): List<DigitalQuestion> =
        app.schoolflow.digital.engine.CdzParser.default.parseAttemptTasksLegacy(attemptJson, fallbackLaunchUrl)

    fun extractAttemptId(attemptJson: JsonObject): Long =
        attemptJson.longField("challenge_attempt_id").takeIf { it > 0L }
            ?: attemptJson.longField("attempt_id")

    private fun parseSingleTask(
        index: Int,
        task: JsonObject,
        groupNum: Int,
        taskOrder: Int,
        fallbackLaunchUrl: String
    ): DigitalQuestion {
        val taskId = task.longField("id")
        val answerObj = task["answer"] as? JsonObject ?: JsonObject(emptyMap())
        val rawAnswerType = answerObj.stringField("answer.type").ifBlank { answerObj.stringField("type") }
        val qElements = task["question_elements"] as? JsonArray ?: JsonArray(emptyList())
        val parsedElements = parseQuestionElementsRich(qElements)
        val promptEntry = parsedElements.textEntries.firstOrNull()
        val promptText = promptEntry?.decodedCleanText.orEmpty()
        var resolvedPromptSpans = promptEntry?.spans.orEmpty()
        val parsedOptions = parseOptions(answerObj)
        val mappedType = mapQuestionType(rawAnswerType)

        var options = parsedOptions
        var matchingSources = emptyList<DigitalQuestionOption>()
        var matchingTargets = emptyList<DigitalQuestionOption>()
        var matchingPairs = emptyList<DigitalMatchingPair>()
        var orderingItems = emptyList<DigitalQuestionOption>()
        var orderGroups = emptyList<DigitalOrderGroup>()
        var groupHeaders = emptyList<DigitalQuestionOption>()
        var tableSchema: DigitalTableSchema? = null
        var gridSchema: DigitalGridSchema? = null
        var blankSlots = emptyList<DigitalBlankSlot>()

        when (rawAnswerType) {
            "answer/match" -> {
                val explicitSources = parsedOptions.filter { it.isSource }
                val explicitTargets = parsedOptions.filterNot { it.isSource }
                val half = (parsedOptions.size + 1) / 2
                when {
                    explicitSources.isNotEmpty() && explicitTargets.isNotEmpty() -> {
                        matchingSources = explicitSources
                        matchingTargets = explicitTargets
                    }
                    else -> {
                        // Never duplicate left-column options into right column when source tags are missing!
                        matchingSources = parsedOptions.take(half)
                        matchingTargets = parsedOptions.drop(half)
                    }
                }
                val maxLen = maxOf(matchingSources.size, matchingTargets.size)
                matchingPairs = (0 until maxLen).mapNotNull { i ->
                    val l = matchingSources.getOrNull(i)
                    val r = matchingTargets.getOrNull(i)
                    if (l == null && r == null) null
                    else DigitalMatchingPair(
                        leftId = l?.id ?: "",
                        leftText = l?.let { opt ->
                            opt.text.ifBlank { opt.formula.orEmpty() }
                                .ifBlank { opt.description }
                                .ifBlank { if (opt.imageUrl.isNotBlank()) "Изображение ${i + 1}" else "" }
                        }.orEmpty(),
                        rightId = r?.id ?: "",
                        rightText = r?.let { opt ->
                            opt.text.ifBlank { opt.formula.orEmpty() }
                                .ifBlank { opt.description }
                                .ifBlank { if (opt.imageUrl.isNotBlank()) "Изображение ${i + 1}" else "" }
                        }.orEmpty()
                    )
                }
            }
            "answer/order" -> orderingItems = parsedOptions
            "answer/order/multiple" -> orderGroups = parseOrderMultiple(answerObj)
            "answer/groups" -> {
                groupHeaders = parsedOptions.filter { it.isGroupHeader }
                options = parsedOptions.filterNot { it.isGroupHeader }
            }
            "answer/table" -> tableSchema = parseTable(answerObj)
            "answer/grid" -> gridSchema = parseGrid(answerObj)
            "answer/gap/text/input" -> blankSlots = parseGapTextInputs(answerObj)
            "answer/inline/choice/single", "answer/gap/match/text", "answer/text/line_highlighting/match" -> {
                blankSlots = parseInlineChoices(answerObj, rawAnswerType)
            }
        }

        val resolvedType = when {
            rawAnswerType == "answer/order/multiple" && orderGroups.isEmpty() -> DigitalQuestionType.UNSUPPORTED
            rawAnswerType == "answer/table" && tableSchema == null -> DigitalQuestionType.UNSUPPORTED
            rawAnswerType == "answer/grid" && gridSchema == null -> DigitalQuestionType.UNSUPPORTED
            rawAnswerType in setOf("answer/inline/choice/single", "answer/gap/match/text", "answer/text/line_highlighting/match") &&
                blankSlots.isEmpty() -> DigitalQuestionType.UNSUPPORTED
            else -> mappedType
        }

        var blankTemplate = ""
        var blankTemplateReplacesPrompt = true
        val consumedTextEntryIndices = mutableSetOf<Int>()
        val isInlineGapType = rawAnswerType in setOf(
            "answer/gap/text/input",
            "answer/inline/choice/single",
            "answer/gap/match/text",
            "answer/text/line_highlighting/match"
        )
        if (isInlineGapType && blankSlots.isNotEmpty() && parsedElements.textEntries.isNotEmpty()) {
            val entries = parsedElements.textEntries
            val anyExplicitTextId = entries.any { it.textId.isNotBlank() }
            val slotsByEntry = linkedMapOf<Int, MutableList<DigitalBlankSlot>>()
            blankSlots.forEach { slot ->
                val targetIdx = resolveTargetTextEntryIndex(entries, slot, anyExplicitTextId)
                if (targetIdx != null) {
                    slotsByEntry.getOrPut(targetIdx) { mutableListOf() }.add(slot)
                }
            }
            if (slotsByEntry.isNotEmpty()) {
                val templates = mutableListOf<String>()
                slotsByEntry.entries.sortedBy { it.key }.forEach { (entryIdx, entrySlots) ->
                    val entry = entries[entryIdx]
                    val built = buildBlankTemplateForRawText(entry.rawText, entrySlots)
                    if (built.isNotBlank()) {
                        templates += built
                        consumedTextEntryIndices += entryIdx
                        if (entryIdx == 0) {
                            val blockStarts = inlineTextBlockStarts(entry.rawText.length, entrySlots.map { it.position })
                            val rawSpans = parseTextSpans(entry.rawText, entry.styles, blockStarts)
                            resolvedPromptSpans = remapSpansAfterDecodeAndTrim(entry.rawText, rawSpans)
                        }
                    }
                }
                if (templates.isNotEmpty()) {
                    blankTemplate = templates.joinToString("\n\n")
                    // Hide question.prompt ONLY when the first text entry itself was converted into blankTemplate.
                    // If prompt is a separate instruction (e.g. "Put the verb in brackets..."), keep it visible!
                    blankTemplateReplacesPrompt = 0 in consumedTextEntryIndices
                }
            }
        }
        val blocks = parsedElements.orderedBlocks.mapNotNull { item ->
            when (item) {
                is ParsedBlockItem.Text -> {
                    // Entry 0 is already rendered via prompt (or blankTemplate if replaced).
                    // Omit any text entry consumed into blankTemplate to prevent duplicate display.
                    if (item.entryIndex == 0 || item.entryIndex in consumedTextEntryIndices) null
                    else DigitalContentBlock.TextBlock(
                        text = item.entry.decodedCleanText,
                        spans = item.entry.spans
                    )
                }
                is ParsedBlockItem.Other -> item.block
            }
        }

        val tempQuestion = DigitalQuestion(
            id = "mesh-task:$taskId",
            index = index,
            type = resolvedType,
            prompt = promptText.ifBlank { "Задание ${index + 1}" },
            promptSpans = resolvedPromptSpans,
            blocks = blocks,
            options = options,
            matchingPairs = matchingPairs,
            matchingSources = matchingSources,
            matchingTargets = matchingTargets,
            orderingItems = orderingItems,
            orderGroups = orderGroups,
            groupHeaders = groupHeaders,
            tableSchema = tableSchema,
            gridSchema = gridSchema,
            blankTemplate = blankTemplate,
            blankSlots = blankSlots,
            blankTemplateReplacesPrompt = blankTemplateReplacesPrompt,
            externalUrl = fallbackLaunchUrl.takeIf { it.isNotBlank() },
            rawTypeName = rawAnswerType,
            meshTaskId = taskId,
            meshGroupNum = groupNum,
            meshOrder = taskOrder,
            meshAnswerType = rawAnswerType
        )
        val serverAnswer = (task["user_answer"] as? JsonObject)?.let { deserializeAnswer(tempQuestion, it) }
        return tempQuestion.copy(serverSavedAnswer = serverAnswer?.takeIf { it.isProvided() })
    }

    fun mapQuestionType(rawType: String): DigitalQuestionType =
        app.schoolflow.digital.engine.CdzTypeRegistry.default.mapLegacyType(rawType)

    private data class ParsedTextEntry(
        val textId: String,
        val rawText: String,
        val styles: JsonArray?,
        val decodedCleanText: String,
        val spans: List<DigitalTextSpan>
    )

    private sealed interface ParsedBlockItem {
        data class Text(val entryIndex: Int, val entry: ParsedTextEntry) : ParsedBlockItem
        data class Other(val block: DigitalContentBlock) : ParsedBlockItem
    }

    private data class ParsedQuestionElements(
        val textEntries: List<ParsedTextEntry>,
        val orderedBlocks: List<ParsedBlockItem>
    )

    /**
     * Resolves the exact [ParsedTextEntry] index for a gap slot strictly by `slot.textId`.
     * NEVER guesses or inserts a slot into an instruction block when multiple text blocks exist.
     */
    private fun resolveTargetTextEntryIndex(
        entries: List<ParsedTextEntry>,
        slot: DigitalBlankSlot,
        anyExplicitTextId: Boolean
    ): Int? {
        if (entries.isEmpty() || slot.position < 0) return null
        if (slot.textId.isNotBlank()) {
            val exactIdx = entries.indexOfFirst { it.textId == slot.textId }
            if (exactIdx >= 0) {
                return exactIdx.takeIf { slot.position <= entries[it].rawText.length }
            }
            // Legacy/minimal payload fallback: allowed ONLY when no text block declares any text_id
            // AND there is a single text block in the whole question.
            if (!anyExplicitTextId && entries.size == 1 && slot.position <= entries[0].rawText.length) {
                return 0
            }
            return null
        }
        val fitting = entries.indices.filter { slot.position <= entries[it].rawText.length }
        return fitting.singleOrNull()
    }

    /**
     * Splits [rawText] strictly at UTF-16 code-unit gap offsets BEFORE decoding HTML entities or
     * trimming whitespace, so offsets never shift inside words (e.g. `Put` -> `Pu[ 1 ]t`).
     * Never splits a UTF-16 surrogate pair.
     */
    internal fun buildBlankTemplateForRawText(rawText: String, slots: List<DigitalBlankSlot>): String {
        val valid = slots.filter { it.position in 0..rawText.length }
            .sortedWith(compareBy({ it.position }, { it.id }))
        if (valid.isEmpty()) return ""
        val sb = StringBuilder()
        var cursor = 0
        valid.forEach { slot ->
            var at = slot.position.coerceIn(cursor, rawText.length)
            if (at in 1 until rawText.length &&
                Character.isHighSurrogate(rawText[at - 1]) &&
                Character.isLowSurrogate(rawText[at])
            ) {
                at = (at + 1).coerceAtMost(rawText.length)
            }
            if (at > cursor) {
                sb.append(decodeHtmlEntitiesAndSafeTags(rawText.substring(cursor, at)))
            }
            sb.append('{').append(slot.id).append('}')
            cursor = at
        }
        if (cursor < rawText.length) {
            sb.append(decodeHtmlEntitiesAndSafeTags(rawText.substring(cursor)))
        }
        return sb.toString().trim()
    }

    internal fun remapSpansAfterDecodeAndTrim(raw: String, rawSpans: List<DigitalTextSpan>): List<DigitalTextSpan> {
        if (raw.isEmpty() || rawSpans.isEmpty()) return emptyList()
        val (decoded, map) = decodeHtmlEntitiesWithOffsetMap(raw)
        val clean = decoded.trim()
        if (clean.isEmpty()) return emptyList()
        val lead = decoded.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return rawSpans.mapNotNull { sp ->
            val rawS = sp.start.coerceIn(0, raw.length)
            val rawE = sp.end.coerceIn(0, raw.length)
            val decS = (map[rawS] - lead).coerceIn(0, clean.length)
            val decE = (map[rawE] - lead).coerceIn(0, clean.length)
            if (decE > decS) sp.copy(start = decS, end = decE) else null
        }
    }

    /** Parses `question_elements` into main prompt text (first text block) and ordered content blocks (incl. tables). */
    fun parseQuestionElements(elements: JsonArray): Triple<String, List<DigitalTextSpan>, List<DigitalContentBlock>> =
        app.schoolflow.digital.engine.CdzParser.default.parseQuestionElementsLegacy(elements)

    private fun parseQuestionElementsRich(elements: JsonArray): ParsedQuestionElements {
        val textEntries = mutableListOf<ParsedTextEntry>()
        val ordered = mutableListOf<ParsedBlockItem>()

        fun pushText(textId: String, raw: String, styles: JsonArray?) {
            val (decoded, _) = decodeHtmlEntitiesWithOffsetMap(raw)
            val clean = decoded.trim()
            if (clean.isBlank()) return
            val spans = remapSpansAfterDecodeAndTrim(raw, parseTextSpans(raw, styles))
            val entry = ParsedTextEntry(
                textId = textId,
                rawText = raw,
                styles = styles,
                decodedCleanText = clean,
                spans = spans
            )
            val idx = textEntries.size
            textEntries += entry
            ordered += ParsedBlockItem.Text(idx, entry)
        }

        fun pushAtomic(block: JsonObject) {
            when (atomicMediaType(block)) {
                "image" -> {
                    val url = cdzAbsoluteUrl(block.stringField("relative_url").ifBlank { block.stringField("preview_url") }.ifBlank { block.stringField("url") })
                    if (url.isNotBlank()) {
                        ordered += ParsedBlockItem.Other(
                            DigitalContentBlock.ImageBlock(
                                url = url,
                                caption = block.stringField("description"),
                                altText = block.stringField("description").ifBlank { block.stringField("title") }
                            )
                        )
                    }
                }
                "audio" -> {
                    val url = cdzAbsoluteUrl(block.stringField("file_url").ifBlank { block.stringField("audio_url") }.ifBlank { block.stringField("relative_url") })
                    val matId = block.stringField("atomic_id").ifBlank { block.stringField("material_id") }
                    ordered += ParsedBlockItem.Other(
                        DigitalContentBlock.AudioBlock(
                            url = url,
                            title = block.stringField("description").ifBlank { block.stringField("title") }.ifBlank { "Аудиоматериал" },
                            materialId = matId
                        )
                    )
                }
                "video" -> {
                    val url = cdzAbsoluteUrl(block.stringField("file_url").ifBlank { block.stringField("video_url") }.ifBlank { block.stringField("relative_url") })
                    val matId = block.stringField("atomic_id").ifBlank { block.stringField("material_id") }
                    ordered += ParsedBlockItem.Other(
                        DigitalContentBlock.VideoBlock(
                            url = url,
                            title = block.stringField("description").ifBlank { block.stringField("title") }.ifBlank { "Видеоматериал" },
                            materialId = matId
                        )
                    )
                }
            }
        }

        elements.forEach { el ->
            val block = el as? JsonObject ?: return@forEach
            val blockTextId = block.stringField("text_id").ifBlank { block.stringField("id") }
            val type = block.stringField("type")
            if (type == "content/atomic") {
                pushAtomic(block)
                return@forEach
            }
            if (type.startsWith("content/math") || block.stringField("atomic_type") == "math") {
                val latex = block.stringField("content").ifBlank { block.stringField("text") }
                if (latex.isNotBlank()) ordered += ParsedBlockItem.Other(DigitalContentBlock.FormulaBlock(latex))
                return@forEach
            }
            val text = block.stringFieldRaw("text")
            if (text.isNotBlank()) {
                pushText(blockTextId, text, block["text_styles"] as? JsonArray)
            }
            val contentArr = block["content"] as? JsonArray
            if (contentArr != null) {
                val inlineText = StringBuilder()
                var inlineId = blockTextId
                var inlineStyles: JsonArray? = null
                var hasInlineParts = false
                fun flushInline() {
                    if (inlineText.isNotEmpty()) {
                        pushText(inlineId, inlineText.toString(), inlineStyles)
                        inlineText.setLength(0)
                        inlineId = blockTextId
                        inlineStyles = null
                        hasInlineParts = false
                    }
                }
                contentArr.forEach { partEl ->
                    val part = partEl as? JsonObject ?: return@forEach
                    val partType = part.stringField("type")
                    val partId = part.stringField("text_id").ifBlank { part.stringField("id") }
                    when {
                        partType.startsWith("content/math") || part.stringField("atomic_type") == "math" -> {
                            flushInline()
                            val latex = part.stringField("content").ifBlank { part.stringField("text") }
                            if (latex.isNotBlank()) ordered += ParsedBlockItem.Other(DigitalContentBlock.FormulaBlock(latex))
                        }
                        atomicMediaType(part).isNotBlank() -> {
                            flushInline()
                            pushAtomic(part)
                        }
                        partType.startsWith("content/text") || part.stringFieldRaw("text").isNotBlank() -> {
                            val pText = part.stringFieldRaw("text")
                            val pStyles = part["text_styles"] as? JsonArray
                            if (partId.isNotBlank() && partId != inlineId && hasInlineParts) {
                                flushInline()
                            }
                            if (!hasInlineParts) {
                                inlineId = partId.ifBlank { blockTextId }
                                inlineStyles = pStyles
                                hasInlineParts = true
                            } else if (inlineStyles != null || pStyles != null) {
                                // Separate styled runs preserve their own UTF-16 positions when styles differ
                                if (pStyles != null) {
                                    flushInline()
                                    inlineId = partId.ifBlank { blockTextId }
                                    inlineStyles = pStyles
                                    hasInlineParts = true
                                }
                            }
                            inlineText.append(pText)
                        }
                    }
                }
                flushInline()
            }
        }
        return ParsedQuestionElements(textEntries, ordered)
    }

    fun parseOptions(container: JsonObject): List<DigitalQuestionOption> {
        val options = container["options"] as? JsonArray ?: return emptyList()
        val out = mutableListOf<DigitalQuestionOption>()
        val seenIds = hashSetOf<String>()
        options.forEach { el ->
            val opt = el as? JsonObject ?: return@forEach
            val id = opt.stringField("id")
            if (id.isBlank() || !seenIds.add(id)) return@forEach
            var imageUrl = ""
            var description = ""
            val contentTexts = mutableListOf<String>()
            (opt["content"] as? JsonArray)?.forEach { itemEl ->
                val item = itemEl as? JsonObject ?: return@forEach
                val type = item.stringField("type")
                val atomic = item.stringField("atomic_type")
                when {
                    atomicMediaType(item) == "image" -> if (imageUrl.isBlank()) {
                        imageUrl = cdzAbsoluteUrl(item.stringField("relative_url").ifBlank { item.stringField("preview_url") })
                        description = decodeHtmlEntities(item.stringField("description"))
                    }
                    type.startsWith("content/math") || atomic == "math" -> {
                        parseMathContent(decodeHtmlEntities(item.stringField("content").ifBlank { item.stringField("text") }))
                            .takeIf { it.isNotBlank() }?.let(contentTexts::add)
                    }
                    else -> decodeHtmlEntities(item.stringField("text")).takeIf { it.isNotBlank() }?.let(contentTexts::add)
                }
            }
            val rawStyles = opt["text_styles"] as? JsonArray
            val rawTextBase = opt.stringFieldRaw("text").ifBlank { contentTexts.joinToString(" ") }
            val (decodedText, _) = decodeHtmlEntitiesWithOffsetMap(rawTextBase)
            val trimmed = decodedText.trim()
            val spans = remapSpansAfterDecodeAndTrim(rawTextBase, parseTextSpans(rawTextBase, rawStyles))
            val optType = opt.stringField("type").lowercase(Locale.ROOT)
            val isSourceFlag = optType == "option_type/match/source" ||
                optType == "option_type/match/timeline/date" ||
                optType.endsWith("/match/source") ||
                optType.endsWith("/match/left") ||
                opt.stringField("side").equals("left", true) ||
                opt.stringField("column").equals("source", true)
            out += DigitalQuestionOption(
                id = id,
                text = trimmed.ifBlank { description },
                imageUrl = imageUrl,
                description = description,
                textSpans = spans,
                groupId = opt.stringField("group_id"),
                isSource = isSourceFlag,
                isGroupHeader = optType == "option_type/group"
            )
        }
        return out
    }

    private fun parseOrderMultiple(answer: JsonObject): List<DigitalOrderGroup> {
        val groups = answer["group_options"] as? JsonArray ?: return emptyList()
        return groups.mapIndexedNotNull { idx, gEl ->
            val g = gEl as? JsonObject ?: return@mapIndexedNotNull null
            val gId = g.stringField("order_group_id")
            val opts = parseOptions(g)
            if (gId.isBlank() || opts.isEmpty()) null
            else DigitalOrderGroup(groupId = gId, label = "Цепочка ${idx + 1}", items = opts)
        }
    }

    fun parseTable(answer: JsonObject): DigitalTableSchema? {
        val table = findTable(answer) ?: return null
        val rawCells = table["cells"] as? JsonObject ?: return null
        var rows = table.intField("rows", 0)
        var cols = table.intField("columns", 0)
        rawCells.forEach { (rowKey, rowEl) ->
            val r = rowKey.toIntOrNull() ?: return@forEach
            rows = maxOf(rows, r + 1)
            val rObj = rowEl as? JsonObject ?: return@forEach
            rObj.keys.forEach { colKey ->
                val c = colKey.toIntOrNull() ?: return@forEach
                cols = maxOf(cols, c + 1)
            }
        }
        if (rows <= 0 || cols <= 0) return null
        val cells = linkedMapOf<String, String>()
        for (r in 0 until rows) {
            val rowObj = rawCells[r.toString()] as? JsonObject ?: continue
            for (c in 0 until cols) {
                cells["$r:$c"] = extractCellText(rowObj[c.toString()])
            }
        }
        val columnHeaders = table.boolField("columnHeaders")
        val rowHeaders = table.boolField("rowHeaders")
        val headerRows = if (columnHeaders) 1 else 0
        val headerCols = if (rowHeaders) 1 else 0
        val cellTypes = answer["cell_types"] as? JsonObject
        val inputCells = linkedSetOf<String>()
        for (r in headerRows until rows) {
            for (c in headerCols until cols) {
                val type = ((cellTypes?.get(r.toString()) as? JsonObject)?.get(c.toString()) as? JsonPrimitive)
                    ?.contentOrNull.orEmpty().trim().uppercase(Locale.ROOT)
                if (cellTypes == null || type.isBlank() || "INPUT" in type || "MANUAL" in type) {
                    inputCells += "$r:$c"
                }
            }
        }
        return DigitalTableSchema(rows, cols, columnHeaders, rowHeaders, cells, inputCells)
    }

    fun parseGrid(answer: JsonObject): DigitalGridSchema? {
        val rawCells = answer["cells"] as? JsonArray ?: return null
        val cells = linkedMapOf<String, DigitalGridCell>()
        val rowSet = linkedSetOf<Int>()
        val colSet = linkedSetOf<Int>()
        rawCells.forEach { el ->
            val raw = el as? JsonObject ?: return@forEach
            val r = raw.intField("row", -1)
            val c = raw.intField("column", -1)
            if (r < 0 || c < 0) return@forEach
            val type = raw.stringField("type")
            val inputType = raw.stringField("input_type")
            val opts = (raw["options"] as? JsonArray)?.let {
                parseOptions(JsonObject(mapOf("options" to it)))
            }.orEmpty()
            val isHeader = raw.boolField("is_header") || (type == "cell/attachment" && inputType.isBlank() && opts.isEmpty())
            val isInput = !isHeader && (type == "cell/input" || inputType.isNotBlank() || opts.isNotEmpty())
            val contentTextParts = mutableListOf<String>()
            var imgUrl = ""
            var imgDesc = ""
            (raw["content"] as? JsonArray)?.forEach { partEl ->
                val part = partEl as? JsonObject ?: return@forEach
                val pType = part.stringField("type")
                when {
                    pType.startsWith("content/math") || part.stringField("atomic_type") == "math" -> {
                        parseMathContent(part.stringField("content").ifBlank { part.stringField("text") })
                            .takeIf { it.isNotBlank() }?.let(contentTextParts::add)
                    }
                    atomicMediaType(part) == "image" -> if (imgUrl.isBlank()) {
                        imgUrl = cdzAbsoluteUrl(part.stringField("relative_url").ifBlank { part.stringField("preview_url") })
                        imgDesc = part.stringField("description")
                    }
                    else -> part.stringField("text").takeIf { it.isNotBlank() }?.let(contentTextParts::add)
                }
            }
            val finalText = contentTextParts.joinToString("\n").ifBlank { raw.stringField("text") }
            val spans = parseTextSpans(finalText, raw["text_styles"] as? JsonArray)
            cells["$r:$c"] = DigitalGridCell(
                row = r,
                column = c,
                isHeader = isHeader,
                isInput = isInput,
                inputType = inputType,
                text = finalText,
                textSpans = spans,
                imageUrl = imgUrl,
                imageDescription = imgDesc,
                options = opts
            )
            rowSet += r
            colSet += c
        }
        return if (cells.isEmpty()) null else DigitalGridSchema(rowSet.sorted(), colSet.sorted(), cells)
    }

    private fun parseGapTextInputs(answer: JsonObject): List<DigitalBlankSlot> {
        val positions = answer["text_position"] as? JsonArray ?: return emptyList()
        return positions.mapNotNull { el ->
            val pos = el as? JsonObject ?: return@mapNotNull null
            val posId = pos.stringField("position_id")
            val textId = pos.stringField("text_id")
            val charPos = pos.intField("position", -1)
            val hint = listOf("hint", "description", "label", "placeholder", "comment", "word", "prompt", "text")
                .firstNotNullOfOrNull { k -> pos.stringField(k).takeIf(String::isNotBlank) }
                ?.let(::decodeHtmlEntities)
                .orEmpty()
            if (posId.isBlank() || textId.isBlank()) null
            else DigitalBlankSlot(id = posId, placeholder = "ответ", textId = textId, position = charPos, hint = hint)
        }
    }

    private fun parseInlineChoices(answer: JsonObject, rawType: String): List<DigitalBlankSlot> {
        val positions = answer["text_position"] as? JsonArray ?: return emptyList()
        val shared = if (rawType == "answer/gap/match/text" || rawType == "answer/text/line_highlighting/match") {
            parseOptions(answer)
        } else {
            emptyList()
        }
        return positions.mapNotNull { el ->
            val pos = el as? JsonObject ?: return@mapNotNull null
            val posId = pos.stringField("position_id")
            val textId = pos.stringField("text_id")
            val charPos = pos.intField("position", -1)
            val opts = parseOptions(pos).ifEmpty { shared }
            if (posId.isBlank() || textId.isBlank() || opts.isEmpty()) null
            else DigitalBlankSlot(
                id = posId,
                placeholder = "выбрать",
                choices = opts.map { it.text.ifBlank { it.description.ifBlank { it.id } } },
                choiceIds = opts.map { it.id },
                textId = textId,
                position = charPos
            )
        }
    }

    /**
     * Serializes a [DigitalAnswer] into exact МЭШ `webtests/exam/rest/secure/challenge/task/answer`
     * JSON format, or returns `null` if the answer is empty or question type is unsupported.
     */
    fun serializeAnswer(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        if (!answer.isProvided()) return null
        val type = question.meshAnswerType.ifBlank {
            when (question.type) {
                DigitalQuestionType.SINGLE_CHOICE -> "answer/single"
                DigitalQuestionType.MULTI_CHOICE -> "answer/multiple"
                DigitalQuestionType.NUMERIC_INPUT -> "answer/number"
                DigitalQuestionType.MATH_EXPRESSION -> "answer/number/interval"
                DigitalQuestionType.TEXT_INPUT -> "answer/string"
                DigitalQuestionType.MATCHING -> "answer/match"
                DigitalQuestionType.ORDERING -> if (question.orderGroups.isNotEmpty()) "answer/order/multiple" else "answer/order"
                DigitalQuestionType.GROUPS -> "answer/groups"
                DigitalQuestionType.TABLE_INPUT -> "answer/table"
                DigitalQuestionType.GRID_INPUT -> "answer/grid"
                DigitalQuestionType.FILL_BLANKS -> "answer/gap/text/input"
                DigitalQuestionType.INLINE_CHOICE -> "answer/inline/choice/single"
                else -> ""
            }
        }
        if (type.isBlank()) return null

        return when (type) {
            "answer/gap/match/background/image" ->
                app.schoolflow.digital.engine.CdzTypeRegistry.default.serialize(question, answer)
            "answer/single" -> {
                val id = (answer as? DigitalAnswer.SingleChoice)?.optionId?.takeIf { it.isNotBlank() } ?: return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("id", id)
                }
            }
            "answer/multiple" -> {
                val ids = (answer as? DigitalAnswer.MultiChoice)?.optionIds?.filter { it.isNotBlank() }.orEmpty()
                if (ids.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                }
            }
            "answer/number" -> {
                val raw = (answer as? DigitalAnswer.Numeric)?.rawValue ?: (answer as? DigitalAnswer.Text)?.value ?: return null
                val num = DigitalAssignmentValidator.parseLocalizedDouble(raw)?.takeIf { it.isFinite() } ?: return null
                val prim = if (num % 1.0 == 0.0) JsonPrimitive(num.toLong()) else JsonPrimitive(num)
                buildJsonObject {
                    put("@answer_type", type)
                    put("number", buildJsonArray { add(prim) })
                }
            }
            "answer/number/interval" -> {
                val txt = (answer as? DigitalAnswer.MathExpr)?.expression?.trim()
                    ?: (answer as? DigitalAnswer.Text)?.value?.trim()
                    ?: return null
                if (txt.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("number", txt)
                }
            }
            "answer/free" -> {
                val txt = (answer as? DigitalAnswer.Text)?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("string", txt)
                    put("files", JsonArray(emptyList()))
                }
            }
            "answer/string/multiple" -> {
                val txt = (answer as? DigitalAnswer.Text)?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("answers", buildJsonArray {
                        add(buildJsonObject {
                            put("id", UUID.randomUUID().toString())
                            put("strings", buildJsonArray { add(JsonPrimitive(txt)) })
                            put("num", 0)
                            put("group", 0)
                        })
                    })
                    put("case_sensitive", false)
                    put("with_order", false)
                }
            }
            "answer/string" -> {
                val txt = (answer as? DigitalAnswer.Text)?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("string", buildJsonArray { add(JsonPrimitive(txt)) })
                    put("caseSensitive", false)
                }
            }
            "answer/match" -> {
                val pairs = (answer as? DigitalAnswer.Matching)?.pairs.orEmpty()
                if (pairs.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("match", buildJsonObject {
                        pairs.forEach { (src, dst) ->
                            if (src.isNotBlank() && dst.isNotBlank()) {
                                put(src, buildJsonArray { add(JsonPrimitive(dst)) })
                            }
                        }
                    })
                }
            }
            "answer/order" -> {
                val ids = (answer as? DigitalAnswer.Ordering)?.orderedIds?.filter { it.isNotBlank() }.orEmpty()
                if (ids.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("ids_order", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                }
            }
            "answer/order/multiple" -> {
                val grouped = (answer as? DigitalAnswer.OrderMultiple)?.groupedOrderedIds.orEmpty()
                if (grouped.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("grouped_options", buildJsonArray {
                        grouped.forEach { (gId, ids) ->
                            if (ids.isNotEmpty()) {
                                add(buildJsonObject {
                                    put("order_group_id", gId)
                                    put("ids_order", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
                                })
                            }
                        }
                    })
                }
            }
            "answer/groups" -> {
                val groups = (answer as? DigitalAnswer.Groups)?.assignments.orEmpty()
                val nonEmpty = groups.filterValues { it.isNotEmpty() }
                if (nonEmpty.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("groups", buildJsonArray {
                        nonEmpty.forEach { (gId, optIds) ->
                            add(buildJsonObject {
                                put("group_id", gId)
                                put("options_ids", buildJsonArray { optIds.forEach { add(JsonPrimitive(it)) } })
                            })
                        }
                    })
                }
            }
            "answer/table" -> {
                val values = (answer as? DigitalAnswer.TableCells)?.values?.filterValues { it.isNotBlank() }.orEmpty()
                if (values.isEmpty()) return null
                val groupedRows = sortedMapOf<Int, MutableMap<Int, String>>()
                values.forEach { (key, text) ->
                    val r = key.substringBefore(':').toIntOrNull() ?: return@forEach
                    val c = key.substringAfter(':').toIntOrNull() ?: return@forEach
                    groupedRows.getOrPut(r) { sortedMapOf() }[c] = text
                }
                if (groupedRows.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("cells", buildJsonObject {
                        groupedRows.forEach { (r, rowMap) ->
                            put(r.toString(), buildJsonObject {
                                rowMap.forEach { (c, text) ->
                                    put(c.toString(), buildJsonArray { add(JsonPrimitive(text)) })
                                }
                            })
                        }
                    })
                }
            }
            "answer/grid" -> {
                val values = (answer as? DigitalAnswer.GridCells)?.values.orEmpty()
                val entries = values.entries
                    .mapNotNull { (key, value) ->
                        if (value.optionIds.isEmpty() && value.manual.isBlank()) return@mapNotNull null
                        val r = key.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
                        val c = key.substringAfter(':').toIntOrNull() ?: return@mapNotNull null
                        Triple(r, c, value)
                    }
                    .sortedWith(compareBy({ it.first }, { it.second }))
                if (entries.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("cells", buildJsonArray {
                        entries.forEach { (r, c, value) ->
                            val cellSchema = question.gridSchema?.cellAt(r, c)
                            val multi = cellSchema?.isMultiple == true
                            val inputType = cellSchema?.inputType?.takeIf { it.isNotBlank() } ?: when {
                                multi -> "cell-input/multi-select"
                                value.optionIds.isNotEmpty() -> "cell-input/single-select"
                                else -> "cell-input/manual-input"
                            }
                            add(buildJsonObject {
                                put("input_type", inputType)
                                put("row", r)
                                put("column", c)
                                if (value.optionIds.isNotEmpty()) {
                                    if (multi) {
                                        put("option_ids", buildJsonArray { value.optionIds.forEach { add(JsonPrimitive(it)) } })
                                    } else {
                                        put("option_id", value.optionIds.first())
                                    }
                                }
                                if (value.manual.isNotBlank()) put("answer", value.manual)
                            })
                        }
                    })
                }
            }
            "answer/gap/text/input" -> {
                val vals = (answer as? DigitalAnswer.FillBlanks)?.values.orEmpty()
                val arr = question.blankSlots.mapNotNull { slot ->
                    val v = vals[slot.id]?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    buildJsonObject {
                        put("text_id", slot.textId)
                        put("position_id", slot.id)
                        put("input_strings", buildJsonArray { add(JsonPrimitive(v)) })
                    }
                }
                if (arr.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("text_input_answer", JsonArray(arr))
                }
            }
            "answer/inline/choice/single", "answer/gap/match/text", "answer/text/line_highlighting/match" -> {
                val vals = (answer as? DigitalAnswer.FillBlanks)?.values.orEmpty()
                val arr = question.blankSlots.mapNotNull { slot ->
                    val selectedId = vals[slot.id]?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    buildJsonObject {
                        put("text_id", slot.textId)
                        put("position_id", slot.id)
                        put("id", selectedId)
                    }
                }
                if (arr.isEmpty()) return null
                buildJsonObject {
                    put("@answer_type", type)
                    put("text_position_answer", JsonArray(arr))
                }
            }
            else -> null
        }
    }

    /** Restores a previously server-saved `user_answer` JSON back into typed [DigitalAnswer]. */
    fun deserializeAnswer(question: DigitalQuestion, payload: JsonObject?): DigitalAnswer? {
        if (payload == null || payload.isEmpty()) return null
        return when (question.meshAnswerType.ifBlank { payload.stringField("@answer_type") }) {
            "answer/gap/match/background/image" ->
                app.schoolflow.digital.engine.CdzTypeRegistry.default.deserialize(question, payload)
            "answer/single" -> payload.stringField("id").takeIf { it.isNotBlank() }?.let(DigitalAnswer::SingleChoice)
            "answer/multiple" -> {
                val ids = (payload["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }?.toSet().orEmpty()
                if (ids.isEmpty()) null else DigitalAnswer.MultiChoice(ids)
            }
            "answer/number" -> {
                val num = (payload["number"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: payload.stringField("number")
                num.takeIf { it.isNotBlank() }?.let(DigitalAnswer::Numeric)
            }
            "answer/number/interval" -> payload.stringField("number").takeIf { it.isNotBlank() }?.let(DigitalAnswer::MathExpr)
            "answer/free" -> payload.stringField("string").takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            "answer/string" -> {
                val txt = (payload["string"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: payload.stringField("string")
                txt.takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            }
            "answer/string/multiple" -> {
                val parts = (payload["answers"] as? JsonArray).orEmpty().mapNotNull { el ->
                    val strings = (el as? JsonObject)?.get("strings") as? JsonArray ?: return@mapNotNull null
                    strings.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                }
                parts.joinToString("; ").takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            }
            "answer/match" -> {
                val matchObj = payload["match"] as? JsonObject ?: return null
                val map = linkedMapOf<String, String>()
                matchObj.forEach { (k, v) ->
                    val target = (v as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    if (k.isNotBlank() && target.isNotBlank()) map[k] = target
                }
                if (map.isEmpty()) null else DigitalAnswer.Matching(map)
            }
            "answer/order" -> {
                val ids = (payload["ids_order"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
                if (ids.isEmpty()) null else DigitalAnswer.Ordering(ids)
            }
            "answer/order/multiple" -> {
                val map = linkedMapOf<String, List<String>>()
                (payload["grouped_options"] as? JsonArray)?.forEach { gEl ->
                    val g = gEl as? JsonObject ?: return@forEach
                    val gId = g.stringField("order_group_id")
                    val ids = (g["ids_order"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
                    if (gId.isNotBlank() && ids.isNotEmpty()) map[gId] = ids
                }
                if (map.isEmpty()) null else DigitalAnswer.OrderMultiple(map)
            }
            "answer/groups" -> {
                val map = linkedMapOf<String, Set<String>>()
                (payload["groups"] as? JsonArray)?.forEach { gEl ->
                    val g = gEl as? JsonObject ?: return@forEach
                    val gId = g.stringField("group_id")
                    val ids = (g["options_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }?.toSet().orEmpty()
                    if (ids.isNotEmpty()) map[gId] = ids
                }
                if (map.isEmpty()) null else DigitalAnswer.Groups(map)
            }
            "answer/table" -> {
                val cells = payload["cells"] as? JsonObject ?: return null
                val map = linkedMapOf<String, String>()
                cells.forEach { (rKey, rEl) ->
                    val rowObj = rEl as? JsonObject ?: return@forEach
                    rowObj.forEach { (cKey, vEl) ->
                        val text = extractCellText(vEl)
                        if (text.isNotBlank()) map["$rKey:$cKey"] = text
                    }
                }
                if (map.isEmpty()) null else DigitalAnswer.TableCells(map)
            }
            "answer/grid" -> {
                val cells = payload["cells"] as? JsonArray ?: return null
                val map = linkedMapOf<String, DigitalGridCellValue>()
                cells.forEach { el ->
                    val c = el as? JsonObject ?: return@forEach
                    val row = c.intField("row", -1)
                    val col = c.intField("column", -1)
                    if (row < 0 || col < 0) return@forEach
                    val optIds = linkedSetOf<String>()
                    c.stringField("option_id").takeIf { it.isNotBlank() }?.let(optIds::add)
                    (c["option_ids"] as? JsonArray)?.forEach { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let(optIds::add) }
                    (c["ids"] as? JsonArray)?.forEach { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)?.let(optIds::add) }
                    val manual = extractCellText(c["answer"])
                    if (optIds.isNotEmpty() || manual.isNotBlank()) {
                        map["$row:$col"] = DigitalGridCellValue(optIds.toList(), manual)
                    }
                }
                if (map.isEmpty()) null else DigitalAnswer.GridCells(map)
            }
            "answer/gap/text/input" -> {
                val map = linkedMapOf<String, String>()
                (payload["text_input_answer"] as? JsonArray)?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val posId = obj.stringField("position_id")
                    val valStr = (obj["input_strings"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?: obj.stringField("string")
                    if (posId.isNotBlank() && valStr.isNotBlank()) map[posId] = valStr
                }
                if (map.isEmpty()) null else DigitalAnswer.FillBlanks(map)
            }
            "answer/inline/choice/single", "answer/gap/match/text", "answer/text/line_highlighting/match" -> {
                val map = linkedMapOf<String, String>()
                (payload["text_position_answer"] as? JsonArray)?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val posId = obj.stringField("position_id")
                    val optId = obj.stringField("id")
                    if (posId.isNotBlank() && optId.isNotBlank()) map[posId] = optId
                }
                if (map.isEmpty()) null else DigitalAnswer.FillBlanks(map)
            }
            else -> null
        }
    }

    /** Parses official `attempt/{id}/result` strictly from server values without local score synthesis. */
    fun parseOfficialAttemptResult(
        challengeId: String,
        attemptId: Long,
        resultJson: JsonObject
    ): DigitalOfficialAttemptSummary {
        val info = resultJson["attempt_info"] as? JsonObject
        val gotScore = info?.doubleField("got_score")?.takeIf { it >= 0.0 }
        val maxScore = info?.doubleField("max_score")?.takeIf { it >= 0.0 }
        val durationMs = info?.longField("time_duration", -1L)?.takeIf { it > 0L }
        val completedAt = info?.stringField("complete_attempt")?.take(19)?.replace('T', ' ')?.takeIf { it.isNotBlank() }

        data class IndexedResultTask(val gOrder: Int, val gIdx: Int, val tOrder: Int, val tIdx: Int, val obj: JsonObject)
        val indexed = mutableListOf<IndexedResultTask>()
        (resultJson["results"] as? JsonArray)?.forEachIndexed { gIdx, gEl ->
            val group = gEl as? JsonObject ?: return@forEachIndexed
            val gOrder = group.intField("test_group_num", gIdx)
            (group["challenge_tasks"] as? JsonArray)?.forEachIndexed { tIdx, tEl ->
                val task = tEl as? JsonObject ?: return@forEachIndexed
                if (task.longField("id") > 0L) {
                    indexed += IndexedResultTask(gOrder, gIdx, task.intField("task_order", tIdx), tIdx, task)
                }
            }
        }
        val tasks = indexed
            .sortedWith(compareBy({ it.gOrder }, { it.gIdx }, { it.tOrder }, { it.tIdx }))
            .mapIndexed { idx, item ->
                val task = item.obj
                val answerObj = task["answer"] as? JsonObject ?: JsonObject(emptyMap())
                val userAnsObj = task["user_answer"] as? JsonObject
                val feedbackObj = task["answer_feedback"] as? JsonObject
                val type = answerObj.stringField("answer.type").ifBlank { answerObj.stringField("type") }
                val status = feedbackObj?.stringField("correctness")?.takeIf { it.isNotBlank() }
                    ?: task.stringField("status")
                val awaiting = status.equals("AWAIT_FOR_REVIEW", ignoreCase = true) ||
                    task.stringField("status").equals("AWAIT_FOR_REVIEW", ignoreCase = true)
                val (prompt, _, _) = parseQuestionElements(task["question_elements"] as? JsonArray ?: JsonArray(emptyList()))
                val correctObj = visibleCorrectAnswer(answerObj, feedbackObj)
                DigitalOfficialTaskResult(
                    taskId = task.longField("id"),
                    number = idx + 1,
                    promptPreview = prompt.take(140),
                    status = status,
                    scoreText = formatScore(task.doubleField("score"), task.doubleField("max_score")),
                    awaitingReview = awaiting,
                    userAnswerText = formatAnswerSummary(userAnsObj, answerObj, type),
                    correctAnswerText = formatAnswerSummary(correctObj, answerObj, type),
                    feedbackText = extractFeedbackText(feedbackObj)
                )
            }

        return DigitalOfficialAttemptSummary(
            challengeId = challengeId,
            attemptId = attemptId,
            scoreText = formatScore(gotScore, maxScore),
            gotScore = gotScore,
            maxScore = maxScore,
            durationText = formatDuration(durationMs),
            completedAt = completedAt,
            attemptNum = info?.intField("attempt_num", 0)?.takeIf { it > 0 },
            amountCorrect = info?.intFieldOrNull("amount_correct_answer"),
            amountPartiallyCorrect = info?.intFieldOrNull("amount_partially_correct_answer"),
            amountWrong = info?.intFieldOrNull("amount_wrong_answer"),
            amountMissed = info?.intFieldOrNull("amount_missed_answer"),
            amountWaiting = info?.intFieldOrNull("amount_waiting_review_answer"),
            tasks = tasks
        )
    }

    fun parseHistoryEntries(historyJson: JsonObject): List<DigitalHistoryEntry> {
        val arr = historyJson["attempts"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.longField("attempt_id").takeIf { it > 0L } ?: obj.longField("id")
            if (id <= 0L) null else DigitalHistoryEntry(
                attemptId = id,
                attemptNumber = obj.intField("attempt_num", 0),
                startedAt = obj.stringField("start_attempt").take(19).replace('T', ' '),
                completedAt = obj.stringField("complete_attempt").take(19).replace('T', ' '),
                score = obj.doubleField("got_score")?.takeIf { it >= 0.0 },
                maxScore = obj.doubleField("max_score")?.takeIf { it >= 0.0 }
            )
        }
    }

    internal fun visibleCorrectAnswer(answer: JsonObject, feedback: JsonObject?): JsonObject? {
        if (feedback?.boolField("hideCorrectAnswer") == true || feedback?.boolField("hide_correct_answer") == true) {
            return null
        }
        val candidates = listOfNotNull(
            feedback?.get("correct_answer") as? JsonObject,
            feedback?.get("correctAnswer") as? JsonObject,
            feedback?.get("right_answer") as? JsonObject,
            feedback?.get("answer") as? JsonObject,
            answer["reference_right_answer"] as? JsonObject,
            answer["right_answer"] as? JsonObject,
            answer["correct_answer"] as? JsonObject,
            answer["correctAnswer"] as? JsonObject
        )
        return candidates.firstOrNull(::hasVisibleAnswer)
    }

    internal fun hasVisibleAnswer(answer: JsonObject?): Boolean {
        if (answer == null || answer.isEmpty()) return false
        return answerKeys.any { key ->
            val value = answer[key] ?: return@any false
            when (value) {
                is JsonNull -> false
                is JsonArray -> value.isNotEmpty()
                is JsonObject -> value.isNotEmpty()
                is JsonPrimitive -> (value.isString || value.doubleOrNull != null) && value.content.isNotBlank()
            }
        }
    }

    private fun formatAnswerSummary(payload: JsonObject?, answer: JsonObject, type: String): String {
        if (payload == null || payload.isEmpty()) return ""
        val options = parseOptions(answer)
        val optionMap = options.mapIndexed { index, option ->
            option.id to option.text.ifBlank { option.description }.ifBlank {
                if (option.imageUrl.isNotBlank()) "Изображение ${index + 1}" else ""
            }
        }.toMap()
        app.schoolflow.digital.engine.CdzTypeRegistry.default
            .formatResultSummary(type, payload, optionMap)?.let { return it }
        when (type) {
            "answer/gap/match/background/image" -> {
                val pairs = (payload["position_answer"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .groupBy { it.stringField("position_id") }
                return (answer["image_gaps_positions"] as? JsonArray).orEmpty().mapIndexedNotNull { i, el ->
                    val position = (el as? JsonObject)?.stringField("position_id") ?: return@mapIndexedNotNull null
                    val labels = pairs[position].orEmpty().mapNotNull { pair ->
                        optionMap[pair.stringField("option_id")]?.takeIf(String::isNotBlank)
                    }
                    if (labels.isNotEmpty()) "Область ${i + 1} → ${labels.joinToString(", ")}" else null
                }.joinToString("\n")
            }
            "answer/gap/text/input" -> {
                val vals = collectKeyStrings(payload, "input_strings") + collectKeyStrings(payload, "value")
                if (vals.isNotEmpty()) return vals.distinct().joinToString(", ")
            }
            "answer/number", "answer/number/interval", "answer/string", "answer/free", "answer/string/multiple" -> {
                val vals = listOf("number", "string", "value", "text", "strings", "answers", "answer")
                    .flatMap { collectKeyStrings(payload, it) }
                if (vals.isNotEmpty()) return vals.distinct().joinToString(", ")
            }
        }
        val texts = collectTexts(payload)
        return texts.joinToString(", ")
    }

    private fun extractFeedbackText(feedback: JsonObject?): String {
        if (feedback == null) return ""
        val statuses = setOf("CORRECT", "INCORRECT", "PARTIALLY_CORRECT", "AWAIT_FOR_REVIEW")
        return listOf("comment", "teacher_comment", "feedback", "message", "description", "text")
            .mapNotNull { feedback.stringField(it).takeIf(String::isNotBlank) }
            .filterNot { it.uppercase(Locale.ROOT) in statuses }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .joinToString("\n")
    }

    fun formatScore(score: Double?, maxScore: Double?): String? {
        val got = score?.takeIf { it >= 0.0 } ?: return null
        val max = maxScore?.takeIf { it >= 0.0 }
        return if (max != null) "${formatNum(got)}/${formatNum(max)}" else formatNum(got)
    }

    private fun formatNum(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else String.format(Locale.US, "%.1f", value)

    private fun formatDuration(millis: Long?): String? {
        val sec = ((millis ?: return null) / 1000L).coerceAtLeast(0L)
        if (sec <= 0L) return null
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /**
     * UTF-16 block boundaries for inline gap tasks where `text_styles.position` is relative
     * to each `text_block_index` between gaps (MIT: mesh_expressive).
     */
    internal fun inlineTextBlockStarts(textLength: Int, positions: Iterable<Int>): List<Int> {
        val starts = mutableListOf(0)
        positions.asSequence()
            .filter { it in 0..textLength }
            .sorted()
            .forEach { pos -> if (starts.last() != pos) starts += pos }
        if (starts.last() != textLength) starts += textLength
        return starts
    }

    fun parseTextSpans(text: String, styles: JsonArray?, blockStarts: List<Int>? = null): List<DigitalTextSpan> {
        if (text.isEmpty() || styles == null) return emptyList()
        val blocks = blockStarts?.takeIf { it.size >= 2 && it.first() == 0 && it.last() == text.length }
        val result = mutableListOf<DigitalTextSpan>()
        styles.forEach { el ->
            val st = el as? JsonObject ?: return@forEach
            val rawStart = st.intField("position", -1)
            if (rawStart < 0) return@forEach
            val blockIdx = st.intField("text_block_index", -1)
            val pair = if (blockIdx >= 0 && blocks != null && blockIdx < blocks.lastIndex) {
                val bStart = blocks[blockIdx]
                val bEnd = blocks[blockIdx + 1]
                val s = bStart + rawStart
                val e = bStart + rawStart + st.intField("offset", 0)
                if (s in bStart..bEnd && e >= s) s to e.coerceAtMost(bEnd) else null
            } else {
                if (st.containsKey("text_block_index") && blockIdx > 0) null
                else rawStart to (rawStart + st.intField("offset", 0))
            } ?: return@forEach
            var s = pair.first.coerceIn(0, text.length)
            var e = pair.second.coerceAtLeast(s).coerceIn(0, text.length)
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (s >= e) return@forEach
            val tokens = linkedSetOf<String>()
            val cEl = st["content"]
            if (cEl is JsonArray) {
                cEl.forEach { tok ->
                    (tok as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                        ?.uppercase(Locale.ROOT)?.let(tokens::add)
                }
            } else if (cEl is JsonPrimitive) {
                cEl.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                    ?.uppercase(Locale.ROOT)?.let(tokens::add)
            }
            if (tokens.isNotEmpty()) result += DigitalTextSpan(s, e, tokens)
        }
        return result
    }

    fun parseMathContent(raw: String?): String {
        var text = raw?.trim().orEmpty()
        if (text.isBlank()) return ""
        val frac = Regex("""\\[dt]?frac\s*\{([^{}]*)\}\s*\{([^{}]*)\}""")
        repeat(3) { text = frac.replace(text) { "${it.groupValues[1]}/${it.groupValues[2]}" } }
        text = Regex("""\\sqrt\s*\{([^{}]*)\}""").replace(text) { "√(${it.groupValues[1]})" }
        val wrapper = Regex("""\\(?:text|textrm|textbf|textit|mathrm|mathbf|mathit|mathsf|mathcal|operatorname|ce|pu|overline|underline|vec|hat|bar|widetilde)\s*\{([^{}]*)\}""")
        repeat(3) { text = wrapper.replace(text) { it.groupValues[1] } }
        text = text
            .replace(Regex("""\\(?:qquad|quad)\b"""), " ")
            .replace(Regex("""\\(?:limits|nolimits|displaystyle|textstyle|scriptstyle|scriptscriptstyle)\b"""), "")
            .replace(Regex("""\\(?:left|right)\."""), "")
            .replace(Regex("""\\(?:left|right|big|Big|bigg|Bigg)\b"""), "")
            .replace(Regex("""\\[,;!]"""), " ")
            .replace("\\ ", " ")
        mathSymbols.forEach { (cmd, sym) -> text = text.replace(cmd, sym) }
        text = Regex("""\\([A-Za-z]+)""").replace(text) { mathSymbols["\\${it.groupValues[1]}"] ?: it.groupValues[1] }

        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '_' || ch == '^') {
                val sup = ch == '^'
                val next = text.getOrNull(i + 1) ?: break
                val (body, end) = when {
                    next == '{' -> readGroup(text, i + 1)
                    next == '\\' -> {
                        val m = Regex("""^\\[A-Za-z]+""").find(text.substring(i + 1))
                        val v = m?.value.orEmpty()
                        v to if (m == null) i + 2 else i + 1 + v.length
                    }
                    else -> next.toString() to (i + 2)
                }
                val table = if (sup) mathSuperscript else mathSubscript
                body.forEach { out.append(table[it] ?: it) }
                i = end
            } else if (ch == '{' || ch == '}') {
                i++
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString().replace(Regex("""\s+"""), " ").trim()
    }

    fun cdzAbsoluteUrl(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isBlank()) return ""
        if (value.startsWith("//")) return "https:$value"
        if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) return value
        return "$EOM_BASE/${value.trimStart('/')}"
    }

    internal fun atomicMediaType(block: JsonObject): String {
        val type = block.stringField("type").lowercase(Locale.ROOT)
        val atomic = block.stringField("atomic_type").lowercase(Locale.ROOT)
        val contentType = block.stringField("content_type").lowercase(Locale.ROOT)
        val url = block.stringField("file_url").ifBlank { block.stringField("relative_url") }
            .ifBlank { block.stringField("preview_url") }.ifBlank { block.stringField("url") }
        val lowerUrl = url.substringBefore('?').lowercase(Locale.ROOT)
        return when {
            contentType.startsWith("image") -> "image"
            contentType.startsWith("video") -> "video"
            contentType.startsWith("audio") -> "audio"
            atomic in setOf("sound", "audio") || type in setOf("content/sound", "content/audio") ||
                lowerUrl.endsWith(".mp3") || lowerUrl.endsWith(".m4a") || lowerUrl.endsWith(".ogg") ||
                lowerUrl.endsWith(".wav") || lowerUrl.contains("/audio/") -> "audio"
            atomic == "video" || type == "content/video" ||
                lowerUrl.endsWith(".mp4") || lowerUrl.endsWith(".webm") || lowerUrl.endsWith(".m3u8") ||
                lowerUrl.endsWith(".mov") || lowerUrl.contains("/video/") -> "video"
            atomic == "image" || type == "content/image" ||
                lowerUrl.endsWith(".png") || lowerUrl.endsWith(".jpg") || lowerUrl.endsWith(".jpeg") ||
                lowerUrl.endsWith(".webp") || lowerUrl.endsWith(".gif") || lowerUrl.endsWith(".svg") -> "image"
            type == "content/atomic" && atomic.isBlank() && url.isNotBlank() -> "image"
            else -> ""
        }
    }

    private fun findTable(answer: JsonObject): JsonObject? {
        (answer["table"] as? JsonObject)?.let { return it }
        (answer["options"] as? JsonArray)?.forEach { opt ->
            val content = (opt as? JsonObject)?.get("content") as? JsonArray ?: return@forEach
            content.forEach { part ->
                ((part as? JsonObject)?.get("table") as? JsonObject)?.let { return it }
            }
        }
        return null
    }

    private val safeHtmlTagRegex = Regex("""(?i)<(/?(?:p|div|span|b|strong|i|em|u|sub|sup)(?:\s+[^>]*)?|br\s*/?)>""")
    private val htmlEntityRegex = Regex("""&(?:#x[0-9A-Fa-f]{1,6}|#\d{1,7}|[A-Za-z]{2,8});""")
    private val namedEntities = mapOf(
        "&nbsp;" to " ",
        "&amp;" to "&",
        "&lt;" to "<",
        "&gt;" to ">",
        "&quot;" to "\"",
        "&apos;" to "'",
        "&ndash;" to "–",
        "&mdash;" to "—",
        "&laquo;" to "«",
        "&raquo;" to "»",
        "&hellip;" to "…",
        "&minus;" to "−",
        "&times;" to "×",
        "&divide;" to "÷",
        "&le;" to "≤",
        "&ge;" to "≥",
        "&ne;" to "≠",
        "&plusmn;" to "±",
        "&rsquo;" to "'",
        "&lsquo;" to "'",
        "&rdquo;" to "”",
        "&ldquo;" to "“"
    )

    internal fun decodeHtmlEntitiesAndSafeTags(raw: String): String =
        decodeHtmlEntitiesWithOffsetMap(raw).first

    /**
     * Decodes HTML entities and known inline formatting tags while preserving an exact
     * UTF-16 index mapping from `raw[0..raw.length]` to `decoded[0..decoded.length]`.
     * Never strips math comparisons like `x < 5`.
     */
    internal fun decodeHtmlEntitiesWithOffsetMap(raw: String): Pair<String, IntArray> {
        if (raw.isEmpty() || ('&' !in raw && '<' !in raw)) {
            return raw to IntArray(raw.length + 1) { it }
        }
        val out = StringBuilder(raw.length)
        val map = IntArray(raw.length + 1)
        var i = 0
        while (i < raw.length) {
            map[i] = out.length
            val ch = raw[i]
            if (ch == '<') {
                val m = safeHtmlTagRegex.matchAt(raw, i)
                if (m != null) {
                    val tag = m.value.lowercase(Locale.ROOT)
                    val replacement = when {
                        tag.startsWith("<br") || tag == "</p>" || tag == "</div>" -> "\n"
                        else -> ""
                    }
                    val end = m.range.last + 1
                    for (k in i until end) map[k] = out.length
                    out.append(replacement)
                    i = end
                    continue
                }
            } else if (ch == '&') {
                val m = htmlEntityRegex.matchAt(raw, i)
                if (m != null) {
                    val token = m.value
                    val replacement = resolveHtmlEntity(token)
                    if (replacement != null) {
                        val end = m.range.last + 1
                        for (k in i until end) map[k] = out.length
                        out.append(replacement)
                        i = end
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }
        map[raw.length] = out.length
        return out.toString() to map
    }

    private fun resolveHtmlEntity(token: String): String? {
        namedEntities[token]?.let { return it }
        if (token.startsWith("&#x", ignoreCase = true) && token.endsWith(";")) {
            return token.substring(3, token.length - 1).toIntOrNull(16)
                ?.takeIf { Character.isValidCodePoint(it) }
                ?.let { String(Character.toChars(it)) }
        }
        if (token.startsWith("&#") && token.endsWith(";")) {
            return token.substring(2, token.length - 1).toIntOrNull()
                ?.takeIf { Character.isValidCodePoint(it) }
                ?.let { String(Character.toChars(it)) }
        }
        return null
    }

    fun decodeHtmlEntities(raw: String): String =
        decodeHtmlEntitiesWithOffsetMap(raw).first

    private fun extractCellText(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonArray -> el.mapNotNull { extractCellText(it).takeIf(String::isNotBlank) }.joinToString("\n")
        is JsonObject -> {
            val type = el.stringField("type")
            if (type.startsWith("content/math") || el.stringField("atomic_type") == "math") {
                parseMathContent(decodeHtmlEntities(el.stringField("content").ifBlank { el.stringField("text") }))
            } else {
                val inner = (el["content"] as? JsonArray)?.let(::extractCellText).orEmpty()
                inner.ifBlank { extractCellText(el["text"]) }
            }
        }
        is JsonPrimitive -> decodeHtmlEntities(el.contentOrNull.orEmpty())
    }.trim()

    private fun collectKeyStrings(el: JsonElement?, targetKey: String): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: JsonElement?) {
            when (node) {
                is JsonArray -> node.forEach(::walk)
                is JsonObject -> node.forEach { (k, v) ->
                    if (k == targetKey) collectPrims(v, out)
                    walk(v)
                }
                else -> Unit
            }
        }
        walk(el)
        return out.map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    private fun collectPrims(node: JsonElement?, out: MutableList<String>) {
        when (node) {
            is JsonPrimitive -> if (node.isString || node.doubleOrNull != null) out += node.content
            is JsonArray -> node.forEach { collectPrims(it, out) }
            is JsonObject -> node.values.forEach { collectPrims(it, out) }
            else -> Unit
        }
    }

    private fun collectTexts(node: JsonElement?): List<String> {
        val out = mutableListOf<String>()
        fun walk(el: JsonElement?) {
            when (el) {
                is JsonArray -> el.forEach(::walk)
                is JsonObject -> {
                    textKeys.forEach { key ->
                        (el[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(out::add)
                    }
                    el.forEach { (k, v) -> if (k !in textKeys) walk(v) }
                }
                else -> Unit
            }
        }
        walk(node)
        return out.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase(Locale.ROOT) }.take(40)
    }

    private fun readGroup(text: String, open: Int): Pair<String, Int> {
        var depth = 0
        val sb = StringBuilder()
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '{' -> {
                    if (depth > 0) sb.append('{')
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0) return sb.toString() to (i + 1)
                    if (depth > 0) sb.append('}')
                }
                else -> sb.append(text[i])
            }
            i++
        }
        return sb.toString() to text.length
    }

    private fun JsonObject.stringField(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.stringFieldRaw(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.intField(key: String, default: Int = 0): Int =
        (get(key) as? JsonPrimitive)?.intOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: default

    private fun JsonObject.intFieldOrNull(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.longField(key: String, default: Long = 0L): Long =
        (get(key) as? JsonPrimitive)?.longOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: default

    private fun JsonObject.doubleField(key: String): Double? =
        (get(key) as? JsonPrimitive)?.doubleOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    private fun JsonObject.boolField(key: String): Boolean =
        (get(key) as? JsonPrimitive)?.booleanOrNull == true
}
