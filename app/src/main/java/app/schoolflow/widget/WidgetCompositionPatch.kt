package app.schoolflow.widget

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal object WidgetCompositionPatch {
    val schema = """
        Дополнительные поля патча:
        "order": массив блоков в нужном порядке, пропущенные блоки сохраняются:
          ${WidgetBlock.entries.names()}
        "positions": объект {элемент: DEFAULT|TOP|MIDDLE|BOTTOM}. Элементы: ${WidgetElement.entries.filterNot { it == WidgetElement.ADD_GRADE }.names()}
        "verticalAlign": TOP|CENTER|BOTTOM или null для автоматического режима
        "fields": объект {поле: true для добавления, false для удаления}. Поля: ${WidgetField.entries.filterNot { it == WidgetField.ADD_GRADE }.names()}
        "typography": объект {роль: {"size":9..36,"weight":"LIGHT|REGULAR|MEDIUM|SEMIBOLD|BOLD",
          "font":"INTER|SYSTEM|SANS|CONDENSED|MONO|SERIF","align":"START|CENTER|END",
          "color":"#RRGGBB","opacity":25..100,"lines":1..4,"upper":false}}. Роли: ${WidgetText.entries.names()}
        "spacing": объект {"inner":0..10,"gap":0..12,"paddingHorizontal":0..22,"paddingVertical":0..22,
          "marginHorizontal":0..12,"marginVertical":0..12}
        "glow": объект {"enabled":true,"radius":0..12,"intensity":0..100,"opacity":0..100,
          "colorSource":"CUSTOM|TEXT|SUBJECT|DYNAMIC_TIMER","color":"#RRGGBB",
          "targets":[${GlowTarget.entries.names()}]}. Для всех компонентов используйте "targets":"ALL".
        "iconAlign": START|CENTER|END
        "progressWidth": 20..100, "progressAlign": START|CENTER|END
        Указывай только изменяемые свойства. Для свободного перемещения используй позиции и порядок,
        а для изменения колонки — выравнивание текста. Заполняй перечисления названиями из схемы.
    """.trimIndent()

    fun apply(base: WidgetStyle, patch: JsonObject, changes: MutableList<String>): WidgetStyle {
        var style = base
        patch["order"]?.let { value ->
            val blocks = value.array("order").map { it.enum<WidgetBlock>("order") }
            require(blocks.isNotEmpty() && blocks.distinct() == blocks) { "Порядок блоков содержит повторы или пуст." }
            style = style.copy(order = (blocks + style.order + WidgetBlock.entries).distinct())
            changes += "Обновлён порядок блоков"
        }
        patch["positions"]?.obj("positions")?.forEach { (key, value) ->
            val element = namedEnum<WidgetElement>(key)
            if (element == WidgetElement.ADD_GRADE) return@forEach
            style = style.place(element, value.enum("positions"))
            changes += "Перемещены элементы"
        }
        patch["verticalAlign"]?.let {
            val alignment = if (it == JsonNull) null else it.enum<WidgetVerticalAlign>("verticalAlign")
            style = style.copy(adaptation = style.adaptation.copy(verticalAlign = alignment))
            changes += "Обновлено вертикальное выравнивание"
        }
        patch["fields"]?.obj("fields")?.forEach { (key, value) ->
            val field = namedEnum<WidgetField>(key)
            if (field == WidgetField.ADD_GRADE) return@forEach
            val show = value.bool("fields")
            style = style.copy(fields = if (show) style.fields + field else style.fields - field)
            changes += "Обновлён состав виджета"
        }
        patch["typography"]?.obj("typography")?.forEach { (key, value) ->
            val role = namedEnum<WidgetText>(key)
            val text = value.obj(key, "size", "weight", "font", "align", "color", "opacity", "lines", "upper")
            text["font"]?.enum<WidgetFont>("font")?.let { unifiedFont ->
                // Never mix different font families inside a single widget.
                style = style.withFont(unifiedFont)
            }
            val before = style.text(role)
            val color = when (val input = text["color"]) {
                null -> before.color
                JsonNull -> null
                else -> input.color().also { WidgetAiCustomizer.validateTextColor(style, it) }
            }
            val after = before.copy(
                size = text.number("size", 9..36) ?: before.size,
                font = style.font,
                weight = text["weight"]?.enum<WidgetWeight>("weight") ?: before.weight,
                align = text["align"]?.enum<WidgetAlign>("align") ?: before.align,
                color = color,
                opacity = text.number("opacity", 25..100) ?: before.opacity,
                lines = text.number("lines", 1..4) ?: before.lines,
                upper = text["upper"]?.bool("upper") ?: before.upper
            )
            style = style.copy(typography = style.typography + (role to after))
            changes += "Обновлено оформление текста"
        }
        patch["spacing"]?.obj("spacing", "inner", "gap", "paddingHorizontal", "paddingVertical", "marginHorizontal", "marginVertical")?.let {
            val geometry = style.geometry
            style = style.copy(geometry = geometry.copy(
                inner = it.number("inner", 0..10) ?: geometry.inner,
                gap = it.number("gap", 0..12) ?: geometry.gap,
                horizontal = it.number("paddingHorizontal", 0..22) ?: geometry.horizontal,
                vertical = it.number("paddingVertical", 0..22) ?: geometry.vertical,
                marginHorizontal = it.number("marginHorizontal", 0..12) ?: geometry.marginHorizontal,
                marginVertical = it.number("marginVertical", 0..12) ?: geometry.marginVertical
            ))
            changes += "Настроены отступы"
        }
        patch["glow"]?.obj("glow", "enabled", "radius", "intensity", "opacity", "colorSource", "color", "targets")?.let {
            val before = style.glow
            val color = it["color"]?.color()
            val targets = it["targets"]?.let { value ->
                if (value is JsonPrimitive && value.content == "ALL") GlowTarget.entries.toSet()
                else value.array("targets").map { target -> target.enum<GlowTarget>("targets") }.toSet()
            }
            val enabled = it["enabled"]?.bool("enabled") ?: true
            val resolvedTargets = targets ?: if (enabled) (before.targets ?: GlowTarget.entries.toSet()) else before.targets
            style = style.copy(glow = before.copy(
                enabled = enabled,
                radius = it.number("radius", 0..12) ?: before.radius,
                intensity = it.number("intensity", 0..100) ?: before.intensity,
                opacity = it.number("opacity", 0..100) ?: before.opacity,
                colorSource = it["colorSource"]?.enum<GlowColorSource>("colorSource")
                    ?: if (color == null) before.colorSource else GlowColorSource.CUSTOM,
                color = color ?: before.color,
                targets = resolvedTargets,
                customMode = true
            ))
            changes += "Настроено мягкое свечение"
        }
        patch["iconAlign"]?.let {
            style = style.copy(icon = style.icon.copy(align = it.enum("iconAlign")))
            changes += "Обновлено выравнивание иконок"
        }
        val progressWidth = patch.number("progressWidth", 20..100)
        val progressAlign = patch["progressAlign"]?.enum<WidgetAlign>("progressAlign")
        if (progressWidth != null || progressAlign != null) {
            style = style.copy(progress = style.progress.copy(
                width = progressWidth ?: style.progress.width, align = progressAlign ?: style.progress.align
            ))
            changes += "Обновлён индикатор прогресса"
        }
        return style
    }

    private fun Iterable<Enum<*>>.names() = joinToString { it.name }

    private fun JsonElement.obj(name: String, vararg keys: String): JsonObject {
        val value = this as? JsonObject ?: error("Для $name требуется объект.")
        if (keys.isNotEmpty()) require(value.keys.all { it in keys }) { "Неподдерживаемое свойство в $name." }
        return value
    }

    private fun JsonElement.array(name: String) = this as? JsonArray ?: error("Для $name требуется список.")

    private fun JsonElement.bool(name: String): Boolean =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: error("Для $name требуется true или false.")

    private fun JsonObject.number(name: String, range: IntRange): Int? = get(name)?.let {
        (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.intOrNull?.takeIf(range::contains)
            ?: error("Для $name требуется целое число в диапазоне $range.")
    }

    private inline fun <reified T : Enum<T>> JsonElement.enum(name: String): T =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { namedEnum<T>(it) }
            ?: error("Для $name требуется название из списка параметров.")

    private inline fun <reified T : Enum<T>> namedEnum(name: String): T =
        enumValues<T>().firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: error("Неподдерживаемый параметр «$name».")

    private fun JsonElement.color(): Int =
        (this as? JsonPrimitive)?.takeIf { it.isString && it.content.matches(Regex("#[0-9a-fA-F]{6}")) }
            ?.content?.let(WidgetAiCustomizer::parseHexColor)
            ?: error("Цвет должен быть в формате #RRGGBB.")
}
