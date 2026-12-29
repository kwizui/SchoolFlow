package app.schoolflow.widget

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.AlignmentSpan
import android.util.DisplayMetrics
import android.util.LruCache
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.eventDurationSeconds
import app.schoolflow.domain.studyTimeTone
import app.schoolflow.domain.studyTone
import app.schoolflow.domain.DayStatus
import app.schoolflow.domain.Phase
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.secondsLeft
import app.schoolflow.text
import app.schoolflow.ui.dateShort
import app.schoolflow.ui.ru
import app.schoolflow.ui.score
import app.schoolflow.ui.subjectArtwork
import app.schoolflow.ui.subjectColor
import java.time.Duration
import java.time.format.TextStyle as DayNameStyle
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

private const val TIMER_LABEL_SCALE = .72f
private const val TIMER_LABEL_GAP = 3

internal fun DayStatus.widgetState() = phase.widgetState(configured)

private fun phaseTimerCaption(phase: Phase, kind: SessionKind): String = kind.text(when (phase) {
    Phase.LESSON -> R.string.widget_caption_lesson
    Phase.BREAK -> R.string.widget_caption_break
    Phase.BEFORE -> R.string.widget_caption_before
    Phase.WAITING -> R.string.widget_caption_waiting
    else -> R.string.widget_caption_next
})

private fun phaseTimerShortCaption(phase: Phase, kind: SessionKind): String = kind.text(when (phase) {
    Phase.LESSON -> R.string.widget_caption_lesson_short
    Phase.BREAK -> R.string.widget_caption_break_short
    Phase.BEFORE -> R.string.widget_caption_before_short
    Phase.WAITING -> R.string.widget_caption_waiting_short
    else -> R.string.widget_caption_next_short
})

internal data class WidgetTaps(
    val root: PendingIntent? = null, val subject: PendingIntent? = null, val edit: PendingIntent? = null,
    val day: PendingIntent? = null, val setup: PendingIntent? = null,
    val nextDay: PendingIntent? = null, val grades: PendingIntent? = null, val tasks: PendingIntent? = null
)

private data class InlinePart(
    val text: String,
    val role: WidgetText,
    val ink: WidgetInk,
    val glowTarget: GlowTarget
)

private data class Line(
    val text: String, val role: WidgetText, val ink: WidgetInk, val subject: SubjectEntity? = null,
    val event: PendingIntent? = null, val clockBase: Long? = null, val nativeDigits: Boolean = false,
    val timerLabel: String? = null, val timerLabelGlow: GlowTarget? = null, val compactText: String? = null, val priority: Int = 70,
    val adaptiveWrap: Boolean = false, val element: WidgetElement? = null, val agenda: AgendaCells? = null,
    val glowTarget: GlowTarget? = null, val inlineSecond: InlinePart? = null,
    val trailing: Line? = null, val split: CellSplit = CellSplit.EVEN,
    val customFragments: List<WidgetStyledFragment>? = null,
    val customItem: WidgetCustomItem? = null
)

private enum class CellSplit(val leftShare: Float, val layout: Int) {
    EVEN(.5f, R.layout.widget_style_split_row),
    LEFT(.6f, R.layout.widget_style_split_row_left),
    RIGHT(.4f, R.layout.widget_style_split_row_right)
}

private data class AgendaCells(val number: String?, val time: String, val subject: String?, val room: String?)

private data class BlockCandidate(
    val block: WidgetBlock,
    val lines: List<Line>,
    val hasProgress: Boolean,
    val progressPriority: Int,
    val panelRole: WidgetInk
)

private data class SurfaceKey(
    val width: Int, val height: Int, val radius: Int, val fill: Int,
    val border: Int = 0, val stroke: Int = 0, val shadow: Int = 0, val shade: Int = 0,
    val densityPct: Int = 200, val glass: Boolean = false, val glow: ShapeGlow? = null,
    val gradient: WidgetGradient? = null, val bgAlpha: Int = 255
)

private data class BadgeKey(
    val id: String, val size: Int, val color: Int, val background: Int,
    val scalePct: Int, val radius: Int, val glow: ShapeGlow?, val mono: Boolean = false
)
private data class ShapeGlow(val color: Int, val radius: Float)

private data class HaloKey(
    val text: String, val font: WidgetFont, val weight: WidgetWeight, val textPx100: Int,
    val widthPx: Int, val lines: Int, val alignment: WidgetAlign, val tint: Int, val textColor: Int,
    val blurPx100: Int, val intensity: Int, val opacity: Int, val padPx: Int
)

class StyledWidgetRenderer(private val context: Context) {
    private val surfaces = object : LruCache<SurfaceKey, Bitmap>(3 * 1024 * 1024) {
        override fun sizeOf(key: SurfaceKey, value: Bitmap) = value.allocationByteCount
    }
    private data class ClockHaloKey(val widthDp: Int, val heightPx: Int, val color: Int, val radius100: Int, val density100: Int)
    private data class ProgressKey(
        val w: Int, val h: Int, val pct: Int, val mode: ProgressMode,
        val fg: Int, val bg: Int, val radius: Int, val segments: Int, val spacing: Int,
        val reverse: Boolean, val glow: ShapeGlow?, val res100: Int
    )

