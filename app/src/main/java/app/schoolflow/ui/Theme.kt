package app.schoolflow.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.LocalTonalElevationEnabled
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode

@Immutable
data class FlowColors(
    val background: Color = Color.Black,
    val recessed: Color = Color(0xFF07080A),
    val surface: Color = Color(0xFF0C0D10),
    val raised: Color = Color(0xFF13151A),
    val line: Color = Color(0x14FFFFFF),
    val fieldOutline: Color = Color(0x1AFFFFFF),
    val selectedSurface: Color = Color(0xFF1B1E25),
    val text: Color = Color(0xFFECEEF2),
    val secondary: Color = Color(0xFF989CA6),
    val tertiary: Color = Color(0xFF828794),
    val accent: Color = Color(0xFF7BA7F7),
    val onAccent: Color = Color(0xFF0A0B0E),
    val green: Color = Color(0xFF5EC28D),
    val amber: Color = Color(0xFFD4A24C),
    val red: Color = Color(0xFFE88D87),
    val isLight: Boolean = false
)

internal val amoledColors = FlowColors()

/** The light palette is a single token set; screens never hard-code its values. */
internal val lightColors = FlowColors(
    background = Color(0xFFFFFFFF),
    recessed = Color(0xFFF4F5F7),
    surface = Color(0xFFFFFFFF),
    raised = Color(0xFFF4F5F7),
    line = Color(0x14000000),
    fieldOutline = Color(0xFF7D838F),
    selectedSurface = Color(0xFFE7E9EE),
    text = Color(0xFF101216),
    secondary = Color(0xFF4A4F5A),
    tertiary = Color(0xFF5E6470),
    accent = Color(0xFF2457B8),
    onAccent = Color.White,
    green = Color(0xFF16794B),
    amber = Color(0xFF8A5A00),
    red = Color(0xFFB42318),
    isLight = true
)

internal fun resolveFlowColors(mode: ThemeMode, systemDark: Boolean): FlowColors = when (mode) {
    ThemeMode.LIGHT -> lightColors
    ThemeMode.SYSTEM -> if (systemDark) amoledColors else lightColors
    ThemeMode.AMOLED, ThemeMode.GRAPHITE -> amoledColors
}

internal fun ThemeMode.isDark(systemDark: Boolean): Boolean = when (this) {
    ThemeMode.LIGHT -> false
    ThemeMode.SYSTEM -> systemDark
    ThemeMode.AMOLED, ThemeMode.GRAPHITE -> true
}

private const val THEME_STORE = "schoolflow_ui"
private const val THEME_KEY = "theme"

/** Mirror of the durable Room theme so the very first frame can use the stored mode. */
internal fun readThemeMirror(context: Context): ThemeMode =
    context.getSharedPreferences(THEME_STORE, Context.MODE_PRIVATE)
        .getString(THEME_KEY, null)
        ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
        ?: ThemeMode.AMOLED

internal fun writeThemeMirror(context: Context, mode: ThemeMode) {
    context.getSharedPreferences(THEME_STORE, Context.MODE_PRIVATE).edit()
        .putString(THEME_KEY, mode.name).apply()
}

val LocalFlow = staticCompositionLocalOf { amoledColors }
val LocalSchoolConfig = staticCompositionLocalOf { AppConfig() }

internal object FlowSpace {
    val tiny = 4.dp
    val small = 8.dp
    val compact = 12.dp
    val gutter = 16.dp
    val section = 24.dp
    val block = 32.dp
    val touch = 48.dp
    val icon = 22.dp
    val row = 56.dp
    val divider = 1.dp
}

internal object FlowShape {
    val small = RoundedCornerShape(8.dp)
    val control = RoundedCornerShape(12.dp)
    val card = RoundedCornerShape(16.dp)
    val sheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
}

internal fun FlowColors.materialColors(dark: Boolean = true) = if (dark) darkColorScheme(
    primary = accent, onPrimary = onAccent, primaryContainer = selectedSurface, onPrimaryContainer = text,
    inversePrimary = Color(0xFF005CB8),
    secondary = secondary, onSecondary = background, secondaryContainer = raised, onSecondaryContainer = text,
    tertiary = tertiary, onTertiary = background, tertiaryContainer = raised, onTertiaryContainer = text,
    background = background, onBackground = text, surface = surface, onSurface = text,
    surfaceVariant = raised, onSurfaceVariant = secondary, surfaceTint = Color.Transparent,
    inverseSurface = text, inverseOnSurface = raised,
    error = red, onError = background, errorContainer = raised, onErrorContainer = red,
    outline = tertiary, outlineVariant = line, scrim = Color.Black,
    surfaceBright = selectedSurface, surfaceDim = recessed, surfaceContainer = surface,
    surfaceContainerHigh = raised, surfaceContainerHighest = selectedSurface,
    surfaceContainerLow = recessed, surfaceContainerLowest = background,
    primaryFixed = accent, primaryFixedDim = accent, onPrimaryFixed = onAccent, onPrimaryFixedVariant = onAccent,
    secondaryFixed = raised, secondaryFixedDim = surface, onSecondaryFixed = text, onSecondaryFixedVariant = secondary,
    tertiaryFixed = raised, tertiaryFixedDim = surface, onTertiaryFixed = text, onTertiaryFixedVariant = secondary
) else lightColorScheme(
    primary = accent, onPrimary = onAccent, primaryContainer = selectedSurface, onPrimaryContainer = text,
    inversePrimary = Color(0xFF005CB8),
    secondary = secondary, onSecondary = background, secondaryContainer = raised, onSecondaryContainer = text,
    tertiary = tertiary, onTertiary = background, tertiaryContainer = raised, onTertiaryContainer = text,
    background = background, onBackground = text, surface = surface, onSurface = text,
    surfaceVariant = raised, onSurfaceVariant = secondary, surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFF111111), inverseOnSurface = Color(0xFFFFFFFF),
    error = red, onError = Color.White, errorContainer = raised, onErrorContainer = red,
    outline = tertiary, outlineVariant = line, scrim = Color.Black,
    surfaceBright = background, surfaceDim = recessed, surfaceContainer = surface,
    surfaceContainerHigh = raised, surfaceContainerHighest = selectedSurface,
    surfaceContainerLow = recessed, surfaceContainerLowest = background,
    primaryFixed = accent, primaryFixedDim = accent, onPrimaryFixed = onAccent, onPrimaryFixedVariant = onAccent,
    secondaryFixed = raised, secondaryFixedDim = surface, onSecondaryFixed = text, onSecondaryFixedVariant = secondary,
    tertiaryFixed = raised, tertiaryFixedDim = surface, onTertiaryFixed = text, onTertiaryFixedVariant = secondary
)

