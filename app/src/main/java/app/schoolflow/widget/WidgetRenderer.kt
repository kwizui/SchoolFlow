package app.schoolflow.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import app.schoolflow.MainActivity
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SessionKind
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.DayStatus
import app.schoolflow.domain.Phase
import app.schoolflow.domain.RangeKind
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.average
import app.schoolflow.domain.currentAcademicPeriod
import app.schoolflow.domain.during
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.findFinalGradeForPeriod
import app.schoolflow.domain.gradesForPeriod
import app.schoolflow.domain.orderedAcademicPeriods
import app.schoolflow.domain.secondsLeft
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.ranges
import app.schoolflow.data.schoolDateRange
import app.schoolflow.text
import app.schoolflow.ui.dateShort
import app.schoolflow.ui.ru
import app.schoolflow.ui.score
import app.schoolflow.ui.subjectColor
import app.schoolflow.ui.subjectArtwork
import java.time.Duration
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.concurrent.ConcurrentHashMap

internal class WidgetSnapshot(val data: SchoolData, val day: DayStatus) {
    private val subjects = data.subjects.associateBy(SubjectEntity::id)
    val countdownBase: Long? by lazy {
        val remMs = app.schoolflow.domain.ScheduleStateCoordinator.remainingMillis(day.now, day.countdownEnd)
        if (remMs > 0L) SystemClock.elapsedRealtime() + remMs else null
    }
    val kind get() = data.config.sessionKind
    val current get() = day.current
    val focus get() = current ?: day.next
    val weeklyMean by lazy {
        data.average(data.grades.during(data.ranges(RangeKind.WEEK, day.date).current))
    }
    private val orderedPeriods by lazy {
        data.orderedAcademicPeriods(day.date).filter {
            it.startDay <= it.endDay && it.startDay in schoolDateRange && it.endDay in schoolDateRange
        }
    }
    private val activePeriod by lazy {
        data.currentAcademicPeriod(day.date)?.takeIf { it in orderedPeriods } ?: orderedPeriods.lastOrNull()
    }
    private val periodGradesBySubject by lazy {
        val period = activePeriod
        val scoped = if (period != null) data.gradesForPeriod(period) else data.grades
        scoped.groupBy { it.subjectId }
    }
    private val finalsBySubject by lazy {
        data.journalFinalGrades.groupBy { it.subjectId }
    }

    fun subject(row: TimedLesson?) = subjects[row?.lesson?.subjectId]
    fun name(row: TimedLesson?) = subject(row)?.name?.trim()?.takeIf(String::isNotEmpty)
    fun room(row: TimedLesson?) = app.schoolflow.domain.RoomFormat.sanitizeRoom(row?.lesson?.room).takeIf(String::isNotEmpty)
    fun subjectAverage(row: TimedLesson?): Double? = row?.lesson?.subjectId?.let(::subjectAverageById)
    fun subjectAverageById(subjectId: String): Double? {
        val period = activePeriod
        val official = period?.let { p ->
            findFinalGradeForPeriod(finalsBySubject[subjectId].orEmpty(), subjectId, p, orderedPeriods.indexOf(p))
                ?.weightedAverage
                ?.takeIf { it.isFinite() && it in 1.0..5.0 }
        }
        if (official != null) return official
        return average(periodGradesBySubject[subjectId].orEmpty(), data.config.weighted)
            ?.takeIf { it.isFinite() && it in 1.0..5.0 }
    }
}

