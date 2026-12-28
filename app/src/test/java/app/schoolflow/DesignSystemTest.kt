package app.schoolflow

import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.schoolflow.ui.FlowMotion
import app.schoolflow.ui.amoledColors
import app.schoolflow.ui.grade
import app.schoolflow.ui.materialColors
import org.junit.Assert.*
import org.junit.Test

class DesignSystemTest {
    @Test fun amoledSurfacesAreOpaqueAndInteractiveTextHasContrast() {
        val palette = amoledColors
        val material = palette.materialColors()
        assertEquals(Color.Black, material.background)
        assertEquals(Color(0xFF07080A), material.surfaceDim)
        assertEquals(Color(0xFF0C0D10), material.surface)
        assertEquals(Color(0xFF13151A), material.surfaceContainerHigh)
        assertEquals(Color(0x14FFFFFF), material.outlineVariant)
        assertEquals(Color(0xFF7BA7F7), material.primary)
        assertEquals(Color.Transparent, material.surfaceTint)

        listOf(palette.background, palette.recessed, palette.surface, palette.raised).forEach { background ->
            assertEquals(1f, background.alpha, 0f)
            listOf(palette.text, palette.secondary, palette.tertiary, palette.accent, palette.green, palette.amber, palette.red)
                .forEach { foreground -> assertTrue("$foreground on $background", contrast(foreground, background) >= 4.5f) }
        }
        assertTrue(contrast(palette.onAccent, palette.accent) >= 4.5f)
    }

    @Test fun actualGradeNumbersUseThreeSemanticColors() {
        assertEquals(Color(0xFF5EC28D), amoledColors.grade(5))
        assertEquals(amoledColors.grade(5), amoledColors.grade(4))
        assertEquals(Color(0xFFD4A24C), amoledColors.grade(3))
        assertEquals(Color(0xFFE88D87), amoledColors.grade(2))
        assertEquals(amoledColors.grade(2), amoledColors.grade(1))
    }

    @Test fun controlTransitionIsShortAndRespectsDisabledMotion() {
        val start = AnimationVector1D(0f)
        val end = AnimationVector1D(1f)
        val stationary = AnimationVector1D(0f)
        val enabled = FlowMotion.control<Float>(true).vectorize(Float.VectorConverter)
        val instant = FlowMotion.control<Float>(false).vectorize(Float.VectorConverter)

        val durationNanos = enabled.getDurationNanos(start, end, stationary)
        assertTrue("Expected crisp physical control animation (80..350ms), got ${durationNanos / 1_000_000}ms", durationNanos in 80_000_000L..350_000_000L)
        assertTrue(enabled.getValueFromNanos(70_000_000, start, end, stationary).value in 0.05f..0.99f)
        assertEquals(0L, instant.getDurationNanos(start, end, stationary))
    }

    private fun contrast(a: Color, b: Color): Float {
        val first = a.luminance() + .05f
        val second = b.luminance() + .05f
        return maxOf(first, second) / minOf(first, second)
    }
}
