package app.schoolflow.widget

import app.schoolflow.domain.Phase
import kotlinx.serialization.Serializable
import java.time.ZonedDateTime

@Serializable
internal enum class WidgetBlock(val label: String) {
    HEADER("Шапка"), CURRENT("Текущий урок"), NEXT("Следующий урок"), TIMER("Таймер"),
    PROGRESS("Прогресс"), STATS("Итоги дня"), TABLE("Расписание"), EXTRAS("Оценки и задания")
}

@Serializable
internal enum class WidgetElement(val label: String) {
    SUBJECT("Название предмета"), ICON("Иконка предмета"), TIMER("Таймер"),
    TIMER_CAPTION("Подпись таймера"), DATE("День и дата"), STATUS("Статус"),
    PROGRESS("Прогресс"), ROOM("Кабинет"), NEXT("Следующий урок"),
    INTERVAL("Время урока"), REMAINING("Оставшиеся уроки"),
    PREVIOUS("Предыдущий урок"), WEEKDAY("День недели"), GRADE("Средний балл"),
    GRADES("Последние оценки"), HOMEWORK("Домашние задания"), COMPLETED("Завершённые уроки"),
    TOTAL("Всего уроков"), SETTINGS("Кнопка редактора"), ADD_GRADE("Кнопка оценки")
}

@Serializable
internal enum class WidgetPosition(val label: String) {
    DEFAULT("По компоновке"), TOP("Вверху"), MIDDLE("В середине"), BOTTOM("Внизу")
}

@Serializable
internal enum class WidgetField(val label: String) {
    CURRENT("Текущий урок"), NEXT("Следующий урок"), PREVIOUS("Предыдущий урок"),
    SUBJECT("Название предмета"), ICON("Иконка предмета"), ROOM("Кабинет"), NUMBER("Номер урока"),
    START("Начало урока"), END("Конец урока"), DURATION("Продолжительность урока"),
    TIMER("Обратный отсчёт"), PROGRESS("Индикатор прогресса"), PERCENT("Процент урока"),
    WEEKDAY("День недели"), DATE("Дата"), REMAINING("Оставшиеся уроки"), COMPLETED("Завершённые уроки"),
    TOTAL("Всего уроков"), DAY_END("Конец учебного дня"), NEXT_START("Время до следующего урока"),
    BREAK_TIME("Продолжительность перемены"), HOMEWORK("Домашние задания"), AVERAGE("Средний балл"),
    SUBJECT_AVERAGE("Средний балл по предмету"),
    GRADES("Последние оценки"), STATUS("Статус дня"), LABELS("Заголовки блоков"),
    TIMER_CAPTION("Подпись таймера"), DIVIDERS("Разделители"), TABLE("Список уроков"), SETTINGS("Кнопка редактора"), ADD_GRADE("Кнопка оценки")
}

@Serializable
internal enum class WidgetInk(val label: String, val base: Int) {
    BACKGROUND("Фон", 0xFF000000.toInt()), CARD("Внутренние карточки", 0x0FFFFFFF),
    BORDER("Граница", 0x14FFFFFF), PRIMARY("Основной текст", 0xFFECEEF2.toInt()),
    SECONDARY("Второстепенный текст", 0xFF989CA6.toInt()),
    SUBJECT("Предмет", 0xFFECEEF2.toInt()), TIME("Время урока", 0xFF989CA6.toInt()),
    ROOM("Кабинет", 0xFF989CA6.toInt()), TIMER("Таймер", 0xFFECEEF2.toInt()),
    NEXT("Следующий урок", 0xFFECEEF2.toInt()), ICON("Иконка", 0xFFECEEF2.toInt()),
    ICON_BACKGROUND("Фон иконки", 0x14FFFFFF), DIVIDER("Разделитель", 0x14FFFFFF),
    PROGRESS("Прогресс", 0xFFECEEF2.toInt()), TRACK("Фон прогресса", 0x18FFFFFF),
    WARNING("Предупреждения", 0xFFE88D87.toInt()), COMPLETED("Завершённый урок", 0xFF828794.toInt()),
    ACTIVE("Активный урок", 0xFFECEEF2.toInt()), FUTURE("Будущий урок", 0xFF989CA6.toInt()),
    BREAK("Перемена", 0xFFD4A24C.toInt()), ACCENT("Акцент", 0xFFECEEF2.toInt()),
    CURRENT_CARD("Фон текущего урока", 0x0FFFFFFF), NEXT_CARD("Фон следующего урока", 0x0FFFFFFF),
    TIMER_CARD("Фон отсчёта", 0x0FFFFFFF), SHADOW("Тень", 0xFF000000.toInt())
}

@Serializable
internal enum class ColorSource(val label: String) {
    CUSTOM("Свой цвет"), SUBJECT("Цвет предмета"), APP("Акцент приложения"), SYSTEM("Цвет Android"),
    THEME("Цвет темы"), STATE("Цвет по состоянию")
}

@Serializable
internal data class WidgetColor(val argb: Int, val source: ColorSource = ColorSource.CUSTOM)

@Serializable
internal enum class WidgetText(val label: String, val sp: Int) {
    TITLE("Заголовки", 11), DATE("Дата", 12), SUBJECT("Текущий предмет", 17), NEXT("Следующий предмет", 14),
    TIME("Время урока", 12), ROOM("Кабинет", 11), TIMER("Обратный отсчёт", 20), GRADE("Оценки", 18), NOTE("Подписи", 11)
}

@Serializable
internal enum class WidgetAlign(val label: String) { START("Слева"), CENTER("По центру"), END("Справа") }
@Serializable
internal enum class WidgetFont(val label: String, val family: String) {
    INTER("Inter", ""), SYSTEM("Системный", "sans-serif"), SANS("Sans Serif", "sans-serif"), CONDENSED("Condensed", "sans-serif-condensed"),
    MONO("Monospace", "monospace"), SERIF("Serif", "serif")
}
@Serializable
internal enum class WidgetWeight(val label: String) { LIGHT("Light"), REGULAR("Regular"), MEDIUM("Medium"), SEMIBOLD("Semibold"), BOLD("Bold") }

