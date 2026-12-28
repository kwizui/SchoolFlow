package app.schoolflow.debug.widgets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.RemoteViews
import app.schoolflow.R
import app.schoolflow.domain.Phase
import app.schoolflow.domain.elapsedFraction
import app.schoolflow.domain.minuteText
import app.schoolflow.domain.secondsLeft
import app.schoolflow.ui.dateShort
import app.schoolflow.ui.ru
import app.schoolflow.ui.score
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetSnapshot
import java.time.format.TextStyle as JavaTextStyle
import kotlin.math.roundToInt

internal enum class DesignVariant(val code: String, val label: String, val subtitle: String) {
    BEFORE("before", "До (2.9.0)", "Текущий продакшен-рендерер"),
    A("A", "A · Editorial", "Чистый AMOLED #000000, без карточек и рамок, монохромная типографика"),
    B("B", "B · Pixel Split", "Сетка как на Pixel: колонка времени слева, мягкая подсветка активного урока"),
    C("C", "C · Hairline Ledger", "Швейцарская таблица: без дубля урока, таймер прямо в строке, максимум уроков")
}

internal enum class SurfaceMode(val key: String, val label: String) {
    AMOLED("amoled", "AMOLED #000000"),
    TRANS_DARK("trans_dark", "Прозрачный (тёмные обои)"),
    TRANS_LIGHT("trans_light", "Прозрачный (светлые обои)")
}

internal class WidgetVariantRenderers(private val context: Context) {
    private val density get() = context.resources.displayMetrics.density

    private fun dp(v: Float): Int = (v * density).roundToInt()
    private fun dp(v: Int): Int = (v * density).roundToInt()

    private enum class Weight { REG, MED, SEMI, BOLD }

    private fun tvLayout(w: Weight, tnum: Boolean): Int = when {
        tnum && w == Weight.REG -> R.layout.debug_tnum_regular
        tnum && w == Weight.MED -> R.layout.debug_tnum_medium
        tnum -> R.layout.debug_tnum_semibold
        w == Weight.REG -> R.layout.debug_tv_regular
        w == Weight.MED -> R.layout.debug_tv_medium
        w == Weight.SEMI -> R.layout.debug_tv_semibold
        else -> R.layout.debug_tv_bold
    }

    private fun tv(
        text: String,
        sp: Float,
        color: Int,
        weight: Weight = Weight.REG,
        tnum: Boolean = false,
        maxLines: Int = 1
    ): RemoteViews = RemoteViews(context.packageName, tvLayout(weight, tnum)).apply {
        setTextViewText(R.id.dbg_tv, text)
        setTextViewTextSize(R.id.dbg_tv, TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(R.id.dbg_tv, color)
        setInt(R.id.dbg_tv, "setMaxLines", maxLines)
    }

    private fun row(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_row).apply {
            children.forEach { addView(R.id.dbg_box, it) }
        }

    private fun rowWrap(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_row_wrap).apply {
            children.forEach { addView(R.id.dbg_box, it) }
        }

    private fun col(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_col).apply {
            children.forEach { addView(R.id.dbg_box, it) }
        }

    private fun colEnd(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_col_end).apply {
            children.forEach { addView(R.id.dbg_box, it) }
        }

    private fun colFlex(vararg children: RemoteViews): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_col_flex).apply {
            children.forEach { addView(R.id.dbg_box, it) }
        }

    private fun spring() = RemoteViews(context.packageName, R.layout.debug_widget_spring)
    private fun hSpring() = RemoteViews(context.packageName, R.layout.debug_widget_hspring)

    private fun roundRectBitmap(
        widthDp: Float,
        heightDp: Float,
        radiusDp: Float,
        fill: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f
    ): Bitmap {
        val scale = density.coerceIn(2f, 3f)
        val wPx = (widthDp * scale).roundToInt().coerceAtLeast(1)
        val hPx = (heightDp * scale).roundToInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        bmp.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt()
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val inset = if (strokeDp > 0f) strokeDp * scale / 2f else 0f
        val rect = RectF(inset, inset, wPx - inset, hPx - inset)
        val r = (radiusDp * scale).coerceAtMost(minOf(rect.width(), rect.height()) / 2f).coerceAtLeast(0f)
        if (Color.alpha(fill) > 0) {
            paint.color = fill
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(rect, r, r, paint)
        }
        if (strokeDp > 0f && Color.alpha(strokeColor) > 0) {
            paint.color = strokeColor
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeDp * scale
            canvas.drawRoundRect(rect, r, r, paint)
        }
        return bmp
    }

    private fun progressBitmap(
        widthDp: Float,
        heightDp: Float,
        fraction: Float,
        trackColor: Int,
        fillColor: Int
    ): Bitmap {
        val scale = density.coerceIn(2f, 3f)
        val wPx = (widthDp * scale).roundToInt().coerceAtLeast(2)
        val hPx = (heightDp * scale).roundToInt().coerceAtLeast(2)
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        bmp.density = (DisplayMetrics.DENSITY_DEFAULT * scale).roundToInt()
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = hPx / 2f
        val track = RectF(0f, 0f, wPx.toFloat(), hPx.toFloat())
        paint.color = trackColor
        canvas.drawRoundRect(track, r, r, paint)
        val clamped = fraction.coerceIn(0f, 1f)
        if (clamped > 0.005f) {
            val path = Path().apply { addRoundRect(track, r, r, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(path)
            paint.color = fillColor
            val fillW = (wPx * clamped).coerceAtLeast(hPx.toFloat() * 0.5f)
            canvas.drawRoundRect(0f, 0f, fillW, hPx.toFloat(), r, r, paint)
            canvas.restore()
        }
        return bmp
    }

    private fun gapV(dpVal: Float): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBitmap(1f, dpVal, 0f, Color.TRANSPARENT))
        }

