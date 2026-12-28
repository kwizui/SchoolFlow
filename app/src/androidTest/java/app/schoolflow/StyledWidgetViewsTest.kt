package app.schoolflow

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Parcel
import android.widget.RemoteViews
import java.io.File
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectEntity
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.status
import app.schoolflow.ui.PreviewMoment
import app.schoolflow.ui.previewSnapshot
import app.schoolflow.widget.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class StyledWidgetViewsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val time = ZonedDateTime.parse("2026-12-07T08:18:00+03:00[Europe/Moscow]")

    @Test fun allPresetsIncludingLiquidGlassAndProviderSizesRenderCleanly() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val sample = sample(PreviewMoment.LEFT_7)
            for (kind in WidgetKind.entries) {
                val style = WidgetStyle.forKind(kind)
                val view = build(renderer, sample, style, kind.width, kind.height)
                val texts = view.texts()
                if (kind == WidgetKind.GRADES) {
                    assertTrue(kind.name + texts, texts.any { it.contains("4,67") })
                    assertTrue(kind.name + texts, texts.any { it.contains("за неделю") || it.contains("Средний балл") })
                } else {
                    assertTrue(kind.name + texts, texts.any { "Алгебра" in it })
                    assertTrue("${kind.name} must display remaining time: $texts", texts.any { it.contains("07:00") })
                }
                assertTrue(kind.name, view.width > 0 && view.height > 0)
                assertNoOverflowOrOverlap(view, kind.name)
            }

            val emptyGradesSample = sample(PreviewMoment.MIDDLE).let {
                WidgetSnapshot(it.data.copy(grades = emptyList()), it.day)
            }
            val emptyGradesView = build(renderer, emptyGradesSample, WidgetStyle.forKind(WidgetKind.GRADES),
                WidgetKind.GRADES.width, WidgetKind.GRADES.height)
            assertTrue(emptyGradesView.texts().any { it.contains("Нет оценок за неделю") })

            WidgetPreset.entries.forEach { preset ->
                val view = build(renderer, sample, WidgetStyle.forKind(WidgetKind.WIDE).theme(preset), 230, 120)
                val bitmap = view.findViewById<ImageView>(R.id.styled_widget_surface).image()
                val center = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                when (preset) {
                    WidgetPreset.TRANSPARENT -> assertEquals(0, Color.alpha(center))
                    WidgetPreset.LIQUID_GLASS -> {
                        val centerAlpha = Color.alpha(center)
                        assertTrue("Liquid Glass center should be translucent, was $centerAlpha", centerAlpha in 70..220)
                        val rimPixel = bitmap.getPixel(bitmap.width / 4, 2)
                        assertTrue("Liquid Glass top rim should catch specular light", Color.alpha(rimPixel) > 0)
                    }
                    else -> assertTrue(preset.label, Color.alpha(center) > 0)
                }
                val timerTv = view.children().filterIsInstance<TextView>().first { "07:00" in it.text.toString() }
                val c = timerTv.currentTextColor
                val bgForContrast = when (preset) {
                    WidgetPreset.TRANSPARENT -> Color.BLACK
                    else -> center
                }
                assertTrue("${preset.label} countdown must meet readable contrast (#${Integer.toHexString(c)})",
                    ColorUtils.calculateContrast(c, ColorUtils.compositeColors(bgForContrast, Color.BLACK)) >= 4.5 ||
                        ColorUtils.calculateContrast(c, ColorUtils.compositeColors(bgForContrast, Color.WHITE)) >= 4.5)
                assertNoOverflowOrOverlap(view, preset.name)
            }
        }
    }

    @Test fun glassStaysTranslucentAndLegibleOnLightDarkAndColoredBackdrops() {
        instrumentation.runOnMainSync {
            val glass = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS)
            val palette = WidgetPalette(context, glass, WidgetState.LESSON)
            val background = palette.value(WidgetInk.BACKGROUND)
            assertTrue(Color.alpha(background) in 155..200)
            for (wallpaper in listOf(Color.WHITE, Color.BLACK, Color.MAGENTA, 0xFFFFC246.toInt())) {
                val composite = ColorUtils.compositeColors(background, wallpaper)
                for (ink in listOf(WidgetInk.SUBJECT, WidgetInk.TIMER, WidgetInk.SECONDARY)) {
                    assertTrue("Contrast for $ink on ${Integer.toHexString(wallpaper)}",
                        ColorUtils.calculateContrast(palette.value(ink), composite) >= 4.5)
                }
            }
            val muted = WidgetPalette(context, glass.copy(overallOpacity = 50, opacity = glass.opacity + (WidgetInk.TIMER to 40)),
                WidgetState.LESSON)
            assertEquals(51, Color.alpha(muted.value(WidgetInk.TIMER)))
            assertEquals((Color.alpha(background) / 2f).roundToInt(), Color.alpha(muted.value(WidgetInk.BACKGROUND)))
        }
    }

    @Test fun movesElementsAndProgressInRenderedWidgetAndKeepsCompactCountdown() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.WIDE).let {
                it.copy(fields = it.fields + setOf(WidgetField.DATE, WidgetField.TIMER_CAPTION, WidgetField.REMAINING))
            }.place(WidgetElement.TIMER, WidgetPosition.TOP)
                .place(WidgetElement.TIMER_CAPTION, WidgetPosition.BOTTOM)
                .place(WidgetElement.STATUS, WidgetPosition.BOTTOM)
                .place(WidgetElement.ICON, WidgetPosition.BOTTOM)
                .place(WidgetElement.ROOM, WidgetPosition.TOP)
                .place(WidgetElement.PROGRESS, WidgetPosition.TOP)
            val view = build(renderer, sample(PreviewMoment.LEFT_3), style, 252, 300)
            val texts = view.texts()
            val timerIndex = texts.indexOfFirst { "03:00" in it }
            assertTrue(texts.toString(), timerIndex in 0 until texts.indexOf("Алгебра"))
            assertTrue(texts.toString(), texts.any { it == "Урок" || it == "До конца урока" || it.startsWith("Урок: ") })
            assertTrue(texts.toString(), texts.none { it.startsWith("До конца урока:") })
            val progress = view.findViewById<ImageView>(R.id.styled_image)
            val title = view.children().filterIsInstance<TextView>().first { it.text.toString() == "Алгебра" }
            val ownIcon = view.children().filterIsInstance<ImageView>()
                .last { it.id == R.id.styled_icon_start && it.visibility == View.VISIBLE }
            assertTrue(view.topOf(progress) < view.topOf(title))
            assertTrue(view.topOf(ownIcon) > view.topOf(title))
            val compact = build(renderer, sample(PreviewMoment.LEFT_3), style, 218, 48, preview = false)
            assertTrue(compact.texts().any { "Алгебра" in it })
            assertTrue(compact.children().filterIsInstance<Chronometer>().any { it.visibility == View.VISIBLE && it.isCountDown })
            assertNoOverflowOrOverlap(view, "positions")
            assertNoOverflowOrOverlap(compact, "compact-positions")
        }
    }

    @Test fun inexactModeShowsMinutesAndDoesNotStartChronometers() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val sample = sample(PreviewMoment.LEFT_3)
            val host = FrameLayout(context)
            val style = WidgetStyle.forKind(WidgetKind.WIDE)
            val styled = renderer.render(sample, style, 230f, 140f, allowLive = false).apply(context, host)
            val texts = styled.texts()
            assertTrue(texts.toString(), texts.any { it == "Урок" || it == "До конца урока" || it.startsWith("Урок: ") })
            assertTrue(texts.toString(), texts.any { "3 мин" in it })
            assertFalse(styled.children().filterIsInstance<Chronometer>().any { it.visibility == View.VISIBLE })
            val classic = WidgetRenderer(context).createViews(WidgetKind.SMALL, sample, timerBase = null).apply(context, host)
            assertEquals(View.GONE, classic.findViewById<View>(R.id.widget_clock).visibility)
            assertEquals("3 мин", classic.findViewById<TextView>(R.id.widget_clock_static).text.toString())
        }
    }

    private fun View.topOf(descendant: View): Int {
        val bounds = Rect(0, 0, descendant.width, descendant.height)
        (this as ViewGroup).offsetDescendantRectToMyCoords(descendant, bounds)
        return bounds.top
    }

    @Test fun layoutAndProgressChangeWithTheActualAvailableSize() {
        instrumentation.runOnMainSync {
            val sample = sample(PreviewMoment.LEFT_7)
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.WIDE).copy(
                fields = setOf(WidgetField.CURRENT, WidgetField.SUBJECT, WidgetField.TIMER, WidgetField.PROGRESS)
            )
            val compact = build(renderer, sample, style, 112, 110)
            val panel = build(renderer, sample, style, 218, 112)
            val large = build(renderer, sample, style, 270, 236)
            val portrait = build(renderer, sample, style, 112, 210)
            fun subject(view: View) = view.children().filterIsInstance<TextView>().first { it.text.toString() == "Алгебра" }
            fun timer(view: View) = view.children().filterIsInstance<TextView>().first { "07:00" in it.text.toString() }
            fun meter(view: View) = view.children().filterIsInstance<ImageView>().filter { it.id == R.id.styled_image }
                .map { it.image() }.filter { it.width * 160f / it.density > 20f }.maxByOrNull { it.height * 160f / it.density }!!
            fun height(view: View): Float = meter(view).let { it.height * 160f / it.density }
            assertNull(compact.findViewById<View>(R.id.adaptive_hero))
            assertNotNull(portrait.findViewById<View>(R.id.adaptive_hero))
            val panelTopDelta = kotlin.math.abs(panel.topOf(subject(panel)) - panel.topOf(timer(panel)))
            assertTrue("Panel columns differ by $panelTopDelta px",
                panelTopDelta <= 12 * context.resources.displayMetrics.density)
            assertTrue(subject(large).textSize > subject(panel).textSize)
            assertTrue("large ${timer(large).textSize} compact ${timer(compact).textSize}",
                timer(large).textSize > timer(compact).textSize)
            assertTrue(height(large) > height(compact))
            assertTrue(meter(large).width * 160f / meter(large).density > meter(compact).width * 160f / meter(compact).density)
            listOf(compact, panel, portrait, large).forEach { assertNoOverflowOrOverlap(it, "adapted size") }
        }
    }

    @Test fun agendaUsesDedicatedAlignedColumnsAndSupportsSquareAndRoundedCorners() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.DAY)
            val view = build(renderer, sample(PreviewMoment.MIDDLE, 16), style, 270, 245)
            val entries = view.children().filter { it.id == R.id.agenda_entry }.toList()
            assertTrue(view.texts().toString(), entries.size in 2..15)
            assertTrue(entries.none { it.background != null || it.findViewById<ImageView>(R.id.agenda_entry_bg)?.drawable != null })
            val first = entries.first()
            assertNotNull(first.findViewById<View>(R.id.agenda_number))
            assertNotNull(first.findViewById<View>(R.id.agenda_time))
            assertNotNull(first.findViewById<View>(R.id.agenda_subject))
            assertTrue(view.texts().any { "Ещё" in it })
            val bitmap = view.findViewById<ImageView>(R.id.styled_widget_surface).image()
            assertEquals(Color.BLACK, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
            assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
            assertNoOverflowOrOverlap(view, "agenda")

            val squareView = build(renderer, sample(PreviewMoment.MIDDLE, 16), style.copy(geometry = WidgetGeometry(radius = 0)), 270, 245)
            val squareBitmap = squareView.findViewById<ImageView>(R.id.styled_widget_surface).image()
            assertEquals(Color.BLACK, squareBitmap.getPixel(0, 0))
            assertNoOverflowOrOverlap(squareView, "agenda-square")
        }
    }

    @Test fun sparseAgendaFillsTallLauncherBoundsWithRowsAndSummary() {
        instrumentation.runOnMainSync {
            val view = build(StyledWidgetRenderer(context), sample(PreviewMoment.MIDDLE, 3),
                WidgetStyle.forKind(WidgetKind.DAY), 270, 460)
            val entries = view.children().filter { it.id == R.id.agenda_entry }.toList()
            assertEquals(3, entries.size)
            val summary = view.findViewById<ViewGroup>(R.id.adaptive_summary)
            assertTrue(summary.childCount > 0)
            assertTrue(view.topOf(summary) > view.height * .75f)
            val filledRowsHeight = entries.last().bottom - entries.first().top
            assertNoOverflowOrOverlap(view, "tall agenda")
            val fixed = WidgetStyle.forKind(WidgetKind.DAY).copy(adaptation = WidgetAdaptation(fillSpace = false))
            val fixedView = build(StyledWidgetRenderer(context), sample(PreviewMoment.MIDDLE, 3), fixed, 270, 460)
            val fixedSummary = fixedView.findViewById<ViewGroup>(R.id.adaptive_summary)
            assertTrue(fixedSummary.childCount > 0)
            val fixedRows = fixedView.children().filter { it.id == R.id.agenda_entry }.toList()
            assertEquals(entries.size, fixedRows.size)
            assertTrue(filledRowsHeight > fixedRows.last().bottom - fixedRows.first().top)
            assertTrue(fixedView.topOf(fixedSummary) < fixedView.height * .75f)
            assertNoOverflowOrOverlap(fixedView, "tall agenda with fill disabled")
        }
    }

    @Test fun glowKeepsGeometryAndUsesOneNativeClock() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val snapshot = sample(PreviewMoment.LEFT_7)
            fun geometry(view: View): List<List<Any>> = view.children().filterIsInstance<TextView>().map {
                val bounds = Rect(0, 0, it.width, it.height)
                (view as ViewGroup).offsetDescendantRectToMyCoords(it, bounds)
                listOf(it.text.toString(), bounds.left, bounds.top, bounds.width(), bounds.height(),
                    it.baseline, it.textSize, it.paddingTop, it.paddingLeft)
            }.toList()
            for ((width, height) in listOf(112 to 110, 218 to 48, 218 to 115, 270 to 245)) {
                val kind = if (height >= 245) WidgetKind.DAY else WidgetKind.WIDE
                val plain = WidgetStyle.forKind(kind)
                val base = plain.copy(fields = (plain.fields + WidgetField.DATE + WidgetField.WEEKDAY) -
                    setOf(WidgetField.STATUS, WidgetField.NEXT))
                val off = build(renderer, snapshot, base, width, height)
                for (target in listOf(setOf(GlowTarget.DATE), setOf(GlowTarget.WEEKDAY), GlowTarget.entries.toSet())) {
                    val glow = WidgetGlow(color = Color.MAGENTA).preset(GlowPreset.INTENSE)
                        .copy(targets = target, radius = 12)
                    val enabled = build(renderer, snapshot, base.copy(glow = glow), width, height)
                    assertEquals("$width x $height, $target", geometry(off), geometry(enabled))
                    if (height >= 115) {
                        val maskView = enabled.children().filterIsInstance<ImageView>().firstOrNull { it.id == R.id.styled_halo_image && it.drawable != null }
                        assertNotNull("$width x $height / $target ${enabled.texts()}", maskView)
                        val mask = maskView!!.image()
                        val pixels = IntArray(mask.width * mask.height)
                        mask.getPixels(pixels, 0, mask.width, 0, 0, mask.width, mask.height)
                        assertTrue(pixels.any { Color.alpha(it) > 0 })
                    }
                    val zero = build(renderer, snapshot, base.copy(glow = glow.copy(intensity = 0)), width, height)
                    assertEquals(geometry(off), geometry(zero))
                    assertTrue(zero.children().filterIsInstance<ImageView>().none { it.id == R.id.styled_halo_image && it.drawable != null })
                }
                val live = build(renderer, snapshot, base.copy(glow = WidgetGlow().preset(GlowPreset.INTENSE)),
                    width, height, preview = false)
                val clocks = live.children().filterIsInstance<Chronometer>().toList()
                assertEquals(1, clocks.size)
                assertNotNull((clocks.single().parent as ViewGroup).findViewById<ImageView>(R.id.styled_clock_halo).drawable)
                assertEquals(snapshot.countdownBase, clocks.single().base)
                assertTrue(clocks.single().isCountDown)
            }
        }
    }

    @Test fun liveClockKeepsCompleteDigitsAndASeparateGlowingCaption() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.WIDE)
                .copy(glow = WidgetGlow().preset(GlowPreset.INTENSE).applyToAll())
            val states = mapOf(
                PreviewMoment.LEFT_7 to setOf("Урок", "До конца урока"),
                PreviewMoment.BREAK to setOf("Перемена", "До конца перемены"),
                PreviewMoment.BEFORE to setOf("До уроков", "До начала уроков")
            )
            for ((moment, captions) in states) for ((width, height) in listOf(230 to 45, 230 to 125, 235 to 245)) {
                val root = build(renderer, sample(moment), style, width, height, preview = false)
                val clock = root.children().filterIsInstance<Chronometer>().single()
                assertEquals(Chronometer::class.java, clock.javaClass)
                assertTrue(clock.isCountDown)
                assertTrue("$moment $width x $height: ${clock.text}", clock.text.toString().matches(Regex("(?:[0-9]+:)?[0-9]{2}:[0-9]{2}")))
                assertEquals("$moment $width x $height: ${clock.text}", 0, clock.layout.getEllipsisCount(0))
                val caption = root.children().filterIsInstance<TextView>().firstOrNull {
                    it.text.toString().trimEnd(':') in captions &&
                        (it.parent as? ViewGroup)?.findViewById<ImageView>(R.id.styled_halo_image)?.drawable != null
                }
                assertNotNull("$moment $width x $height: ${root.texts()}", caption)
                for (line in 0 until caption!!.layout.lineCount) assertEquals(0, caption.layout.getEllipsisCount(line))
                assertNoOverflowOrOverlap(root, "$moment-caption-$width-$height")
            }
        }
    }

    @Test fun longCountdownAndExactAlarmFallbackUseTheSameGeometryInPreview() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.WIDE).withFont(WidgetFont.MONO)
            val before = sample(PreviewMoment.BEFORE)
            val early = before.day.now.withHour(6).withMinute(12)
            val snapshot = WidgetSnapshot(before.data, before.data.status(early))
            val portrait = build(renderer, snapshot, style, 230, 125, preview = true)
            assertTrue(portrait.texts().toString(), portrait.texts().any { it == "1:48:00" })
            val live = build(renderer, snapshot, style, 230, 125, preview = false)
            val clock = live.children().filterIsInstance<Chronometer>().single()
            assertTrue(clock.text.toString(), clock.text.startsWith("1:47:") || clock.text.startsWith("1:48:"))
            assertEquals(0, clock.layout.getEllipsisCount(0))
            assertNoOverflowOrOverlap(live, "long live clock")
            val root = renderer.render(snapshot, style, 230f, 125f, allowLive = false).apply(context, FrameLayout(context))
            assertTrue(root.children().none { it is Chronometer })
            assertTrue(root.texts().toString(), root.texts().any { it.endsWith("мин") })
        }
    }

    @Test fun customTimeColorsOverrideSemanticDefaultsAndRules() {
        val tone = app.schoolflow.domain.StudyTimeTone.URGENT
        val base = WidgetStyle.forKind(WidgetKind.WIDE)
        val ordinary = WidgetPalette(context, base, WidgetState.LESSON, countdownTone = tone)
        assertEquals(tone.dark, ordinary.value(WidgetInk.TIMER))
        val selected = base.copy(colors = mapOf(WidgetInk.TIMER to WidgetColor(Color.MAGENTA)))
        val palette = WidgetPalette(context, selected, WidgetState.LESSON, dynamic = Color.YELLOW, countdownTone = tone)
        assertEquals(Color.MAGENTA, palette.value(WidgetInk.TIMER))
        assertEquals(Color.WHITE, palette.value(WidgetInk.TIMER, override = Color.WHITE))
        assertEquals(Color.YELLOW, palette.value(WidgetInk.PROGRESS))
    }

    @Test fun reapplyAcrossSettingsLessonsAndSizesLeavesZeroStaleOrDuplicatedViews() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val host = FrameLayout(context)
            fun sizeFor(w: Int, h: Int) = Pair(
                View.MeasureSpec.makeMeasureSpec((w * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((h * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
            )

            // 1. Initial apply(): SMALL AMOLED LEFT_7
            val rv1 = renderer.render(sample(PreviewMoment.LEFT_7), WidgetStyle.forKind(WidgetKind.SMALL), 112f, 110f, preview = true)
            val view = rv1.apply(context, host)
            host.addView(view)
            val (w1, h1) = sizeFor(112, 110)
            view.measure(w1, h1); view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertEquals(1, view.texts().count { it == "Алгебра" })
            assertEquals(1, view.texts().count { "07:00" in it })

            // 2. Reapply in-place with Liquid Glass + switched lesson + live chronometer
            val rv2 = renderer.render(sample(PreviewMoment.BREAK),
                WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS).copy(timer = WidgetTimer(live = true)),
                210f, 106f, preview = false)
            rv2.reapply(context, view)
            val (w2, h2) = sizeFor(210, 106)
            view.measure(w2, h2); view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertTrue(view.texts().toString(), view.texts().count { it == "Перемена" } in 1..2)
            assertTrue(view.children().filterIsInstance<Chronometer>().any { it.visibility == View.VISIBLE && it.isCountDown })
            assertEquals(0, view.texts().count { it == "Алгебра" })
            assertNoOverflowOrOverlap(view, "reapply-glass-break")

            // 3. Reapply to DAY TABLE 12 rows -> then reapply to FINISHED (must clear all schedule rows & chronometer)
            val rv3 = renderer.render(sample(PreviewMoment.MIDDLE, 12), WidgetStyle.forKind(WidgetKind.DAY), 210f, 235f, preview = true)
            rv3.reapply(context, view)
            val (w3, h3) = sizeFor(210, 235)
            view.measure(w3, h3); view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertEquals(0, view.texts().count { it == "Перемена" })
            assertEquals(0, view.children().filterIsInstance<Chronometer>().count { it.visibility == View.VISIBLE })
            assertNoOverflowOrOverlap(view, "reapply-day-table")

            val rv4 = renderer.render(sample(PreviewMoment.FINISHED),
                WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.TRANSPARENT), 210f, 106f, preview = true)
            rv4.reapply(context, view)
            view.measure(w2, h2); view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertEquals(1, view.texts().count { it == "Уроки закончились" })
            assertEquals(0, view.texts().count { it == "Алгебра" })
            assertEquals(0, view.texts().count { it.contains("08:55") || it.contains("Физика") || it.contains("Перемена") || it.contains("Ещё уроков") })
            assertEquals(0, view.children().filterIsInstance<Chronometer>().count { it.visibility == View.VISIBLE })
            assertNoOverflowOrOverlap(view, "reapply-finished")

            // 4. Reapply to GRADES 4x1 strip
            val rv5 = renderer.render(sample(PreviewMoment.LEFT_7), WidgetStyle.forKind(WidgetKind.GRADES), 210f, 42f, preview = true)
            rv5.reapply(context, view)
            val (w5, h5) = sizeFor(210, 42)
            view.measure(w5, h5); view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            assertEquals(1, view.texts().count { it.contains("4,67") })
            assertEquals(1, view.texts().count { it.contains("+ Оценка") })
            assertEquals(0, view.texts().count { it == "Уроки закончились" })
            assertNoOverflowOrOverlap(view, "reapply-grades")
        }
    }

    @Test fun extremeScalingAllFieldsAndLongNamesAdaptCleanlyWithoutLosingTimer() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val longSample = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, "Алгебра", true, 8)
            val maxEverything = WidgetStyle(
                preset = WidgetPreset.LIQUID_GLASS,
                scale = 130,
                fields = WidgetField.entries.toSet() - WidgetField.TABLE,
                order = listOf(WidgetBlock.HEADER, WidgetBlock.STATS, WidgetBlock.NEXT, WidgetBlock.CURRENT, WidgetBlock.TIMER, WidgetBlock.PROGRESS),
                typography = WidgetText.entries.associateWith { TextStyle(36, lines = 4) },
                geometry = WidgetGeometry(radius = 22, horizontal = 14, vertical = 12, gap = 8, inner = 6),
                timer = WidgetTimer(format = TimerFormat.UNTIL_SHORT)
            )

            listOf(112 to 110, 210 to 106, 210 to 235).forEach { (w, h) ->
                val view = build(renderer, longSample, maxEverything, w, h)
                val texts = view.texts()
                assertTrue("${w}x$h must preserve subject: $texts", texts.any { it.contains("Алгебра") })
                assertTrue("${w}x$h must preserve remaining time despite order/scale: $texts",
                    texts.any { it.contains("До конца: 7 мин") })
                assertNoOverflowOrOverlap(view, "crowded-${w}x$h")
            }

            // Strip sizes with long name, verbose timer format, and max scale 130
            val stripVerbose = WidgetStyle.forKind(WidgetKind.STRIP).theme(WidgetPreset.LIQUID_GLASS).copy(
                scale = 130,
                timer = WidgetTimer(format = TimerFormat.UNTIL_END)
            )
            listOf(165 to 58, 218 to 48, 275 to 60).forEach { (w, h) ->
                val view = build(renderer, longSample, stripVerbose, w, h)
                val texts = view.texts()
                assertTrue("${w}x$h strip keeps subject: $texts", texts.any { it.contains("Алгебра") })
                assertTrue("${w}x$h strip keeps countdown: $texts", texts.any { it.contains("До конца") || it.contains("7 мин") })
                assertNoOverflowOrOverlap(view, "strip-${w}x$h")
            }

            // Long 90-minute pair lesson
            val monday = LocalDate.of(2026, 12, 7)
            val pairSubject = styledSubject("Высшая математика и линейная алгебра")
            val pairData = SchoolData(
                subjects = listOf(pairSubject),
                lessons = listOf(LessonEntity(subjectId = pairSubject.id, weekday = 1, position = 1,
                    room = "401", startMinute = 480, endMinute = 570)),
                config = SchoolData().config.copy(sessionKind = SessionKind.PAIRS)
            )
            val pairTime = monday.atTime(8, 0).atZone(time.zone)
            val pairSnapshot = WidgetSnapshot(pairData, pairData.status(pairTime))
            val pairView = build(renderer, pairSnapshot, WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS), 210, 106)
            assertTrue(pairView.texts().any { it.contains("1:30:00") })
            assertTrue(pairView.texts().any { it.contains("Высшая математика") })
            assertNoOverflowOrOverlap(pairView, "long-pair")
        }
    }

    @Test fun perElementAlphaDynamicColorsAndSnapshotCountdownAreApplied() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val sample = sample(PreviewMoment.LEFT_7)
            val style = WidgetStyle.forKind(WidgetKind.WIDE).copy(
                opacity = mapOf(WidgetInk.BACKGROUND to 0, WidgetInk.SUBJECT to 40),
                dynamic = WidgetRules(enabled = true, targets = setOf(WidgetInk.TIMER),
                    rules = mapOf(app.schoolflow.domain.Phase.LESSON to listOf(ColorThreshold(7, Color.GREEN))))
            )
            val root = build(renderer, sample, style, 230, 140)
            val text = root.children().filterIsInstance<TextView>().first { it.text.toString() == "Алгебра" }
            assertEquals(102, Color.alpha(text.currentTextColor))
            val clock = root.children().filterIsInstance<TextView>().first { "07:00" in it.text.toString() }
            assertEquals(Color.GREEN, clock.currentTextColor)
            val native = build(renderer, sample, style.copy(timer = WidgetTimer(live = true)), 230, 140, preview = false)
            assertTrue(native.children().filterIsInstance<Chronometer>().any { it.visibility == View.VISIBLE && it.isCountDown })
        }
    }

    @Test fun compactLayoutsScheduleStatesAndCustomIconsStayReadable() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val typed = TextStyle(36, lines = 4)
            val compact = WidgetStyle.forKind(WidgetKind.SMALL).copy(
                geometry = WidgetGeometry(radius = 40, horizontal = 22, vertical = 22),
                typography = mapOf(WidgetText.SUBJECT to typed)
            )
            val small = build(renderer, sample(PreviewMoment.MIDDLE), compact, 55, 55)
            assertTrue(small.texts().any { it.contains("Алгебра") })
            assertNoOverflowOrOverlap(small, "tiny-55x55")

            val full = WidgetStyle.forKind(WidgetKind.DAY).copy(rows = 24)
            val clipped = build(renderer, sample(PreviewMoment.MIDDLE, 16), full, 220, 205)
            assertTrue(clipped.texts().any { it.contains("08:00") })
            val agendaRows = clipped.children().count { it.id == R.id.agenda_entry }
            assertTrue(agendaRows in 1..15 || agendaRows == 0 && clipped.texts().size < 16)
            assertNoOverflowOrOverlap(clipped, "day-clipped")

            mapOf(
                PreviewMoment.START to "08:00",
                PreviewMoment.BREAK to "Перемена",
                PreviewMoment.BEFORE to "До начала уроков",
                PreviewMoment.FINISHED to "Уроки закончились",
                PreviewMoment.FREE to "Сегодня нет уроков",
                PreviewMoment.EMPTY to "Расписание не настроено"
            ).forEach { (state, label) ->
                val view = build(renderer, sample(state), full, 230, 140)
                if (state == PreviewMoment.START) {
                    assertTrue(view.texts().any { it.contains("Алгебра") })
                    assertTrue(view.texts().any { it.contains("45:00") })
                } else {
                    assertTrue(state.label + view.texts(), view.texts().any { label in it })
                }
                assertNoOverflowOrOverlap(view, state.name)
            }

            val transparent = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.TRANSPARENT)
            val transparentView = build(renderer, sample(PreviewMoment.MIDDLE), transparent, 230, 140)
            val transparentText = transparentView.children().filterIsInstance<TextView>().first { it.text.toString() == "Алгебра" }
            assertEquals(Color.WHITE, transparentText.currentTextColor)

            val customIconStyle = WidgetStyle.forKind(WidgetKind.WIDE).copy(
                icon = WidgetIcon(mono = false),
                colors = mapOf(WidgetInk.ICON to WidgetColor(Color.MAGENTA, ColorSource.CUSTOM))
            )
            val customIconPalette = WidgetPalette(context, customIconStyle, WidgetState.LESSON)
            assertEquals(Color.MAGENTA, customIconPalette.value(WidgetInk.ICON))
            val customIconView = build(renderer, sample(PreviewMoment.MIDDLE), customIconStyle, 230, 140)
            assertTrue(customIconView.texts().any { "Алгебра" in it })
        }
    }

    @Test fun allTemplatesTimerFormatsProgressModesFontsAndSystemFontScalesRenderWithoutOverlap() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val lessonSample = sample(PreviewMoment.LEFT_7)

            // Every template across WIDE and LIQUID_GLASS preserves layout integrity
            WidgetTemplate.entries.forEach { template ->
                val styled = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS).template(template)
                val view = build(renderer, lessonSample, styled, WidgetKind.WIDE.width, WidgetKind.WIDE.height)
                assertNoOverflowOrOverlap(view, "template-${template.name}")
                if (WidgetField.TIMER in template.fields) {
                    val hasTimer = view.texts().any { it.contains("07:00") }
                    assertTrue("Template ${template.name} must show remaining time: ${view.texts()}", hasTimer)
                }
            }

            // Every TimerFormat & ProgressMode combination renders safely without clipping/overlap
            TimerFormat.entries.forEachIndexed { idx, format ->
                val mode = ProgressMode.entries[idx % ProgressMode.entries.size]
                val style = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS).copy(
                    timer = WidgetTimer(format = format, elapsed = true, showStart = true, showEnd = true, showDuration = true),
                    progress = WidgetProgress(mode = mode, percent = true, remaining = true)
                )
                val view = build(renderer, lessonSample, style, 210, 106)
                assertNoOverflowOrOverlap(view, "timer-${format.name}-progress-${mode.name}")
            }

            // Typography variants (alignments, fonts, bold/light, uppercase, end icons)
            WidgetFont.entries.forEachIndexed { idx, font ->
                val align = WidgetAlign.entries[idx % WidgetAlign.entries.size]
                val weight = WidgetWeight.entries[idx % WidgetWeight.entries.size]
                val style = WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS).copy(
                    icon = WidgetIcon(align = if (idx % 2 == 0) WidgetAlign.START else WidgetAlign.END, mono = idx % 2 == 1),
                    typography = mapOf(
                        WidgetText.SUBJECT to TextStyle(22, font = font, weight = weight, align = align, upper = idx % 2 == 1, lines = 2),
                        WidgetText.TIMER to TextStyle(24, font = font, weight = WidgetWeight.BOLD, align = align)
                    )
                )
                val view = build(renderer, lessonSample, style, 210, 115)
                assertNoOverflowOrOverlap(view, "font-${font.name}-${align.name}")
            }

            // System fontScale up to 1.45f + Dark/Light Configuration recreation
            listOf(0.85f to Configuration.UI_MODE_NIGHT_NO, 1.3f to Configuration.UI_MODE_NIGHT_YES, 1.45f to Configuration.UI_MODE_NIGHT_NO)
                .forEach { (fs, uiNight) ->
                    val cfg = Configuration(context.resources.configuration).apply {
                        fontScale = fs
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or uiNight
                    }
                    val scaledContext = context.createConfigurationContext(cfg)
                    val scaledRenderer = StyledWidgetRenderer(scaledContext)
                    val longSample = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, "Алгебра", true, 8)
                    listOf(WidgetPreset.LIQUID_GLASS, WidgetPreset.MATERIAL).forEach { preset ->
                        listOf(112 to 110, 210 to 42, 210 to 106, 210 to 235).forEach { (w, h) ->
                            val st = WidgetStyle.forKind(if (h == 42) WidgetKind.STRIP else WidgetKind.WIDE).theme(preset).copy(scale = 120)
                            val root = scaledRenderer.render(longSample, st, w.toFloat(), h.toFloat(), preview = true)
                                .apply(scaledContext, FrameLayout(scaledContext))
                            fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * scaledContext.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
                            root.measure(exact(w), exact(h))
                            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                            assertTrue("${preset.name} fs=$fs ${w}x$h keeps subject: ${root.texts()}",
                                root.texts().any { it.contains("Алгебра") })
                            assertTrue("${preset.name} fs=$fs ${w}x$h keeps timer: ${root.texts()}",
                                root.texts().any { it.contains("07:00") })
                            assertNoOverflowOrOverlap(root, "${preset.name}-fs$fs-${w}x$h")
                        }
                    }
                }
        }
    }

    @Test fun customCornerRadiusPresetsCircularIconsTextGlowAndLayoutPolishWorkAcrossWidgets() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val socialSample = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, "Обществознание", false, 12)

            // 1. All 7 corner radius presets across AMOLED and Liquid Glass without content overflow
            CornerPreset.selectable.forEach { preset ->
                listOf(WidgetPreset.AMOLED, WidgetPreset.LIQUID_GLASS).forEach { theme ->
                    val style = WidgetStyle.forKind(WidgetKind.WIDE).theme(theme)
                        .copy(geometry = WidgetGeometry(radius = preset.radius, innerRadius = (preset.radius / 2).coerceAtMost(24)))
                    val view = build(renderer, socialSample, style, 210, 106)
                    val surfaceBmp = view.findViewById<ImageView>(R.id.styled_widget_surface).image()
                    if (preset.radius == 0) {
                        assertTrue("0 dp corner should be opaque", Color.alpha(surfaceBmp.getPixel(0, 0)) > 0)
                    } else {
                        assertEquals("${preset.label} outer corner pixel must be transparent", 0, Color.alpha(surfaceBmp.getPixel(0, 0)))
                    }
                    assertNoOverflowOrOverlap(view, "${theme.name}-r${preset.radius}")
                }
            }

            // 2. Circular subject icons in SMALL, STRIP, WIDE, DUO, and DAY widgets
            listOf(
                Triple(WidgetKind.SMALL, 112, 110),
                Triple(WidgetKind.STRIP, 210, 42),
                Triple(WidgetKind.WIDE, 210, 106),
                Triple(WidgetKind.DAY, 218, 236)
            ).forEach { (kind, w, h) ->
                val style = WidgetStyle.forKind(kind)
                val view = build(renderer, socialSample, style, w, h)
                val icons = view.children().filterIsInstance<ImageView>()
                    .filter { it.id == R.id.styled_icon_start || it.id == R.id.styled_icon_end }
                    .toList()
                assertTrue("${kind.name} must show circular icon", icons.isNotEmpty())
                icons.forEach { iv ->
                    val bmp = iv.image()
                    assertEquals("${kind.name} icon must be square 1:1", bmp.width, bmp.height)
                    assertEquals("${kind.name} circle corner must be transparent", 0, Color.alpha(bmp.getPixel(0, 0)))
                    assertEquals("${kind.name} circle corner must be transparent", 0, Color.alpha(bmp.getPixel(bmp.width - 1, 0)))
                    assertTrue("${kind.name} circle interior must contain translucent fill or symbol",
                        Color.alpha(bmp.getPixel(bmp.width / 2, bmp.height / 2)) > 0 ||
                            Color.alpha(bmp.getPixel(bmp.width / 2, bmp.height / 4)) > 0)
                }
                assertNoOverflowOrOverlap(view, "circle-${kind.name}")
            }

            // Icon scales with widget size and user scale
            val smallIcon = build(renderer, socialSample, WidgetStyle.forKind(WidgetKind.SMALL), 112, 110)
                .children().filterIsInstance<ImageView>().first { it.id == R.id.styled_icon_start }.image()
            val largeScaledIcon = build(renderer, socialSample, WidgetStyle.forKind(WidgetKind.DAY).copy(scale = 130, icon = WidgetIcon(size = 24)), 275, 240)
                .children().filterIsInstance<ImageView>().first { it.id == R.id.styled_icon_start }.image()
            assertTrue(largeScaledIcon.width > smallIcon.width)

            // 3. Small widget displays "Обществознание" completely without ellipsis truncation
            val smallSocial = build(renderer, socialSample, WidgetStyle.forKind(WidgetKind.SMALL), 112, 110)
            val socialTv = smallSocial.children().filterIsInstance<TextView>().first { it.text.toString().contains("Обществознание") }
            assertNotNull(socialTv.layout)
            val lastLine = (socialTv.layout.lineCount - 1).coerceAtLeast(0)
            assertEquals("Обществознание must not be ellipsized in 2x2 small widget", 0, socialTv.layout.getEllipsisCount(lastLine))
            assertNoOverflowOrOverlap(smallSocial, "small-social")

            // 4. Medium widget next lesson is not glued to the bottom edge, and progress bar spans content width
            val mediumWide = build(renderer, socialSample, WidgetStyle.forKind(WidgetKind.WIDE), 210, 106)
            val next = mediumWide.children().filterIsInstance<TextView>().firstOrNull { it.text.toString().contains("Физика") }
            assertNotNull("4x2 must display the next lesson: ${mediumWide.texts()}", next)
            val nextTv = next!!
            assertTrue("Next lesson should keep clearance from bottom edge", mediumWide.height - (mediumWide.topOf(nextTv) + nextTv.height) >= 6)
            val meter = mediumWide.children().filterIsInstance<ImageView>().first { it.id == R.id.styled_image }
            assertTrue("Progress bar should use available horizontal width", meter.width > mediumWide.width * 0.78f)
            assertNoOverflowOrOverlap(mediumWide, "medium-polish")

            // 5. Large schedule widget with 10+ lessons renders cleanly with circular row icons
            val longDayView = build(renderer, socialSample, WidgetStyle.forKind(WidgetKind.DAY), 218, 250)
            val agendaEntries = longDayView.children().filter { it.id == R.id.agenda_entry }.toList()
            assertTrue("Should show multiple agenda rows", agendaEntries.size >= 4)
            assertTrue("Should show overflow indicator for 12 lessons", longDayView.texts().any { it.contains("Ещё") })
            assertNoOverflowOrOverlap(longDayView, "agenda-12-lessons")

            // 6. Custom glow mode, pill progress bar, and redesigned Day Agenda panel
            val customGlow = WidgetGlow()
                .preset(GlowPreset.SOFT)
                .preset(GlowPreset.CUSTOM)
                .withCustomColor(0xFFFF375F.toInt())
                .withCustomMetrics(newIntensity = 90, newRadius = 7, newOpacity = 85)
                .applyToAll()
            assertEquals(GlowPreset.CUSTOM, GlowPreset.match(customGlow))
            val customDayView = build(
                renderer, socialSample,
                WidgetStyle.forKind(WidgetKind.DAY).copy(glow = customGlow),
                235, 275, preview = false
            )
            assertTrue("Redesigned agenda should show 'Сейчас · Урок 1'", customDayView.texts().joinToString(" ").let { "Сейчас" in it && "Урок 1" in it })
            val customEntries = customDayView.children().filter { it.id == R.id.agenda_entry }.toList()
            assertTrue("Agenda rows must align icon left, subject center, and time right", customEntries.isNotEmpty())
            val firstEntry = customEntries.first()
            val entryIcon = firstEntry.findViewById<ImageView>(R.id.agenda_icon)
            val entrySubj = firstEntry.findViewById<View>(R.id.agenda_subject)
            val entryTime = firstEntry.findViewById<View>(R.id.agenda_time)
            assertEquals(View.VISIBLE, entryIcon.visibility)
            assertEquals("Agenda row icon must be 1:1 square circle", entryIcon.image().width, entryIcon.image().height)
            assertTrue("Icon must sit to the left of subject", entryIcon.right <= entrySubj.left + 2)
            assertTrue("Time must sit to the right of subject", entrySubj.right <= entryTime.left + 2)
            val activeBg = firstEntry.findViewById<ImageView>(R.id.agenda_entry_bg)
            assertEquals(View.GONE, activeBg.visibility)
            assertEquals(null, activeBg.drawable)

            // Pill-shaped progress bar verification across linear styles
            val pillBar = mediumWide.findViewById<ViewGroup>(R.id.adaptive_meter)
                .children().filterIsInstance<ImageView>().first { it.id == R.id.styled_image }.image()
            assertEquals("Pill progress top-left corner must be transparent", 0, Color.alpha(pillBar.getPixel(0, 0)))
            assertTrue("Pill progress left arc center must be opaque", Color.alpha(pillBar.getPixel(pillBar.height / 2, pillBar.height / 2)) > 0)

            // WidgetLayoutMode.AGENDA on medium 4x2 renders compact agenda list
            val mediumAgenda = build(
                renderer, socialSample,
                WidgetStyle.forKind(WidgetKind.WIDE).template(WidgetTemplate.TABLE)
                    .copy(adaptation = WidgetAdaptation(layout = WidgetLayoutMode.AGENDA)),
                225, 130
            )
            assertTrue("Medium widget in AGENDA mode should render agenda rows", mediumAgenda.children().any { it.id == R.id.agenda_entry })
            assertNoOverflowOrOverlap(mediumAgenda, "medium-agenda")

            // All glow presets and color sources keep static masks and one independent native clock.
            GlowPreset.entries.filter { it != GlowPreset.OFF }.forEach { preset ->
                GlowColorSource.entries.forEach { source ->
                    val glowStyle = WidgetStyle.forKind(WidgetKind.WIDE).copy(
                        glow = WidgetGlow(color = 0xFF30D158.toInt(), colorSource = source).preset(preset).withColorSource(source).applyToAll()
                    )
                    val glowView = build(renderer, socialSample, glowStyle, 218, 115, preview = false)
                    val haloImages = glowView.children().filterIsInstance<ImageView>().filter { it.id == R.id.styled_halo_image && it.drawable != null }.toList()
                    assertTrue("${preset.name}/${source.name} must render blurred halo bitmaps for static text", haloImages.isNotEmpty())
                    val liveChronometers = glowView.children().filterIsInstance<Chronometer>().toList()
                    assertEquals("${preset.name}/${source.name} uses one native clock", 1, liveChronometers.size)
                    assertTrue(liveChronometers.single().isCountDown)
                    assertNoOverflowOrOverlap(glowView, "glow-${preset.name}-${source.name}")
                }
            }
        }
    }

    @Test fun legacyWidgetRendererReapplyClearsDayPhaseAndUsesGreenLessonClock() {
        instrumentation.runOnMainSync {
            val legacyRenderer = WidgetRenderer(context)
            val host = FrameLayout(context)
            val wSpec = View.MeasureSpec.makeMeasureSpec((210 * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec((235 * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)

            // Phase AFTER -> secondary + next visible
            val afterView = legacyRenderer.createViews(WidgetKind.DAY, sample(PreviewMoment.FINISHED), 210f, 235f)
                .apply(context, host)
            host.addView(afterView)
            afterView.measure(wSpec, hSpec); afterView.layout(0, 0, afterView.measuredWidth, afterView.measuredHeight)
            assertEquals(View.VISIBLE, afterView.findViewById<View>(R.id.widget_secondary).visibility)
            assertEquals(View.VISIBLE, afterView.findViewById<View>(R.id.widget_next).visibility)

            // Reapply with Phase LESSON -> secondary & next MUST vanish, clock MUST be green & visible
            legacyRenderer.createViews(WidgetKind.DAY, sample(PreviewMoment.LEFT_7), 210f, 235f)
                .reapply(context, afterView)
            afterView.measure(wSpec, hSpec); afterView.layout(0, 0, afterView.measuredWidth, afterView.measuredHeight)
            assertEquals(View.GONE, afterView.findViewById<View>(R.id.widget_secondary).visibility)
            assertEquals(View.GONE, afterView.findViewById<View>(R.id.widget_next).visibility)
            val clock = afterView.findViewById<Chronometer>(R.id.widget_clock)
            assertEquals(View.VISIBLE, clock.visibility)
            assertEquals(context.getColor(R.color.schoolflow_green), clock.currentTextColor)
        }
    }

    @Test fun rendersVisualChecklistAtAllSizesAndGlowStates() {
        val dump = InstrumentationRegistry.getArguments().getString("dumpVisuals") == "true"
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val social3 = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, "Обществознание", false, 3)
            val social12 = previewSnapshot(SchoolData(), time, PreviewMoment.LEFT_7, "Обществознание", false, 12)
            val glowNeon = WidgetGlow(color = 0xFF30D158.toInt(), colorSource = GlowColorSource.TEXT)
                .preset(GlowPreset.NEON).applyToAll()
            val glowTimerOnly = WidgetGlow(color = 0xFF30D158.toInt(), colorSource = GlowColorSource.TEXT)
                .preset(GlowPreset.INTENSE).copy(targets = setOf(GlowTarget.LESSON_TIMER, GlowTarget.CURRENT_SUBJECT))

            val glowCustom = WidgetGlow().preset(GlowPreset.CUSTOM).withCustomColor(0xFF0A84FF.toInt())
                .withCustomMetrics(newIntensity = 88, newRadius = 7, newOpacity = 82).applyToAll()

            val cases = listOf(
                "small_2x2_social_amoled_glow" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.SMALL).copy(glow = glowTimerOnly), 112, 110),
                "small_2x2_social_glass_r24" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.SMALL).theme(WidgetPreset.LIQUID_GLASS).copy(geometry = WidgetGeometry(radius = 24), glow = glowTimerOnly), 112, 110),
                "strip_4x1_social_glass" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.STRIP).theme(WidgetPreset.LIQUID_GLASS).copy(glow = glowTimerOnly), 210, 42),
                "wide_4x2_social_amoled_glow" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.WIDE).copy(glow = glowNeon), 210, 106),
                "wide_4x2_glass_r48_custom_glow" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.WIDE).theme(WidgetPreset.LIQUID_GLASS).copy(geometry = WidgetGeometry(radius = 48), glow = glowCustom), 210, 106),
                "day_4x4_3rows_amoled_glow" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.DAY).copy(glow = glowCustom), 230, 270),
                "day_4x4_12rows_glass_r24" to build(renderer, social12,
                    WidgetStyle.forKind(WidgetKind.DAY).theme(WidgetPreset.LIQUID_GLASS).copy(geometry = WidgetGeometry(radius = 24), glow = glowTimerOnly), 230, 270),
                "wide_4x2_agenda_custom_magenta" to build(renderer, social3,
                    WidgetStyle.forKind(WidgetKind.WIDE).copy(
                        adaptation = WidgetAdaptation(layout = WidgetLayoutMode.AGENDA),
                        glow = WidgetGlow().preset(GlowPreset.CUSTOM).withCustomColor(0xFFFF2D95.toInt())
                            .withCustomMetrics(newIntensity = 90, newRadius = 8, newOpacity = 90).applyToAll()
                    ), 250, 118)
            )

            cases.forEach { (name, view) ->
                if (dump) {
                    val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    val c = Canvas(bmp)
                    c.drawColor(0xFF1F2330.toInt())
                    view.draw(c)
                    File(context.cacheDir, "v155_$name.png").outputStream().use {
                        check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    bmp.recycle()
                }
                assertNoOverflowOrOverlap(view, name)
                view.children().filterIsInstance<TextView>().forEach { tv ->
                    val txt = tv.text.toString()
                    val last = (tv.layout?.lineCount ?: 1) - 1
                    val ellipsized = if (tv.layout != null && last >= 0) tv.layout.getEllipsisCount(last) else 0
                    if (txt.contains("Обществознание") || txt == "Понедельник" ||
                        (name.startsWith("day_4x4") && (txt.contains("08:") || txt.contains("09:") || txt in setOf("1.", "2.", "3.", "4.", "5.")))) {
                        assertEquals("$name text '$txt' (w=${tv.width}, textPx=${tv.textSize}) must not be ellipsized", 0, ellipsized)
                    }
                }
            }
        }
    }

    @Test fun parcelledTextAndClockUseTheSelectedFamilyAndWeight() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val typography = WidgetTypography(context.resources)
            val snapshot = sample(PreviewMoment.LEFT_7)
            for (font in WidgetFont.entries) for (weight in WidgetWeight.entries) {
                val style = WidgetStyle.forKind(WidgetKind.WIDE).copy(typography = WidgetText.entries.associateWith {
                    TextStyle(it.sp, font = WidgetFont.SERIF, weight = weight)
                }).withFont(font)
                val remote = renderer.render(snapshot, style, 264f, 142f)
                val widget = mountParcel(remote, 264, 142)
                val labels = widget.children().filterIsInstance<TextView>().filter { it.text.isNotBlank() }.toList()
                assertTrue("$font / $weight: ${widget.texts()}", labels.any { it.text.toString().contains("Алгебра") })
                assertEquals("$font / $weight", 1, labels.count { it is Chronometer })
                val expected = typography.typeface(TextStyle(12, font = font, weight = weight))
                labels.forEach { label ->
                    assertEquals("$font/$weight ${label.text}", expected.weight, label.typeface.weight)
                    val test = "Среда · Алгебра · 20.12: 08:45"
                    val probe = android.text.TextPaint(label.paint).apply { typeface = expected }
                    assertEquals("$font/$weight ${label.text}", probe.measureText(test), label.paint.measureText(test), .1f)
                }
            }
        }
    }

    @Test fun geometryIsBitExactAcrossAllGlowEditsInRemoteViews() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val style = WidgetStyle.forKind(WidgetKind.DAY).withFont(WidgetFont.SERIF).copy(
                timer = WidgetTimer(live = false), fields = WidgetStyle.forKind(WidgetKind.DAY).fields + WidgetField.NEXT
            )
            val full = WidgetGlow().preset(GlowPreset.INTENSE).applyToAll().withCustomColor(Color.MAGENTA)
            val sequence = listOf(WidgetGlow(), full.copy(intensity = 18), full.copy(intensity = 60), full,
                full.copy(radius = 12), full.withCustomColor(Color.CYAN), full.copy(opacity = 72), WidgetGlow())
            for (moment in listOf(PreviewMoment.LEFT_7, PreviewMoment.FREE)) {
                val snapshot = sample(moment)
                var expected: List<List<Any>>? = null
                sequence.forEachIndexed { index, glow ->
                    val view = mountParcel(renderer.render(snapshot, style.copy(glow = glow), 234f, 246f), 234, 246)
                    val metrics = view.children().filterIsInstance<TextView>().filter { it.text.isNotBlank() }.map { label ->
                        val bounds = Rect(0, 0, label.width, label.height)
                        (view as ViewGroup).offsetDescendantRectToMyCoords(label, bounds)
                        listOf(label.text.toString(), bounds, label.baseline, label.textSize, label.lineCount, label.paddingTop)
                    }.toList()
                    if (index == 0) expected = metrics
                    assertEquals("$moment / $index", expected, metrics)
                    assertNoOverflowOrOverlap(view, "$moment / $index")
                    val masks = view.children().filterIsInstance<ImageView>()
                        .filter { it.id == R.id.styled_halo_image && it.drawable != null }.toList()
                    assertEquals(index in 1..6, masks.isNotEmpty())
                    for (mask in masks) {
                        val native = (mask.parent as ViewGroup).findViewById<TextView>(R.id.styled_text)
                        val bleed = -context.resources.getDimension(R.dimen.widget_halo_origin)
                        assertEquals(native.left - bleed, mask.x, .1f)
                        assertEquals(native.top - bleed, mask.y, .1f)
                        val pixels = mask.image()
                        assertTrue(pixels.width >= native.width)
                        assertTrue((0 until pixels.height).any { y ->
                            (0 until pixels.width).any { x -> Color.alpha(pixels.getPixel(x, y)) > 0 }
                        })
                    }
                }
            }
        }
    }

    @Test fun tallStackAndWideDayProgressUseBothSidesAndFreeDayShowsNextDate() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val rich = WidgetStyle.forKind(WidgetKind.WIDE).template(WidgetTemplate.DAY_PROGRESS)
            val fields = rich.fields + setOf(WidgetField.DATE, WidgetField.NEXT, WidgetField.ROOM)
            val options = listOf(WidgetLayoutMode.STACK to (235 to 245), WidgetLayoutMode.AUTO to (280 to 205))
            for ((mode, box) in options) {
                val (width, height) = box
                val style = rich.copy(fields = fields, adaptation = WidgetAdaptation(layout = mode))
                val view = build(renderer, sample(PreviewMoment.MIDDLE), style, width, height)
                val texts = view.children().filterIsInstance<TextView>().filter { it.text.isNotBlank() }.toList()
                for ((left, right) in listOf("Завершено" to "Всего", "Осталось" to "Конец")) {
                    val l = texts.firstOrNull { it.text.startsWith(left) }
                    val r = texts.firstOrNull { it.text.startsWith(right) }
                    assertNotNull("$mode $left ${view.texts()}", l)
                    assertNotNull("$mode $right ${view.texts()}", r)
                    val leftBox = Rect(0, 0, l!!.width, l.height)
                    val rightBox = Rect(0, 0, r!!.width, r.height)
                    (view as ViewGroup).offsetDescendantRectToMyCoords(l, leftBox)
                    view.offsetDescendantRectToMyCoords(r, rightBox)
                    assertTrue("$mode: $leftBox / $rightBox", leftBox.right <= rightBox.left)
                    assertTrue("$mode: $leftBox / $rightBox", kotlin.math.abs(leftBox.top - rightBox.top) < r.height)
                }
                assertNoOverflowOrOverlap(view, "day progress $mode")
            }
            val free = build(renderer, sample(PreviewMoment.FREE), rich.copy(fields = fields), 238, 230)
            assertTrue(free.texts().toString(), free.texts().any { "Сегодня нет уроков" in it })
            assertTrue(free.texts().toString(), free.texts().any { "Алгебра" in it && it.any(Char::isDigit) })
            assertTrue(free.texts().toString(), free.texts().any { "08:00" in it })
            assertTrue(free.children().none { it is Chronometer })
            assertNoOverflowOrOverlap(free, "free with date")
        }
    }

    @Test fun iconProgressAndContourGlowPaintsWithoutChangingWidgetGeometry() {
        instrumentation.runOnMainSync {
            val renderer = StyledWidgetRenderer(context)
            val snapshot = sample(PreviewMoment.LEFT_7)
            val found = mutableSetOf<String>()
            for (kind in WidgetKind.entries) {
                val base = WidgetStyle.forKind(kind).let {
                    it.copy(geometry = it.geometry.copy(border = 2))
                }
                val glow = base.glow.preset(GlowPreset.SOFT).withCustomColor(Color.MAGENTA)
                    .copy(targets = setOf(GlowTarget.ICONS, GlowTarget.PROGRESS, GlowTarget.CONTOURS))
                val plain = build(renderer, snapshot, base, kind.width, kind.height)
                val glowing = build(renderer, snapshot, base.copy(glow = glow), kind.width, kind.height)
                fun pictures(view: View) = view.children().filterIsInstance<ImageView>()
                    .filter { it.drawable is BitmapDrawable }.toList()
                val plainImages = pictures(plain)
                val glowingImages = pictures(glowing)
                assertEquals(kind.name, plainImages.map { it.id }, glowingImages.map { it.id })
                for ((before, after) in plainImages.zip(glowingImages)) {
                    assertEquals("Widget ${kind.name} image ${before.id}", listOf(before.width, before.height, before.left, before.top),
                        listOf(after.width, after.height, after.left, after.top))
                    if (!before.image().sameAs(after.image())) {
                        when (before.id) {
                            R.id.styled_widget_surface -> found += "${kind.name}-contour"
                            R.id.styled_icon_start, R.id.styled_icon_end, R.id.agenda_icon -> found += "icon"
                            R.id.styled_image -> found += "progress"
                        }
                    }
                }
                assertNoOverflowOrOverlap(glowing, kind.name)
            }
            WidgetKind.entries.forEach { assertTrue(found.toString(), "${it.name}-contour" in found) }
            assertTrue(found.toString(), "icon" in found && "progress" in found)
        }
    }

    private fun mountParcel(remote: RemoteViews, width: Int, height: Int): View {
        val parcel = Parcel.obtain()
        val serialized = try {
            remote.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            RemoteViews.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
        val root = serialized.apply(context, FrameLayout(context))
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
        root.measure(exact(width), exact(height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root
    }

    private fun sample(moment: PreviewMoment, rows: Int = 6) = previewSnapshot(SchoolData(), time, moment, "Алгебра", false, rows)

    private fun build(renderer: StyledWidgetRenderer, sample: WidgetSnapshot, style: WidgetStyle,
                      width: Int, height: Int, preview: Boolean = true): View {
        val root = renderer.render(sample, style, width.toFloat(), height.toFloat(), preview = preview)
            .apply(context, FrameLayout(context))
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
        root.measure(exact(width), exact(height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root
    }

    private fun assertNoOverflowOrOverlap(root: View, tag: String) {
        val rootRect = Rect(0, 0, root.measuredWidth, root.measuredHeight)
        val boxes = mutableListOf<Pair<String, Rect>>()
        fun collect(view: View, dx: Int, dy: Int) {
            if (view.visibility != View.VISIBLE) return
            val x = dx + view.left
            val y = dy + view.top
            if (view is TextView && view.text.isNotBlank() && view.measuredWidth > 0 && view.measuredHeight > 0) {
                val rect = Rect(x, y, x + view.measuredWidth, y + view.measuredHeight)
                assertTrue("$tag overflow vertical: ${view.text} $rect not inside $rootRect",
                    rect.top >= -2 && rect.bottom <= rootRect.bottom + 2)
                assertTrue("$tag overflow horizontal: ${view.text} $rect not inside $rootRect",
                    rect.left >= -2 && rect.right <= rootRect.right + 2)
                boxes.forEach { (prevText, prevRect) ->
                    val inter = Rect(rect)
                    if (inter.intersect(prevRect)) {
                        fail("$tag overlap between '$prevText' $prevRect and '${view.text}' $rect")
                    }
                }
                boxes += view.text.toString() to rect
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) collect(view.getChildAt(i), x, y)
            }
        }
        collect(root, 0, 0)
    }

    private fun View.children(): Sequence<View> = sequence {
        if (visibility != View.VISIBLE) return@sequence
        yield(this@children)
        if (this@children is ViewGroup) for (index in 0 until childCount) yieldAll(getChildAt(index).children())
    }

    private fun View.texts() = children().filterIsInstance<TextView>().map { it.text.toString() }.filter { it.isNotBlank() }.toList()
    private fun ImageView.image() = (drawable as BitmapDrawable).bitmap
}