@Serializable
internal enum class WidgetTextCase(val label: String) {
    NORMAL("Обычный"),
    UPPER("ПРОПИСНЫЕ"),
    LOWER("строчные"),
    CAPITALIZE("С Заглавной")
}

@Serializable
internal data class TextStyle(
    val size: Int, val font: WidgetFont = WidgetFont.INTER, val weight: WidgetWeight = WidgetWeight.REGULAR,
    val align: WidgetAlign = WidgetAlign.START, val lines: Int = 1, val upper: Boolean = false,
    val color: Int? = null, val opacity: Int = 100,
    val italic: Boolean = false,
    val letterSpacing: Int = 0, // hundredths of em (-5..30)
    val lineHeightPct: Int = 100, // 80..180%
    val paddingTop: Int = 0, // 0..16 dp
    val paddingBottom: Int = 0, // 0..16 dp
    val paddingHorizontal: Int = 0, // 0..16 dp
    val textCase: WidgetTextCase = WidgetTextCase.NORMAL,
    val customFontOverride: Boolean = false
) {
    val effectiveCase: WidgetTextCase
        get() = if (textCase != WidgetTextCase.NORMAL) textCase else if (upper) WidgetTextCase.UPPER else WidgetTextCase.NORMAL
}

@Serializable
internal data class WidgetGradient(
    val enabled: Boolean = false,
    val startColor: Int = 0xFF0A1628.toInt(),
    val endColor: Int = 0xFF1D3B6E.toInt(),
    val midColor: Int? = null,
    val angle: Int = 135
)

@Serializable
internal enum class WidgetVariable(val token: String, val label: String) {
    CURRENT_LESSON("{current_lesson}", "Текущий урок"),
    NEXT_LESSON("{next_lesson}", "Следующий урок"),
    ROOM("{room}", "Кабинет"),
    REMAINING_TIME("{remaining_time}", "Оставшееся время"),
    START_TIME("{start_time}", "Время начала"),
    END_TIME("{end_time}", "Время окончания"),
    DATE("{date}", "Текущая дата"),
    WEEKDAY("{weekday}", "День недели"),
    REMAINING_LESSONS("{remaining_lessons}", "Осталось уроков"),
    AVERAGE_GRADE("{average_grade}", "Средний балл")
}

internal object WidgetLabelKey {
    const val UNTIL_END = "until_end"
    const val NEXT_LESSON = "next_lesson"
    const val CURRENT_LESSON = "current_lesson"
    const val BREAK_LABEL = "break_label"

    val editable: List<Triple<String, String, String>> = listOf(
        Triple(UNTIL_END, "До конца урока", "Подпись таймера (например, «Осталось»)"),
        Triple(CURRENT_LESSON, "Текущий урок", "Подпись текущего урока (например, «Сейчас»)"),
        Triple(NEXT_LESSON, "Следующий урок", "Подпись следующего урока (например, «Далее»)"),
        Triple(BREAK_LABEL, "Перемена", "Подпись перемены (например, «Перерыв»)")
    )
}

@Serializable
internal data class WidgetStyledFragment(
    val text: String,
    val sizeSp: Int? = null,
    val font: WidgetFont? = null,
    val weight: WidgetWeight? = null,
    val italic: Boolean = false,
    val color: Int? = null,
    val opacity: Int = 100,
    val letterSpacing: Int = 0,
    val textCase: WidgetTextCase = WidgetTextCase.NORMAL
)

@Serializable
internal enum class WidgetCustomItemType(val label: String) {
    TEXT("Текстовый блок"),
    ICON("Иконка"),
    DIVIDER("Разделитель")
}

@Serializable
internal enum class WidgetLayoutOrientation(val label: String) {
    VERTICAL("Вертикально"),
    HORIZONTAL("Горизонтально")
}

@Serializable
internal data class WidgetCustomItem(
    val id: String,
    val type: WidgetCustomItemType = WidgetCustomItemType.TEXT,
    val visible: Boolean = true,
    val text: String = "",
    val fragments: List<WidgetStyledFragment> = emptyList(),
    val iconKey: String = "subject_math",
    val align: WidgetAlign = WidgetAlign.START,
    val sizeSp: Int = 14,
    val font: WidgetFont = WidgetFont.INTER,
    val weight: WidgetWeight = WidgetWeight.MEDIUM,
    val italic: Boolean = false,
    val color: Int? = null,
    val opacity: Int = 100,
    val letterSpacing: Int = 0,
    val lineHeightPct: Int = 100,
    val textCase: WidgetTextCase = WidgetTextCase.NORMAL,
    val paddingTop: Int = 0,
    val paddingBottom: Int = 0,
    val paddingHorizontal: Int = 0,
    val widthPct: Int = 100,
    val thicknessDp: Int = 1,
    val block: WidgetBlock = WidgetBlock.EXTRAS,
    val position: WidgetPosition = WidgetPosition.DEFAULT
)

@Serializable
internal enum class CornerPreset(val label: String, val radius: Int) {
    RECTANGULAR("Прямоугольный — 0 dp", 0),
    STRICT("Строгий — 4 dp", 4),
    MINIMAL("Минимальное скругление — 8 dp", 8),
    STANDARD("Стандартный — 16 dp", 16),
    SOFT("Мягкий — 24 dp", 24),
    STRONG("Сильное скругление — 32 dp", 32),
    MAX("Максимальное скругление — 48 dp", 48),
    CUSTOM("Пользовательский", -1);

    companion object {
        val selectable = listOf(RECTANGULAR, STRICT, MINIMAL, STANDARD, SOFT, STRONG, MAX)
        fun forRadius(radius: Int): CornerPreset = selectable.firstOrNull { it.radius == radius } ?: CUSTOM
    }
}

