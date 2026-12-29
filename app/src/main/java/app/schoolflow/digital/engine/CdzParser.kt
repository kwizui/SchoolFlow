package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalTextSpan
import app.schoolflow.digital.MeshCdzParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

sealed interface CdzParseResult {
    data class Success(
        val attemptId: Long,
        val questions: List<CdzQuestion>,
        val unsupportedRawTypes: Set<String>
    ) : CdzParseResult

    data class Empty(
        val attemptId: Long,
        val reason: String
    ) : CdzParseResult

    data class Failure(
        val error: CdzError
    ) : CdzParseResult
}

/**
 * Structured parser for Universal CDZ Engine.
 * - Delegates per-type parsing, validation, and deserialization to [CdzTypeRegistry].
 * - Preserves embedded `content/table` blocks inside `question_elements` (previously dropped).
 * - Handles optional/missing fields and unknown formats gracefully without crashing.
 * - Records unknown raw types and anomalies into redacted [CdzDiagnostics].
 */
class CdzParser(
    private val registry: CdzTypeRegistry = CdzTypeRegistry.default
) {
    fun parseAttempt(
        attemptJson: JsonObject,
        fallbackLaunchUrl: String = "",
        assignmentId: String? = null
    ): CdzParseResult {
        val attemptId = MeshCdzParser.extractAttemptId(attemptJson)
        val groups = attemptJson["challenge_test_groups"] as? JsonArray
            ?: return CdzParseResult.Empty(attemptId, "Ответ МЭШ не содержит групп заданий.")
        if (groups.isEmpty()) {
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.PARSER,
                code = "EMPTY_GROUPS",
                detail = "challenge_test_groups is empty",
                assignmentId = assignmentId
            )
            return CdzParseResult.Empty(attemptId, "В задании нет интерактивных вопросов.")
        }

        val parsed = parseAttemptQuestions(attemptJson, fallbackLaunchUrl, assignmentId)
        if (parsed.isEmpty()) {
            return CdzParseResult.Empty(attemptId, "В попытке ЦДЗ нет доступных заданий.")
        }
        val unsupported = parsed
            .filter { it.category == CdzQuestionCategory.UNKNOWN && it.externalMeta.rawAnswerType.isNotBlank() }
            .mapTo(linkedSetOf()) { it.externalMeta.rawAnswerType }
        val allTypes = parsed.map { it.externalMeta.rawAnswerType.ifBlank { it.category.name } }.distinct()
        CdzDiagnostics.record(
            stage = CdzDiagnosticStage.PARSER,
            code = "PARSED_ATTEMPT",
            detail = "q=${parsed.size} unsupported=${unsupported.size} types=${allTypes.joinToString(",")}",
            assignmentId = assignmentId
        )
        if (unsupported.isNotEmpty()) {
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.PARSER,
                code = "UNKNOWN_TYPES",
                detail = "types=${unsupported.joinToString(",")}",
                assignmentId = assignmentId
            )
        }
        return CdzParseResult.Success(
            attemptId = attemptId,
            questions = parsed,
            unsupportedRawTypes = unsupported
        )
    }

    fun parseAttemptQuestions(
        attemptJson: JsonObject,
        fallbackLaunchUrl: String = "",
        assignmentId: String? = null
    ): List<CdzQuestion> {
        val groups = attemptJson["challenge_test_groups"] as? JsonArray ?: return emptyList()
        data class IndexedTask(
            val groupOrder: Int,
            val groupIdx: Int,
            val taskOrder: Int,
            val taskIdx: Int,
            val obj: JsonObject
        )
        val indexed = mutableListOf<IndexedTask>()
        groups.forEachIndexed { gIdx, gEl ->
            val group = gEl as? JsonObject ?: return@forEachIndexed
            val gOrder = group.intField("test_group_num", gIdx)
            val tasks = group["challenge_tasks"] as? JsonArray ?: return@forEachIndexed
            tasks.forEachIndexed { tIdx, tEl ->
                val task = tEl as? JsonObject ?: return@forEachIndexed
                if (task.longField("id") > 0L) {
                    indexed += IndexedTask(gOrder, gIdx, task.intField("task_order", tIdx), tIdx, task)
                }
            }
        }
        return indexed
            .sortedWith(compareBy({ it.groupOrder }, { it.groupIdx }, { it.taskOrder }, { it.taskIdx }))
            .mapIndexed { idx, entry ->
                parseSingleTask(
                    index = idx,
                    task = entry.obj,
                    groupNum = entry.groupOrder,
                    taskOrder = entry.taskOrder,
                    fallbackLaunchUrl = fallbackLaunchUrl,
                    assignmentId = assignmentId
                )
            }
    }

    fun parseAttemptTasksLegacy(attemptJson: JsonObject, fallbackLaunchUrl: String = ""): List<DigitalQuestion> =
        parseAttemptQuestions(attemptJson, fallbackLaunchUrl).map { it.toLegacyQuestion() }

    private fun parseSingleTask(
        index: Int,
        task: JsonObject,
        groupNum: Int,
        taskOrder: Int,
        fallbackLaunchUrl: String,
        assignmentId: String?
    ): CdzQuestion {
        val taskId = task.longField("id")
        val answerObj = task["answer"] as? JsonObject ?: JsonObject(emptyMap())
        val rawAnswerType = answerObj.str("answer.type").ifBlank { answerObj.str("type") }
        val qElements = task["question_elements"] as? JsonArray ?: JsonArray(emptyList())
        val parsedElements = parseQuestionElementsRich(qElements)

        val promptEntry = parsedElements.textEntries.firstOrNull()
        val promptText = promptEntry?.decodedCleanText.orEmpty()
        var resolvedPromptSpans = promptEntry?.spans.orEmpty()
        val parsedOptions = MeshCdzParser.parseOptions(answerObj)

        val handler = registry.handlerForRawType(rawAnswerType)
        val details = handler?.parseDetails(
            CdzParseContext(
                rawAnswerType = rawAnswerType,
                answerObj = answerObj,
                parsedOptions = parsedOptions
            )
        ) ?: CdzParsedQuestionDetails(options = parsedOptions, forceUnsupported = true)

        val resolvedCategory = if (handler == null || details.forceUnsupported) {
            CdzQuestionCategory.UNKNOWN
        } else {
            handler.category
        }
        val supportLevel = if (resolvedCategory == CdzQuestionCategory.UNKNOWN) {
            CdzFormatSupportLevel.UNSUPPORTED
        } else {
            handler?.supportLevel ?: CdzFormatSupportLevel.UNSUPPORTED
        }

        if (handler == null && rawAnswerType.isNotBlank()) {
            CdzDiagnostics.record(
                stage = CdzDiagnosticStage.TYPE_REGISTRY,
                code = "UNREGISTERED_TYPE",
                detail = rawAnswerType,
                assignmentId = assignmentId,
                emitToLogcat = false
            )
        }

        var blankTemplate = ""
        var blankTemplateReplacesPrompt = true
        val consumedTextEntryIndices = mutableSetOf<Int>()
        if (handler?.isInlineGapType == true &&
            details.blankSlots.isNotEmpty() &&
            parsedElements.textEntries.isNotEmpty()
        ) {
            val entries = parsedElements.textEntries
            val anyExplicitTextId = entries.any { it.textId.isNotBlank() }
            val slotsByEntry = linkedMapOf<Int, MutableList<app.schoolflow.digital.DigitalBlankSlot>>()
            details.blankSlots.forEach { slot ->
                val targetIdx = resolveTargetTextEntryIndex(entries, slot, anyExplicitTextId)
                if (targetIdx != null) {
                    slotsByEntry.getOrPut(targetIdx) { mutableListOf() }.add(slot)
                }
            }
            if (slotsByEntry.isNotEmpty()) {
                val templates = mutableListOf<String>()
                slotsByEntry.entries.sortedBy { it.key }.forEach { (entryIdx, entrySlots) ->
                    val entry = entries[entryIdx]
                    val built = MeshCdzParser.buildBlankTemplateForRawText(entry.rawText, entrySlots)
                    if (built.isNotBlank()) {
                        templates += built
                        consumedTextEntryIndices += entryIdx
                        if (entryIdx == 0) {
                            val blockStarts = MeshCdzParser.inlineTextBlockStarts(
                                entry.rawText.length,
                                entrySlots.map { it.position }
                            )
                            val rawSpans = MeshCdzParser.parseTextSpans(entry.rawText, entry.styles, blockStarts)
                            resolvedPromptSpans = MeshCdzParser.remapSpansAfterDecodeAndTrim(entry.rawText, rawSpans)
                        }
                    }
                }
                if (templates.isNotEmpty()) {
                    blankTemplate = templates.joinToString("\n\n")
                    blankTemplateReplacesPrompt = 0 in consumedTextEntryIndices
                }
            }
        }

        val contents = parsedElements.orderedBlocks.mapNotNull { item ->
            when (item) {
                is ParsedBlockItem.Text -> {
                    if (item.entryIndex == 0 || item.entryIndex in consumedTextEntryIndices) null
                    else CdzContent.Text(item.entry.decodedCleanText, item.entry.spans)
                }
                is ParsedBlockItem.Other -> item.content
            }
        }

        val question = CdzQuestion(
            id = "mesh-task:$taskId",
            index = index,
            category = resolvedCategory,
            supportLevel = supportLevel,
            required = task.str("required").let { it != "false" },
            prompt = promptText.ifBlank { "Задание ${index + 1}" },
            promptSpans = resolvedPromptSpans,
            contents = contents + listOfNotNull(details.backgroundImage),
            options = details.options,
            matchingPairs = details.matchingPairs,
            matchingSources = details.matchingSources,
            matchingTargets = details.matchingTargets,
            orderingItems = details.orderingItems,
            orderGroups = details.orderGroups,
            groupHeaders = details.groupHeaders,
            tableSchema = details.tableSchema,
            gridSchema = details.gridSchema,
            blankTemplate = blankTemplate,
            blankSlots = details.blankSlots,
            blankTemplateReplacesPrompt = blankTemplateReplacesPrompt,
            externalMeta = CdzExternalMeta(
                provider = "mesh",
                meshTaskId = taskId,
                meshGroupNum = groupNum,
                meshOrder = taskOrder,
                rawAnswerType = rawAnswerType,
                officialUrl = fallbackLaunchUrl
            )
        )
        val serverAnswer = (task["user_answer"] as? JsonObject)?.let { payload ->
            registry.deserialize(question.toLegacyQuestion(), payload)
        }
        return question.copy(serverSavedAnswer = serverAnswer?.takeIf { it != app.schoolflow.digital.DigitalAnswer.Empty })
    }

    /** Parses `question_elements` into rich entries INCLUDING embedded `content/table` blocks. */
    fun parseQuestionElementsLegacy(elements: JsonArray): Triple<String, List<DigitalTextSpan>, List<DigitalContentBlock>> {
        val rich = parseQuestionElementsRich(elements)
        val first = rich.textEntries.firstOrNull()
        val rest = rich.orderedBlocks.mapNotNull { item ->
            when (item) {
                is ParsedBlockItem.Text -> if (item.entryIndex == 0) null
                else DigitalContentBlock.TextBlock(item.entry.decodedCleanText, item.entry.spans)
                is ParsedBlockItem.Other -> item.content.toLegacyBlock()
            }
        }
        return Triple(first?.decodedCleanText.orEmpty(), first?.spans.orEmpty(), rest)
    }

    private data class ParsedTextEntry(
        val textId: String,
        val rawText: String,
        val styles: JsonArray?,
        val decodedCleanText: String,
        val spans: List<DigitalTextSpan>
    )

    private sealed interface ParsedBlockItem {
        data class Text(val entryIndex: Int, val entry: ParsedTextEntry) : ParsedBlockItem
        data class Other(val content: CdzContent) : ParsedBlockItem
    }

    private data class ParsedQuestionElements(
        val textEntries: List<ParsedTextEntry>,
        val orderedBlocks: List<ParsedBlockItem>
    )

    private fun resolveTargetTextEntryIndex(
        entries: List<ParsedTextEntry>,
        slot: app.schoolflow.digital.DigitalBlankSlot,
        anyExplicitTextId: Boolean
    ): Int? {
        if (entries.isEmpty() || slot.position < 0) return null
        if (slot.textId.isNotBlank()) {
            val exactIdx = entries.indexOfFirst { it.textId == slot.textId }
            if (exactIdx >= 0) {
                return exactIdx.takeIf { slot.position <= entries[it].rawText.length }
            }
            if (!anyExplicitTextId && entries.size == 1 && slot.position <= entries[0].rawText.length) {
                return 0
            }
            return null
        }
        val fitting = entries.indices.filter { slot.position <= entries[it].rawText.length }
        return fitting.singleOrNull()
    }

    private fun parseQuestionElementsRich(elements: JsonArray): ParsedQuestionElements {
        val textEntries = mutableListOf<ParsedTextEntry>()
        val ordered = mutableListOf<ParsedBlockItem>()

        fun pushText(textId: String, raw: String, styles: JsonArray?) {
            val (decoded, _) = MeshCdzParser.decodeHtmlEntitiesWithOffsetMap(raw)
            val clean = decoded.trim()
            if (clean.isBlank()) return
            val spans = MeshCdzParser.remapSpansAfterDecodeAndTrim(raw, MeshCdzParser.parseTextSpans(raw, styles))
            val entry = ParsedTextEntry(textId, raw, styles, clean, spans)
            val idx = textEntries.size
            textEntries += entry
            ordered += ParsedBlockItem.Text(idx, entry)
        }

        fun pushTable(block: JsonObject): Boolean {
            val tableObj = (block["table"] as? JsonObject) ?: block.takeIf { it["cells"] is JsonObject }
                ?: return false
            val rawCells = tableObj["cells"] as? JsonObject ?: return false
            var rows = tableObj.intField("rows", 0)
            var cols = tableObj.intField("columns", 0)
            rawCells.forEach { (rKey, rEl) ->
                val r = rKey.toIntOrNull() ?: return@forEach
                rows = maxOf(rows, r + 1)
                (rEl as? JsonObject)?.keys?.forEach { cKey ->
                    cKey.toIntOrNull()?.let { cols = maxOf(cols, it + 1) }
                }
            }
            if (rows <= 0 || cols <= 0) return false
            val matrix = (0 until rows).map { r ->
                val rowObj = rawCells[r.toString()] as? JsonObject
                (0 until cols).map { c ->
                    extractTableCellText(rowObj?.get(c.toString()))
                }
            }
            val hasColumnHeaders = tableObj["columnHeaders"]?.toString() == "true" ||
                tableObj.str("columnHeaders").equals("true", true)
            val headers = if (hasColumnHeaders && matrix.isNotEmpty()) matrix.first() else List(cols) { "" }
            val bodyRows = if (hasColumnHeaders && matrix.size > 1) matrix.drop(1) else if (hasColumnHeaders) emptyList() else matrix
            ordered += ParsedBlockItem.Other(CdzContent.Table(headers, bodyRows))
            return true
        }

        fun pushAtomic(block: JsonObject) {
            when (MeshCdzParser.atomicMediaType(block)) {
                "image" -> {
                    val url = MeshCdzParser.cdzAbsoluteUrl(
                        block.str("relative_url").ifBlank { block.str("preview_url") }.ifBlank { block.str("url") }
                    )
                    if (url.isNotBlank()) {
                        ordered += ParsedBlockItem.Other(
                            CdzContent.Image(
                                url = url,
                                caption = block.str("description"),
                                altText = block.str("description").ifBlank { block.str("title") }
                            )
                        )
                    }
                }
                "audio" -> {
                    val url = MeshCdzParser.cdzAbsoluteUrl(
                        block.str("file_url").ifBlank { block.str("audio_url") }.ifBlank { block.str("relative_url") }
                    )
                    val matId = block.str("atomic_id").ifBlank { block.str("material_id") }
                    ordered += ParsedBlockItem.Other(
                        CdzContent.Audio(
                            url = url,
                            title = block.str("description").ifBlank { block.str("title") }.ifBlank { "Аудиоматериал" },
                            materialId = matId
                        )
                    )
                }
                "video" -> {
                    val url = MeshCdzParser.cdzAbsoluteUrl(
                        block.str("file_url").ifBlank { block.str("video_url") }.ifBlank { block.str("relative_url") }
                    )
                    val matId = block.str("atomic_id").ifBlank { block.str("material_id") }
                    ordered += ParsedBlockItem.Other(
                        CdzContent.Video(
                            url = url,
                            title = block.str("description").ifBlank { block.str("title") }.ifBlank { "Видеоматериал" },
                            materialId = matId
                        )
                    )
                }
            }
        }

        elements.forEach { el ->
            val block = el as? JsonObject ?: return@forEach
            val blockTextId = block.str("text_id").ifBlank { block.str("id") }
            val type = block.str("type").lowercase(Locale.ROOT)
            if (type == "content/atomic") {
                pushAtomic(block)
                return@forEach
            }
            if (type.startsWith("content/table") || block["table"] is JsonObject) {
                if (pushTable(block)) return@forEach
            }
            if (type.startsWith("content/math") || block.str("atomic_type").equals("math", true)) {
                val latex = block.str("content").ifBlank { block.str("text") }
                if (latex.isNotBlank()) ordered += ParsedBlockItem.Other(CdzContent.Formula(latex))
                return@forEach
            }
            if (type == "content/iframe" || type == "content/embed" || type == "iframe" || type == "embed") {
                val src = MeshCdzParser.cdzAbsoluteUrl(
                    block.str("src").ifBlank { block.str("url") }.ifBlank { block.str("link") }
                )
                if (src.isNotBlank() && app.schoolflow.digital.DigitalAssignmentValidator.isSafeHttpsUrl(src)) {
                    ordered += ParsedBlockItem.Other(
                        CdzContent.Link(
                            title = block.str("title").ifBlank { block.str("description") }.ifBlank { "Интерактивный фрейм" },
                            url = src,
                            note = "Встроенный модуль"
                        )
                    )
                }
                return@forEach
            }
            if (type == "content/html" || type == "html") {
                val rawHtml = block.strRaw("html").ifBlank { block.strRaw("content") }.ifBlank { block.strRaw("text") }
                val iframeSrc = Regex("""(?is)<iframe[^>]+src\s*=\s*["']([^"']+)["']""").find(rawHtml)?.groupValues?.getOrNull(1)
                if (!iframeSrc.isNullOrBlank()) {
                    val abs = MeshCdzParser.cdzAbsoluteUrl(iframeSrc)
                    if (app.schoolflow.digital.DigitalAssignmentValidator.isSafeHttpsUrl(abs)) {
                        ordered += ParsedBlockItem.Other(
                            CdzContent.Link("Интерактивный фрейм", abs, "Встроенный модуль")
                        )
                    }
                }
                val plain = MeshCdzParser.decodeHtmlEntities(rawHtml.replace(Regex("""(?is)<[^>]+>"""), " "))
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                if (plain.isNotBlank()) pushText(blockTextId, plain, null)
                return@forEach
            }
            val text = block.strRaw("text")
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
                    val partType = part.str("type").lowercase(Locale.ROOT)
                    val partId = part.str("text_id").ifBlank { part.str("id") }
                    when {
                        partType.startsWith("content/table") || part["table"] is JsonObject -> {
                            flushInline()
                            pushTable(part)
                        }
                        partType.startsWith("content/math") || part.str("atomic_type").equals("math", true) -> {
                            flushInline()
                            val latex = part.str("content").ifBlank { part.str("text") }
                            if (latex.isNotBlank()) ordered += ParsedBlockItem.Other(CdzContent.Formula(latex))
                        }
                        MeshCdzParser.atomicMediaType(part).isNotBlank() -> {
                            flushInline()
                            pushAtomic(part)
                        }
                        partType.startsWith("content/text") || part.strRaw("text").isNotBlank() -> {
                            val pText = part.strRaw("text")
                            val pStyles = part["text_styles"] as? JsonArray
                            if (partId.isNotBlank() && partId != inlineId && hasInlineParts) {
                                flushInline()
                            }
                            if (!hasInlineParts) {
                                inlineId = partId.ifBlank { blockTextId }
                                inlineStyles = pStyles
                                hasInlineParts = true
                            } else if (pStyles != null) {
                                flushInline()
                                inlineId = partId.ifBlank { blockTextId }
                                inlineStyles = pStyles
                                hasInlineParts = true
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

    private fun extractTableCellText(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonArray -> el.mapNotNull { extractTableCellText(it).takeIf(String::isNotBlank) }.joinToString("\n")
        is JsonObject -> {
            val type = el.str("type")
            if (type.startsWith("content/math", true) || el.str("atomic_type").equals("math", true)) {
                MeshCdzParser.parseMathContent(
                    MeshCdzParser.decodeHtmlEntities(el.str("content").ifBlank { el.str("text") })
                )
            } else {
                val inner = (el["content"] as? JsonArray)?.let(::extractTableCellText).orEmpty()
                inner.ifBlank { extractTableCellText(el["text"]) }
            }
        }
        is JsonPrimitive -> MeshCdzParser.decodeHtmlEntities(el.contentOrNull.orEmpty())
    }.trim()

    private fun JsonObject.str(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.strRaw(key: String): String =
        (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.intField(key: String, default: Int = 0): Int =
        (get(key) as? JsonPrimitive)?.intOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: default

    private fun JsonObject.longField(key: String, default: Long = 0L): Long =
        (get(key) as? JsonPrimitive)?.longOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: default

    companion object {
        val default: CdzParser = CdzParser()
    }
}
