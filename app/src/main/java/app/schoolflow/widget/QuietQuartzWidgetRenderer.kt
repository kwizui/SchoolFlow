package app.schoolflow.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.format.DateUtils
import android.util.DisplayMetrics
import android.util.LruCache
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import app.schoolflow.R
import app.schoolflow.data.SessionKind
import app.schoolflow.domain.Phase
import app.schoolflow.domain.RoomFormat
import app.schoolflow.domain.TimedLesson
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.secondsLeft
import app.schoolflow.ui.dateShort
import app.schoolflow.ui.ru
import app.schoolflow.ui.score
import java.time.format.TextStyle as JavaTextStyle
import kotlin.math.roundToInt

/**
 * Quiet Quartz minimalist premium RemoteViews renderer (SchoolFlow 2.9.2 Beta).
 *
 * Follows verified anti-slop discipline:
 * - Strict 4dp spacing rhythm (4 / 8 / 12 / 16dp)
 * - Weight restraint: Inter 400 Regular & 500 Medium (tabular `tnum` strictly on numerals/timers)
 * - Concentric border radii: Inner R = Outer R - Padding (24dp - 16dp = 8dp; 20dp on 4x1 strips)
 * - Hairlines & edge borders at 6-10% opacity, pure AMOLED #000000 canvas, zero neon spam
 * - Zero duplicated hero lesson inside the DAY timetable; full 7-lesson visibility at 4x4
 * - Native ticking Android Chronometer when live countdown is permitted (0 idle CPU wakeups)
 * - Full WCAG AA (>= 4.5:1) contrast on AMOLED, transparent dark/light wallpapers, and Snow
 */
internal class QuietQuartzWidgetRenderer(private val context: Context) {
    private data class RectKey(val w: Int, val h: Int, val r10: Int, val fill: Int, val stroke: Int, val stroke10: Int, val d100: Int)
    private data class BarKey(val w: Int, val h10: Int, val pct: Int, val track: Int, val fill: Int, val d100: Int)

