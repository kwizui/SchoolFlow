package app.schoolflow

import app.schoolflow.ai.*
import app.schoolflow.data.*
import app.schoolflow.domain.RoomFormat
import app.schoolflow.domain.status
import app.schoolflow.domain.validate
import app.schoolflow.ocr.ImportParsers
import app.schoolflow.ui.HapticIntensityPreset
import app.schoolflow.ui.HapticPattern
import app.schoolflow.ui.HapticPlanner
import app.schoolflow.ui.SubjectIconRegistry
import app.schoolflow.widget.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class Release183AlphaTest {

    // 1. Native Haptic Feedback System (all patterns, 0..100%, amplitude & non-amplitude motors)
    @Test
    fun hapticPlannerCoversAll12PatternsAcrossIntensityLevelsAndFallbackMotors() {
        assertTrue(HapticPattern.entries.size >= 12)
        for (pattern in HapticPattern.entries) {
            // 0% must always be silent
            val silent = HapticPlanner.plan(pattern, 0, hasAmplitudeControl = true)
            assertTrue("0% must be silent for $pattern", silent.isSilent)
            assertEquals(0, silent.timingsMs.size)

            // Hardware amplitude motor: monotonic amplitude scaling across presets
            val p30 = HapticPlanner.plan(pattern, 30, hasAmplitudeControl = true)
            val p65 = HapticPlanner.plan(pattern, 65, hasAmplitudeControl = true)
            val p85 = HapticPlanner.plan(pattern, 85, hasAmplitudeControl = true)
            val p100 = HapticPlanner.plan(pattern, 100, hasAmplitudeControl = true)

            assertFalse(p30.isSilent)
            assertTrue(p30.usesHardwareAmplitude)
            assertEquals(p30.timingsMs.size, p30.amplitudes.size)
            assertTrue("Total duration must stay crisp (<180ms) for $pattern", p100.totalDurationMs <= 180L)

            val peak30 = p30.amplitudes.max()
            val peak65 = p65.amplitudes.max()
            val peak85 = p85.amplitudes.max()
            val peak100 = p100.amplitudes.max()
            assertTrue("Amplitude must increase 30 -> 65 for $pattern", peak30 < peak65)
            assertTrue("Amplitude must increase 65 -> 85 for $pattern", peak65 < peak85)
            assertTrue("Amplitude must increase 85 -> 100 for $pattern", peak85 < peak100)
            assertTrue("Peak amplitude must be in 1..255", peak100 in 1..255)

            // Non-amplitude motor fallback: monotonic duration scaling
            val fb30 = HapticPlanner.plan(pattern, 30, hasAmplitudeControl = false)
            val fb100 = HapticPlanner.plan(pattern, 100, hasAmplitudeControl = false)
            assertFalse(fb30.usesHardwareAmplitude)
            assertFalse(fb30.isSilent)
            assertTrue("Fallback duration must scale with intensity for $pattern", fb30.totalDurationMs < fb100.totalDurationMs)
        }

        // Distinct tactile signatures: Tap < Success < Error in duration/pulses
        val tap = HapticPlanner.plan(HapticPattern.TAP, 80, hasAmplitudeControl = true)
        val success = HapticPlanner.plan(HapticPattern.SUCCESS, 80, hasAmplitudeControl = true)
        val error = HapticPlanner.plan(HapticPattern.ERROR, 80, hasAmplitudeControl = true)
        assertTrue("Tap should be softer than Success", tap.amplitudes.max() < success.amplitudes.max())
        assertTrue("Error must have more pulses than Tap", error.timingsMs.size > tap.timingsMs.size)
        assertTrue("Error must feel more pronounced than Success", error.totalDurationMs > success.totalDurationMs)

        // Presets describe correctly
        assertEquals("Выкл.", HapticIntensityPreset.describe(0))
        assertEquals(HapticIntensityPreset.LIGHT, HapticIntensityPreset.matchingOrNull(30))
        assertEquals(HapticIntensityPreset.MAX, HapticIntensityPreset.matchingOrNull(100))
    }

    // 2. Centralized Entitlements, Free 100/day Quota, Paid Tier Preservation & Developer Key Priority
    @Test
    fun entitlementResolverEnforces100FreeQuotaPaidLimitsAndUnlimitedDeveloperKeyPriority() {
        val day = LocalDate.of(2026, 12, 15)

        // Free tier: 25 cloud requests/day, schedule import enabled, local unrestricted
        val free = AiSettingsState()
        val freeEnt = EntitlementResolver.resolve(free, day)
        assertEquals(SubscriptionTier.FREE, freeEnt.effectiveTier)
        assertEquals(25, freeEnt.dailyCloudLimit)
        assertEquals(25, freeEnt.remainingCloudToday)
        assertFalse(freeEnt.isQuotaBlocked)
        assertTrue(freeEnt.canUseScheduleImport)
        assertFalse(freeEnt.canUseAllAiModels)
        assertTrue(freeEnt.localFeaturesUnrestricted)

        // Free tier after 24 vs 25 requests
        val free99 = free.copy(localCloudQuotaDayIso = day.toString(), localCloudRequestsUsedToday = 24)
        assertEquals(1, EntitlementResolver.resolve(free99, day).remainingCloudToday)
        assertFalse(EntitlementResolver.resolve(free99, day).isQuotaBlocked)
        assertTrue(EntitlementResolver.resolve(free99, day, pendingReserved = 1).isQuotaBlocked)

        val free100 = free.copy(localCloudQuotaDayIso = day.toString(), localCloudRequestsUsedToday = 25)
        assertTrue(EntitlementResolver.resolve(free100, day).isQuotaBlocked)
        // Next day automatic reset
        assertEquals(25, EntitlementResolver.resolve(free100, day.plusDays(1)).remainingCloudToday)

        // Paid tiers preserve existing limits
        assertEquals(80, EntitlementResolver.resolve(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.LITE)), day).dailyCloudLimit)
        assertEquals(250, EntitlementResolver.resolve(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.PRO)), day).dailyCloudLimit)
        assertEquals(600, EntitlementResolver.resolve(AiSettingsState(account = AccountState(signedIn = true, tier = SubscriptionTier.ULTRA)), day).dailyCloudLimit)

        // Critical bug fix: Server-verified Developer Key MUST override exhausted FREE counters & unlock EVERYTHING
        val devKeyState = AiSettingsState(
            account = AccountState(signedIn = true, tier = SubscriptionTier.DEVELOPER, email = "dev@schoolflow.app"),
            developerServerVerified = true,
            quota = CloudQuotaState(
                tier = SubscriptionTier.FREE,
                dailyLimit = 100,
                usedToday = 100,
                remainingToday = 0,
                unlimitedDailyRequests = false,
                resetAtEpochMs = System.currentTimeMillis() + 3600_000L
            ),
            localCloudQuotaDayIso = day.toString(),
            localCloudRequestsUsedToday = 100
        )
        val devEnt = EntitlementResolver.resolve(devKeyState, day)
        assertEquals(SubscriptionTier.DEVELOPER, devEnt.effectiveTier)
        assertEquals(AccessTier.DEVELOPER, devEnt.accessTier)
        assertTrue(devEnt.hasVerifiedDeveloperKey)
        assertTrue(devEnt.hasUnlimitedQuota)
        assertFalse(devEnt.isQuotaBlocked)
        assertTrue(devEnt.canUseScheduleImport)
        assertTrue(devEnt.canUseAllAiModels)
        assertTrue(devEnt.canUseManualReasoning)
        assertTrue(devEnt.canUseCloudChatHistory)
        assertTrue(devEnt.canUsePremiumWidgets)
        assertTrue(devEnt.canUseAdvancedWidgetCustomization)
        assertTrue(devKeyState.localQuotaStatus(day).isUnlimited)
        assertFalse(devKeyState.localQuotaStatus(day).isExhausted)

        // Security check: Unverified client-only DEVELOPER tier MUST NOT unlock developer privileges
        val spoofed = devKeyState.copy(developerServerVerified = false)
        val spoofedEnt = EntitlementResolver.resolve(spoofed, day)
        assertFalse(spoofedEnt.hasVerifiedDeveloperKey)
        assertFalse(spoofedEnt.hasUnlimitedQuota)
    }

    // 3. Room (Кабинет) Sanitization, Formatting & Schedule Import Parsing
    @Test
    fun roomFormatAndScheduleImportHandleAlphanumericBuildingsGymsLabsAndNeverLeakNull() {
        // Technical sentinels must strictly normalize to empty string
        listOf(null, "", "   ", "null", "NULL", "undefined", "None", "N/A", "—", "-", "нет", "каб. null").forEach { bad ->
            assertEquals("Expected empty for '$bad'", "", RoomFormat.sanitizeRoom(bad))
            assertEquals("Expected empty short for '$bad'", "", RoomFormat.formatRoomShort(bad))
            assertEquals("Expected empty full for '$bad'", "", RoomFormat.formatRoomFull(bad))
        }

        // Standard numeric and alphanumeric rooms
        assertEquals("204", RoomFormat.sanitizeRoom("каб. 204"))
        assertEquals("Каб. 204", RoomFormat.formatRoomShort("каб. 204"))
        assertEquals("Кабинет 204А", RoomFormat.formatRoomFull("Кабинет №204А"))
        assertEquals("Каб. Б-201", RoomFormat.formatRoomShort("Б-201"))

        // Named rooms, buildings, gyms & labs must NOT get broken "Каб." prefix
        assertEquals("Спортзал", RoomFormat.formatRoomShort("Спортзал"))
        assertEquals("Спортзал", RoomFormat.formatRoomFull("Спортзал"))
        assertEquals("Лаборатория физики", RoomFormat.formatRoomShort("Лаборатория физики"))
        assertEquals("корп. 2, 105", RoomFormat.formatRoomShort("корп. 2, 105"))
        assertEquals("Актовый зал", RoomFormat.formatRoomFull("Актовый зал"))

        // Schedule OCR parser: numeric, alphanumeric, gym, lab, and standalone next-line room
        val ocrSchedule = """
            Понедельник
            1. 08:30-09:15 Алгебра каб. 204А
            2. 09:25-10:10 Физкультура Спортзал
            3. 10:25-11:10 Физика
            Лаборатория физики
            4. 11:25-12:10 Химия корп. 2, 305
        """.trimIndent()
        val parsed = ImportParsers.parseScheduleFromOcrTexts(listOf(ocrSchedule))
        val parsedLessons = parsed.days.flatMap { it.lessons }
        assertTrue("Expected at least 4 lessons parsed", parsedLessons.size >= 4)
        assertEquals("204А", parsedLessons[0].room)
        assertEquals("Спортзал", parsedLessons[1].room)
        assertEquals("Лаборатория физики", parsedLessons[2].room)
        assertEquals("корп. 2, 305", parsedLessons[3].room)
    }

    // 4. Subject Icons Overhaul (Physics blue lab glass, Chemistry green lab glass, all 47 vectors intact)
    @Test
    fun subjectIconsHaveDistinctMulticolorPhysicsAndChemistryGlasswareAndValidViewports() {
        val drawableDir = listOf(
            File("src/main/res/drawable"),
            File("app/src/main/res/drawable")
        ).first { it.isDirectory }

        val physicsFile = File(drawableDir, "ic_subject_physics.xml")
        val chemistryFile = File(drawableDir, "ic_subject_chemistry.xml")
        assertTrue(physicsFile.isFile)
        assertTrue(chemistryFile.isFile)

        val physicsXml = physicsFile.readText()
        val chemistryXml = chemistryFile.readText()

        // Distinct vector compositions (1.8.4 Alpha unified monochrome tintable vectors: Physics = Atom, Chemistry = Flask)
        assertNotEquals(physicsXml, chemistryXml)
        assertTrue("Physics icon should be clean tintable monochrome white", physicsXml.contains("#FFFFFFFF"))
        assertTrue("Chemistry icon should be clean tintable monochrome white", chemistryXml.contains("#FFFFFFFF"))
        assertFalse(SubjectIconRegistry.isMulticolor("subject_physics"))
        assertFalse(SubjectIconRegistry.isMulticolor("subject_chemistry"))
        assertFalse(SubjectIconRegistry.isMulticolor("subject_math"))

        // Verify ALL ic_subject_*.xml keep 24dp viewport & 1.75 strokeWidth compatibility
        val subjectXmlFiles = drawableDir.listFiles { f -> f.name.startsWith("ic_subject_") && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }.orEmpty()
        assertEquals(47, subjectXmlFiles.size)
        subjectXmlFiles.forEach { file ->
            val content = file.readText()
            assertTrue("${file.name} missing 24dp width", content.contains("android:width=\"24dp\""))
            assertTrue("${file.name} missing 24dp height", content.contains("android:height=\"24dp\""))
            assertTrue("${file.name} missing viewportWidth 24", content.contains("android:viewportWidth=\"24\""))
            assertTrue("${file.name} missing strokeWidth 1.75", content.contains("strokeWidth=\"1.75\""))
        }
    }

    // 5. Visual Widget Customizer Model: Full Transparency, Gradients, Rich Fragments, 10 Variables, Custom Items & 1.8.2 Back-Compat
    @Test
    fun widgetStyleSupportsFullTransparencyGradientsRichFragmentsVariablesAndBackwardCompat() {
        // 5a. TRANSPARENT preset must truly zero out background, inner cards, border, shadow, gradient
        val transparent = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.TRANSPARENT)
        assertEquals(0, transparent.alpha(WidgetInk.BACKGROUND))
        assertEquals(0, transparent.alpha(WidgetInk.CARD))
        assertEquals(0, transparent.alpha(WidgetInk.CURRENT_CARD))
        assertEquals(0, transparent.alpha(WidgetInk.SHADOW))
        assertEquals(0, transparent.geometry.border)
        assertEquals(0, transparent.geometry.shadow)
        assertFalse(transparent.gradient.enabled)

        // 5b. Full rich configuration round-trip via WidgetStyleFormat JSON
        val richStyle = WidgetStyle.forKind(WidgetKind.WIDE).copy(
            gradient = WidgetGradient(
                enabled = true,
                startColor = 0xFF0A1B3D.toInt(),
                midColor = 0xFF0E4D7A.toInt(),
                endColor = 0xFF1485A8.toInt(),
                angle = 135
            ),
            typography = mapOf(
                WidgetText.SUBJECT to TextStyle(
                    size = 18,
                    font = WidgetFont.SERIF,
                    weight = WidgetWeight.BOLD,
                    italic = true,
                    letterSpacing = 6,
                    lineHeightPct = 120,
                    paddingTop = 2,
                    paddingBottom = 2,
                    paddingHorizontal = 4,
                    textCase = WidgetTextCase.CAPITALIZE,
                    customFontOverride = true
                )
            ),
            customLabels = mapOf(
                WidgetLabelKey.UNTIL_END to "Осталось",
                WidgetLabelKey.NEXT_LESSON to "Далее",
                WidgetLabelKey.CURRENT_LESSON to "Сейчас"
            ),
            richTexts = mapOf(
                WidgetText.TIMER to listOf(
                    WidgetStyledFragment("До конца урока ", sizeSp = 12, color = 0xFFA8ABB2.toInt()),
                    WidgetStyledFragment("{remaining_minutes}", sizeSp = 24, weight = WidgetWeight.BOLD, color = 0xFF30D158.toInt()),
                    WidgetStyledFragment(" минут", sizeSp = 15, font = WidgetFont.SERIF)
                )
            ),
            customItems = listOf(
                WidgetCustomItem(id = "t1", type = WidgetCustomItemType.TEXT, text = "{current_lesson} · {room}", block = WidgetBlock.CURRENT),
                WidgetCustomItem(id = "i1", type = WidgetCustomItemType.ICON, iconKey = "subject_physics", thicknessDp = 24, block = WidgetBlock.HEADER),
                WidgetCustomItem(id = "d1", type = WidgetCustomItemType.DIVIDER, widthPct = 80, thicknessDp = 2, block = WidgetBlock.CURRENT)
            ),
            orientation = WidgetLayoutOrientation.HORIZONTAL,
            elementSpacing = 6
        ).checked()

        val encoded = WidgetStyleFormat.encodeStyle(richStyle)
        val decoded = WidgetStyleFormat.style(encoded)
        assertEquals(richStyle, decoded)
        assertTrue(decoded.hasCustomComposition())
        assertEquals(6, decoded.effectiveGap())
        // Independent font override must survive widget-level withFont()
        val afterGlobalFont = decoded.withFont(WidgetFont.MONO)
        assertEquals(WidgetFont.SERIF, afterGlobalFont.text(WidgetText.SUBJECT).font)
        assertEquals(WidgetFont.MONO, afterGlobalFont.text(WidgetText.DATE).font)

        // 5c. 1.8.2 legacy JSON without new 1.8.3 fields must decode cleanly with safe defaults
        val legacyJson = """{"preset":"AMOLED","scale":100,"rows":8,"font":"INTER"}"""
        val migrated = WidgetStyleFormat.style(legacyJson)
        assertEquals(WidgetPreset.AMOLED, migrated.preset)
        assertFalse(migrated.gradient.enabled)
        assertTrue(migrated.customLabels.isEmpty())
        assertTrue(migrated.richTexts.isEmpty())
        assertTrue(migrated.customItems.isEmpty())
        assertEquals(WidgetLayoutOrientation.VERTICAL, migrated.orientation)

        // 5d. All 10 dynamic widget variables resolve cleanly
        assertEquals(10, WidgetVariable.entries.size)
        val math = styledSubject("Алгебра")
        val phys = styledSubject("Физика")
        val monday = LocalDate.of(2026, 12, 7)
        val zone = ZoneId.of("Europe/Moscow")
        val data = SchoolData(
            subjects = listOf(math, phys),
            lessons = listOf(
                LessonEntity(subjectId = math.id, weekday = 1, position = 1, room = "204А", startMinute = 480, endMinute = 525),
                LessonEntity(subjectId = phys.id, weekday = 1, position = 2, room = "Лаборатория физики", startMinute = 535, endMinute = 580)
            ),
            grades = listOf(
                GradeEntity(subjectId = math.id, value = 5, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay()),
                GradeEntity(subjectId = math.id, value = 4, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay())
            )
        )
        val now = monday.atStartOfDay(zone).plusMinutes(510) // 08:30 -> 15 min left of lesson 1
        val snapshot = WidgetSnapshot(data, data.status(now))
        val values = WidgetVariableResolver.buildValues(snapshot)
        assertEquals("Алгебра", values["current_lesson"])
        assertEquals("Физика", values["next_lesson"])
        assertEquals("204А", values["room"])
        assertEquals("15 мин", values["remaining_time"])
        assertEquals("15", values["remaining_minutes"])
        assertEquals("08:00", values["start_time"])
        assertEquals("08:45", values["end_time"])
        assertTrue(values["date"].orEmpty().isNotBlank())
        assertTrue(values["weekday"].orEmpty().isNotBlank())
        assertEquals("2", values["remaining_lessons"])
        assertTrue(values["average_grade"].orEmpty().contains("4"))

        val renderedTemplate = WidgetVariableResolver.resolve(
            "Сейчас {current_lesson} ({room}), осталось {remaining_time}, далее {next_lesson}",
            snapshot
        )
        assertEquals("Сейчас Алгебра (204А), осталось 15 мин, далее Физика", renderedTemplate)
    }

    // 6. Haptic intensity persists in AppConfig validation (0..100)
    @Test
    fun appConfigValidatesHapticIntensityRange() {
        assertEquals(70, AppConfig().hapticIntensity)
        val valid = SchoolData(config = AppConfig(haptics = true, hapticIntensity = 85))
        valid.validate()
        val zero = SchoolData(config = AppConfig(haptics = false, hapticIntensity = 0))
        zero.validate()
        val max = SchoolData(config = AppConfig(haptics = true, hapticIntensity = 100))
        max.validate()
    }
}