@Serializable
internal data class WidgetGeometry(
    val radius: Int = 24, val innerRadius: Int = 8, val border: Int = 1, val divider: Int = 1,
    val horizontal: Int = 16, val vertical: Int = 16, val gap: Int = 4, val inner: Int = 4, val shadow: Int = 0,
    val marginHorizontal: Int = 0, val marginVertical: Int = 0
) {
    fun outerMargin(size: Float, requested: Int): Int = minOf(requested, (size * .10f).toInt())
}

@Serializable
internal data class WidgetIcon(
    val size: Int = 18, val radius: Int = 21, val align: WidgetAlign = WidgetAlign.START, val mono: Boolean = false
)

@Serializable
internal enum class TimerFormat(val label: String) {
    UNTIL_END("До конца урока 7 минут"), LEFT_LONG("Осталось 7 минут"), LEFT_SHORT("Осталось 7 мин"),
    UNTIL_SHORT("До конца: 7 мин"), MINUTES("7 мин"), DIGITAL("07:00"), UNITS("7м 00с"),
    TO_CLOCK("До 11:30"), END_CLOCK("11:30"), ELAPSED_PERCENT("84% урока прошло"),
    REMAINING_PERCENT("16% осталось"), PROGRESS_ONLY("Только индикатор"),
    BOTH("Время и индикатор"), CUSTOM("Свой шаблон")
}

@Serializable
internal data class WidgetTimer(
    val format: TimerFormat = TimerFormat.DIGITAL, val seconds: Boolean = true, val units: Boolean = true,
    val showStart: Boolean = false, val showEnd: Boolean = false, val showDuration: Boolean = false,
    val elapsed: Boolean = false, val remaining: Boolean = true, val zeros: Boolean = true, val short: Boolean = false,
    val live: Boolean = true, val liveLabel: Boolean = true, val pattern: String = "{remaining_time} · {subject}"
) {
    fun liveSupported() = live && seconds && !elapsed && remaining &&
        format in setOf(TimerFormat.DIGITAL, TimerFormat.BOTH)
}

@Serializable
internal enum class ProgressMode(val label: String) {
    BAR("Полоса"), LINE("Тонкая линия"), THICK("Толстая полоса"), SEGMENTS("Сегменты"),
    CIRCLE("Кольцо"), PERCENT("Процент"), COMBINED("Полоса и процент"), OFF("Отключён")
}

@Serializable
internal data class WidgetProgress(
    val mode: ProgressMode = ProgressMode.BAR, val height: Int = 2, val width: Int = 100,
    val radius: Int = 14, val segments: Int = 8, val spacing: Int = 2,
    val reverse: Boolean = false, val decreasing: Boolean = false, val percent: Boolean = false,
    val elapsed: Boolean = false, val remaining: Boolean = false, val align: WidgetAlign = WidgetAlign.START
)

@Serializable
internal data class ColorThreshold(val minutes: Int, val color: Int)

@Serializable
internal data class WidgetRules(
    val enabled: Boolean = false,
    val targets: Set<WidgetInk> = setOf(WidgetInk.TIMER, WidgetInk.PROGRESS),
    val rules: Map<Phase, List<ColorThreshold>> = emptyMap()
) {
    fun forPhase(phase: Phase) = rules[phase] ?: when (phase) {
        Phase.LESSON -> defaults
        Phase.BREAK, Phase.BEFORE -> emptyList()
        else -> emptyList()
    }

    fun color(phase: Phase, seconds: Long): Int? =
        if (!enabled) null else forPhase(phase).filter { seconds <= it.minutes * 60L }.minByOrNull { it.minutes }?.color

    fun next(phase: Phase, now: ZonedDateTime, end: ZonedDateTime): ZonedDateTime? =
        if (!enabled || targets.isEmpty()) null else forPhase(phase).map { end.minusMinutes(it.minutes.toLong()) }
            .filter { it > now && it < end }.minOrNull()

    companion object {
        val editable = setOf(Phase.LESSON, Phase.BREAK, Phase.BEFORE)
        val defaults = listOf(ColorThreshold(1440, 0xFF0A84FF.toInt()), ColorThreshold(20, 0xFF33D28B.toInt()),
            ColorThreshold(10, 0xFFEACD55.toInt()), ColorThreshold(5, 0xFFFF9E53.toInt()),
            ColorThreshold(2, 0xFFFF656B.toInt()))
    }
}

@Serializable
internal enum class WidgetAction(val label: String) {
    AUTO("По содержимому"), HOME("Расписание (сегодня)"), SCHEDULE("Расписание"), LESSON("Текущий урок"),
    GRADES("Оценки"), TASKS("Задания"), EDITOR("Редактор виджета"), REFRESH("Обновить"), NONE("Без действия")
}

@Serializable
internal data class WidgetBehavior(
    val tap: WidgetAction = WidgetAction.AUTO, val subjectTap: WidgetAction = WidgetAction.AUTO, val refreshMinutes: Int = 1
)

@Serializable
internal enum class WidgetState(val label: String) {
    BEFORE("До уроков"), LESSON("Урок"), BREAK("Перемена"), WAITING("До следующего урока"),
    AFTER("День завершён"), FREE("Выходной"), EMPTY("Без расписания")
}

internal fun Phase.widgetState(configured: Boolean) = when (this) {
    Phase.BEFORE -> WidgetState.BEFORE
    Phase.LESSON -> WidgetState.LESSON
    Phase.BREAK -> WidgetState.BREAK
    Phase.WAITING -> WidgetState.WAITING
    Phase.AFTER -> WidgetState.AFTER
    Phase.FREE -> if (configured) WidgetState.FREE else WidgetState.EMPTY
}

@Serializable
internal data class StateStyle(
    val title: String = "", val color: Int? = null, val hidden: Set<WidgetField> = emptySet()
)

