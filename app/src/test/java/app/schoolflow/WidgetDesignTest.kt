package app.schoolflow

import app.schoolflow.ai.*
import app.schoolflow.widget.*
import org.junit.Assert.*
import org.junit.Test

class WidgetDesignTest {
    @Test fun consecutivePatchesPreviewAndApplyTheSameComposition() {
        val widget = InstalledWidgetInfo(8, WidgetKind.WIDE, 240, 120, true)
        val before = WidgetStyle.forKind(widget.kind).copy(fields = WidgetTemplate.DUO.fields + WidgetField.ROOM)
        val library = WidgetLibrary(instances = mapOf(widget.appWidgetId to before))
        val first = WidgetAiCustomizer.applyValidatedPatch(before, """
            {"order":["TIMER","CURRENT"],"positions":{"TIMER":"TOP"},"verticalAlign":"CENTER",
             "spacing":{"paddingHorizontal":8,"marginVertical":3},"fields":{"ROOM":false,"HOMEWORK":true},
             "typography":{"TIMER":{"size":26,"weight":"SEMIBOLD","align":"END","color":"#92e8b1"}}}
        """.trimIndent(), kind = widget.kind).getOrThrow()
        val second = WidgetAiCustomizer.applyValidatedPatch(first.style, """
            {"typography":{"TIMER":{"size":24}},"glow":{"color":"#99FFAA","intensity":30,"targets":"ALL"}}
        """.trimIndent(), kind = widget.kind).getOrThrow()

        val updated = WidgetConfigurationPlanner.applyPatchToLibrary(
            library, listOf(widget), null, second.style, targetInstanceId = widget.appWidgetId,
            patches = first.patches + second.patches
        ).first.style(widget.appWidgetId, widget.kind)!!
        assertEquals(second.style, updated)
        assertEquals(WidgetBlock.TIMER, updated.order.first())
        assertEquals(WidgetPosition.TOP, updated.position(WidgetElement.TIMER))
        assertEquals(WidgetVerticalAlign.CENTER, updated.adaptation.verticalAlign)
        assertEquals(3, updated.geometry.marginVertical)
        assertEquals(WidgetWeight.SEMIBOLD, updated.text(WidgetText.TIMER).weight)
        assertEquals(WidgetAlign.END, updated.text(WidgetText.TIMER).align)
        assertEquals(24, updated.text(WidgetText.TIMER).size)
        assertFalse(WidgetField.ROOM in updated.fields)
        assertTrue(WidgetField.HOMEWORK in updated.fields)
        assertTrue(updated.glow.hasTarget(GlowTarget.ICONS))
        assertTrue(updated.glow.hasTarget(GlowTarget.PROGRESS))
        assertTrue(updated.glow.hasTarget(GlowTarget.CONTOURS))
    }

    @Test fun rejectsUnsafeCompositionWithoutMutatingTheBase() {
        val kind = WidgetKind.GRADES
        val base = WidgetStyle.forKind(kind)
        listOf(
            """{"order":["TIMER","TIMER"]}""",
            """{"positions":{"ICON":"OUTSIDE"}}""",
            """{"spacing":{"marginVertical":70}}""",
            """{"typography":{"TIMER":{"weight":"UNKNOWN"}}}""",
            """{"typography":{"GRADE":{"color":"#000000"}}}""",
            """{"fields":{"AVERAGE":false,"GRADES":false}}"""
        ).forEach { patch ->
            assertTrue(patch, WidgetAiCustomizer.applyValidatedPatch(base, patch, kind = kind).isFailure)
        }
        assertEquals(base, WidgetStyle.forKind(kind))
    }

