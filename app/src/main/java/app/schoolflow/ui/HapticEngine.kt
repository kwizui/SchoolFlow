package app.schoolflow.ui

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.math.roundToInt

/**
 * Distinct tactile interaction patterns across School Flow.
 * Every pattern is calibrated to feel crisp, physical, and zero-buzz on Pixel/Samsung LRA motors
 * while degrading gracefully on standard Android 9–17 vibrators.
 */
enum class HapticPattern {
    TAP,
    NAV_TAB,
    DAY_SWITCH,
    TOGGLE_ON,
    TOGGLE_OFF,
    SELECT,
    SLIDER_STEP,
    ADD,
    DELETE,
    SUCCESS,
    ERROR,
    WIDGET_INTERACT,
    LONG_PRESS,
    DRAG_MOVE,
    OPEN_ELEMENT,
    CONFIRM
}

/** User-selectable haptic intensity levels (Section 2 of 1.8.4 Alpha). */
enum class HapticIntensityMode(val label: String, val legacyPercent: Int, val scale: Float) {
    OFF("Выключено", 0, 0f),
    WEAK("Слабая", 35, 0.35f),
    MEDIUM("Средняя", 65, 0.65f),
    STRONG("Сильная", 95, 0.95f),
    SYSTEM("Системная", 70, 0.70f);

    companion object {
        fun fromKey(key: String?): HapticIntensityMode? =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) }

        fun resolve(modeKey: String?, legacyEnabled: Boolean, legacyPercent: Int): HapticIntensityMode {
            fromKey(modeKey)?.let { parsed ->
                return if (!legacyEnabled && parsed != OFF) OFF else parsed
            }
            if (!legacyEnabled || legacyPercent <= 0) return OFF
            return when {
                legacyPercent <= 45 -> WEAK
                legacyPercent <= 78 -> MEDIUM
                else -> STRONG
            }
        }
    }
}

/** User-selectable tactile character profiles (Section 2 of 1.8.4 Alpha). */
enum class HapticStyleType(val label: String, val description: String) {
    ADAPTIVE("Адаптивный", "Автоматически подбирает эффект под каждое действие"),
    SYSTEM("Системный", "Стандартный тактильный отклик Android"),
    SOFT("Мягкий", "Деликатный мягкий импульс без резкого щелчка"),
    CRISP("Чёткий", "Выразительный физический щелчок"),
    LIGHT_CLICK("Лёгкий щелчок", "Сверхкороткое сухое касание"),
    DOUBLE_PULSE("Двойной импульс", "Два быстрых микроимпульса");

    companion object {
        fun fromKey(key: String?): HapticStyleType =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: ADAPTIVE
    }
}

/** Kept for backward compatibility with 1.8.3 unit tests and callers. */
enum class HapticIntensityPreset(val percent: Int, val label: String) {
    LIGHT(30, "Мягкий"),
    MEDIUM(65, "Средний"),
    STRONG(85, "Сильный"),
    MAX(100, "Максимум");

    companion object {
        fun matchingOrNull(percent: Int): HapticIntensityPreset? =
            entries.firstOrNull { it.percent == percent }

        fun describe(percent: Int): String = when {
            percent <= 0 -> "Выкл."
            percent <= 40 -> "Мягкий"
            percent <= 75 -> "Средний"
            percent <= 92 -> "Сильный"
            else -> "Максимум"
        }
    }
}

/** Hardware capability snapshot queried once from Android Vibrator / VibratorManager. */
data class HapticCapabilities(
    val hasVibrator: Boolean,
    val hasAmplitudeControl: Boolean,
    val supportsPredefinedEffects: Boolean,
    val supportsPrimitives: Boolean,
    val supportedPrimitiveIds: Set<Int> = emptySet(),
    val systemHapticsEnabled: Boolean = true,
    val sdkInt: Int = Build.VERSION.SDK_INT
) {
    fun supportsStyle(style: HapticStyleType): Boolean {
        if (!hasVibrator) return style == HapticStyleType.SYSTEM
        return when (style) {
            HapticStyleType.SYSTEM, HapticStyleType.ADAPTIVE -> true
            HapticStyleType.SOFT, HapticStyleType.CRISP, HapticStyleType.LIGHT_CLICK, HapticStyleType.DOUBLE_PULSE ->
                supportsPrimitives || supportsPredefinedEffects || hasAmplitudeControl
        }
    }

    fun supportsIntensity(mode: HapticIntensityMode): Boolean = when (mode) {
        HapticIntensityMode.OFF, HapticIntensityMode.SYSTEM -> true
        HapticIntensityMode.WEAK, HapticIntensityMode.MEDIUM, HapticIntensityMode.STRONG -> hasVibrator
    }
}