private val common = setOf(WidgetField.CURRENT, WidgetField.SUBJECT, WidgetField.ICON, WidgetField.ROOM,
            WidgetField.NUMBER, WidgetField.START, WidgetField.END, WidgetField.TIMER, WidgetField.PROGRESS,
            WidgetField.WEEKDAY, WidgetField.STATUS)

@Serializable
internal enum class WidgetTemplate(val label: String, val order: List<WidgetBlock>, val fields: Set<WidgetField>) {
    MINIMAL("Минималистичный", listOf(WidgetBlock.CURRENT, WidgetBlock.TIMER),
        setOf(WidgetField.CURRENT, WidgetField.SUBJECT, WidgetField.TIMER)),
    INFO("Информационный", listOf(WidgetBlock.HEADER, WidgetBlock.CURRENT, WidgetBlock.TIMER, WidgetBlock.PROGRESS),
        common),
    TIMER("Таймер", listOf(WidgetBlock.TIMER, WidgetBlock.CURRENT, WidgetBlock.PROGRESS), common),
    TABLE("Расписание", listOf(WidgetBlock.HEADER, WidgetBlock.TIMER, WidgetBlock.TABLE, WidgetBlock.STATS),
        common + setOf(WidgetField.TABLE, WidgetField.DATE, WidgetField.COMPLETED, WidgetField.TOTAL, WidgetField.NEXT)),
    DUO("Текущий и следующий", listOf(WidgetBlock.HEADER, WidgetBlock.CURRENT, WidgetBlock.TIMER, WidgetBlock.PROGRESS, WidgetBlock.NEXT),
        common + WidgetField.NEXT),
    COMPACT("Компактный", listOf(WidgetBlock.CURRENT, WidgetBlock.TIMER, WidgetBlock.HEADER), common),
    DAY_PROGRESS("Прогресс дня", listOf(WidgetBlock.HEADER, WidgetBlock.STATS, WidgetBlock.CURRENT, WidgetBlock.TIMER),
        common + setOf(WidgetField.COMPLETED, WidgetField.REMAINING, WidgetField.TOTAL, WidgetField.DAY_END)),
    GRADES("Успеваемость", listOf(WidgetBlock.EXTRAS, WidgetBlock.HEADER),
        setOf(WidgetField.AVERAGE, WidgetField.LABELS)),
    CUSTOM("Пользовательский", WidgetBlock.entries.toList(), common);


}

@Serializable
internal enum class WidgetPreset(val label: String) {
    AMOLED("AMOLED Black"), LIQUID_GLASS("Liquid Glass"), TRANSPARENT("Transparent"),
    TRANSPARENT_DARK("Transparent Dark"), TRANSPARENT_LIGHT("Transparent Light"), GRAPHITE("Graphite"),
    SNOW("Snow"), MONO("Monochrome"), MATERIAL("Material You"), SUBJECT("Subject Colors"),
    MIDNIGHT("Midnight Blue"), EMERALD("Emerald"), PURPLE("Purple"), MINIMAL("Ultra Minimal"), CUSTOM("Custom")
}

@Serializable
internal enum class WidgetLayoutMode(val label: String) {
    AUTO("Автоматически"), STACK("Вертикальная"), PANEL("Панель с таймером"), AGENDA("Расписание дня")
}

@Serializable
internal enum class WidgetVerticalAlign { TOP, CENTER, BOTTOM }

@Serializable
internal data class WidgetAdaptation(
    val text: Boolean = true,
    val progress: Boolean = true,
    val fillSpace: Boolean = true,
    val layout: WidgetLayoutMode = WidgetLayoutMode.AUTO,
    val verticalAlign: WidgetVerticalAlign? = null
)

@Serializable
internal enum class GlowPreset(val label: String, val radius: Int, val intensity: Int, val opacity: Int) {
    OFF("Выключено", 0, 0, 0),
    SUBTLE("Едва заметное", 2, 30, 35),
    SOFT("Мягкое", 4, 55, 55),
    NEON("Неоновое", 6, 80, 80),
    INTENSE("Интенсивное", 8, 100, 95),
    CUSTOM("Пользовательское", 5, 75, 75);

    companion object {
        fun match(glow: WidgetGlow): GlowPreset = when {
            !glow.enabled -> OFF
            glow.customMode -> CUSTOM
            else -> entries.firstOrNull {
                it != OFF && it != CUSTOM &&
                    glow.radius == it.radius && glow.intensity == it.intensity && glow.opacity == it.opacity
            } ?: CUSTOM
        }
    }
}

@Serializable
internal enum class GlowColorSource(val label: String) {
    CUSTOM("Свой цвет"),
    TEXT("Цвет текста"),
    SUBJECT("Цвет предмета"),
    DYNAMIC_TIMER("Динамический цвет таймера")
}

@Serializable
internal enum class GlowTarget(val label: String) {
    CURRENT_SUBJECT("Название текущего предмета"),
    NEXT_SUBJECT("Название следующего предмета"),
    LESSON_TIMER("Таймер до конца урока"),
    BREAK_TIMER("Таймер до конца перемены"),
    DATE("Дата"),
    WEEKDAY("День недели"),
    LESSON_NUMBER("Номер урока"),
    ROOM("Номер кабинета"),
    LESSON_TIME("Время начала и окончания урока"),
    HEADERS("Заголовки"),
    SECONDARY("Второстепенные надписи"),
    AGENDA_SUBJECT("Названия предметов в расписании"),
    ICONS("Иконки"), PROGRESS("Индикатор прогресса"), CONTOURS("Контуры и разделители");

