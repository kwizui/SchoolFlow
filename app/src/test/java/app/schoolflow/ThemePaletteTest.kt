package app.schoolflow

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.domain.BackupFormat
import app.schoolflow.ui.amoledColors
import app.schoolflow.ui.isDark
import app.schoolflow.ui.lightColors
import app.schoolflow.ui.resolveFlowColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePaletteTest {
    @Test fun lightTokensMatchTheAgreedPalette() {
        assertEquals(Color(0xFFFFFFFF), lightColors.background)
        assertEquals(Color(0xFFF5F5F7), lightColors.recessed)
        assertEquals(Color(0xFFFFFFFF), lightColors.surface)
        assertEquals(Color(0xFFF5F5F7), lightColors.raised)
        assertEquals(Color(0xFFE5E5E5), lightColors.line)
        assertEquals(Color(0xFF111111), lightColors.text)
        assertEquals(Color(0xFF666666), lightColors.secondary)
    }

    @Test fun amoledTokensAreUnchangedAndModesResolveImmediately() {
        assertEquals(Color.Black, amoledColors.background)
        assertEquals(Color(0xFFF5F5F5), amoledColors.text)
        assertEquals(Color(0xFF0A84FF), amoledColors.accent)
        assertEquals(lightColors, resolveFlowColors(ThemeMode.LIGHT, systemDark = true))
        assertEquals(amoledColors, resolveFlowColors(ThemeMode.AMOLED, systemDark = false))
        assertEquals(amoledColors, resolveFlowColors(ThemeMode.GRAPHITE, systemDark = false))
        assertEquals(lightColors, resolveFlowColors(ThemeMode.SYSTEM, systemDark = false))
        assertEquals(amoledColors, resolveFlowColors(ThemeMode.SYSTEM, systemDark = true))
        assertFalse(ThemeMode.LIGHT.isDark(systemDark = true))
        assertFalse(ThemeMode.SYSTEM.isDark(systemDark = false))
        assertTrue(ThemeMode.SYSTEM.isDark(systemDark = true))
        assertTrue(ThemeMode.AMOLED.isDark(systemDark = false))
    }

    @Test fun lightPaletteKeepsReadableContrastAndThemePersistsInBackups() {
        fun contrast(a: Color, b: Color): Double {
            val hi = maxOf(a.luminance(), b.luminance())
            val lo = minOf(a.luminance(), b.luminance())
            return (hi + .05) / (lo + .05)
        }
        assertTrue(contrast(lightColors.text, lightColors.background) >= 7.0)
        assertTrue(contrast(lightColors.secondary, lightColors.background) >= 4.5)
        assertTrue(contrast(lightColors.text, lightColors.raised) >= 4.5)
        assertTrue(contrast(lightColors.text, lightColors.selectedSurface) >= 4.5)
        listOf(lightColors.secondary, lightColors.tertiary, lightColors.accent, lightColors.green,
            lightColors.amber, lightColors.red).forEach { tint ->
            assertTrue("$tint against white", contrast(tint, lightColors.background) >= 4.5)
            assertTrue("$tint against recessed surface", contrast(tint, lightColors.recessed) >= 4.5)
        }
        assertTrue(contrast(lightColors.onAccent, lightColors.accent) >= 4.5)
        assertTrue(contrast(lightColors.fieldOutline, lightColors.recessed) >= 3.0)
        app.schoolflow.domain.StudyTimeTone.entries.forEach { tone ->
            assertTrue("$tone on light surface", contrast(Color(tone.light), lightColors.recessed) >= 4.5)
        }


        for (mode in ThemeMode.entries) {
            val encoded = BackupFormat.json.encodeToString(AppConfig(theme = mode))
            assertEquals(mode, BackupFormat.json.decodeFromString<AppConfig>(encoded).theme)
        }
    }
}