    @Test fun unifiedFontAndSystemicSoftGlowCoverAllWidgetElements() {
        val wide = WidgetStyle.forKind(WidgetKind.WIDE).designerTheme(WidgetPreset.AMOLED)
        assertEquals(WidgetFont.INTER, wide.font)
        assertTrue(WidgetText.entries.all { wide.text(it).font == WidgetFont.INTER })
        assertTrue(wide.glow.enabled)
        assertEquals(GlowColorSource.TEXT, wide.glow.colorSource)
        assertEquals(GlowPreset.SOFT, GlowPreset.match(wide.glow))
        // Every element (date, weekday, status, lesson number, active subject, next subject, timer, captions) glows uniformly
        for (target in listOf(
            GlowTarget.DATE, GlowTarget.WEEKDAY, GlowTarget.HEADERS, GlowTarget.LESSON_NUMBER,
            GlowTarget.CURRENT_SUBJECT, GlowTarget.NEXT_SUBJECT, GlowTarget.LESSON_TIMER,
            GlowTarget.LESSON_TIME, GlowTarget.ROOM, GlowTarget.SECONDARY
        )) {
            assertTrue("Expected unified soft glow on ${target.name}", wide.glow.hasTarget(target))
        }

        // Single-role font patch MUST unify all roles on the widget — never mix fonts!
        val monoPatch = WidgetAiCustomizer.applyValidatedPatch(
            wide,
            """{"typography":{"SUBJECT":{"font":"MONO"}}}""",
            kind = WidgetKind.WIDE
        ).getOrThrow().style
        assertEquals(WidgetFont.MONO, monoPatch.font)
        assertTrue(WidgetText.entries.all { monoPatch.text(it).font == WidgetFont.MONO })

        // Verify the 3 Widget Designer themes: AMOLED, Minimal White (SNOW), Liquid Glass
        val amoled = monoPatch.designerTheme(WidgetPreset.AMOLED)
        assertEquals(WidgetPreset.AMOLED, amoled.preset)
        assertTrue(amoled.glow.enabled)
        assertEquals(GlowTarget.entries.toSet(), amoled.glow.effectiveTargets())
        assertTrue(WidgetText.entries.all { amoled.text(it).font == amoled.font })

        val minimalWhite = amoled.designerTheme(WidgetPreset.SNOW)
        assertEquals(WidgetPreset.SNOW, minimalWhite.preset)
        assertFalse("Minimal White stays crisp without dark smudge glow", minimalWhite.glow.enabled)
        assertTrue(WidgetText.entries.all { minimalWhite.text(it).font == minimalWhite.font })

        val liquidGlass = minimalWhite.designerTheme(WidgetPreset.LIQUID_GLASS)
        assertEquals(WidgetPreset.LIQUID_GLASS, liquidGlass.preset)
        assertEquals(72, liquidGlass.alpha(WidgetInk.BACKGROUND))
        assertEquals(1, liquidGlass.geometry.border)
        assertEquals(0, liquidGlass.geometry.shadow)
        assertTrue(liquidGlass.glow.enabled)
        assertEquals(GlowTarget.entries.toSet(), liquidGlass.glow.effectiveTargets())
    }

    @Test fun developerKeyStrictlyGatesExperimentalFeaturesAndAgentAccessIsAlwaysEnabled() {
        val free = AiSettingsState()
        assertFalse(free.hasDeveloperKeyAccess)
        assertTrue(free.agentPersonalDataAccessEnabled)

        // Regular Beta Premium Lifetime WITHOUT developer key must NOT see developer-only features
        val betaRegular = AiSettingsState(
            betaTesterActivated = true,
            betaTesterRole = BetaAccessRole.BETA_TESTER.name
        )
        assertTrue(betaRegular.isBetaPremiumLifetime)
        assertTrue(betaRegular.hasExperimentalAccess)
        assertFalse(betaRegular.hasDeveloperKeyAccess)

        // Paid subscription without developer key must NOT see developer-only features
        val paidUltra = AiSettingsState(
            account = AccountState(signedIn = true, tier = SubscriptionTier.ULTRA)
        )
        assertFalse(paidUltra.hasDeveloperKeyAccess)

        // Server-verified Developer key grants developer access
        val serverDev = AiSettingsState(
            developerServerVerified = true,
            account = AccountState(signedIn = true, tier = SubscriptionTier.DEVELOPER)
        )
        assertTrue(serverDev.hasDeveloperKeyAccess)

        // Legacy SF-DEV role key also grants developer access
        val legacyDev = AiSettingsState(
            betaTesterActivated = true,
            betaTesterRole = BetaAccessRole.DEVELOPER.name
        )
        assertTrue(legacyDev.hasDeveloperKeyAccess)
    }
}