    companion object {
        val defaults = GlowTarget.entries.toSet()
        fun fromRoles(roles: Set<WidgetText>): Set<GlowTarget> = buildSet {
            if (WidgetText.SUBJECT in roles || WidgetText.GRADE in roles) add(CURRENT_SUBJECT)
            if (WidgetText.NEXT in roles) add(NEXT_SUBJECT)
            if (WidgetText.TIMER in roles) { add(LESSON_TIMER); add(BREAK_TIMER) }
            if (WidgetText.DATE in roles) { add(DATE); add(WEEKDAY) }
            if (WidgetText.TITLE in roles) { add(HEADERS); add(LESSON_NUMBER) }
            if (WidgetText.ROOM in roles) add(ROOM)
            if (WidgetText.TIME in roles) add(LESSON_TIME)
            if (WidgetText.NOTE in roles) { add(SECONDARY); add(AGENDA_SUBJECT) }
        }
    }
}

@Serializable
internal data class WidgetGlow(
    val enabled: Boolean = false,
    val color: Int = 0xFF30D158.toInt(),
    val intensity: Int = 55,
    val radius: Int = 4,
    val opacity: Int = 55,
    val roles: Set<WidgetText> = WidgetText.entries.toSet(),
    val colorSource: GlowColorSource = GlowColorSource.CUSTOM,
    val targets: Set<GlowTarget>? = null,
    val customMode: Boolean = false
) {
    fun effectiveTargets(): Set<GlowTarget> = targets ?: GlowTarget.fromRoles(roles)

    fun hasTarget(target: GlowTarget): Boolean = enabled && target in effectiveTargets()

    fun withTarget(target: GlowTarget, active: Boolean): WidgetGlow {
        val current = effectiveTargets()
        return copy(targets = if (active) current + target else current - target)
    }

    fun applyToAll(): WidgetGlow = copy(enabled = true, targets = GlowTarget.entries.toSet())

    fun clearTargets(): WidgetGlow = copy(targets = emptySet())

    fun withCustomColor(argb: Int): WidgetGlow = copy(
        enabled = true,
        customMode = true,
        colorSource = GlowColorSource.CUSTOM,
        color = argb,
        radius = if (radius <= 0) GlowPreset.CUSTOM.radius else radius,
        intensity = if (intensity <= 0) GlowPreset.CUSTOM.intensity else intensity,
        opacity = if (opacity <= 0) GlowPreset.CUSTOM.opacity else opacity
    )

    fun withColorSource(source: GlowColorSource): WidgetGlow = copy(
        enabled = true,
        customMode = true,
        colorSource = source,
        radius = if (radius <= 0) GlowPreset.CUSTOM.radius else radius,
        intensity = if (intensity <= 0) GlowPreset.CUSTOM.intensity else intensity,
        opacity = if (opacity <= 0) GlowPreset.CUSTOM.opacity else opacity
    )

    fun withCustomMetrics(
        newIntensity: Int = intensity,
        newRadius: Int = radius,
        newOpacity: Int = opacity
    ): WidgetGlow = copy(
        enabled = true,
        customMode = true,
        intensity = newIntensity,
        radius = newRadius,
        opacity = newOpacity
    )

    fun preset(preset: GlowPreset): WidgetGlow = when (preset) {
        GlowPreset.OFF -> copy(enabled = false, customMode = false)
        GlowPreset.CUSTOM -> copy(
            enabled = true,
            customMode = true,
            radius = if (radius <= 0) GlowPreset.CUSTOM.radius else radius,
            intensity = if (intensity <= 0) GlowPreset.CUSTOM.intensity else intensity,
            opacity = if (opacity <= 0) GlowPreset.CUSTOM.opacity else opacity
        )
        else -> copy(
            enabled = true,
            customMode = false,
            radius = preset.radius,
            intensity = preset.intensity,
            opacity = preset.opacity
        )
    }

    fun matches(preset: GlowPreset): Boolean = GlowPreset.match(this) == preset

    companion object {
        val editable = WidgetText.entries.toSet()

        /** Soft, non-acidic AMOLED glow applied uniformly across every widget element. */
        fun softAmoled(): WidgetGlow = WidgetGlow(
            enabled = true,
            color = 0xFF30D158.toInt(),
            intensity = GlowPreset.SOFT.intensity,
            radius = GlowPreset.SOFT.radius,
            opacity = GlowPreset.SOFT.opacity,
            roles = WidgetText.entries.toSet(),
            colorSource = GlowColorSource.TEXT,
            targets = GlowTarget.entries.toSet(),
            customMode = false
        )
    }
}

