package app.schoolflow

import app.schoolflow.widget.ProgressMode
import app.schoolflow.widget.QuietQuartzWidgetRenderer
import app.schoolflow.widget.TimerFormat
import app.schoolflow.widget.WidgetField
import app.schoolflow.widget.WidgetFont
import app.schoolflow.widget.WidgetInk
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetPreset
import app.schoolflow.widget.WidgetStyle
import app.schoolflow.widget.WidgetWeight
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class Release291BetaTest {
    @Test fun gradleVersionIs292BetaCode95() {
        val gradle = File("build.gradle.kts").let { if (it.isFile) it else File("app/build.gradle.kts") }.readText()
        assertTrue(gradle.contains("versionCode = 95"))
        assertTrue(gradle.contains("""versionName = "2.9.2-beta""""))
    }

    @Test fun allXmlV31WidgetProvidersDisablePeriodicPolling() {
        val dir = File("src/main/res/xml-v31").let { if (it.isDirectory) it else File("app/src/main/res/xml-v31") }
        val files = dir.listFiles { f -> f.name.startsWith("widget_") && f.name.endsWith("_info.xml") }.orEmpty()
        assertEquals(5, files.size)
        files.forEach { file ->
            val xml = file.readText()
            assertTrue("${file.name} must disable updatePeriodMillis", xml.contains("""android:updatePeriodMillis="0""""))
            assertFalse("${file.name} must not wake every 30 min", xml.contains("1800000"))
        }
    }

    @Test fun defaultStylesUseQuietQuartzMinimalistPremiumSpec() {
        for (kind in WidgetKind.entries) {
            val style = WidgetStyle.forKind(kind)
            assertEquals(WidgetPreset.AMOLED, style.preset)
            assertEquals(WidgetFont.INTER, style.font)
            assertFalse("Default widgets must not have glow enabled", style.glow.enabled)
            assertFalse("Default widgets must not show verbose timer label", style.timer.liveLabel)
            assertEquals(TimerFormat.DIGITAL, style.timer.format)
            assertEquals(ProgressMode.BAR, style.progress.mode)
            assertEquals(2, style.progress.height)
            assertEquals(16, style.geometry.horizontal)
            assertEquals(4, style.geometry.gap)
            assertEquals(1, style.geometry.border)
            val expectedRadius = if (kind == WidgetKind.STRIP || kind == WidgetKind.GRADES) 20 else 24
            assertEquals(kind.name, expectedRadius, style.geometry.radius)
            assertEquals(8, style.geometry.innerRadius)
            assertTrue("QuietQuartzRenderer must handle default ${kind.name}", QuietQuartzWidgetRenderer.canRender(style))
            assertEquals(WidgetWeight.REGULAR, style.text(app.schoolflow.widget.WidgetText.TIMER).weight)
            assertEquals(WidgetWeight.MEDIUM, style.text(app.schoolflow.widget.WidgetText.SUBJECT).weight)
        }
    }

    @Test fun quietQuartzColorsEliminateNeonAndSatisfyWcagAaOnAmoled() {
        assertEquals(0xFF000000.toInt(), WidgetInk.BACKGROUND.base)
        assertEquals(0xFFECEEF2.toInt(), WidgetInk.TIMER.base)
        assertEquals(0xFFECEEF2.toInt(), WidgetInk.PROGRESS.base)
        assertEquals(0xFFECEEF2.toInt(), WidgetInk.ACCENT.base)
        assertNotEquals("Timer must not default to neon green", 0xFF30D158.toInt(), WidgetInk.TIMER.base)

        fun luminance(argb: Int): Double {
            fun ch(v: Int): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * ch((argb ushr 16) and 0xFF) +
                0.7152 * ch((argb ushr 8) and 0xFF) +
                0.0722 * ch(argb and 0xFF)
        }
        fun contrast(fg: Int, bg: Int): Double {
            val l1 = maxOf(luminance(fg), luminance(bg))
            val l2 = minOf(luminance(fg), luminance(bg))
            return (l1 + 0.05) / (l2 + 0.05)
        }

        assertTrue(contrast(WidgetInk.PRIMARY.base, WidgetInk.BACKGROUND.base) >= 15.0)
        assertTrue(contrast(WidgetInk.SECONDARY.base, WidgetInk.BACKGROUND.base) >= 7.0)
        assertTrue(contrast(WidgetInk.COMPLETED.base, WidgetInk.BACKGROUND.base) >= 4.5)
    }

    private val compatJson = Json { ignoreUnknownKeys = true }

    @Test fun legacyWidgetStyleJsonRemainsDeserializable() {
        val legacyJson = """{"preset":"AMOLED","scale":100,"rows":8,"fields":["CURRENT","SUBJECT","TIMER"]}"""
        val decoded = compatJson.decodeFromString(WidgetStyle.serializer(), legacyJson)
        assertEquals(WidgetPreset.AMOLED, decoded.preset)
        assertEquals(setOf(WidgetField.CURRENT, WidgetField.SUBJECT, WidgetField.TIMER), decoded.fields)
        assertEquals(WidgetFont.INTER, decoded.font)
        assertEquals(24, decoded.geometry.radius)
    }

    @Test fun releaseSourceSetContainsZeroDebugPreviewGalleryReferences() {
        val mainDir = File("src/main").let { if (it.isDirectory) it else File("app/src/main") }
        val forbidden = listOf("WidgetGalleryActivity", "WidgetPremiumRenderers", "WidgetVariantRenderers", "WidgetPreviewFixtures", "WidgetDesignPreviews")
        mainDir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }.forEach { file ->
            val content = file.readText()
            forbidden.forEach { token ->
                assertFalse("${file.path} must not reference debug-only $token", content.contains(token))
            }
        }
    }
}
