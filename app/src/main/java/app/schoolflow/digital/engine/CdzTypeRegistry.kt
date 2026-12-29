package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignmentValidator
import app.schoolflow.digital.DigitalBlankSlot
import app.schoolflow.digital.DigitalGridSchema
import app.schoolflow.digital.DigitalImagePosition
import app.schoolflow.digital.DigitalMatchingPair
import app.schoolflow.digital.DigitalOrderGroup
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionOption
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalTableSchema
import app.schoolflow.digital.FormatValidationResult
import app.schoolflow.digital.MeshCdzParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/** Context passed into each [CdzQuestionTypeHandler] during structured parsing. */
data class CdzParseContext(
    val rawAnswerType: String,
    val answerObj: JsonObject,
    val parsedOptions: List<DigitalQuestionOption>
)

/** Parsed type-specific payload produced by a handler before normalization. */
data class CdzParsedQuestionDetails(
    val backgroundImage: CdzContent.Image? = null,
    val options: List<DigitalQuestionOption> = emptyList(),
    val matchingSources: List<DigitalQuestionOption> = emptyList(),
    val matchingTargets: List<DigitalQuestionOption> = emptyList(),
    val matchingPairs: List<DigitalMatchingPair> = emptyList(),
    val orderingItems: List<DigitalQuestionOption> = emptyList(),
    val orderGroups: List<DigitalOrderGroup> = emptyList(),
    val groupHeaders: List<DigitalQuestionOption> = emptyList(),
    val tableSchema: DigitalTableSchema? = null,
    val gridSchema: DigitalGridSchema? = null,
    val blankSlots: List<DigitalBlankSlot> = emptyList(),
    val forceUnsupported: Boolean = false
)

/**
 * Modular contract for a single CDZ question type.
 * Adding a new format requires implementing this interface and registering it in [CdzTypeRegistry]
 * — without modifying existing switch blocks across the engine.
 */
interface CdzQuestionTypeHandler {
    val id: String
    val category: CdzQuestionCategory
    val legacyType: DigitalQuestionType
    val rawTypeIds: Set<String>
    val supportLevel: CdzFormatSupportLevel
    val isInlineGapType: Boolean get() = false

    fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails =
        CdzParsedQuestionDetails(options = context.parsedOptions)

    fun isSupportedInteractive(question: DigitalQuestion): Boolean

    fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult

    fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? = null

    fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? = null

    fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? = null
}

/**
 * Extensible registry eliminating giant duplicated `when (type)` switches across parsing,
 * capability checking, validation, serialization, deserialization, and result formatting.
 */