@Serializable
internal data class WidgetStyle(
    val preset: WidgetPreset = WidgetPreset.AMOLED,
    val colors: Map<WidgetInk, WidgetColor> = emptyMap(),
    val opacity: Map<WidgetInk, Int> = emptyMap(),
    val typography: Map<WidgetText, TextStyle> = emptyMap(),
    val geometry: WidgetGeometry = WidgetGeometry(),
    val icon: WidgetIcon = WidgetIcon(),
    val order: List<WidgetBlock> = WidgetBlock.entries.toList(),
    val fields: Set<WidgetField> = WidgetTemplate.INFO.fields,
    val scale: Int = 100, val rows: Int = 8,
    val timer: WidgetTimer = WidgetTimer(), val progress: WidgetProgress = WidgetProgress(),
    val dynamic: WidgetRules = WidgetRules(), val behavior: WidgetBehavior = WidgetBehavior(),
    val states: Map<WidgetState, StateStyle> = emptyMap(),
    val overallOpacity: Int = 100,
    val positions: Map<WidgetElement, WidgetPosition> = emptyMap(),
    val font: WidgetFont = WidgetFont.INTER,
    val adaptation: WidgetAdaptation = WidgetAdaptation(),
    val glow: WidgetGlow = WidgetGlow(colorSource = GlowColorSource.TEXT),
    val gradient: WidgetGradient = WidgetGradient(),
    val customLabels: Map<String, String> = emptyMap(),
    val richTexts: Map<WidgetText, List<WidgetStyledFragment>> = emptyMap(),
    val customItems: List<WidgetCustomItem> = emptyList(),
    val orientation: WidgetLayoutOrientation = WidgetLayoutOrientation.VERTICAL,
    val elementSpacing: Int = -1
) {
    fun alpha(ink: WidgetInk) = opacity[ink] ?: when (ink) {
        WidgetInk.CARD, WidgetInk.CURRENT_CARD, WidgetInk.NEXT_CARD, WidgetInk.TIMER_CARD -> 0
        WidgetInk.SHADOW -> 30
        else -> 100
    }
    fun text(role: WidgetText): TextStyle {
        val resolved = typography[role] ?: TextStyle(
            role.sp,
            font = font,
            weight = when (role) {
                WidgetText.SUBJECT, WidgetText.NEXT -> WidgetWeight.MEDIUM
                else -> WidgetWeight.REGULAR
            }
        )
        // Preserve per-element independent font when explicitly customized; otherwise follow widget-level font.
        return if (resolved.customFontOverride || resolved.font == font) resolved else resolved.copy(font = font)
    }
    fun withFont(value: WidgetFont) = copy(
        font = value,
        typography = typography.mapValues { (_, role) ->
            if (role.customFontOverride) role else role.copy(font = value)
        }
    )

    fun labelFor(key: String, defaultValue: String): String =
        customLabels[key]?.trim()?.takeIf { it.isNotEmpty() } ?: defaultValue

    fun hasCustomComposition(): Boolean =
        customItems.any { it.visible } || richTexts.isNotEmpty() || orientation == WidgetLayoutOrientation.HORIZONTAL

    fun effectiveGap(): Int = if (elementSpacing in 0..24) elementSpacing else geometry.gap

    fun template(value: WidgetTemplate) = copy(
        order = (value.order + WidgetBlock.entries).distinct(), fields = value.fields - WidgetField.ADD_GRADE, positions = emptyMap()
    )

    fun position(element: WidgetElement) = positions[element] ?: WidgetPosition.DEFAULT

    fun place(element: WidgetElement, position: WidgetPosition) =
        copy(positions = if (position == WidgetPosition.DEFAULT) positions - element else positions + (element to position))

    /** Applies visual styling from [source] while preserving widget-specific layout and actions. */
    fun withVisualsFrom(source: WidgetStyle): WidgetStyle = source.copy(
        order = order,
        fields = fields,
        positions = positions,
        adaptation = source.adaptation.copy(layout = adaptation.layout),
        rows = rows,
        behavior = behavior,
        customItems = customItems,
        orientation = orientation
    )

    fun maxTextSp(width: Float, height: Float): Float =
        WidgetDimensions(width, height, 1f, this).textCap

    fun availableTextSp(width: Float, height: Float, fontScale: Float): Float {
        val marginY = minOf(geometry.vertical + geometry.shadow / 2, (height * .14f).toInt())
        val verticalBudget = (height - marginY * 2).coerceAtLeast(18f)
        val cap = maxTextSp(width, height)
        return if (height < 64f && width >= 130f && WidgetField.TIMER in fields && WidgetField.CURRENT in fields)
            ((verticalBudget - geometry.gap - 2) / (fontScale * 2.52f)).coerceIn(9f, cap)
        else minOf(cap, (verticalBudget / (fontScale * 1.45f)).coerceAtLeast(10f))
    }

    fun supportsLiveAt(width: Float, height: Float, fontScale: Float): Boolean {
        val contentWidth = width - 2 * geometry.outerMargin(width, geometry.marginHorizontal)
        val contentHeight = height - 2 * geometry.outerMargin(height, geometry.marginVertical)
        return timer.liveSupported() && contentWidth >= 75f && contentHeight >= 37f &&
            (contentHeight < 64f && contentWidth >= 140f || availableTextSp(contentWidth, contentHeight, fontScale) >= 11f)
    }

    fun theme(value: WidgetPreset): WidgetStyle {
        if (value == WidgetPreset.CUSTOM) return copy(preset = value)
        val resolved = withFont(font).copy(preset = value, colors = emptyMap(), opacity = emptyMap())
        return when (value) {
            WidgetPreset.LIQUID_GLASS -> resolved.copy(
                opacity = mapOf(WidgetInk.BACKGROUND to 72, WidgetInk.DIVIDER to 40, WidgetInk.SHADOW to 0),
                geometry = geometry.copy(border = 1, shadow = 0),
                gradient = WidgetGradient(enabled = false)
            )
            WidgetPreset.TRANSPARENT -> resolved.copy(
                opacity = mapOf(
                    WidgetInk.BACKGROUND to 0,
                    WidgetInk.CARD to 0,
                    WidgetInk.CURRENT_CARD to 0,
                    WidgetInk.NEXT_CARD to 0,
                    WidgetInk.TIMER_CARD to 0,
                    WidgetInk.SHADOW to 0
                ),
                geometry = geometry.copy(border = 0, shadow = 0),
                gradient = WidgetGradient(enabled = false)
            )
            WidgetPreset.TRANSPARENT_DARK, WidgetPreset.TRANSPARENT_LIGHT ->
                resolved.copy(opacity = mapOf(WidgetInk.BACKGROUND to 55), gradient = WidgetGradient(enabled = false))
            WidgetPreset.MINIMAL -> resolved.template(WidgetTemplate.MINIMAL)
            else -> resolved.copy(gradient = WidgetGradient(enabled = false))
        }
    }

    /** Applies one of the 3 curated Widget Designer themes with unified font & soft AMOLED glow. */
    fun designerTheme(value: WidgetPreset): WidgetStyle = when (value) {
        WidgetPreset.SNOW -> theme(WidgetPreset.SNOW).copy(
            geometry = geometry.copy(border = 1, shadow = 0),
            glow = WidgetGlow(colorSource = GlowColorSource.TEXT)
        )
        WidgetPreset.LIQUID_GLASS -> theme(WidgetPreset.LIQUID_GLASS).copy(
            glow = WidgetGlow.softAmoled()
        )
        else -> theme(WidgetPreset.AMOLED).copy(
            opacity = mapOf(WidgetInk.BORDER to 75),
            geometry = geometry.copy(border = 1, shadow = 0),
            glow = WidgetGlow.softAmoled()
        )
    }

    fun upgradedFrom151(): WidgetStyle {
        val updatedTimer = timer.copy(live = timer.live || timer.copy(live = true).liveSupported())
        if (preset != WidgetPreset.LIQUID_GLASS) return copy(timer = updatedTimer)
        val defaults = theme(WidgetPreset.LIQUID_GLASS)
        val oldGlass = mapOf(
            WidgetInk.BACKGROUND to 58, WidgetInk.CARD to 24, WidgetInk.CURRENT_CARD to 28,
            WidgetInk.NEXT_CARD to 22, WidgetInk.TIMER_CARD to 32, WidgetInk.BORDER to 90,
            WidgetInk.DIVIDER to 45, WidgetInk.SHADOW to 36
        )
        val customAlpha = opacity.filter { (role, value) -> oldGlass[role] != value }
        return copy(
            timer = updatedTimer,
            opacity = defaults.opacity + customAlpha,
            geometry = geometry.copy(shadow = if (geometry.shadow == 5) defaults.geometry.shadow else geometry.shadow)
        )
    }

    fun upgradedForAdaptiveWidgets(): WidgetStyle = copy(
        typography = typography.mapValues { (_, role) ->
            if (role.font == WidgetFont.SYSTEM) role.copy(font = WidgetFont.INTER) else role
        }
    )

    fun checked(): WidgetStyle {
        require(order.size <= WidgetBlock.entries.size && order.distinct().size == order.size)
        require(overallOpacity in 0..100 && scale in 65..130 && rows in 1..24 && opacity.values.all { it in 0..100 })
        require(typography.values.all {
            it.size in 9..36 && it.lines in 1..4 && it.opacity in 0..100 &&
                it.letterSpacing in -5..30 && it.lineHeightPct in 80..180 &&
                it.paddingTop in 0..16 && it.paddingBottom in 0..16 && it.paddingHorizontal in 0..16
        })
        require(gradient.angle in 0..360 && elementSpacing in -1..24)
        require(customLabels.size <= 16 && customLabels.values.all { it.length <= 120 })
        require(richTexts.values.all { frags ->
            frags.size <= 16 && frags.all { f ->
                f.text.length <= 120 && (f.sizeSp == null || f.sizeSp in 8..44) &&
                    f.opacity in 0..100 && f.letterSpacing in -5..30
            }
        })
        require(customItems.size <= 16 && customItems.all { item ->
            item.id.length in 1..64 && item.text.length <= 160 && item.sizeSp in 8..44 &&
                item.opacity in 0..100 && item.letterSpacing in -5..30 && item.lineHeightPct in 80..180 &&
                item.paddingTop in 0..16 && item.paddingBottom in 0..16 && item.paddingHorizontal in 0..16 &&
                item.widthPct in 20..100 && item.thicknessDp in 1..48 &&
                item.fragments.size <= 16 && item.fragments.all { f ->
                    f.text.length <= 120 && (f.sizeSp == null || f.sizeSp in 8..44) &&
                        f.opacity in 0..100 && f.letterSpacing in -5..30
                }
        })
        require(with(geometry) { radius in 0..48 && innerRadius in 0..24 && border in 0..6 && divider in 0..4 &&
            horizontal in 0..22 && vertical in 0..22 && gap in 0..12 && inner in 0..10 && shadow in 0..8 &&
            marginHorizontal in 0..12 && marginVertical in 0..12 })
        require(glow.intensity in 0..100 && glow.opacity in 0..100 && glow.radius in 0..12 &&
            glow.roles.all { it in WidgetGlow.editable })
        require(icon.size in 10..42 && icon.radius in 0..21 && timer.pattern.length <= 160)
        require(with(progress) { height in 1..20 && width in 20..100 && radius in 0..14 && segments in 2..16 && spacing in 0..8 })
        require(behavior.refreshMinutes in 1..15 && states.values.all { it.title.length <= 72 })
        require(dynamic.rules.keys.all { it in WidgetRules.editable } && dynamic.rules.values.all { rules ->
            rules.size <= 12 && rules.all { it.minutes in 1..1440 } && rules.map { it.minutes }.distinct().size == rules.size
        })
        return this
    }

    fun nextTick(now: ZonedDateTime, end: ZonedDateTime?, phase: Phase, liveAllowed: Boolean = true): ZonedDateTime? {
        end ?: return null
        val threshold = dynamic.next(phase, now, end)
        val visible = fields - states[phase.widgetState(configured = true)]?.hidden.orEmpty()
        val liveActive = liveAllowed && timer.liveSupported() && richTexts[WidgetText.TIMER].isNullOrEmpty()
        val needsTimer = (WidgetField.TIMER in visible && (timer.elapsed || timer.format in tickingFormats && !liveActive)) ||
            (WidgetField.NEXT_START in visible && phase in setOf(Phase.BEFORE, Phase.BREAK, Phase.WAITING, Phase.LESSON))
        val needsProgress = phase == Phase.LESSON && (WidgetField.PROGRESS in visible ||
            WidgetField.PERCENT in visible ||
            timer.format in setOf(TimerFormat.PROGRESS_ONLY, TimerFormat.BOTH)) &&
            progress.mode != ProgressMode.OFF
        val interval = if (needsTimer || needsProgress) {
            val step = if (needsTimer) behavior.refreshMinutes else maxOf(5, behavior.refreshMinutes)
            now.plusMinutes(step.toLong()).withSecond(0).withNano(0).takeIf { it < end }
        } else null
        return listOfNotNull(threshold, interval).minOrNull()
    }

    companion object {
        private val tickingFormats = setOf(TimerFormat.UNTIL_END, TimerFormat.LEFT_LONG, TimerFormat.LEFT_SHORT,
            TimerFormat.UNTIL_SHORT, TimerFormat.MINUTES, TimerFormat.DIGITAL, TimerFormat.UNITS,
            TimerFormat.ELAPSED_PERCENT, TimerFormat.REMAINING_PERCENT, TimerFormat.CUSTOM, TimerFormat.BOTH)
        fun forKind(kind: WidgetKind): WidgetStyle = when (kind) {
            WidgetKind.SMALL -> WidgetStyle(
                geometry = WidgetGeometry(radius = 24, innerRadius = 8, border = 1, horizontal = 16, vertical = 16, gap = 4),
                timer = WidgetTimer(liveLabel = false)
            ).template(WidgetTemplate.INFO)
            WidgetKind.STRIP -> WidgetStyle(
                scale = 92,
                geometry = WidgetGeometry(radius = 20, innerRadius = 8, border = 1, horizontal = 16, vertical = 8, gap = 4),
                timer = WidgetTimer(liveLabel = false)
            ).template(WidgetTemplate.COMPACT)
            WidgetKind.WIDE -> WidgetStyle(
                geometry = WidgetGeometry(radius = 24, innerRadius = 8, border = 1, horizontal = 16, vertical = 16, gap = 4),
                timer = WidgetTimer(liveLabel = false)
            ).template(WidgetTemplate.DUO)
            WidgetKind.DAY -> WidgetStyle(
                rows = 12,
                geometry = WidgetGeometry(radius = 24, innerRadius = 8, border = 1, horizontal = 16, vertical = 16, gap = 4),
                timer = WidgetTimer(liveLabel = false)
            ).template(WidgetTemplate.TABLE)
            WidgetKind.GRADES -> WidgetStyle(
                scale = 95,
                geometry = WidgetGeometry(radius = 20, innerRadius = 8, border = 1, horizontal = 16, vertical = 8, gap = 4),
                timer = WidgetTimer(liveLabel = false),
                behavior = WidgetBehavior(tap = WidgetAction.GRADES)
            ).template(WidgetTemplate.GRADES)
        }
    }
}