    private val quietQuartz = QuietQuartzWidgetRenderer(context)
    private val halos = object : LruCache<HaloKey, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: HaloKey, value: Bitmap) = value.allocationByteCount
    }
    private val clockHalos = object : LruCache<ClockHaloKey, Bitmap>(512 * 1024) {
        override fun sizeOf(key: ClockHaloKey, value: Bitmap) = value.allocationByteCount
    }
    private val progressBitmaps = object : LruCache<ProgressKey, Bitmap>(512 * 1024) {
        override fun sizeOf(key: ProgressKey, value: Bitmap) = value.allocationByteCount
    }
    private val badges = object : LruCache<BadgeKey, Bitmap>(1024 * 1024) {
        override fun sizeOf(key: BadgeKey, value: Bitmap) = value.allocationByteCount
    }
    private val typography = WidgetTypography(context.resources)
    private val haloBleed get() = -context.resources.getDimension(R.dimen.widget_halo_origin)
    private val paintDensity get() = context.resources.displayMetrics.density
    private val fontScale get() = context.resources.configuration.fontScale.coerceAtLeast(.85f)

    fun clearCaches() {
        quietQuartz.clearCaches()
        synchronized(surfaces) { surfaces.evictAll() }
        synchronized(halos) { halos.evictAll() }
        synchronized(clockHalos) { clockHalos.evictAll() }
        synchronized(progressBitmaps) { progressBitmaps.evictAll() }
        synchronized(badges) { badges.evictAll() }
    }

    fun trimCaches(aggressive: Boolean) {
        quietQuartz.trimCaches(aggressive)
        if (aggressive) {
            clearCaches()
        } else {
            synchronized(surfaces) { surfaces.trimToSize(surfaces.maxSize() / 2) }
            synchronized(halos) { halos.trimToSize(halos.maxSize() / 2) }
            synchronized(clockHalos) { clockHalos.trimToSize(clockHalos.maxSize() / 2) }
            synchronized(progressBitmaps) { progressBitmaps.trimToSize(progressBitmaps.maxSize() / 2) }
            synchronized(badges) { badges.trimToSize(badges.maxSize() / 2) }
        }
    }

    internal fun render(
        snapshot: WidgetSnapshot, style: WidgetStyle, width: Float, height: Float, taps: WidgetTaps = WidgetTaps(),
        preview: Boolean = false, allowLive: Boolean = true
    ): RemoteViews {
        quietQuartz.render(snapshot, style, width, height, taps, preview, allowLive)?.let { return it }
        val outerX = style.geometry.outerMargin(width, style.geometry.marginHorizontal)
        val outerY = style.geometry.outerMargin(height, style.geometry.marginVertical)
        val surfaceWidth = width - outerX * 2
        val surfaceHeight = height - outerY * 2
        val state = snapshot.day
        val season = state.widgetState()
        val stateStyle = style.states[season]
        val fields = style.fields - stateStyle?.hidden.orEmpty()
        val geometry = style.geometry
        val isGlass = style.preset == WidgetPreset.LIQUID_GLASS
        val tiny = surfaceWidth < 75f || surfaceHeight < 36f || (surfaceHeight < 46f && surfaceWidth < 130f)
        val small = surfaceWidth < 130f || surfaceHeight < 68f
        val dimensions = WidgetDimensions(surfaceWidth, surfaceHeight, fontScale, style)
        val agendaPreferred = style.adaptation.layout == WidgetLayoutMode.AGENDA
        val focus = snapshot.focus
        val accentSubject = snapshot.subject(focus)?.let { subjectColor(it.color).toArgb() }
        val remaining = secondsLeft(state.now, state.countdownEnd)
        val fraction = state.current?.let { elapsedFraction(state.now, it) } ?: 0f
        val dynamicColor = style.dynamic.color(state.phase, remaining).takeIf { state.countdownEnd != null }
        val palette = WidgetPalette(context, style, season, accentSubject, dynamicColor,
            state.phase.studyTone(), studyTimeTone(state.phase, remaining, state.eventDurationSeconds()))
        val title = stateStyle?.title?.takeIf(String::isNotBlank) ?: status(snapshot, season, WidgetField.NUMBER in fields)
        val marginX = dimensions.paddingX
        val marginY = dimensions.paddingY
        val contentWidth = dimensions.contentWidth
        val verticalBudget = dimensions.contentHeight
        val maxRoleCap = dimensions.textCap
        val availableSp = style.availableTextSp(surfaceWidth, surfaceHeight, fontScale)
        val now = state.now
        val timingRow = focus ?: state.nextStudyDay?.first
        val eventEnd = state.countdownEnd
        val elapsed = state.current?.let { Duration.between(it.startAt(now), now).seconds.coerceAtLeast(0) } ?: 0L
        val timing = WidgetTiming(
            remaining, elapsed, timingRow?.let { minuteText(it.start) }.orEmpty(),
            state.current?.let { minuteText(it.end) } ?: eventEnd?.let { minuteText(it.hour * 60 + it.minute) }.orEmpty(),
            (state.current?.duration ?: state.activeBreak?.duration ?: 0) * 60L,
            (fraction * 100).roundToInt(), snapshot.name(timingRow).orEmpty(), snapshot.room(timingRow).orEmpty()
        )
        val densityPct = (paintDensity.coerceIn(1.5f, 3f) * 100).roundToInt()
        val varValues = WidgetVariableResolver.buildValues(snapshot)
        fun resolveTemplate(raw: String): String = WidgetVariableResolver.resolve(raw, varValues)
        fun resolvedRichFragments(role: WidgetText): List<WidgetStyledFragment>? {
            val raw = style.richTexts[role]?.takeIf { it.isNotEmpty() } ?: return null
            val resolved = raw.map { f -> f.copy(text = resolveTemplate(f.text)) }.filter { it.text.isNotEmpty() }
            return resolved.takeIf { it.isNotEmpty() }
        }

        fun text(
            value: String, role: WidgetText, ink: WidgetInk = WidgetInk.PRIMARY, subject: SubjectEntity? = null,
            event: PendingIntent? = null, clock: Long? = null, nativeDigits: Boolean = false,
            timerLabel: String? = null, timerLabelGlow: GlowTarget? = null, compactText: String? = null, priority: Int = 70, adaptiveWrap: Boolean = false,
            element: WidgetElement? = null, glowTarget: GlowTarget? = null, inlineSecond: InlinePart? = null
        ): Line {
            val rich = resolvedRichFragments(role)
            val resolvedText = if (rich != null) rich.joinToString("") { it.text } else resolveTemplate(value)
            return Line(
                text = resolvedText, role = role, ink = ink, subject = subject.takeIf { WidgetField.ICON in fields && !tiny },
                event = event, clockBase = if (rich != null) null else clock, nativeDigits = if (rich != null) false else nativeDigits,
                timerLabel = if (rich != null) null else timerLabel,
                timerLabelGlow = timerLabelGlow, compactText = compactText,
                priority = priority, adaptiveWrap = adaptiveWrap,
                element = element, glowTarget = glowTarget, inlineSecond = if (rich != null) null else inlineSecond,
                customFragments = rich
            )
        }

        fun details(row: TimedLesson, basePriority: Int, following: Boolean = false): List<Line> {
            val result = mutableListOf<Line>()
            val start = minuteText(row.start).takeIf { WidgetField.START in fields }
            val end = minuteText(row.end).takeIf { WidgetField.END in fields }
            val duration = copyText(R.string.widget_minutes_value, row.duration).takeIf { WidgetField.DURATION in fields }
            val time = if (start != null && end != null) "$start–$end" else start ?: end
            val room = snapshot.room(row)?.takeIf { WidgetField.ROOM in fields }
            val subjectAvg = snapshot.subjectAverage(row)?.takeIf { WidgetField.SUBJECT_AVERAGE in fields }
            val avgText = subjectAvg?.let { "ср. ${score(it, snapshot.data.config.decimals)}" }
            if (time != null || room != null || avgText != null) {
                if (time != null) result += text(
                    listOfNotNull(time, duration).joinToString(" · "), WidgetText.TIME, WidgetInk.TIME,
                    priority = basePriority, element = if (following) WidgetElement.NEXT else WidgetElement.INTERVAL,
                    glowTarget = GlowTarget.LESSON_TIME
                )
                if (room != null) result += text(
                    app.schoolflow.domain.RoomFormat.formatRoomShort(room), WidgetText.ROOM, WidgetInk.ROOM,
                    priority = basePriority - 4, element = if (following) WidgetElement.NEXT else WidgetElement.ROOM,
                    glowTarget = GlowTarget.ROOM
                )
                if (avgText != null) result += text(
                    avgText, WidgetText.NOTE, WidgetInk.ACCENT,
                    priority = basePriority - 6, element = if (following) WidgetElement.NEXT else WidgetElement.GRADE,
                    glowTarget = GlowTarget.SECONDARY
                )
            } else if (duration != null) {
                result += text(
                    duration, WidgetText.TIME, WidgetInk.TIME, priority = basePriority - 12,
                    element = if (following) WidgetElement.NEXT else WidgetElement.INTERVAL,
                    glowTarget = GlowTarget.LESSON_TIME
                )
            }
            return result
        }

        fun label(value: String, priority: Int = 40) = text(
            value, WidgetText.TITLE, WidgetInk.ACCENT, priority = priority, glowTarget = GlowTarget.HEADERS
        )

        fun current(): List<Line> = buildList {
            if (WidgetField.CURRENT in fields && focus != null) {
                if (WidgetField.SUBJECT in fields || WidgetField.ICON in fields) {
                    val titleLine = snapshot.name(focus).orEmpty().takeIf { WidgetField.SUBJECT in fields }.orEmpty()
                    val subject = snapshot.subject(focus)
                    val iconOnOwnRow = style.position(WidgetElement.ICON) != WidgetPosition.DEFAULT || style.icon.align == WidgetAlign.CENTER
                    val heroGlow = if (state.current != null) GlowTarget.CURRENT_SUBJECT else GlowTarget.NEXT_SUBJECT
                    add(
                        text(
                            titleLine, WidgetText.SUBJECT, WidgetInk.SUBJECT, subject.takeUnless { iconOnOwnRow }, taps.subject,
                            priority = 100, adaptiveWrap = true, element = WidgetElement.SUBJECT, glowTarget = heroGlow
                        )
                    )
                    if (iconOnOwnRow) add(
                        text(
                            "", WidgetText.SUBJECT, WidgetInk.SUBJECT, subject, taps.subject,
                            priority = 69, element = WidgetElement.ICON, glowTarget = heroGlow
                        )
                    )
                }
                if (!tiny) addAll(details(focus, basePriority = 74))
            }
            if (WidgetField.PREVIOUS in fields) {
                val previous = state.today.lastOrNull { it.endAt(now) <= now }
                snapshot.name(previous)?.let {
                    add(
                        text(
                            copyText(R.string.widget_previous_subject, it), WidgetText.NOTE, WidgetInk.COMPLETED,
                            priority = 34, element = WidgetElement.PREVIOUS, glowTarget = GlowTarget.SECONDARY
                        )
                    )
                }
            }
        }

        fun next(): List<Line> = buildList {
            if (WidgetField.NEXT !in fields) return@buildList
            val following = if (state.current != null) state.next else state.nextStudyDay?.first
                ?: state.next.takeIf { WidgetField.CURRENT !in fields }
            following ?: return@buildList
            if (WidgetField.LABELS in fields) {
                val nextCaption = resolveTemplate(style.labelFor(WidgetLabelKey.NEXT_LESSON, copyText(R.string.widget_next_label)))
                add(label(nextCaption, priority = 35).copy(element = WidgetElement.NEXT))
            }
            val nextDate = state.nextStudyDay?.takeIf { it.first == following && following != state.next }?.date
            val info = listOfNotNull(
                nextDate?.let(::dateShort),
                snapshot.name(following).takeIf { WidgetField.SUBJECT in fields }
            )
            if (info.isNotEmpty() || WidgetField.ICON in fields) {
                add(
                    text(
                        info.joinToString(" · "), WidgetText.NEXT, WidgetInk.NEXT, snapshot.subject(following),
                        taps.nextDay ?: taps.day, priority = 62, adaptiveWrap = true, element = WidgetElement.NEXT,
                        glowTarget = GlowTarget.NEXT_SUBJECT
                    )
                )
            }
            addAll(details(following, basePriority = 44, following = true))
            if (nextDate != null && WidgetField.START !in fields) {
                add(
                    text(
                        minuteText(following.start), WidgetText.TIME, WidgetInk.TIME, priority = 44,
                        element = WidgetElement.NEXT, glowTarget = GlowTarget.LESSON_TIME
                    )
                )
            }
        }

        fun timerLines(): List<Line> = buildList {
            if (WidgetField.TIMER !in fields || eventEnd == null) return@buildList
            val clockAllowed = allowLive && style.supportsLiveAt(width, height, fontScale)
            val clockBase = snapshot.countdownBase?.takeIf { clockAllowed && it > SystemClock.elapsedRealtime() }
            val base = clockBase.takeUnless { preview }
            val baseCaption = phaseTimerCaption(state.phase, snapshot.kind)
            val customTimerLabel = when (state.phase) {
                Phase.LESSON -> style.customLabels[WidgetLabelKey.UNTIL_END]
                Phase.BREAK -> style.customLabels[WidgetLabelKey.BREAK_LABEL]
                else -> style.customLabels[WidgetLabelKey.NEXT_LESSON]
            }?.trim()?.takeIf { it.isNotEmpty() }?.let(::resolveTemplate)
            val caption = customTimerLabel ?: baseCaption
            val shortCaption = customTimerLabel ?: phaseTimerShortCaption(state.phase, snapshot.kind)
            val timerRich = resolvedRichFragments(WidgetText.TIMER)
            val labelRequested = timerRich == null && style.timer.liveLabel && style.timer.format in setOf(TimerFormat.DIGITAL, TimerFormat.BOTH)
            val timer = if (clockBase == null && style.timer.liveSupported()) {
                // A frozen mm:ss display would imply that seconds are still ticking.
                style.timer.copy(format = TimerFormat.MINUTES, zeros = false)
            } else style.timer
            val digits = if (clockBase != null) DateUtils.formatElapsedTime(remaining) else timing.format(timer)
            val timerGlow = if (state.phase == Phase.LESSON) GlowTarget.LESSON_TIMER else GlowTarget.BREAK_TIMER
            val strip = dimensions.sizeClass == WidgetSizeClass.STRIP
            val inline = strip && labelRequested && !tiny && digits.isNotBlank() &&
                timerLabelFits(digits, shortCaption, style, (contentWidth * .45f).roundToInt(), 9f)
            if (digits.isNotBlank()) {
                if (!strip && (labelRequested && !tiny && height >= 64f || WidgetField.TIMER_CAPTION in fields)) {
                    add(text(caption, WidgetText.NOTE, if (labelRequested) WidgetInk.TIMER else WidgetInk.SECONDARY,
                        priority = 66, adaptiveWrap = true, compactText = shortCaption,
                        element = WidgetElement.TIMER_CAPTION, glowTarget = if (labelRequested) timerGlow else GlowTarget.SECONDARY))
                }
                add(text(digits, WidgetText.TIMER, WidgetInk.TIMER, clock = base, nativeDigits = clockBase != null,
                    timerLabel = shortCaption.takeIf { inline }, timerLabelGlow = timerGlow, priority = 98,
                    element = WidgetElement.TIMER, glowTarget = timerGlow))
            }
            if (style.timer.elapsed && state.current != null) {
                add(
                    text(
                        copyText(
                            R.string.widget_elapsed_value,
                            widgetDuration(elapsed, style.timer.zeros, style.timer.seconds, style.timer.units)
                        ),
                        WidgetText.TIME, WidgetInk.TIME, priority = 42, glowTarget = GlowTarget.LESSON_TIME
                    )
                )
            }
            val supplemental = listOfNotNull(
                timing.start.takeIf { style.timer.showStart && it.isNotBlank() },
                timing.end.takeIf { style.timer.showEnd && it.isNotBlank() },
                (timing.duration / 60).takeIf { style.timer.showDuration && it > 0 }?.let { copyText(R.string.widget_minutes_value, it.toInt()) }
            )
            if (supplemental.isNotEmpty()) {
                add(
                    text(
                        supplemental.joinToString(" · "), WidgetText.TIME, WidgetInk.TIME,
                        priority = 40, glowTarget = GlowTarget.LESSON_TIME
                    )
                )
            }
        }

        fun header(): List<Line> = buildList {
            val weekday = state.date.dayOfWeek.getDisplayName(if (small) DayNameStyle.SHORT else DayNameStyle.FULL, ru)
                .replaceFirstChar { it.titlecase(ru) }.takeIf { WidgetField.WEEKDAY in fields }
            val dayDate = dateShort(state.date).takeIf { WidgetField.DATE in fields }
            if (weekday != null && dayDate != null && style.position(WidgetElement.WEEKDAY) == WidgetPosition.DEFAULT) {
                add(text(
                    "$weekday · ", WidgetText.DATE, WidgetInk.SECONDARY, event = taps.day, priority = 58,
                    element = WidgetElement.DATE, glowTarget = GlowTarget.WEEKDAY,
                    inlineSecond = InlinePart(dayDate, WidgetText.DATE, WidgetInk.SECONDARY, GlowTarget.DATE)
                ))
            } else {
                weekday?.let { add(text(it, WidgetText.DATE, WidgetInk.SECONDARY, event = taps.day,
                    priority = 58, element = WidgetElement.WEEKDAY, glowTarget = GlowTarget.WEEKDAY)) }
                dayDate?.let { add(text(it, WidgetText.DATE, WidgetInk.SECONDARY, event = taps.day,
                    priority = 58, element = WidgetElement.DATE, glowTarget = GlowTarget.DATE)) }
            }
            if (WidgetField.STATUS in fields) {
                val statusInk = when (season) {
                    WidgetState.EMPTY -> WidgetInk.WARNING
                    WidgetState.BREAK -> WidgetInk.BREAK
                    else -> WidgetInk.ACCENT
                }
                val customStatus = when (season) {
                    WidgetState.LESSON -> style.customLabels[WidgetLabelKey.CURRENT_LESSON]
                    WidgetState.BREAK -> style.customLabels[WidgetLabelKey.BREAK_LABEL]
                    else -> null
                }?.trim()?.takeIf { it.isNotEmpty() }?.let(::resolveTemplate)
                val hasLessonNumber = customStatus == null && season == WidgetState.LESSON && WidgetField.NUMBER in fields && stateStyle?.title.isNullOrBlank()
                val numberedStatus = hasLessonNumber
                val prefix = customStatus ?: if (numberedStatus) copyText(R.string.widget_status_now_lesson, "").trimEnd() + " " else title
                add(text(prefix, WidgetText.TITLE, statusInk, event = taps.setup.takeIf { !state.configured },
                    priority = 88, element = WidgetElement.STATUS, glowTarget = GlowTarget.HEADERS,
                    inlineSecond = if (numberedStatus) InlinePart(title, WidgetText.TITLE, statusInk, GlowTarget.LESSON_NUMBER) else null))

            }
            if (WidgetField.SETTINGS in fields) {
                add(
                    text(
                        copyText(R.string.widget_configure), WidgetText.NOTE, WidgetInk.ACCENT,
                        event = taps.edit, priority = 15, element = WidgetElement.SETTINGS, glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
        }

        fun stats(): List<Line> = buildList {
            if (state.today.isNotEmpty()) {
                if (WidgetField.COMPLETED in fields) add(text(
                    copyText(R.string.widget_stats_completed, state.completedLessons), WidgetText.NOTE,
                    WidgetInk.SECONDARY, priority = 52, element = WidgetElement.COMPLETED, glowTarget = GlowTarget.SECONDARY
                ))
                if (WidgetField.TOTAL in fields) add(text(
                    copyText(R.string.widget_stats_total, state.today.size), WidgetText.NOTE,
                    WidgetInk.SECONDARY, priority = 52, element = WidgetElement.TOTAL, glowTarget = GlowTarget.SECONDARY
                ))
                if (WidgetField.REMAINING in fields) {
                    add(
                        text(
                            copyText(R.string.widget_stats_remaining, state.remainingLessons), WidgetText.NOTE,
                            WidgetInk.SECONDARY, priority = 52, element = WidgetElement.REMAINING, glowTarget = GlowTarget.SECONDARY
                        )
                    )
                }
                state.lastEnd?.takeIf { WidgetField.DAY_END in fields }?.let {
                    add(
                        text(
                            copyText(R.string.widget_day_end_value, minuteText(state.today.last().end)),
                            WidgetText.TIME, WidgetInk.TIME, priority = 46, glowTarget = GlowTarget.LESSON_TIME
                        )
                    )
                }
            }
            if (WidgetField.BREAK_TIME in fields) {
                state.activeBreak?.let {
                    add(
                        text(
                            copyText(R.string.setup_break_summary, it.duration), WidgetText.TIME,
                            WidgetInk.BREAK, priority = 48, glowTarget = GlowTarget.LESSON_TIME
                        )
                    )
                }
            }
            if (WidgetField.NEXT_START in fields) state.next?.let {
                val left = ((secondsLeft(now, it.startAt(now)) + 59) / 60).toInt()
                add(
                    text(
                        copyText(R.string.widget_next_start_minutes, snapshot.kind.text(R.string.schedule_until_lesson), left),
                        WidgetText.TIME, WidgetInk.TIMER, priority = 64, glowTarget = GlowTarget.BREAK_TIMER
                    )
                )
            }
        }

        fun extras(): List<Line> = buildList {
            if (WidgetField.AVERAGE in fields) {
                if (WidgetField.LABELS in fields) add(label(copyText(R.string.widget_weekly_mean), priority = 80))
                add(
                    text(
                        snapshot.weeklyMean?.let { score(it, snapshot.data.config.decimals) }
                            ?: copyText(R.string.widget_no_weekly_grades),
                        WidgetText.GRADE, WidgetInk.PRIMARY, event = taps.grades, priority = 100, element = WidgetElement.GRADE,
                        glowTarget = GlowTarget.CURRENT_SUBJECT
                    )
                )
            }
            if (WidgetField.GRADES in fields) {
                val grades = snapshot.data.grades.take(5)
                if (grades.isNotEmpty()) add(
                    text(
                        copyText(R.string.widget_grades_list, grades.joinToString("  ") { it.displayValue }),
                        WidgetText.NOTE, WidgetInk.SECONDARY, event = taps.grades, priority = 55, element = WidgetElement.GRADES,
                        glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
            if (WidgetField.HOMEWORK in fields) {
                val open = snapshot.data.homework.filter { !it.done }
                if (open.isNotEmpty()) add(
                    text(
                        copyText(R.string.widget_homework_item, open.size, open.first().text),
                        WidgetText.NOTE, WidgetInk.SECONDARY, event = taps.tasks, priority = 44, element = WidgetElement.HOMEWORK,
                        glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
        }

        fun table(): List<Line> {
            if (WidgetField.TABLE !in fields || state.today.isEmpty() || tiny) return emptyList()
            val limit = minOf(style.rows, state.today.size)
            val current = state.today.indexOfFirst { it == (state.current ?: state.next) }.coerceAtLeast(0)
            val from = (current - limit / 2).coerceIn(0, state.today.size - limit)
            return state.today.subList(from, from + limit).map { row ->
                val rowColor = when {
                    row == state.current -> WidgetInk.ACTIVE
                    row.endAt(now) <= now -> WidgetInk.COMPLETED
                    else -> WidgetInk.FUTURE
                }
                val time = listOfNotNull(
                    minuteText(row.start).takeIf { WidgetField.START in fields },
                    minuteText(row.end).takeIf { WidgetField.END in fields }
                ).joinToString("–")
                val number = "${row.lesson.position}.".takeIf { WidgetField.NUMBER in fields }
                val subject = snapshot.name(row).takeIf { WidgetField.SUBJECT in fields }
                val room = snapshot.room(row).takeIf { WidgetField.ROOM in fields }
                val classroom = room?.takeIf { width >= 200f }?.let { app.schoolflow.domain.RoomFormat.formatRoomShort(it) }
                val line = listOfNotNull(time.takeIf(String::isNotBlank), number, subject, classroom).joinToString("  ")
                val open = if (row == state.current) taps.subject ?: taps.day else taps.day
                text(
                    line, WidgetText.NOTE, rowColor, snapshot.subject(row).takeIf { width >= 170f },
                    open, priority = 70, glowTarget = GlowTarget.AGENDA_SUBJECT
                ).copy(agenda = AgendaCells(number, time, subject, room))
            }
        }

        val blocks = mutableMapOf(
            WidgetBlock.HEADER to header(),
            WidgetBlock.CURRENT to current(),
            WidgetBlock.NEXT to next(),
            WidgetBlock.TIMER to timerLines(),
            WidgetBlock.STATS to stats(),
            WidgetBlock.EXTRAS to extras(),
            WidgetBlock.TABLE to table()
        )
        // Inject user-created custom visual elements (Text blocks with dynamic variables/fragments, Icons, Dividers)
        style.customItems.filter { it.visible }.forEach { item ->
            val resolvedFrags = when (item.type) {
                WidgetCustomItemType.TEXT -> {
                    val baseFrags = if (item.fragments.isNotEmpty()) item.fragments else listOf(
                        WidgetStyledFragment(
                            text = item.text,
                            sizeSp = item.sizeSp,
                            font = item.font,
                            weight = item.weight,
                            italic = item.italic,
                            color = item.color,
                            opacity = item.opacity,
                            letterSpacing = item.letterSpacing,
                            textCase = item.textCase
                        )
                    )
                    baseFrags.map { it.copy(text = resolveTemplate(it.text)) }.filter { it.text.isNotEmpty() }
                }
                else -> emptyList()
            }
            val displayText = when (item.type) {
                WidgetCustomItemType.TEXT -> resolvedFrags.joinToString("") { it.text }
                WidgetCustomItemType.ICON -> item.iconKey
                WidgetCustomItemType.DIVIDER -> "—"
            }
            if (displayText.isNotEmpty()) {
                val customLine = Line(
                    text = displayText,
                    role = WidgetText.NOTE,
                    ink = WidgetInk.PRIMARY,
                    priority = 84,
                    adaptiveWrap = true,
                    customFragments = resolvedFrags.takeIf { it.isNotEmpty() },
                    customItem = item
                )
                val existing = blocks[item.block].orEmpty()
                blocks[item.block] = existing + customLine
            }
        }
        val progress = style.progress
        val showProgress = state.current != null && (WidgetField.PROGRESS in fields ||
            style.timer.format in setOf(TimerFormat.BOTH, TimerFormat.PROGRESS_ONLY)) &&
            progress.mode != ProgressMode.OFF && !tiny
        val progressLines = buildList {
            if ((showProgress && (progress.mode in setOf(ProgressMode.PERCENT, ProgressMode.COMBINED) || progress.percent)) ||
                (WidgetField.PERCENT in fields && state.current != null)) {
                add(text("${timing.progress}%", WidgetText.NOTE, WidgetInk.PROGRESS, priority = 72, glowTarget = GlowTarget.SECONDARY))
            }
            if (showProgress && progress.elapsed) {
                add(
                    text(
                        copyText(R.string.widget_elapsed_value, widgetDuration(elapsed, false, false, true)),
                        WidgetText.NOTE, WidgetInk.TIME, priority = 36, glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
            if (showProgress && progress.remaining) {
                add(
                    text(
                        copyText(R.string.widget_remaining_value, widgetDuration(remaining, false, false, true)),
                        WidgetText.NOTE, WidgetInk.TIMER, priority = 80, glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
        }
        if (progressLines.isNotEmpty()) blocks[WidgetBlock.PROGRESS] = progressLines

        val savedOrder = (style.order + WidgetBlock.entries).distinct()
        val progressDay = (WidgetTemplate.DAY_PROGRESS.order + WidgetBlock.entries).distinct() == savedOrder
        val order = if (progressDay) (listOf(WidgetBlock.HEADER, WidgetBlock.CURRENT, WidgetBlock.TIMER,
            WidgetBlock.PROGRESS, WidgetBlock.STATS, WidgetBlock.NEXT) + savedOrder).distinct() else savedOrder
        val noLines = blocks.values.flatten().none { it.text.isNotBlank() || it.subject != null || it.customItem != null } && !showProgress
        if (noLines) {
            blocks[WidgetBlock.CURRENT] = listOf(
                text(
                    if (state.configured) title else copyText(R.string.widget_empty), WidgetText.SUBJECT, WidgetInk.PRIMARY,
                    event = taps.setup.takeIf { !state.configured }, priority = 100, adaptiveWrap = true,
                    glowTarget = GlowTarget.HEADERS
                )
            )
        }

        val innerPad = (contentWidth * .08f).toInt().coerceIn(0, geometry.inner)
        val root = RemoteViews(context.packageName, when (style.adaptation.verticalAlign) {
            WidgetVerticalAlign.CENTER -> R.layout.widget_style_root_center
            WidgetVerticalAlign.BOTTOM -> R.layout.widget_style_root_bottom
            else -> R.layout.widget_style_root
        })
        // Always wipe previous stack children so AppWidgetHostView.reapply() never duplicates/overlays old states.
        root.removeAllViews(R.id.styled_widget_stack)
        root.setViewPadding(R.id.styled_widget_root, dp(outerX), dp(outerY), dp(outerX), dp(outerY))
        val bgFill = palette.value(WidgetInk.BACKGROUND)
        val bgOpacityAlpha = (255 * (style.alpha(WidgetInk.BACKGROUND).coerceIn(0, 100) / 100f) *
            (style.overallOpacity.coerceIn(0, 100) / 100f)).roundToInt().coerceIn(0, 255)
        val activeGradient = style.gradient.takeIf { it.enabled && bgOpacityAlpha > 0 }
        val isFullyTransparentSurface = Color.alpha(bgFill) == 0 && activeGradient == null &&
            geometry.border == 0 && geometry.shadow == 0
        if (isFullyTransparentSurface) {
            // Truly transparent on Android home screen: no bitmap allocated and ImageView hidden.
            root.setImageViewBitmap(R.id.styled_widget_surface, null)
            root.setViewVisibility(R.id.styled_widget_surface, View.GONE)
        } else {
            root.setViewVisibility(R.id.styled_widget_surface, View.VISIBLE)
            root.setImageViewBitmap(
                R.id.styled_widget_surface,
                surface(
                    SurfaceKey(
                        width = surfaceWidth.toInt().coerceAtLeast(1),
                        height = surfaceHeight.toInt().coerceAtLeast(1),
                        radius = geometry.radius,
                        fill = bgFill,
                        border = palette.value(WidgetInk.BORDER),
                        stroke = geometry.border,
                        shadow = geometry.shadow,
                        shade = palette.value(WidgetInk.SHADOW),
                        densityPct = densityPct,
                        glass = isGlass,
                        glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(WidgetInk.BORDER))
                            .takeIf { geometry.border > 0 },
                        gradient = activeGradient,
                        bgAlpha = bgOpacityAlpha
                    )
                )
            )
        }
        root.setViewPadding(R.id.styled_widget_stack, dp(marginX), dp(marginY), dp(marginX), dp(marginY))
        root.setOnClickPendingIntent(R.id.styled_widget_root, taps.root)

        fun clampedSp(role: WidgetText, fitScale: Float, cap: Float): Float {
            val minFloor = 8.5f
            val baseTarget = minOf(dimensions.textSize(role), cap.coerceAtLeast(minFloor))
            return (baseTarget * fitScale).coerceIn(minFloor, cap.coerceAtLeast(minFloor))
        }

        fun iconSizeDp(roleSp: Float, compactIcon: Boolean = false): Int {
            val base = dimensions.iconSize(roleSp, small, tiny)
            return if (compactIcon && small) minOf(base, 14) else base
        }

        fun configuredWrapLines(line: Line, tight: Boolean): Int {
            val configured = style.text(line.role).lines
            val raw = if (line.adaptiveWrap && configured == 1 && !tiny) 2 else configured
            return if (line.trailing != null) 1 else if (!tight) raw else minOf(raw, if (line.adaptiveWrap && !tiny) 2 else 1)
        }

        fun maxAllowedLines(line: Line, roomForLine: Float, lineH: Float, tight: Boolean): Int {
            val targetMax = configuredWrapLines(line, tight)
            return minOf(targetMax, (roomForLine / lineH).toInt().coerceAtLeast(1)).coerceAtLeast(1)
        }

        fun measureFittedLine(
            line: Line, baseSp: Float, rowWidthDp: Int, maxLines: Int, allowShrink: Boolean,
            iconOverrideDp: Int? = null
        ): Triple<Float, Float, Int> {
            val cellWidth = if (line.trailing != null) cellWidths(line.split, rowWidthDp).first else rowWidthDp
            val iconDp = if (line.subject != null) {
                iconOverrideDp ?: iconSizeDp(baseSp, compactIcon = line.text.length >= 11)
            } else 0
            val textWidth = (cellWidth - (if (iconDp > 0) iconDp + 5 else 0)).coerceAtLeast(1)
            val longWord = line.text.length >= 11 && line.text.none(Char::isWhitespace)
            val floorSp = when {
                tiny -> 8f
                longWord && small -> 8f
                else -> 9f
            }
            val (fitSp, usedLines) = fitLineSpec(
                line, baseSp, textWidth, maxLines, (allowShrink || line.trailing != null) && !tiny && style.adaptation.text, floorSp, style
            )
            val height = lineHeight(line, style, fitSp, textWidth, usedLines)
            val trailingHeight = line.trailing?.let {
                val rightWidth = cellWidths(line.split, rowWidthDp).second
                val rightSp = fitLineSpec(it, fitSp, rightWidth, 1, style.adaptation.text, 9f, style).first
                lineHeight(it, style, rightSp, rightWidth, 1)
            } ?: 0f
            return Triple(maxOf(iconDp.toFloat(), height, trailingHeight), fitSp, usedLines)
        }

        val board = (dimensions.sizeClass == WidgetSizeClass.BOARD || agendaPreferred) &&
            style.adaptation.layout != WidgetLayoutMode.PANEL
        val hasCustomItemsOrRich = style.customItems.any { it.visible } ||
            style.richTexts.isNotEmpty() ||
            style.typography.values.any { WidgetRichTextRenderer.requiresRichCanvas(it) }
        val hasCustomLayout = style.hasCustomComposition() ||
            style.elementSpacing >= 0 ||
            style.typography.values.any { WidgetRichTextRenderer.requiresRichCanvas(it) }
        val canStructure = !hasCustomLayout &&
            dimensions.sizeClass in setOf(WidgetSizeClass.PORTRAIT, WidgetSizeClass.PANEL, WidgetSizeClass.BOARD) &&
            style.adaptation.layout != WidgetLayoutMode.STACK && style.positions.isEmpty() &&
            WidgetTemplate.entries.any { (it.order + WidgetBlock.entries).distinct() == savedOrder }
        if (canStructure && renderPanel(root, blocks, style, palette, dimensions, showProgress, fraction, board, progressDay, state.today.size, snapshot.kind, accentSubject, dynamicColor, densityPct)) {
            return root
        }

        // Keep STRIP's purpose-built horizontal layout active even when HORIZONTAL orientation is selected.
        val stripMode = !hasCustomItemsOrRich && dimensions.sizeClass == WidgetSizeClass.STRIP && (WidgetField.TABLE !in fields || state.today.isEmpty())
        if (stripMode && style.positions.isEmpty() && style.adaptation.layout != WidgetLayoutMode.STACK) {
            renderStrip(
                root = root,
                blocks = blocks,
                style = style,
                palette = palette,
                snapshot = snapshot,
                state = state,
                title = title,
                fields = fields,
                focus = focus,
                taps = taps,
                showProgress = showProgress,
                fraction = fraction,
                width = surfaceWidth,
                contentWidth = contentWidth,
                verticalBudget = verticalBudget,
                dimensions = dimensions,
                tiny = tiny,
                accentSubject = accentSubject,
                dynamicColor = dynamicColor
            )
            return root
        }

        val rawCandidates = order.mapNotNull { block ->
            val items = blocks[block].orEmpty().filter { it.text.isNotBlank() || it.subject != null || it.customItem != null }
            val meter = block == WidgetBlock.PROGRESS && showProgress && style.progress.mode != ProgressMode.PERCENT
            if (items.isEmpty() && !meter) return@mapNotNull null
            val panelRole = when (block) {
                WidgetBlock.CURRENT -> WidgetInk.CURRENT_CARD
                WidgetBlock.NEXT -> WidgetInk.NEXT_CARD
                WidgetBlock.TIMER -> WidgetInk.TIMER_CARD
                else -> WidgetInk.CARD
            }
            val grid = when (block) {
                WidgetBlock.HEADER -> if (items.take(2).map { it.element } == listOf(WidgetElement.DATE, WidgetElement.STATUS))
                    compactCells(items.take(2), style, dimensions, contentWidth - 2 * innerPad, setOf(WidgetElement.DATE, WidgetElement.STATUS)) + items.drop(2)
                    else items
                WidgetBlock.STATS -> compactCells(items, style, dimensions, contentWidth - 2 * innerPad, setOf(WidgetElement.REMAINING))
                else -> items
            }
            BlockCandidate(block, grid, meter, if (block == WidgetBlock.PROGRESS) 78 else 0, panelRole)
        }.let { applyPositions(it, style) }

        val configuredGap = if (style.elementSpacing in 0..24) style.elementSpacing else dimensions.gap
        val useHorizontalPairs = style.orientation == WidgetLayoutOrientation.HORIZONTAL && contentWidth >= 140
        // Keep horizontal column gutter independent from vertical fillSpace slack.
        val baseHorizontalGap = minOf(maxOf(columnGap, configuredGap), (contentWidth * 0.12f).toInt().coerceAtLeast(4))
        val effectiveHorizontalGap = if (baseHorizontalGap % 2 == 0) baseHorizontalGap else baseHorizontalGap + 1

        fun groupIntoVisualRows(items: List<BlockCandidate>): List<List<BlockCandidate>> {
            if (!useHorizontalPairs || items.size < 2) return items.map { listOf(it) }
            val rows = mutableListOf<List<BlockCandidate>>()
            var i = 0
            while (i < items.size) {
                val curr = items[i]
                val next = items.getOrNull(i + 1)
                val fullWidthBlock = curr.block == WidgetBlock.TABLE ||
                    curr.block == WidgetBlock.PROGRESS ||
                    (curr.block == WidgetBlock.HEADER && curr.lines.size > 1)
                val nextFullWidth = next == null ||
                    next.block == WidgetBlock.TABLE ||
                    next.block == WidgetBlock.PROGRESS ||
                    (next.block == WidgetBlock.HEADER && next.lines.size > 1)
                if (!fullWidthBlock && next != null && !nextFullWidth) {
                    rows += listOf(curr, next)
                    i += 2
                } else {
                    rows += listOf(curr)
                    i += 1
                }
            }
            return rows
        }

        fun splitWidthsForPair(left: BlockCandidate, right: BlockCandidate): Pair<Int, Int> {
            val usable = (contentWidth - effectiveHorizontalGap).coerceAtLeast(96)
            // Keep equal 50/50 XML container slots accurately sized by symmetric padding so measured
            // widths match rendered RemoteViews widths with zero right-column squeeze.
            val half = usable / 2
            return half to half
        }

        fun estimateCandidateLayout(
            minPriority: Int,
            fitScale: Float,
            compactChrome: Boolean,
            reserveTableMinimum: Boolean
        ): Pair<Float, Float> {
            val gapDp = if (tiny) 0 else if (compactChrome) minOf(configuredGap, 2) else configuredGap
            val dividerDp = if (compactChrome || tiny || WidgetField.DIVIDERS !in fields || small) 0 else geometry.divider
            val activeForTier = rawCandidates.mapNotNull { candidate ->
                val filteredLines = candidate.lines.filter { it.priority >= minPriority }
                val meterShown = candidate.hasProgress && candidate.progressPriority >= minPriority
                if (filteredLines.isEmpty() && !meterShown) null else candidate.copy(lines = filteredLines, hasProgress = meterShown)
            }
            val visualRows = groupIntoVisualRows(activeForTier)
            var totalNonTable = 0f
            var totalAll = 0f
            var shownRows = 0
            fun blockHeightAtWidth(candidate: BlockCandidate, widthDp: Int): Float {
                val panelColor = palette.value(candidate.panelRole)
                val padY = if (Color.alpha(panelColor) == 0 || small) 0 else if (compactChrome) minOf(innerPad, 2) else innerPad
                val padX = if (padY > 0) padY else 0
                val rowWidth = maxOf(24, widthDp - 2 * padX)
                var sectionH = 0f
                if (candidate.hasProgress) {
                    sectionH += progressHeightDp(style, rowWidth, dimensions)
                }
                val linesToMeasure = if (candidate.block == WidgetBlock.TABLE && reserveTableMinimum) candidate.lines.take(2) else candidate.lines
                for (line in linesToMeasure) {
                    val sp = clampedSp(line.role, fitScale, maxRoleCap)
                    val allowed = if (candidate.block == WidgetBlock.TABLE) 1
                    else configuredWrapLines(line, tight = compactChrome)
                    val (lh, _, _) = measureFittedLine(line, sp, rowWidth, allowed, allowShrink = line.adaptiveWrap)
                    sectionH += lh
                }
                return sectionH + 2 * padY
            }
            for (vRow in visualRows) {
                val chrome = if (shownRows > 0) gapDp + dividerDp else 0
                val rowHeight = if (vRow.size == 2) {
                    val (leftW, rightW) = splitWidthsForPair(vRow[0], vRow[1])
                    maxOf(blockHeightAtWidth(vRow[0], leftW), blockHeightAtWidth(vRow[1], rightW))
                } else {
                    blockHeightAtWidth(vRow[0], contentWidth)
                }
                val rowCost = rowHeight + chrome
                totalAll += rowCost
                val isTableRow = vRow.any { it.block == WidgetBlock.TABLE }
                if (!isTableRow) totalNonTable += rowCost
                else if (reserveTableMinimum) totalNonTable += rowCost
                shownRows++
            }
            return totalAll to totalNonTable
        }

        val hasTableBlock = rawCandidates.any { it.block == WidgetBlock.TABLE }
        var chosenPriority = 0
        var chosenFitScale = 1.0f
        var compactChrome = false

        val priorityTiers = listOf(0, 25, 45, 63, 75, 89)
        for (tier in priorityTiers) {
            val useCompact = tier >= 25
            val (totalH, nonTableH) = estimateCandidateLayout(tier, 1.0f, useCompact, hasTableBlock)
            val checkTarget = if (hasTableBlock) nonTableH else totalH
            if (checkTarget <= verticalBudget - 3f) {
                chosenPriority = tier
                chosenFitScale = 1.0f
                compactChrome = useCompact
                break
            }
            val ratio = (((verticalBudget - 3f) / checkTarget.coerceAtLeast(1f)) * 0.96f).coerceIn(0.60f, 1.0f)
            val (shrunkTotal, shrunkNonTable) = estimateCandidateLayout(tier, ratio, compactChrome = true, hasTableBlock)
            val shrunkTarget = if (hasTableBlock) shrunkNonTable else shrunkTotal
            if (shrunkTarget <= verticalBudget - 3f || tier == priorityTiers.last()) {
                chosenPriority = tier
                chosenFitScale = ratio
                compactChrome = true
                break
            }
        }

        val activeBlocks = rawCandidates.mapNotNull { candidate ->
            val filtered = candidate.lines.filter { it.priority >= chosenPriority }
            val meter = candidate.hasProgress && candidate.progressPriority >= chosenPriority
            if (filtered.isEmpty() && !meter) null else candidate.copy(lines = filtered, hasProgress = meter)
        }

        fun minimumHeightForBlock(candidate: BlockCandidate): Float {
            val panelColor = palette.value(candidate.panelRole)
            val padY = if (Color.alpha(panelColor) == 0 || small) 0 else if (compactChrome) minOf(innerPad, 2) else innerPad
            val coreLine = candidate.lines.maxByOrNull { it.priority } ?: return if (candidate.hasProgress) 10f else 0f
            val sp = clampedSp(coreLine.role, chosenFitScale, maxRoleCap)
            return lineHeight(coreLine, style, sp, contentWidth, 1) + 2 * padY +
                if (compactChrome) minOf(configuredGap, 2) else configuredGap
        }

        var used = 0f
        var inserted = 0
        val visualRows = groupIntoVisualRows(activeBlocks)
        val estimatedHeight = estimateCandidateLayout(chosenPriority, chosenFitScale, compactChrome, reserveTableMinimum = false).first
        val addSpacing = if (style.adaptation.fillSpace && visualRows.size >= 2 && !hasTableBlock) {
            ((verticalBudget - estimatedHeight) / (visualRows.size - 1)).toInt().coerceIn(0, if (tiny) 2 else 14)
        } else 0
        val effectiveGap = if (tiny) addSpacing else if (compactChrome) minOf(configuredGap, 2) + addSpacing
        else configuredGap + addSpacing
        val effectiveDivider = if (compactChrome || tiny || WidgetField.DIVIDERS !in fields || small) 0 else geometry.divider

        fun renderSectionForBlock(
            candidate: BlockCandidate,
            sectionWidth: Int,
            roomBudget: Float,
            reservedAfter: Float
        ): Pair<RemoteViews, Float>? {
            val filteredLines = candidate.lines
            val meterShown = candidate.hasProgress
            val panelColor = palette.value(candidate.panelRole)
            val padY = if (Color.alpha(panelColor) == 0 || small) 0 else if (compactChrome) minOf(innerPad, 2) else innerPad
            val padX = if (padY > 0) padY else 0
            var room = roomBudget - 2 * padY
            val minRoom = if (filteredLines.isEmpty() && meterShown) 2f else 10f
            if (room < minRoom) return null

            val section = RemoteViews(context.packageName, R.layout.widget_style_section)
            section.removeAllViews(R.id.styled_section_rows)
            var consumed = 0f
            var count = 0
            val rowWidth = maxOf(24, sectionWidth - 2 * padX)

            if (meterShown) {
                val image = progressBitmap(style, fraction, rowWidth, palette, dimensions)
                val imageHeight = image.height * DisplayMetrics.DENSITY_DEFAULT.toFloat() / image.density
                if (imageHeight <= room - reservedAfter || reservedAfter == 0f && imageHeight <= room) {
                    section.addView(
                        R.id.styled_section_rows,
                        imageRow(image, style.progress.align, fillWidth = style.progress.width == 100 && style.progress.mode != ProgressMode.CIRCLE)
                    )
                    consumed += imageHeight
                    room -= imageHeight
                    count++
                }
            }

            if (candidate.block == WidgetBlock.TABLE) {
                val sampleOverflow = text(
                    snapshot.kind.text(R.string.widget_overflow, state.today.size),
                    WidgetText.NOTE, WidgetInk.SECONDARY, event = taps.day, glowTarget = GlowTarget.SECONDARY
                )
                val overflowSp = clampedSp(sampleOverflow.role, chosenFitScale, maxRoleCap)
                val (overflowH, _, _) = measureFittedLine(sampleOverflow, overflowSp, rowWidth, 1, allowShrink = false)
                val tableRoom = (room - reservedAfter).coerceAtLeast(0f)
                var tableLeft = tableRoom
                for ((idx, line) in filteredLines.withIndex()) {
                    val baseSp = clampedSp(line.role, chosenFitScale, maxRoleCap)
                    val (lh, fitSp, _) = measureFittedLine(line, baseSp, rowWidth, 1, allowShrink = true)
                    val remainingRowsAfter = state.today.size - (idx + 1)
                    val neededReserve = if (remainingRowsAfter > 0) overflowH else 0f
                    if (lh + neededReserve > tableLeft && count > 0) break
                    if (lh > tableLeft) break
                    section.addView(
                        R.id.styled_section_rows,
                        row(
                            line, style, palette, fitSp, rowWidth, small, tiny, 1, verticalBudget,
                            dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor,
                            compactGlow = small || tiny
                        )
                    )
                    tableLeft -= lh
                    room -= lh
                    consumed += lh
                    count++
                }
                if (count < state.today.size) {
                    val more = text(
                        snapshot.kind.text(R.string.widget_overflow, state.today.size - count),
                        WidgetText.NOTE, WidgetInk.SECONDARY, event = taps.day, glowTarget = GlowTarget.SECONDARY
                    )
                    if (overflowH <= room - reservedAfter) {
                        section.addView(
                            R.id.styled_section_rows,
                            row(
                                more, style, palette, overflowSp, rowWidth, small, tiny, 1, verticalBudget,
                                dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor,
                                compactGlow = small || tiny
                            )
                        )
                        room -= overflowH
                        consumed += overflowH
                    }
                }
            } else {
                for ((lineIdx, line) in filteredLines.withIndex()) {
                    val laterLinesReserve = filteredLines.drop(lineIdx + 1)
                        .filter { it.priority >= 95 }
                        .sumOf { lineHeight(it, style, clampedSp(it.role, chosenFitScale, maxRoleCap), rowWidth, 1).toDouble() }
                        .toFloat()
                    val availableForLine = (room - reservedAfter - laterLinesReserve).coerceAtLeast(0f)
                    val baseSp = clampedSp(line.role, chosenFitScale, maxRoleCap)
                    val singleH = lineHeight(line, style, baseSp, rowWidth, 1).coerceAtLeast(1f)
                    val fitAllowance = if (line.priority >= 88) room - reservedAfter else availableForLine
                    if (singleH * 0.72f > fitAllowance && !(line.priority >= 95 && singleH * 0.72f <= room)) continue
                    val effectiveAllowance = maxOf(singleH * 0.75f, fitAllowance)
                    val maxLines = maxAllowedLines(line, effectiveAllowance, singleH * 0.9f, tight = compactChrome)
                    val (lh, fitSp, actualLines) = measureFittedLine(
                        line, baseSp, rowWidth, maxLines, allowShrink = line.adaptiveWrap
                    )
                    val chosenLines: Int
                    val chosenSp: Float
                    val chosenHeight: Float
                    if (lh <= effectiveAllowance) {
                        chosenLines = actualLines
                        chosenSp = fitSp
                        chosenHeight = lh
                    } else {
                        val (h1, sp1, _) = measureFittedLine(line, baseSp, rowWidth, 1, allowShrink = line.adaptiveWrap)
                        chosenLines = 1
                        chosenSp = sp1
                        chosenHeight = h1
                    }
                    if (chosenHeight > room) continue
                    val iconDp = if (line.subject != null) iconSizeDp(chosenSp, compactIcon = line.text.length >= 11) else null
                    section.addView(
                        R.id.styled_section_rows,
                        row(
                            line, style, palette, chosenSp, rowWidth, small, tiny, chosenLines, verticalBudget,
                            dimensions = dimensions, iconSizeOverride = iconDp,
                            accentSubject = accentSubject, dynamicColor = dynamicColor,
                            compactGlow = small || tiny
                        )
                    )
                    room -= chosenHeight
                    consumed += chosenHeight
                    count++
                }
            }
            if (count == 0) return null
            section.setViewPadding(R.id.styled_section_rows, dp(padX), dp(padY), dp(padX), dp(padY))
            if (Color.alpha(panelColor) > 0) {
                section.setViewVisibility(R.id.styled_section_fill, View.VISIBLE)
                section.setImageViewBitmap(
                    R.id.styled_section_fill,
                    surface(
                        SurfaceKey(
                            width = sectionWidth,
                            height = (consumed.toInt() + 2 * padY).coerceAtLeast(1),
                            radius = geometry.innerRadius,
                            fill = panelColor,
                            border = if (isGlass) palette.value(WidgetInk.BORDER) else 0,
                            stroke = if (isGlass) geometry.border else 0,
                            densityPct = densityPct,
                            glass = isGlass,
                            glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(WidgetInk.BORDER))
                                .takeIf { isGlass && geometry.border > 0 }
                        )
                    )
                )
            } else {
                section.setImageViewBitmap(R.id.styled_section_fill, null)
                section.setViewVisibility(R.id.styled_section_fill, View.GONE)
            }
            return section to (consumed + 2 * padY)
        }

        visualRows.forEachIndexed { rowIdx, vRow ->
            val gap = if (inserted > 0) effectiveGap else 0
            val divider = if (inserted > 0) effectiveDivider else 0
            val reservedAfter = visualRows.drop(rowIdx + 1)
                .flatten()
                .filter { later -> later.lines.any { it.priority >= 88 } }
                .sumOf { minimumHeightForBlock(it).toDouble() }
                .toFloat()
            val availableBudget = verticalBudget - used - gap - divider

            if (vRow.size == 2) {
                val leftCand = vRow[0]
                val rightCand = vRow[1]
                val halfGap = effectiveHorizontalGap / 2
                val colWidth = ((contentWidth - effectiveHorizontalGap) / 2).coerceAtLeast(48)
                val leftRendered = renderSectionForBlock(leftCand, colWidth, availableBudget, reservedAfter)
                val rightRendered = renderSectionForBlock(rightCand, colWidth, availableBudget, reservedAfter)
                if (leftRendered != null && rightRendered != null) {
                    if (divider > 0) {
                        root.addView(
                            R.id.styled_widget_stack,
                            imageRow(
                                surface(SurfaceKey(contentWidth, divider, 0, palette.value(WidgetInk.DIVIDER), densityPct = densityPct,
                                    glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(WidgetInk.DIVIDER)))),
                                WidgetAlign.START
                            )
                        )
                    }
                    if (gap > 0) {
                        root.addView(
                            R.id.styled_widget_stack,
                            imageRow(
                                surface(SurfaceKey(1, gap, 0, Color.TRANSPARENT, densityPct = densityPct)),
                                WidgetAlign.START
                            )
                        )
                    }
                    val split = RemoteViews(context.packageName, R.layout.widget_style_split_row).apply {
                        setViewPadding(R.id.styled_split_start, 0, 0, dp(halfGap), 0)
                        setViewPadding(R.id.styled_split_end, dp(halfGap), 0, 0, 0)
                        addView(R.id.styled_split_start, leftRendered.first)
                        addView(R.id.styled_split_end, rightRendered.first)
                    }
                    root.addView(R.id.styled_widget_stack, split)
                    val rowUsed = maxOf(leftRendered.second, rightRendered.second)
                    used += rowUsed + gap + divider
                    inserted++
                } else {
                    // Expand a single surviving block to full contentWidth instead of leaving it half-width.
                    val soloCand = if (leftRendered != null) leftCand else rightCand
                    val soloRendered = renderSectionForBlock(soloCand, contentWidth, availableBudget, reservedAfter)
                    if (soloRendered != null) {
                        if (divider > 0) {
                            root.addView(
                                R.id.styled_widget_stack,
                                imageRow(
                                    surface(SurfaceKey(contentWidth, divider, 0, palette.value(WidgetInk.DIVIDER), densityPct = densityPct,
                                        glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(WidgetInk.DIVIDER)))),
                                    WidgetAlign.START
                                )
                            )
                        }
                        if (gap > 0) {
                            root.addView(
                                R.id.styled_widget_stack,
                                imageRow(
                                    surface(SurfaceKey(1, gap, 0, Color.TRANSPARENT, densityPct = densityPct)),
                                    WidgetAlign.START
                                )
                            )
                        }
                        root.addView(R.id.styled_widget_stack, soloRendered.first)
                        used += soloRendered.second + gap + divider
                        inserted++
                    }
                }
            } else {
                val rendered = renderSectionForBlock(vRow[0], contentWidth, availableBudget, reservedAfter)
                if (rendered != null) {
                    if (divider > 0) {
                        root.addView(
                            R.id.styled_widget_stack,
                            imageRow(
                                surface(SurfaceKey(contentWidth, divider, 0, palette.value(WidgetInk.DIVIDER), densityPct = densityPct,
                                    glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(WidgetInk.DIVIDER)))),
                                WidgetAlign.START
                            )
                        )
                    }
                    if (gap > 0) {
                        root.addView(
                            R.id.styled_widget_stack,
                            imageRow(
                                surface(SurfaceKey(1, gap, 0, Color.TRANSPARENT, densityPct = densityPct)),
                                WidgetAlign.START
                            )
                        )
                    }
                    root.addView(R.id.styled_widget_stack, rendered.first)
                    used += rendered.second + gap + divider
                    inserted++
                }
            }
        }

        if (inserted > 0 && style.adaptation.verticalAlign == null && style.adaptation.fillSpace && !hasTableBlock && !tiny) {
            val slack = (verticalBudget - used).roundToInt()
            if (slack >= 6) {
                val extraY = (slack / 2).coerceIn(0, 12)
                root.setViewPadding(R.id.styled_widget_stack, dp(marginX), dp(marginY + extraY), dp(marginX), dp(marginY + extraY))
            }
        }

        if (inserted == 0) {
            val safe = (blocks[WidgetBlock.CURRENT]?.firstOrNull()
                ?: blocks[WidgetBlock.TIMER]?.firstOrNull { it.element == WidgetElement.TIMER }
                ?: blocks[WidgetBlock.EXTRAS]?.firstOrNull()
                ?: text(title, WidgetText.SUBJECT, glowTarget = GlowTarget.HEADERS)).copy(subject = null)
            val fallbackSp = minOf(clampedSp(safe.role, 0.85f, maxRoleCap), availableSp)
            root.addView(
                R.id.styled_widget_stack,
                row(
                    safe, style, palette, fallbackSp, contentWidth, small = true, tiny = true,
                    lines = 1, verticalBudget = verticalBudget, dimensions = dimensions,
                    accentSubject = accentSubject, dynamicColor = dynamicColor
                )
            )
        }
        return root
    }

    private fun renderPanel(
        root: RemoteViews, blocks: Map<WidgetBlock, List<Line>>, style: WidgetStyle, palette: WidgetPalette,
        size: WidgetDimensions, showProgress: Boolean, fraction: Float, board: Boolean, progressDay: Boolean, lessonCount: Int, kind: SessionKind,
        accentSubject: Int?, dynamicColor: Int?, densityPct: Int
    ): Boolean {
        fun block(key: WidgetBlock) = blocks[key].orEmpty().filter { it.text.isNotBlank() || it.subject != null }
        val agenda = block(WidgetBlock.TABLE)
        val agendaPreferred = style.adaptation.layout == WidgetLayoutMode.AGENDA
        // Keep the stacked timetable only if a narrow panel did not explicitly request AGENDA layout.
        if (!board && agenda.isNotEmpty() && !agendaPreferred) return false
        val useAgendaPanel = (board || agendaPreferred) && agenda.isNotEmpty()
        val compactBoard = useAgendaPanel && size.contentHeight < 145f * size.fontScale
        val heading = block(WidgetBlock.HEADER).sortedByDescending { it.element == WidgetElement.DATE }.take(2)
        val current = block(WidgetBlock.CURRENT)
        val timing = block(WidgetBlock.TIMER)
        val next = block(WidgetBlock.NEXT)
        val grades = block(WidgetBlock.EXTRAS)
        val hero = (current.ifEmpty { next.ifEmpty { grades } }).let {
            if (useAgendaPanel) it.take(3) else if (board) it.take(3) else it.take(2)
        }
        val digits = timing.firstOrNull { it.element == WidgetElement.TIMER }
        if (hero.isEmpty() && digits == null) return false
        val portrait = size.sizeClass == WidgetSizeClass.PORTRAIT
        val split = hero.isNotEmpty() && digits != null && !portrait
        val wideSubjectSplit = split && hero.first().text.length >= 11 && digits.text.length <= 6
        val font = size.fontScale
        val width = size.contentWidth
        val budget = size.contentHeight
        val heroRatio = when {
            !split -> 1f
            wideSubjectSplit -> .68f
            else -> .60f
        }
        val heroWidth = width * heroRatio
        val timerWidth = if (split) width - heroWidth - size.gutter else width.toFloat()
        val stats = compactCells(block(WidgetBlock.STATS), style, size, width, setOf(WidgetElement.REMAINING))
        val following = next.takeUnless { current.isEmpty() }.orEmpty()
        val summaries = if (progressDay) stats + following else following + stats
        val footer = block(WidgetBlock.PROGRESS) + summaries + grades.takeUnless { current.isEmpty() && next.isEmpty() }.orEmpty()
        val headingPair = heading.takeIf { it.size == 2 }?.let {
            compactCells(it, style, size, width, setOf(WidgetElement.DATE, WidgetElement.STATUS)).singleOrNull()
        }
        val inlineHeading = headingPair != null
        val headerLines = heading.mapIndexed { index, line ->
            val column = headingPair?.let { pair ->
                val (left, right) = cellWidths(pair.split, width)
                if (index == 0) left else right
            } ?: width
            val baseSp = minOf(size.textSize(line.role), if (board && !compactBoard) 16.5f else 14f).coerceAtLeast(8.5f)

            val availW = column.coerceAtLeast(1)
            val (fitSp, _) = fitLineSpec(line, baseSp, availW, 1, allowShrink = style.adaptation.text, minSp = 9f, style = style)
            line to fitSp
        }
        val keepDetails = !compactBoard && budget > (if (board) 128f else 94f) * font
        val subjectContent = when {
            !keepDetails || useAgendaPanel -> hero.take(1)
            else -> hero
        }

        var fittedSubjects = subjectContent.mapIndexed { index, line ->
            val cap = if (index == 0) minOf(size.textCap, if (compactBoard) 16f else size.textCap) else 14f
            val baseSp = minOf(size.textSize(line.role), cap).coerceAtLeast(8.5f)
            val iconDp = if (line.subject != null) size.iconSize(baseSp, small = compactBoard, tiny = false) else 0

            val textW = (heroWidth - (if (iconDp > 0) iconDp + 5 else 0)).toInt().coerceAtLeast(28)
            val multiWord = line.text.trim().split(WHITESPACE_REGEX).count { it.isNotEmpty() } >= 2
            if (index == 0 && line.adaptiveWrap && multiWord && !compactBoard) {
                val configuredLines = style.text(line.role).lines.coerceIn(1, 2)
                val canTwo = (board || portrait || budget >= 78f * font) && configuredLines >= 1
                val (sp, linesUsed) = fitLineSpec(
                    line, baseSp, textW, if (canTwo) 2 else 1, allowShrink = true, minSp = 9.0f, style = style
                )
                Triple(line, sp, linesUsed)
            } else {
                val (sp, _) = fitLineSpec(line, baseSp, textW, 1, allowShrink = style.adaptation.text, minSp = 9f, style = style)
                Triple(line, sp, 1)
            }
        }
        fun fitTimerLine(line: Line): Triple<Line, Float, Int> {
            val cap = if (line == digits) minOf(size.textCap, if (compactBoard) 20f else size.textCap) else 14f
            val baseSp = minOf(size.textSize(line.role), cap).coerceAtLeast(9f)
            val widthDp = timerWidth.toInt().coerceAtLeast(1)
            val minSp = minOf(baseSp, 10f)
            val settings = style.text(line.role)
            val labelWrap = line.compactText != null && budget >= 138f * font && !compactBoard
            val fitsFull = lineWidthDp(line, settings, minSp, line.nativeDigits) <= widthDp
            val canWrapFull = labelWrap && estimateLines(typography.content(line.text, settings), settings,
                minSp, widthDp, 2) <= 2
            val display = if (!fitsFull && !canWrapFull && line.compactText != null) line.copy(text = line.compactText) else line
            val (fitSp, wrap) = fitLineSpec(display, baseSp, widthDp, if (canWrapFull && !fitsFull) 2 else 1,
                allowShrink = style.adaptation.text || line.element == WidgetElement.TIMER_CAPTION || line.nativeDigits,
                minSp = minSp, style = style)
            return Triple(display, fitSp, wrap)
        }
        val timerCaption = timing.firstOrNull { it.element == WidgetElement.TIMER_CAPTION }
        val digitRow = digits?.let(::fitTimerLine)
        val captionRow = timerCaption?.let(::fitTimerLine)
        fun computeSubjectHeight(items: List<Triple<Line, Float, Int>>) = items.sumOf { (line, sp, linesUsed) ->
            val icon = if (line.subject != null) size.iconSize(sp, small = compactBoard, tiny = false) else 0
            maxOf(icon.toFloat(), lineHeight(line, style, sp, (heroWidth.toInt() - if (icon > 0) icon + 5 else 0)
                .coerceAtLeast(1), linesUsed)).toDouble()
        }.toFloat()
        var subjectHeight = computeSubjectHeight(fittedSubjects)
        val headlineHeights = headerLines.map { (line, sp) -> lineHeight(line, style, sp, width, 1) }
        val headlineHeight = if (inlineHeading) headlineHeights.max() else headlineHeights.sum()
        val meter = if (showProgress && style.progress.mode != ProgressMode.PERCENT) {
            progressBitmap(style, fraction, width, palette, size)
        } else null
        val meterHeight = meter?.let { it.height * DisplayMetrics.DENSITY_DEFAULT.toFloat() / it.density } ?: 0f
        val meterTopPad = if (meter == null) 0 else if (compactBoard) 1 else maxOf(2, size.gap + 2)
        val meterBottomPad = if (meter == null) 0 else if (compactBoard) 1 else maxOf(2, size.gap)
        val breathingRoom = if (board && !compactBoard && style.adaptation.fillSpace && size.contentHeight >= 275f) size.gutter / 2 else 0
        val topGap = if (headerLines.isEmpty()) 0 else if (compactBoard) 1 else maxOf(2, size.gap + breathingRoom)
        val otherHeight = headlineHeight + meterHeight + meterTopPad + meterBottomPad + topGap
        fun timerHeight(lines: List<Triple<Line, Float, Int>>) = lines.sumOf { (line, sp, count) ->
            lineHeight(line, style, sp, timerWidth.toInt(), count).toDouble()
        }.toFloat()
        fun heroHeight(lines: List<Triple<Line, Float, Int>>) = timerHeight(lines).let { height ->
            if (split) maxOf(subjectHeight, height) else subjectHeight + height
        }
        val nextRow = following.firstOrNull { it.role == WidgetText.NEXT && it.text.isNotBlank() }
        val footerReserve = if (agenda.isNotEmpty()) 30f else nextRow?.let {
            val sp = size.textSize(it.role).coerceIn(9f, if (board) 18f else 14f)
            maxOf(lineHeight(it, style, sp, width, 1), if (it.subject != null) size.iconSize(sp, false, false).toFloat() else 0f)
        } ?: 0f
        val withCaption = listOfNotNull(captionRow, digitRow)
        val timerLines = if (captionRow == null || otherHeight + heroHeight(withCaption) + footerReserve + 4f <= budget) {
            withCaption
        } else {
            val short = timerCaption.compactText
            val folded = if (digits != null && short != null && split &&
                timerLabelFits(digits.text, short, style, timerWidth.toInt(), 10f)) {
                fitTimerLine(digits.copy(timerLabel = short, timerLabelGlow = timerCaption.glowTarget))
            } else digitRow
            listOfNotNull(folded)
        }
        var used = heroHeight(timerLines) + otherHeight
        if ((used > budget - 1f || (agenda.isNotEmpty() && used + 20f > budget)) &&
            ((fittedSubjects.firstOrNull()?.third ?: 1) > 1)
        ) {
            val first = fittedSubjects.first()
            val cap = minOf(size.textCap, if (compactBoard) 16f else size.textCap)
            val baseSp = minOf(size.textSize(first.first.role), cap).coerceAtLeast(8.5f)
            val iconDp = if (first.first.subject != null) size.iconSize(baseSp, small = compactBoard, tiny = false) else 0
            val textW = (heroWidth - (if (iconDp > 0) iconDp + 5 else 0)).toInt().coerceAtLeast(28)
            val (sp1, _) = fitLineSpec(first.first, baseSp, textW, 1, allowShrink = true, minSp = 9.0f, style = style)
            fittedSubjects = listOf(Triple(first.first, sp1, 1)) + fittedSubjects.drop(1)
            subjectHeight = computeSubjectHeight(fittedSubjects)
            used = heroHeight(timerLines) + otherHeight
        }
        if (used > budget - 1f || agenda.isNotEmpty() && used + 20f > budget) return false

        val panelLayout = when {
            portrait || !split -> R.layout.widget_adaptive_portrait
            wideSubjectSplit -> R.layout.widget_adaptive_panel_wide
            else -> R.layout.widget_adaptive_panel
        }
        val panel = RemoteViews(context.packageName, panelLayout)
        panel.setViewPadding(R.id.adaptive_header, 0, 0, 0, dp(topGap))
        if (portrait || !split) {
            panel.setViewPadding(R.id.adaptive_timer, 0, 0, 0, 0)
        } else {
            panel.setViewPadding(R.id.adaptive_timer, dp(if (split) size.gutter else 0), 0, 0, 0)
        }
        panel.setViewPadding(R.id.adaptive_meter, 0, dp(meterTopPad), 0, dp(meterBottomPad))
        panel.setViewVisibility(R.id.adaptive_subject, if (fittedSubjects.isEmpty()) View.GONE else View.VISIBLE)
        panel.setViewVisibility(R.id.adaptive_timer, if (timerLines.isEmpty()) View.GONE else View.VISIBLE)
        panel.setViewVisibility(R.id.adaptive_space_top, if (style.adaptation.fillSpace && agenda.isEmpty()) View.VISIBLE else View.GONE)
        panel.setViewVisibility(R.id.adaptive_space_bottom, if (style.adaptation.fillSpace && agenda.isEmpty()) View.VISIBLE else View.GONE)

        fun addLines(id: Int, lines: List<Triple<Line, Float, Int>>, colWidth: Int, alignEnd: Boolean = false) {
            lines.forEach { (line, sp, wrapLines) ->
                val alignment = if (alignEnd && style.typography[line.role] == null) WidgetAlign.END else style.text(line.role).align
                panel.addView(
                    id,
                    row(
                        line, style, palette, sp, colWidth, small = compactBoard, tiny = false,
                        lines = wrapLines, verticalBudget = budget, alignment = alignment,
                        dimensions = size, accentSubject = accentSubject, dynamicColor = dynamicColor,
                        compactGlow = !board || compactBoard
                    )
                )
            }
        }

        if (headingPair != null) {
            addLines(R.id.adaptive_header, listOf(Triple(headingPair, minOf(headerLines[0].second, headerLines[1].second), 1)), width)
        } else {
            addLines(R.id.adaptive_header, headerLines.map { Triple(it.first, it.second, 1) }, width)
        }
        addLines(R.id.adaptive_subject, fittedSubjects, heroWidth.roundToInt())
        addLines(R.id.adaptive_timer, timerLines, timerWidth.toInt().coerceAtLeast(1), alignEnd = split)
        meter?.let {
            panel.addView(
                R.id.adaptive_meter,
                imageRow(it, style.progress.align, fillWidth = style.progress.width == 100 && style.progress.mode != ProgressMode.CIRCLE)
            )
        }
        val remaining = budget - used - 2
        if (agenda.isNotEmpty()) {
            val ink = if (style.preset == WidgetPreset.LIQUID_GLASS) WidgetInk.BORDER else WidgetInk.DIVIDER
            val rule = surface(SurfaceKey(width, 1, 0, palette.value(ink), densityPct = densityPct,
                glow = shapeGlow(style.glow, GlowTarget.CONTOURS, palette, palette.value(ink))))
            val rulePadV = if (compactBoard) 1 else 2
            val headerDivider = RemoteViews(context.packageName, R.layout.widget_style_image_fill).apply {
                setImageViewBitmap(R.id.styled_image, rule)
                setViewPadding(R.id.styled_image, 0, dp(rulePadV), 0, dp(rulePadV))
            }
            panel.addView(R.id.adaptive_footer, headerDivider)
            val bodySp = size.textSize(WidgetText.NOTE).coerceIn(9.5f, 15.5f)
            val showIcons = WidgetField.ICON in style.fields && width >= 150 && agenda.any { it.subject != null }
            val tableIconDp = if (showIcons) size.agendaIconSize(bodySp, compactBoard) else 0
            val rowContentHeight = maxOf(tableIconDp.toFloat(), lineHeight(
                Line("Яр 09:00", WidgetText.NOTE, WidgetInk.SECONDARY), style, bodySp, width, 1
            ))
            val minPadding = if (compactBoard) 1 else 2
            val rowHeight = rowContentHeight + minPadding * 2
            val tableBudget = remaining - 1 - rulePadV * 2
            val overflowLine = Line(kind.text(R.string.widget_overflow, lessonCount), WidgetText.NOTE, WidgetInk.SECONDARY,
                event = agenda.first().event, glowTarget = GlowTarget.SECONDARY)
            val overflowSp = minOf(bodySp, 12.5f)
            val overflowHeight = lineHeight(overflowLine, style, overflowSp, width, 1)
            val fit = (tableBudget / rowHeight).toInt().coerceAtLeast(0)
            val count = if (fit >= lessonCount) minOf(fit, agenda.size)
                else ((tableBudget - overflowHeight) / rowHeight).toInt().coerceIn(0, agenda.size)
            if (count == 0) return false
            val overflow = count < lessonCount
            val selected = agenda.indexOfFirst { it.ink == WidgetInk.ACTIVE }.takeIf { it >= 0 }
                ?: agenda.indexOfFirst { it.ink == WidgetInk.FUTURE }.coerceAtLeast(0)
            val start = (selected - count / 2).coerceIn(0, agenda.size - count)
            val visibleAgenda = agenda.subList(start, start + count)
            val spare = tableBudget - count * rowHeight - if (overflow) overflowHeight else 0f
            val summaries = if (overflow) emptyList() else compactCells(block(WidgetBlock.STATS), style, size, width,
                setOf(WidgetElement.REMAINING))
            val footerLines = summaries.map { line ->
                val sp = minOf(overflowSp, size.textSize(line.role)).coerceAtLeast(9f)
                val h = maxOf(lineHeight(line, style, sp, width, 1),
                    line.trailing?.let { lineHeight(it, style, sp, width, 1) } ?: 0f)
                Triple(line, sp, h)
            }
            var spareForRows = spare
            val summaryGap = if (footerLines.isNotEmpty()) minOf(4, size.gap) else 0
            val selectedSummaries = buildList {
                for ((line, sp, h) in footerLines) {
                    val cost = h + if (isEmpty()) summaryGap else 0
                    if (cost > spareForRows) break
                    spareForRows -= cost
                    add(Triple(line, sp, 1))
                }
            }
            val showSummary = selectedSummaries.isNotEmpty()
            val extraForEach = spareForRows / count
            val twoLineContentHeight = maxOf(tableIconDp.toFloat(), lineHeight(
                Line("Яр\n09:00", WidgetText.NOTE, WidgetInk.SECONDARY), style, bodySp, width, 2
            ))
            val twoLineExtra = (twoLineContentHeight - rowContentHeight).coerceAtLeast(0f)
            val canWrapRow = !compactBoard && extraForEach >= twoLineExtra
            val extraPadding = if (style.adaptation.fillSpace) ((extraForEach -
                (if (canWrapRow) twoLineExtra else 0f)) / 2).toInt().coerceIn(0, if (size.contentHeight >= 275f) 12 else 5) else 0
            val padding = minPadding + extraPadding
            val sparseTall = style.adaptation.fillSpace && count <= 3 && size.contentHeight >= 252f
            if (sparseTall && count <= 2) panel.setViewVisibility(R.id.adaptive_space_top, View.VISIBLE)
            if (sparseTall) panel.setViewVisibility(R.id.adaptive_space_bottom, View.VISIBLE)
            panel.setViewVisibility(R.id.adaptive_space_tail, if (showSummary && sparseTall) View.VISIBLE else View.GONE)

            // Shared metrics across all rows so icons, numbers, subject names, rooms and times align crisply.
            val rowPadH = if (compactBoard) 4 else 5
            val showRooms = width >= 185f && visibleAgenda.any { !it.agenda?.room.isNullOrBlank() }

            val numSp = minOf(bodySp * .84f, 11.2f)

            val maxNumW = visibleAgenda.mapNotNull { it.agenda?.number?.takeIf(String::isNotBlank) }
                .maxOfOrNull { measureLineWidthDp(it, style.text(WidgetText.NOTE), numSp) } ?: 0f
            val numColDp = if (maxNumW > 0f) ceil(maxNumW + 3f).toInt().coerceIn(13, 26) else 0

            val timeSettings = style.text(WidgetText.TIME)
            val baseTimeSp = minOf(bodySp * .82f, 10.6f)

            val timeSp = if (visibleAgenda.any { !it.agenda?.time.isNullOrBlank() }) {
                var candidate = baseTimeSp
                val maxAllowedTimeCol = width * if (showRooms) .275f else .31f
                while (candidate > 8.0f) {
                    val maxW = visibleAgenda.maxOfOrNull {
                        measureLineWidthDp(it.agenda?.time.orEmpty(), timeSettings, candidate)
                    } ?: 0f
                    if (maxW + 3f <= maxAllowedTimeCol) break
                    candidate -= .5f
                }
                candidate
            } else baseTimeSp
            val maxTimeW = visibleAgenda.maxOfOrNull {
                measureLineWidthDp(it.agenda?.time.orEmpty(), timeSettings, timeSp)
            } ?: 0f

            val timeColDp = if (maxTimeW > 0f) ceil(maxTimeW + 3f).toInt().coerceAtLeast(30) else 0

            val roomSp = minOf(bodySp * .78f, 10.0f)
            val roomSettings = style.text(WidgetText.ROOM)

            val maxRoomW = if (showRooms) {
                visibleAgenda.mapNotNull { it.agenda?.room?.takeIf(String::isNotBlank) }
                    .maxOfOrNull { measureLineWidthDp(it, roomSettings, roomSp) } ?: 0f
            } else 0f
            val desiredRoomDp = if (maxRoomW > 0f) ceil(maxRoomW + 2f).toInt().coerceIn(12, 68) else 0

            val subjPadEnd = 4

            val iconColTotal = if (showIcons) tableIconDp + 5 else 0
            val numColTotal = if (numColDp > 0) numColDp + 3 else 0
            val subjectSettings = style.text(WidgetText.NOTE)
            val withoutRoom = width - rowPadH * 2 - iconColTotal - numColTotal - timeColDp - subjPadEnd
            val standardSubjects = visibleAgenda.mapNotNull { it.agenda?.subject?.trim()?.takeIf { s -> s.isNotBlank() && s.length <= 16 } }
            val hasLongOnlySubjects = standardSubjects.isEmpty() &&
                visibleAgenda.any { (it.agenda?.subject?.trim()?.length ?: 0) > 16 }
            val minSubjectWidth = standardSubjects.maxOfOrNull { measureLineWidthDp(it, subjectSettings, 9.5f) }
                ?.plus(1f)?.coerceAtMost(width * .50f) ?: 0f
            val minSubjectFloor = if (hasLongOnlySubjects) 56f else 42f
            val roomColDp = desiredRoomDp.takeIf { withoutRoom - it - 4 >= maxOf(minSubjectFloor, minSubjectWidth) } ?: 0
            val roomColTotal = if (roomColDp > 0) roomColDp + 4 else 0
            val subjectAvailDp = (withoutRoom - roomColTotal).coerceAtLeast(1)
            val commonWidthTarget = (subjectAvailDp * .97f).coerceAtLeast(1f)
            var uniformSubjectSp = minOf(bodySp, 12.2f)
            if (style.adaptation.text && standardSubjects.isNotEmpty()) {
                while (uniformSubjectSp > 9.4f) {
                    val fitsUniform = standardSubjects.all { title ->
                        val singleWord = !title.contains(' ')
                        val words = if (singleWord) listOf(title) else title.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                        val full = measureLineWidthDp(title, subjectSettings, uniformSubjectSp)
                        if (full <= commonWidthTarget) true
                        else if (canWrapRow && words.size >= 2) {
                            words.maxOf { measureLineWidthDp(it, subjectSettings, uniformSubjectSp) } <= commonWidthTarget &&
                                full <= commonWidthTarget * 1.8f
                        } else false
                    }
                    if (fitsUniform) break
                    uniformSubjectSp = (uniformSubjectSp - .4f).coerceAtLeast(9.4f)
                }
            }

            visibleAgenda.forEach { line ->
                panel.addView(
                    R.id.adaptive_footer,
                    agendaRow(
                        line = line,
                        style = style,
                        palette = palette,
                        dimensions = size,
                        rowPadH = rowPadH,
                        padding = padding,
                        showIcons = showIcons,
                        tableIconDp = tableIconDp,
                        numColDp = numColDp,
                        numSp = numSp,
                        subjectAvailDp = subjectAvailDp,
                        uniformSubjectSp = uniformSubjectSp,
                        canWrapRow = canWrapRow,
                        showRooms = showRooms && roomColDp > 0,
                        roomColDp = roomColDp,
                        roomSp = roomSp,
                        timeColDp = timeColDp,
                        timeSp = timeSp,
                        densityPct = densityPct,
                        accentSubject = accentSubject,
                        dynamicColor = dynamicColor
                    )
                )
            }
            if (showSummary) {
                panel.setViewPadding(R.id.adaptive_summary, 0, dp(summaryGap), 0, 0)
                addLines(R.id.adaptive_summary, selectedSummaries, width)
            }
            if (overflow) {
                addLines(R.id.adaptive_footer,
                    listOf(Triple(overflowLine.copy(text = kind.text(R.string.widget_overflow, lessonCount - count)), overflowSp, 1)), width)
            }
        } else {
            var left = remaining
            val selected = footer.mapNotNull { line ->
                val baseSp = minOf(size.textSize(line.role), if (board) 18f else 14f).coerceAtLeast(8.5f)
                val iconDp = if (line.subject != null) size.iconSize(baseSp, small = false, tiny = false) else 0

                val availW = ((if (line.trailing != null) cellWidths(line.split, width).first else width) -
                    (if (iconDp > 0) iconDp + 5 else 0)).coerceAtLeast(1)
                val (sp, _) = fitLineSpec(line, baseSp, availW, 1, allowShrink = style.adaptation.text, minSp = 9f, style = style)
                val cost = maxOf(iconDp.toFloat(), lineHeight(line, style, sp, availW, 1),
                    line.trailing?.let { lineHeight(it, style, sp, availW, 1) } ?: 0f)
                if (cost > left) null else Triple(line, sp, 1).also { left -= cost }
            }
            if (selected.isNotEmpty()) {
                val footerBottomPad = if (style.adaptation.fillSpace) 2 else maxOf(2, size.gap)
                val footerTopPad = if (style.adaptation.fillSpace) 0 else maxOf(2, size.gap)
                panel.setViewPadding(R.id.adaptive_footer, 0, dp(footerTopPad), 0, dp(footerBottomPad))
                if (style.adaptation.fillSpace) {
                    panel.setViewVisibility(R.id.adaptive_space_tail, View.VISIBLE)
                }
            }
            addLines(R.id.adaptive_footer, selected, width)
        }
        root.addView(R.id.styled_widget_stack, panel)
        return true
    }

    private fun agendaRow(
        line: Line, style: WidgetStyle, palette: WidgetPalette, dimensions: WidgetDimensions,
        rowPadH: Int, padding: Int,
        showIcons: Boolean, tableIconDp: Int,
        numColDp: Int, numSp: Float,
        subjectAvailDp: Int, uniformSubjectSp: Float, canWrapRow: Boolean,
        showRooms: Boolean, roomColDp: Int, roomSp: Float,
        timeColDp: Int, timeSp: Float,
        densityPct: Int,
        accentSubject: Int?, dynamicColor: Int?
    ): RemoteViews = RemoteViews(
        context.packageName,
        if (showRooms) R.layout.widget_agenda_entry else R.layout.widget_agenda_entry_no_room
    ).apply {
        val cells = requireNotNull(line.agenda)
        setViewPadding(R.id.agenda_entry_row, dp(rowPadH), dp(padding), dp(rowPadH), dp(padding))

        // Left circular subject icon
        val subjectEntity = line.subject
        if (showIcons && subjectEntity != null) {
            val sourceSubject = subjectColor(subjectEntity.color).toArgb()
            val iconOverride = when {
                WidgetInk.ICON in style.colors -> null
                style.icon.mono || style.preset == WidgetPreset.MONO -> palette.value(WidgetInk.PRIMARY) or Color.BLACK
                else -> sourceSubject
            }
            val tint = palette.value(WidgetInk.ICON, iconOverride, subjectOverride = sourceSubject)
            val bgColor = palette.value(WidgetInk.ICON_BACKGROUND, subjectOverride = sourceSubject)
            setImageViewBitmap(R.id.agenda_icon, badge(subjectEntity.icon, tableIconDp, tint, bgColor, style.icon.radius,
                shapeGlow(style.glow, GlowTarget.ICONS, palette, tint, sourceSubject)))
            setViewVisibility(R.id.agenda_icon, View.VISIBLE)
        } else if (showIcons) {
            setImageViewBitmap(R.id.agenda_icon, badge("custom", tableIconDp, Color.TRANSPARENT, Color.TRANSPARENT))
            setViewVisibility(R.id.agenda_icon, View.INVISIBLE)
        } else {
            setImageViewBitmap(R.id.agenda_icon, null)
            setViewVisibility(R.id.agenda_icon, View.GONE)
        }

        // Fixed-width lesson number column
        if (numColDp > 0 && !cells.number.isNullOrBlank()) {
            val numLine = line.copy(text = cells.number, role = WidgetText.NOTE, subject = null, event = null, glowTarget = GlowTarget.LESSON_NUMBER)
            val numFace = row(
                numLine, style, palette, numSp, numColDp, small = false, tiny = false, lines = 1,
                verticalBudget = dimensions.contentHeight, alignment = style.typography[numLine.role]?.align ?: WidgetAlign.START,
                dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
            )
            addView(R.id.agenda_number, numFace)
            addView(R.id.agenda_number, widthSpacer(numColDp, densityPct))
            setViewVisibility(R.id.agenda_number, View.VISIBLE)
        } else {
            setViewVisibility(R.id.agenda_number, View.GONE)
        }

        // Flexible center subject column (never steals space by embedding an icon here)
        val subjValue = cells.subject
        if (!subjValue.isNullOrBlank()) {
            val subjectInk = if (line.ink == WidgetInk.ACTIVE && WidgetInk.ACTIVE !in style.colors) WidgetInk.SUBJECT else line.ink
            val subjLine = line.copy(text = subjValue, role = WidgetText.NOTE, ink = subjectInk,
                subject = null, event = null, glowTarget = GlowTarget.AGENDA_SUBJECT)

            val availForText = subjectAvailDp.coerceAtLeast(1)
            val wordCount = subjValue.trim().split(WHITESPACE_REGEX).count { it.isNotEmpty() }
            val maxSubjLines = if (canWrapRow && wordCount >= 2) 2 else 1
            val (fittedSp, usedLines) = fitLineSpec(
                subjLine, uniformSubjectSp, availForText,
                maxLinesAllowed = maxSubjLines, allowShrink = style.adaptation.text,
                minSp = 9f, style = style
            )
            addView(
                R.id.agenda_subject,
                row(
                    subjLine, style, palette, fittedSp, subjectAvailDp, small = false, tiny = false, lines = usedLines,
                    verticalBudget = dimensions.contentHeight, alignment = style.typography[subjLine.role]?.align ?: WidgetAlign.START,
                    dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
                )
            )
            setViewVisibility(R.id.agenda_subject, View.VISIBLE)
        } else {
            setViewVisibility(R.id.agenda_subject, View.GONE)
        }

        // Optional right-aligned room column right before time
        if (showRooms) {
            val rmText = cells.room
            if (!rmText.isNullOrBlank()) {
                val roomInk = if (line.ink == WidgetInk.COMPLETED) line.ink else WidgetInk.ROOM
                val roomLine = line.copy(text = rmText, role = WidgetText.ROOM, ink = roomInk,
                    subject = null, event = null, glowTarget = GlowTarget.ROOM)
                val (fitRmSp, _) = fitLineSpec(roomLine, roomSp, roomColDp, 1, allowShrink = style.adaptation.text, minSp = 9f, style = style)
                val rmFace = row(
                    roomLine, style, palette, fitRmSp, roomColDp, small = false, tiny = false, lines = 1,
                    verticalBudget = dimensions.contentHeight, alignment = style.typography[roomLine.role]?.align ?: WidgetAlign.END,
                    dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
                )
                addView(R.id.agenda_room, rmFace)
                addView(R.id.agenda_room, widthSpacer(roomColDp, densityPct))
                setViewVisibility(R.id.agenda_room, View.VISIBLE)
            } else {
                addView(R.id.agenda_room, widthSpacer(roomColDp, densityPct))
                setViewVisibility(R.id.agenda_room, View.INVISIBLE)
            }
        }

        // Right-aligned time column anchored at the right edge
        if (timeColDp > 0 && cells.time.isNotBlank()) {
            val timeLine = line.copy(text = cells.time, role = WidgetText.TIME, subject = null, event = null, glowTarget = GlowTarget.LESSON_TIME)
            val timeFace = row(
                timeLine, style, palette, timeSp, timeColDp, small = false, tiny = false, lines = 1,
                verticalBudget = dimensions.contentHeight, alignment = style.typography[timeLine.role]?.align ?: WidgetAlign.END,
                dimensions = dimensions, accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
            )
            addView(R.id.agenda_time, timeFace)
            addView(R.id.agenda_time, widthSpacer(timeColDp, densityPct))
            setViewVisibility(R.id.agenda_time, View.VISIBLE)
        } else {
            setViewVisibility(R.id.agenda_time, View.GONE)
        }

        line.event?.let { setOnClickPendingIntent(R.id.agenda_entry, it) }
    }

    private fun widthSpacer(widthDp: Int, densityPct: Int): RemoteViews = RemoteViews(
        context.packageName,
        R.layout.widget_style_width_spacer
    ).apply {
        val densityScale = (densityPct / 100f).coerceIn(1f, 3f)
        val pxW = (widthDp * densityScale).roundToInt().coerceAtLeast(1)
        val key = SurfaceKey(widthDp, 0, 0, Color.TRANSPARENT, densityPct = densityPct)
        val bmp = synchronized(surfaces) {
            surfaces.get(key) ?: bitmap(pxW, 1).also {
                it.density = (DisplayMetrics.DENSITY_DEFAULT * densityScale).roundToInt().coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT)
                surfaces.put(key, it)
            }
        }
        setImageViewBitmap(R.id.styled_spacer, bmp)
    }

    private fun applyPositions(candidates: List<BlockCandidate>, style: WidgetStyle): List<BlockCandidate> {
        if (style.positions.isEmpty()) return candidates
        val moved = mutableMapOf<WidgetPosition, MutableList<BlockCandidate>>()
        val normal = candidates.mapNotNull { candidate ->
            if (candidate.block == WidgetBlock.PROGRESS) {
                val position = style.position(WidgetElement.PROGRESS)
                if (position == WidgetPosition.DEFAULT) return@mapNotNull candidate
                moved.getOrPut(position, ::mutableListOf).add(candidate)
                return@mapNotNull null
            }
            val grouped = candidate.lines.groupBy { it.element?.let(style::position) ?: WidgetPosition.DEFAULT }
            grouped.forEach { (position, lines) ->
                if (position != WidgetPosition.DEFAULT) {
                    moved.getOrPut(position, ::mutableListOf).add(candidate.copy(lines = lines))
                }
            }
            grouped[WidgetPosition.DEFAULT]?.let { candidate.copy(lines = it) }
        }
        // Keep the middle slots before the timetable so a long timetable cannot push them below the widget.
        val middle = normal.indexOfFirst { it.block in setOf(WidgetBlock.TABLE, WidgetBlock.STATS, WidgetBlock.EXTRAS) }
            .takeIf { it >= 0 } ?: (normal.size + 1) / 2
        return moved[WidgetPosition.TOP].orEmpty() + normal.take(middle) + moved[WidgetPosition.MIDDLE].orEmpty() +
            normal.drop(middle) + moved[WidgetPosition.BOTTOM].orEmpty()
    }

    private fun renderStrip(
        root: RemoteViews,
        blocks: Map<WidgetBlock, List<Line>>,
        style: WidgetStyle,
        palette: WidgetPalette,
        snapshot: WidgetSnapshot,
        state: DayStatus,
        title: String,
        fields: Set<WidgetField>,
        focus: TimedLesson?,
        taps: WidgetTaps,
        showProgress: Boolean,
        fraction: Float,
        width: Float,
        contentWidth: Int,
        verticalBudget: Float,
        dimensions: WidgetDimensions,
        tiny: Boolean,
        accentSubject: Int?,
        dynamicColor: Int?
    ) {
        val stripRow = RemoteViews(context.packageName, R.layout.widget_style_strip_row)
        stripRow.removeAllViews(R.id.styled_strip_start)
        stripRow.removeAllViews(R.id.styled_strip_end)

        val leftItems = buildList {
            if (WidgetField.AVERAGE in fields) {
                if (WidgetField.LABELS in fields) {
                    add(Line(copyText(R.string.widget_weekly_mean), WidgetText.TITLE, WidgetInk.ACCENT, glowTarget = GlowTarget.HEADERS))
                }
                add(
                    Line(
                        snapshot.weeklyMean?.let { score(it, snapshot.data.config.decimals) }
                            ?: copyText(R.string.widget_no_weekly_grades),
                        WidgetText.GRADE, WidgetInk.PRIMARY, event = taps.grades, priority = 100,
                        glowTarget = GlowTarget.CURRENT_SUBJECT
                    )
                )
            } else {
                val statusLine = blocks[WidgetBlock.HEADER].orEmpty().firstOrNull { it.role == WidgetText.TITLE }
                    ?: blocks[WidgetBlock.HEADER].orEmpty().firstOrNull()
                if (statusLine != null) add(statusLine)
                val subjectLine = blocks[WidgetBlock.CURRENT].orEmpty().firstOrNull()
                    ?: blocks[WidgetBlock.NEXT].orEmpty().firstOrNull()
                    ?: blocks[WidgetBlock.EXTRAS].orEmpty().firstOrNull()
                if (subjectLine != null) add(subjectLine)
            }
        }.filter { it.text.isNotBlank() || it.subject != null }

        val rightItems = buildList {
            val timerLines = blocks[WidgetBlock.TIMER].orEmpty()
            timerLines.firstOrNull { it.element == WidgetElement.TIMER }?.let(::add)
            timerLines.firstOrNull { it.element == WidgetElement.TIMER_CAPTION }?.let(::add)
            if (isEmpty() && WidgetField.SETTINGS in fields) {
                add(
                    Line(
                        copyText(R.string.widget_configure), WidgetText.NOTE, WidgetInk.ACCENT,
                        event = taps.edit, priority = 15, element = WidgetElement.SETTINGS, glowTarget = GlowTarget.SECONDARY
                    )
                )
            }
            if (size <= 2 && width >= 205f && focus != null && WidgetField.ROOM in fields) {
                snapshot.room(focus)?.let {
                    add(
                        Line(
                            app.schoolflow.domain.RoomFormat.formatRoomShort(it), WidgetText.ROOM, WidgetInk.ROOM,
                            priority = 60, glowTarget = GlowTarget.ROOM
                        )
                    )
                }
            }
        }.filter { it.text.isNotBlank() }

        val progressImg = if (showProgress && style.progress.mode != ProgressMode.PERCENT) {
            progressBitmap(style, fraction, contentWidth, palette, dimensions)
        } else null
        val progressHeight = progressImg?.let { it.height * DisplayMetrics.DENSITY_DEFAULT.toFloat() / it.density } ?: 0f
        val rowVerticalBudget = (verticalBudget - if (progressImg != null) progressHeight + 3f else 0f).coerceAtLeast(16f)

        val stripGapDp = 6
        val maxRightWidth = if (leftItems.isEmpty()) contentWidth.toFloat() else (contentWidth - stripGapDp) * .48f

        fun columnSp(count: Int, cap: Float): Float {
            val rows = count.coerceIn(1, 2)
            return ((rowVerticalBudget - 2f) / (rows * fontScale * 1.28f)).coerceIn(8.5f, cap)
        }

        val leftMaxSp = columnSp(leftItems.size, 15f)
        val rightMaxSp = columnSp(rightItems.size, 15f)

        var rightEstimatedWidth = 0f
        rightItems.take(2).forEach { line ->
            val baseSp = minOf(dimensions.textSize(line.role), rightMaxSp)
            val sp = fitLineSpec(line, baseSp, maxRightWidth.toInt(), 1, true, 9f, style).first
            val w = lineWidthDp(line, style.text(line.role), sp, line.nativeDigits)
            rightEstimatedWidth = maxOf(rightEstimatedWidth, w)
        }
        val rightAllocatedWidth = if (rightItems.isEmpty()) 0
        else (ceil(rightEstimatedWidth).toInt() + 2).coerceIn(24, maxRightWidth.toInt().coerceAtLeast(24))
        val leftWidth = if (rightItems.isEmpty()) contentWidth
        else (contentWidth - rightAllocatedWidth - stripGapDp).coerceAtLeast(24)

        var leftRoom = rowVerticalBudget
        val chosenLeft = if (leftItems.size == 2 && (leftMaxSp * fontScale * 2.56f > rowVerticalBudget)) {
            listOf(leftItems.maxBy { it.priority })
        } else leftItems.take(2)
        chosenLeft.forEach { line ->
            val baseSp = minOf(dimensions.textSize(line.role), leftMaxSp)
            val wordCount = line.text.trim().split(WHITESPACE_REGEX).count { it.isNotEmpty() }
            val allowWrap = chosenLeft.size == 1 && line.adaptiveWrap && wordCount >= 2 && rowVerticalBudget >= baseSp * fontScale * 2.4f
            val iconDp = if (line.subject != null) dimensions.iconSize(baseSp, small = true, tiny = tiny) else 0

            val textW = (leftWidth - (if (iconDp > 0) iconDp + 5 else 0)).coerceAtLeast(24)
            val (fitSp, lines) = fitLineSpec(line, baseSp, textW, if (allowWrap) 2 else 1, allowShrink = line.adaptiveWrap, minSp = 8.0f, style = style)
            val est = maxOf(iconDp.toFloat(), lineHeight(line, style, fitSp, textW, lines))
            if (est <= leftRoom + 1f || leftRoom == rowVerticalBudget) {
                stripRow.addView(
                    R.id.styled_strip_start,
                    row(
                        line, style, palette, fitSp, leftWidth, small = true, tiny = tiny, lines = lines,
                        verticalBudget = rowVerticalBudget, dimensions = dimensions,
                        accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
                    )
                )
                leftRoom -= est
            }
        }

        var rightRoom = rowVerticalBudget
        rightItems.take(2).forEach { line ->
            val baseSp = minOf(dimensions.textSize(line.role), rightMaxSp)
            val sp = fitLineSpec(line, baseSp, rightAllocatedWidth, 1, true, 9f, style).first
            val est = lineHeight(line, style, sp, rightAllocatedWidth, 1)
            if (est <= rightRoom + 1f || rightRoom == rowVerticalBudget) {
                stripRow.addView(
                    R.id.styled_strip_end,
                    compactEndRow(line, style, palette, sp, rightAllocatedWidth, accentSubject, dynamicColor, compactGlow = true)
                )
                rightRoom -= est
            }
        }

        if (chosenLeft.isEmpty() && rightItems.isEmpty()) {
            val fallback = Line(
                if (state.configured) title else copyText(R.string.widget_empty),
                WidgetText.SUBJECT, WidgetInk.PRIMARY, event = taps.setup.takeIf { !state.configured },
                glowTarget = GlowTarget.HEADERS
            )
            stripRow.addView(
                R.id.styled_strip_start,
                row(
                    fallback, style, palette, leftMaxSp, contentWidth, small = true,
                    tiny = true, lines = 1, verticalBudget = verticalBudget, dimensions = dimensions,
                    accentSubject = accentSubject, dynamicColor = dynamicColor, compactGlow = true
                )
            )
        }
        val room = minOf(leftRoom, rightRoom)
        val topInset = if (style.adaptation.fillSpace) (room / 2f).toInt().coerceIn(0, 6) else 0
        if (topInset > 0) {
            root.addView(R.id.styled_widget_stack, imageRow(
                surface(SurfaceKey(1, topInset, 0, Color.TRANSPARENT)), WidgetAlign.START
            ))
        }
        root.addView(R.id.styled_widget_stack, stripRow)
        if (progressImg != null && verticalBudget >= progressHeight + 14f) {
            root.addView(
                R.id.styled_widget_stack,
                imageRow(progressImg, style.progress.align, fillWidth = style.progress.width == 100 && style.progress.mode != ProgressMode.CIRCLE)
            )
        }
    }

    private fun resolveGlowArgb(
        glow: WidgetGlow,
        glowTarget: GlowTarget?,
        fgColor: Int,
        lineSubject: SubjectEntity?,
        palette: WidgetPalette,
        accentSubject: Int?,
        dynamicColor: Int?
    ): Int {
        if (glowTarget == null || !glow.hasTarget(glowTarget)) return Color.TRANSPARENT
        return when (glow.colorSource) {
            GlowColorSource.CUSTOM -> glow.color
            GlowColorSource.TEXT -> fgColor
            GlowColorSource.SUBJECT -> lineSubject?.let { subjectColor(it.color).toArgb() } ?: accentSubject ?: fgColor
            GlowColorSource.DYNAMIC_TIMER -> palette.value(WidgetInk.TIMER)
        }
    }

    private fun shapeGlow(
        glow: WidgetGlow, target: GlowTarget, palette: WidgetPalette, foreground: Int, subject: Int? = null
    ): ShapeGlow? {
        if (!glow.hasTarget(target) || glow.radius == 0) return null
        val tint = palette.glowTint(foreground, subject)
        val alpha = (Color.alpha(tint) * Color.alpha(foreground) / 255f *
            glow.intensity / 100f * glow.opacity / 100f * .60f).roundToInt()
        return if (alpha == 0) null else ShapeGlow((tint and 0x00FFFFFF) or (alpha shl 24), glow.radius * .36f)
    }

    private fun clockHalo(widthDp: Int, textHeight: Float, glow: ShapeGlow): Bitmap {
        val width = dp(widthDp).coerceAtLeast(1)
        val height = textHeight.roundToInt().coerceAtLeast(1)
        val key = ClockHaloKey(widthDp, height, glow.color, (glow.radius * 100f).roundToInt(), (paintDensity * 100f).roundToInt())
        synchronized(clockHalos) { clockHalos.get(key) }?.let { return it }
        val bleed = haloBleed.roundToInt()
        val spread = (glow.radius * paintDensity * 2f).coerceIn(1f, bleed.toFloat())
        val img = bitmap(width + bleed * 2, height + bleed * 2).apply {
            density = context.resources.displayMetrics.densityDpi
            val canvas = Canvas(this)
            canvas.translate(bleed + width / 2f, bleed + height / 2f)
            canvas.scale(width / 2f + spread, height / 2f + spread)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(0f, 0f, 1f, glow.color, glow.color and 0x00FFFFFF, Shader.TileMode.CLAMP)
            }
            canvas.drawCircle(0f, 0f, 1f, paint)
        }
        synchronized(clockHalos) { clockHalos.put(key, img) }
        return img
    }

    private fun RemoteViews.applyLineContent(
        line: Line, style: WidgetStyle, palette: WidgetPalette, textSp: Float, lines: Int,
        maxWidthDp: Int,
        alignment: WidgetAlign = style.text(line.role).align,
        accentSubject: Int? = null,
        dynamicColor: Int? = null,
        compactGlow: Boolean = false,
        maxHeightBudgetDp: Int = 220
    ) {
        if (line.timerLabel != null) {
            val label = line.copy(text = "${line.timerLabel}:", clockBase = null, nativeDigits = false,
                timerLabel = null, glowTarget = line.timerLabelGlow)
            val digits = line.copy(timerLabel = null)
            val labelSp = textSp * TIMER_LABEL_SCALE
            val digitsWidth = ceil(measureLineWidthDp(digits.text, style.text(digits.role), textSp, digits.nativeDigits)).toInt()
            val labelWidth = ceil(measureLineWidthDp(label.text, style.text(label.role), labelSp)).toInt()
            if (labelWidth + digitsWidth + TIMER_LABEL_GAP > maxWidthDp) {
                applyLineContent(digits, style, palette, textSp, lines, maxWidthDp, alignment, accentSubject,
                    dynamicColor, compactGlow, maxHeightBudgetDp)
                return
            }
            val pair = RemoteViews(context.packageName, R.layout.widget_style_inline_pair).apply {
                fun part(item: Line, sp: Float, width: Int) =
                    RemoteViews(context.packageName, R.layout.widget_style_compact_end).apply {
                        applyLineContent(item, style, palette, sp, 1, width.coerceAtLeast(1), WidgetAlign.START,
                            accentSubject, dynamicColor, compactGlow, maxHeightBudgetDp)
                    }
                setViewPadding(R.id.styled_inline_second, dp(TIMER_LABEL_GAP), 0, 0, 0)
                addView(R.id.styled_inline_first, part(label, labelSp, labelWidth))
                addView(R.id.styled_inline_second, part(digits, textSp, maxWidthDp - labelWidth - TIMER_LABEL_GAP))
            }
            addView(R.id.styled_face, alignFace(pair, alignment))
            return
        }
        val settings = style.text(line.role)
        val sourceSubject = line.subject?.let { subjectColor(it.color).toArgb() }
        val color = palette.value(line.ink, settings.color, settings.opacity, sourceSubject,
            temporalStatus = line.element == WidgetElement.STATUS)

        // Custom added visual elements (Icon / Divider / Rich Text block) & rich per-fragment typography
        val customItem = line.customItem
        if (customItem != null && customItem.type == WidgetCustomItemType.DIVIDER) {
            val divWidth = (maxWidthDp * customItem.widthPct / 100).coerceIn(12, maxWidthDp.coerceAtLeast(12))
            val divHeight = customItem.thicknessDp.coerceIn(1, 6)
            val divColor = WidgetRichTextRenderer.applyAlpha(
                customItem.color ?: palette.value(WidgetInk.DIVIDER),
                customItem.opacity,
                style.overallOpacity
            )
            val bmp = surface(SurfaceKey(divWidth, divHeight, divHeight / 2, divColor, densityPct = (paintDensity.coerceIn(1.5f, 3f) * 100).roundToInt()))
            val img = imageRow(bmp, customItem.align).apply {
                setViewPadding(R.id.styled_image, dp(customItem.paddingHorizontal), dp(customItem.paddingTop), dp(customItem.paddingHorizontal), dp(customItem.paddingBottom))
            }
            addView(R.id.styled_face, img)
            return
        }
        if (customItem != null && customItem.type == WidgetCustomItemType.ICON) {
            val iconPxSize = customItem.thicknessDp.coerceIn(14, 42)
            val tintColor = WidgetRichTextRenderer.applyAlpha(
                customItem.color ?: palette.value(WidgetInk.ACCENT),
                customItem.opacity,
                style.overallOpacity
            )
            val bmp = badge(customItem.iconKey, iconPxSize, tintColor, Color.TRANSPARENT, iconPxSize / 2, null, mono = customItem.color != null)
            val img = imageRow(bmp, customItem.align).apply {
                setViewPadding(R.id.styled_image, dp(customItem.paddingHorizontal), dp(customItem.paddingTop), dp(customItem.paddingHorizontal), dp(customItem.paddingBottom))
            }
            addView(R.id.styled_face, img)
            return
        }

        val richFragments = line.customFragments
        val effectiveRichStyle = if (customItem != null) {
            TextStyle(
                size = customItem.sizeSp,
                font = customItem.font,
                weight = customItem.weight,
                align = customItem.align,
                lines = 4,
                color = customItem.color,
                opacity = customItem.opacity,
                italic = customItem.italic,
                letterSpacing = customItem.letterSpacing,
                lineHeightPct = customItem.lineHeightPct,
                paddingTop = customItem.paddingTop,
                paddingBottom = customItem.paddingBottom,
                paddingHorizontal = customItem.paddingHorizontal,
                textCase = customItem.textCase,
                customFontOverride = true
            )
        } else {
            settings.copy(size = textSp.roundToInt().coerceIn(8, 44), align = alignment)
        }
        if (line.clockBase == null && (richFragments != null || WidgetRichTextRenderer.requiresRichCanvas(effectiveRichStyle))) {
            val frags = richFragments ?: listOf(
                WidgetStyledFragment(
                    text = line.text,
                    sizeSp = effectiveRichStyle.size,
                    font = effectiveRichStyle.font,
                    weight = effectiveRichStyle.weight,
                    italic = effectiveRichStyle.italic,
                    color = effectiveRichStyle.color,
                    opacity = effectiveRichStyle.opacity,
                    letterSpacing = effectiveRichStyle.letterSpacing,
                    textCase = effectiveRichStyle.effectiveCase
                )
            )
            val richBmp = WidgetRichTextRenderer.renderRichBitmap(
                context = context,
                fragments = frags,
                baseStyle = effectiveRichStyle,
                baseColor = color,
                overallOpacity = style.overallOpacity,
                maxWidthDp = maxWidthDp.coerceAtLeast(16),
                maxHeightDp = (lines * effectiveRichStyle.size * 2.2f).roundToInt().coerceIn(22, 220)
                    .coerceAtMost(maxHeightBudgetDp.coerceAtLeast(22)),
                maxLines = if (customItem != null) maxOf(lines, effectiveRichStyle.lines) else lines.coerceAtLeast(1),
                density = paintDensity,
                fontScale = fontScale,
                allowShrink = style.adaptation.text
            )
            if (richBmp != null) {
                val img = imageRow(richBmp, effectiveRichStyle.align).apply {
                    setContentDescription(R.id.styled_image, line.text)
                }
                addView(R.id.styled_face, img)
                line.event?.let { setOnClickPendingIntent(R.id.styled_line, it) }
                return
            }
        }
        val value = typography.content(line.text, settings)
        val styled = SpannableString(value)
        if (lines > 1 && styled.isNotEmpty() && alignment != WidgetAlign.START) {
            val paragraph = if (alignment == WidgetAlign.CENTER) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_OPPOSITE
            styled.setSpan(AlignmentSpan.Standard(paragraph), 0, styled.length, Spanned.SPAN_PARAGRAPH)
        }
        val id = if (line.clockBase == null) R.id.styled_text else R.id.styled_clock
        val glow = style.glow
        val face = RemoteViews(context.packageName, settings.faceLayout).apply {
            setViewVisibility(id, View.VISIBLE)
            setInt(id, "setMaxWidth", dp(maxWidthDp).coerceAtLeast(1))
            setTextColor(id, color)
            setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, textSp)
            if (line.clockBase != null) {
                setViewVisibility(R.id.styled_text, View.GONE)
                setViewVisibility(R.id.styled_halo_image, View.GONE)
                val liveGlow = line.glowTarget?.let { shapeGlow(glow, it, palette, color, sourceSubject) }
                if (liveGlow != null) {
                    val width = ceil(measureLineWidthDp(line.text, settings, textSp, clock = true)).toInt()
                        .coerceIn(1, maxWidthDp.coerceAtLeast(1))
                    val metrics = typography.paint(settings, textSp).fontMetrics
                    val halo = clockHalo(width, metrics.descent - metrics.ascent, liveGlow)
                    setImageViewBitmap(R.id.styled_clock_halo, halo)
                    setViewVisibility(R.id.styled_clock_halo, View.VISIBLE)
                }
                setChronometerCountDown(id, true)
                setChronometer(id, line.clockBase, null, true)
            } else {
                setViewVisibility(R.id.styled_clock, View.GONE)
                setViewVisibility(R.id.styled_clock_halo, View.GONE)
                setInt(id, "setMaxLines", lines)
                setTextViewText(id, styled)
                var baked = false
                if (glow.enabled && glow.radius > 0 && glow.intensity > 0 && glow.opacity > 0 && value.isNotBlank()) {
                    val tint = resolveGlowArgb(glow, line.glowTarget, color, line.subject, palette, accentSubject, dynamicColor)
                    val maskTint = (tint and 0x00FFFFFF) or
                        ((Color.alpha(tint) * Color.alpha(color) / 255f).roundToInt() shl 24)
                    if (Color.alpha(maskTint) > 0) {
                        val blurDp = glow.radius * (if (compactGlow) 2.8f else 5f) / 12f
                        haloBitmap(styled, settings, textSp, maxWidthDp, lines, alignment, maskTint, color,
                            blurDp, glow.intensity, glow.opacity)?.let { image ->
                            setImageViewBitmap(R.id.styled_halo_image, image)
                            setViewVisibility(R.id.styled_halo_image, View.VISIBLE)
                            // The bitmap already contains the text at this exact origin. Make only
                            // the paint of the native view transparent; it still measures and stays
                            // accessible to screen readers.
                            setTextColor(id, Color.TRANSPARENT)
                            baked = true
                        }
                    }
                }
                if (!baked) {
                    setViewVisibility(R.id.styled_halo_image, View.GONE)
                    setTextColor(id, color)
                }
            }
        }
        addView(R.id.styled_face, alignFace(face, alignment))
        line.event?.let { setOnClickPendingIntent(R.id.styled_line, it) }
    }

    private fun alignFace(face: RemoteViews, alignment: WidgetAlign): RemoteViews {
        val layout = when (alignment) {
            WidgetAlign.START -> return face
            WidgetAlign.CENTER -> R.layout.widget_alignment_center
            WidgetAlign.END -> R.layout.widget_alignment_end
        }
        return RemoteViews(context.packageName, layout).apply { addView(R.id.styled_alignment, face) }
    }

    private fun compactEndRow(
        line: Line, style: WidgetStyle, palette: WidgetPalette, textSp: Float, maxWidthDp: Int,
        accentSubject: Int? = null, dynamicColor: Int? = null, compactGlow: Boolean = false
    ): RemoteViews = RemoteViews(context.packageName, R.layout.widget_style_compact_end).apply {
        applyLineContent(
            line, style, palette, textSp, lines = 1, maxWidthDp = maxWidthDp,
            alignment = WidgetAlign.END, accentSubject = accentSubject,
            dynamicColor = dynamicColor, compactGlow = compactGlow
        )
    }

    private fun row(
        line: Line, style: WidgetStyle, palette: WidgetPalette, textSp: Float,
        rowWidthDp: Int, small: Boolean, tiny: Boolean, lines: Int, verticalBudget: Float,
        alignment: WidgetAlign = style.text(line.role).align,
        dimensions: WidgetDimensions? = null,
        iconSizeOverride: Int? = null,
        accentSubject: Int? = null,
        dynamicColor: Int? = null,
        compactGlow: Boolean = false
    ): RemoteViews {
        line.trailing?.let { right ->
            val (leftWidth, endWidth) = cellWidths(line.split, rowWidthDp)
            val rightSp = fitLineSpec(right, textSp, endWidth, 1, style.adaptation.text, 9f, style).first
            return RemoteViews(context.packageName, line.split.layout).apply {
                setViewPadding(R.id.styled_split_end, dp(columnGap), 0, 0, 0)
                addView(R.id.styled_split_start, row(line.copy(trailing = null), style, palette, textSp,
                    leftWidth, small, tiny, lines, verticalBudget, alignment, dimensions, iconSizeOverride,
                    accentSubject, dynamicColor, compactGlow))
                val endAlign = if (style.adaptation.fillSpace && style.text(right.role).align == WidgetAlign.START)
                    WidgetAlign.END else style.text(right.role).align
                addView(R.id.styled_split_end, row(right, style, palette, rightSp, endWidth, small, tiny, 1,
                    verticalBudget, endAlign, dimensions, accentSubject = accentSubject,
                    dynamicColor = dynamicColor, compactGlow = compactGlow))
            }
        }
        val second = line.inlineSecond
        if (second != null && line.subject == null) {
            val firstSolo = line.copy(inlineSecond = null)
            val secondSolo = line.copy(text = second.text, role = second.role, ink = second.ink, glowTarget = second.glowTarget, inlineSecond = null)
            val desiredFirst = ceil(measureLineWidthDp(line.text, style.text(line.role), textSp)).toInt().coerceAtLeast(1)
            val desiredSecond = ceil(measureLineWidthDp(second.text, style.text(second.role), textSp)).toInt().coerceAtLeast(1)
            val minFirst = minOf(desiredFirst, (rowWidthDp * 0.45f).toInt().coerceAtLeast(24))
            val secondWidth = desiredSecond.coerceIn(1, (rowWidthDp - minFirst).coerceAtLeast(1))
            val firstWidth = desiredFirst.coerceIn(minFirst, (rowWidthDp - secondWidth).coerceAtLeast(1))
            val rowBudgetDp = verticalBudget.toInt().coerceAtLeast(22)
            val pair = RemoteViews(context.packageName, R.layout.widget_style_inline_pair).apply {
                val firstPart = RemoteViews(context.packageName, R.layout.widget_style_compact_end).apply {
                    applyLineContent(
                        firstSolo, style, palette, textSp, 1, firstWidth,
                        WidgetAlign.START, accentSubject, dynamicColor, compactGlow, rowBudgetDp
                    )
                }
                val secondPart = RemoteViews(context.packageName, R.layout.widget_style_compact_end).apply {
                    applyLineContent(
                        secondSolo, style, palette, textSp, 1, (rowWidthDp - firstWidth).coerceAtLeast(1),
                        WidgetAlign.START, accentSubject, dynamicColor, compactGlow, rowBudgetDp
                    )
                }
                addView(R.id.styled_inline_first, firstPart)
                addView(R.id.styled_inline_second, secondPart)
                line.event?.let { setOnClickPendingIntent(R.id.styled_inline_pair, it) }
            }
            val slot = when (alignment) {
                WidgetAlign.START -> return pair
                WidgetAlign.CENTER -> R.layout.widget_alignment_center
                WidgetAlign.END -> R.layout.widget_alignment_end
            }
            return RemoteViews(context.packageName, slot).apply { addView(R.id.styled_alignment, pair) }
        }
        val sourceSubject = line.subject?.let { subjectColor(it.color).toArgb() }
        val iconSize = if (line.subject != null) {
            iconSizeOverride ?: dimensions?.iconSize(textSp, small, tiny)
            ?: minOf(style.icon.size, (verticalBudget * if (small || tiny) .34f else .42f).roundToInt()).coerceAtLeast(8)
        } else 0
        val subject = line.subject
        val image = subject?.let {
            val iconOverride = when {
                WidgetInk.ICON in style.colors -> null
                style.icon.mono || style.preset == WidgetPreset.MONO -> palette.value(WidgetInk.PRIMARY) or Color.BLACK
                else -> sourceSubject
            }
            val tint = palette.value(WidgetInk.ICON, iconOverride, subjectOverride = sourceSubject)
            val background = palette.value(WidgetInk.ICON_BACKGROUND, subjectOverride = sourceSubject)
            badge(it.icon, iconSize, tint, background, style.icon.radius,
                shapeGlow(style.glow, GlowTarget.ICONS, palette, tint, sourceSubject),
                mono = style.icon.mono || style.preset == WidgetPreset.MONO || WidgetInk.ICON in style.colors)
        }
        if (image != null && line.text.isBlank() && style.icon.align == WidgetAlign.CENTER) {
            return imageRow(image, WidgetAlign.CENTER).apply {
                line.event?.let { setOnClickPendingIntent(R.id.styled_image, it) }
            }
        }
        val textColWidth = (rowWidthDp - if (iconSize > 0) iconSize + 5 else 0).coerceAtLeast(22)
        return RemoteViews(context.packageName, R.layout.widget_style_line).apply {
            applyLineContent(line, style, palette, textSp, lines, textColWidth, alignment,
                accentSubject, dynamicColor, compactGlow, verticalBudget.toInt().coerceAtLeast(22))
            val iconId = if (style.icon.align == WidgetAlign.END) R.id.styled_icon_end else R.id.styled_icon_start
            setViewVisibility(R.id.styled_icon_start, View.GONE)
            setViewVisibility(R.id.styled_icon_end, View.GONE)
            setImageViewBitmap(R.id.styled_icon_start, null)
            setImageViewBitmap(R.id.styled_icon_end, null)
            if (image != null) {
                setImageViewBitmap(iconId, image)
                setViewVisibility(iconId, View.VISIBLE)
            }
        }
    }

    private val columnGap = 8
    private fun cellWidths(split: CellSplit, width: Int): Pair<Int, Int> {
        val left = (width * split.leftShare).toInt().coerceAtLeast(1)
        return left to (width - left - columnGap).coerceAtLeast(1)
    }

    private fun compactCells(
        lines: List<Line>, style: WidgetStyle, size: WidgetDimensions, width: Int, movable: Set<WidgetElement>
    ): List<Line> {
        if (width < (if (style.adaptation.fillSpace) 108 else 138) || movable.any { style.position(it) != WidgetPosition.DEFAULT }) {
            return lines
        }
        fun requiredWidth(line: Line): Float {
            val sp = size.textSize(line.role).coerceIn(9f, size.textCap.coerceAtLeast(9f))
            val candidate = if (style.adaptation.text) minOf(sp, maxOf(10f, sp * .75f)) else sp
            val settings = style.text(line.role)
            return lineWidthDp(line, settings, candidate, line.nativeDigits) + (line.inlineSecond?.let {
                measureLineWidthDp(it.text, style.text(it.role), candidate)
            } ?: 0f)
        }
        return buildList {
            var index = 0
            while (index < lines.size) {
                val first = lines[index++]
                val second = lines.getOrNull(index)
                val split = second?.takeIf { it.subject == null && first.subject == null }?.let {
                    val left = requiredWidth(first)
                    val right = requiredWidth(second)
                    CellSplit.entries.firstOrNull { candidate ->
                        val (leftCell, rightCell) = cellWidths(candidate, width)
                        left <= leftCell && right <= rightCell
                    }
                }
                if (split != null) {
                    add(first.copy(trailing = second, split = split, priority = maxOf(first.priority, checkNotNull(second).priority)))
                    index++
                } else add(first)
            }
        }
    }

    private fun lineHeight(line: Line, style: WidgetStyle, sp: Float, width: Int, lines: Int): Float {
        line.customItem?.let { item ->
            return when (item.type) {
                WidgetCustomItemType.DIVIDER -> (item.thicknessDp.coerceIn(1, 6) + item.paddingTop + item.paddingBottom + 2).toFloat()
                WidgetCustomItemType.ICON -> (item.thicknessDp.coerceIn(14, 42) + item.paddingTop + item.paddingBottom + 2).toFloat()
                WidgetCustomItemType.TEXT -> {
                    val maxFragSp = item.fragments.mapNotNull { it.sizeSp }.maxOrNull()?.toFloat() ?: item.sizeSp.toFloat()
                    val effectiveSp = maxOf(item.sizeSp.toFloat(), maxFragSp)
                    val mult = item.lineHeightPct.coerceIn(80, 180) / 100f
                    val paint = typography.paint(TextStyle(effectiveSp.roundToInt().coerceIn(8, 44), font = item.font, weight = item.weight), effectiveSp)
                    val base = typography.asDp(typography.layout(line.text.ifBlank { "A" }, paint, (width - item.paddingHorizontal * 2).coerceAtLeast(16), lines, ellipsize = true).height.toFloat())
                    base * mult + item.paddingTop + item.paddingBottom + 3f
                }
            }
        }
        fun height(text: String, role: WidgetText): Float {
            val settings = style.text(role)
            val maxFragSp = line.customFragments?.mapNotNull { it.sizeSp }?.maxOrNull()?.toFloat()
            val measureSp = if (maxFragSp != null) maxOf(sp, maxFragSp) else sp
            val value = typography.content(text, settings)
            val paint = typography.paint(settings, measureSp, clock = line.nativeDigits)
            if (value.isBlank()) return 0f
            val base = typography.asDp(typography.layout(value, paint, (width - settings.paddingHorizontal * 2).coerceAtLeast(12), lines, ellipsize = true).height.toFloat())
            val mult = settings.lineHeightPct.coerceIn(80, 180) / 100f
            return base * mult + settings.paddingTop + settings.paddingBottom
        }
        return maxOf(height(line.text, line.role), line.inlineSecond?.let { height(it.text, it.role) } ?: 0f)
    }

    private fun measureLineWidthDp(text: String, settings: TextStyle, sp: Float, clock: Boolean = false): Float =
        typography.width(typography.content(text, settings), typography.paint(settings, sp, clock))

    private fun timerLabelWidthDp(label: String?, settings: TextStyle, sp: Float): Float =
        if (label.isNullOrBlank()) 0f
        else measureLineWidthDp("$label:", settings, sp * TIMER_LABEL_SCALE) + TIMER_LABEL_GAP

    private fun timerLabelFits(digits: String, label: String, style: WidgetStyle, widthDp: Int, sp: Float): Boolean {
        val settings = style.text(WidgetText.TIMER)
        val needed = measureLineWidthDp(digits, settings, sp, clock = true) +
            timerLabelWidthDp(label, settings, sp)
        return needed <= widthDp * .96f
    }

    private fun lineWidthDp(line: Line, settings: TextStyle, sp: Float, clock: Boolean): Float =
        measureLineWidthDp(line.text, settings, sp, clock) + timerLabelWidthDp(line.timerLabel, settings, sp)

    private fun fitLineSpec(
        line: Line, baseSp: Float, textWidthDp: Int, maxLinesAllowed: Int,
        allowShrink: Boolean, minSp: Float, style: WidgetStyle
    ): Pair<Float, Int> {
        val effectiveMin = minOf(minSp, baseSp)
        val settings = style.text(line.role)
        val value = typography.content(line.text, settings)
        if (value.isBlank()) return baseSp to 1
        val paint = typography.paint(settings, baseSp, clock = line.nativeDigits)
        val safeTargetW = (textWidthDp * .96f).coerceAtLeast(1f)
        val fullW = typography.width(value, paint) + timerLabelWidthDp(line.timerLabel, settings, baseSp) +
            (line.inlineSecond?.let {
                measureLineWidthDp(it.text, style.text(it.role), baseSp)
            } ?: 0f)
        if (fullW <= safeTargetW) return baseSp to 1

        val words = value.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val longestWordW = words.maxOfOrNull { paint.measureText(it) / paintDensity } ?: fullW

        if (maxLinesAllowed >= 2 && words.size >= 2) {
            if (longestWordW <= safeTargetW && estimateLines(value, settings, baseSp, textWidthDp, 2) <= 2) {
                return baseSp to 2
            }
            if (allowShrink) {
                var candidateSp = baseSp
                while (candidateSp > effectiveMin) {
                    candidateSp = (candidateSp - .5f).coerceAtLeast(effectiveMin)
                    paint.textSize = typography.sizePx(candidateSp)
                    val wordW = words.maxOfOrNull { paint.measureText(it) / paintDensity } ?: fullW
                    if (wordW <= safeTargetW && estimateLines(value, settings, candidateSp, textWidthDp, 2) <= 2) {
                        return candidateSp to 2
                    }
                }
                return effectiveMin to maxLinesAllowed
            }
            return baseSp to estimateLines(value, settings, baseSp, textWidthDp, maxLinesAllowed).coerceAtMost(maxLinesAllowed)
        }

        if (allowShrink) {
            val ratio = (safeTargetW / fullW.coerceAtLeast(1f)) * .97f
            val shrunk = (baseSp * ratio).coerceIn(effectiveMin, baseSp)
            paint.textSize = typography.sizePx(shrunk)
            val newFullW = paint.measureText(value) / paintDensity +
                timerLabelWidthDp(line.timerLabel, settings, shrunk)
            if (newFullW <= safeTargetW || maxLinesAllowed == 1 || words.size <= 1) {
                return shrunk to 1
            }
        }

        val linesNeeded = if (maxLinesAllowed >= 2 && words.size >= 2)
            estimateLines(value, settings, baseSp, textWidthDp, maxLinesAllowed).coerceAtMost(maxLinesAllowed) else 1
        return (if (allowShrink && words.size <= 1) effectiveMin else baseSp) to linesNeeded
    }

    private fun estimateLines(text: String, style: TextStyle, sp: Float, widthDp: Int, maxLines: Int): Int {
        if (text.isBlank() || maxLines <= 1) return 1
        return typography.layout(text, typography.paint(style, sp), widthDp, maxLines + 1, ellipsize = false).lineCount
    }

    private fun haloBitmap(
        text: CharSequence, settings: TextStyle, textSp: Float, maxWidthDp: Int, maxLines: Int,
        alignment: WidgetAlign, tint: Int, textColor: Int, blurDp: Float, intensity: Int, opacity: Int
    ): Bitmap? {
        val alpha = (Color.alpha(tint) * intensity / 100f * opacity / 100f).roundToInt()
        if (alpha == 0) return null
        val paint = typography.paint(settings, textSp)
        val bleed = haloBleed
        val bleedPx = ceil(bleed).toInt()
        val blurPx = blurDp * paintDensity
        val key = HaloKey(text.toString(), settings.font, settings.weight, (paint.textSize * 100).roundToInt(),
            dp(maxWidthDp), maxLines, alignment, tint, textColor, (blurPx * 100).roundToInt(),
            intensity, opacity, bleedPx)
        synchronized(halos) { halos.get(key) }?.let { return it }
        // StaticLayout copies the paint, so the color must be set before the layout is built.
        // The glow is a stroke centred on the glyph contours, not a blurred filled copy of the
        // text. The fill is drawn on top of its inner half, leaving a symmetrical outer contour.
        val textPaint = typography.paint(settings, textSp)
        textPaint.color = textColor
        val textLayout = typography.layout(text, textPaint, maxWidthDp, maxLines, ellipsize = true)
        paint.color = (tint and 0x00FFFFFF) or (alpha shl 24)
        // 55% of the radius is the visible tube; the rest is the soft outer falloff.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (blurPx * 0.55f).coerceAtLeast(1f)
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.maskFilter = BlurMaskFilter(blurPx * 0.85f, BlurMaskFilter.Blur.NORMAL)
        val glowLayout = typography.layout(text, paint, maxWidthDp, maxLines, ellipsize = true,
            widthPx = textLayout.width)
        val layoutWidth = textLayout.width
        val layoutHeight = textLayout.height.coerceAtLeast(1)
        val image = bitmap(layoutWidth + bleedPx * 2, layoutHeight + bleedPx * 2)
        image.density = context.resources.displayMetrics.densityDpi
        val canvas = Canvas(image)
        // Both passes use the same glyph geometry and one origin. The fill is baked into the same
        // bitmap as the contour, so neither can drift relative to the other.
        canvas.translate(bleed, bleed)
        glowLayout.draw(canvas)
        textLayout.draw(canvas)
        synchronized(halos) { halos.put(key, image) }
        return image
    }

    private fun dp(value: Int) = (value * paintDensity).roundToInt()

    private fun imageRow(image: Bitmap, align: WidgetAlign, fillWidth: Boolean = false) = RemoteViews(
        context.packageName,
        when {
            fillWidth -> R.layout.widget_style_image_fill
            align == WidgetAlign.START -> R.layout.widget_style_image
            align == WidgetAlign.CENTER -> R.layout.widget_style_image_center
            else -> R.layout.widget_style_image_end
        }
    ).apply { setImageViewBitmap(R.id.styled_image, image) }

    private fun surface(key: SurfaceKey): Bitmap = synchronized(surfaces) {
        surfaces.get(key)?.let { return@synchronized it }
        val densityScale = (key.densityPct / 100f).coerceIn(1f, 3f)
        val scale = min(densityScale, 384f / maxOf(key.width, key.height).coerceAtLeast(1))
        val image = bitmap((key.width * scale).roundToInt(), (key.height * scale).roundToInt())
        image.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt().coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT)
        val canvas = Canvas(image)
        canvas.scale(scale, scale)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val inset = key.shadow.toFloat().coerceAtMost(min(key.width, key.height) / 4f)
        val stroke = key.stroke.coerceAtMost(min(key.width, key.height) / 6)
        val halfStroke = stroke / 2f
        val bounds = RectF(
            inset + halfStroke, inset * 0.65f + halfStroke,
            key.width - inset - halfStroke, key.height - inset * 1.15f - halfStroke
        )
        val radius = key.radius.toFloat().coerceAtMost(min(bounds.width(), bounds.height()) / 2f).coerceAtLeast(0f)

        if (inset > 0 && Color.alpha(key.shade) > 0) {
            paint.setShadowLayer(inset, 0f, inset / 2f, key.shade)
        }
        val grad = key.gradient
        if (grad != null && grad.enabled && key.bgAlpha > 0 && bounds.width() > 1f && bounds.height() > 1f) {
            val rad = Math.toRadians(grad.angle.toDouble())
            val dx = kotlin.math.cos(rad).toFloat()
            val dy = kotlin.math.sin(rad).toFloat()
            val cx = bounds.centerX()
            val cy = bounds.centerY()
            val halfW = bounds.width() / 2f
            val halfH = bounds.height() / 2f
            fun withBgAlpha(c: Int): Int {
                val a = ((Color.alpha(c) * key.bgAlpha) / 255f).roundToInt().coerceIn(0, 255)
                return Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
            }
            val colorsArr = if (grad.midColor != null) {
                intArrayOf(withBgAlpha(grad.startColor), withBgAlpha(grad.midColor), withBgAlpha(grad.endColor))
            } else {
                intArrayOf(withBgAlpha(grad.startColor), withBgAlpha(grad.endColor))
            }
            paint.shader = LinearGradient(
                cx - dx * halfW, cy - dy * halfH,
                cx + dx * halfW, cy + dy * halfH,
                colorsArr, null, Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(bounds, radius, radius, paint)
            paint.shader = null
        } else {
            paint.color = key.fill
            canvas.drawRoundRect(bounds, radius, radius, paint)
        }
        paint.clearShadowLayer()

        if (key.glass && (Color.alpha(key.fill) > 0 || (grad != null && grad.enabled && key.bgAlpha > 0)) && bounds.width() > 4f && bounds.height() > 4f) {
            val clipPath = Path().apply { addRoundRect(bounds, radius, radius, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)
            val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    bounds.left, bounds.top, bounds.right, bounds.bottom,
                    intArrayOf(0x28FFFFFF, 0x06FFFFFF, 0x14FFFFFF),
                    floatArrayOf(0f, .52f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(bounds, sheen)
            val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    bounds.left, bounds.top, bounds.left, bounds.top + minOf(12f, bounds.height() * .25f),
                    intArrayOf(0x36FFFFFF, 0x00FFFFFF),
                    null,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(bounds.left, bounds.top, bounds.right, bounds.top + minOf(12f, bounds.height() * .25f), rim)
            canvas.restore()
        }

        if (stroke > 0 && Color.alpha(key.border) > 0) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke.toFloat()
            paint.color = key.border
            canvas.drawRoundRect(bounds, radius, radius, paint)
        }
        key.glow?.let { glow ->
            paint.color = glow.color
            if (stroke > 0) {
                val blur = minOf(glow.radius, bounds.width() / 8f, bounds.height() / 8f)
                if (blur > 0f) {
                    val inner = RectF(bounds).apply { inset(blur, blur) }
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = maxOf(1f, stroke * .75f)
                    paint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
                    val innerRadius = (radius - blur).coerceAtLeast(0f)
                    canvas.drawRoundRect(inner, innerRadius, innerRadius, paint)
                }
            } else {
                paint.shader = LinearGradient(bounds.left, 0f, bounds.right, 0f,
                    intArrayOf(glow.color and 0x00FFFFFF, glow.color, glow.color and 0x00FFFFFF),
                    null, Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, paint)
            }
        }
        surfaces.put(key, image)
        image
    }

    private fun badge(
        id: String, size: Int, color: Int, background: Int, radius: Int = 21, glow: ShapeGlow? = null, mono: Boolean = false
    ): Bitmap = synchronized(badges) {
        val densityScale = maxOf(paintDensity, 2.5f).coerceIn(2f, 3.5f)
        val key = BadgeKey(id, size, color, background, (densityScale * 100).roundToInt(), radius, glow, mono)
        badges.get(key)?.let { return@synchronized it }
        val px = (size * densityScale).roundToInt().coerceAtLeast(8)
        val image = bitmap(px, px)
        image.density = (DisplayMetrics.DENSITY_DEFAULT * densityScale).roundToInt()
        val canvas = Canvas(image)
        val radiusPx = minOf(radius * densityScale, px / 2f)
        canvas.drawRoundRect(0f, 0f, px.toFloat(), px.toFloat(), radiusPx, radiusPx,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = background })
        context.getDrawable(app.schoolflow.ui.SubjectIconRegistry.resolve(id))?.mutate()?.let { drawable ->
            val symbolPx = (px * app.schoolflow.ui.SubjectIconRegistry.SYMBOL_SCALE_IN_CONTAINER).roundToInt().coerceAtLeast(6)
            val left = (px - symbolPx) / 2
            val top = (px - symbolPx) / 2
            drawable.setBounds(left, top, left + symbolPx, top + symbolPx)
            val keepMulticolor = !mono && app.schoolflow.ui.SubjectIconRegistry.isMulticolor(id)
            glow?.let {
                val layer = bitmap(px, px)
                var mask: Bitmap? = null
                try {
                    drawable.setTint(Color.WHITE)
                    drawable.draw(Canvas(layer))
                    val offsets = IntArray(2)
                    mask = layer.extractAlpha(Paint().apply {
                        maskFilter = BlurMaskFilter((it.radius * densityScale).coerceIn(.5f, left * .72f), BlurMaskFilter.Blur.OUTER)
                    }, offsets)
                    canvas.drawBitmap(mask, offsets[0].toFloat(), offsets[1].toFloat(), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = it.color
                    })
                } finally {
                    if (mask != null && !mask.isRecycled) mask.recycle()
                    if (!layer.isRecycled) layer.recycle()
                }
            }
            if (keepMulticolor) {
                drawable.setTintList(null)
            } else {
                drawable.setTint(color)
            }
            drawable.draw(canvas)
        }
        badges.put(key, image)
        image
    }

    private fun progressHeightDp(widgetStyle: WidgetStyle, available: Int, dimensions: WidgetDimensions): Float {
        val style = widgetStyle.progress
        val width = (available * style.width / 100).coerceIn(10, 720)
        val thickness = dimensions.meterHeight(style.height, style.mode)
        val height = if (style.mode == ProgressMode.CIRCLE) {
            minOf(width, thickness * 4 + 8, (dimensions.contentHeight * .24f).toInt().coerceAtLeast(8))
        } else thickness
        val drawWidth = if (style.mode == ProgressMode.CIRCLE) height else width
        val resolution = minOf(maxOf(paintDensity, 2.5f).coerceIn(2f, 3.5f), 1024f / drawWidth.coerceAtLeast(1))
        val imgPx = (height * resolution).roundToInt().coerceAtLeast(1)
        val imgDensity = (DisplayMetrics.DENSITY_DEFAULT * resolution).roundToInt().coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT)
        return imgPx * DisplayMetrics.DENSITY_DEFAULT.toFloat() / imgDensity
    }

    private fun progressBitmap(
        widgetStyle: WidgetStyle, fraction: Float, available: Int, palette: WidgetPalette, dimensions: WidgetDimensions
    ): Bitmap {
        val style = widgetStyle.progress
        val width = (available * style.width / 100).coerceIn(10, 720)
        val thickness = dimensions.meterHeight(style.height, style.mode)
        val height = if (style.mode == ProgressMode.CIRCLE) minOf(width, thickness * 4 + 8, (dimensions.contentHeight * .24f).toInt().coerceAtLeast(8)) else thickness
        val drawWidth = if (style.mode == ProgressMode.CIRCLE) height else width
        val resolution = minOf(maxOf(paintDensity, 2.5f).coerceIn(2f, 3.5f), 1024f / drawWidth.coerceAtLeast(1))
        val value = (if (style.decreasing) 1f - fraction else fraction).coerceIn(0f, 1f)
        val foreground = palette.value(WidgetInk.PROGRESS)
        val background = palette.value(WidgetInk.TRACK)
        val glow = shapeGlow(widgetStyle.glow, GlowTarget.PROGRESS, palette, foreground)
        val pKey = ProgressKey(
            w = drawWidth, h = height, pct = (value * 200f).roundToInt(),
            mode = style.mode, fg = foreground, bg = background, radius = style.radius,
            segments = style.segments, spacing = style.spacing, reverse = style.reverse,
            glow = glow, res100 = (resolution * 100f).roundToInt()
        )
        synchronized(progressBitmaps) { progressBitmaps.get(pKey) }?.let { return it }
        val image = bitmap((drawWidth * resolution).roundToInt(), (height * resolution).roundToInt())
        image.density = (DisplayMetrics.DENSITY_DEFAULT * resolution).roundToInt().coerceAtLeast(DisplayMetrics.DENSITY_DEFAULT)
        val canvas = Canvas(image)
        canvas.scale(resolution, resolution)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (style.mode == ProgressMode.CIRCLE) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = min(thickness.toFloat(), height / 4f)
            paint.strokeCap = Paint.Cap.ROUND
            val inset = paint.strokeWidth / 2 + 1
            val square = RectF(inset, inset, height - inset, height - inset)
            paint.color = background
            canvas.drawArc(square, -90f, 360f, false, paint)
            paint.color = foreground
            val sweep = value * if (style.reverse) -360f else 360f
            canvas.drawArc(square, -90f, sweep, false, paint)
            if (glow != null && value > 0f) {
                paint.color = glow.color
                paint.maskFilter = BlurMaskFilter(minOf(glow.radius, inset / 2f), BlurMaskFilter.Blur.NORMAL)
                canvas.drawArc(square, -90f, sweep, false, paint)
            }
            synchronized(progressBitmaps) { progressBitmaps.put(pKey, image) }
            return image
        }
        if (style.reverse) {
            canvas.translate(width.toFloat(), 0f)
            canvas.scale(-1f, 1f)
        }
        val segments = if (style.mode == ProgressMode.SEGMENTS) style.segments.coerceAtMost(width / 3).coerceAtLeast(1) else 1
        val gap = if (segments > 1) min(dimensions.meterDetail(style.spacing), width / (2f * segments)) else 0f
        val stride = (width + gap) / segments
        val fullCapsule = height / 2f
        val baseRadius = when {
            style.radius == 0 -> 0f
            style.radius >= 12 -> fullCapsule
            else -> minOf(dimensions.meterDetail(style.radius), fullCapsule)
        }
        for (segment in 0 until segments) {
            val start = segment * stride
            val end = start + stride - gap
            val segWidth = (end - start).coerceAtLeast(1f)
            val pillRadius = minOf(baseRadius, segWidth / 2f)
            val trackRect = RectF(start, 0f, end, height.toFloat())
            paint.style = Paint.Style.FILL
            paint.color = background
            canvas.drawRoundRect(trackRect, pillRadius, pillRadius, paint)
            val length = (value * width - start).coerceIn(0f, segWidth)
            if (length > 0.2f) {
                val clip = Path().apply { addRoundRect(trackRect, pillRadius, pillRadius, Path.Direction.CW) }
                canvas.save()
                canvas.clipPath(clip)
                paint.color = foreground
                val fillRadius = minOf(pillRadius, maxOf(length, height * .45f) / 2f)
                canvas.drawRoundRect(start, 0f, start + length, height.toFloat(), fillRadius, fillRadius, paint)
                if (glow != null) {
                    paint.color = glow.color
                    paint.maskFilter = BlurMaskFilter(minOf(glow.radius, height / 3f), BlurMaskFilter.Blur.NORMAL)
                    val middle = height / 2f
                    canvas.drawRoundRect(start, middle - height / 5f, start + length, middle + height / 5f,
                        fillRadius, fillRadius, paint)
                    paint.maskFilter = null
                }
                canvas.restore()
            }
        }
        synchronized(progressBitmaps) { progressBitmaps.put(pKey, image) }
        return image
    }

    private fun bitmap(width: Int, height: Int) = Bitmap.createBitmap(
        width.coerceAtLeast(1), height.coerceAtLeast(1),
        Bitmap.Config.ARGB_8888
    ).apply { density = DisplayMetrics.DENSITY_DEFAULT }

    private fun status(snapshot: WidgetSnapshot, state: WidgetState, numberVisible: Boolean): String = when (state) {
        WidgetState.BEFORE -> snapshot.kind.text(R.string.widget_count_before)
        WidgetState.LESSON -> snapshot.current?.lesson?.position?.takeIf { numberVisible }
            ?.let { snapshot.kind.text(R.string.copy_urok, it) }
            ?: snapshot.kind.text(R.string.copy_urok_2)
        WidgetState.BREAK -> copyText(R.string.copy_peremena)
        WidgetState.WAITING -> snapshot.kind.text(R.string.schedule_until_lesson)
        WidgetState.AFTER -> copyText(if (snapshot.kind == SessionKind.PAIRS) R.string.widget_pairs_finished else R.string.widget_finished)
        WidgetState.FREE -> copyText(if (snapshot.kind == SessionKind.PAIRS) R.string.widget_free_pairs else R.string.widget_free_lessons)
        WidgetState.EMPTY -> copyText(R.string.widget_empty)
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