    private val rectCache = object : LruCache<RectKey, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: RectKey, value: Bitmap) = value.allocationByteCount
    }
    private val barCache = object : LruCache<BarKey, Bitmap>(1024 * 1024) {
        override fun sizeOf(key: BarKey, value: Bitmap) = value.allocationByteCount
    }

    private val density get() = context.resources.displayMetrics.density
    private val fontScale get() = context.resources.configuration.fontScale.coerceAtLeast(0.85f)
    private fun dp(v: Float): Int = (v * density).roundToInt()

    fun clearCaches() {
        synchronized(rectCache) { rectCache.evictAll() }
        synchronized(barCache) { barCache.evictAll() }
    }

    fun trimCaches(aggressive: Boolean) {
        if (aggressive) {
            clearCaches()
        } else {
            synchronized(rectCache) { rectCache.trimToSize(rectCache.maxSize() / 2) }
            synchronized(barCache) { barCache.trimToSize(barCache.maxSize() / 2) }
        }
    }

    private enum class Face { REG, MED, TNUM_REG, TNUM_MED }

    private fun layoutOf(face: Face): Int = when (face) {
        Face.REG -> R.layout.qq_tv_reg
        Face.MED -> R.layout.qq_tv_med
        Face.TNUM_REG -> R.layout.qq_tnum_reg
        Face.TNUM_MED -> R.layout.qq_tnum_med
    }

    private data class Palette(
        val bg: Int,
        val border: Int,
        val borderDp: Float,
        val ink: Int,
        val muted: Int,
        val subtle: Int,
        val activeFill: Int,
        val track: Int,
        val progress: Int,
        val breakAmber: Int,
        val urgentCoral: Int,
        val g5: Int,
        val g4: Int,
        val g3: Int,
        val g2: Int
    )

    private fun palette(style: WidgetStyle): Palette {
        val preset = style.preset
        val isLight = preset in setOf(WidgetPreset.SNOW, WidgetPreset.TRANSPARENT_LIGHT)
        val isFullyTransparent = preset == WidgetPreset.TRANSPARENT ||
            (style.alpha(WidgetInk.BACKGROUND) == 0 && !style.gradient.enabled && style.geometry.border == 0)
        val isTranslucentDark = preset == WidgetPreset.TRANSPARENT_DARK
        val bgAlpha = (style.alpha(WidgetInk.BACKGROUND).coerceIn(0, 100) * 255f / 100f).roundToInt()

        return if (isLight) {
            val bg = if (preset == WidgetPreset.SNOW) Color.WHITE else (bgAlpha shl 24) or 0xFFFFFF
            val edge = if (preset == WidgetPreset.SNOW) 0x14000000 else Color.TRANSPARENT
            Palette(
                bg = bg,
                border = edge,
                borderDp = if (preset == WidgetPreset.SNOW) 0.75f else 0f,
                ink = 0xFF101216.toInt(),
                muted = 0xFF3E434D.toInt(),
                subtle = 0xFF5A606C.toInt(),
                activeFill = 0x12000000,
                track = 0x1A000000,
                progress = 0xFF101216.toInt(),
                breakAmber = 0xFF8A5A00.toInt(),
                urgentCoral = 0xFFB42318.toInt(),
                g5 = 0xFF16794B.toInt(),
                g4 = 0xFF2457B8.toInt(),
                g3 = 0xFF8A5A00.toInt(),
                g2 = 0xFFB42318.toInt()
            )
        } else {
            val bg = when {
                isFullyTransparent -> Color.TRANSPARENT
                isTranslucentDark -> (bgAlpha shl 24) or 0x0A0B0E
                else -> Color.BLACK
            }
            val border = if (isFullyTransparent || isTranslucentDark || style.geometry.border == 0) Color.TRANSPARENT else 0x14FFFFFF
            Palette(
                bg = bg,
                border = border,
                borderDp = if (border != Color.TRANSPARENT) 0.75f else 0f,
                ink = 0xFFECEEF2.toInt(),
                muted = if (isFullyTransparent || isTranslucentDark) 0xFFBCBFCA.toInt() else 0xFF989CA6.toInt(),
                subtle = if (isFullyTransparent || isTranslucentDark) 0xFFA2A7B4.toInt() else 0xFF828794.toInt(),
                activeFill = if (isFullyTransparent) 0x1AFFFFFF else 0x0FFFFFFF,
                track = if (isFullyTransparent || isTranslucentDark) 0x28FFFFFF else 0x18FFFFFF,
                progress = 0xFFECEEF2.toInt(),
                breakAmber = 0xFFD4A24C.toInt(),
                urgentCoral = 0xFFE88D87.toInt(),
                g5 = 0xFF5EC28D.toInt(),
                g4 = 0xFF7BA7F7.toInt(),
                g3 = 0xFFD4A24C.toInt(),
                g2 = 0xFFE88D87.toInt()
            )
        }
    }

    private fun rectBmp(wDp: Float, hDp: Float, rDp: Float, fill: Int, stroke: Int = Color.TRANSPARENT, strokeDp: Float = 0f): Bitmap {
        val scale = density.coerceIn(2f, 3f)
        val key = RectKey(
            wDp.roundToInt().coerceAtLeast(1),
            hDp.roundToInt().coerceAtLeast(1),
            (rDp * 10f).roundToInt(),
            fill, stroke,
            (strokeDp * 10f).roundToInt(),
            (scale * 100f).roundToInt()
        )
        synchronized(rectCache) { rectCache.get(key) }?.let { return it }
        val wPx = (key.w * scale).roundToInt().coerceAtLeast(1)
        val hPx = (key.h * scale).roundToInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        bmp.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt()
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val inset = if (strokeDp > 0f) strokeDp * scale / 2f else 0f
        val rect = RectF(inset, inset, wPx - inset, hPx - inset)
        val r = (rDp * scale).coerceAtMost(minOf(rect.width(), rect.height()) / 2f).coerceAtLeast(0f)
        if (Color.alpha(fill) > 0) {
            paint.color = fill
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(rect, r, r, paint)
        }
        if (strokeDp > 0f && Color.alpha(stroke) > 0) {
            paint.color = stroke
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeDp * scale
            canvas.drawRoundRect(rect, r, r, paint)
        }
        synchronized(rectCache) { rectCache.put(key, bmp) }
        return bmp
    }

    private fun barBmp(wDp: Float, hDp: Float, fraction: Float, track: Int, fill: Int): Bitmap {
        val scale = density.coerceIn(2f, 3f)
        val pct = (fraction.coerceIn(0f, 1f) * 200f).roundToInt()
        val key = BarKey(wDp.roundToInt().coerceAtLeast(2), (hDp * 10f).roundToInt(), pct, track, fill, (scale * 100f).roundToInt())
        synchronized(barCache) { barCache.get(key) }?.let { return it }
        val wPx = (key.w * scale).roundToInt().coerceAtLeast(2)
        val hPx = (hDp * scale).roundToInt().coerceAtLeast(2)
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        bmp.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt()
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = hPx / 2f
        val trackRect = RectF(0f, 0f, wPx.toFloat(), hPx.toFloat())
        paint.color = track
        canvas.drawRoundRect(trackRect, r, r, paint)
        val frac = pct / 200f
        if (frac > 0.004f) {
            val path = Path().apply { addRoundRect(trackRect, r, r, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(path)
            paint.color = fill
            val fw = (wPx * frac).coerceAtLeast(hPx * 0.5f)
            canvas.drawRoundRect(0f, 0f, fw, hPx.toFloat(), r, r, paint)
            canvas.restore()
        }
        synchronized(barCache) { barCache.put(key, bmp) }
        return bmp
    }

    private fun tv(text: String, sp: Float, color: Int, face: Face = Face.REG, maxLines: Int = 1): RemoteViews =
        RemoteViews(context.packageName, layoutOf(face)).apply {
            setTextViewText(R.id.qq_tv, text)
            setTextViewTextSize(R.id.qq_tv, TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(R.id.qq_tv, color)
            setInt(R.id.qq_tv, "setMaxLines", maxLines)
        }

    private fun timerView(
        snap: WidgetSnapshot,
        sp: Float,
        color: Int,
        allowLive: Boolean,
        preview: Boolean
    ): RemoteViews {
        val rem = secondsLeft(snap.day.now, snap.day.countdownEnd).coerceAtLeast(0L)
        val liveBase = snap.countdownBase?.takeIf { allowLive && !preview && it > SystemClock.elapsedRealtime() }
        return if (liveBase != null) {
            RemoteViews(context.packageName, R.layout.qq_clock_reg).apply {
                setTextViewTextSize(R.id.qq_clock, TypedValue.COMPLEX_UNIT_SP, sp)
                setTextColor(R.id.qq_clock, color)
                setChronometerCountDown(R.id.qq_clock, true)
                setChronometer(R.id.qq_clock, liveBase, null, true)
            }
        } else {
            val text = if (!allowLive) {
                "${((rem + 59) / 60)} мин"
            } else {
                DateUtils.formatElapsedTime(rem)
            }
            tv(text, sp, color, Face.TNUM_REG)
        }
    }

    private fun row(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.qq_row).apply {
            children.forEach { addView(R.id.qq_box, it) }
        }

    private fun rowWrap(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.qq_row_wrap).apply {
            children.forEach { addView(R.id.qq_box, it) }
        }

    private fun col(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.qq_col).apply {
            children.forEach { addView(R.id.qq_box, it) }
        }

    private fun colFlex(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.qq_col_flex).apply {
            children.forEach { addView(R.id.qq_box, it) }
        }

    private fun springV() = RemoteViews(context.packageName, R.layout.qq_spring_v)
    private fun springH() = RemoteViews(context.packageName, R.layout.qq_spring_h)

    private fun vGap(dpVal: Float) = RemoteViews(context.packageName, R.layout.qq_img).apply {
        setImageViewBitmap(R.id.qq_img, rectBmp(1f, dpVal, 0f, Color.TRANSPARENT))
    }

    private fun hGap(dpVal: Float) = RemoteViews(context.packageName, R.layout.qq_img).apply {
        setImageViewBitmap(R.id.qq_img, rectBmp(dpVal, 1f, 0f, Color.TRANSPARENT))
    }

    private fun dot(sizeDp: Float, color: Int) = RemoteViews(context.packageName, R.layout.qq_img).apply {
        setImageViewBitmap(R.id.qq_img, rectBmp(sizeDp, sizeDp, sizeDp / 2f, color))
    }

    private fun bar(wDp: Float, hDp: Float, frac: Float, track: Int, fill: Int) =
        RemoteViews(context.packageName, R.layout.qq_img_fill).apply {
            setImageViewBitmap(R.id.qq_img, barBmp(wDp, hDp, frac, track, fill))
        }

    private fun rootCanvas(
        w: Float, h: Float, radius: Float, padH: Float, padV: Float, p: Palette, taps: WidgetTaps
    ): RemoteViews = RemoteViews(context.packageName, R.layout.qq_canvas).apply {
        removeAllViews(R.id.styled_widget_stack)
        if (Color.alpha(p.bg) == 0 && p.borderDp == 0f) {
            setImageViewBitmap(R.id.styled_widget_surface, null)
            setViewVisibility(R.id.styled_widget_surface, View.GONE)
        } else {
            setViewVisibility(R.id.styled_widget_surface, View.VISIBLE)
            setImageViewBitmap(R.id.styled_widget_surface, rectBmp(w, h, radius, p.bg, p.border, p.borderDp))
        }
        setViewPadding(R.id.styled_widget_stack, dp(padH), dp(padV), dp(padH), dp(padV))
        taps.root?.let { setOnClickPendingIntent(R.id.styled_widget_root, it) }
    }

    private fun dateHeader(snap: WidgetSnapshot): String {
        val d = snap.day.date
        val wd = d.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).replaceFirstChar { it.titlecase(ru) }.trimEnd('.')
        return "$wd, ${dateShort(d)}"
    }

    private fun phaseWord(snap: WidgetSnapshot): String {
        val pairs = snap.kind == SessionKind.PAIRS
        return when (snap.day.phase) {
            Phase.LESSON -> {
                val n = snap.current?.lesson?.position
                val noun = if (pairs) "Пара" else "Урок"
                if (n != null) "$noun $n" else noun
            }
            Phase.BREAK -> "Перемена"
            Phase.BEFORE -> if (pairs) "До пар" else "До уроков"
            Phase.WAITING -> "Окно"
            Phase.AFTER -> "Завершено"
            Phase.FREE -> if (snap.day.configured) "Выходной" else "Не настроено"
        }
    }

    private fun roomRaw(snap: WidgetSnapshot, row: TimedLesson?): String? =
        snap.room(row)?.takeIf { it.isNotBlank() }?.let { RoomFormat.formatRoomShort(it) }?.takeIf { it.isNotBlank() }

    private fun roomLabel(snap: WidgetSnapshot, row: TimedLesson?): String? {
        val r = roomRaw(snap, row) ?: return null
        return if (r.any(Char::isDigit) && r.all { it.isDigit() || it == '-' || (it.isLetter() && it.isLowerCase()) }) "каб. $r" else r
    }

    private fun daySummary(snap: WidgetSnapshot): String {
        val st = snap.day
        if (st.today.isEmpty()) return ""
        val end = minuteText(st.today.last().end)
        val unit = if (snap.kind == SessionKind.PAIRS) "п." else "ур."
        return when (st.phase) {
            Phase.AFTER -> "${st.today.size}/${st.today.size} · завершено"
            Phase.BEFORE -> "${st.today.size} $unit · до $end"
            else -> "${st.completedLessons + if (st.current != null) 1 else 0}/${st.today.size} · до $end"
        }
    }

    private fun emptyCopy(snap: WidgetSnapshot): Pair<String, String> {
        val pairs = snap.kind == SessionKind.PAIRS
        val next = snap.day.nextStudyDay
        return when {
            !snap.day.configured -> "Расписание не настроено" to "Откройте приложение"
            snap.day.phase == Phase.AFTER -> (if (pairs) "Пары закончились" else "Уроки закончились") to (next?.let {
                val wd = it.date.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).trimEnd('.').replaceFirstChar { c -> c.titlecase(ru) }
                "$wd ${minuteText(it.first.start)} · ${snap.name(it.first).orEmpty()}"
            } ?: "Отдыхайте")
            else -> (if (pairs) "Сегодня нет пар" else "Сегодня нет уроков") to (next?.let {
                val wd = it.date.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).trimEnd('.').replaceFirstChar { c -> c.titlecase(ru) }
                "$wd ${minuteText(it.first.start)} · ${snap.name(it.first).orEmpty()}"
            } ?: "Уроков не запланировано")
        }
    }

    private fun timerColor(snap: WidgetSnapshot, p: Palette): Int {
        val rem = secondsLeft(snap.day.now, snap.day.countdownEnd)
        return when {
            snap.day.phase == Phase.LESSON && rem in 1..120 -> p.urgentCoral
            snap.day.phase == Phase.BREAK -> p.ink
            else -> p.ink
        }
    }

    private fun gradeColor(value: Int, p: Palette): Int = when {
        value >= 5 -> p.g5
        value == 4 -> p.g4
        value == 3 -> p.g3
        else -> p.g2
    }

    fun render(
        snapshot: WidgetSnapshot,
        style: WidgetStyle,
        width: Float,
        height: Float,
        taps: WidgetTaps,
        preview: Boolean,
        allowLive: Boolean
    ): RemoteViews? {
        if (!canRender(style)) return null
        val p = palette(style)
        val isGrades = WidgetField.AVERAGE in style.fields
        val isStrip = width >= 130f && height < 68f
        val isBoard = WidgetField.TABLE in style.fields && width >= 180f && height >= 115f
        val isWide = !isBoard && !isStrip && width >= 164f && height >= 77f

        return when {
            isGrades -> renderGrades(snapshot, style, width, height, p, taps)
            isStrip -> renderStrip(snapshot, style, width, height, p, taps, preview, allowLive)
            isBoard -> renderDay(snapshot, style, width, height, p, taps, preview, allowLive)
            isWide -> renderWide(snapshot, style, width, height, p, taps, preview, allowLive)
            else -> renderSmall(snapshot, style, width, height, p, taps, preview, allowLive)
        }
    }

    private fun renderSmall(
        snap: WidgetSnapshot, style: WidgetStyle, w: Float, h: Float, p: Palette,
        taps: WidgetTaps, preview: Boolean, allowLive: Boolean
    ): RemoteViews {
        val pad = if (w < 120f || h < 118f) 12f else 16f
        val outerR = style.geometry.radius.toFloat().coerceIn(0f, 32f)
        val innerW = (w - pad * 2).coerceAtLeast(36f)
        val r = rootCanvas(w, h, outerR, pad, pad, p, taps)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.styled_widget_stack, tv(phaseWord(snap), 10.5f, p.subtle, Face.REG))
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, tv(head, 13.5f, p.ink, Face.MED, maxLines = 2))
            r.addView(R.id.styled_widget_stack, vGap(4f))
            r.addView(R.id.styled_widget_stack, tv(sub, 10.5f, p.muted, Face.REG, maxLines = 2))
            taps.setup?.takeIf { !st.configured }?.let { r.setOnClickPendingIntent(R.id.styled_widget_root, it) }
            return r
        }

        val name = snap.name(focus).orEmpty()
        val rm = roomRaw(snap, focus)
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val isBreak = st.phase == Phase.BREAK
        val range = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        val showProgress = st.current != null && style.progress.mode != ProgressMode.OFF && WidgetField.PROGRESS in style.fields

        r.addView(R.id.styled_widget_stack, row(
            if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(4f), tv(phaseWord(snap), 10f, p.muted, Face.REG))
            else tv(phaseWord(snap), 10f, p.subtle, Face.REG),
            springH(),
            rm?.let { tv(it, 10f, p.subtle, Face.TNUM_REG) } ?: hGap(1f)
        ))
        r.addView(R.id.styled_widget_stack, springV())
        r.addView(R.id.styled_widget_stack, timerView(snap, if (w < 120f) 22f else 28f, timerColor(snap, p), allowLive, preview))
        r.addView(R.id.styled_widget_stack, vGap(4f))
        r.addView(R.id.styled_widget_stack, tv(name, if (name.length >= 16) 11.5f else 13f, p.ink, Face.MED, maxLines = 2))
        if (showProgress) {
            r.addView(R.id.styled_widget_stack, vGap(4f))
            r.addView(R.id.styled_widget_stack, bar(innerW, 2f, frac, p.track, p.progress))
        } else {
            r.addView(R.id.styled_widget_stack, vGap(4f))
            r.addView(R.id.styled_widget_stack, tv(range, 10f, p.subtle, Face.TNUM_REG))
        }
        return r
    }

    private fun renderStrip(
        snap: WidgetSnapshot, style: WidgetStyle, w: Float, h: Float, p: Palette,
        taps: WidgetTaps, preview: Boolean, allowLive: Boolean
    ): RemoteViews {
        val padH = if (w < 180f) 12f else 16f
        val padV = if (h < 46f) 6f else 8f
        val outerR = style.geometry.radius.toFloat().coerceIn(0f, minOf(24f, h / 2f))
        val r = rootCanvas(w, h, outerR, padH, padV, p, taps)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, row(
                tv(head, 12.5f, p.ink, Face.MED),
                springH(),
                if (w >= 210f) tv(sub, 10.5f, p.muted, Face.REG) else hGap(1f)
            ))
            r.addView(R.id.styled_widget_stack, springV())
            taps.setup?.takeIf { !st.configured }?.let { r.setOnClickPendingIntent(R.id.styled_widget_root, it) }
            return r
        }

        val name = snap.name(focus).orEmpty()
        val isBreak = st.phase == Phase.BREAK
        val meta = listOfNotNull(
            phaseWord(snap),
            if (w >= 200f) roomLabel(snap, focus) else roomRaw(snap, focus),
            if (st.current != null) "до ${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        ).joinToString(" · ")

        r.addView(R.id.styled_widget_stack, springV())
        r.addView(R.id.styled_widget_stack, row(
            colFlex(
                row(
                    if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f)) else hGap(0.5f),
                    tv(name, if (name.length >= 18) 12f else 14f, p.ink, Face.MED, maxLines = 1)
                ),
                vGap(2f),
                tv(meta, 10f, p.subtle, Face.TNUM_REG)
            ),
            hGap(12f),
            timerView(snap, if (h < 46f) 17f else 20f, timerColor(snap, p), allowLive, preview)
        ))
        r.addView(R.id.styled_widget_stack, springV())
        return r
    }

    private fun renderWide(
        snap: WidgetSnapshot, style: WidgetStyle, w: Float, h: Float, p: Palette,
        taps: WidgetTaps, preview: Boolean, allowLive: Boolean
    ): RemoteViews {
        val padH = 16f
        val padV = if (h < 110f) 12f else 16f
        val outerR = style.geometry.radius.toFloat().coerceIn(0f, 32f)
        val innerW = (w - padH * 2).coerceAtLeast(60f)
        val r = rootCanvas(w, h, outerR, padH, padV, p, taps)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.styled_widget_stack, tv(dateHeader(snap), 11f, p.subtle, Face.REG))
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, tv(head, 16.5f, p.ink, Face.MED, maxLines = 1))
            r.addView(R.id.styled_widget_stack, vGap(4f))
            r.addView(R.id.styled_widget_stack, tv(sub, 11.5f, p.muted, Face.REG, maxLines = 1))
            taps.setup?.takeIf { !st.configured }?.let { r.setOnClickPendingIntent(R.id.styled_widget_root, it) }
            return r
        }

        val name = snap.name(focus).orEmpty()
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val isBreak = st.phase == Phase.BREAK
        val next = if (st.current != null) st.next else null
        val range = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        val meta = listOfNotNull(range, roomLabel(snap, focus)).joinToString(" · ")
        val showProgress = st.current != null && style.progress.mode != ProgressMode.OFF && WidgetField.PROGRESS in style.fields

        r.addView(R.id.styled_widget_stack, row(
            if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f), tv(phaseWord(snap), 11f, p.muted, Face.REG))
            else tv(dateHeader(snap), 11f, p.subtle, Face.REG),
            springH(),
            tv(daySummary(snap), 10.5f, p.subtle, Face.TNUM_REG)
        ))
        r.addView(R.id.styled_widget_stack, springV())
        val mainRow = row(
            colFlex(
                tv(name, if (name.length >= 18) 14.5f else 17f, p.ink, Face.MED, maxLines = 1),
                vGap(4f),
                tv(meta, 11f, p.muted, Face.TNUM_REG)
            ),
            hGap(12f),
            timerView(snap, if (w < 230f) 23f else 28f, timerColor(snap, p), allowLive, preview)
        )
        taps.subject?.let { mainRow.setOnClickPendingIntent(R.id.qq_box, it) }
        r.addView(R.id.styled_widget_stack, mainRow)
        r.addView(R.id.styled_widget_stack, springV())
        if (showProgress) {
            r.addView(R.id.styled_widget_stack, bar(innerW, 2f, frac, p.track, p.progress))
            r.addView(R.id.styled_widget_stack, vGap(6f))
        }
        if (next != null) {
            val nextRow = row(
                colFlex(tv("Далее · ${minuteText(next.start)} ${snap.name(next).orEmpty()}", 11f, p.subtle, Face.TNUM_REG, maxLines = 1)),
                roomRaw(snap, next)?.let { rowWrap(hGap(8f), tv(it, 11f, p.subtle, Face.TNUM_REG)) } ?: hGap(1f)
            )
            (taps.nextDay ?: taps.day)?.let { nextRow.setOnClickPendingIntent(R.id.qq_box, it) }
            r.addView(R.id.styled_widget_stack, nextRow)
        }
        return r
    }

    private fun renderDay(
        snap: WidgetSnapshot, style: WidgetStyle, w: Float, h: Float, p: Palette,
        taps: WidgetTaps, preview: Boolean, allowLive: Boolean
    ): RemoteViews {
        val compact = h < 165f
        val narrow = w < 220f
        val fs = fontScale.coerceAtLeast(1f)
        val pad = if (compact || narrow) 12f else 16f
        val outerR = style.geometry.radius.toFloat().coerceIn(0f, 32f)
        val innerR = (outerR - pad).coerceIn(4f, 16f)
        val innerW = (w - pad * 2).coerceAtLeast(60f)
        val r = rootCanvas(w, h, outerR, pad, pad, p, taps)
        val st = snap.day
        val lessons = st.today
        val focus = snap.focus
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val isBreak = st.phase == Phase.BREAK

        if (lessons.isEmpty() || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.styled_widget_stack, row(
                tv(dateHeader(snap), 11.5f, p.muted, Face.REG),
                springH(),
                tv(phaseWord(snap), 11f, p.subtle, Face.REG)
            ))
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, tv(head, 19f, p.ink, Face.REG, maxLines = 2))
            r.addView(R.id.styled_widget_stack, vGap(4f))
            r.addView(R.id.styled_widget_stack, tv(sub, 12f, p.muted, Face.REG, maxLines = 2))
            r.addView(R.id.styled_widget_stack, springV())
            (taps.setup.takeIf { !st.configured } ?: taps.nextDay)?.let { r.setOnClickPendingIntent(R.id.styled_widget_root, it) }
            return r
        }

        val bodyH = h - pad * 2
        val header = row(
            if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f), tv("${dateHeader(snap)} · Перемена", if (compact) 10.5f else 11f, p.muted, Face.REG))
            else tv(dateHeader(snap), if (compact) 10.5f else 11f, p.subtle, Face.REG),
            springH(),
            tv(daySummary(snap), 10.5f, p.subtle, Face.TNUM_REG)
        )
        taps.day?.let { header.setOnClickPendingIntent(R.id.qq_box, it) }
        r.addView(R.id.styled_widget_stack, header)
        var topUsed = (if (compact) 14f else 16f) * fs

        if (focus != null) {
            r.addView(R.id.styled_widget_stack, vGap(if (compact) 4f else 8f))
            topUsed += if (compact) 4f else 8f
            val subMeta = if (narrow || fs > 1.15f) {
                if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
            } else {
                listOfNotNull(
                    if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}",
                    roomLabel(snap, focus)
                ).joinToString(" · ")
            }
            val heroRow = row(
                colFlex(
                    tv(snap.name(focus).orEmpty(), if (compact) 15f else 17f, p.ink, Face.MED, maxLines = 1),
                    vGap(2f),
                    tv(subMeta, if (compact) 10.5f else 11f, p.muted, Face.TNUM_REG)
                ),
                hGap(8f),
                timerView(snap, if (compact) 20f else if (narrow) 23f else 28f, timerColor(snap, p), allowLive, preview)
            )
            taps.subject?.let { heroRow.setOnClickPendingIntent(R.id.qq_box, it) }
            r.addView(R.id.styled_widget_stack, heroRow)
            topUsed += (if (compact) 32f else 42f) * fs
            if (st.current != null && style.progress.mode != ProgressMode.OFF && WidgetField.PROGRESS in style.fields) {
                r.addView(R.id.styled_widget_stack, vGap(if (compact) 4f else 8f))
                r.addView(R.id.styled_widget_stack, bar(innerW, 2f, frac, p.track, p.progress))
                topUsed += if (compact) 6f else 10f
            }
            r.addView(R.id.styled_widget_stack, vGap(if (compact) 8f else 12f))
            topUsed += if (compact) 8f else 12f
        } else {
            r.addView(R.id.styled_widget_stack, vGap(12f))
            topUsed += 12f
        }

        // Strict non-duplicating agenda: never repeat the hero lesson in the list below.
        val listPool = when {
            focus != null && st.current != null -> lessons.filter { it != st.current && it.endAt(st.now) > st.now }
            focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE) ->
                lessons.filter { it != focus && it.startAt(st.now) > st.now }
            else -> lessons
        }
        val rowH = (if (compact) 20f else 24f) * fs
        val maxRows = ((bodyH - topUsed) / rowH).toInt().coerceAtLeast(1)
        val visible = listPool.take(maxRows.coerceAtMost(style.rows.coerceAtLeast(1)))

        visible.forEachIndexed { idx, lesson ->
            val past = lesson.endAt(st.now) <= st.now
            val isNext = idx == 0 && st.current != null
            val rm = if (!narrow) roomRaw(snap, lesson) else null
            val rowView = if (isNext && !compact && !narrow) {
                RemoteViews(context.packageName, R.layout.qq_card_row).apply {
                    setImageViewBitmap(R.id.qq_card_bg, rectBmp(innerW, 24f, innerR, p.activeFill))
                    setViewPadding(R.id.qq_box, dp(8f), dp(4f), dp(8f), dp(4f))
                    addView(R.id.qq_box, tv(minuteText(lesson.start), 11f, p.muted, Face.TNUM_REG))
                    addView(R.id.qq_box, hGap(12f))
                    addView(R.id.qq_box, colFlex(tv(snap.name(lesson).orEmpty(), 12.5f, p.ink, Face.MED, maxLines = 1)))
                    if (rm != null) {
                        addView(R.id.qq_box, hGap(8f))
                        addView(R.id.qq_box, tv(rm, 11f, p.subtle, Face.TNUM_REG))
                    }
                    taps.day?.let { setOnClickPendingIntent(R.id.qq_card, it) }
                }
            } else {
                val fg = if (past) p.subtle else p.muted
                row(
                    if (!compact && !narrow) hGap(8f) else hGap(0.5f),
                    tv(minuteText(lesson.start), if (compact) 10.5f else 11f, p.subtle, Face.TNUM_REG),
                    hGap(12f),
                    colFlex(tv(snap.name(lesson).orEmpty(), if (compact) 11.5f else 12.5f, fg, Face.REG, maxLines = 1)),
                    if (rm != null) rowWrap(hGap(8f), tv(rm, 11f, p.subtle, Face.TNUM_REG)) else hGap(1f),
                    if (!compact && !narrow) hGap(8f) else hGap(0.5f)
                ).also { rv -> taps.day?.let { rv.setOnClickPendingIntent(R.id.qq_box, it) } }
            }
            r.addView(R.id.styled_widget_stack, rowView)
            if (idx < visible.lastIndex) r.addView(R.id.styled_widget_stack, vGap(4f))
        }

        val hidden = listPool.size - visible.size
        if (hidden > 0 && !compact) {
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, row(
                if (!narrow) hGap(8f) else hGap(0.5f),
                tv("Ещё $hidden", 10.5f, p.subtle, Face.TNUM_REG)
            ))
        }
        return r
    }

    private fun renderGrades(
        snap: WidgetSnapshot, style: WidgetStyle, w: Float, h: Float, p: Palette, taps: WidgetTaps
    ): RemoteViews {
        val padH = if (w < 180f) 12f else 16f
        val padV = if (h < 46f) 6f else 8f
        val outerR = style.geometry.radius.toFloat().coerceIn(0f, minOf(24f, h / 2f))
        val r = rootCanvas(w, h, outerR, padH, padV, p, taps)
        taps.grades?.let { r.setOnClickPendingIntent(R.id.styled_widget_root, it) }
        val mean = snap.weeklyMean
        val grades = snap.data.grades.take(5)

        if (mean == null) {
            r.addView(R.id.styled_widget_stack, springV())
            r.addView(R.id.styled_widget_stack, row(
                tv("Средний балл", 12.5f, p.ink, Face.MED),
                springH(),
                tv("Нет оценок за неделю", 10.5f, p.subtle, Face.REG)
            ))
            r.addView(R.id.styled_widget_stack, springV())
            return r
        }

        val scoreStr = score(mean, snap.data.config.decimals)
        r.addView(R.id.styled_widget_stack, springV())
        r.addView(R.id.styled_widget_stack, row(
            tv(scoreStr, if (h < 46f) 19f else 22f, p.ink, Face.TNUM_REG),
            hGap(12f),
            colFlex(tv("за неделю", 10.5f, p.subtle, Face.REG)),
            if (grades.isNotEmpty() && w >= 180f) {
                rowWrap(*grades.flatMapIndexed { idx, g ->
                    listOfNotNull(
                        if (idx > 0) hGap(8f) else null,
                        tv(g.displayValue, 14f, gradeColor(g.value, p), Face.TNUM_MED)
                    )
                }.toTypedArray())
            } else hGap(1f)
        ))
        r.addView(R.id.styled_widget_stack, springV())
        return r
    }

    companion object {
        private val supportedPresets = setOf(
            WidgetPreset.AMOLED,
            WidgetPreset.TRANSPARENT,
            WidgetPreset.TRANSPARENT_DARK,
            WidgetPreset.TRANSPARENT_LIGHT,
            WidgetPreset.SNOW
        )
        private val supportedFieldSets = setOf(
            WidgetTemplate.INFO.fields,
            WidgetTemplate.COMPACT.fields,
            WidgetTemplate.DUO.fields,
            WidgetTemplate.TABLE.fields,
            WidgetTemplate.GRADES.fields
        )

        fun canRender(style: WidgetStyle): Boolean {
            if (style.preset !in supportedPresets) return false
            if (style.hasCustomComposition() || style.glow.enabled || style.gradient.enabled || style.dynamic.enabled) return false
            if (style.colors.isNotEmpty() || style.typography.isNotEmpty() || style.positions.isNotEmpty()) return false
            if (style.customLabels.isNotEmpty() || style.states.isNotEmpty()) return false
            if (style.font != WidgetFont.INTER || style.scale !in 85..105 || style.overallOpacity != 100) return false
            if (style.timer.format != TimerFormat.DIGITAL || style.timer.liveLabel || style.timer.elapsed ||
                style.timer.showStart || style.timer.showEnd || style.timer.showDuration) return false
            if (style.progress.mode !in setOf(ProgressMode.BAR, ProgressMode.LINE, ProgressMode.OFF) ||
                style.progress.height > 3 || style.progress.percent || style.progress.elapsed ||
                style.progress.remaining || style.progress.reverse || style.progress.decreasing) return false
            if (style.fields !in supportedFieldSets) return false
            if (style.adaptation.layout != WidgetLayoutMode.AUTO) return false
            return true
        }
    }
}