data class HapticPrimitiveStep(
    val primitiveId: Int,
    val scale: Float,
    val delayMs: Int = 0
)

/** Resolved native execution plan chosen by [HapticPlanner.resolve]. */
sealed class HapticExecution {
    data object Silent : HapticExecution()
    data class ViewSystem(val feedbackConstant: Int) : HapticExecution()
    data class PrimitiveComposition(val steps: List<HapticPrimitiveStep>) : HapticExecution()
    data class Predefined(val effectId: Int) : HapticExecution()
    data class Waveform(val plan: HapticWaveformPlan) : HapticExecution()
}

data class HapticWaveformPlan(
    val timingsMs: LongArray,
    val amplitudes: IntArray,
    val isSilent: Boolean = false,
    val usesHardwareAmplitude: Boolean = false
) {
    val totalDurationMs: Long
        get() = timingsMs.sum()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticWaveformPlan) return false
        return timingsMs.contentEquals(other.timingsMs) &&
            amplitudes.contentEquals(other.amplitudes) &&
            isSilent == other.isSilent &&
            usesHardwareAmplitude == other.usesHardwareAmplitude
    }

    override fun hashCode(): Int {
        var result = timingsMs.contentHashCode()
        result = 31 * result + amplitudes.contentHashCode()
        result = 31 * result + isSilent.hashCode()
        result = 31 * result + usesHardwareAmplitude.hashCode()
        return result
    }
}

/**
 * Pure, hardware-aware haptic planner compatible with Android 9–17 (API 28–37).
 * Priority on modern LRA hardware (Pixel / Samsung flagships):
 * 1. View.performHapticFeedback(HapticFeedbackConstants) when SYSTEM intensity/type is selected.
 * 2. VibrationEffect.Composition primitives (PRIMITIVE_LOW_TICK / TICK / CLICK / THUD / QUICK_RISE / QUICK_FALL) on API 30+.
 * 3. VibrationEffect.createPredefined (EFFECT_TICK / CLICK / DOUBLE_CLICK / HEAVY_CLICK) on API 29+.
 * 4. Calibrated short micro-pulse waveforms (6–24ms, zero buzzing) with amplitude or duration fallback.
 */
object HapticPlanner {
    // Stable Android API 30+ primitive constants mirrored for pure JVM testing without Android stubs
    const val PRIM_CLICK = 1       // VibrationEffect.Composition.PRIMITIVE_CLICK
    const val PRIM_THUD = 2        // VibrationEffect.Composition.PRIMITIVE_THUD
    const val PRIM_QUICK_RISE = 4  // VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
    const val PRIM_QUICK_FALL = 6  // VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
    const val PRIM_TICK = 7        // VibrationEffect.Composition.PRIMITIVE_TICK
    const val PRIM_LOW_TICK = 8    // VibrationEffect.Composition.PRIMITIVE_LOW_TICK

    const val EFFECT_CLICK_ID = 0        // VibrationEffect.EFFECT_CLICK
    const val EFFECT_DOUBLE_CLICK_ID = 1 // VibrationEffect.EFFECT_DOUBLE_CLICK
    const val EFFECT_TICK_ID = 2         // VibrationEffect.EFFECT_TICK
    const val EFFECT_HEAVY_CLICK_ID = 5  // VibrationEffect.EFFECT_HEAVY_CLICK

    private data class PulseSpec(
        val timings: LongArray,
        val baseAmplitudes: IntArray,
        val minCooldownMs: Long
    )

