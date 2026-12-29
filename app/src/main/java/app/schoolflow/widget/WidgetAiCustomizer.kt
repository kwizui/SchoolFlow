package app.schoolflow.widget

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

/**
 * Structured, validated AI Widget Customizer (Beta) for School Flow 1.7.4 Alpha.
 *
 * Security & architecture guarantees:
 * - Zero arbitrary code execution or UI script injection.
 * - AI outputs ONLY a strict JSON configuration patch validated against real [WidgetStyle] enums and bounds.
 * - Preserves untouched settings from the widget's current style when editing iteratively.
 * - Enforces authentic Liquid Glass visual standards (translucent glass surface, subtle border, high contrast)
 *   and prevents broken contrast or muddy opaque cards.
 * - Produces clean human-readable Russian summaries (never exposing raw JSON in the UI).
 */
internal data class WidgetAiProposal(
    val style: WidgetStyle,
    val summary: String,
    val changes: List<String>,
    val applyToAllRequested: Boolean,
    val normalizedPatchJson: String = "{}",
    val requestedKind: WidgetKind? = null,
    val patches: List<String> = listOf(normalizedPatchJson).filterNot { it.isBlank() || it == "{}" }
)

internal object WidgetAiCustomizer {

    private val json = Json

    val SYSTEM_PROMPT: String = """
Ты — интеллектуальный дизайнер виджетов School Flow.
Твоя задача — преобразовывать пожелания пользователя в корректную структурированную конфигурацию виджетов в рамках поддерживаемых возможностей приложения.

Правила:
1. Используй только поддерживаемые параметры виджетов из схемы ниже.
2. Сохраняй высокую читаемость текста, хороший контраст и чистую визуальную иерархию.
3. Учитывай фирменную эстетику School Flow: AMOLED Minimalistic, чистый Minimal White (preset "SNOW") и качественный Liquid Glass.
4. Для стиля Liquid Glass используй полупрозрачное стекло (backgroundOpacity 35..74), аккуратную тонкую рамку (border 1..2), чёткий светлый текст и избегай непрозрачного мутного серого фона.
5. Всегда сохраняй ЕДИНЫЙ шрифт для всех текстовых элементов внутри одного виджета (меняй общее поле "font", не смешивай разные шрифты).
6. Для мягкого свечения на тёмных и стеклянных темах применяй его системно ко всем элементам ("targets": "ALL", "colorSource": "TEXT"), не делай его кислотным и не ломай читаемость.
7. Если пользователь просит внести точечное изменение (например, «сделай шрифт крупнее» или «измени акцент на зелёный»), включай в JSON ТОЛЬКО изменяемые поля, чтобы сохранить остальные настройки.
8. Не добавляй хаотичные или плохо сочетающиеся цвета.
9. Возвращай СТРОГО один JSON-объект без Markdown-разметки и пояснений вне JSON.

Поддерживаемые поля JSON (все поля опциональны, включай только нужные):
{
  "summary": "Краткое понятное описание изменений на русском (1-2 предложения)",
  "preset": "AMOLED|LIQUID_GLASS|TRANSPARENT|TRANSPARENT_DARK|TRANSPARENT_LIGHT|GRAPHITE|SNOW|MONO|MATERIAL|SUBJECT|MIDNIGHT|EMERALD|PURPLE|MINIMAL",
  "template": "MINIMAL|INFO|TIMER|TABLE|DUO|COMPACT|DAY_PROGRESS|GRADES",
  "layout": "AUTO|STACK|PANEL|AGENDA",
  "backgroundOpacity": 0..100,
  "overallOpacity": 20..100,
  "cornerRadius": 0..48,
  "innerRadius": 0..24,
  "border": 0..4,
  "paddingHorizontal": 4..20,
  "paddingVertical": 4..18,
  "gap": 1..10,
  "density": "COMPACT|BALANCED|SPACIOUS",
  "accentColor": "#RRGGBB",
  "backgroundColor": "#RRGGBB",
  "cardColor": "#RRGGBB",
  "borderColor": "#RRGGBB",
  "primaryTextColor": "#RRGGBB",
  "secondaryTextColor": "#RRGGBB",
  "timerColor": "#RRGGBB",
  "progressColor": "#RRGGBB",
  "subjectTextSize": 12..30,
  "nextTextSize": 11..22,
  "timerTextSize": 14..32,
  "timeTextSize": 10..18,
  "scale": 75..125,
  "font": "INTER|SYSTEM|SANS|CONDENSED|MONO|SERIF",
  "progressMode": "BAR|LINE|THICK|SEGMENTS|CIRCLE|PERCENT|COMBINED|OFF",
  "progressHeight": 2..16,
  "timerFormat": "DIGITAL|LEFT_SHORT|UNTIL_SHORT|MINUTES|UNITS|TO_CLOCK|END_CLOCK|REMAINING_PERCENT|BOTH",
  "showCurrentLesson": true|false,
  "showNextLesson": true|false,
  "showRemainingTime": true|false,
  "showProgress": true|false,
  "showRoom": true|false,
  "showIcon": true|false,
  "showSubjectAverage": true|false,
  "showHeader": true|false,
  "showDate": true|false,
  "showTime": true|false,
  "showLessonNumber": true|false,
  "showTable": true|false,
  "rows": 2..16,
  "iconSize": 14..32,
  "iconRadius": 0..21,
  "iconMono": true|false,
  "glowEnabled": true|false,
  "glowPreset": "OFF|SUBTLE|SOFT|NEON|INTENSE",
  "glowColor": "#RRGGBB",
  "widgetKind": "SMALL|STRIP|WIDE|DAY|GRADES",
  "applyToAll": true|false
}
${WidgetCompositionPatch.schema}
При недостающем контексте задай вопрос в summary и не включай поля оформления.
""".trim()