class CdzTypeRegistry private constructor(
    handlers: List<CdzQuestionTypeHandler>
) {
    private val byRawType: Map<String, CdzQuestionTypeHandler>
    private val byCategory: Map<CdzQuestionCategory, CdzQuestionTypeHandler>
    private val byLegacyType: Map<DigitalQuestionType, CdzQuestionTypeHandler>
    val allHandlers: List<CdzQuestionTypeHandler> = handlers.toList()

    init {
        val rawMap = linkedMapOf<String, CdzQuestionTypeHandler>()
        val catMap = linkedMapOf<CdzQuestionCategory, CdzQuestionTypeHandler>()
        val legMap = linkedMapOf<DigitalQuestionType, CdzQuestionTypeHandler>()
        handlers.forEach { handler ->
            handler.rawTypeIds.forEach { rawMap[it.trim().lowercase()] = handler }
            catMap.putIfAbsent(handler.category, handler)
            legMap.putIfAbsent(handler.legacyType, handler)
        }
        byRawType = rawMap
        byCategory = catMap
        byLegacyType = legMap
    }

    /** Returns a new registry with [handler] registered (immutable & thread-safe). */
    fun register(handler: CdzQuestionTypeHandler): CdzTypeRegistry =
        CdzTypeRegistry(listOf(handler) + allHandlers.filterNot { it.id == handler.id })

    fun handlerForRawType(rawType: String): CdzQuestionTypeHandler? =
        byRawType[rawType.trim().lowercase()]

    fun handlerForCategory(category: CdzQuestionCategory): CdzQuestionTypeHandler? =
        byCategory[category]

    fun handlerForQuestion(question: DigitalQuestion): CdzQuestionTypeHandler =
        handlerForRawType(question.meshAnswerType.ifBlank { question.rawTypeName })
            ?.takeIf { it.legacyType == question.type }
            ?: byLegacyType[question.type]
            ?: UnknownQuestionHandler

    fun mapCategory(rawType: String): CdzQuestionCategory =
        handlerForRawType(rawType)?.category ?: CdzQuestionCategory.UNKNOWN

    fun mapLegacyType(rawType: String): DigitalQuestionType =
        handlerForRawType(rawType)?.legacyType ?: DigitalQuestionType.UNSUPPORTED

    fun supportLevelForRawType(rawType: String): CdzFormatSupportLevel =
        handlerForRawType(rawType)?.supportLevel ?: CdzFormatSupportLevel.UNSUPPORTED

    fun isSupportedInteractive(question: DigitalQuestion): Boolean =
        handlerForQuestion(question).isSupportedInteractive(question)

    fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        if (answer is DigitalAnswer.Empty) {
            return FormatValidationResult(false, "Ответ не указан")
        }
        return handlerForQuestion(question).validate(question, answer)
    }

    fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        if (!isSupportedInteractive(question)) return null
        val handler = handlerForRawType(question.meshAnswerType)
            ?: handlerForQuestion(question)
        return handler.serialize(question, answer)
    }

    fun deserialize(question: DigitalQuestion, payload: JsonObject?): DigitalAnswer? {
        if (payload == null || payload.isEmpty()) return null
        val raw = question.meshAnswerType.ifBlank {
            (payload["@answer_type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        val handler = handlerForRawType(raw) ?: handlerForQuestion(question)
        return handler.deserialize(question, payload)
    }

    fun formatResultSummary(rawType: String, payload: JsonObject, optionMap: Map<String, String>): String? =
        handlerForRawType(rawType)?.formatResultSummary(payload, optionMap)

    companion object {
        val default: CdzTypeRegistry = CdzTypeRegistry(
            listOf(
                SingleChoiceHandler,
                MultiChoiceHandler,
                NumericInputHandler,
                MathExpressionHandler,
                TextInputHandler,
                MatchingHandler,
                OrderingHandler,
                GroupsHandler,
                ImageGapHandler,
                TableInputHandler,
                GridInputHandler,
                FillBlanksHandler,
                InlineChoiceHandler,
                CompoundHandler,
                InformationalHandler,
                UnknownQuestionHandler
            )
        )
    }
}

private fun JsonObject.str(key: String): String =
    (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

private fun JsonObject.intVal(key: String, default: Int = 0): Int =
    (get(key) as? JsonPrimitive)?.intOrNull ?: (get(key) as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: default

private object SingleChoiceHandler : CdzQuestionTypeHandler {
    override val id = "single_choice"
    override val category = CdzQuestionCategory.SINGLE_CHOICE
    override val legacyType = DigitalQuestionType.SINGLE_CHOICE
    override val rawTypeIds = setOf("answer/single")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = question.options.isNotEmpty()

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.SingleChoice
            ?: return FormatValidationResult(false, "Ожидается выбор одного варианта")
        val validIds = question.options.mapTo(hashSetOf()) { it.id }
        return if (a.optionId in validIds) FormatValidationResult(true)
        else FormatValidationResult(false, "Выбранный вариант отсутствует в вопросе")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val id = (answer as? DigitalAnswer.SingleChoice)?.optionId?.takeIf { it.isNotBlank() } ?: return null
        return buildJsonObject {
            put("@answer_type", "answer/single")
            put("id", id)
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? =
        payload.str("id").takeIf { it.isNotBlank() }?.let(DigitalAnswer::SingleChoice)

    override fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? =
        optionMap[payload.str("id")]?.takeIf { it.isNotBlank() }
}

private object MultiChoiceHandler : CdzQuestionTypeHandler {
    override val id = "multi_choice"
    override val category = CdzQuestionCategory.MULTI_CHOICE
    override val legacyType = DigitalQuestionType.MULTI_CHOICE
    override val rawTypeIds = setOf("answer/multiple")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = question.options.isNotEmpty()

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.MultiChoice
            ?: return FormatValidationResult(false, "Ожидается выбор нескольких вариантов")
        val validIds = question.options.mapTo(hashSetOf()) { it.id }
        return when {
            a.optionIds.isEmpty() -> FormatValidationResult(false, "Выберите хотя бы один вариант")
            a.optionIds.all { it in validIds } -> FormatValidationResult(true)
            else -> FormatValidationResult(false, "Один из выбранных вариантов недействителен")
        }
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val ids = (answer as? DigitalAnswer.MultiChoice)?.optionIds?.filter { it.isNotBlank() }.orEmpty()
        if (ids.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/multiple")
            put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val ids = (payload["ids"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            ?.toSet().orEmpty()
        return if (ids.isEmpty()) null else DigitalAnswer.MultiChoice(ids)
    }

    override fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? {
        val ids = (payload["ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return ids.mapNotNull { optionMap[it]?.takeIf(String::isNotBlank) }.distinct()
            .takeIf { it.isNotEmpty() }?.joinToString(", ")
    }
}

private object NumericInputHandler : CdzQuestionTypeHandler {
    override val id = "numeric_input"
    override val category = CdzQuestionCategory.NUMERIC_INPUT
    override val legacyType = DigitalQuestionType.NUMERIC_INPUT
    override val rawTypeIds = setOf("answer/number")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = true

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.Numeric
            ?: return FormatValidationResult(false, "Ожидается числовой ответ")
        val parsed = DigitalAssignmentValidator.parseLocalizedDouble(a.rawValue)
        return if (parsed != null && parsed.isFinite()) FormatValidationResult(true)
        else FormatValidationResult(false, "Введите корректное число (например, 3,5 или -12)")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val raw = (answer as? DigitalAnswer.Numeric)?.rawValue ?: (answer as? DigitalAnswer.Text)?.value ?: return null
        val num = DigitalAssignmentValidator.parseLocalizedDouble(raw)?.takeIf { it.isFinite() } ?: return null
        val prim = if (num % 1.0 == 0.0) JsonPrimitive(num.toLong()) else JsonPrimitive(num)
        return buildJsonObject {
            put("@answer_type", "answer/number")
            put("number", buildJsonArray { add(prim) })
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val num = (payload["number"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: payload.str("number")
        return num.takeIf { it.isNotBlank() }?.let(DigitalAnswer::Numeric)
    }
}

private object MathExpressionHandler : CdzQuestionTypeHandler {
    override val id = "math_expression"
    override val category = CdzQuestionCategory.MATH_EXPRESSION
    override val legacyType = DigitalQuestionType.MATH_EXPRESSION
    override val rawTypeIds = setOf("answer/number/interval")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = true

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.MathExpr
            ?: return FormatValidationResult(false, "Ожидается математическое выражение")
        val expr = a.expression.trim()
        return if (expr.isNotEmpty() && expr.length <= 200) FormatValidationResult(true)
        else FormatValidationResult(false, "Введите выражение (не более 200 символов)")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val txt = (answer as? DigitalAnswer.MathExpr)?.expression?.trim()
            ?: (answer as? DigitalAnswer.Text)?.value?.trim()
            ?: return null
        if (txt.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/number/interval")
            put("number", txt)
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? =
        payload.str("number").takeIf { it.isNotBlank() }?.let(DigitalAnswer::MathExpr)
}

private object TextInputHandler : CdzQuestionTypeHandler {
    override val id = "text_input"
    override val category = CdzQuestionCategory.TEXT_INPUT
    override val legacyType = DigitalQuestionType.TEXT_INPUT
    override val rawTypeIds = setOf("answer/string", "answer/string/multiple", "answer/free")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = true

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.Text
            ?: return FormatValidationResult(false, "Ожидается текстовый ответ")
        return if (a.value.trim().isNotEmpty()) FormatValidationResult(true)
        else FormatValidationResult(false, "Введите текстовый ответ")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val txt = (answer as? DigitalAnswer.Text)?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when (question.meshAnswerType) {
            "answer/free" -> buildJsonObject {
                put("@answer_type", "answer/free")
                put("string", txt)
                put("files", JsonArray(emptyList()))
            }
            "answer/string/multiple" -> buildJsonObject {
                put("@answer_type", "answer/string/multiple")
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
            else -> buildJsonObject {
                put("@answer_type", "answer/string")
                put("string", buildJsonArray { add(JsonPrimitive(txt)) })
                put("caseSensitive", false)
            }
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val rawType = question.meshAnswerType.ifBlank { payload.str("@answer_type") }
        return when (rawType) {
            "answer/free" -> payload.str("string").takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            "answer/string/multiple" -> {
                val parts = (payload["answers"] as? JsonArray).orEmpty().mapNotNull { el ->
                    val strings = (el as? JsonObject)?.get("strings") as? JsonArray ?: return@mapNotNull null
                    strings.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                }
                parts.joinToString("; ").takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            }
            else -> {
                val txt = (payload["string"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: payload.str("string")
                txt.takeIf { it.isNotBlank() }?.let(DigitalAnswer::Text)
            }
        }
    }
}

private object MatchingHandler : CdzQuestionTypeHandler {
    override val id = "matching"
    override val category = CdzQuestionCategory.MATCHING
    override val legacyType = DigitalQuestionType.MATCHING
    override val rawTypeIds = setOf("answer/match")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val opts = context.parsedOptions
        val explicitSources = opts.filter { it.isSource }
        val explicitTargets = opts.filterNot { it.isSource }
        val half = (opts.size + 1) / 2
        val sources = if (explicitSources.isNotEmpty() && explicitTargets.isNotEmpty()) explicitSources else opts.take(half)
        val targets = if (explicitSources.isNotEmpty() && explicitTargets.isNotEmpty()) explicitTargets else opts.drop(half)
        val maxLen = maxOf(sources.size, targets.size)
        val pairs = (0 until maxLen).mapNotNull { i ->
            val l = sources.getOrNull(i)
            val r = targets.getOrNull(i)
            if (l == null && r == null) null
            else DigitalMatchingPair(
                leftId = l?.id.orEmpty(),
                leftText = l?.let { opt ->
                    opt.text.ifBlank { opt.formula.orEmpty() }
                        .ifBlank { opt.description }
                        .ifBlank { if (opt.imageUrl.isNotBlank()) "Изображение ${i + 1}" else "" }
                }.orEmpty(),
                rightId = r?.id.orEmpty(),
                rightText = r?.let { opt ->
                    opt.text.ifBlank { opt.formula.orEmpty() }
                        .ifBlank { opt.description }
                        .ifBlank { if (opt.imageUrl.isNotBlank()) "Изображение ${i + 1}" else "" }
                }.orEmpty()
            )
        }
        return CdzParsedQuestionDetails(
            options = opts,
            matchingSources = sources,
            matchingTargets = targets,
            matchingPairs = pairs
        )
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean =
        question.matchingPairs.isNotEmpty() || (question.matchingSources.isNotEmpty() && question.matchingTargets.isNotEmpty())

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.Matching
            ?: return FormatValidationResult(false, "Ожидается сопоставление пар")
        val validLeft = if (question.matchingSources.isNotEmpty()) {
            question.matchingSources.mapTo(hashSetOf()) { it.id }
        } else {
            question.matchingPairs.mapNotNullTo(hashSetOf()) { it.leftId.takeIf(String::isNotBlank) }
        }
        val validRight = if (question.matchingTargets.isNotEmpty()) {
            question.matchingTargets.mapTo(hashSetOf()) { it.id }
        } else {
            question.matchingPairs.mapNotNullTo(hashSetOf()) { it.rightId.takeIf(String::isNotBlank) }
        }
        return when {
            a.pairs.size != validLeft.size -> FormatValidationResult(false, "Сопоставьте все пары (${a.pairs.size}/${validLeft.size})")
            a.pairs.keys.all { it in validLeft } && a.pairs.values.all { it in validRight } -> FormatValidationResult(true)
            else -> FormatValidationResult(false, "Часть выбранных соответствий отсутствует среди вариантов задания")
        }
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val pairs = (answer as? DigitalAnswer.Matching)?.pairs.orEmpty()
        if (pairs.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/match")
            put("match", buildJsonObject {
                pairs.forEach { (src, dst) ->
                    if (src.isNotBlank() && dst.isNotBlank()) {
                        put(src, buildJsonArray { add(JsonPrimitive(dst)) })
                    }
                }
            })
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val matchObj = payload["match"] as? JsonObject ?: return null
        val map = linkedMapOf<String, String>()
        matchObj.forEach { (k, v) ->
            val target = (v as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            if (k.isNotBlank() && target.isNotBlank()) map[k] = target
        }
        return if (map.isEmpty()) null else DigitalAnswer.Matching(map)
    }

    override fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? {
        val pairs = payload["match"] as? JsonObject ?: return null
        return pairs.mapNotNull { (source, targets) ->
            formatOptionList(optionMap[source], targets, optionMap)
        }.joinToString("\n").ifBlank { null }
    }
}

private fun formatOptionList(
    label: String?,
    ids: kotlinx.serialization.json.JsonElement?,
    options: Map<String, String>
): String? {
    if (label.isNullOrBlank()) return null
    val values = (ids as? JsonArray).orEmpty().mapNotNull {
        options[(it as? JsonPrimitive)?.contentOrNull]?.takeIf(String::isNotBlank)
    }
    return if (values.isEmpty()) null else "$label → ${values.joinToString(", ")}"
}

private object OrderingHandler : CdzQuestionTypeHandler {
    override val id = "ordering"
    override val category = CdzQuestionCategory.ORDERING
    override val legacyType = DigitalQuestionType.ORDERING
    override val rawTypeIds = setOf("answer/order", "answer/order/multiple")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        if (context.rawAnswerType == "answer/order/multiple") {
            val groups = (context.answerObj["group_options"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, gEl ->
                val g = gEl as? JsonObject ?: return@mapIndexedNotNull null
                val gId = g.str("order_group_id")
                val opts = MeshCdzParser.parseOptions(g)
                if (gId.isBlank() || opts.isEmpty()) null
                else DigitalOrderGroup(groupId = gId, label = "Цепочка ${idx + 1}", items = opts)
            }
            return CdzParsedQuestionDetails(
                options = context.parsedOptions,
                orderGroups = groups,
                forceUnsupported = groups.isEmpty()
            )
        }
        return CdzParsedQuestionDetails(options = context.parsedOptions, orderingItems = context.parsedOptions)
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean =
        question.orderingItems.isNotEmpty() || question.orderGroups.any { it.items.isNotEmpty() }

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        if (question.orderGroups.isNotEmpty()) {
            val a = answer as? DigitalAnswer.OrderMultiple
                ?: return FormatValidationResult(false, "Ожидается порядок для каждой цепочки")
            val allValid = question.orderGroups.all { group ->
                val expected = group.items.mapTo(hashSetOf()) { it.id }
                val provided = a.groupedOrderedIds[group.groupId].orEmpty()
                provided.size == expected.size && provided.toSet() == expected
            }
            return if (allValid) FormatValidationResult(true)
            else FormatValidationResult(false, "Укажите полный порядок во всех цепочках")
        }
        val a = answer as? DigitalAnswer.Ordering
            ?: return FormatValidationResult(false, "Ожидается упорядоченный список элементов")
        val validIds = question.orderingItems.mapTo(hashSetOf()) { it.id }
        return if (a.orderedIds.size == validIds.size && a.orderedIds.toSet() == validIds) {
            FormatValidationResult(true)
        } else {
            FormatValidationResult(false, "Порядок должен содержать каждый элемент ровно один раз")
        }
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        if (question.meshAnswerType == "answer/order/multiple" || question.orderGroups.isNotEmpty()) {
            val grouped = (answer as? DigitalAnswer.OrderMultiple)?.groupedOrderedIds.orEmpty()
            if (grouped.isEmpty()) return null
            return buildJsonObject {
                put("@answer_type", "answer/order/multiple")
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
        val ids = (answer as? DigitalAnswer.Ordering)?.orderedIds?.filter { it.isNotBlank() }.orEmpty()
        if (ids.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/order")
            put("ids_order", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        if (question.meshAnswerType == "answer/order/multiple" || payload.containsKey("grouped_options")) {
            val map = linkedMapOf<String, List<String>>()
            (payload["grouped_options"] as? JsonArray)?.forEach { gEl ->
                val g = gEl as? JsonObject ?: return@forEach
                val gId = g.str("order_group_id")
                val ids = (g["ids_order"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
                if (gId.isNotBlank() && ids.isNotEmpty()) map[gId] = ids
            }
            return if (map.isEmpty()) null else DigitalAnswer.OrderMultiple(map)
        }
        val ids = (payload["ids_order"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
        return if (ids.isEmpty()) null else DigitalAnswer.Ordering(ids)
    }

    override fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? {
        val ids = (payload["ids_order"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val texts = ids.mapNotNull { optionMap[it]?.takeIf(String::isNotBlank) }
        return if (texts.isNotEmpty()) texts.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n") else null
    }
}

private object GroupsHandler : CdzQuestionTypeHandler {
    override val id = "groups"
    override val category = CdzQuestionCategory.GROUPS
    override val legacyType = DigitalQuestionType.GROUPS
    override val rawTypeIds = setOf("answer/groups")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails = CdzParsedQuestionDetails(
        groupHeaders = context.parsedOptions.filter { it.isGroupHeader },
        options = context.parsedOptions.filterNot { it.isGroupHeader }
    )

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = question.options.isNotEmpty()

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.Groups
            ?: return FormatValidationResult(false, "Ожидается распределение элементов по группам")
        val validItems = question.options.mapTo(hashSetOf()) { it.id }
        val validGroups = question.groupHeaders.mapTo(hashSetOf()) { it.id }
        val assigned = a.assignments.values.flatten()
        return when {
            assigned.isEmpty() -> FormatValidationResult(false, "Распределите элементы по группам")
            !assigned.all { it in validItems } -> FormatValidationResult(false, "Неизвестный элемент в группе")
            validGroups.isNotEmpty() && !a.assignments.keys.all { it in validGroups } ->
                FormatValidationResult(false, "Неизвестная группа")
            else -> FormatValidationResult(true)
        }
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val nonEmpty = (answer as? DigitalAnswer.Groups)?.assignments?.filterValues { it.isNotEmpty() }.orEmpty()
        if (nonEmpty.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/groups")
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

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val map = linkedMapOf<String, Set<String>>()
        (payload["groups"] as? JsonArray)?.forEach { gEl ->
            val g = gEl as? JsonObject ?: return@forEach
            val gId = g.str("group_id")
            val ids = (g["options_ids"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }?.toSet().orEmpty()
            if (ids.isNotEmpty()) map[gId] = ids
        }
        return if (map.isEmpty()) null else DigitalAnswer.Groups(map)
    }

    override fun formatResultSummary(payload: JsonObject, optionMap: Map<String, String>): String? =
        (payload["groups"] as? JsonArray).orEmpty().mapNotNull { item ->
            val group = item as? JsonObject ?: return@mapNotNull null
            formatOptionList(optionMap[group.str("group_id")], group["options_ids"], optionMap)
        }.joinToString("\n").ifBlank { null }
}

/** Image positions have independent option sets, even when their labels are identical. */
private object ImageGapHandler : CdzQuestionTypeHandler {
    override val id = "image_gap_match"
    override val category = CdzQuestionCategory.GROUPS
    override val legacyType = DigitalQuestionType.GROUPS
    override val rawTypeIds = setOf("answer/gap/match/background/image")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val unsupported = CdzParsedQuestionDetails(forceUnsupported = true)
        val image = context.answerObj["background_image"] as? JsonObject ?: return unsupported
        val url = MeshCdzParser.cdzAbsoluteUrl(image.str("relative_url").ifBlank { image.str("preview_url") })
        if (!DigitalAssignmentValidator.isSafeHttpsUrl(url)) return unsupported
        val gaps = context.answerObj["image_gaps_positions"] as? JsonArray ?: return unsupported
        val options = context.parsedOptions.associateBy { it.id }
        val seen = mutableSetOf<String>()
        val headers = gaps.mapIndexed { index, el ->
            val gap = el as? JsonObject ?: return unsupported
            val id = gap.str("position_id")
            if (id.isBlank() || !seen.add(id)) return unsupported
            val coords = gap["coordinates"] as? JsonObject ?: return unsupported
            val x = coords.str("x_coordinate").toFloatOrNull()?.takeIf { it in 0f..100f } ?: return unsupported
            val y = coords.str("y_coordinate").toFloatOrNull()?.takeIf { it in 0f..100f } ?: return unsupported
            val ids = (gap["option_ids"] as? JsonArray).orEmpty().map {
                (it as? JsonPrimitive)?.contentOrNull ?: return unsupported
            }.distinct()
            if (ids.isEmpty() || ids.any { options[it]?.text.isNullOrBlank() }) return unsupported
            // In select mode match_max can be 1 even for multiple-choice checkboxes.
            val limit = when (gap.str("select_mode")) {
                "radio" -> 1
                "checkbox" -> ids.size
                else -> return unsupported
            }
            DigitalQuestionOption(
                id = id, text = "Область ${index + 1}", isGroupHeader = true,
                imagePosition = DigitalImagePosition(x, y, ids, limit)
            )
        }
        if (headers.isEmpty()) return unsupported
        return CdzParsedQuestionDetails(
            backgroundImage = CdzContent.Image(url, altText = image.str("description")),
            groupHeaders = headers, options = context.parsedOptions
        )
    }

    override fun isSupportedInteractive(question: DigitalQuestion) =
        question.groupHeaders.isNotEmpty() && question.groupHeaders.all { it.imagePosition != null }

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val selected = (answer as? DigitalAnswer.Groups)?.assignments.orEmpty()
        if (!isSupportedInteractive(question) || selected.keys != question.groupHeaders.map { it.id }.toSet()) {
            return FormatValidationResult(false, "Заполните все области изображения")
        }
        for (header in question.groupHeaders) {
            val position = requireNotNull(header.imagePosition)
            val ids = selected.getValue(header.id)
            if (ids.size !in 1..position.maxSelections || !position.optionIds.containsAll(ids)) {
                return FormatValidationResult(false, "Проверьте выбранные варианты для области изображения")
            }
        }
        return FormatValidationResult(true)
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        if (!validate(question, answer).isValid) return null
        val groups = (answer as DigitalAnswer.Groups).assignments
        return buildJsonObject {
            put("@answer_type", rawTypeIds.single())
            put("position_answer", buildJsonArray {
                for (header in question.groupHeaders) {
                    for (id in groups.getValue(header.id)) add(buildJsonObject {
                        put("position_id", header.id)
                        put("option_id", id)
                    })
                }
            })
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val positions = question.groupHeaders.associate { it.id to it.imagePosition }
        val groups = linkedMapOf<String, MutableSet<String>>()
        for (el in payload["position_answer"] as? JsonArray ?: return null) {
            val pair = el as? JsonObject ?: return null
            val id = pair.str("position_id")
            val option = pair.str("option_id")
            val position = positions[id] ?: return null
            if (option !in position.optionIds) return null
            val choices = groups.getOrPut(id) { linkedSetOf() }
            choices.add(option)
            if (choices.size > position.maxSelections) return null
        }
        return if (groups.isEmpty()) null else DigitalAnswer.Groups(groups)
    }
}

private object TableInputHandler : CdzQuestionTypeHandler {
    override val id = "table_input"
    override val category = CdzQuestionCategory.TABLE_INPUT
    override val legacyType = DigitalQuestionType.TABLE_INPUT
    override val rawTypeIds = setOf("answer/table")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val schema = MeshCdzParser.parseTable(context.answerObj)
        return CdzParsedQuestionDetails(
            options = context.parsedOptions,
            tableSchema = schema,
            forceUnsupported = schema == null
        )
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean =
        question.tableSchema?.inputCells?.isNotEmpty() == true

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.TableCells
            ?: return FormatValidationResult(false, "Ожидается заполнение ячеек таблицы")
        return if (a.values.values.any { it.isNotBlank() }) FormatValidationResult(true)
        else FormatValidationResult(false, "Заполните хотя бы одну ячейку таблицы")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val values = (answer as? DigitalAnswer.TableCells)?.values?.filterValues { it.isNotBlank() }.orEmpty()
        if (values.isEmpty()) return null
        val groupedRows = sortedMapOf<Int, MutableMap<Int, String>>()
        values.forEach { (key, text) ->
            val r = key.substringBefore(':').toIntOrNull() ?: return@forEach
            val c = key.substringAfter(':').toIntOrNull() ?: return@forEach
            groupedRows.getOrPut(r) { sortedMapOf() }[c] = text
        }
        if (groupedRows.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", "answer/table")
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

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? =
        MeshCdzParser.deserializeAnswer(question, payload)
}

private object GridInputHandler : CdzQuestionTypeHandler {
    override val id = "grid_input"
    override val category = CdzQuestionCategory.GRID_INPUT
    override val legacyType = DigitalQuestionType.GRID_INPUT
    override val rawTypeIds = setOf("answer/grid")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val schema = MeshCdzParser.parseGrid(context.answerObj)
        return CdzParsedQuestionDetails(
            options = context.parsedOptions,
            gridSchema = schema,
            forceUnsupported = schema == null
        )
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean =
        question.gridSchema?.cells?.values?.any { it.isInput } == true

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.GridCells
            ?: return FormatValidationResult(false, "Ожидается заполнение сетки")
        val anyFilled = a.values.values.any { it.optionIds.isNotEmpty() || it.manual.isNotBlank() }
        if (!anyFilled) return FormatValidationResult(false, "Заполните ячейки сетки")
        val schema = question.gridSchema
        if (schema != null) {
            val invalidOpt = a.values.any { (key, value) ->
                val cell = schema.cells[key]
                cell != null && cell.options.isNotEmpty() &&
                    !value.optionIds.all { oid -> cell.options.any { it.id == oid } }
            }
            if (invalidOpt) return FormatValidationResult(false, "Выбран недопустимый вариант в ячейке")
        }
        return FormatValidationResult(true)
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? =
        MeshCdzParser.serializeAnswer(question, answer)

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? =
        MeshCdzParser.deserializeAnswer(question, payload)
}

private object FillBlanksHandler : CdzQuestionTypeHandler {
    override val id = "fill_blanks"
    override val category = CdzQuestionCategory.FILL_BLANKS
    override val legacyType = DigitalQuestionType.FILL_BLANKS
    override val rawTypeIds = setOf("answer/gap/text/input")
    override val supportLevel = CdzFormatSupportLevel.PARTIAL
    override val isInlineGapType = true

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val positions = context.answerObj["text_position"] as? JsonArray ?: return CdzParsedQuestionDetails()
        val slots = positions.mapNotNull { el ->
            val pos = el as? JsonObject ?: return@mapNotNull null
            val posId = pos.str("position_id")
            val textId = pos.str("text_id")
            val charPos = pos.intVal("position", -1)
            val hint = listOf("hint", "description", "label", "placeholder", "comment", "word", "prompt", "text")
                .firstNotNullOfOrNull { k -> pos.str(k).takeIf(String::isNotBlank) }
                ?.let(MeshCdzParser::decodeHtmlEntities)
                .orEmpty()
            if (posId.isBlank() || textId.isBlank()) null
            else DigitalBlankSlot(id = posId, placeholder = "ответ", textId = textId, position = charPos, hint = hint)
        }
        return CdzParsedQuestionDetails(options = context.parsedOptions, blankSlots = slots)
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = question.blankSlots.isNotEmpty()

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.FillBlanks
            ?: return FormatValidationResult(false, "Ожидается заполнение пропусков")
        val allFilled = question.blankSlots.all { slot -> !a.values[slot.id].isNullOrBlank() }
        return if (allFilled) FormatValidationResult(true)
        else FormatValidationResult(false, "Заполните все пропуски")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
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
        return buildJsonObject {
            put("@answer_type", "answer/gap/text/input")
            put("text_input_answer", JsonArray(arr))
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val map = linkedMapOf<String, String>()
        (payload["text_input_answer"] as? JsonArray)?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val posId = obj.str("position_id")
            val valStr = (obj["input_strings"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?: obj.str("string")
            if (posId.isNotBlank() && valStr.isNotBlank()) map[posId] = valStr
        }
        return if (map.isEmpty()) null else DigitalAnswer.FillBlanks(map)
    }
}

private object InlineChoiceHandler : CdzQuestionTypeHandler {
    override val id = "inline_choice"
    override val category = CdzQuestionCategory.INLINE_CHOICE
    override val legacyType = DigitalQuestionType.INLINE_CHOICE
    override val rawTypeIds = setOf(
        "answer/inline/choice/single",
        "answer/gap/match/text",
        "answer/text/line_highlighting/match"
    )
    override val supportLevel = CdzFormatSupportLevel.PARTIAL
    override val isInlineGapType = true

    override fun parseDetails(context: CdzParseContext): CdzParsedQuestionDetails {
        val positions = context.answerObj["text_position"] as? JsonArray
            ?: return CdzParsedQuestionDetails(forceUnsupported = true)
        val shared = if (context.rawAnswerType == "answer/gap/match/text" ||
            context.rawAnswerType == "answer/text/line_highlighting/match"
        ) {
            context.parsedOptions
        } else {
            emptyList()
        }
        val slots = positions.mapNotNull { el ->
            val pos = el as? JsonObject ?: return@mapNotNull null
            val posId = pos.str("position_id")
            val textId = pos.str("text_id")
            val charPos = pos.intVal("position", -1)
            val opts = MeshCdzParser.parseOptions(pos).ifEmpty { shared }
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
        return CdzParsedQuestionDetails(
            options = context.parsedOptions,
            blankSlots = slots,
            forceUnsupported = slots.isEmpty()
        )
    }

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = question.blankSlots.isNotEmpty()

    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult {
        val a = answer as? DigitalAnswer.FillBlanks
            ?: return FormatValidationResult(false, "Ожидается выбор вариантов для пропусков")
        val allFilled = question.blankSlots.all { slot ->
            val v = a.values[slot.id].orEmpty()
            v.isNotBlank() && (slot.choiceIds.isEmpty() || v in slot.choiceIds || v in slot.choices)
        }
        return if (allFilled) FormatValidationResult(true)
        else FormatValidationResult(false, "Выберите вариант для каждого пропуска")
    }

    override fun serialize(question: DigitalQuestion, answer: DigitalAnswer): JsonObject? {
        val vals = (answer as? DigitalAnswer.FillBlanks)?.values.orEmpty()
        val rawType = question.meshAnswerType.ifBlank { "answer/inline/choice/single" }
        val arr = question.blankSlots.mapNotNull { slot ->
            val selectedId = vals[slot.id]?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            buildJsonObject {
                put("text_id", slot.textId)
                put("position_id", slot.id)
                put("id", selectedId)
            }
        }
        if (arr.isEmpty()) return null
        return buildJsonObject {
            put("@answer_type", rawType)
            put("text_position_answer", JsonArray(arr))
        }
    }

    override fun deserialize(question: DigitalQuestion, payload: JsonObject): DigitalAnswer? {
        val map = linkedMapOf<String, String>()
        (payload["text_position_answer"] as? JsonArray)?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val posId = obj.str("position_id")
            val optId = obj.str("id")
            if (posId.isNotBlank() && optId.isNotBlank()) map[posId] = optId
        }
        return if (map.isEmpty()) null else DigitalAnswer.FillBlanks(map)
    }
}

private object CompoundHandler : CdzQuestionTypeHandler {
    override val id = "compound"
    override val category = CdzQuestionCategory.COMPOUND
    override val legacyType = DigitalQuestionType.INTERACTIVE_MATERIAL
    override val rawTypeIds = setOf("answer/compound", "content/compound")
    override val supportLevel = CdzFormatSupportLevel.UNSUPPORTED

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = false
    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult =
        FormatValidationResult(false, "Составное задание требует открытия официального ресурса")
}

private object InformationalHandler : CdzQuestionTypeHandler {
    override val id = "informational"
    override val category = CdzQuestionCategory.INFORMATIONAL
    override val legacyType = DigitalQuestionType.INTERACTIVE_MATERIAL
    override val rawTypeIds = setOf("content/informational", "content/info")
    override val supportLevel = CdzFormatSupportLevel.INFORMATIONAL

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = false
    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult =
        FormatValidationResult(true)
}

private object UnknownQuestionHandler : CdzQuestionTypeHandler {
    override val id = "unknown"
    override val category = CdzQuestionCategory.UNKNOWN
    override val legacyType = DigitalQuestionType.UNSUPPORTED
    override val rawTypeIds = emptySet<String>()
    override val supportLevel = CdzFormatSupportLevel.UNSUPPORTED

    override fun isSupportedInteractive(question: DigitalQuestion): Boolean = false
    override fun validate(question: DigitalQuestion, answer: DigitalAnswer): FormatValidationResult =
        FormatValidationResult(false, "Формат задания требует открытия официального ресурса")
}