    private fun specFor(pattern: HapticPattern): PulseSpec = when (pattern) {
        HapticPattern.TAP -> PulseSpec(longArrayOf(0L, 9L), intArrayOf(0, 92), 24L)
        HapticPattern.NAV_TAB -> PulseSpec(longArrayOf(0L, 10L), intArrayOf(0, 108), 26L)
        HapticPattern.DAY_SWITCH -> PulseSpec(longArrayOf(0L, 8L), intArrayOf(0, 86), 22L)
        HapticPattern.TOGGLE_ON -> PulseSpec(longArrayOf(0L, 8L, 18L, 12L), intArrayOf(0, 95, 0, 165), 30L)
        HapticPattern.TOGGLE_OFF -> PulseSpec(longArrayOf(0L, 9L), intArrayOf(0, 80), 30L)
        HapticPattern.SELECT -> PulseSpec(longArrayOf(0L, 8L), intArrayOf(0, 84), 22L)
        HapticPattern.SLIDER_STEP -> PulseSpec(longArrayOf(0L, 6L), intArrayOf(0, 66), 16L)
        HapticPattern.ADD -> PulseSpec(longArrayOf(0L, 10L, 20L, 14L), intArrayOf(0, 120, 0, 180), 40L)
        HapticPattern.DELETE -> PulseSpec(longArrayOf(0L, 14L, 24L, 12L), intArrayOf(0, 185, 0, 125), 45L)
        HapticPattern.SUCCESS -> PulseSpec(longArrayOf(0L, 10L, 24L, 16L), intArrayOf(0, 125, 0, 205), 50L)
        HapticPattern.CONFIRM -> PulseSpec(longArrayOf(0L, 10L, 22L, 15L), intArrayOf(0, 120, 0, 195), 45L)
        HapticPattern.ERROR -> PulseSpec(longArrayOf(0L, 14L, 26L, 14L, 26L, 18L), intArrayOf(0, 215, 0, 195, 0, 235), 60L)
        HapticPattern.WIDGET_INTERACT -> PulseSpec(longArrayOf(0L, 9L), intArrayOf(0, 104), 22L)
        HapticPattern.LONG_PRESS -> PulseSpec(longArrayOf(0L, 18L), intArrayOf(0, 195), 50L)
        HapticPattern.DRAG_MOVE -> PulseSpec(longArrayOf(0L, 8L), intArrayOf(0, 96), 24L)
        HapticPattern.OPEN_ELEMENT -> PulseSpec(longArrayOf(0L, 8L), intArrayOf(0, 88), 24L)
    }

    fun minCooldownMs(pattern: HapticPattern): Long = specFor(pattern).minCooldownMs