    fun buildUserPrompt(
        userRequest: String,
        currentStyle: WidgetStyle,
        targetKind: WidgetKind,
        applyToAll: Boolean,
        recentConversation: List<String> = emptyList()
    ): String {
        val currentDesc = describeCurrentStyle(currentStyle, targetKind)
        return buildString {
            append("Запрос пользователя: ").append(userRequest.trim()).append('\n')
            append("Область применения: ").append(if (applyToAll) "все виджеты в едином стиле" else "выбранный виджет (${targetKind.name})").append('\n')
            if (recentConversation.isNotEmpty()) {
                append("Предыдущие сообщения:\n").append(recentConversation.takeLast(8).joinToString("\n")).append('\n')
            }
            append("Текущие параметры виджета: ").append(currentDesc).append('\n')
            append("Верни строго валидный JSON-патч с полем summary на русском языке.")
        }
    }

    internal fun describeCurrentStyle(style: WidgetStyle, kind: WidgetKind): String {
        val editable = style.copy(states = emptyMap(), dynamic = WidgetRules(),
            behavior = WidgetBehavior(), timer = style.timer.copy(pattern = ""))
        return "${kind.name} ${json.encodeToString(editable.copy(
            typography = WidgetText.entries.associateWith(style::text)
        ))}"
    }

    /**
     * Parses, validates, clamps, and applies a structured JSON widget patch onto [base].
     * Guarantees [WidgetStyle.checked] passes on success and enforces high readability + Liquid Glass quality.
     */
    fun applyValidatedPatch(
        base: WidgetStyle,
        rawJson: String,
        userPromptHint: String = "",
        kind: WidgetKind? = null,
        keepMatchingChanges: Boolean = false,
        onStage: (String) -> Unit = {}
    ): Result<WidgetAiProposal> = runCatching {
        require(rawJson.length <= 24_000) { "Конфигурация виджета слишком большая." }
        val cleaned = extractJsonObject(rawJson)
            ?: error("ИИ вернул ответ в неожиданном формате. Попробуйте переформулировать запрос.")
        val root = json.parseToJsonElement(cleaned).jsonObject

        var style = base
        val changes = mutableListOf<String>()

        onStage("Формирую композицию виджета…")

        // 1. Preset (applied first so subsequent granular fields can refine it)
        val requestedPreset = root.stringField("preset")?.let { raw ->
            WidgetPreset.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }
        val promptWantsLiquidGlass = "liquid glass" in userPromptHint.lowercase() ||
            "жидк" in userPromptHint.lowercase() ||
            "стекл" in userPromptHint.lowercase()
        val effectivePreset = requestedPreset ?: if (promptWantsLiquidGlass && !root.containsKey("backgroundColor")) {
            WidgetPreset.LIQUID_GLASS
        } else null

        if (effectivePreset != null && effectivePreset != WidgetPreset.CUSTOM) {
            style = style.theme(effectivePreset)
            changes += "Стиль: ${effectivePreset.label}"
        }

        // 2. Template & layout
        root.stringField("template")?.let { raw ->
            WidgetTemplate.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) && it != WidgetTemplate.CUSTOM }?.let { tpl ->
                style = style.template(tpl)
                changes += "Макет: ${tpl.label}"
            }
        }
        root.stringField("layout")?.let { raw ->
            WidgetLayoutMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { lay ->
                style = style.copy(adaptation = style.adaptation.copy(layout = lay))
                changes += "Компоновка: ${lay.label}"
            }
        }

        // 3. Opacity & translucency
        val nextOpacity = style.opacity.toMutableMap()
        root.intField("backgroundOpacity")?.let { raw ->
            val clamped = raw.coerceIn(0, 100)
            nextOpacity[WidgetInk.BACKGROUND] = clamped
            changes += "Прозрачность фона: $clamped%"
        }
        val nextOverallOpacity = root.intField("overallOpacity")?.coerceIn(25, 100)?.also {
            changes += "Общая прозрачность: $it%"
        } ?: style.overallOpacity
        style = style.copy(opacity = nextOpacity, overallOpacity = nextOverallOpacity)

        if (root.keys.any { it in setOf("spacing", "density", "paddingHorizontal", "paddingVertical", "order", "positions") })
            onStage("Корректирую размеры и отступы…")

        // 4. Geometry (radius, padding, border, spacing, density)
        var geom = style.geometry
        root.stringField("density")?.uppercase()?.let { d ->
            when (d) {
                "COMPACT" -> {
                    geom = geom.copy(horizontal = 8, vertical = 6, gap = 3)
                    changes += "Плотность: компактная"
                }
                "BALANCED" -> {
                    geom = geom.copy(horizontal = 12, vertical = 10, gap = 5)
                    changes += "Плотность: сбалансированная"
                }
                "SPACIOUS" -> {
                    geom = geom.copy(horizontal = 16, vertical = 14, gap = 7)
                    changes += "Плотность: просторная"
                }
            }
        }
        root.intField("cornerRadius")?.coerceIn(0, 48)?.let {
            geom = geom.copy(radius = it)
            changes += "Скругление углов: ${it} dp"
        }
        root.intField("innerRadius")?.coerceIn(0, 24)?.let {
            geom = geom.copy(innerRadius = it)
        }
        root.intField("border")?.coerceIn(0, 4)?.let {
            geom = geom.copy(border = it)
            changes += if (it == 0) "Рамка скрыта" else "Толщина рамки: ${it} dp"
        }
        root.intField("paddingHorizontal")?.coerceIn(4, 20)?.let {
            geom = geom.copy(horizontal = it)
        }
        root.intField("paddingVertical")?.coerceIn(4, 18)?.let {
            geom = geom.copy(vertical = it)
        }
        root.intField("gap")?.coerceIn(1, 10)?.let {
            geom = geom.copy(gap = it)
        }
        if (geom != style.geometry) {
            style = style.copy(geometry = geom)
        }

        // 5. Colors (strict hex parsing & safety)
        val nextColors = style.colors.toMutableMap()
        fun applyHex(key: String, label: String, vararg inks: WidgetInk) {
            val raw = root.stringField(key) ?: return
            val argb = parseHexColor(raw) ?: return
            inks.forEach { ink -> nextColors[ink] = WidgetColor(argb, ColorSource.CUSTOM) }
            changes += "$label: ${toHexRgb(argb)}"
        }
        applyHex("accentColor", "Акцентный цвет", WidgetInk.ACCENT, WidgetInk.ICON, WidgetInk.ACTIVE)
        applyHex("backgroundColor", "Цвет фона", WidgetInk.BACKGROUND)
        applyHex("cardColor", "Цвет внутренних карточек", WidgetInk.CARD, WidgetInk.CURRENT_CARD, WidgetInk.NEXT_CARD)
        applyHex("borderColor", "Цвет рамки", WidgetInk.BORDER, WidgetInk.DIVIDER)
        applyHex("primaryTextColor", "Основной текст", WidgetInk.PRIMARY, WidgetInk.SUBJECT, WidgetInk.FUTURE)
        applyHex("secondaryTextColor", "Второстепенный текст", WidgetInk.SECONDARY, WidgetInk.TIME, WidgetInk.ROOM)
        applyHex("timerColor", "Цвет таймера", WidgetInk.TIMER)
        applyHex("progressColor", "Цвет прогресса", WidgetInk.PROGRESS)
        if (nextColors != style.colors) {
            style = style.copy(colors = nextColors)
        }

        // 6. Typography & scale
        root.stringField("font")?.let { raw ->
            WidgetFont.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { f ->
                style = style.withFont(f)
                changes += "Шрифт: ${f.label}"
            }
        }
        val nextTypo = style.typography.toMutableMap()
        fun applyTextSize(key: String, role: WidgetText, minSp: Int, maxSp: Int, label: String) {
            val sp = root.intField(key)?.coerceIn(minSp, maxSp) ?: return
            nextTypo[role] = style.text(role).copy(size = sp)
            changes += "$label: ${sp} sp"
        }
        applyTextSize("subjectTextSize", WidgetText.SUBJECT, 12, 30, "Размер предмета")
        applyTextSize("nextTextSize", WidgetText.NEXT, 11, 22, "Размер следующего урока")
        applyTextSize("timerTextSize", WidgetText.TIMER, 14, 32, "Размер таймера")
        applyTextSize("timeTextSize", WidgetText.TIME, 10, 18, "Размер времени")
        if (nextTypo != style.typography) {
            style = style.copy(typography = nextTypo)
        }
        root.intField("scale")?.coerceIn(75, 125)?.let { sc ->
            style = style.copy(scale = sc)
            changes += "Масштаб: $sc%"
        }

        // 7. Timer & Progress
        root.stringField("progressMode")?.let { raw ->
            ProgressMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { pm ->
                style = style.copy(progress = style.progress.copy(mode = pm))
                changes += "Прогресс-бар: ${pm.label}"
            }
        }
        root.intField("progressHeight")?.coerceIn(2, 16)?.let { ph ->
            style = style.copy(progress = style.progress.copy(height = ph))
            changes += "Толщина прогресса: ${ph} dp"
        }
        root.stringField("timerFormat")?.let { raw ->
            TimerFormat.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { tf ->
                style = style.copy(timer = style.timer.copy(format = tf))
                changes += "Формат таймера: ${tf.label}"
            }
        }

        // 8. Visible fields (with anti-vanishing-timer safeguard unless explicitly requested)
        val hadTimerBefore = WidgetField.TIMER in base.fields
        val explicitTimerToggle = root.boolField("showRemainingTime")
        val nextFields = style.fields.toMutableSet()
        fun toggleField(key: String, field: WidgetField, shownLabel: String, hiddenLabel: String) {
            val v = root.boolField(key) ?: return
            if (v) nextFields.add(field) else nextFields.remove(field)
            changes += if (v) shownLabel else hiddenLabel
        }
        toggleField("showCurrentLesson", WidgetField.CURRENT, "Показан текущий урок", "Скрыт текущий урок")
        toggleField("showNextLesson", WidgetField.NEXT, "Показан следующий урок", "Скрыт следующий урок")
        toggleField("showRemainingTime", WidgetField.TIMER, "Показан таймер", "Скрыт таймер")
        toggleField("showProgress", WidgetField.PROGRESS, "Показан прогресс", "Скрыт прогресс")
        toggleField("showRoom", WidgetField.ROOM, "Показан кабинет", "Скрыт кабинет")
        toggleField("showIcon", WidgetField.ICON, "Показаны иконки предметов", "Скрыты иконки предметов")
        toggleField("showSubjectAverage", WidgetField.SUBJECT_AVERAGE, "Показан средний балл по предмету", "Скрыт средний балл по предмету")
        toggleField("showHeader", WidgetField.WEEKDAY, "Показана дата/шапка", "Скрыта шапка")
        toggleField("showDate", WidgetField.DATE, "Показана дата", "Скрыта дата")
        root.boolField("showTime")?.let { v ->
            if (v) {
                nextFields.add(WidgetField.START)
                nextFields.add(WidgetField.END)
            } else {
                nextFields.remove(WidgetField.START)
                nextFields.remove(WidgetField.END)
            }
            changes += if (v) "Показано время урока" else "Скрыто время урока"
        }
        toggleField("showLessonNumber", WidgetField.NUMBER, "Показан номер урока", "Скрыт номер урока")
        toggleField("showTable", WidgetField.TABLE, "Показан список уроков", "Скрыт список уроков")
        if (hadTimerBefore && explicitTimerToggle == null && WidgetField.AVERAGE !in nextFields) {
            nextFields.add(WidgetField.TIMER)
        }
        if (WidgetField.CURRENT in nextFields) nextFields.add(WidgetField.SUBJECT)
        if (nextFields != style.fields) {
            style = style.copy(fields = nextFields)
        }
        root.intField("rows")?.coerceIn(2, 16)?.let { r ->
            style = style.copy(rows = r)
            changes += "Строк в расписании: $r"
        }

        // 9. Icon controls
        var nextIcon = style.icon
        root.intField("iconSize")?.coerceIn(14, 32)?.let { nextIcon = nextIcon.copy(size = it) }
        root.intField("iconRadius")?.coerceIn(0, 21)?.let { nextIcon = nextIcon.copy(radius = it) }
        root.boolField("iconMono")?.let {
            nextIcon = nextIcon.copy(mono = it)
            changes += if (it) "Монохромные иконки" else "Цветные иконки предметов"
        }
        if (nextIcon != style.icon) {
            style = style.copy(icon = nextIcon)
        }

        if (root.keys.any { it.startsWith("glow") || it == "border" }) onStage("Настраиваю контуры и свечение…")

        // 10. Glow (applied systematically across all elements unless specific targets are requested)
        var nextGlow = style.glow
        root.boolField("glowEnabled")?.let { enabled ->
            nextGlow = if (enabled) {
                nextGlow.preset(GlowPreset.SOFT).applyToAll().copy(colorSource = GlowColorSource.TEXT)
            } else {
                nextGlow.preset(GlowPreset.OFF)
            }
            changes += if (enabled) "Включено мягкое свечение" else "Свечение отключено"
        }
        root.stringField("glowPreset")?.let { raw ->
            GlowPreset.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) && it != GlowPreset.CUSTOM }?.let { gp ->
                nextGlow = if (gp == GlowPreset.OFF) nextGlow.preset(gp)
                else nextGlow.preset(gp).applyToAll()
            }
        }
        root.stringField("glowColor")?.let(::parseHexColor)?.let { argb ->
            nextGlow = nextGlow.withCustomColor(argb).applyToAll()
        }
        if (nextGlow != style.glow) {
            style = style.copy(glow = nextGlow)
        }

        style = WidgetCompositionPatch.apply(style, root, changes)
        onStage("Проверяю совместимость элементов…")
        if (kind == WidgetKind.GRADES && WidgetField.AVERAGE !in style.fields && WidgetField.GRADES !in style.fields) {
            val gradeFields = setOf(WidgetField.AVERAGE, WidgetField.GRADES)
            val requestedFields = root["fields"] as? JsonObject
            require(gradeFields.none { requestedFields?.containsKey(it.name) == true }) {
                "В виджете оценок нужно сохранить средний балл или последние оценки."
            }
            val previousGradeFields = base.fields intersect gradeFields
            style = style.copy(fields = style.fields + previousGradeFields.ifEmpty { setOf(WidgetField.AVERAGE) })
        }
        val content = setOf(WidgetField.SUBJECT, WidgetField.ICON, WidgetField.START, WidgetField.END,
            WidgetField.ROOM, WidgetField.NUMBER, WidgetField.DURATION)
        val fields = style.fields
        require(WidgetField.CURRENT !in fields || fields.any { it in content }) {
            "Для текущего блока нужен хотя бы один показатель урока или пары."
        }
        val visible = setOf(WidgetField.CURRENT, WidgetField.NEXT, WidgetField.TIMER, WidgetField.TABLE,
            WidgetField.AVERAGE, WidgetField.GRADES, WidgetField.PROGRESS, WidgetField.PREVIOUS,
            WidgetField.HOMEWORK, WidgetField.STATUS, WidgetField.DATE, WidgetField.WEEKDAY,
            WidgetField.REMAINING, WidgetField.COMPLETED, WidgetField.TOTAL, WidgetField.DAY_END)
        require(fields.any { it in visible }) { "В виджете нужно оставить хотя бы один информационный компонент." }
        onStage("Проверяю результат…")

        // 11. Enforce Liquid Glass & readability safeguards (Section 8.5 & 8.7)
        if (style != base) style = enforceVisualQuality(style)

        // 12. Strict final validation via WidgetStyle.checked()
        style = style.checked()

        val meaningfulChange = style != base
        val matchingBatch = (keepMatchingChanges || root.boolField("applyToAll") == true) && changes.isNotEmpty()
        val hasPatch = meaningfulChange || matchingBatch
        val responseText = root.stringField("summary")
            ?.takeIf { it.isNotBlank() && !it.contains("{") && !it.contains("}") }
            ?.take(220)
        val summaryText = when {
            !hasPatch && root.keys.any { it !in setOf("summary", "widgetKind", "applyToAll") } ->
                "Текущая конфигурация осталась прежней. Уточните, что хотите изменить."
            responseText != null -> responseText
            changes.isNotEmpty() -> "${changes.distinct().take(4).joinToString(". ")}."
            else -> "Уточните, что изменить в этом виджете."
        }

        val requestedKind = root.stringField("widgetKind")?.let { raw ->
            WidgetKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }

        WidgetAiProposal(
            style = style,
            summary = summaryText,
            changes = changes.distinct(),
            applyToAllRequested = root.boolField("applyToAll") == true,
            normalizedPatchJson = if (!hasPatch) "{}" else if (effectivePreset != null && requestedPreset == null) {
                JsonObject(root + ("preset" to JsonPrimitive(effectivePreset.name))).toString()
            } else cleaned,
            requestedKind = requestedKind
        )
    }

    /**
     * Ensures Liquid Glass remains translucent, luminous, and never turns into opaque gray plastic,
     * and ensures text stays legible on dark/light backgrounds.
     */
    internal fun enforceVisualQuality(input: WidgetStyle): WidgetStyle {
        var style = if (input.typography.values.any { it.font != input.font }) {
            input.withFont(input.font)
        } else {
            input
        }
        if (style.glow.enabled && style.glow.targets == null) {
            style = style.copy(glow = style.glow.applyToAll())
        }
        if (style.preset == WidgetPreset.LIQUID_GLASS && style.alpha(WidgetInk.BACKGROUND) > 0) {
            val bgOpacity = style.alpha(WidgetInk.BACKGROUND).coerceIn(22, 76)
            val borderWidth = style.geometry.border.coerceIn(1, 2)
            val cleanOpacity = style.opacity + mapOf(
                WidgetInk.BACKGROUND to bgOpacity,
                WidgetInk.DIVIDER to (style.opacity[WidgetInk.DIVIDER] ?: 38).coerceIn(20, 55),
                WidgetInk.SHADOW to 0
            )
            val cleanColors = style.colors.toMutableMap()
            // Avoid opaque muddy gray custom background overriding Liquid Glass translucency
            cleanColors[WidgetInk.BACKGROUND]?.let { bg ->
                if (isMuddyOpaqueGray(bg.argb)) {
                    cleanColors.remove(WidgetInk.BACKGROUND)
                }
            }
            // Ensure primary text stays crisp & light on Liquid Glass
            cleanColors[WidgetInk.PRIMARY]?.let { primary ->
                if (relativeLuminance(primary.argb) < 0.45) {
                    cleanColors[WidgetInk.PRIMARY] = WidgetColor(0xFFF5F7FA.toInt(), ColorSource.CUSTOM)
                    cleanColors[WidgetInk.SUBJECT] = WidgetColor(0xFFFFFFFF.toInt(), ColorSource.CUSTOM)
                }
            }
            style = style.copy(
                opacity = cleanOpacity,
                colors = cleanColors,
                geometry = style.geometry.copy(border = borderWidth, shadow = 0)
            )
        } else {
            // General readability safeguard: prevent dark-on-dark or light-on-light text collapse
            val bg = style.colors[WidgetInk.BACKGROUND]?.argb
            val text = style.colors[WidgetInk.PRIMARY]?.argb
            if (bg != null && text != null) {
                val bgLum = relativeLuminance(bg)
                val textLum = relativeLuminance(text)
                val contrast = (maxOf(bgLum, textLum) + 0.05) / (minOf(bgLum, textLum) + 0.05)
                if (contrast < 3.2) {
                    val safeText = if (bgLum < 0.35) 0xFFF5F5F7.toInt() else 0xFF14161A.toInt()
                    val fixed = style.colors.toMutableMap()
                    fixed[WidgetInk.PRIMARY] = WidgetColor(safeText, ColorSource.CUSTOM)
                    fixed[WidgetInk.SUBJECT] = WidgetColor(safeText, ColorSource.CUSTOM)
                    style = style.copy(colors = fixed)
                }
            }
        }
        return style
    }

    internal fun validateTextColor(style: WidgetStyle, color: Int) {
        if (style.alpha(WidgetInk.BACKGROUND) < 70) return
        val background = style.colors[WidgetInk.BACKGROUND]?.takeIf { it.source == ColorSource.CUSTOM }?.argb
            ?: when (style.preset) {
                WidgetPreset.AMOLED -> 0xFF000000.toInt()
                WidgetPreset.SNOW -> 0xFFF5F5F5.toInt()
                else -> return
            }
        val foregroundLightness = relativeLuminance(color)
        val backgroundLightness = relativeLuminance(background)
        val contrast = (maxOf(foregroundLightness, backgroundLightness) + 0.05) /
            (minOf(foregroundLightness, backgroundLightness) + 0.05)
        require(contrast >= 3.2) { "Цвет текста слишком близок к фону виджета." }
    }

    internal fun parseHexColor(raw: String): Int? {
        val cleaned = raw.trim().removePrefix("#")
        return when (cleaned.length) {
            6 -> cleaned.toLongOrNull(16)?.let { (0xFF000000L or it).toInt() }
            8 -> cleaned.toLongOrNull(16)?.toInt()
            else -> null
        }
    }

    internal fun toHexRgb(argb: Int): String =
        String.format("#%06X", argb and 0xFFFFFF)

    private fun relativeLuminance(argb: Int): Double {
        val r = ((argb ushr 16) and 0xFF) / 255.0
        val g = ((argb ushr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun isMuddyOpaqueGray(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val sat = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC.toFloat()
        return sat < 0.14f && maxC in 55..175
    }

    private fun extractJsonObject(raw: String): String? {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.substringAfter('\n').substringBeforeLast("```").trim()
        }
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return s.substring(start, end + 1)
    }

    private fun JsonObject.stringField(name: String): String? {
        val el = this[name] as? JsonPrimitive ?: return null
        if (!el.isString) return null
        return el.content.trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JsonObject.intField(name: String): Int? {
        val el = this[name] as? JsonPrimitive ?: return null
        return el.intOrNull ?: el.content.toFloatOrNull()?.roundToInt()
    }

    private fun JsonObject.boolField(name: String): Boolean? {
        val el = this[name] as? JsonPrimitive ?: return null
        return el.booleanOrNull
    }
}