    private fun gapH(dpVal: Float): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBitmap(dpVal, 1f, 0f, Color.TRANSPARENT))
        }

    private fun barFill(widthDp: Float, heightDp: Float, fraction: Float, trackColor: Int, fillColor: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img_fill).apply {
            setImageViewBitmap(R.id.dbg_img, progressBitmap(widthDp, heightDp, fraction, trackColor, fillColor))
        }

    private fun hairline(widthDp: Float, color: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img_fill).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBitmap(widthDp, 0.75f, 0f, color))
        }

    private fun dot(sizeDp: Float, color: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBitmap(sizeDp, sizeDp, sizeDp / 2f, color))
        }

    private fun vRail(widthDp: Float, heightDp: Float, color: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBitmap(widthDp, heightDp, widthDp / 2f, color))
        }

    private fun rootCanvas(
        widthDp: Float,
        heightDp: Float,
        radiusDp: Float,
        bgColor: Int,
        borderColor: Int,
        borderDp: Float,
        padH: Float,
        padV: Float
    ): RemoteViews = RemoteViews(context.packageName, R.layout.debug_widget_canvas).apply {
        if (Color.alpha(bgColor) == 0 && borderDp == 0f) {
            setViewVisibility(R.id.dbg_surface, View.GONE)
        } else {
            setViewVisibility(R.id.dbg_surface, View.VISIBLE)
            setImageViewBitmap(R.id.dbg_surface, roundRectBitmap(widthDp, heightDp, radiusDp, bgColor, borderColor, borderDp))
        }
        setViewPadding(R.id.dbg_body, dp(padH), dp(padV), dp(padH), dp(padV))
    }

    private data class Tokens(
        val bg: Int,
        val border: Int,
        val borderDp: Float,
        val fg: Int,
        val secondary: Int,
        val tertiary: Int,
        val activeRow: Int,
        val hairline: Int,
        val track: Int,
        val progress: Int,
        val accent: Int,
        val breakAccent: Int,
        val grade5: Int,
        val grade4: Int,
        val grade3: Int,
        val grade2: Int,
        val onLight: Boolean
    )

    private fun tokens(variant: DesignVariant, surface: SurfaceMode): Tokens {
        val isLight = surface == SurfaceMode.TRANS_LIGHT
        val isTransparent = surface != SurfaceMode.AMOLED
        val bg = when {
            isTransparent -> Color.TRANSPARENT
            else -> Color.BLACK // Pure AMOLED #000000
        }
        return when (variant) {
            DesignVariant.A, DesignVariant.BEFORE -> Tokens(
                bg = bg,
                border = if (!isTransparent) 0xFF1A1C21.toInt() else Color.TRANSPARENT,
                borderDp = if (!isTransparent) 0.5f else 0f,
                fg = if (isLight) 0xFF111216.toInt() else 0xFFF4F4F5.toInt(),
                secondary = if (isLight) 0xFF4B4F5A.toInt() else 0xFF8E9199.toInt(),
                tertiary = if (isLight) 0xFF6B707B.toInt() else 0xFF5A5D66.toInt(),
                activeRow = Color.TRANSPARENT,
                hairline = if (isLight) 0x22000000 else 0xFF1A1C21.toInt(),
                track = if (isLight) 0x26000000 else 0xFF202228.toInt(),
                progress = if (isLight) 0xFF111216.toInt() else 0xFFF4F4F5.toInt(),
                accent = if (isLight) 0xFF2563EB.toInt() else 0xFF7AA2F7.toInt(),
                breakAccent = if (isLight) 0xFFB45309.toInt() else 0xFFD9A74B.toInt(),
                grade5 = if (isLight) 0xFF16A34A.toInt() else 0xFF5DC98A.toInt(),
                grade4 = if (isLight) 0xFF2563EB.toInt() else 0xFF6CA6F0.toInt(),
                grade3 = if (isLight) 0xFFB45309.toInt() else 0xFFE0B252.toInt(),
                grade2 = if (isLight) 0xFFDC2626.toInt() else 0xFFE07068.toInt(),
                onLight = isLight
            )
            DesignVariant.B -> Tokens(
                bg = bg,
                border = if (!isTransparent) 0xFF1F2228.toInt() else Color.TRANSPARENT,
                borderDp = if (!isTransparent) 0.5f else 0f,
                fg = if (isLight) 0xFF111318.toInt() else 0xFFF2F3F5.toInt(),
                secondary = if (isLight) 0xFF474B55.toInt() else 0xFF9397A1.toInt(),
                tertiary = if (isLight) 0xFF6A707C.toInt() else 0xFF5E626B.toInt(),
                activeRow = if (isLight) 0x16000000 else 0xFF15181F.toInt(),
                hairline = if (isLight) 0x1E000000 else 0xFF1F2228.toInt(),
                track = if (isLight) 0x22000000 else 0xFF23262E.toInt(),
                progress = if (isLight) 0xFF15803D.toInt() else 0xFF62C08A.toInt(),
                accent = if (isLight) 0xFF15803D.toInt() else 0xFF62C08A.toInt(),
                breakAccent = if (isLight) 0xFFB45309.toInt() else 0xFFD9A74B.toInt(),
                grade5 = if (isLight) 0xFF15803D.toInt() else 0xFF62C08A.toInt(),
                grade4 = if (isLight) 0xFF1D4ED8.toInt() else 0xFF72AEF5.toInt(),
                grade3 = if (isLight) 0xFFA16207.toInt() else 0xFFDDB055.toInt(),
                grade2 = if (isLight) 0xFFB91C1C.toInt() else 0xFFDF6F68.toInt(),
                onLight = isLight
            )
            DesignVariant.C -> Tokens(
                bg = bg,
                border = if (!isTransparent) 0xFF1C1E24.toInt() else Color.TRANSPARENT,
                borderDp = if (!isTransparent) 0.5f else 0f,
                fg = if (isLight) 0xFF0E1013.toInt() else 0xFFF5F5F5.toInt(),
                secondary = if (isLight) 0xFF454952.toInt() else 0xFF8C8F98.toInt(),
                tertiary = if (isLight) 0xFF6C717D.toInt() else 0xFF565A63.toInt(),
                activeRow = Color.TRANSPARENT,
                hairline = if (isLight) 0x20000000 else 0xFF1D2026.toInt(),
                track = if (isLight) 0x20000000 else 0xFF22252C.toInt(),
                progress = if (isLight) 0xFF0E1013.toInt() else 0xFFF5F5F5.toInt(),
                accent = if (isLight) 0xFF0E1013.toInt() else 0xFFF5F5F5.toInt(),
                breakAccent = if (isLight) 0xFFB45309.toInt() else 0xFFD9A74B.toInt(),
                grade5 = if (isLight) 0xFF16A34A.toInt() else 0xFF5DC98A.toInt(),
                grade4 = if (isLight) 0xFF2563EB.toInt() else 0xFF6CA6F0.toInt(),
                grade3 = if (isLight) 0xFFB45309.toInt() else 0xFFE0B252.toInt(),
                grade2 = if (isLight) 0xFFDC2626.toInt() else 0xFFE07068.toInt(),
                onLight = isLight
            )
        }
    }

    private fun timerString(snapshot: WidgetSnapshot): String {
        val rem = secondsLeft(snapshot.day.now, snapshot.day.countdownEnd).coerceAtLeast(0L)
        val h = rem / 3600
        val m = (rem % 3600) / 60
        val s = rem % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun shortWeekday(snapshot: WidgetSnapshot): String {
        val day = snapshot.day.date
        val wd = day.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).replaceFirstChar { it.titlecase(ru) }.trimEnd('.')
        return "$wd, ${dateShort(day)}"
    }

    private fun phaseLabel(snapshot: WidgetSnapshot): String = when (snapshot.day.phase) {
        Phase.LESSON -> "Урок ${snapshot.current?.lesson?.position ?: ""}".trim()
        Phase.BREAK -> "Перемена"
        Phase.BEFORE -> "До уроков"
        Phase.WAITING -> "Окно"
        Phase.AFTER -> "День завершён"
        Phase.FREE -> if (snapshot.day.configured) "Выходной" else "Не настроено"
    }

    private fun roomShort(snapshot: WidgetSnapshot, row: app.schoolflow.domain.TimedLesson?): String? =
        snapshot.room(row)?.takeIf { it.isNotBlank() }

    private fun roomLabel(snapshot: WidgetSnapshot, row: app.schoolflow.domain.TimedLesson?): String? {
        val r = roomShort(snapshot, row) ?: return null
        return if (r.all { it.isDigit() || it == '-' || it.isLetter() && it.isLowerCase() } && r.any(Char::isDigit)) "каб. $r" else r
    }

    private fun gradeColor(value: Int, t: Tokens): Int = when {
        value >= 5 -> t.grade5
        value == 4 -> t.grade4
        value == 3 -> t.grade3
        else -> t.grade2
    }

    private fun lessonCountWord(n: Int): String = when {
        n % 100 in 11..14 -> "$n уроков"
        n % 10 == 1 -> "$n урок"
        n % 10 in 2..4 -> "$n урока"
        else -> "$n уроков"
    }

    private fun footerSummary(snapshot: WidgetSnapshot): String {
        val st = snapshot.day
        if (st.today.isEmpty()) return ""
        val end = minuteText(st.today.last().end)
        return when (st.phase) {
            Phase.AFTER -> "${st.today.size} из ${st.today.size} · завершено"
            Phase.BEFORE -> "${lessonCountWord(st.today.size)} · до $end"
            else -> "${st.completedLessons + if (st.current != null) 1 else 0} из ${st.today.size} · до $end"
        }
    }

    private fun emptyCopy(snapshot: WidgetSnapshot): Pair<String, String> {
        val next = snapshot.day.nextStudyDay
        return when {
            !snapshot.day.configured -> "Нет расписания" to "Откройте приложение"
            snapshot.day.phase == Phase.AFTER -> "Уроки закончились" to (next?.let {
                "Завтра ${minuteText(it.first.start)} · ${snapshot.name(it.first).orEmpty()}"
            } ?: "Отдыхайте")
            else -> "Сегодня выходной" to (next?.let {
                val wd = it.date.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).trimEnd('.')
                "${wd.replaceFirstChar { c -> c.titlecase(ru) }} ${minuteText(it.first.start)} · ${snapshot.name(it.first).orEmpty()}"
            } ?: "Уроков не запланировано")
        }
    }

    fun render(
        kind: WidgetKind,
        variant: DesignVariant,
        snapshot: WidgetSnapshot,
        widthDp: Float,
        heightDp: Float,
        surface: SurfaceMode
    ): RemoteViews {
        val t = tokens(variant, surface)
        return when (kind) {
            WidgetKind.SMALL -> renderSmall(variant, snapshot, widthDp, heightDp, t)
            WidgetKind.STRIP -> renderStrip(variant, snapshot, widthDp, heightDp, t)
            WidgetKind.WIDE -> renderWide(variant, snapshot, widthDp, heightDp, t)
            WidgetKind.DAY -> renderDay(variant, snapshot, widthDp, heightDp, t)
            WidgetKind.GRADES -> renderGrades(variant, snapshot, widthDp, heightDp, t)
        }
    }

    // -------------------------------------------------------------------------
    // SMALL (2×2)
    // -------------------------------------------------------------------------
    private fun renderSmall(v: DesignVariant, snap: WidgetSnapshot, w: Float, h: Float, t: Tokens): RemoteViews {
        val radius = when (v) { DesignVariant.B -> 26f; DesignVariant.C -> 20f; else -> 24f }
        val padH = if (w < 120f) 12f else 14f
        val padV = if (h < 118f) 11f else 13f
        val innerW = (w - padH * 2).coerceAtLeast(40f)
        val root = rootCanvas(w, h, radius, t.bg, t.border, t.borderDp, padH, padV)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            root.addView(R.id.dbg_body, tv(phaseLabel(snap), 10.5f, t.secondary, Weight.MED))
            root.addView(R.id.dbg_body, spring())
            root.addView(R.id.dbg_body, tv(head, 14f, t.fg, Weight.SEMI, maxLines = 2))
            root.addView(R.id.dbg_body, gapV(3f))
            root.addView(R.id.dbg_body, tv(sub, 10.5f, t.secondary, Weight.REG, maxLines = 2))
            return root
        }

        val name = snap.name(focus).orEmpty()
        val roomCompact = roomShort(snap, focus)
        val timer = timerString(snap)
        val fraction = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val dotColor = if (st.phase == Phase.BREAK) t.breakAccent else t.accent
        val interval = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"

        when (v) {
            DesignVariant.A, DesignVariant.BEFORE -> {
                root.addView(R.id.dbg_body, row(
                    dot(5.5f, dotColor), gapH(5f),
                    tv(phaseLabel(snap), 10.5f, t.secondary, Weight.MED),
                    hSpring(),
                    roomCompact?.let { tv(it, 10f, t.tertiary, Weight.REG, tnum = true) } ?: gapH(1f)
                ))
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, tv(timer, if (w < 120f) 21f else 24f, t.fg, Weight.SEMI, tnum = true))
                root.addView(R.id.dbg_body, gapV(5f))
                root.addView(R.id.dbg_body, tv(name, 13f, t.fg, Weight.MED, maxLines = 2))
                root.addView(R.id.dbg_body, gapV(3f))
                root.addView(R.id.dbg_body, tv(interval, 10.5f, t.secondary, Weight.REG, tnum = true))
            }
            DesignVariant.B -> {
                root.addView(R.id.dbg_body, row(
                    tv(phaseLabel(snap), 10f, t.secondary, Weight.MED),
                    hSpring(),
                    dot(6f, dotColor)
                ))
                root.addView(R.id.dbg_body, gapV(6f))
                root.addView(R.id.dbg_body, tv(name, 14f, t.fg, Weight.SEMI, maxLines = 2))
                root.addView(R.id.dbg_body, gapV(2f))
                root.addView(R.id.dbg_body, tv(listOfNotNull(interval, roomCompact).joinToString(" · "), 10f, t.secondary, Weight.REG, maxLines = 1))
                root.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    root.addView(R.id.dbg_body, barFill(innerW, 2.5f, fraction, t.track, t.progress))
                    root.addView(R.id.dbg_body, gapV(6f))
                }
                root.addView(R.id.dbg_body, row(
                    tv(timer, 20f, t.fg, Weight.SEMI, tnum = true),
                    hSpring(),
                    tv(if (st.current != null) "ост." else "через", 10f, t.tertiary, Weight.REG)
                ))
            }
            else -> {
                root.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 10f, t.secondary, Weight.MED, tnum = true),
                    hSpring(),
                    tv(if (roomShort(snap, focus) != null) roomShort(snap, focus)!! else phaseLabel(snap), 10f, t.tertiary, Weight.REG, tnum = true)
                ))
                root.addView(R.id.dbg_body, gapV(5f))
                root.addView(R.id.dbg_body, hairline(innerW, t.hairline))
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, tv(name, 13.5f, t.fg, Weight.MED, maxLines = 2))
                root.addView(R.id.dbg_body, gapV(4f))
                root.addView(R.id.dbg_body, tv(timer, 22f, t.fg, Weight.SEMI, tnum = true))
                if (st.current != null) {
                    root.addView(R.id.dbg_body, gapV(7f))
                    root.addView(R.id.dbg_body, barFill(innerW, 2f, fraction, t.track, t.progress))
                }
            }
        }
        return root
    }

    // -------------------------------------------------------------------------
    // STRIP (4×1)
    // -------------------------------------------------------------------------
    private fun renderStrip(v: DesignVariant, snap: WidgetSnapshot, w: Float, h: Float, t: Tokens): RemoteViews {
        val radius = when (v) { DesignVariant.B -> 24f; DesignVariant.C -> 18f; else -> 22f }
        val padH = 16f
        val innerW = (w - padH * 2).coerceAtLeast(80f)
        val root = rootCanvas(w, h, radius, t.bg, t.border, t.borderDp, padH, if (v == DesignVariant.B) 6f else 8f)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            root.addView(R.id.dbg_body, spring())
            root.addView(R.id.dbg_body, row(
                tv(head, 13f, t.fg, Weight.MED),
                hSpring(),
                tv(sub, 11f, t.secondary, Weight.REG)
            ))
            root.addView(R.id.dbg_body, spring())
            return root
        }

        val name = snap.name(focus).orEmpty()
        val room = roomLabel(snap, focus)
        val timer = timerString(snap)
        val fraction = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val accent = if (st.phase == Phase.BREAK) t.breakAccent else t.accent
        val timeEnd = "до ${minuteText(focus.end)}"

        when (v) {
            DesignVariant.A, DesignVariant.BEFORE -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    vRail(2.5f, 22f, accent),
                    gapH(10f),
                    colFlex(
                        tv(name, 13.5f, t.fg, Weight.MED, maxLines = 1),
                        tv(listOfNotNull(phaseLabel(snap), room, if (st.current != null) timeEnd else "в ${minuteText(focus.start)}").joinToString(" · "), 10.5f, t.secondary, Weight.REG, maxLines = 1)
                    ),
                    gapH(10f),
                    tv(timer, 18f, t.fg, Weight.SEMI, tnum = true)
                ))
                root.addView(R.id.dbg_body, spring())
            }
            DesignVariant.B -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    colFlex(
                        row(
                            dot(5.5f, accent), gapH(6f),
                            tv(name, 13.5f, t.fg, Weight.SEMI, maxLines = 1)
                        ),
                        gapV(1.5f),
                        tv(listOfNotNull(if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}", room).joinToString(" · "), 10.5f, t.secondary, Weight.REG, tnum = true)
                    ),
                    gapH(10f),
                    colEnd(
                        tv(timer, 15.5f, t.fg, Weight.SEMI, tnum = true),
                        tv(if (st.current != null) "ост." else "через", 9f, t.tertiary, Weight.REG)
                    )
                ))
                if (st.current != null) {
                    root.addView(R.id.dbg_body, gapV(3f))
                    root.addView(R.id.dbg_body, barFill(innerW, 2f, fraction, t.track, t.progress))
                }
                root.addView(R.id.dbg_body, spring())
            }
            else -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 11f, t.secondary, Weight.REG, tnum = true),
                    gapH(9f),
                    colFlex(tv(name, 13.5f, t.fg, Weight.MED, maxLines = 1)),
                    gapH(6f),
                    roomShort(snap, focus)?.let { tv(it, 10.5f, t.tertiary, Weight.REG, tnum = true) } ?: gapH(1f),
                    gapH(10f),
                    tv(timer, 15.5f, t.fg, Weight.SEMI, tnum = true)
                ))
                if (st.current != null) {
                    root.addView(R.id.dbg_body, gapV(6f))
                    root.addView(R.id.dbg_body, barFill(innerW, 1.5f, fraction, t.track, t.progress))
                }
                root.addView(R.id.dbg_body, spring())
            }
        }
        return root
    }

    // -------------------------------------------------------------------------
    // WIDE (4×2)
    // -------------------------------------------------------------------------
    private fun renderWide(v: DesignVariant, snap: WidgetSnapshot, w: Float, h: Float, t: Tokens): RemoteViews {
        val radius = when (v) { DesignVariant.B -> 28f; DesignVariant.C -> 20f; else -> 26f }
        val padH = 17f
        val padV = 14f
        val innerW = (w - padH * 2).coerceAtLeast(80f)
        val root = rootCanvas(w, h, radius, t.bg, t.border, t.borderDp, padH, padV)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            root.addView(R.id.dbg_body, tv(shortWeekday(snap), 11f, t.secondary, Weight.MED))
            root.addView(R.id.dbg_body, spring())
            root.addView(R.id.dbg_body, tv(head, 17f, t.fg, Weight.SEMI))
            root.addView(R.id.dbg_body, gapV(3f))
            root.addView(R.id.dbg_body, tv(sub, 12f, t.secondary, Weight.REG))
            return root
        }

        val name = snap.name(focus).orEmpty()
        val room = roomLabel(snap, focus)
        val timer = timerString(snap)
        val fraction = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val nextLesson = if (st.current != null) st.next else null
        val accent = if (st.phase == Phase.BREAK) t.breakAccent else t.accent
        val interval = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        val meta = listOfNotNull(interval, room).joinToString(" · ")

        when (v) {
            DesignVariant.A, DesignVariant.BEFORE -> {
                root.addView(R.id.dbg_body, row(
                    tv(shortWeekday(snap), 11f, t.secondary, Weight.MED),
                    hSpring(),
                    tv(phaseLabel(snap), 11f, t.tertiary, Weight.REG)
                ))
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    vRail(2.5f, 34f, accent),
                    gapH(10f),
                    colFlex(
                        tv(name, 17f, t.fg, Weight.SEMI, maxLines = 1),
                        gapV(2f),
                        tv(meta, 11.5f, t.secondary, Weight.REG, tnum = true)
                    ),
                    gapH(10f),
                    colEnd(
                        tv(timer, 24f, t.fg, Weight.SEMI, tnum = true),
                        tv(if (st.current != null) "до ${minuteText(focus.end)}" else "до начала", 10f, t.tertiary, Weight.REG)
                    )
                ))
                root.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    root.addView(R.id.dbg_body, barFill(innerW, 2.5f, fraction, t.track, t.progress))
                    root.addView(R.id.dbg_body, gapV(7f))
                }
                val bottomLine = nextLesson?.let {
                    "Далее · ${minuteText(it.start)} ${snap.name(it).orEmpty()}" + (roomShort(snap, it)?.let { r -> " · $r" } ?: "")
                } ?: footerSummary(snap)
                if (bottomLine.isNotEmpty()) {
                    root.addView(R.id.dbg_body, tv(bottomLine, 11f, t.secondary, Weight.REG, maxLines = 1))
                }
            }
            DesignVariant.B -> {
                root.addView(R.id.dbg_body, row(
                    dot(6f, accent), gapH(6f),
                    tv(phaseLabel(snap), 11f, t.fg, Weight.MED),
                    hSpring(),
                    tv(shortWeekday(snap), 11f, t.secondary, Weight.REG)
                ))
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    col(
                        tv(minuteText(focus.start), 11.5f, t.secondary, Weight.MED, tnum = true),
                        gapV(2f),
                        tv(minuteText(focus.end), 10.5f, t.tertiary, Weight.REG, tnum = true)
                    ),
                    gapH(12f),
                    colFlex(
                        tv(name, 16.5f, t.fg, Weight.SEMI, maxLines = 1),
                        gapV(2f),
                        tv(room ?: "—", 11f, t.secondary, Weight.REG)
                    ),
                    gapH(8f),
                    tv(timer, 22f, t.fg, Weight.SEMI, tnum = true)
                ))
                root.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    root.addView(R.id.dbg_body, barFill(innerW, 3f, fraction, t.track, t.progress))
                    root.addView(R.id.dbg_body, gapV(7f))
                }
                if (nextLesson != null) {
                    root.addView(R.id.dbg_body, row(
                        tv(minuteText(nextLesson.start), 11f, t.tertiary, Weight.REG, tnum = true),
                        gapH(12f),
                        colFlex(tv(snap.name(nextLesson).orEmpty(), 11.5f, t.secondary, Weight.REG, maxLines = 1)),
                        roomShort(snap, nextLesson)?.let { tv(it, 10.5f, t.tertiary, Weight.REG, tnum = true) } ?: gapH(1f)
                    ))
                }
            }
            else -> {
                root.addView(R.id.dbg_body, row(
                    tv(shortWeekday(snap), 10.5f, t.secondary, Weight.MED),
                    hSpring(),
                    tv(footerSummary(snap), 10.5f, t.tertiary, Weight.REG, tnum = true)
                ))
                root.addView(R.id.dbg_body, gapV(6f))
                root.addView(R.id.dbg_body, hairline(innerW, t.hairline))
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 11.5f, t.secondary, Weight.MED, tnum = true),
                    gapH(10f),
                    colFlex(tv(name, 15.5f, t.fg, Weight.SEMI, maxLines = 1)),
                    gapH(6f),
                    roomShort(snap, focus)?.let { tv(it, 11f, t.tertiary, Weight.REG, tnum = true) } ?: gapH(1f),
                    gapH(10f),
                    tv(timer, 19f, t.fg, Weight.SEMI, tnum = true)
                ))
                if (st.current != null) {
                    root.addView(R.id.dbg_body, gapV(6f))
                    root.addView(R.id.dbg_body, barFill(innerW, 2f, fraction, t.track, t.progress))
                }
                if (nextLesson != null) {
                    root.addView(R.id.dbg_body, spring())
                    root.addView(R.id.dbg_body, hairline(innerW, t.hairline))
                    root.addView(R.id.dbg_body, gapV(6f))
                    root.addView(R.id.dbg_body, row(
                        tv(minuteText(nextLesson.start), 11f, t.tertiary, Weight.REG, tnum = true),
                        gapH(10f),
                        colFlex(tv(snap.name(nextLesson).orEmpty(), 12f, t.secondary, Weight.REG, maxLines = 1)),
                        gapH(6f),
                        roomShort(snap, nextLesson)?.let { tv(it, 10.5f, t.tertiary, Weight.REG, tnum = true) } ?: gapH(1f)
                    ))
                }
            }
        }
        return root
    }

    // -------------------------------------------------------------------------
    // DAY (4×4, plus resized 4×2 & 3×3)
    // -------------------------------------------------------------------------
    private fun renderDay(v: DesignVariant, snap: WidgetSnapshot, w: Float, h: Float, t: Tokens): RemoteViews {
        val compact = h < 165f
        val narrow = w < 220f
        val fs = context.resources.configuration.fontScale.coerceAtLeast(1f)
        val radius = when (v) { DesignVariant.B -> 28f; DesignVariant.C -> 20f; else -> 26f }
        val padH = if (narrow) 14f else 17f
        val padV = if (compact) 11f else 15f
        val innerW = (w - padH * 2).coerceAtLeast(80f)
        val root = rootCanvas(w, h, radius, t.bg, t.border, t.borderDp, padH, padV)
        val st = snap.day
        val lessons = st.today
        val focus = snap.focus
        val fraction = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val timer = timerString(snap)
        val accent = if (st.phase == Phase.BREAK) t.breakAccent else t.accent

        // Empty / Weekend / Finished states
        if (lessons.isEmpty() || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            root.addView(R.id.dbg_body, row(
                tv(shortWeekday(snap), 11.5f, t.secondary, Weight.MED),
                hSpring(),
                tv(phaseLabel(snap), 11f, t.tertiary, Weight.REG)
            ))
            root.addView(R.id.dbg_body, spring())
            root.addView(R.id.dbg_body, tv(head, 19f, t.fg, Weight.SEMI, maxLines = 2))
            root.addView(R.id.dbg_body, gapV(6f))
            root.addView(R.id.dbg_body, tv(sub, 12.5f, t.secondary, Weight.REG, maxLines = 2))
            root.addView(R.id.dbg_body, spring())
            return root
        }

        val activeIdx = lessons.indexOfFirst { it == (st.current ?: st.next) }.coerceAtLeast(0)
        val bodyH = h - padV * 2

        when (v) {
            // Variant A: Pure Editorial — single hero line (no duplication below!), clean borderless schedule
            DesignVariant.A, DesignVariant.BEFORE -> {
                root.addView(R.id.dbg_body, row(
                    tv(shortWeekday(snap), if (compact) 10.5f else 11.5f, t.secondary, Weight.MED),
                    hSpring(),
                    tv(if (st.phase == Phase.AFTER) "завершено" else "${st.completedLessons + if (st.current != null) 1 else 0} / ${lessons.size}", 11f, t.tertiary, Weight.REG, tnum = true)
                ))
                root.addView(R.id.dbg_body, gapV(if (compact) 5f else 10f))

                var topUsed = (if (compact) 14f else 16f) * fs + (if (compact) 5f else 10f)
                if (focus != null) {
                    val room = if (narrow || fs > 1.15f) roomShort(snap, focus) else roomLabel(snap, focus)
                    val meta = listOfNotNull(
                        if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}",
                        room
                    ).joinToString(" · ")
                    root.addView(R.id.dbg_body, row(
                        colFlex(
                            tv(snap.name(focus).orEmpty(), if (compact) 15f else 18f, t.fg, Weight.SEMI, maxLines = 1),
                            gapV(1.5f),
                            tv(meta, if (compact) 10.5f else 11.5f, t.secondary, Weight.REG, tnum = true)
                        ),
                        gapH(8f),
                        colEnd(
                            tv(timer, if (compact) 18f else 22f, t.fg, Weight.SEMI, tnum = true),
                            tv(if (st.current != null) "ост." else "через", 9.5f, t.tertiary, Weight.REG)
                        )
                    ))
                    topUsed += (if (compact) 34f else 42f) * fs
                    if (st.current != null) {
                        root.addView(R.id.dbg_body, gapV(if (compact) 5f else 8f))
                        root.addView(R.id.dbg_body, barFill(innerW, 2f, fraction, t.track, t.progress))
                        topUsed += if (compact) 7f else 10f
                    }
                    root.addView(R.id.dbg_body, gapV(if (compact) 6f else 11f))
                    topUsed += if (compact) 6f else 11f
                }

                // NO DUPLICATION: show lessons AFTER the hero (never repeat the hero lesson during lesson/break/before)
                val listPool = when {
                    focus != null && st.current != null -> lessons.filter { it != st.current && it.endAt(st.now) > st.now }
                    focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE) ->
                        lessons.filter { it != focus && it.startAt(st.now) > st.now }
                    else -> lessons
                }
                val showHeaderHint = !compact && listPool.isNotEmpty() && st.phase != Phase.AFTER
                val footerReserve = if (compact) 0f else 22f * fs
                if (showHeaderHint) {
                    root.addView(R.id.dbg_body, tv(if (st.phase == Phase.LESSON || st.phase == Phase.BREAK) "Далее" else "Расписание", 10f, t.tertiary, Weight.MED))
                    root.addView(R.id.dbg_body, gapV(6f))
                    topUsed += 18f * fs
                }
                val rowH = (if (compact) 18f else 21.5f) * fs
                val maxRows = ((bodyH - topUsed - footerReserve) / rowH).toInt().coerceAtLeast(1)
                val visible = listPool.take(maxRows)
                visible.forEachIndexed { idx, lesson ->
                    val past = lesson.endAt(st.now) <= st.now
                    val txtColor = when {
                        past -> t.tertiary
                        idx == 0 && st.current != null -> t.fg
                        else -> t.secondary
                    }
                    root.addView(R.id.dbg_body, row(
                        tv(minuteText(lesson.start), if (compact) 10.5f else 11.5f, t.tertiary, Weight.REG, tnum = true),
                        gapH(10f),
                        colFlex(tv(snap.name(lesson).orEmpty(), if (compact) 11.5f else 13f, txtColor, if (idx == 0 && !past) Weight.MED else Weight.REG, maxLines = 1)),
                        if (!narrow) (roomShort(snap, lesson)?.let {
                            rowWrap(gapH(8f), tv(it, 11f, t.tertiary, Weight.REG, tnum = true))
                        } ?: gapH(1f)) else gapH(1f)
                    ))
                    if (idx < visible.lastIndex) root.addView(R.id.dbg_body, gapV(if (compact) 3.5f else 6.5f))
                }
                val hidden = listPool.size - visible.size
                if (!compact) {
                    root.addView(R.id.dbg_body, spring())
                    val endText = if (hidden > 0) "Ещё $hidden · до ${minuteText(lessons.last().end)}" else "Конец дня в ${minuteText(lessons.last().end)}"
                    root.addView(R.id.dbg_body, tv(endText, 10.5f, t.tertiary, Weight.REG, tnum = true))
                }
            }

            // Variant B: Pixel Native Split — calm header + soft borderless tonal pill on active row
            DesignVariant.B -> {
                root.addView(R.id.dbg_body, row(
                    dot(6f, accent), gapH(6f),
                    tv(shortWeekday(snap), if (compact) 10.5f else 11.5f, t.fg, Weight.MED),
                    gapH(6f),
                    tv("· ${phaseLabel(snap)}", if (compact) 10f else 11f, t.secondary, Weight.REG),
                    hSpring(),
                    if (focus != null) tv(timer, if (compact) 15f else 18f, t.fg, Weight.SEMI, tnum = true) else gapH(1f)
                ))
                root.addView(R.id.dbg_body, gapV(if (compact) 4f else 7f))
                var topUsed = (if (compact) 18f else 22f) + (if (compact) 4f else 7f)
                if (st.current != null) {
                    root.addView(R.id.dbg_body, barFill(innerW, 2.5f, fraction, t.track, t.progress))
                    root.addView(R.id.dbg_body, gapV(if (compact) 6f else 10f))
                    topUsed += (if (compact) 9f else 13f)
                }

                val footerReserve = if (compact) 0f else 18f * fs
                val rowH = (if (compact) 21.5f else 24f) * fs
                val maxRows = ((bodyH - topUsed - footerReserve) / rowH).toInt().coerceAtLeast(2)
                val startIdx = (activeIdx - if (maxRows >= 6) 1 else 0).coerceIn(0, (lessons.size - maxRows).coerceAtLeast(0))
                val visible = lessons.drop(startIdx).take(maxRows)

                visible.forEachIndexed { idx, lesson ->
                    val isCurrent = lesson == st.current
                    val isNextBreak = st.current == null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE) && lesson == focus
                    val isPast = lesson.endAt(st.now) <= st.now
                    val rStart = minuteText(lesson.start)
                    val subj = snap.name(lesson).orEmpty()
                    val rm = if (!narrow) roomShort(snap, lesson) else null

                    val rowContent = if (isCurrent || isNextBreak) {
                        RemoteViews(context.packageName, R.layout.debug_widget_card_row).apply {
                            setImageViewBitmap(
                                R.id.dbg_card_bg,
                                roundRectBitmap(innerW, if (compact) 21f else 24.5f, 9f, t.activeRow)
                            )
                            setViewPadding(R.id.dbg_box, dp(8f), dp(if (compact) 3f else 4.5f), dp(8f), dp(if (compact) 3f else 4.5f))
                            addView(R.id.dbg_box, tv(rStart, if (compact) 10.5f else 11f, t.fg, Weight.MED, tnum = true))
                            addView(R.id.dbg_box, gapH(10f))
                            addView(R.id.dbg_box, colFlex(tv(subj, if (compact) 11.5f else 12.5f, t.fg, Weight.SEMI, maxLines = 1)))
                            if (rm != null) {
                                addView(R.id.dbg_box, gapH(8f))
                                addView(R.id.dbg_box, tv(rm, 10.5f, t.secondary, Weight.REG, tnum = true))
                            }
                        }
                    } else {
                        val fgColor = if (isPast) t.tertiary else t.secondary
                        row(
                            gapH(8f),
                            tv(rStart, if (compact) 10.5f else 11f, t.tertiary, Weight.REG, tnum = true),
                            gapH(10f),
                            colFlex(tv(subj, if (compact) 11.5f else 12.5f, fgColor, Weight.REG, maxLines = 1)),
                            if (rm != null) rowWrap(gapH(8f), tv(rm, 10.5f, t.tertiary, Weight.REG, tnum = true)) else gapH(1f),
                            gapH(8f)
                        )
                    }
                    root.addView(R.id.dbg_body, rowContent)
                    if (idx < visible.lastIndex) root.addView(R.id.dbg_body, gapV(if (compact) 2f else 3f))
                }
                if (!compact) {
                    root.addView(R.id.dbg_body, spring())
                    val hidden = lessons.size - visible.size
                    val foot = if (hidden > 0) "Показано ${visible.size} из ${lessons.size} · до ${minuteText(lessons.last().end)}" else footerSummary(snap)
                    root.addView(R.id.dbg_body, row(
                        gapH(8f),
                        tv(foot, 10.5f, t.tertiary, Weight.REG, tnum = true)
                    ))
                }
            }

            // Variant C: Hairline Ledger — NO hero duplication at all! Timer sits inside the active row (or header during break/before).
            else -> {
                val showHeaderTimer = st.current == null && focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE)
                val headerRight = if (showHeaderTimer) {
                    rowWrap(
                        dot(5.5f, if (st.phase == Phase.BREAK) t.breakAccent else t.accent),
                        gapH(5f),
                        tv("${phaseLabel(snap)} · $timer", if (compact) 9.5f else 10.5f, t.fg, Weight.MED, tnum = true)
                    )
                } else {
                    tv(footerSummary(snap), if (compact) 9.5f else 10.5f, t.tertiary, Weight.REG, tnum = true)
                }
                root.addView(R.id.dbg_body, row(
                    tv(shortWeekday(snap), if (compact) 10.5f else 11f, t.fg, Weight.MED),
                    hSpring(),
                    headerRight
                ))
                root.addView(R.id.dbg_body, gapV(if (compact) 5f else 8f))
                root.addView(R.id.dbg_body, hairline(innerW, t.hairline))
                val topUsed = (if (compact) 14f else 16f) * fs + (if (compact) 6f else 9f)
                val rowH = (if (compact) 22f else 28f) * fs
                val maxRows = ((bodyH - topUsed) / rowH).toInt().coerceAtLeast(2)
                val startIdx = (activeIdx - if (maxRows >= 6) 1 else 0).coerceIn(0, (lessons.size - maxRows).coerceAtLeast(0))
                val visible = lessons.drop(startIdx).take(maxRows)
                val footerReserve = if (!compact && lessons.size > visible.size) 18f * fs else 0f
                val adjustedVisible = if (footerReserve > 0f && visible.size * rowH + footerReserve > bodyH - topUsed) {
                    visible.dropLast(1)
                } else visible

                adjustedVisible.forEachIndexed { idx, lesson ->
                    val isCurrent = lesson == st.current
                    val isUpcomingHighlight = showHeaderTimer && lesson == focus
                    val isPast = lesson.endAt(st.now) <= st.now
                    val rStart = minuteText(lesson.start)
                    val subj = snap.name(lesson).orEmpty()
                    val rm = if (!narrow) roomShort(snap, lesson) else null

                    root.addView(R.id.dbg_body, gapV(if (compact) 4f else 6.5f))
                    if (isCurrent) {
                        root.addView(R.id.dbg_body, row(
                            tv(rStart, if (compact) 10.5f else 11.5f, t.fg, Weight.MED, tnum = true),
                            gapH(10f),
                            colFlex(tv(subj, if (compact) 12f else 13.5f, t.fg, Weight.SEMI, maxLines = 1)),
                            if (rm != null) rowWrap(gapH(6f), tv(rm, 10.5f, t.secondary, Weight.REG, tnum = true)) else gapH(1f),
                            gapH(9f),
                            tv(timer, if (compact) 12f else 13.5f, t.fg, Weight.SEMI, tnum = true)
                        ))
                        root.addView(R.id.dbg_body, gapV(if (compact) 3.5f else 5f))
                        root.addView(R.id.dbg_body, barFill(innerW, 1.5f, fraction, t.track, t.progress))
                    } else {
                        val color = when {
                            isUpcomingHighlight -> t.fg
                            isPast -> t.tertiary
                            else -> t.secondary
                        }
                        root.addView(R.id.dbg_body, row(
                            tv(rStart, if (compact) 10.5f else 11f, if (isUpcomingHighlight) t.secondary else t.tertiary, Weight.REG, tnum = true),
                            gapH(10f),
                            colFlex(tv(subj, if (compact) 11.5f else 12.5f, color, if (isUpcomingHighlight) Weight.MED else Weight.REG, maxLines = 1)),
                            if (rm != null) rowWrap(gapH(8f), tv(rm, 10f, t.tertiary, Weight.REG, tnum = true)) else gapH(1f)
                        ))
                    }
                    if (idx < adjustedVisible.lastIndex) {
                        root.addView(R.id.dbg_body, gapV(if (compact) 4f else 6.5f))
                        if (!isCurrent) root.addView(R.id.dbg_body, hairline(innerW, t.hairline))
                    }
                }
                if (!compact && lessons.size > adjustedVisible.size) {
                    root.addView(R.id.dbg_body, spring())
                    root.addView(R.id.dbg_body, tv("Ещё ${lessons.size - adjustedVisible.size}", 10f, t.tertiary, Weight.REG))
                }
            }
        }
        return root
    }

    // -------------------------------------------------------------------------
    // GRADES (4×1)
    // -------------------------------------------------------------------------
    private fun renderGrades(v: DesignVariant, snap: WidgetSnapshot, w: Float, h: Float, t: Tokens): RemoteViews {
        val radius = when (v) { DesignVariant.B -> 24f; DesignVariant.C -> 18f; else -> 22f }
        val padH = 16f
        val root = rootCanvas(w, h, radius, t.bg, t.border, t.borderDp, padH, 8f)
        val mean = snap.weeklyMean
        val grades = snap.data.grades.take(5)

        if (mean == null || grades.isEmpty()) {
            root.addView(R.id.dbg_body, spring())
            root.addView(R.id.dbg_body, row(
                tv("Средний балл", 12.5f, t.fg, Weight.MED),
                hSpring(),
                tv("Нет оценок за неделю", 11f, t.secondary, Weight.REG)
            ))
            root.addView(R.id.dbg_body, spring())
            return root
        }

        val scoreText = score(mean, snap.data.config.decimals)

        when (v) {
            DesignVariant.A, DesignVariant.BEFORE -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    col(
                        tv("ЗА НЕДЕЛЮ", 9f, t.tertiary, Weight.MED),
                        tv(scoreText, 19f, t.fg, Weight.SEMI, tnum = true)
                    ),
                    hSpring(),
                    rowWrap(*grades.flatMapIndexed { idx, g ->
                        listOfNotNull(
                            if (idx > 0) gapH(9f) else null,
                            tv(g.displayValue, 15f, gradeColor(g.value, t), Weight.SEMI, tnum = true)
                        )
                    }.toTypedArray())
                ))
                root.addView(R.id.dbg_body, spring())
            }
            DesignVariant.B -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    tv(scoreText, 22f, t.fg, Weight.SEMI, tnum = true),
                    gapH(10f),
                    vRail(1f, 22f, t.hairline),
                    gapH(10f),
                    colFlex(
                        tv("Средний за неделю", 10.5f, t.secondary, Weight.REG),
                        gapV(1.5f),
                        rowWrap(*grades.flatMapIndexed { idx, g ->
                            listOfNotNull(
                                if (idx > 0) gapH(8f) else null,
                                tv(g.displayValue, 13.5f, gradeColor(g.value, t), Weight.SEMI, tnum = true)
                            )
                        }.toTypedArray())
                    ),
                    gapH(6f),
                    tv("${grades.size} оц.", 10.5f, t.tertiary, Weight.REG, tnum = true)
                ))
                root.addView(R.id.dbg_body, spring())
            }
            else -> {
                root.addView(R.id.dbg_body, spring())
                root.addView(R.id.dbg_body, row(
                    tv("Неделя", 11.5f, t.secondary, Weight.REG),
                    gapH(10f),
                    tv(scoreText, 17f, t.fg, Weight.SEMI, tnum = true),
                    hSpring(),
                    rowWrap(*grades.flatMapIndexed { idx, g ->
                        listOfNotNull(
                            if (idx > 0) gapH(6f) else null,
                            dot(5.5f, gradeColor(g.value, t)),
                            gapH(2f),
                            tv(g.displayValue, 12.5f, t.fg, Weight.MED, tnum = true)
                        )
                    }.toTypedArray())
                ))
                root.addView(R.id.dbg_body, spring())
            }
        }
        return root
    }
}