internal class WidgetRenderer(
    private val context: Context,
    private val custom: StyledWidgetRenderer = StyledWidgetRenderer(context)
) {
    private val manager = AppWidgetManager.getInstance(context)
    private val badges = object : LruCache<Pair<String, Int>, Bitmap>(512 * 1024) {
        override fun sizeOf(key: Pair<String, Int>, value: Bitmap) = value.allocationByteCount
    }
    private val lastFingerprints = ConcurrentHashMap<Int, Int>()
    private val accent = context.getColor(R.color.schoolflow_accent)
    private val green = context.getColor(R.color.schoolflow_green)
    private val primaryInk = context.getColor(R.color.schoolflow_text)

    fun clearCaches() {
        synchronized(badges) { badges.evictAll() }
    }

    fun installed() = WidgetKind.entries.associateWith { kind ->
        manager.getAppWidgetIds(ComponentName(context, kind.provider))
    }.filterValues { it.isNotEmpty() }

    fun render(
        installed: Map<WidgetKind, IntArray>,
        snapshot: WidgetSnapshot,
        library: WidgetLibrary,
        allowLive: Boolean,
        force: Boolean = false
    ): Set<Int> = buildSet {
        val activeIds = mutableSetOf<Int>()
        installed.forEach { (kind, ids) ->
            ids.forEach { id ->
                activeIds += id
                try {
                    val options = manager.getAppWidgetOptions(id)
                    val selectedStyle = library.style(id, kind)
                    val fp = renderFingerprint(kind, snapshot, options, allowLive, selectedStyle)
                    if (!force && lastFingerprints[id] == fp) {
                        return@forEach
                    }
                    manager.updateAppWidget(id, sizedViews(kind, snapshot, options, allowLive, id, selectedStyle))
                    lastFingerprints[id] = fp
                    add(id)
                } catch (e: RuntimeException) {
                    Log.w("SchoolWidget", "Could not render widget $id", e)
                    lastFingerprints.remove(id)
                    runCatching {
                        manager.updateAppWidget(id, createViews(kind, snapshot, timerBase = snapshot.countdownBase.takeIf { allowLive }))
                    }
                }
            }
        }
        lastFingerprints.keys.retainAll(activeIds)
    }

    private fun renderFingerprint(
        kind: WidgetKind,
        snapshot: WidgetSnapshot,
        options: Bundle,
        allowLive: Boolean,
        selected: WidgetStyle?
    ): Int {
        val style = selected ?: WidgetStyle.forKind(kind)
        val viewport = WidgetViewport(kind, options)
        val cfg = context.resources.configuration
        val day = snapshot.day
        val minuteBucket = day.now.hour * 60 + day.now.minute
        var h = kind.hashCode()
        h = 31 * h + style.hashCode()
        h = 31 * h + viewport.portrait.hashCode()
        h = 31 * h + viewport.landscape.hashCode()
        h = 31 * h + viewport.responsive.hashCode()
        h = 31 * h + allowLive.hashCode()
        h = 31 * h + cfg.uiMode
        h = 31 * h + cfg.fontScale.toBits()
        h = 31 * h + cfg.densityDpi
        h = 31 * h + cfg.screenWidthDp
        h = 31 * h + (cfg.locales.takeIf { !it.isEmpty }?.get(0)?.hashCode() ?: 0)
        h = 31 * h + day.date.hashCode()
        h = 31 * h + day.now.zone.id.hashCode()
        h = 31 * h + day.phase.hashCode()
        h = 31 * h + day.configured.hashCode()
        h = 31 * h + (day.current?.lesson?.id?.hashCode() ?: 0)
        h = 31 * h + (day.next?.lesson?.id?.hashCode() ?: 0)
        h = 31 * h + (day.countdownEnd?.toEpochSecond()?.hashCode() ?: 0)
        h = 31 * h + (if (WidgetField.PROGRESS in style.fields || !allowLive) minuteBucket else 0)
        h = 31 * h + day.today.hashCode()
        h = 31 * h + snapshot.data.subjects.hashCode()
        h = 31 * h + snapshot.data.grades.hashCode()
        h = 31 * h + snapshot.data.journalFinalGrades.hashCode()
        h = 31 * h + snapshot.data.periods.hashCode()
        h = 31 * h + snapshot.data.homework.hashCode()
        h = 31 * h + snapshot.data.config.hashCode()
        return h
    }

    private fun sizedViews(kind: WidgetKind, snapshot: WidgetSnapshot, options: Bundle, allowLive: Boolean,
                           id: Int, selected: WidgetStyle?): RemoteViews {
        val style = selected ?: WidgetStyle.forKind(kind)
        val viewport = WidgetViewport(kind, options)
        fun build(size: SizeF): RemoteViews = custom.render(
            snapshot, style, size.width, size.height, widgetTaps(kind, snapshot, style, id), allowLive = allowLive
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && viewport.responsive.isNotEmpty()) {
            return RemoteViews(viewport.responsive.associateWith(::build))
        }
        return if (viewport.portrait == viewport.landscape) build(viewport.portrait)
            else RemoteViews(build(viewport.landscape), build(viewport.portrait))
    }

    private fun widgetTaps(kind: WidgetKind, snapshot: WidgetSnapshot, style: WidgetStyle, id: Int): WidgetTaps {
        val day = snapshot.day.date
        val current = snapshot.current?.lesson?.id
        val schedule = open(MainActivity.ACTION_SCHEDULE, day, id = id)
        val lesson = current?.let { open(MainActivity.ACTION_LESSON, day, it, id) } ?: schedule
        val setup = open(MainActivity.ACTION_SETUP, id = id)
        val edit = open(MainActivity.ACTION_WIDGETS, id = id)
        fun action(chosen: WidgetAction, subject: Boolean): PendingIntent? = when (chosen) {
            WidgetAction.AUTO -> when {
                kind == WidgetKind.GRADES -> open(MainActivity.ACTION_GRADES, id = id)
                !snapshot.day.configured -> setup
                subject || kind != WidgetKind.DAY -> lesson
                else -> schedule
            }
            WidgetAction.NONE -> null
            WidgetAction.HOME -> open(MainActivity.ACTION_HOME, id = id)
            WidgetAction.SCHEDULE -> schedule
            WidgetAction.LESSON -> lesson
            WidgetAction.GRADES -> open(MainActivity.ACTION_GRADES, id = id)
            WidgetAction.TASKS -> open(MainActivity.ACTION_TASKS, id = id)
            WidgetAction.EDITOR -> edit
            WidgetAction.REFRESH -> PendingIntent.getBroadcast(context, id,
                Intent(context, SchoolWakeReceiver::class.java).setAction(ACTION_REFRESH_WIDGET),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return WidgetTaps(action(style.behavior.tap, false), action(style.behavior.subjectTap, true), edit,
            schedule, setup,
            snapshot.day.nextStudyDay?.let { open(MainActivity.ACTION_SCHEDULE, it.date, id = id) },
            open(MainActivity.ACTION_GRADES, id = id), open(MainActivity.ACTION_TASKS, id = id))
    }

    fun createViews(
        kind: WidgetKind, snapshot: WidgetSnapshot,
        width: Float = kind.width.toFloat(), height: Float = kind.height.toFloat(),
        timerBase: Long? = snapshot.countdownBase
    ): RemoteViews = RemoteViews(context.packageName, kind.layout).apply {
        if (kind == WidgetKind.GRADES) {
            text(R.id.widget_header, copyText(R.string.widget_weekly_mean))
            text(R.id.widget_primary, snapshot.weeklyMean?.let { score(it, snapshot.data.config.decimals) }
                ?: copyText(R.string.widget_no_weekly_grades))
            setOnClickPendingIntent(R.id.widget_root, open(MainActivity.ACTION_GRADES))
            return@apply
        }

        val state = snapshot.day
        val dayLink = open(MainActivity.ACTION_SCHEDULE, state.date)
        val focusLink = snapshot.current?.let { open(MainActivity.ACTION_LESSON, state.date, it.lesson.id) } ?: dayLink
        setOnClickPendingIntent(R.id.widget_root, when {
            !state.configured -> open(MainActivity.ACTION_SETUP)
            kind == WidgetKind.DAY -> dayLink
            else -> focusLink
        })
        if (kind == WidgetKind.WIDE || kind == WidgetKind.DAY) {
            val weekday = state.date.dayOfWeek.getDisplayName(TextStyle.FULL, ru).replaceFirstChar { it.titlecase(ru) }
            text(R.id.widget_date, if (kind == WidgetKind.DAY) "$weekday · ${dateShort(state.date)}" else weekday)
            setOnClickPendingIntent(R.id.widget_date, dayLink)
        }
        val usableHeight = height / context.resources.configuration.fontScale.coerceAtLeast(1f)
        if (kind == WidgetKind.DAY && state.today.isNotEmpty()) {
            text(R.id.widget_header, statusLabel(snapshot, false))
            setViewVisibility(R.id.widget_primary, View.GONE)
            countdown(snapshot, timerBase)
            if (state.phase == Phase.AFTER) {
                text(R.id.widget_secondary, completed(state))
                text(R.id.widget_next, nextDayDetails(snapshot))
                state.nextStudyDay?.let {
                    setOnClickPendingIntent(R.id.widget_next, open(MainActivity.ACTION_SCHEDULE, it.date))
                }
            } else {
                text(R.id.widget_secondary, null)
                text(R.id.widget_next, null)
            }
            setViewVisibility(R.id.widget_rows, View.VISIBLE)
            timetable(snapshot, width, height)
            return@apply
        }
        val compact = kind == WidgetKind.STRIP || width < 155f
        if (kind == WidgetKind.DAY) {
            removeAllViews(R.id.widget_rows)
            setViewVisibility(R.id.widget_rows, View.GONE)
            setViewVisibility(R.id.widget_overflow, View.GONE)
        }
        val showProgress = (kind == WidgetKind.WIDE || kind == WidgetKind.SMALL) && usableHeight >= 78f
        val row = snapshot.focus
        val following = state.nextStudyDay
        val futureInfo = following?.let {
            copyText(R.string.widget_future_day, dateShort(it.date), minuteText(it.first.start))
        }

        val title = when {
            !state.configured -> copyText(R.string.widget_empty)
            row != null -> snapshot.name(row)
            else -> statusLabel(snapshot, false)
        }
        text(R.id.widget_header, when {
            !state.configured && kind == WidgetKind.STRIP -> copyText(R.string.widget_empty_action)
            row != null -> statusLabel(snapshot, compact)
            state.phase == Phase.AFTER && kind == WidgetKind.STRIP -> completed(state)
            else -> null
        })
        text(R.id.widget_primary, title)
        val primarySp = when (kind) {
            WidgetKind.SMALL -> when {
                (title?.length ?: 0) >= 22 -> if (usableHeight < 106f) 12.5f else 13.5f
                (title?.length ?: 0) >= 16 -> if (usableHeight < 100f) 13f else 14f
                else -> 16f
            }
            WidgetKind.WIDE -> when {
                (title?.length ?: 0) >= 24 -> 13.5f
                (title?.length ?: 0) >= 18 -> 14.5f
                else -> 17f
            }
            WidgetKind.STRIP -> if ((title?.length ?: 0) >= 16) 13f else 16f
            else -> 18f
        }
        if (kind == WidgetKind.SMALL || kind == WidgetKind.WIDE || kind == WidgetKind.STRIP) {
            setTextViewTextSize(R.id.widget_primary, TypedValue.COMPLEX_UNIT_SP, primarySp)
        }
        if (kind == WidgetKind.WIDE) {
            val allowWideTwoLines = row != null && (title?.length ?: 0) >= 15 && usableHeight >= 116f
            setInt(R.id.widget_primary, "setMaxLines", if (allowWideTwoLines) 2 else 1)
        }
        if (kind != WidgetKind.DAY) {
            val subject = snapshot.subject(row)
            setViewVisibility(R.id.widget_dot, if (subject == null || snapshot.name(row) == null) View.GONE else View.VISIBLE)
            subject?.let { setImageViewBitmap(R.id.widget_dot, badge(it)) }
        }
        countdown(snapshot, timerBase)
        val room = snapshot.room(row)?.let { app.schoolflow.domain.RoomFormat.formatRoomShort(it) }
        val details = when {
            !state.configured -> copyText(R.string.widget_empty_action).takeIf { kind != WidgetKind.STRIP }
            row == null && state.phase == Phase.AFTER && kind != WidgetKind.STRIP -> completed(state)
            row == null -> futureInfo ?: copyText(R.string.widget_no_following_day).takeIf { kind != WidgetKind.STRIP }
            kind == WidgetKind.STRIP -> room.takeIf { width >= 225f && usableHeight >= 39f }
            kind == WidgetKind.SMALL && usableHeight < 94f && state.current != null && room != null -> room
            kind == WidgetKind.SMALL -> if (state.current == null) minuteText(row.start) else interval(row)
            else -> joinDetails(if (state.current == null) minuteText(row.start) else interval(row), room)
        }
        text(R.id.widget_secondary, details)
        if (kind == WidgetKind.SMALL) {
            val allowTwoLines = row == null || usableHeight >= 124f
            setInt(R.id.widget_primary, "setMaxLines", if (allowTwoLines) 2 else 1)
            setInt(R.id.widget_secondary, "setMaxLines", if (row == null) 2 else 1)
            val future = futureInfo.takeIf { state.phase == Phase.AFTER }
            text(R.id.widget_room, future ?: room.takeIf { it != details && usableHeight >= 79f })
            if (future != null && following != null) {
                setOnClickPendingIntent(R.id.widget_room, open(MainActivity.ACTION_SCHEDULE, following.date))
            }
        }

        if (kind == WidgetKind.SMALL || kind == WidgetKind.WIDE) {
            val progress = snapshot.current?.let { (elapsedFraction(state.now, it) * 100).toInt() }
            setViewVisibility(R.id.widget_progress, if (showProgress && progress != null) View.VISIBLE else View.GONE)
            setProgressBar(R.id.widget_progress, 100, progress ?: 0, false)
        }
        if (kind == WidgetKind.DAY || kind == WidgetKind.WIDE) {
            val next = state.next.takeIf { state.current != null && usableHeight >= 90f }
            val nextText = when {
                next != null -> snapshot.name(next)?.let { copyText(R.string.widget_next_lesson, minuteText(next.start), it) }
                    ?: copyText(R.string.copy_nachalo_2, minuteText(next.start))
                following != null && state.phase == Phase.AFTER -> nextDayDetails(snapshot)
                following != null && kind == WidgetKind.WIDE -> snapshot.name(following.first)
                else -> null
            }
            text(R.id.widget_next, nextText)
            if (kind == WidgetKind.WIDE) {
                text(R.id.widget_next_room, snapshot.room(next)?.let { app.schoolflow.domain.RoomFormat.formatRoomShort(it) }.takeIf { width >= 209f })
                setOnClickPendingIntent(R.id.widget_next_room, dayLink)
            }
            setOnClickPendingIntent(R.id.widget_next, following?.let { open(MainActivity.ACTION_SCHEDULE, it.date) } ?: dayLink)
        }
        if (row == null && state.configured && following != null) {
            setOnClickPendingIntent(R.id.widget_secondary, open(MainActivity.ACTION_SCHEDULE, following.date))
        }
    }

    private fun RemoteViews.countdown(snapshot: WidgetSnapshot, timerBase: Long?) {
        val state = snapshot.day
        val base = timerBase?.takeIf { it > SystemClock.elapsedRealtime() }
        val color = if (state.phase == Phase.LESSON) green else primaryInk
        setViewVisibility(R.id.widget_clock, if (base == null) View.GONE else View.VISIBLE)
        setTextColor(R.id.widget_clock, color)
        setChronometerCountDown(R.id.widget_clock, true)
        setChronometer(R.id.widget_clock, base ?: SystemClock.elapsedRealtime(), null, base != null)
        val fallback = state.countdownEnd?.takeIf { base == null }?.let {
            copyText(R.string.widget_minutes_value, ((secondsLeft(state.now, it) + 59) / 60).toInt())
        }
        text(R.id.widget_clock_static, fallback)
        setTextColor(R.id.widget_clock_static, color)
    }

    private fun RemoteViews.timetable(snapshot: WidgetSnapshot, width: Float, height: Float) {
        val state = snapshot.day
        val rows = state.today
        val budget = height - 23f - fontDp(13f) * 1.25f - fontDp(14f) * 1.25f -
            (if (state.phase == Phase.AFTER) (fontDp(11f) * 1.25f + 2f) * 2f else 0f)
        val lineHeight = fontDp(12f) * 1.25f
        val rowHeight = 6f + lineHeight
        val fits = (budget / rowHeight).toInt().coerceIn(0, rows.size)
        val visible = if (fits == rows.size) fits else ((budget - fontDp(11f) * 1.25f) / rowHeight).toInt().coerceIn(0, fits)
        val active = rows.indexOfFirst { it.lesson.id == state.current?.lesson?.id }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.lesson.id == state.next?.lesson?.id }.coerceAtLeast(0)
        val start = (active - visible / 2).coerceIn(0, rows.size - visible)
        text(R.id.widget_overflow,
            (rows.size - visible).takeIf { it > 0 }?.let { snapshot.kind.text(R.string.widget_overflow, it) })
        val rowPadding = if (visible == rows.size) {
            ((budget / visible - lineHeight) / 2f).coerceIn(3f, 10f)
        } else 3f
        removeAllViews(R.id.widget_rows)
        rows.drop(start).take(visible).forEach { row ->
            val current = row.lesson.id == state.current?.lesson?.id
            val completed = row.endAt(state.now) <= state.now
            val item = RemoteViews(context.packageName, R.layout.widget_row).apply {
                setViewPadding(R.id.widget_row, dpPx(3f), dpPx(rowPadding), dpPx(3f), dpPx(rowPadding))
                val marker = if (completed) "${row.lesson.position} ✓" else row.lesson.position.toString()
                text(R.id.widget_position, marker)
                text(R.id.widget_lesson_line, snapshot.name(row))
                val subject = snapshot.subject(row)
                if (subject != null && width >= 225f * context.resources.configuration.fontScale) {
                    setImageViewBitmap(R.id.widget_row_subject, badge(subject))
                    setViewVisibility(R.id.widget_row_subject, View.VISIBLE)
                } else {
                    setViewVisibility(R.id.widget_row_subject, View.GONE)
                }
                text(R.id.widget_interval, interval(row))
                text(R.id.widget_room, snapshot.room(row).takeIf { width >= 210f * context.resources.configuration.fontScale })
                setInt(R.id.widget_row, "setBackgroundColor",
                    if (current) context.getColor(R.color.widget_current_row) else AndroidColor.TRANSPARENT)
                if (current) {
                    setTextColor(R.id.widget_position, accent)
                    setContentDescription(R.id.widget_position, "${row.lesson.position}. ${snapshot.kind.text(R.string.widget_current_row)}")
                } else if (completed) {
                    setTextColor(R.id.widget_lesson_line, context.getColor(R.color.widget_complete))
                    setContentDescription(R.id.widget_position, "${row.lesson.position}. ${snapshot.kind.text(R.string.widget_completed_row)}")
                }
                val detail = if (current) open(MainActivity.ACTION_LESSON, state.date, row.lesson.id)
                    else open(MainActivity.ACTION_SCHEDULE, state.date)
                setOnClickPendingIntent(R.id.widget_row, detail)
            }
            addView(R.id.widget_rows, item)
        }
    }

    private fun dpPx(dp: Float) = (dp * context.resources.displayMetrics.density).toInt()

    private fun badge(subject: SubjectEntity): Bitmap {
        val key = subject.icon to subject.color
        badges.get(key)?.let { return it }
        val px = 72
        val image = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        image.density = (android.util.DisplayMetrics.DENSITY_DEFAULT * 3f).toInt()
        val canvas = Canvas(image)
        val color = subjectColor(subject.color).toArgb()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = 34 }
        canvas.drawCircle(px / 2f, px / 2f, px / 2f, paint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; alpha = 64; style = Paint.Style.STROKE; strokeWidth = 2f
        }
        canvas.drawCircle(px / 2f, px / 2f, px / 2f - 1f, borderPaint)
        val drawable = context.getDrawable(app.schoolflow.ui.SubjectIconRegistry.resolve(subject.icon))?.mutate()
        if (drawable != null) {
            val symbol = (px * app.schoolflow.ui.SubjectIconRegistry.SYMBOL_SCALE_IN_CONTAINER).toInt().coerceAtLeast(12)
            val inset = (px - symbol) / 2
            if (!app.schoolflow.ui.SubjectIconRegistry.isMulticolor(subject.icon)) {
                drawable.setTint(color)
            }
            drawable.setBounds(inset, inset, inset + symbol, inset + symbol)
            drawable.draw(canvas)
        }
        badges.put(key, image)
        return image
    }

    private fun fontDp(sp: Float) = with(context.resources.displayMetrics) {
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, this) / density
    }

    private fun statusLabel(snapshot: WidgetSnapshot, compact: Boolean): String = when (snapshot.day.phase) {
        Phase.LESSON -> {
            val label = snapshot.kind.text(R.string.copy_urok, snapshot.current?.lesson?.position)
            if (compact) label else copyText(R.string.widget_current_status, label)
        }
        Phase.BEFORE -> snapshot.kind.text(if (compact) R.string.widget_before_short else R.string.widget_count_before)
        Phase.BREAK -> copyText(R.string.copy_peremena)
        Phase.WAITING -> copyText(if (snapshot.kind == SessionKind.PAIRS) R.string.widget_pairs_wait_short else R.string.widget_wait_short)
        Phase.AFTER -> copyText(if (snapshot.kind == SessionKind.PAIRS) R.string.widget_pairs_finished else R.string.widget_finished)
        Phase.FREE -> copyText(R.string.widget_day_off)
    }

    private fun nextDayDetails(snapshot: WidgetSnapshot): String? = snapshot.day.nextStudyDay?.let {
        joinDetails(copyText(R.string.widget_future_day, dateShort(it.date), minuteText(it.first.start)), snapshot.name(it.first))
    }

    private fun completed(day: DayStatus) = copyText(R.string.widget_completed, day.completedLessons, day.today.size)
    private fun interval(row: TimedLesson) = "${minuteText(row.start)}–${minuteText(row.end)}"
    private fun joinDetails(vararg parts: String?) = parts.filterNotNull().joinToString(" · ")

    private fun RemoteViews.text(id: Int, value: String?) {
        setTextViewText(id, value.orEmpty())
        setViewVisibility(id, if (value.isNullOrBlank()) View.GONE else View.VISIBLE)
    }

    private fun open(action: String, date: LocalDate? = null, lessonId: String? = null, id: Int = 0): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (date != null) {
            val uri = Uri.Builder().scheme("schoolflow").authority("widget").appendPath(date.toEpochDay().toString())
            lessonId?.let(uri::appendPath)
            intent.data = uri.build()
        }
        if (action == MainActivity.ACTION_WIDGETS) intent.data =
            Uri.Builder().scheme("schoolflow").authority("widget-style").appendPath(id.toString()).build()
        val reqCode = ((id * 31) + action.hashCode()) and 0x7FFFFFFF
        return PendingIntent.getActivity(context, reqCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