internal fun widgetDuration(seconds: Long, zeros: Boolean, showSeconds: Boolean, units: Boolean): String {
    val total = seconds.coerceAtLeast(0)
    val min = if (showSeconds) total / 60 else (total + 59) / 60
    val minText = if (zeros) min.toString().padStart(2, '0') else min.toString()
    val sec = (total % 60).toString().padStart(2, '0')
    return when {
        !showSeconds -> minText + if (units) " мин" else ""
        units -> "${minText}м ${sec}с"
        else -> "$minText:$sec"
    }
}

internal data class WidgetTiming(
    val remaining: Long, val elapsed: Long, val start: String, val end: String,
    val duration: Long, val progress: Int, val subject: String, val room: String
) {
    fun format(timer: WidgetTimer, caption: String = "", labelMinutes: Boolean = false): String {
        val left = remaining.coerceAtLeast(0)
        val minutes = (left + 59) / 60
        val minText = if (timer.short) "мин" else when {
            minutes % 100 in 11..14 -> "минут"
            minutes % 10 == 1L -> "минута"
            minutes % 10 in 2..4 -> "минуты"
            else -> "минут"
        }
        val minutesWithUnit = if (timer.units) "$minutes $minText" else minutes.toString()
        val shortMinutes = if (timer.units) "$minutes мин" else minutes.toString()
        val time = widgetDuration(left, timer.zeros, timer.seconds, !timer.seconds && timer.units)
        val leftWord = if (!timer.short && timer.units && minutes % 10 == 1L && minutes % 100 != 11L) "Осталась" else "Осталось"
        val labeled = timer.liveLabel && caption.isNotBlank() &&
            (timer.format in setOf(TimerFormat.DIGITAL, TimerFormat.BOTH) || labelMinutes)
        val text = when (timer.format) {
            TimerFormat.UNTIL_END -> "До конца: $minutesWithUnit"
            TimerFormat.LEFT_LONG -> "$leftWord $minutesWithUnit"
            TimerFormat.LEFT_SHORT -> "Осталось $shortMinutes"
            TimerFormat.UNTIL_SHORT -> "До конца: $shortMinutes"
            TimerFormat.MINUTES -> if (labeled) "$caption: $shortMinutes" else shortMinutes
            TimerFormat.DIGITAL, TimerFormat.BOTH -> if (labeled) "$caption: $time" else time
            TimerFormat.UNITS -> widgetDuration(left, timer.zeros, timer.seconds, timer.units)
            TimerFormat.TO_CLOCK -> "До $end"
            TimerFormat.END_CLOCK -> end
            TimerFormat.ELAPSED_PERCENT -> "${progress.coerceIn(0, 100)}% прошло"
            TimerFormat.REMAINING_PERCENT -> "${100 - progress.coerceIn(0, 100)}% осталось"
            TimerFormat.PROGRESS_ONLY -> ""
            TimerFormat.CUSTOM -> {
                val parts = mapOf("remaining_minutes" to minutes.toString(), "remaining_seconds" to left.toString(),
                    "remaining_time" to time, "elapsed_time" to widgetDuration(elapsed, timer.zeros, timer.seconds, false),
                    "start_time" to start, "end_time" to end, "duration" to (duration / 60).toString(),
                    "progress" to progress.coerceIn(0, 100).toString(), "subject" to subject, "room" to room)
                widgetToken.replace(timer.pattern) { parts[it.groupValues[1]] ?: it.value }
            }
        }
        return if (!timer.remaining && timer.format !in setOf(TimerFormat.TO_CLOCK, TimerFormat.END_CLOCK, TimerFormat.ELAPSED_PERCENT, TimerFormat.CUSTOM)) "" else text
    }
}
private val widgetToken = Regex("\\{([a-z_]+)\\}")
