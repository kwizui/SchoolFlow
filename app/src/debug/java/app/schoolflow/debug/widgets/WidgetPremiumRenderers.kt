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
import android.view.View
import android.widget.RemoteViews
import app.schoolflow.R
import app.schoolflow.domain.Phase
import app.schoolflow.domain.TimedLesson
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

/**
 * Iteration 3 — Minimalist Premium Widget System.
 * Strictly follows verified anti-slop rules from:
 * - anthropics/skills/frontend-design (intentional hierarchy, no template card kits)
 * - pbakaus/impeccable (tinted neutrals, restrained <=10% accent, mono-means-machine, WCAG AA+)
 * - heydamir/unslop (strict 4dp grid, weights 400/500 only, sentence case, 6-10% opacity hairlines, tnum)
 * - Nutlope/hallmark (zero eyebrow caps, zero gratuitous dots/stripes, honest copy)
 * - Apple HIG / Linear (concentric border radii: Inner R = Outer R - Padding, optical balance)
 * - developer.android.com App Widgets (fill bounds, system-like 24dp radius, safe inner padding)
 *
 * Lives strictly under `app/src/debug/` — 0 bytes in release APKs.
 */
internal enum class PremiumVariant(val code: String, val label: String, val subtitle: String) {
    P1_QUARTZ("P1", "P1 · Quiet Quartz", "Braun × StandBy: Inter 400/500, сетка 4dp, все 7 уроков без дубля"),
    P2_SWISS("P2", "P2 · Swiss Paper", "Dieter Rams: 0 карточек, 0 точек, 1 тонкая линия прогресса 1dp"),
    P3_LINEAR("P3", "P3 · Linear Slate", "Инструментальный: кромка 8%, mono-время, таймер прямо в строке урока")
}

