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
        assertEquals(Color(0xFF060608), material.surfaceDim)
        assertEquals(Color(0xFF0D0D10), material.surface)
        assertEquals(Color(0xFF141418), material.surfaceContainerHigh)
        assertEquals(Color(0xFF151519), material.outlineVariant)
        assertEquals(Color(0xFF0A84FF), material.primary)
        assertEquals(Color.Transparent, material.surfaceTint)

        listOf(palette.background, palette.recessed, palette.surface, palette.raised).forEach { background ->
            assertEquals(1f, background.alpha, 0f)
            listOf(palette.text, palette.secondary, palette.accent, palette.green, palette.amber, palette.red)
                .forEach { foreground -> assertTrue(contrast(foreground, background) >= 4.5f) }
        }
        assertTrue(contrast(palette.onAccent, palette.accent) >= 4.5f)
    }

    @Test fun actualGradeNumbersUseThreeSemanticColors() {
        assertEquals(Color(0xFF30D158), amoledColors.grade(5))
        assertEquals(amoledColors.grade(5), amoledColors.grade(4))
        assertEquals(Color(0xFFFFD60A), amoledColors.grade(3))
        assertEquals(Color(0xFFFF453A), amoledColors.grade(2))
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