    fun viewFeedbackConstant(pattern: HapticPattern, sdkInt: Int = Build.VERSION.SDK_INT): Int = when (pattern) {
        HapticPattern.TAP -> HapticFeedbackConstants.KEYBOARD_TAP
        HapticPattern.NAV_TAB, HapticPattern.DAY_SWITCH ->
            if (sdkInt >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
        HapticPattern.SLIDER_STEP ->
            if (sdkInt >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
        HapticPattern.TOGGLE_ON ->
            if (sdkInt >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CONTEXT_CLICK
        HapticPattern.TOGGLE_OFF ->
            if (sdkInt >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
        HapticPattern.SELECT, HapticPattern.WIDGET_INTERACT, HapticPattern.OPEN_ELEMENT ->
            HapticFeedbackConstants.CONTEXT_CLICK
        HapticPattern.DRAG_MOVE ->
            if (sdkInt >= 30) HapticFeedbackConstants.GESTURE_START else HapticFeedbackConstants.CLOCK_TICK
        HapticPattern.ADD, HapticPattern.SUCCESS, HapticPattern.CONFIRM ->
            if (sdkInt >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
        HapticPattern.DELETE, HapticPattern.ERROR ->
            if (sdkInt >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
        HapticPattern.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
    }

    fun resolve(
        pattern: HapticPattern,
        intensityMode: HapticIntensityMode,
        styleType: HapticStyleType,
        capabilities: HapticCapabilities,
        respectSystemSetting: Boolean = true
    ): HapticExecution {
        if (intensityMode == HapticIntensityMode.OFF) return HapticExecution.Silent
        if (!capabilities.hasVibrator) return HapticExecution.Silent
        if (respectSystemSetting && !capabilities.systemHapticsEnabled) return HapticExecution.Silent

        // 1. Explicit SYSTEM intensity or SYSTEM style -> native View HapticFeedbackConstants
        if (intensityMode == HapticIntensityMode.SYSTEM || styleType == HapticStyleType.SYSTEM) {
            return HapticExecution.ViewSystem(viewFeedbackConstant(pattern, capabilities.sdkInt))
        }

        val scale = intensityMode.scale.coerceIn(0.15f, 1.0f)

        // 2. Modern LRA primitive composition (Pixel, Samsung Galaxy S/Z, API 30+)
        if (capabilities.sdkInt >= 30 && capabilities.supportsPrimitives && capabilities.supportedPrimitiveIds.isNotEmpty()) {
            val steps = buildPrimitiveSteps(pattern, styleType, scale, capabilities.supportedPrimitiveIds)
            if (steps.isNotEmpty()) {
                return HapticExecution.PrimitiveComposition(steps)
            }
        }

        // 3. Hardware predefined effects (API 29+) when amplitude customization isn't available or system effect is cleaner
        if (capabilities.sdkInt >= 29 && capabilities.supportsPredefinedEffects && !capabilities.hasAmplitudeControl) {
            val effectId = predefinedEffectFor(pattern, styleType, intensityMode)
            return HapticExecution.Predefined(effectId)
        }

        // 4. Short calibrated micro-pulse waveform (respects intensity & style without long buzzing)
        val effectivePattern = when (styleType) {
            HapticStyleType.SOFT -> if (pattern == HapticPattern.ERROR) HapticPattern.DELETE else HapticPattern.SELECT
            HapticStyleType.LIGHT_CLICK -> HapticPattern.SLIDER_STEP
            HapticStyleType.DOUBLE_PULSE -> if (pattern == HapticPattern.ERROR) HapticPattern.ERROR else HapticPattern.ADD
            HapticStyleType.CRISP -> if (pattern == HapticPattern.SLIDER_STEP) HapticPattern.TAP else pattern
            HapticStyleType.ADAPTIVE, HapticStyleType.SYSTEM -> pattern
        }
        val adjustedPercent = when (styleType) {
            HapticStyleType.SOFT -> (intensityMode.legacyPercent * 0.72f).roundToInt().coerceIn(15, 100)
            HapticStyleType.LIGHT_CLICK -> (intensityMode.legacyPercent * 0.80f).roundToInt().coerceIn(18, 100)
            HapticStyleType.CRISP -> (intensityMode.legacyPercent * 1.08f).roundToInt().coerceIn(25, 100)
            else -> intensityMode.legacyPercent
        }
        val wf = plan(effectivePattern, adjustedPercent, capabilities.hasAmplitudeControl)
        return if (wf.isSilent) HapticExecution.Silent else HapticExecution.Waveform(wf)
    }

    private fun pickPrimitive(supported: Set<Int>, vararg preferred: Int): Int? =
        preferred.firstOrNull { it in supported }

    private fun buildPrimitiveSteps(
        pattern: HapticPattern,
        styleType: HapticStyleType,
        scale: Float,
        supported: Set<Int>
    ): List<HapticPrimitiveStep> {
        val lowTick = pickPrimitive(supported, PRIM_LOW_TICK, PRIM_TICK, PRIM_CLICK) ?: return emptyList()
        val tick = pickPrimitive(supported, PRIM_TICK, PRIM_LOW_TICK, PRIM_CLICK) ?: return emptyList()
        val click = pickPrimitive(supported, PRIM_CLICK, PRIM_TICK) ?: return emptyList()
        val thud = pickPrimitive(supported, PRIM_THUD, PRIM_CLICK, PRIM_LOW_TICK) ?: return emptyList()
        val rise = pickPrimitive(supported, PRIM_QUICK_RISE, PRIM_TICK, PRIM_CLICK) ?: return emptyList()

        return when (styleType) {
            HapticStyleType.SOFT -> when (pattern) {
                HapticPattern.ERROR -> listOf(
                    HapticPrimitiveStep(thud, (scale * 0.75f).coerceIn(0.15f, 1f), 0),
                    HapticPrimitiveStep(thud, (scale * 0.65f).coerceIn(0.15f, 1f), 36)
                )
                HapticPattern.SUCCESS, HapticPattern.CONFIRM, HapticPattern.ADD -> listOf(
                    HapticPrimitiveStep(lowTick, (scale * 0.55f).coerceIn(0.15f, 1f), 0),
                    HapticPrimitiveStep(thud, (scale * 0.75f).coerceIn(0.15f, 1f), 26)
                )
                else -> listOf(HapticPrimitiveStep(lowTick, (scale * 0.60f).coerceIn(0.15f, 0.90f), 0))
            }
            HapticStyleType.CRISP -> when (pattern) {
                HapticPattern.ERROR -> listOf(
                    HapticPrimitiveStep(click, scale, 0),
                    HapticPrimitiveStep(click, scale, 32),
                    HapticPrimitiveStep(thud, scale, 32)
                )
                HapticPattern.SUCCESS, HapticPattern.CONFIRM -> listOf(
                    HapticPrimitiveStep(tick, (scale * 0.75f).coerceIn(0.2f, 1f), 0),
                    HapticPrimitiveStep(click, scale, 28)
                )
                else -> listOf(HapticPrimitiveStep(click, scale, 0))
            }
            HapticStyleType.LIGHT_CLICK -> when (pattern) {
                HapticPattern.ERROR -> listOf(
                    HapticPrimitiveStep(tick, (scale * 0.85f).coerceIn(0.2f, 1f), 0),
                    HapticPrimitiveStep(tick, (scale * 0.85f).coerceIn(0.2f, 1f), 28)
                )
                else -> listOf(HapticPrimitiveStep(tick, (scale * 0.70f).coerceIn(0.18f, 0.95f), 0))
            }
            HapticStyleType.DOUBLE_PULSE -> when (pattern) {
                HapticPattern.SLIDER_STEP -> listOf(HapticPrimitiveStep(lowTick, (scale * 0.50f).coerceIn(0.15f, 0.85f), 0))
                HapticPattern.ERROR -> listOf(
                    HapticPrimitiveStep(thud, scale, 0),
                    HapticPrimitiveStep(click, scale, 30),
                    HapticPrimitiveStep(thud, scale, 30)
                )
                else -> listOf(
                    HapticPrimitiveStep(tick, (scale * 0.65f).coerceIn(0.18f, 0.95f), 0),
                    HapticPrimitiveStep(click, (scale * 0.92f).coerceIn(0.22f, 1f), 24)
                )
            }
            HapticStyleType.ADAPTIVE, HapticStyleType.SYSTEM -> when (pattern) {
                HapticPattern.SLIDER_STEP -> listOf(HapticPrimitiveStep(lowTick, (scale * 0.42f).coerceIn(0.14f, 0.75f), 0))
                HapticPattern.DAY_SWITCH, HapticPattern.SELECT, HapticPattern.OPEN_ELEMENT ->
                    listOf(HapticPrimitiveStep(lowTick, (scale * 0.62f).coerceIn(0.18f, 0.90f), 0))
                HapticPattern.TAP, HapticPattern.WIDGET_INTERACT ->
                    listOf(HapticPrimitiveStep(tick, (scale * 0.72f).coerceIn(0.20f, 0.95f), 0))
                HapticPattern.NAV_TAB ->
                    listOf(HapticPrimitiveStep(click, (scale * 0.68f).coerceIn(0.20f, 0.92f), 0))
                HapticPattern.TOGGLE_ON -> listOf(
                    HapticPrimitiveStep(lowTick, (scale * 0.55f).coerceIn(0.18f, 0.85f), 0),
                    HapticPrimitiveStep(click, (scale * 0.88f).coerceIn(0.22f, 1f), 22)
                )
                HapticPattern.TOGGLE_OFF ->
                    listOf(HapticPrimitiveStep(lowTick, (scale * 0.58f).coerceIn(0.18f, 0.85f), 0))
                HapticPattern.ADD, HapticPattern.CONFIRM -> listOf(
                    HapticPrimitiveStep(rise, (scale * 0.65f).coerceIn(0.20f, 0.95f), 0),
                    HapticPrimitiveStep(click, (scale * 0.92f).coerceIn(0.25f, 1f), 24)
                )
                HapticPattern.SUCCESS -> listOf(
                    HapticPrimitiveStep(tick, (scale * 0.70f).coerceIn(0.20f, 0.95f), 0),
                    HapticPrimitiveStep(click, scale, 30)
                )
                HapticPattern.DELETE -> listOf(
                    HapticPrimitiveStep(thud, (scale * 0.90f).coerceIn(0.25f, 1f), 0),
                    HapticPrimitiveStep(lowTick, (scale * 0.55f).coerceIn(0.18f, 0.85f), 28)
                )
                HapticPattern.ERROR -> listOf(
                    HapticPrimitiveStep(thud, scale, 0),
                    HapticPrimitiveStep(thud, (scale * 0.88f).coerceIn(0.25f, 1f), 32),
                    HapticPrimitiveStep(click, scale, 32)
                )
                HapticPattern.LONG_PRESS ->
                    listOf(HapticPrimitiveStep(thud, (scale * 0.92f).coerceIn(0.25f, 1f), 0))
                HapticPattern.DRAG_MOVE ->
                    listOf(HapticPrimitiveStep(tick, (scale * 0.62f).coerceIn(0.18f, 0.90f), 0))
            }
        }
    }

    private fun predefinedEffectFor(
        pattern: HapticPattern,
        styleType: HapticStyleType,
        intensityMode: HapticIntensityMode
    ): Int = when {
        styleType == HapticStyleType.DOUBLE_PULSE -> EFFECT_DOUBLE_CLICK_ID
        styleType == HapticStyleType.LIGHT_CLICK || styleType == HapticStyleType.SOFT -> EFFECT_TICK_ID
        pattern in setOf(HapticPattern.ERROR, HapticPattern.LONG_PRESS, HapticPattern.DELETE) -> EFFECT_HEAVY_CLICK_ID
        pattern in setOf(HapticPattern.SUCCESS, HapticPattern.CONFIRM, HapticPattern.ADD, HapticPattern.TOGGLE_ON) -> EFFECT_DOUBLE_CLICK_ID
        intensityMode == HapticIntensityMode.WEAK -> EFFECT_TICK_ID
        intensityMode == HapticIntensityMode.STRONG -> EFFECT_CLICK_ID
        pattern in setOf(HapticPattern.SLIDER_STEP, HapticPattern.DAY_SWITCH, HapticPattern.SELECT) -> EFFECT_TICK_ID
        else -> EFFECT_CLICK_ID
    }

    fun scaleAmplitude(baseAmplitude: Int, intensityPercent: Int): Int {
        if (baseAmplitude <= 0 || intensityPercent <= 0) return 0
        val clampedPct = intensityPercent.coerceIn(1, 100) / 100.0
        val factor = 0.22 + 0.78 * clampedPct
        return (baseAmplitude * factor).roundToInt().coerceIn(16, 255)
    }

    fun scaleFallbackDurationMs(baseMs: Long, intensityPercent: Int): Long {
        if (baseMs <= 0L || intensityPercent <= 0) return 0L
        val clampedPct = intensityPercent.coerceIn(1, 100) / 100.0
        val factor = 0.45 + 0.85 * clampedPct
        return (baseMs * factor).roundToInt().toLong().coerceIn(6L, 34L)
    }

    fun plan(
        pattern: HapticPattern,
        intensityPercent: Int,
        hasAmplitudeControl: Boolean
    ): HapticWaveformPlan {
        val clamped = intensityPercent.coerceIn(0, 100)
        if (clamped == 0) {
            return HapticWaveformPlan(
                timingsMs = longArrayOf(),
                amplitudes = intArrayOf(),
                isSilent = true,
                usesHardwareAmplitude = hasAmplitudeControl
            )
        }
        val spec = specFor(pattern)
        return if (hasAmplitudeControl) {
            val scaledAmps = IntArray(spec.baseAmplitudes.size) { idx ->
                scaleAmplitude(spec.baseAmplitudes[idx], clamped)
            }
            HapticWaveformPlan(
                timingsMs = spec.timings.copyOf(),
                amplitudes = scaledAmps,
                isSilent = false,
                usesHardwareAmplitude = true
            )
        } else {
            val scaledTimings = LongArray(spec.timings.size) { idx ->
                val isActivePulse = spec.baseAmplitudes[idx] > 0
                if (isActivePulse) scaleFallbackDurationMs(spec.timings[idx], clamped)
                else spec.timings[idx]
            }
            val fallbackAmps = IntArray(spec.baseAmplitudes.size) { idx ->
                if (spec.baseAmplitudes[idx] > 0) VibrationEffect.DEFAULT_AMPLITUDE else 0
            }
            HapticWaveformPlan(
                timingsMs = scaledTimings,
                amplitudes = fallbackAmps,
                isSilent = false,
                usesHardwareAmplitude = false
            )
        }
    }
}

interface HapticController {
    val capabilities: HapticCapabilities
    fun trigger(pattern: HapticPattern)
    fun preview(pattern: HapticPattern, intensityPercent: Int)
    fun previewAdvanced(pattern: HapticPattern, intensityMode: HapticIntensityMode, styleType: HapticStyleType)

    fun tap() = trigger(HapticPattern.TAP)
    fun navTab() = trigger(HapticPattern.NAV_TAB)
    fun daySwitch() = trigger(HapticPattern.DAY_SWITCH)
    fun toggle(checked: Boolean) = trigger(if (checked) HapticPattern.TOGGLE_ON else HapticPattern.TOGGLE_OFF)
    fun select() = trigger(HapticPattern.SELECT)

    fun tabSwitch() = select()
    fun sliderStep() = trigger(HapticPattern.SLIDER_STEP)
    fun add() = trigger(HapticPattern.ADD)
    fun delete() = trigger(HapticPattern.DELETE)
    fun success() = trigger(HapticPattern.SUCCESS)
    fun confirm() = trigger(HapticPattern.CONFIRM)
    fun error() = trigger(HapticPattern.ERROR)
    fun widgetInteract() = trigger(HapticPattern.WIDGET_INTERACT)
    fun longPress() = trigger(HapticPattern.LONG_PRESS)
    fun dragMove() = trigger(HapticPattern.DRAG_MOVE)
    fun openElement() = trigger(HapticPattern.OPEN_ELEMENT)

    // Skull Flow Connect & Messenger 1.0 calibrated tactile cues (reusing 1.8.4 HapticEngine)
    fun messageSend() = trigger(HapticPattern.SELECT)
    fun voiceStart() = trigger(HapticPattern.OPEN_ELEMENT)
    fun voiceStop() = trigger(HapticPattern.CONFIRM)
    fun voiceCancel() = trigger(HapticPattern.DELETE)
    fun friendAccept() = trigger(HapticPattern.SUCCESS)
}

object NoOpHapticController : HapticController {
    override val capabilities: HapticCapabilities = HapticCapabilities(
        hasVibrator = false,
        hasAmplitudeControl = false,
        supportsPredefinedEffects = false,
        supportsPrimitives = false,
        systemHapticsEnabled = true
    )
    override fun trigger(pattern: HapticPattern) = Unit
    override fun preview(pattern: HapticPattern, intensityPercent: Int) = Unit
    override fun previewAdvanced(pattern: HapticPattern, intensityMode: HapticIntensityMode, styleType: HapticStyleType) = Unit
}

class AndroidHapticController(
    private val context: Context,
    private val viewProvider: () -> View? = { null },
    private val intensityModeProvider: () -> HapticIntensityMode,
    private val styleTypeProvider: () -> HapticStyleType
) : HapticController {
    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private val staticCapabilities: HapticCapabilities by lazy { queryHardwareCapabilities() }

    override val capabilities: HapticCapabilities
        get() = staticCapabilities.copy(systemHapticsEnabled = isSystemHapticsEnabled())

    @Volatile
    private var lastTriggerMs: Long = 0L

    @Volatile private var cachedSystemHaptics: Boolean = true
    @Volatile private var cachedSystemHapticsAtMs: Long = 0L

    private fun isSystemHapticsEnabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (cachedSystemHapticsAtMs != 0L && now - cachedSystemHapticsAtMs < 5_000L) {
            return cachedSystemHaptics
        }
        val enabled = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
        }.getOrDefault(true)
        cachedSystemHaptics = enabled
        cachedSystemHapticsAtMs = now
        return enabled
    }

    private fun queryHardwareCapabilities(): HapticCapabilities {
        val v = vibrator
        val hasVib = runCatching { v?.hasVibrator() == true }.getOrDefault(false)
        if (!hasVib || v == null) {
            return HapticCapabilities(
                hasVibrator = false,
                hasAmplitudeControl = false,
                supportsPredefinedEffects = false,
                supportsPrimitives = false,
                supportedPrimitiveIds = emptySet(),
                systemHapticsEnabled = isSystemHapticsEnabled(),
                sdkInt = Build.VERSION.SDK_INT
            )
        }
        val hasAmp = runCatching { v.hasAmplitudeControl() }.getOrDefault(false)
        val supportsEffects = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val res = v.areEffectsSupported(
                    VibrationEffect.EFFECT_CLICK,
                    VibrationEffect.EFFECT_TICK
                )
                res.any { it == Vibrator.VIBRATION_EFFECT_SUPPORT_YES }
            }.getOrDefault(true)
        } else Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val supportedPrimitives = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val supportFlags = v.arePrimitivesSupported(
                        VibrationEffect.Composition.PRIMITIVE_CLICK,
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                        VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                        VibrationEffect.Composition.PRIMITIVE_THUD
                    )
                    val ids = intArrayOf(
                        VibrationEffect.Composition.PRIMITIVE_CLICK,
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                        VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                        VibrationEffect.Composition.PRIMITIVE_THUD
                    )
                    buildSet {
                        ids.forEachIndexed { idx, id ->
                            if (idx < supportFlags.size && supportFlags[idx]) add(id)
                        }
                    }
                } else {
                    val supportFlags = v.arePrimitivesSupported(
                        VibrationEffect.Composition.PRIMITIVE_CLICK,
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
                    )
                    val ids = intArrayOf(
                        VibrationEffect.Composition.PRIMITIVE_CLICK,
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                        VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
                    )
                    buildSet {
                        ids.forEachIndexed { idx, id ->
                            if (idx < supportFlags.size && supportFlags[idx]) add(id)
                        }
                    }
                }
            }.getOrDefault(emptySet())
        } else emptySet()