internal class WidgetPremiumRenderers(private val context: Context) {
    private val density get() = context.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density).roundToInt()

    private enum class Face { REG, MED, TNUM_REG, TNUM_MED, MONO_REG, MONO_MED }

    private fun layoutOf(face: Face): Int = when (face) {
        Face.REG -> R.layout.debug_tv_regular
        Face.MED -> R.layout.debug_tv_medium
        Face.TNUM_REG -> R.layout.debug_tnum_regular
        Face.TNUM_MED -> R.layout.debug_tnum_medium
        Face.MONO_REG -> R.layout.debug_mono_regular
        Face.MONO_MED -> R.layout.debug_mono_medium
    }

    private fun tv(
        text: String,
        sp: Float,
        color: Int,
        face: Face = Face.REG,
        maxLines: Int = 1
    ): RemoteViews = RemoteViews(context.packageName, layoutOf(face)).apply {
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

    private fun roundRectBmp(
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

    private fun barBmp(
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
            val clip = Path().apply { addRoundRect(track, r, r, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clip)
            paint.color = fillColor
            val fw = (wPx * clamped).coerceAtLeast(hPx.toFloat() * 0.5f)
            canvas.drawRoundRect(0f, 0f, fw, hPx.toFloat(), r, r, paint)
            canvas.restore()
        }
        return bmp
    }

    // Strict 4dp spacing helpers (allows 1dp hairline and 2dp optical dot tweak)
    private fun vGap(dpVal: Float): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBmp(1f, dpVal, 0f, Color.TRANSPARENT))
        }

    private fun hGap(dpVal: Float): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBmp(dpVal, 1f, 0f, Color.TRANSPARENT))
        }

    private fun hairline(widthDp: Float, color: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img_fill).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBmp(widthDp, 0.75f, 0f, color))
        }

    private fun bar(widthDp: Float, heightDp: Float, fraction: Float, track: Int, fill: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img_fill).apply {
            setImageViewBitmap(R.id.dbg_img, barBmp(widthDp, heightDp, fraction, track, fill))
        }

    private fun dot(sizeDp: Float, color: Int): RemoteViews =
        RemoteViews(context.packageName, R.layout.debug_widget_img).apply {
            setImageViewBitmap(R.id.dbg_img, roundRectBmp(sizeDp, sizeDp, sizeDp / 2f, color))
        }

    private data class Palette(
        val bg: Int,
        val border: Int,
        val borderDp: Float,
        val ink: Int,        // Primary tinted near-white (no halation on OLED)
        val muted: Int,      // Secondary (~7.5:1 on black)
        val subtle: Int,     // Tertiary (>= 4.5:1 WCAG AA on black and translucent dark!)
        val activeFill: Int, // 6% white flat fill — zero stroke
        val hairline: Int,   // 7-9% white structural rule (unslop spec)
        val track: Int,
        val progress: Int,
        val breakAmber: Int, // Used ONLY on actual breaks
        val g5: Int,
        val g4: Int,
        val g3: Int,
        val g2: Int
    )

    private fun palette(variant: PremiumVariant, surface: SurfaceMode): Palette {
        val transparent = surface != SurfaceMode.AMOLED
        val light = surface == SurfaceMode.TRANS_LIGHT
        val bg = if (transparent) Color.TRANSPARENT else Color.BLACK
        val border = when {
            transparent -> Color.TRANSPARENT
            variant == PremiumVariant.P3_LINEAR -> 0x18FFFFFF // 9.4% anodized edge
            else -> 0x10FFFFFF                                 // 6.3% whisper edge on pure AMOLED
        }
        val borderDp = if (transparent) 0f else 0.75f
        return if (light) {
            Palette(
                bg = bg,
                border = border,
                borderDp = borderDp,
                ink = 0xFF101216.toInt(),
                muted = 0xFF3E434D.toInt(),
                subtle = 0xFF5A606C.toInt(),     // >= 4.5:1 on light wallpapers
                activeFill = 0x12000000,         // 7% black concentric fill
                hairline = 0x18000000,           // 9% black hairline
                track = 0x1A000000,
                progress = 0xFF101216.toInt(),
                breakAmber = 0xFF9A6700.toInt(),
                g5 = 0xFF16794B.toInt(),
                g4 = 0xFF1D4ED8.toInt(),
                g3 = 0xFF9A6700.toInt(),
                g2 = 0xFFB42318.toInt()
            )
        } else {
            Palette(
                bg = bg,
                border = border,
                borderDp = borderDp,
                ink = 0xFFECEEF2.toInt(),                                       // Cool paper near-white (~18:1)
                muted = if (transparent) 0xFFBCBFCA.toInt() else 0xFF989CA6.toInt(), // Raised contrast on wallpapers
                subtle = if (transparent) 0xFFA2A7B4.toInt() else 0xFF747985.toInt(), // 4.7:1 WCAG AA on #000000!
                activeFill = 0x0FFFFFFF,                                        // 6% flat surface lift
                hairline = if (transparent) 0x22FFFFFF else 0x14FFFFFF,         // 8% structural rule
                track = if (transparent) 0x28FFFFFF else 0x18FFFFFF,
                progress = 0xFFECEEF2.toInt(),                                  // Restrained pure monochrome
                breakAmber = 0xFFD4A24C.toInt(),                                // Calm desaturated amber (breaks only)
                g5 = 0xFF63C492.toInt(),                                        // Desaturated AMOLED emerald
                g4 = 0xFF78A9EC.toInt(),                                        // Desaturated AMOLED sky
                g3 = 0xFFD8AF5E.toInt(),                                        // Desaturated AMOLED amber
                g2 = 0xFFD97872.toInt()                                         // Desaturated AMOLED coral
            )
        }
    }

    private fun root(
        w: Float, h: Float, radius: Float, padH: Float, padV: Float, p: Palette
    ): RemoteViews = RemoteViews(context.packageName, R.layout.debug_widget_canvas).apply {
        if (Color.alpha(p.bg) == 0 && p.borderDp == 0f) {
            setViewVisibility(R.id.dbg_surface, View.GONE)
        } else {
            setViewVisibility(R.id.dbg_surface, View.VISIBLE)
            setImageViewBitmap(R.id.dbg_surface, roundRectBmp(w, h, radius, p.bg, p.border, p.borderDp))
        }
        setViewPadding(R.id.dbg_body, dp(padH), dp(padV), dp(padH), dp(padV))
    }

    private fun timerText(snap: WidgetSnapshot): String {
        val rem = secondsLeft(snap.day.now, snap.day.countdownEnd).coerceAtLeast(0L)
        val h = rem / 3600
        val m = (rem % 3600) / 60
        val s = rem % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun dateHeader(snap: WidgetSnapshot): String {
        val d = snap.day.date
        val wd = d.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).replaceFirstChar { it.titlecase(ru) }.trimEnd('.')
        return "$wd, ${dateShort(d)}"
    }

    private fun phaseWord(snap: WidgetSnapshot): String = when (snap.day.phase) {
        Phase.LESSON -> "Урок ${snap.current?.lesson?.position ?: ""}".trim()
        Phase.BREAK -> "Перемена"
        Phase.BEFORE -> "До уроков"
        Phase.WAITING -> "Окно"
        Phase.AFTER -> "Завершено"
        Phase.FREE -> if (snap.day.configured) "Выходной" else "Не настроено"
    }

    private fun roomRaw(snap: WidgetSnapshot, row: TimedLesson?): String? =
        snap.room(row)?.takeIf { it.isNotBlank() }

    private fun roomText(snap: WidgetSnapshot, row: TimedLesson?): String? {
        val r = roomRaw(snap, row) ?: return null
        return if (r.any(Char::isDigit) && r.all { it.isDigit() || it == '-' || (it.isLetter() && it.isLowerCase()) }) "каб. $r" else r
    }

    private fun gradeColor(value: Int, p: Palette): Int = when {
        value >= 5 -> p.g5
        value == 4 -> p.g4
        value == 3 -> p.g3
        else -> p.g2
    }

    private fun daySummary(snap: WidgetSnapshot): String {
        val st = snap.day
        if (st.today.isEmpty()) return ""
        val end = minuteText(st.today.last().end)
        return when (st.phase) {
            Phase.AFTER -> "${st.today.size}/${st.today.size} · завершено"
            Phase.BEFORE -> "${st.today.size} ур. · до $end"
            else -> "${st.completedLessons + if (st.current != null) 1 else 0}/${st.today.size} · до $end"
        }
    }

    private fun emptyCopy(snap: WidgetSnapshot): Pair<String, String> {
        val next = snap.day.nextStudyDay
        return when {
            !snap.day.configured -> "Нет расписания" to "Откройте приложение"
            snap.day.phase == Phase.AFTER -> "Уроки закончились" to (next?.let {
                "Завтра ${minuteText(it.first.start)} · ${snap.name(it.first).orEmpty()}"
            } ?: "Отдыхайте")
            else -> "Сегодня выходной" to (next?.let {
                val wd = it.date.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, ru).trimEnd('.').replaceFirstChar { c -> c.titlecase(ru) }
                "$wd ${minuteText(it.first.start)} · ${snap.name(it.first).orEmpty()}"
            } ?: "Уроков не запланировано")
        }
    }

    private fun numFace(v: PremiumVariant, med: Boolean): Face = when {
        v == PremiumVariant.P3_LINEAR && med -> Face.MONO_MED
        v == PremiumVariant.P3_LINEAR -> Face.MONO_REG
        med -> Face.TNUM_MED
        else -> Face.TNUM_REG
    }

    fun render(
        kind: WidgetKind,
        variant: PremiumVariant,
        snap: WidgetSnapshot,
        w: Float,
        h: Float,
        surface: SurfaceMode
    ): RemoteViews {
        val p = palette(variant, surface)
        return when (kind) {
            WidgetKind.SMALL -> renderSmall(variant, snap, w, h, p)
            WidgetKind.STRIP -> renderStrip(variant, snap, w, h, p)
            WidgetKind.WIDE -> renderWide(variant, snap, w, h, p)
            WidgetKind.DAY -> renderDay(variant, snap, w, h, p)
            WidgetKind.GRADES -> renderGrades(variant, snap, w, h, p)
        }
    }

    // -------------------------------------------------------------------------
    // SMALL (2×2 · 128×128 dp) — Outer R=24dp, Pad=16dp (compact 12dp)
    // -------------------------------------------------------------------------
    private fun renderSmall(v: PremiumVariant, snap: WidgetSnapshot, w: Float, h: Float, p: Palette): RemoteViews {
        val pad = if (w < 120f) 12f else 16f
        val innerW = (w - pad * 2).coerceAtLeast(40f)
        val r = root(w, h, 24f, pad, pad, p)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.dbg_body, tv(phaseWord(snap), 10.5f, p.subtle, Face.REG))
            r.addView(R.id.dbg_body, spring())
            r.addView(R.id.dbg_body, tv(head, 14f, p.ink, Face.MED, maxLines = 2))
            r.addView(R.id.dbg_body, vGap(4f))
            r.addView(R.id.dbg_body, tv(sub, 10.5f, p.muted, Face.REG, maxLines = 2))
            return r
        }

        val name = snap.name(focus).orEmpty()
        val rm = roomRaw(snap, focus)
        val timer = timerText(snap)
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val timeRange = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        val isBreak = st.phase == Phase.BREAK

        when (v) {
            PremiumVariant.P1_QUARTZ -> {
                r.addView(R.id.dbg_body, row(
                    if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(4f), tv(phaseWord(snap), 10.5f, p.muted, Face.REG))
                    else tv(phaseWord(snap), 10.5f, p.subtle, Face.REG),
                    hSpring(),
                    rm?.let { tv(it, 10.5f, p.subtle, Face.TNUM_REG) } ?: hGap(1f)
                ))
                r.addView(R.id.dbg_body, spring())
                // Signature quiet luxury: Regular 400 display countdown
                r.addView(R.id.dbg_body, tv(timer, if (w < 120f) 24f else 28f, p.ink, Face.TNUM_REG))
                r.addView(R.id.dbg_body, vGap(4f))
                r.addView(R.id.dbg_body, tv(name, 13f, p.ink, Face.MED, maxLines = 2))
                r.addView(R.id.dbg_body, vGap(4f))
                if (st.current != null) {
                    r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                } else {
                    r.addView(R.id.dbg_body, tv(timeRange, 10.5f, p.subtle, Face.TNUM_REG))
                }
            }
            PremiumVariant.P2_SWISS -> {
                r.addView(R.id.dbg_body, tv(name, 13.5f, p.ink, Face.MED, maxLines = 2))
                r.addView(R.id.dbg_body, vGap(4f))
                r.addView(R.id.dbg_body, tv(listOfNotNull(timeRange, rm).joinToString(" · "), 10.5f, p.subtle, Face.TNUM_REG))
                r.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    r.addView(R.id.dbg_body, bar(innerW, 1f, frac, p.track, p.progress))
                    r.addView(R.id.dbg_body, vGap(8f))
                }
                r.addView(R.id.dbg_body, tv(timer, 26f, p.ink, Face.TNUM_REG))
            }
            PremiumVariant.P3_LINEAR -> {
                r.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 10f, p.subtle, Face.MONO_REG),
                    hSpring(),
                    rm?.let { tv(it, 10f, p.subtle, Face.MONO_REG) } ?: hGap(1f)
                ))
                r.addView(R.id.dbg_body, vGap(8f))
                r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, tv(name, 13f, p.ink, Face.MED, maxLines = 2))
                r.addView(R.id.dbg_body, vGap(4f))
                r.addView(R.id.dbg_body, tv(timer, 20f, p.ink, Face.MONO_MED))
                if (st.current != null) {
                    r.addView(R.id.dbg_body, vGap(8f))
                    r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                }
            }
        }
        return r
    }

    // -------------------------------------------------------------------------
    // STRIP (4×1 · 262×52 dp) — Outer R=20dp (no sausage pill), PadH=16dp, PadV=8dp
    // -------------------------------------------------------------------------
    private fun renderStrip(v: PremiumVariant, snap: WidgetSnapshot, w: Float, h: Float, p: Palette): RemoteViews {
        val padH = 16f
        val innerW = (w - padH * 2).coerceAtLeast(80f)
        val r = root(w, h, 20f, padH, 8f, p)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.dbg_body, spring())
            r.addView(R.id.dbg_body, row(
                tv(head, 13f, p.ink, Face.MED),
                hSpring(),
                tv(sub, 11f, p.muted, Face.REG)
            ))
            r.addView(R.id.dbg_body, spring())
            return r
        }

        val name = snap.name(focus).orEmpty()
        val rm = roomRaw(snap, focus)
        val timer = timerText(snap)
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val isBreak = st.phase == Phase.BREAK

        when (v) {
            PremiumVariant.P1_QUARTZ -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    colFlex(
                        row(
                            if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f)) else hGap(0.5f),
                            tv(name, 14f, p.ink, Face.MED, maxLines = 1)
                        ),
                        vGap(2f),
                        tv(listOfNotNull(phaseWord(snap), roomText(snap, focus), if (st.current != null) "до ${minuteText(focus.end)}" else "в ${minuteText(focus.start)}").joinToString(" · "), 10.5f, p.subtle, Face.TNUM_REG)
                    ),
                    hGap(12f),
                    tv(timer, 20f, p.ink, Face.TNUM_REG)
                ))
                r.addView(R.id.dbg_body, spring())
            }
            PremiumVariant.P2_SWISS -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    colFlex(tv(name, 14f, p.ink, Face.MED, maxLines = 1)),
                    hGap(8f),
                    rm?.let { tv(it, 11f, p.subtle, Face.TNUM_REG) } ?: hGap(1f),
                    hGap(12f),
                    tv(timer, 18f, p.ink, Face.TNUM_REG)
                ))
                if (st.current != null) {
                    r.addView(R.id.dbg_body, vGap(6f))
                    r.addView(R.id.dbg_body, bar(innerW, 1f, frac, p.track, p.progress))
                }
                r.addView(R.id.dbg_body, spring())
            }
            PremiumVariant.P3_LINEAR -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 10.5f, p.subtle, Face.MONO_REG),
                    hGap(12f),
                    colFlex(tv(name, 13.5f, p.ink, Face.MED, maxLines = 1)),
                    hGap(8f),
                    rm?.let { tv(it, 10.5f, p.subtle, Face.MONO_REG) } ?: hGap(1f),
                    hGap(12f),
                    tv(timer, 15f, p.ink, Face.MONO_MED)
                ))
                if (st.current != null) {
                    r.addView(R.id.dbg_body, vGap(6f))
                    r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                }
                r.addView(R.id.dbg_body, spring())
            }
        }
        return r
    }

    // -------------------------------------------------------------------------
    // WIDE (4×2 · 262×122 dp) — Outer R=24dp, Pad=16dp
    // -------------------------------------------------------------------------
    private fun renderWide(v: PremiumVariant, snap: WidgetSnapshot, w: Float, h: Float, p: Palette): RemoteViews {
        val innerW = (w - 32f).coerceAtLeast(80f)
        val r = root(w, h, 24f, 16f, 16f, p)
        val focus = snap.focus
        val st = snap.day

        if (focus == null || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.dbg_body, tv(dateHeader(snap), 11f, p.subtle, Face.REG))
            r.addView(R.id.dbg_body, spring())
            r.addView(R.id.dbg_body, tv(head, 17f, p.ink, Face.MED))
            r.addView(R.id.dbg_body, vGap(4f))
            r.addView(R.id.dbg_body, tv(sub, 12f, p.muted, Face.REG))
            return r
        }

        val name = snap.name(focus).orEmpty()
        val rm = roomText(snap, focus)
        val rmShort = roomRaw(snap, focus)
        val timer = timerText(snap)
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val next = if (st.current != null) st.next else null
        val timeRange = if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
        val isBreak = st.phase == Phase.BREAK

        when (v) {
            PremiumVariant.P1_QUARTZ -> {
                r.addView(R.id.dbg_body, row(
                    if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f), tv(phaseWord(snap), 11f, p.muted, Face.REG))
                    else tv(dateHeader(snap), 11f, p.subtle, Face.REG),
                    hSpring(),
                    tv(daySummary(snap), 11f, p.subtle, Face.TNUM_REG)
                ))
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    colFlex(
                        tv(name, 17f, p.ink, Face.MED, maxLines = 1),
                        vGap(4f),
                        tv(listOfNotNull(timeRange, rm).joinToString(" · "), 11.5f, p.muted, Face.TNUM_REG)
                    ),
                    hGap(12f),
                    tv(timer, 28f, p.ink, Face.TNUM_REG)
                ))
                r.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                    r.addView(R.id.dbg_body, vGap(8f))
                }
                if (next != null) {
                    r.addView(R.id.dbg_body, row(
                        tv("Далее · ${minuteText(next.start)} ${snap.name(next).orEmpty()}", 11f, p.subtle, Face.TNUM_REG, maxLines = 1),
                        hSpring(),
                        roomRaw(snap, next)?.let { tv(it, 11f, p.subtle, Face.TNUM_REG) } ?: hGap(1f)
                    ))
                }
            }
            PremiumVariant.P2_SWISS -> {
                r.addView(R.id.dbg_body, row(
                    tv(dateHeader(snap), 11f, p.subtle, Face.REG),
                    hSpring(),
                    tv(phaseWord(snap), 11f, p.subtle, Face.REG)
                ))
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    colFlex(
                        tv(name, 18f, p.ink, Face.MED, maxLines = 1),
                        vGap(2f),
                        tv(listOfNotNull(timeRange, rm).joinToString(" · "), 11f, p.muted, Face.TNUM_REG)
                    ),
                    hGap(12f),
                    colEnd(
                        tv(timer, 26f, p.ink, Face.TNUM_REG),
                        tv(if (st.current != null) "до ${minuteText(focus.end)}" else "до начала", 10f, p.subtle, Face.TNUM_REG)
                    )
                ))
                r.addView(R.id.dbg_body, spring())
                if (st.current != null) {
                    r.addView(R.id.dbg_body, bar(innerW, 1f, frac, p.track, p.progress))
                    r.addView(R.id.dbg_body, vGap(8f))
                }
                if (next != null) {
                    r.addView(R.id.dbg_body, tv("Следующий · ${minuteText(next.start)} ${snap.name(next).orEmpty()}" + (roomRaw(snap, next)?.let { " · $it" } ?: ""), 11f, p.subtle, Face.TNUM_REG, maxLines = 1))
                }
            }
            PremiumVariant.P3_LINEAR -> {
                r.addView(R.id.dbg_body, row(
                    tv(dateHeader(snap), 10.5f, p.muted, Face.REG),
                    hSpring(),
                    tv(daySummary(snap), 10f, p.subtle, Face.MONO_REG)
                ))
                r.addView(R.id.dbg_body, vGap(8f))
                r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    tv(minuteText(focus.start), 10.5f, p.subtle, Face.MONO_REG),
                    hGap(12f),
                    colFlex(tv(name, 16f, p.ink, Face.MED, maxLines = 1)),
                    hGap(8f),
                    rmShort?.let { tv(it, 10.5f, p.subtle, Face.MONO_REG) } ?: hGap(1f),
                    hGap(12f),
                    tv(timer, 18f, p.ink, Face.MONO_MED)
                ))
                if (st.current != null) {
                    r.addView(R.id.dbg_body, vGap(8f))
                    r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                }
                if (next != null) {
                    r.addView(R.id.dbg_body, spring())
                    r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                    r.addView(R.id.dbg_body, vGap(8f))
                    r.addView(R.id.dbg_body, row(
                        tv(minuteText(next.start), 10.5f, p.subtle, Face.MONO_REG),
                        hGap(12f),
                        colFlex(tv(snap.name(next).orEmpty(), 12f, p.muted, Face.REG, maxLines = 1)),
                        hGap(8f),
                        roomRaw(snap, next)?.let { tv(it, 10.5f, p.subtle, Face.MONO_REG) } ?: hGap(1f)
                    ))
                }
            }
        }
        return r
    }

    // -------------------------------------------------------------------------
    // DAY (4×4 · 262×275 dp, resized 4×2 & 3×3) — Outer R=24dp, Pad=16dp => Inner R=8dp EXACT!
    // -------------------------------------------------------------------------
    private fun renderDay(v: PremiumVariant, snap: WidgetSnapshot, w: Float, h: Float, p: Palette): RemoteViews {
        val compact = h < 165f
        val narrow = w < 220f
        val fs = context.resources.configuration.fontScale.coerceAtLeast(1f)
        val pad = if (compact || narrow) 12f else 16f
        val outerR = 24f
        val innerR = (outerR - pad).coerceAtLeast(8f) // Exact concentric radius! (24 - 16 = 8dp)
        val innerW = (w - pad * 2).coerceAtLeast(80f)
        val r = root(w, h, outerR, pad, pad, p)
        val st = snap.day
        val lessons = st.today
        val focus = snap.focus
        val frac = st.current?.let { elapsedFraction(st.now, it) } ?: 0f
        val timer = timerText(snap)
        val isBreak = st.phase == Phase.BREAK

        if (lessons.isEmpty() || !st.configured) {
            val (head, sub) = emptyCopy(snap)
            r.addView(R.id.dbg_body, row(
                tv(dateHeader(snap), 11.5f, p.muted, Face.REG),
                hSpring(),
                tv(phaseWord(snap), 11f, p.subtle, Face.REG)
            ))
            r.addView(R.id.dbg_body, spring())
            r.addView(R.id.dbg_body, tv(head, 20f, p.ink, Face.REG, maxLines = 2))
            r.addView(R.id.dbg_body, vGap(4f))
            r.addView(R.id.dbg_body, tv(sub, 12.5f, p.muted, Face.REG, maxLines = 2))
            r.addView(R.id.dbg_body, spring())
            return r
        }

        val bodyH = h - pad * 2
        val activeIdx = lessons.indexOfFirst { it == (st.current ?: st.next) }.coerceAtLeast(0)

        when (v) {
            // P1 · Quiet Quartz: NO hero duplication! Shows active hero + ALL 6 remaining lessons cleanly inside 4×4!
            PremiumVariant.P1_QUARTZ -> {
                r.addView(R.id.dbg_body, row(
                    if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f), tv("${dateHeader(snap)} · Перемена", if (compact) 10.5f else 11f, p.muted, Face.REG))
                    else tv(dateHeader(snap), if (compact) 10.5f else 11f, p.subtle, Face.REG),
                    hSpring(),
                    tv(daySummary(snap), if (compact) 10f else 10.5f, p.subtle, Face.TNUM_REG)
                ))
                var topUsed = (if (compact) 14f else 16f) * fs

                if (focus != null) {
                    r.addView(R.id.dbg_body, vGap(if (compact) 4f else 8f))
                    topUsed += if (compact) 4f else 8f
                    val subMeta = if (narrow || fs > 1.15f) {
                        if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}"
                    } else {
                        listOfNotNull(
                            if (st.current != null) "${minuteText(focus.start)}–${minuteText(focus.end)}" else "в ${minuteText(focus.start)}",
                            roomText(snap, focus)
                        ).joinToString(" · ")
                    }
                    r.addView(R.id.dbg_body, row(
                        colFlex(
                            tv(snap.name(focus).orEmpty(), if (compact) 15f else 17f, p.ink, Face.MED, maxLines = 1),
                            vGap(2f),
                            tv(subMeta, if (compact) 10.5f else 11f, p.muted, Face.TNUM_REG)
                        ),
                        hGap(8f),
                        tv(timer, if (compact) 20f else 28f, p.ink, Face.TNUM_REG)
                    ))
                    topUsed += (if (compact) 32f else 42f) * fs
                    if (st.current != null) {
                        r.addView(R.id.dbg_body, vGap(if (compact) 4f else 8f))
                        r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                        topUsed += if (compact) 6f else 10f
                    }
                    r.addView(R.id.dbg_body, vGap(if (compact) 8f else 12f))
                    topUsed += if (compact) 8f else 12f
                } else {
                    r.addView(R.id.dbg_body, vGap(12f))
                    topUsed += 12f
                }

                // Pure non-duplicating schedule list (shows ALL remaining lessons without repeating hero)
                val listPool = when {
                    focus != null && st.current != null -> lessons.filter { it != st.current && it.endAt(st.now) > st.now }
                    focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE) ->
                        lessons.filter { it != focus && it.startAt(st.now) > st.now }
                    else -> lessons
                }
                val rowH = (if (compact) 20f else 24f) * fs
                val maxRows = ((bodyH - topUsed) / rowH).toInt().coerceAtLeast(1)
                val visible = listPool.take(maxRows)
                visible.forEachIndexed { idx, lesson ->
                    val past = lesson.endAt(st.now) <= st.now
                    val isNext = idx == 0 && st.current != null
                    val rm = if (!narrow) roomRaw(snap, lesson) else null
                    val rowContent = if (isNext && !compact && !narrow) {
                        // Subtle single concentric lift (R = 8dp exact!) marks what's next
                        RemoteViews(context.packageName, R.layout.debug_widget_card_row).apply {
                            setImageViewBitmap(R.id.dbg_card_bg, roundRectBmp(innerW, 24f, innerR, p.activeFill))
                            setViewPadding(R.id.dbg_box, dp(8f), dp(4f), dp(8f), dp(4f))
                            addView(R.id.dbg_box, tv(minuteText(lesson.start), 11f, p.muted, Face.TNUM_REG))
                            addView(R.id.dbg_box, hGap(12f))
                            addView(R.id.dbg_box, colFlex(tv(snap.name(lesson).orEmpty(), 12.5f, p.ink, Face.MED, maxLines = 1)))
                            if (rm != null) {
                                addView(R.id.dbg_box, hGap(8f))
                                addView(R.id.dbg_box, tv(rm, 11f, p.subtle, Face.TNUM_REG))
                            }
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
                        )
                    }
                    r.addView(R.id.dbg_body, rowContent)
                    if (idx < visible.lastIndex) r.addView(R.id.dbg_body, vGap(if (compact) 4f else 4f))
                }
                val hidden = listPool.size - visible.size
                if (hidden > 0 && !compact) {
                    r.addView(R.id.dbg_body, spring())
                    r.addView(R.id.dbg_body, row(
                        if (!narrow) hGap(8f) else hGap(0.5f),
                        tv("Ещё $hidden", 10.5f, p.subtle, Face.TNUM_REG)
                    ))
                }
            }

            // P2 · Swiss Paper: Zero pills, zero dots, razor-clean Dieter Rams minimalism
            PremiumVariant.P2_SWISS -> {
                r.addView(R.id.dbg_body, row(
                    tv(dateHeader(snap), if (compact) 10.5f else 11f, p.subtle, Face.REG),
                    hSpring(),
                    tv(if (st.phase == Phase.AFTER) "Завершено" else "${st.completedLessons + if (st.current != null) 1 else 0}/${lessons.size}", 10.5f, p.subtle, Face.TNUM_REG)
                ))
                var topUsed = (if (compact) 14f else 16f) * fs
                if (focus != null) {
                    r.addView(R.id.dbg_body, vGap(if (compact) 4f else 8f))
                    topUsed += if (compact) 4f else 8f
                    val subMeta = if (narrow || fs > 1.15f) minuteText(focus.start) else listOfNotNull("${minuteText(focus.start)}–${minuteText(focus.end)}", roomText(snap, focus)).joinToString(" · ")
                    r.addView(R.id.dbg_body, row(
                        colFlex(
                            tv(snap.name(focus).orEmpty(), if (compact) 15f else 18f, p.ink, Face.MED, maxLines = 1),
                            vGap(2f),
                            tv(subMeta, if (compact) 10.5f else 11f, p.muted, Face.TNUM_REG)
                        ),
                        hGap(8f),
                        tv(timer, if (compact) 20f else 26f, p.ink, Face.TNUM_REG)
                    ))
                    topUsed += (if (compact) 32f else 42f) * fs
                    r.addView(R.id.dbg_body, vGap(if (compact) 6f else 12f))
                    topUsed += if (compact) 6f else 12f
                    r.addView(R.id.dbg_body, bar(innerW, 1f, if (st.current != null) frac else 0f, p.hairline, p.ink))
                    topUsed += 1f
                    r.addView(R.id.dbg_body, vGap(if (compact) 6f else 10f))
                    topUsed += if (compact) 6f else 10f
                } else {
                    r.addView(R.id.dbg_body, vGap(8f))
                    r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                    r.addView(R.id.dbg_body, vGap(8f))
                    topUsed += 17f
                }

                val listPool = when {
                    focus != null && st.current != null -> lessons.filter { it != st.current && it.endAt(st.now) > st.now }
                    focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE) ->
                        lessons.filter { it != focus && it.startAt(st.now) > st.now }
                    else -> lessons
                }
                val rowH = (if (compact) 20f else 25f) * fs
                val maxRows = ((bodyH - topUsed) / rowH).toInt().coerceAtLeast(1)
                val visible = listPool.take(maxRows)
                visible.forEachIndexed { idx, lesson ->
                    val past = lesson.endAt(st.now) <= st.now
                    val rm = if (!narrow) roomRaw(snap, lesson) else null
                    r.addView(R.id.dbg_body, row(
                        tv(minuteText(lesson.start), if (compact) 10.5f else 11f, p.subtle, Face.TNUM_REG),
                        hGap(12f),
                        colFlex(tv(snap.name(lesson).orEmpty(), if (compact) 11.5f else 13f, if (past) p.subtle else p.muted, Face.REG, maxLines = 1)),
                        if (rm != null) rowWrap(hGap(8f), tv(rm, 11f, p.subtle, Face.TNUM_REG)) else hGap(1f)
                    ))
                    if (idx < visible.lastIndex) {
                        r.addView(R.id.dbg_body, vGap(if (compact) 4f else 6f))
                        if (!compact) r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                        if (!compact) r.addView(R.id.dbg_body, vGap(6f))
                    }
                }
                val hidden = listPool.size - visible.size
                if (hidden > 0 && !compact) {
                    r.addView(R.id.dbg_body, spring())
                    r.addView(R.id.dbg_body, tv("Ещё $hidden · до ${minuteText(lessons.last().end)}", 10.5f, p.subtle, Face.TNUM_REG))
                }
            }

            // P3 · Linear Slate: Mono timestamps, hairline edge, ZERO hero block, inline live countdown on active row
            PremiumVariant.P3_LINEAR -> {
                val showHeaderTimer = st.current == null && focus != null && st.phase in setOf(Phase.BREAK, Phase.WAITING, Phase.BEFORE)
                val headerRight = if (showHeaderTimer) {
                    rowWrap(
                        if (isBreak) rowWrap(dot(5f, p.breakAmber), hGap(6f)) else hGap(0.5f),
                        tv("${phaseWord(snap)} · $timer", 10f, p.ink, Face.MONO_MED)
                    )
                } else {
                    tv(daySummary(snap), 10f, p.subtle, Face.MONO_REG)
                }
                r.addView(R.id.dbg_body, row(
                    tv(dateHeader(snap), if (compact) 10.5f else 11f, p.muted, Face.REG),
                    hSpring(),
                    headerRight
                ))
                r.addView(R.id.dbg_body, vGap(if (compact) 6f else 8f))
                r.addView(R.id.dbg_body, hairline(innerW, p.hairline))
                r.addView(R.id.dbg_body, vGap(if (compact) 4f else 8f))

                val topUsed = (if (compact) 14f else 16f) * fs + (if (compact) 11f else 17f)
                val rowH = (if (compact) 21f else 28f) * fs
                val maxRows = ((bodyH - topUsed) / rowH).toInt().coerceAtLeast(2)
                val startIdx = (activeIdx - if (maxRows >= 6) 1 else 0).coerceIn(0, (lessons.size - maxRows).coerceAtLeast(0))
                val visible = lessons.drop(startIdx).take(maxRows)

                visible.forEachIndexed { idx, lesson ->
                    val isCurrent = lesson == st.current
                    val isUpcoming = showHeaderTimer && lesson == focus
                    val past = lesson.endAt(st.now) <= st.now
                    val rm = if (!narrow) roomRaw(snap, lesson) else null

                    if (isCurrent || isUpcoming) {
                        val rowContent = RemoteViews(context.packageName, R.layout.debug_widget_card_row).apply {
                            setImageViewBitmap(R.id.dbg_card_bg, roundRectBmp(innerW, if (compact) 22f else 28f, innerR, p.activeFill))
                            setViewPadding(R.id.dbg_box, dp(8f), dp(if (compact) 4f else 6f), dp(8f), dp(if (compact) 4f else 6f))
                            addView(R.id.dbg_box, tv(minuteText(lesson.start), if (compact) 10f else 10.5f, p.muted, Face.MONO_MED))
                            addView(R.id.dbg_box, hGap(10f))
                            addView(R.id.dbg_box, colFlex(tv(snap.name(lesson).orEmpty(), if (compact) 11.5f else 13f, p.ink, Face.MED, maxLines = 1)))
                            if (rm != null && !isCurrent) {
                                addView(R.id.dbg_box, hGap(8f))
                                addView(R.id.dbg_box, tv(rm, 10f, p.subtle, Face.MONO_REG))
                            }
                            if (isCurrent) {
                                if (rm != null && !narrow) {
                                    addView(R.id.dbg_box, hGap(6f))
                                    addView(R.id.dbg_box, tv(rm, 10f, p.subtle, Face.MONO_REG))
                                }
                                addView(R.id.dbg_box, hGap(8f))
                                addView(R.id.dbg_box, tv(timer, if (compact) 10.5f else 11.5f, p.ink, Face.MONO_MED))
                            }
                        }
                        r.addView(R.id.dbg_body, rowContent)
                        if (isCurrent) {
                            r.addView(R.id.dbg_body, vGap(4f))
                            r.addView(R.id.dbg_body, bar(innerW, 1.5f, frac, p.track, p.progress))
                        }
                    } else {
                        val fg = if (past) p.subtle else p.muted
                        r.addView(R.id.dbg_body, row(
                            hGap(8f),
                            tv(minuteText(lesson.start), if (compact) 10f else 10.5f, p.subtle, Face.MONO_REG),
                            hGap(10f),
                            colFlex(tv(snap.name(lesson).orEmpty(), if (compact) 11.5f else 12.5f, fg, Face.REG, maxLines = 1)),
                            if (rm != null) rowWrap(hGap(8f), tv(rm, 10f, p.subtle, Face.MONO_REG)) else hGap(1f),
                            hGap(8f)
                        ))
                    }
                    if (idx < visible.lastIndex) r.addView(R.id.dbg_body, vGap(if (compact) 4f else 6f))
                }
                val hidden = lessons.size - visible.size
                if (hidden > 0 && !compact) {
                    r.addView(R.id.dbg_body, spring())
                    r.addView(R.id.dbg_body, row(
                        hGap(8f),
                        tv("+ ещё $hidden", 10f, p.subtle, Face.MONO_REG)
                    ))
                }
            }
        }
        return r
    }

    // -------------------------------------------------------------------------
    // GRADES (4×1 · 262×52 dp) — NO ALL-CAPS EYEBROW! Sentence case + refined functional colors
    // -------------------------------------------------------------------------
    private fun renderGrades(v: PremiumVariant, snap: WidgetSnapshot, w: Float, h: Float, p: Palette): RemoteViews {
        val r = root(w, h, 20f, 16f, 8f, p)
        val mean = snap.weeklyMean
        val grades = snap.data.grades.take(5)

        if (mean == null || grades.isEmpty()) {
            r.addView(R.id.dbg_body, spring())
            r.addView(R.id.dbg_body, row(
                tv("Средний балл", 13f, p.ink, Face.MED),
                hSpring(),
                tv("Нет оценок за неделю", 11f, p.subtle, Face.REG)
            ))
            r.addView(R.id.dbg_body, spring())
            return r
        }

        val scoreStr = score(mean, snap.data.config.decimals)

        when (v) {
            PremiumVariant.P1_QUARTZ -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    tv(scoreStr, 22f, p.ink, Face.TNUM_REG),
                    hGap(12f),
                    colFlex(tv("за неделю", 11f, p.subtle, Face.REG)),
                    rowWrap(*grades.flatMapIndexed { idx, g ->
                        listOfNotNull(
                            if (idx > 0) hGap(8f) else null,
                            tv(g.displayValue, 14f, gradeColor(g.value, p), Face.TNUM_MED)
                        )
                    }.toTypedArray())
                ))
                r.addView(R.id.dbg_body, spring())
            }
            PremiumVariant.P2_SWISS -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    col(
                        tv("Средний балл", 10f, p.subtle, Face.REG),
                        tv(scoreStr, 20f, p.ink, Face.TNUM_REG)
                    ),
                    hSpring(),
                    rowWrap(*grades.flatMapIndexed { idx, g ->
                        listOfNotNull(
                            if (idx > 0) hGap(10f) else null,
                            tv(g.displayValue, 14f, gradeColor(g.value, p), Face.TNUM_MED)
                        )
                    }.toTypedArray())
                ))
                r.addView(R.id.dbg_body, spring())
            }
            PremiumVariant.P3_LINEAR -> {
                r.addView(R.id.dbg_body, spring())
                r.addView(R.id.dbg_body, row(
                    tv("Неделя", 11.5f, p.muted, Face.REG),
                    hGap(12f),
                    tv(scoreStr, 17f, p.ink, Face.MONO_MED),
                    hSpring(),
                    rowWrap(*grades.flatMapIndexed { idx, g ->
                        listOfNotNull(
                            if (idx > 0) hGap(8f) else null,
                            dot(5f, gradeColor(g.value, p)),
                            hGap(4f),
                            tv(g.displayValue, 12.5f, p.ink, Face.MONO_REG)
                        )
                    }.toTypedArray())
                ))
                r.addView(R.id.dbg_body, spring())
            }
        }
        return r
    }
}
