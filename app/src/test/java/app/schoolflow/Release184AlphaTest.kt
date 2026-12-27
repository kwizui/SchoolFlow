package app.schoolflow

import app.schoolflow.data.*
import app.schoolflow.domain.*
import app.schoolflow.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class Release184AlphaTest {

    // 1. Complete Icon Overhaul & Centralized AppIconRegistry
    @Test
    fun all47SubjectIconsAndAppIconRegistryShareUnified175DpGrammar() {
        val drawableDir = listOf(
            File("src/main/res/drawable"),
            File("app/src/main/res/drawable")
        ).first { it.isDirectory }

        val files = drawableDir.listFiles { f -> f.name.startsWith("ic_subject_") && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }.orEmpty()
        assertEquals("Expected all 47 subject icons", 47, files.size)

        val uniqueBodies = mutableSetOf<String>()
        files.forEach { file ->
            val xml = file.readText()
            assertTrue("${file.name} missing 24dp width", xml.contains("android:width=\"24dp\""))
            assertTrue("${file.name} missing 24dp height", xml.contains("android:height=\"24dp\""))
            assertTrue("${file.name} missing viewportWidth 24", xml.contains("android:viewportWidth=\"24\""))
            assertTrue("${file.name} missing viewportHeight 24", xml.contains("android:viewportHeight=\"24\""))
            assertTrue("${file.name} missing unified 1.75 stroke", xml.contains("strokeWidth=\"1.75\""))
            assertTrue("${file.name} must be tintable monochrome white (#FFFFFFFF)", xml.contains("#FFFFFFFF"))
            uniqueBodies += xml.trim()
        }
        assertEquals("All 47 subject icons must be visually distinct", 47, uniqueBodies.size)

        // Verify semantic icons exist and are unique
        val physicsXml = File(drawableDir, "ic_subject_physics.xml").readText()
        val chemistryXml = File(drawableDir, "ic_subject_chemistry.xml").readText()
        val englishXml = File(drawableDir, "ic_subject_english.xml").readText()
        val chineseXml = File(drawableDir, "ic_subject_chinese.xml").readText()
        assertTrue("Physics icon should be a symmetric 3-orbit atom", physicsXml.contains("atom", ignoreCase = true))
        assertTrue("Chemistry icon should be a laboratory flask", chemistryXml.contains("flask", ignoreCase = true))
        assertTrue("English icon should be a translator symbol", englishXml.contains("translator", ignoreCase = true))
        assertTrue("Chinese icon should contain Hanzi translator cue", chineseXml.contains("Hanzi", ignoreCase = true))

        // Verify centralized AppIconRegistry maps every Role, Phase, and legacy subject Glyph with zero duplicates
        AppIconRegistry.Role.entries.forEach { role ->
            assertNotNull("Role $role must map to a Glyph", AppIconRegistry.glyphFor(role))
        }
        assertEquals(Glyph.WIDGETS, AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_WIDGETS))
        assertEquals(Glyph.BELL, AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_NOTIFICATIONS))
        assertEquals(Glyph.PALETTE, AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_APPEARANCE))
        assertEquals(Glyph.TIMER, AppIconRegistry.glyphForPhase(Phase.LESSON))
        assertEquals(Glyph.BREAK_TIMER, AppIconRegistry.glyphForPhase(Phase.BREAK))

        // Legacy subject glyphs MUST delegate directly to SubjectIconRegistry drawables
        assertEquals(R.drawable.ic_subject_physics, AppIconRegistry.drawableForGlyph(Glyph.ATOM))
        assertEquals(R.drawable.ic_subject_chemistry, AppIconRegistry.drawableForGlyph(Glyph.FLASK))
        assertEquals(R.drawable.ic_subject_english, AppIconRegistry.drawableForGlyph(Glyph.LANGUAGE))
        assertEquals(R.drawable.ic_subject_geography, AppIconRegistry.drawableForGlyph(Glyph.GLOBE))
        assertEquals(R.drawable.ic_subject_computing, AppIconRegistry.drawableForGlyph(Glyph.CODE))
        assertEquals(1.75f, AppIconRegistry.UNIFIED_STROKE_WIDTH_DP, 0.001f)
    }

    // 2. Advanced Haptic Feedback across Pixel/Samsung LRA, mid-range, basic ERM, and system-off devices
    @Test
    fun advancedHapticPlannerAdaptsToLraPrimitivesPredefinedEffectsErmFallbackAndSystemSettings() {
        val flagshipLra = HapticCapabilities(
            hasVibrator = true,
            hasAmplitudeControl = true,
            supportsPredefinedEffects = true,
            supportsPrimitives = true,
            supportedPrimitiveIds = setOf(
                HapticPlanner.PRIM_CLICK,
                HapticPlanner.PRIM_TICK,
                HapticPlanner.PRIM_LOW_TICK,
                HapticPlanner.PRIM_THUD,
                HapticPlanner.PRIM_QUICK_RISE,
                HapticPlanner.PRIM_QUICK_FALL
            ),
            systemHapticsEnabled = true,
            sdkInt = 35
        )
        val midRangePredefinedOnly = HapticCapabilities(
            hasVibrator = true,
            hasAmplitudeControl = false,
            supportsPredefinedEffects = true,
            supportsPrimitives = false,
            systemHapticsEnabled = true,
            sdkInt = 29
        )
        val basicErmAndroid9 = HapticCapabilities(
            hasVibrator = true,
            hasAmplitudeControl = false,
            supportsPredefinedEffects = false,
            supportsPrimitives = false,
            systemHapticsEnabled = true,
            sdkInt = 28
        )
        val systemMuted = flagshipLra.copy(systemHapticsEnabled = false)

        // All 5 intensity modes and 6 tactile types exist
        assertEquals(5, HapticIntensityMode.entries.size)
        assertEquals(6, HapticStyleType.entries.size)

        // OFF and system-disabled MUST strictly produce Silent
        assertEquals(HapticExecution.Silent, HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.OFF, HapticStyleType.ADAPTIVE, flagshipLra))
        assertEquals(HapticExecution.Silent, HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, systemMuted))

        // SYSTEM intensity or SYSTEM style MUST use View.performHapticFeedback constants
        assertTrue(HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.SYSTEM, HapticStyleType.ADAPTIVE, flagshipLra) is HapticExecution.ViewSystem)
        assertTrue(HapticPlanner.resolve(HapticPattern.NAV_TAB, HapticIntensityMode.MEDIUM, HapticStyleType.SYSTEM, flagshipLra) is HapticExecution.ViewSystem)

        // Flagship Pixel/Samsung LRA uses VibrationEffect.Composition primitives with distinct adaptive patterns
        val tapExec = HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, flagshipLra)
        val successExec = HapticPlanner.resolve(HapticPattern.SUCCESS, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, flagshipLra)
        val errorExec = HapticPlanner.resolve(HapticPattern.ERROR, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, flagshipLra)
        assertTrue("Flagship LRA must use PrimitiveComposition for TAP", tapExec is HapticExecution.PrimitiveComposition)
        assertTrue("Flagship LRA must use PrimitiveComposition for SUCCESS", successExec is HapticExecution.PrimitiveComposition)
        assertTrue("Flagship LRA must use PrimitiveComposition for ERROR", errorExec is HapticExecution.PrimitiveComposition)
        assertEquals(1, (tapExec as HapticExecution.PrimitiveComposition).steps.size)
        assertEquals(2, (successExec as HapticExecution.PrimitiveComposition).steps.size)
        assertEquals(3, (errorExec as HapticExecution.PrimitiveComposition).steps.size)

        // Double pulse type produces 2 rapid micro-pulses on tap
        val doubleExec = HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.STRONG, HapticStyleType.DOUBLE_PULSE, flagshipLra) as HapticExecution.PrimitiveComposition
        assertEquals(2, doubleExec.steps.size)

        // Mid-range without primitives/amplitude uses hardware Predefined effects
        val midExec = HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, midRangePredefinedOnly)
        assertTrue("Mid-range device should use Predefined effect", midExec is HapticExecution.Predefined)

        // Basic Android 9 ERM uses crisp short duration-scaled fallback waveform (no long buzzing)
        val ermExec = HapticPlanner.resolve(HapticPattern.TAP, HapticIntensityMode.MEDIUM, HapticStyleType.ADAPTIVE, basicErmAndroid9)
        assertTrue("Android 9 ERM should use crisp Waveform fallback", ermExec is HapticExecution.Waveform)
        assertTrue("ERM tap duration must stay short (<40ms)", (ermExec as HapticExecution.Waveform).plan.totalDurationMs <= 40L)

        // Hardware capability gating: basic ERM hides/disables advanced custom styles cleanly
        assertTrue(flagshipLra.supportsStyle(HapticStyleType.SOFT))
        assertTrue(basicErmAndroid9.supportsStyle(HapticStyleType.SYSTEM))
        assertTrue(basicErmAndroid9.supportsStyle(HapticStyleType.ADAPTIVE))
        assertFalse(basicErmAndroid9.supportsStyle(HapticStyleType.SOFT))
    }

    // 3, 4 & 5. Centralized 5-State Schedule Architecture, Bottom Pill in Lesson & Break, and Monotonic MM:SS Countdown
    @Test
    fun centralizedScheduleStateAndMonotonicCountdownStepSecondBySecondAcrossLessonAndBreak() {
        val math = styledSubject("Алгебра")
        val phys = styledSubject("Физика")
        val monday = LocalDate.of(2026, 12, 7) // weekday 1
        val zone = ZoneId.of("Europe/Moscow")
        val data = SchoolData(
            subjects = listOf(math, phys),
            lessons = listOf(
                LessonEntity(subjectId = math.id, weekday = 1, position = 1, room = "204", startMinute = 480, endMinute = 525), // 08:00–08:45
                LessonEntity(subjectId = phys.id, weekday = 1, position = 2, room = "301", startMinute = 535, endMinute = 580)  // 08:55–09:40 (10 min break 08:45–08:55)
            )
        )

        // State 1: BEFORE_CLASSES (07:30) -> neutral
        val before = ScheduleStateCoordinator.evaluate(data, monday.atTime(7, 30, 0).atZone(zone), elapsedRealtimeMs = 10_000L)
        assertEquals(ScheduleStateKind.BEFORE_CLASSES, before.stateKind)
        assertEquals(ScheduleAccentRole.WAITING_NEUTRAL, before.accentRole)
        assertTrue("Countdown should run before classes start", before.hasActiveCountdown)

        // State 2: IN_LESSON exact per-second countdown: 15:04 -> 15:03 -> 15:02 -> 15:01 -> 15:00 -> 14:59
        val baseWall = monday.atTime(8, 29, 56).atZone(zone) // 15:04 left until 08:45:00
        val anchor = PrecisionClockAnchor.capture(baseWall, elapsedRealtimeMs = 100_000L)
        val expected = listOf("15:04", "15:03", "15:02", "15:01", "15:00", "14:59")
        expected.forEachIndexed { secOffset, expectedText ->
            val elapsed = 100_000L + secOffset * 1_000L
            val state = ScheduleStateCoordinator.evaluate(data, anchor.nowAt(elapsed), elapsedRealtimeMs = elapsed)
            assertEquals(ScheduleStateKind.IN_LESSON, state.stateKind)
            assertEquals(ScheduleAccentRole.LESSON_GREEN, state.accentRole)
            assertTrue("Active countdown MUST run during lesson", state.hasActiveCountdown)
            assertEquals(expectedText, state.formattedCountdown)
            assertNotNull("Chronometer target elapsed realtime must be synced", state.targetElapsedRealtimeMs)
        }

        // Exact transition across 08:44:59 -> 08:45:00 (automatic Lesson -> Break transition!)
        val lastSecOfLesson = ScheduleStateCoordinator.evaluate(data, monday.atTime(8, 44, 59).atZone(zone), elapsedRealtimeMs = 500_000L)
        assertEquals(Phase.LESSON, lastSecOfLesson.phase)
        assertEquals("00:01", lastSecOfLesson.formattedCountdown)
        assertTrue(lastSecOfLesson.hasActiveCountdown)

        // State 3: IN_BREAK (08:45:00) -> YELLOW accent, live countdown 10:00 -> 09:59!
        val breakStart = ScheduleStateCoordinator.evaluate(data, monday.atTime(8, 45, 0).atZone(zone), elapsedRealtimeMs = 501_000L)
        assertEquals(Phase.BREAK, breakStart.phase)
        assertEquals(ScheduleStateKind.IN_BREAK, breakStart.stateKind)
        assertEquals(ScheduleAccentRole.BREAK_YELLOW, breakStart.accentRole)
        assertTrue("Active countdown MUST run during break!", breakStart.hasActiveCountdown)
        assertEquals("10:00", breakStart.formattedCountdown)
        assertNotNull("Break progress should be computed", breakStart.progressFraction)

        val breakNextSec = ScheduleStateCoordinator.evaluate(data, monday.atTime(8, 45, 1).atZone(zone), elapsedRealtimeMs = 502_000L)
        assertEquals(Phase.BREAK, breakNextSec.phase)
        assertEquals("09:59", breakNextSec.formattedCountdown)
        assertTrue(breakNextSec.hasActiveCountdown)

        // State 4: CLASSES_FINISHED (10:00) -> muted gray, never negative
        val finished = ScheduleStateCoordinator.evaluate(data, monday.atTime(10, 0, 0).atZone(zone), elapsedRealtimeMs = 900_000L)
        assertEquals(ScheduleStateKind.CLASSES_FINISHED, finished.stateKind)
        assertEquals(ScheduleAccentRole.FINISHED_GRAY, finished.accentRole)
        assertEquals(0L, finished.remainingMillis)
        assertEquals("00:00", finished.formattedCountdown)
        assertFalse(finished.hasActiveCountdown)

        // State 5: DAY_OFF (Sunday) -> neutral
        val sunday = LocalDate.of(2026, 12, 13)
        val dayOff = ScheduleStateCoordinator.evaluate(data, sunday.atTime(10, 0, 0).atZone(zone), elapsedRealtimeMs = 950_000L)
        assertEquals(ScheduleStateKind.DAY_OFF, dayOff.stateKind)
        assertEquals(ScheduleAccentRole.DAY_OFF_NEUTRAL, dayOff.accentRole)
        assertFalse(dayOff.hasActiveCountdown)
    }

    // 6. Data compatibility with 1.8.3 AppConfig backups
    @Test
    fun legacyAppConfigWithout184HapticFieldsDeserializesAndMapsCleanly() {
        val legacyConfigJson = """{"haptics":true,"hapticIntensity":85}"""
        val decoded = BackupFormat.tolerant.decodeFromString<AppConfig>(legacyConfigJson)
        assertTrue(decoded.haptics)
        assertEquals(85, decoded.hapticIntensity)
        assertEquals("MEDIUM", decoded.hapticIntensityMode)
        assertEquals("ADAPTIVE", decoded.hapticType)
        assertEquals(HapticIntensityMode.STRONG, HapticIntensityMode.resolve(null, true, 85))
        assertEquals(HapticIntensityMode.OFF, HapticIntensityMode.resolve("MEDIUM", false, 85))
    }
}
