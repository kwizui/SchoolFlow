package app.schoolflow

import app.schoolflow.data.AppConfig
import app.schoolflow.domain.Phase
import app.schoolflow.widget.*
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class WidgetCustomizationTest {
    private val now = ZonedDateTime.parse("2026-12-07T08:30:08+03:00[Europe/Moscow]")

    @Test fun timingFormatsAreSafeAndUseRealValues() {
        val sample = WidgetTiming(419, 2280, "08:00", "08:45", 2700, 84, "Алгебра", "305")
        for (format in TimerFormat.entries) {
            val text = sample.format(WidgetTimer(format = format))
            assertEquals(format.name, format == TimerFormat.PROGRESS_ONLY, text.isBlank())
        }
        assertEquals("06:59", sample.format(WidgetTimer()))
        assertEquals("До 08:45", sample.format(WidgetTimer(format = TimerFormat.TO_CLOCK)))
        assertEquals("84% прошло", sample.format(WidgetTimer(format = TimerFormat.ELAPSED_PERCENT)))
        assertEquals("Алгебра / 305 / 419 / {unknown}",
            sample.format(WidgetTimer(format = TimerFormat.CUSTOM,
                pattern = "{subject} / {room} / {remaining_seconds} / {unknown}")))
        assertEquals("00:00", sample.copy(remaining = -123).format(WidgetTimer()))
        assertEquals("7 мин", sample.format(WidgetTimer(format = TimerFormat.UNITS, seconds = false, zeros = false)))
        assertFalse(WidgetTimer(format = TimerFormat.CUSTOM, live = true).liveSupported())
        assertTrue(WidgetTimer(live = true).liveSupported())
    }

    @Test fun thresholdsUseNearestCeilingAndPlanNextBoundary() {
        val rules = WidgetRules(enabled = true, rules = mapOf(
            Phase.LESSON to listOf(ColorThreshold(9, 0x11), ColorThreshold(3, 0x33), ColorThreshold(6, 0x22)),
            Phase.BREAK to listOf(ColorThreshold(2, 0x66))
        ))
        assertNull(rules.color(Phase.LESSON, 541))
        assertEquals(0x11, rules.color(Phase.LESSON, 540))
        assertEquals(0x22, rules.color(Phase.LESSON, 360))
        assertEquals(0x33, rules.color(Phase.LESSON, 1))
        assertEquals(0x66, rules.color(Phase.BREAK, 120))
        assertNull(rules.color(Phase.BEFORE, 30))
        assertEquals(now.plusMinutes(1), rules.next(Phase.LESSON, now, now.plusMinutes(10)))
        val style = WidgetStyle(dynamic = rules, timer = WidgetTimer(live = true),
            fields = setOf(WidgetField.TIMER))
        assertEquals(now.plusMinutes(1), style.nextTick(now, now.plusMinutes(10), Phase.LESSON))
        val snapshot = style.copy(dynamic = WidgetRules(), timer = WidgetTimer(live = false))
        assertEquals(now.plusMinutes(1).withSecond(0), snapshot.nextTick(now, now.plusMinutes(8), Phase.LESSON))
        assertNull(snapshot.nextTick(now, now.plusSeconds(5), Phase.LESSON))
    }

    @Test fun instanceStylesSurviveRoundTripCopyResetAndLauncherRemap() {
        val dark = WidgetStyle().theme(WidgetPreset.GRAPHITE)
        val light = WidgetStyle().theme(WidgetPreset.SNOW)
        val clear = WidgetStyle().theme(WidgetPreset.TRANSPARENT)
        val library = WidgetLibrary().apply(null, dark).kind(WidgetKind.DAY, light)
            .apply(12, clear).apply(13, light).saveTheme(" Светлая ", light)
        val restored = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(library))
        assertEquals(library, restored)
        assertEquals(clear, restored.style(12))
        assertEquals(light, restored.style(13))
        assertEquals(dark, restored.style(14))
        assertEquals(light, restored.style(14, WidgetKind.DAY))
        assertEquals(clear, restored.apply(13, restored.style(12)).style(13))
        assertEquals(light, restored.apply(12, null).style(12, WidgetKind.DAY))
        val remapped = restored.remap(intArrayOf(12, 13), intArrayOf(13, 14))
        assertEquals(clear, remapped.style(13))
        assertEquals(light, remapped.style(14))
        assertEquals(dark, remapped.style(12))
    }

    @Test fun choosingTheWidgetFamilyRetainsOtherTextOverridesAfterSaving() {
        val override = TextStyle(24, font = WidgetFont.SERIF, weight = WidgetWeight.LIGHT, align = WidgetAlign.END, opacity = 63)
        val selected = WidgetStyle(typography = mapOf(WidgetText.SUBJECT to override)).withFont(WidgetFont.MONO)
        val saved = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(WidgetLibrary().apply(5, selected)))
        val restored = saved.style(5)!!
        assertEquals(override.copy(font = WidgetFont.MONO), restored.text(WidgetText.SUBJECT))
        assertTrue(WidgetText.entries.all { restored.text(it).font == WidgetFont.MONO })
    }

    @Test fun legacyPreferencesAreReadOnceAndExportIsValidated() {
        val config = AppConfig(widgetOpacity = 37, widgetLight = true)
        val library = WidgetLibrary().migrate(config)
        assertEquals(37, library.default?.alpha(WidgetInk.BACKGROUND))
        assertEquals(WidgetPreset.SNOW, library.default?.preset)
        assertEquals(library, library.migrate(AppConfig(widgetOpacity = 55)))
        assertEquals(WidgetLibrary(), WidgetStyleFormat.library("not json"))
        val style = WidgetStyle().theme(WidgetPreset.EMERALD)
        val exported = WidgetStyleFormat.export(SavedWidgetTheme(name = "Зелёный", style = style))
        assertEquals(style, WidgetStyleFormat.import(exported.byteInputStream()).style)
        assertThrows(IllegalArgumentException::class.java) {
            WidgetStyleFormat.import(exported.replace("\"version\":5", "\"version\":6").byteInputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            WidgetStyleFormat.import("x".repeat(60_000).byteInputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            style.copy(geometry = WidgetGeometry(radius = 49)).checked()
        }
        assertThrows(IllegalArgumentException::class.java) {
            style.copy(dynamic = WidgetRules(rules = mapOf(Phase.LESSON to listOf(ColorThreshold(2, 1), ColorThreshold(2, 2))))).checked()
        }
    }

    @Test fun migrateAndVisualCopyPreserveKindLayoutsAndThemeLimits() {
        val migrated = WidgetLibrary().migrate(AppConfig(widgetOpacity = 60, widgetLight = false))
        assertTrue(migrated.legacyRead)
        assertEquals(60, migrated.default?.alpha(WidgetInk.BACKGROUND))
        assertTrue(WidgetField.TABLE in migrated.byKind.getValue(WidgetKind.DAY).fields)
        assertTrue(WidgetField.AVERAGE in migrated.byKind.getValue(WidgetKind.GRADES).fields)
        assertFalse(WidgetField.ADD_GRADE in migrated.byKind.getValue(WidgetKind.GRADES).fields)

        val themed = WidgetStyle().theme(WidgetPreset.EMERALD).copy(
            opacity = mapOf(WidgetInk.BACKGROUND to 45),
            geometry = WidgetGeometry(radius = 24),
            dynamic = WidgetRules(enabled = true)
        )
        val preservedDay = WidgetStyle.forKind(WidgetKind.DAY).withVisualsFrom(themed)
        assertEquals(WidgetStyle.forKind(WidgetKind.DAY).order, preservedDay.order)
        assertEquals(WidgetStyle.forKind(WidgetKind.DAY).fields, preservedDay.fields)
        assertEquals(WidgetPreset.EMERALD, preservedDay.preset)
        assertEquals(45, preservedDay.alpha(WidgetInk.BACKGROUND))
        assertEquals(24, preservedDay.geometry.radius)
        assertTrue(preservedDay.dynamic.enabled)

        val longName = "А".repeat(58)
        val base = WidgetLibrary().saveTheme(longName, themed)
        val copied = base.copyTheme(base.themes.single())
        assertEquals(2, copied.themes.size)
        assertTrue(copied.themes.last().name.length <= 60)
        assertTrue(copied.themes.last().name.endsWith(" (копия)"))

        var full = WidgetLibrary()
        repeat(50) { index -> full = full.saveTheme("Тема ${index + 1}", themed) }
        assertThrows(IllegalArgumentException::class.java) {
            full.saveTheme("Лишняя тема", themed)
        }
    }

    @Test fun nextTickHandlesProgressModesAndCompactLiveFallback() {
        val end = now.plusMinutes(20)
        val progressOnly = WidgetStyle(
            fields = setOf(WidgetField.SUBJECT),
            timer = WidgetTimer(format = TimerFormat.PROGRESS_ONLY),
            progress = WidgetProgress(mode = ProgressMode.BAR)
        )
        assertNotNull(progressOnly.nextTick(now, end, Phase.LESSON))

        val percentOnly = WidgetStyle(
            fields = setOf(WidgetField.PERCENT),
            progress = WidgetProgress(mode = ProgressMode.PERCENT)
        )
        assertNotNull(percentOnly.nextTick(now, end, Phase.LESSON))

        val both = WidgetStyle(
            fields = setOf(WidgetField.TIMER),
            timer = WidgetTimer(format = TimerFormat.BOTH),
            progress = WidgetProgress(mode = ProgressMode.BAR)
        )
        assertNotNull(both.nextTick(now, end, Phase.LESSON))

        val liveDigital = WidgetStyle(
            fields = setOf(WidgetField.TIMER),
            timer = WidgetTimer(format = TimerFormat.DIGITAL, seconds = true, remaining = true, live = true)
        )
        assertFalse(liveDigital.supportsLiveAt(110f, 28f, 1.8f))
        assertTrue(liveDigital.supportsLiveAt(210f, 110f, 1.0f))
        assertNull(liveDigital.nextTick(now, end, Phase.LESSON, liveAllowed = true))
        assertEquals(now.plusMinutes(1).withSecond(0), liveDigital.nextTick(now, end, Phase.LESSON, liveAllowed = false))
    }

    @Test fun liquidGlassPresetAndGreenTimerAndResponsiveSpAreConfigured() {
        val baseDay = WidgetStyle.forKind(WidgetKind.DAY)
        val glassDay = baseDay.theme(WidgetPreset.LIQUID_GLASS).checked()
        assertEquals(WidgetPreset.LIQUID_GLASS, glassDay.preset)
        assertEquals(baseDay.order, glassDay.order)
        assertEquals(baseDay.fields, glassDay.fields)
        assertEquals(72, glassDay.alpha(WidgetInk.BACKGROUND))
        assertEquals(0, glassDay.alpha(WidgetInk.CURRENT_CARD))
        assertEquals(0, glassDay.alpha(WidgetInk.TIMER_CARD))
        assertEquals(16, glassDay.geometry.radius)
        assertEquals(8, glassDay.geometry.innerRadius)
        assertEquals(0, glassDay.geometry.shadow)

        val timerArgb = WidgetInk.TIMER.base
        val r = (timerArgb ushr 16) and 0xFF
        val g = (timerArgb ushr 8) and 0xFF
        val b = timerArgb and 0xFF
        assertTrue(g > r && g > b)

        assertTrue(glassDay.availableTextSp(210f, 235f, 1.0f) > glassDay.availableTextSp(210f, 106f, 1.0f))
        assertTrue(glassDay.availableTextSp(55f, 55f, 1.0f) <= 14f)
    }

    @Test fun oldStylesUpgradeWithoutChangingWidgetIdsThemesOrCustomLayers() {
        val oldJson = """
            {
              "version": 1, "legacyRead": true,
              "instances": {
                "15": {
                  "preset": "LIQUID_GLASS",
                  "opacity": {"BACKGROUND": 58, "CURRENT_CARD": 19, "BORDER": 90, "SHADOW": 36},
                  "geometry": {"radius": 31, "shadow": 5},
                  "timer": {"format": "DIGITAL", "live": false},
                  "behavior": {"tap": "SCHEDULE"}
                },
                "16": {"timer": {"format": "CUSTOM", "live": false}}
              },
              "themes": [
                {"id": "glass", "name": "Мой стиль", "favorite": true, "style": {"preset": "LIQUID_GLASS"}}
              ]
            }
        """.trimIndent()
        val library = WidgetStyleFormat.library(oldJson)
        assertEquals(5, library.version)
        assertEquals(setOf(15, 16), library.instances.keys)
        val glass = library.instances.getValue(15)
        assertEquals(72, glass.alpha(WidgetInk.BACKGROUND))
        assertEquals(19, glass.alpha(WidgetInk.CURRENT_CARD))
        assertEquals(31, glass.geometry.radius)
        assertEquals(0, glass.geometry.shadow)
        assertTrue(glass.timer.liveSupported())
        assertEquals(WidgetAction.SCHEDULE, glass.behavior.tap)
        assertFalse(library.instances.getValue(16).timer.live)
        assertEquals("glass", library.themes.single().id)
        assertTrue(library.themes.single().favorite)
        assertEquals(library, WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(library)))
    }

    @Test fun widgetPositionsAndGlobalOpacityAreIndependentAcrossInstances() {
        val base = WidgetStyle.forKind(WidgetKind.WIDE)
        val custom = base.place(WidgetElement.TIMER, WidgetPosition.TOP)
            .place(WidgetElement.STATUS, WidgetPosition.BOTTOM).copy(overallOpacity = 37)
        val book = WidgetLibrary().apply(21, custom).apply(22, base)
        val restored = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(book))
        assertEquals(custom, restored.style(21))
        assertEquals(base, restored.style(22))
        assertEquals(custom.positions, custom.withVisualsFrom(base).positions)
        assertEquals(WidgetPosition.DEFAULT, custom.place(WidgetElement.TIMER, WidgetPosition.DEFAULT).position(WidgetElement.TIMER))
        assertEquals(emptyMap<WidgetElement, WidgetPosition>(), custom.template(WidgetTemplate.DUO).positions)
        assertThrows(IllegalArgumentException::class.java) { base.copy(overallOpacity = 101).checked() }
    }

    @Test fun profileRespondsToBothAxesAndRespectsAdaptationSwitches() {
        val style = WidgetStyle()
        val small = WidgetDimensions(112f, 110f, 1f, style)
        val medium = WidgetDimensions(215f, 118f, 1f, style)
        val large = WidgetDimensions(258f, 241f, 1f, style)
        val strip = WidgetDimensions(258f, 48f, 1f, style)
        val portrait = WidgetDimensions(112f, 180f, 1f, style)
        assertEquals(WidgetSizeClass.STRIP, strip.sizeClass)
        assertEquals(WidgetSizeClass.COMPACT, small.sizeClass)
        assertEquals(WidgetSizeClass.PORTRAIT, portrait.sizeClass)
        assertEquals(WidgetSizeClass.PANEL, medium.sizeClass)
        assertEquals(WidgetSizeClass.BOARD, large.sizeClass)
        for (role in WidgetText.entries) {
            assertTrue(role.name, large.textSize(role) > medium.textSize(role) && medium.textSize(role) > small.textSize(role))
        }
        for (mode in setOf(ProgressMode.BAR, ProgressMode.THICK, ProgressMode.LINE, ProgressMode.CIRCLE)) {
            assertTrue(mode.name, large.meterHeight(5, mode) > strip.meterHeight(5, mode))
        }
        assertTrue(large.paddingX > small.paddingX)
        val fixed = style.copy(adaptation = WidgetAdaptation(text = false, progress = false))
        val fixedSmall = WidgetDimensions(112f, 110f, 1f, fixed)
        val fixedLarge = WidgetDimensions(258f, 241f, 1f, fixed)
        assertEquals(fixedSmall.textSize(WidgetText.TIMER), fixedLarge.textSize(WidgetText.TIMER), .01f)
        assertEquals(fixedSmall.meterHeight(5, ProgressMode.BAR), fixedLarge.meterHeight(5, ProgressMode.BAR))
    }

    @Test fun eachInstanceCanKeepItsOwnFontGlowAndCompositionWhenRoundTripped() {
        val plain = WidgetStyle.forKind(WidgetKind.WIDE)
        val custom = plain.copy(font = WidgetFont.MONO,
            adaptation = WidgetAdaptation(fillSpace = false, layout = WidgetLayoutMode.STACK),
            glow = WidgetGlow(roles = setOf(WidgetText.TIMER), color = 0xFFB2F5EF.toInt()).preset(GlowPreset.INTENSE))
        val decoded = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(WidgetLibrary().apply(1, plain).apply(2, custom)))
        assertEquals(plain, decoded.style(1))
        assertEquals(custom, decoded.style(2))
        assertEquals(custom.glow, WidgetStyleFormat.import(
            WidgetStyleFormat.export(SavedWidgetTheme(name = "Свечение", style = custom)).byteInputStream()).style.glow)
        assertThrows(IllegalArgumentException::class.java) { custom.copy(glow = custom.glow.copy(radius = 13)).checked() }
    }

    @Test fun cornerRadiusPresetsValidationAndV3MigrationWorkAcrossInstances() {
        assertEquals(listOf(0, 4, 8, 16, 24, 32, 48), CornerPreset.selectable.map { it.radius })
        CornerPreset.selectable.forEach { preset ->
            assertEquals(preset, CornerPreset.forRadius(preset.radius))
            WidgetStyle().copy(geometry = WidgetGeometry(radius = preset.radius)).checked()
        }
        assertEquals(CornerPreset.CUSTOM, CornerPreset.forRadius(19))
        assertThrows(IllegalArgumentException::class.java) { WidgetStyle().copy(geometry = WidgetGeometry(radius = -1)).checked() }
        assertThrows(IllegalArgumentException::class.java) { WidgetStyle().copy(geometry = WidgetGeometry(radius = 49)).checked() }

        val w1 = WidgetStyle.forKind(WidgetKind.SMALL).copy(geometry = WidgetGeometry(radius = 0))
        val w2 = WidgetStyle.forKind(WidgetKind.WIDE).copy(geometry = WidgetGeometry(radius = 48))
        val w3 = WidgetStyle.forKind(WidgetKind.DAY).copy(geometry = WidgetGeometry(radius = 24))
        val restored = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(WidgetLibrary().apply(101, w1).apply(102, w2).apply(103, w3)))
        assertEquals(0, restored.style(101)?.geometry?.radius)
        assertEquals(48, restored.style(102)?.geometry?.radius)
        assertEquals(24, restored.style(103)?.geometry?.radius)

        val v3Json = """
            {
              "version": 3, "legacyRead": true,
              "instances": {
                "7": {"preset": "AMOLED", "geometry": {"radius": 16}, "glow": {"enabled": false, "color": -8996097}}
              }
            }
        """.trimIndent()
        val migrated = WidgetStyleFormat.library(v3Json)
        assertEquals(5, migrated.version)
        assertEquals(16, migrated.style(7)?.geometry?.radius)
        assertEquals(GlowColorSource.TEXT, migrated.style(7)?.glow?.colorSource)
        assertEquals(14, migrated.style(7)?.progress?.radius)
        assertEquals(6, migrated.style(7)?.progress?.height)
    }

    @Test fun glowPresetsColorSourcesAndAllTargetsPersistCleanly() {
        assertEquals(15, GlowTarget.entries.size)
        assertEquals(6, GlowPreset.entries.size)
        assertEquals(4, GlowColorSource.entries.size)

        var glow = WidgetGlow()
        GlowPreset.entries.filter { it != GlowPreset.CUSTOM }.forEach { preset ->
            glow = glow.preset(preset)
            assertEquals(preset, GlowPreset.match(glow))
        }
        // Switching directly to CUSTOM from OFF or any matching preset must stick cleanly
        glow = WidgetGlow().preset(GlowPreset.SOFT).preset(GlowPreset.CUSTOM)
        assertTrue(glow.enabled)
        assertTrue(glow.customMode)
        assertEquals(GlowPreset.CUSTOM, GlowPreset.match(glow))

        glow = WidgetGlow().preset(GlowPreset.OFF).preset(GlowPreset.CUSTOM)
        assertTrue(glow.enabled)
        assertTrue(glow.customMode)
        assertTrue(glow.radius > 0 && glow.intensity > 0 && glow.opacity > 0)
        assertEquals(GlowPreset.CUSTOM, GlowPreset.match(glow))

        // Changing manual color switches to CUSTOM color source & stays in CUSTOM mode
        glow = glow.withCustomColor(0xFFFF375F.toInt())
        assertEquals(GlowColorSource.CUSTOM, glow.colorSource)
        assertEquals(GlowPreset.CUSTOM, GlowPreset.match(glow))

        // Changing color source keeps customMode
        glow = glow.withColorSource(GlowColorSource.SUBJECT)
        assertEquals(GlowColorSource.SUBJECT, glow.colorSource)
        assertEquals(GlowPreset.CUSTOM, GlowPreset.match(glow))

        glow = glow.withCustomMetrics(newIntensity = 73, newRadius = 5, newOpacity = 66)
        assertEquals(GlowPreset.CUSTOM, GlowPreset.match(glow))

        // Pill-shaped progress default & v4->v5 migration
        val defaultProgress = WidgetStyle().progress
        assertEquals(14, defaultProgress.radius)
        assertEquals(6, defaultProgress.height)
        val v4LibraryJson = """{"version":4,"legacyRead":true,"default":{"preset":"AMOLED","progress":{"radius":0,"height":5}}}"""
        val upgradedV5 = WidgetStyleFormat.library(v4LibraryJson).default
        assertEquals(14, upgradedV5?.progress?.radius)
        assertEquals(6, upgradedV5?.progress?.height)

        val allGlow = glow.applyToAll().copy(colorSource = GlowColorSource.DYNAMIC_TIMER)
        assertEquals(GlowTarget.entries.toSet(), allGlow.effectiveTargets())
        val style = WidgetStyle.forKind(WidgetKind.DAY).copy(glow = allGlow)
        val restored = WidgetStyleFormat.library(WidgetStyleFormat.encodeLibrary(WidgetLibrary().apply(55, style)))
        assertEquals(allGlow, restored.style(55)?.glow)
        assertEquals(emptySet<GlowTarget>(), allGlow.clearTargets().effectiveTargets())
    }

    @Test fun longLessonsZeroSecondsAndAllPluralsFormatCleanly() {
        val pair = WidgetTiming(5400, 0, "08:30", "10:00", 5400, 0, "Высшая математика", "401")
        assertEquals("90:00", pair.format(WidgetTimer(format = TimerFormat.DIGITAL)))
        assertEquals("До конца: 90 минут", pair.format(WidgetTimer(format = TimerFormat.UNTIL_END)))

        val noSeconds = WidgetTiming(419, 2280, "08:00", "08:45", 2700, 84, "Алгебра", "305")
        assertEquals("07 мин", noSeconds.format(WidgetTimer(format = TimerFormat.DIGITAL, seconds = false, units = true, zeros = true)))

        assertEquals("Осталась 1 минута", WidgetTiming(45, 0, "08:00", "08:45", 2700, 98, "Алгебра", "305")
            .format(WidgetTimer(format = TimerFormat.LEFT_LONG, units = true)))
        assertEquals("До конца: 2 минуты", WidgetTiming(110, 0, "08:00", "08:45", 2700, 96, "Алгебра", "305")
            .format(WidgetTimer(format = TimerFormat.UNTIL_END, units = true)))
        assertEquals("До конца: 11 минут", WidgetTiming(620, 0, "08:00", "08:45", 2700, 77, "Алгебра", "305")
            .format(WidgetTimer(format = TimerFormat.UNTIL_END, units = true)))
    }
}
