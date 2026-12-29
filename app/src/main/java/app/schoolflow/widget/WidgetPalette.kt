package app.schoolflow.widget

import android.content.Context
import android.graphics.Color
import android.os.Build
import app.schoolflow.R
import app.schoolflow.domain.StudyTimeTone
import kotlin.math.roundToInt

internal class WidgetPalette(
    private val context: Context, private val style: WidgetStyle, private val season: WidgetState,
    private val subject: Int? = null, private val dynamic: Int? = null,
    private val phaseTone: StudyTimeTone? = null, private val countdownTone: StudyTimeTone? = null
) {
    private val accentRoles = setOf(WidgetInk.ACCENT, WidgetInk.PROGRESS, WidgetInk.ICON, WidgetInk.ACTIVE)
    private val mainRoles = setOf(WidgetInk.PRIMARY, WidgetInk.SUBJECT, WidgetInk.NEXT,
        WidgetInk.FUTURE, WidgetInk.ACTIVE)
    private val quietRoles = setOf(WidgetInk.SECONDARY, WidgetInk.TIME, WidgetInk.ROOM, WidgetInk.COMPLETED)
    private val panelRoles = setOf(WidgetInk.CARD, WidgetInk.CURRENT_CARD, WidgetInk.NEXT_CARD, WidgetInk.TIMER_CARD, WidgetInk.ICON_BACKGROUND)

    fun value(ink: WidgetInk, override: Int? = null, opacity: Int = 100, subjectOverride: Int? = null, temporalStatus: Boolean = false): Int {
        val selected = style.colors[ink]
        val argb = when {
            override != null -> override
            ink in setOf(WidgetInk.ACCENT, WidgetInk.BREAK, WidgetInk.WARNING) && style.states[season]?.color != null ->
                requireNotNull(style.states[season]?.color)
            selected == null -> when {
                dynamic != null && ink in style.dynamic.targets -> dynamic
                else -> temporal(ink, temporalStatus) ?: theme(ink, subjectOverride)
            }
            else -> {
                val rgb = when (selected.source) {
                    ColorSource.CUSTOM -> selected.argb
                    ColorSource.SUBJECT -> subjectOverride ?: subject ?: theme(ink, subjectOverride)
                    ColorSource.APP -> context.getColor(R.color.schoolflow_accent)
                    ColorSource.SYSTEM -> system(ink)
                    ColorSource.THEME -> theme(ink, subjectOverride)
                    ColorSource.STATE -> stateColor()
                }
                (rgb and 0x00FFFFFF) or (selected.argb and 0xFF000000.toInt())
            }
        }
        val alpha = (Color.alpha(argb) * style.alpha(ink) / 100f * opacity / 100f * style.overallOpacity / 100f).roundToInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (alpha shl 24)
    }

    fun glowTint(foreground: Int, subjectOverride: Int? = null): Int = when (style.glow.colorSource) {
        GlowColorSource.CUSTOM -> style.glow.color
        GlowColorSource.TEXT -> foreground
        GlowColorSource.SUBJECT -> subjectOverride ?: subject ?: foreground
        GlowColorSource.DYNAMIC_TIMER -> value(WidgetInk.TIMER)
    }

    private fun temporal(ink: WidgetInk, status: Boolean): Int? {
        // Quiet Quartz minimalist presets avoid loud green/blue neon overrides by default.
        if (style.preset in setOf(WidgetPreset.AMOLED, WidgetPreset.MINIMAL, WidgetPreset.TRANSPARENT, WidgetPreset.TRANSPARENT_DARK)) {
            return when {
                ink == WidgetInk.BREAK && phaseTone == StudyTimeTone.WARNING -> 0xFFD4A24C.toInt()
                ink == WidgetInk.TIMER && countdownTone == StudyTimeTone.URGENT -> 0xFFD97872.toInt()
                status && phaseTone == StudyTimeTone.WARNING -> 0xFFD4A24C.toInt()
                status && phaseTone == StudyTimeTone.URGENT -> 0xFFD97872.toInt()
                else -> null
            }
        }
        val tone = when {
            status -> phaseTone
            ink == WidgetInk.TIMER || ink == WidgetInk.PROGRESS -> countdownTone
            ink == WidgetInk.BREAK && phaseTone == StudyTimeTone.WARNING -> phaseTone
            ink == WidgetInk.ACTIVE && phaseTone == StudyTimeTone.ACTIVE -> phaseTone
            else -> null
        }
        val onLight = style.preset in setOf(WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT) ||
            style.preset == WidgetPreset.MATERIAL && context.resources.configuration.uiMode and 0x30 == 0x10
        return tone?.color(onLight)
    }

    private fun stateColor() = when (season) {
        WidgetState.BREAK -> WidgetInk.BREAK.base
        WidgetState.AFTER, WidgetState.FREE -> WidgetInk.COMPLETED.base
        WidgetState.EMPTY -> WidgetInk.WARNING.base
        WidgetState.LESSON -> WidgetInk.ACTIVE.base
        else -> WidgetInk.ACCENT.base
    }

    private fun system(ink: WidgetInk): Int {
        if (Build.VERSION.SDK_INT < 31) {
            return if (ink in accentRoles) 0xFFA8C7FA.toInt() else ink.base
        }
        val light = context.resources.configuration.uiMode and 0x30 == 0x10
        if (ink == WidgetInk.TIMER) return if (light) 0xFF0E8044.toInt() else 0xFF30D158.toInt()
        val resource = when {
            ink == WidgetInk.BACKGROUND -> if (light) android.R.color.system_neutral1_50 else android.R.color.system_neutral1_900
            ink in panelRoles || ink == WidgetInk.TRACK -> if (light) android.R.color.system_neutral1_100 else android.R.color.system_neutral1_800
            ink in accentRoles -> if (light) android.R.color.system_accent1_700 else android.R.color.system_accent1_200
            ink in mainRoles -> if (light) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50
            ink in quietRoles -> if (light) android.R.color.system_neutral2_700 else android.R.color.system_neutral2_200
            else -> return ink.base
        }
        return context.getColor(resource)
    }

    private fun theme(ink: WidgetInk, subjectOverride: Int? = null): Int {
        val preset = style.preset
        if (ink == WidgetInk.ICON_BACKGROUND) {
            val activeSubject = subjectOverride ?: subject
            if (style.icon.mono || preset == WidgetPreset.MONO) {
                val monoTint = if (preset in setOf(WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT)) 0xFF182031.toInt() else 0xFFF5F5F5.toInt()
                return (monoTint and 0x00FFFFFF) or 0x26000000
            }
            if (activeSubject != null) {
                val bgAlpha = if (preset in setOf(WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT)) 0x2B000000 else 0x36000000
                return (activeSubject and 0x00FFFFFF) or bgAlpha
            }
        }
        if (preset == WidgetPreset.MATERIAL) return system(ink)
        if (preset == WidgetPreset.LIQUID_GLASS) return when (ink) {
            WidgetInk.BACKGROUND -> 0xFF0E1724.toInt()
            WidgetInk.CARD, WidgetInk.CURRENT_CARD, WidgetInk.NEXT_CARD, WidgetInk.TIMER_CARD -> 0xFF15202D.toInt()
            WidgetInk.ICON_BACKGROUND -> 0x24FFFFFF
            WidgetInk.BORDER -> 0x58FFFFFF
            WidgetInk.DIVIDER -> 0x38FFFFFF
            WidgetInk.TRACK -> 0x36FFFFFF
            WidgetInk.TIMER -> 0xFF59F38C.toInt()
            WidgetInk.BREAK -> 0xFF5CE0C8.toInt()
            WidgetInk.WARNING -> 0xFFFF857E.toInt()
            WidgetInk.ACCENT, WidgetInk.PROGRESS, WidgetInk.ICON -> 0xFF64D2FF.toInt()
            WidgetInk.SHADOW -> 0xFF02060D.toInt()
            in mainRoles -> 0xFFF8FBFF.toInt()
            in quietRoles -> 0xFFD0DCF0.toInt()
            else -> ink.base
        }
        if (preset == WidgetPreset.AMOLED && ink == WidgetInk.BORDER) {
            val activeSubject = subjectOverride ?: subject
            return if (activeSubject != null) (activeSubject and 0x00FFFFFF) or 0x4D000000 else 0x1CFFFFFF
        }
        if (preset == WidgetPreset.MONO) {
            if (ink == WidgetInk.TIMER) return 0xFFECEEF2.toInt()
            val grey = (0.2126 * Color.red(ink.base) + .7152 * Color.green(ink.base) + .0722 * Color.blue(ink.base)).roundToInt()
            return Color.rgb(grey, grey, grey)
        }
        if (preset in setOf(WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT)) {
            return when {
                ink == WidgetInk.BACKGROUND -> Color.WHITE
                ink == WidgetInk.TIMER -> 0xFF101216.toInt()
                ink == WidgetInk.ACCENT || ink == WidgetInk.PROGRESS || ink == WidgetInk.ICON -> 0xFF101216.toInt()
                ink in mainRoles -> 0xFF101216.toInt()
                ink in quietRoles -> 0xFF4A4F5A.toInt()
                ink in panelRoles || ink in setOf(WidgetInk.BORDER, WidgetInk.TRACK, WidgetInk.DIVIDER) -> 0xFFE3E6EC.toInt()
                else -> ink.base
            }
        }
        if (preset == WidgetPreset.TRANSPARENT || preset == WidgetPreset.TRANSPARENT_DARK) {
            return when {
                ink == WidgetInk.TIMER -> 0xFFECEEF2.toInt()
                ink in mainRoles -> 0xFFECEEF2.toInt()
                ink in quietRoles -> 0xFFB8BCC6.toInt()
                ink == WidgetInk.DIVIDER -> 0x22FFFFFF
                ink == WidgetInk.TRACK -> 0x28FFFFFF
                else -> ink.base
            }
        }
        if (ink == WidgetInk.TIMER) {
            return when (preset) {
                WidgetPreset.EMERALD -> 0xFF56DBAA.toInt()
                WidgetPreset.AMOLED, WidgetPreset.MINIMAL, WidgetPreset.GRAPHITE -> 0xFFECEEF2.toInt()
                else -> 0xFF63C492.toInt()
            }
        }
        if (ink == WidgetInk.BACKGROUND) return when (preset) {
            WidgetPreset.GRAPHITE -> 0xFF17191E.toInt()
            WidgetPreset.MIDNIGHT -> 0xFF0A1426.toInt()
            WidgetPreset.EMERALD -> 0xFF081C17.toInt()
            WidgetPreset.PURPLE -> 0xFF190F24.toInt()
            else -> ink.base
        }
        if (preset == WidgetPreset.SUBJECT && ink == WidgetInk.ICON_BACKGROUND && subject != null) {
            return (subject and 0x00FFFFFF) or 0x33000000
        }
        if (ink in accentRoles) return when (preset) {
            WidgetPreset.MINIMAL -> Color.WHITE
            WidgetPreset.GRAPHITE -> 0xFFBBC3CD.toInt()
            WidgetPreset.SUBJECT -> subject ?: ink.base
            WidgetPreset.MIDNIGHT -> 0xFF9DC8FF.toInt()
            WidgetPreset.EMERALD -> 0xFF56DBAA.toInt()
            WidgetPreset.PURPLE -> 0xFFCCACFF.toInt()
            else -> ink.base
        }
        return ink.base
    }
}