internal object FlowMotion {
    const val pressMillis = 110
    const val controlMillis = 175
    const val enterMillis = 240
    const val exitMillis = 190
    const val menuMillis = 180
    const val chartMillis = 220

    fun <T> control(enabled: Boolean): FiniteAnimationSpec<T> =
        if (enabled) spring(dampingRatio = 0.88f, stiffness = 540f) else snap()

    fun <T> press(enabled: Boolean): FiniteAnimationSpec<T> =
        if (enabled) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 780f) else snap()
}

private val schoolTypography = Typography(
    headlineMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 24.sp, lineHeight = 28.sp, letterSpacing = (-0.3).sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 32.sp, lineHeight = 36.sp, letterSpacing = (-0.5).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 20.sp, lineHeight = 24.sp, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
)

private val schoolShapes = Shapes(
    extraSmall = FlowShape.small, small = FlowShape.small, medium = FlowShape.control,
    large = FlowShape.card, extraLarge = FlowShape.card
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SchoolTheme(config: AppConfig, applySystemBars: Boolean = true, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val dark = config.theme.isDark(systemDark)
    val palette = resolveFlowColors(config.theme, systemDark)
    val scheme = remember(palette, dark) { palette.materialColors(dark) }
    val selection = remember(palette.accent) {
        TextSelectionColors(palette.accent, palette.accent.copy(alpha = .28f))
    }
    val currentView = LocalView.current
    val appContext = currentView.context.applicationContext
    val viewRef = rememberUpdatedState(currentView)
    val hapticIntensityModeState = rememberUpdatedState(
        HapticIntensityMode.resolve(config.hapticIntensityMode, config.haptics, config.hapticIntensity)
    )
    val hapticStyleTypeState = rememberUpdatedState(HapticStyleType.fromKey(config.hapticType))
    val hapticController = remember(appContext) {
        AndroidHapticController(
            context = appContext,
            viewProvider = { viewRef.value },
            intensityModeProvider = { hapticIntensityModeState.value },
            styleTypeProvider = { hapticStyleTypeState.value }
        )
    }

    if (applySystemBars) ApplySystemBars(palette, dark)
    MaterialTheme(colorScheme = scheme, typography = schoolTypography, shapes = schoolShapes) {
        CompositionLocalProvider(
            LocalFlow provides palette,
            LocalSchoolConfig provides config,
            LocalHaptics provides hapticController,
            LocalTonalElevationEnabled provides false,
            LocalRippleConfiguration provides null,
            LocalIndication provides NoIndication,
            LocalTextSelectionColors provides selection,
            content = content
        )
    }
}

@Composable
internal fun ApplySystemBars(palette: FlowColors, dark: Boolean) {
    val view = LocalView.current
    SideEffect {
        val window = view.context.findActivity()?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(palette.background.toArgb()))
        window.statusBarColor = Color.Transparent.toArgb()
        window.navigationBarColor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            Color.Transparent.toArgb()
        } else palette.background.toArgb()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

fun FlowColors.grade(value: Int): Color = when (value) {
    4, 5 -> green
    3 -> amber
    1, 2 -> red
    else -> text
}

/** Muted tinted container background for individual grade squares (AMOLED & Light harmonized). */
fun FlowColors.gradeContainer(value: Int): Color = when (value) {
    4, 5 -> mutedTint(green, darkAlpha = 0.16f)
    3 -> mutedTint(amber, darkAlpha = 0.15f)
    1, 2 -> mutedTint(red, darkAlpha = 0.14f)
    else -> raised
}

/** Neutral container background for letter/text marks (e.g., Н, ЗЧ, ОСВ). */
fun FlowColors.neutralGradeContainer(): Color =
    if (isLight) Color(0xFFEEEEF2) else Color(0xFF17171C)

/** Semantic color for subject average score rounded to 2 decimal places (4.00..5.00 green, 3.00..3.99 amber, <3.00 red). */
fun FlowColors.averageTone(value: Double): Color {
    val rounded = java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).toDouble()
    return when {
        rounded >= 4.0 -> green
        rounded >= 3.0 -> amber
        else -> red
    }
}

/** Muted pill background for the oval subject average score badge. */
fun FlowColors.averageContainer(value: Double): Color {
    val tone = averageTone(value)
    val darkAlpha = when (tone) {
        green -> 0.16f
        amber -> 0.15f
        else -> 0.14f
    }
    return mutedTint(tone, darkAlpha = darkAlpha)
}

private fun FlowColors.mutedTint(tone: Color, darkAlpha: Float): Color =
    if (isLight) tone.copy(alpha = 0.12f).compositeOver(Color.White)
    else tone.copy(alpha = darkAlpha).compositeOver(Color(0xFF0A0A0C))