        return HapticCapabilities(
            hasVibrator = true,
            hasAmplitudeControl = hasAmp,
            supportsPredefinedEffects = supportsEffects,
            supportsPrimitives = supportedPrimitives.isNotEmpty(),
            supportedPrimitiveIds = supportedPrimitives,
            systemHapticsEnabled = isSystemHapticsEnabled(),
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    override fun trigger(pattern: HapticPattern) {
        val now = SystemClock.elapsedRealtime()
        val cooldown = HapticPlanner.minCooldownMs(pattern)
        if (now - lastTriggerMs < cooldown) return
        lastTriggerMs = now
        val execution = HapticPlanner.resolve(
            pattern = pattern,
            intensityMode = intensityModeProvider(),
            styleType = styleTypeProvider(),
            capabilities = capabilities,
            respectSystemSetting = true
        )
        execute(execution, bypassSystemGate = false)
    }

    override fun preview(pattern: HapticPattern, intensityPercent: Int) {
        val mode = HapticIntensityMode.resolve(null, intensityPercent > 0, intensityPercent)
        previewAdvanced(pattern, mode, styleTypeProvider())
    }

    override fun previewAdvanced(
        pattern: HapticPattern,
        intensityMode: HapticIntensityMode,
        styleType: HapticStyleType
    ) {
        lastTriggerMs = SystemClock.elapsedRealtime()
        val execution = HapticPlanner.resolve(
            pattern = pattern,
            intensityMode = intensityMode,
            styleType = styleType,
            capabilities = capabilities,
            respectSystemSetting = true
        )
        execute(execution, bypassSystemGate = false)
    }

    private fun execute(execution: HapticExecution, bypassSystemGate: Boolean) {
        when (execution) {
            is HapticExecution.Silent -> Unit
            is HapticExecution.ViewSystem -> {
                val view = viewProvider()
                val performed = if (view != null) {
                    runCatching {
                        val flags = if (bypassSystemGate) HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING else 0
                        view.performHapticFeedback(execution.feedbackConstant, flags)
                    }.getOrDefault(false)
                } else false
                if (!performed) {
                    vibratePredefinedOrShort(HapticPlanner.EFFECT_CLICK_ID)
                }
            }
            is HapticExecution.PrimitiveComposition -> {
                val v = vibrator ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        val comp = VibrationEffect.startComposition()
                        execution.steps.forEach { step ->
                            comp.addPrimitive(step.primitiveId, step.scale.coerceIn(0.05f, 1.0f), step.delayMs)
                        }
                        v.vibrate(comp.compose())
                    }.onFailure {
                        vibratePredefinedOrShort(HapticPlanner.EFFECT_CLICK_ID)
                    }
                } else {
                    vibratePredefinedOrShort(HapticPlanner.EFFECT_CLICK_ID)
                }
            }
            is HapticExecution.Predefined -> vibratePredefinedOrShort(execution.effectId)
            is HapticExecution.Waveform -> {
                val v = vibrator ?: return
                val plan = execution.plan
                if (plan.isSilent || plan.timingsMs.isEmpty()) return
                runCatching {
                    val effect = if (plan.timingsMs.size == 2 && plan.timingsMs[0] == 0L) {
                        VibrationEffect.createOneShot(plan.timingsMs[1], plan.amplitudes[1])
                    } else {
                        VibrationEffect.createWaveform(plan.timingsMs, plan.amplitudes, -1)
                    }
                    v.vibrate(effect)
                }
            }
        }
    }

    private fun vibratePredefinedOrShort(effectId: Int) {
        val v = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(VibrationEffect.createPredefined(effectId))
            } else {
                v.vibrate(VibrationEffect.createOneShot(10L, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }
}

val LocalHaptics = staticCompositionLocalOf<HapticController> { NoOpHapticController }
