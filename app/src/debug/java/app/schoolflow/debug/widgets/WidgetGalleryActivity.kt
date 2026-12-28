package app.schoolflow.debug.widgets

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.schoolflow.data.AppConfig
import app.schoolflow.data.ThemeMode
import app.schoolflow.ui.SchoolTheme
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetStyle
import java.io.File
import kotlin.math.roundToInt

/**
 * Debug-only Widget Design Lab.
 * Compiled strictly into `debug` builds (`app/src/debug/`) — 0 bytes in `release` APKs.
 *
 * Interactive usage: browse all 5 widgets × (BEFORE + Variants A/B/C) × scenarios × surface modes.
 * Headless export: `adb shell am start -n app.schoolflow/.debug.widgets.WidgetGalleryActivity --ez export_all true`
 */
class WidgetGalleryActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.getBooleanExtra("export_all", false) == true) {
            window.decorView.post {
                val count = exportAllPngs()
                Log.i("WidgetGallery", "EXPORT_DONE count=$count dir=${exportDir().absolutePath}")
                finish()
            }
            return
        }
        if (intent?.getBooleanExtra("export_premium", false) == true) {
            window.decorView.post {
                val count = exportPremiumPngs()
                Log.i("WidgetGallery", "EXPORT_PREMIUM_DONE count=$count dir=${exportPremiumDir().absolutePath}")
                finish()
            }
            return
        }

        setContent {
            SchoolTheme(AppConfig(theme = ThemeMode.AMOLED, animations = false), applySystemBars = false) {
                var selectedKind by remember { mutableStateOf(WidgetKind.DAY) }
                var selectedScenario by remember { mutableStateOf(FixtureScenario.ACTIVE) }
                var selectedSurface by remember { mutableStateOf(SurfaceMode.AMOLED) }
                val snap = remember(selectedScenario) { WidgetPreviewFixtures.snapshot(selectedScenario) }
                val (wDp, hDp) = defaultSize(selectedKind)

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(androidx.compose.ui.graphics.Color.Black)
                        .systemBarsPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("Widget Design Lab (Debug)", style = MaterialTheme.typography.titleLarge, color = androidx.compose.ui.graphics.Color.White)

                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WidgetKind.entries.forEach { k ->
                            FilterChip(selected = k == selectedKind, onClick = { selectedKind = k }, label = { Text(k.name) })
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FixtureScenario.entries.forEach { s ->
                            FilterChip(selected = s == selectedScenario, onClick = { selectedScenario = s }, label = { Text(s.title) })
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SurfaceMode.entries.forEach { m ->
                            FilterChip(selected = m == selectedSurface, onClick = { selectedSurface = m }, label = { Text(m.label) })
                        }
                    }

                    DesignVariant.entries.forEach { variant ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(variant.label, style = MaterialTheme.typography.titleSmall, color = androidx.compose.ui.graphics.Color(0xFFF4F4F5))
                            Text(variant.subtitle, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF8E9199))
                            RemotePreviewCard(selectedKind, variant, snap, wDp, hDp, selectedSurface)
                        }
                    }
                }
            }
        }
    }

    private fun exportDir(): File = File(getExternalFilesDir(null) ?: filesDir, "widget_previews").apply { mkdirs() }
    private fun exportPremiumDir(): File = File(getExternalFilesDir(null) ?: filesDir, "widget_premium").apply { mkdirs() }

    private fun exportPremiumPngs(): Int {
        val dir = exportPremiumDir()
        dir.listFiles()?.forEach { it.delete() }
        var count = 0
        val active = WidgetPreviewFixtures.snapshot(FixtureScenario.ACTIVE)
        val longSnap = WidgetPreviewFixtures.snapshot(FixtureScenario.LONG_NAMES)
        val emptySnap = WidgetPreviewFixtures.snapshot(FixtureScenario.EMPTY)

        for (kind in WidgetKind.entries) {
            val (w, h) = defaultSize(kind)
            renderAndSave(dir, "${kind.name.lowercase()}_before.png", kind, DesignVariant.BEFORE, active, w, h, SurfaceMode.AMOLED, 1.0f)
            count++
            for (pv in PremiumVariant.entries) {
                renderPremiumAndSave(dir, "${kind.name.lowercase()}_${pv.code}.png", kind, pv, active, w, h, SurfaceMode.AMOLED, 1.0f)
                count++
            }
        }
        for (pv in PremiumVariant.entries) {
            renderPremiumAndSave(dir, "day_resized_4x2_${pv.code}.png", WidgetKind.DAY, pv, active, 262f, 132f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_resized_3x3_${pv.code}.png", WidgetKind.DAY, pv, active, 196f, 200f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_trans_dark_${pv.code}.png", WidgetKind.DAY, pv, active, 262f, 275f, SurfaceMode.TRANS_DARK, 1.0f)
            renderPremiumAndSave(dir, "day_trans_light_${pv.code}.png", WidgetKind.DAY, pv, active, 262f, 275f, SurfaceMode.TRANS_LIGHT, 1.0f)
            renderPremiumAndSave(dir, "day_break_${pv.code}.png", WidgetKind.DAY, pv, WidgetPreviewFixtures.snapshot(FixtureScenario.BREAK), 262f, 275f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_long_${pv.code}.png", WidgetKind.DAY, pv, longSnap, 262f, 275f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_three_${pv.code}.png", WidgetKind.DAY, pv, WidgetPreviewFixtures.snapshot(FixtureScenario.THREE_LESSONS), 262f, 275f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_weekend_${pv.code}.png", WidgetKind.DAY, pv, WidgetPreviewFixtures.snapshot(FixtureScenario.WEEKEND), 262f, 275f, SurfaceMode.AMOLED, 1.0f)
            renderPremiumAndSave(dir, "day_fs13_${pv.code}.png", WidgetKind.DAY, pv, active, 262f, 275f, SurfaceMode.AMOLED, 1.3f)
            renderPremiumAndSave(dir, "grades_empty_${pv.code}.png", WidgetKind.GRADES, pv, emptySnap, 262f, 52f, SurfaceMode.AMOLED, 1.0f)
            count += 10
        }
        return count
    }

    private fun renderPremiumAndSave(
        dir: File,
        filename: String,
        kind: WidgetKind,
        variant: PremiumVariant,
        snap: app.schoolflow.widget.WidgetSnapshot,
        widthDp: Float,
        heightDp: Float,
        surface: SurfaceMode,
        fontScale: Float
    ) {
        val cfg = Configuration(resources.configuration).apply { this.fontScale = fontScale }
        val ctx = createConfigurationContext(cfg)
        val density = ctx.resources.displayMetrics.density
        val padPx = (16 * density).roundToInt()
        val wPx = (widthDp * density).roundToInt()
        val hPx = (heightDp * density).roundToInt()
        val host = FrameLayout(ctx)
        val rv = WidgetPremiumRenderers(ctx).render(kind, variant, snap, widthDp, heightDp, surface)
        val child = rv.apply(ctx, host)
        child.measure(
            View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(hPx, View.MeasureSpec.EXACTLY)
        )
        child.layout(0, 0, wPx, hPx)
        val outW = wPx + padPx * 2
        val outH = hPx + padPx * 2
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawBackdrop(canvas, outW.toFloat(), outH.toFloat(), surface)
        canvas.save()
        canvas.translate(padPx.toFloat(), padPx.toFloat())
        child.draw(canvas)
        canvas.restore()
        File(dir, filename).outputStream().use { check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bmp.recycle()
    }

    private fun exportAllPngs(): Int {
        val dir = exportDir()
        dir.listFiles()?.forEach { it.delete() }
        var count = 0

        // 1. Primary comparison: all 5 widgets × (BEFORE, A, B, C) at realistic launcher sizes, AMOLED #000000
        val activeSnap = WidgetPreviewFixtures.snapshot(FixtureScenario.ACTIVE)
        for (kind in WidgetKind.entries) {
            val (w, h) = defaultSize(kind)
            for (variant in DesignVariant.entries) {
                renderAndSave(dir, "${kind.name.lowercase()}_${variant.code}.png", kind, variant, activeSnap, w, h, SurfaceMode.AMOLED, fontScale = 1.0f)
                count++
            }
        }

        // 2. DAY widget resize stress test (4×2 shrunk like Виджет-после-уменьшения.png & 3×3)
        for (variant in DesignVariant.entries) {
            renderAndSave(dir, "day_resized_4x2_${variant.code}.png", WidgetKind.DAY, variant, activeSnap, 262f, 132f, SurfaceMode.AMOLED, fontScale = 1.0f)
            renderAndSave(dir, "day_resized_3x3_${variant.code}.png", WidgetKind.DAY, variant, activeSnap, 196f, 200f, SurfaceMode.AMOLED, fontScale = 1.0f)
            count += 2
        }

        // 3. DAY transparent over dark & light wallpapers
        for (variant in listOf(DesignVariant.A, DesignVariant.B, DesignVariant.C)) {
            renderAndSave(dir, "day_trans_dark_${variant.code}.png", WidgetKind.DAY, variant, activeSnap, 262f, 275f, SurfaceMode.TRANS_DARK, fontScale = 1.0f)
            renderAndSave(dir, "day_trans_light_${variant.code}.png", WidgetKind.DAY, variant, activeSnap, 262f, 275f, SurfaceMode.TRANS_LIGHT, fontScale = 1.0f)
            count += 2
        }

        // 4. Key state & edge-case matrix (Long Russian subjects, Break, Weekend, Empty, 1.3x fontScale)
        val scenarios = listOf(
            FixtureScenario.LONG_NAMES,
            FixtureScenario.BREAK,
            FixtureScenario.BEFORE,
            FixtureScenario.FINISHED,
            FixtureScenario.WEEKEND,
            FixtureScenario.EMPTY,
            FixtureScenario.THREE_LESSONS
        )
        for (scenario in scenarios) {
            val snap = WidgetPreviewFixtures.snapshot(scenario)
            for (variant in listOf(DesignVariant.A, DesignVariant.B, DesignVariant.C)) {
                renderAndSave(dir, "day_${scenario.key}_${variant.code}.png", WidgetKind.DAY, variant, snap, 262f, 275f, SurfaceMode.AMOLED, fontScale = 1.0f)
                count++
            }
        }
        // Long Russian subject on SMALL & WIDE + fontScale 1.3x on DAY
        val longSnap = WidgetPreviewFixtures.snapshot(FixtureScenario.LONG_NAMES)
        for (variant in listOf(DesignVariant.A, DesignVariant.B, DesignVariant.C)) {
            renderAndSave(dir, "small_long_${variant.code}.png", WidgetKind.SMALL, variant, longSnap, 128f, 128f, SurfaceMode.AMOLED, fontScale = 1.0f)
            renderAndSave(dir, "wide_long_${variant.code}.png", WidgetKind.WIDE, variant, longSnap, 262f, 122f, SurfaceMode.AMOLED, fontScale = 1.0f)
            renderAndSave(dir, "day_fs13_${variant.code}.png", WidgetKind.DAY, variant, activeSnap, 262f, 275f, SurfaceMode.AMOLED, fontScale = 1.3f)
            count += 3
        }

        // 5. Empty grades state
        val emptySnap = WidgetPreviewFixtures.snapshot(FixtureScenario.EMPTY)
        for (variant in listOf(DesignVariant.A, DesignVariant.B, DesignVariant.C)) {
            renderAndSave(dir, "grades_empty_${variant.code}.png", WidgetKind.GRADES, variant, emptySnap, 262f, 52f, SurfaceMode.AMOLED, fontScale = 1.0f)
            count++
        }

        return count
    }

    private fun renderAndSave(
        dir: File,
        filename: String,
        kind: WidgetKind,
        variant: DesignVariant,
        snap: app.schoolflow.widget.WidgetSnapshot,
        widthDp: Float,
        heightDp: Float,
        surface: SurfaceMode,
        fontScale: Float
    ) {
        val cfg = Configuration(resources.configuration).apply { this.fontScale = fontScale }
        val ctx = createConfigurationContext(cfg)
        val density = ctx.resources.displayMetrics.density
        val padPx = (16 * density).roundToInt()
        val wPx = (widthDp * density).roundToInt()
        val hPx = (heightDp * density).roundToInt()
        val host = FrameLayout(ctx)
        val rv = if (variant == DesignVariant.BEFORE) {
            StyledWidgetRenderer(ctx).render(snap, WidgetStyle.forKind(kind), widthDp, heightDp, preview = true, allowLive = false)
        } else {
            WidgetVariantRenderers(ctx).render(kind, variant, snap, widthDp, heightDp, surface)
        }
        val child = rv.apply(ctx, host)
        child.measure(
            View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(hPx, View.MeasureSpec.EXACTLY)
        )
        child.layout(0, 0, wPx, hPx)

        val outW = wPx + padPx * 2
        val outH = hPx + padPx * 2
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawBackdrop(canvas, outW.toFloat(), outH.toFloat(), surface)
        canvas.save()
        canvas.translate(padPx.toFloat(), padPx.toFloat())
        child.draw(canvas)
        canvas.restore()

        File(dir, filename).outputStream().use {
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bmp.recycle()
    }

    private fun drawBackdrop(canvas: Canvas, w: Float, h: Float, surface: SurfaceMode) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        when (surface) {
            SurfaceMode.AMOLED -> {
                // Dark neutral matte backdrop so #000000 widget corners are clearly visible
                paint.color = 0xFF14161B.toInt()
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            SurfaceMode.TRANS_DARK -> {
                paint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(0xFF1B1932.toInt(), 0xFF3E264A.toInt(), 0xFF18293E.toInt()),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            SurfaceMode.TRANS_LIGHT -> {
                paint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(0xFFE7ECF2.toInt(), 0xFFD8DEE8.toInt(), 0xFFF2ECE6.toInt()),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
        }
    }

    companion object {
        internal fun defaultSize(kind: WidgetKind): Pair<Float, Float> = when (kind) {
            WidgetKind.SMALL -> 128f to 128f
            WidgetKind.STRIP -> 262f to 52f
            WidgetKind.WIDE -> 262f to 122f
            WidgetKind.DAY -> 262f to 275f
            WidgetKind.GRADES -> 262f to 52f
        }
    }
}

@Composable
private fun RemotePreviewCard(
    kind: WidgetKind,
    variant: DesignVariant,
    snap: app.schoolflow.widget.WidgetSnapshot,
    widthDp: Float,
    heightDp: Float,
    surface: SurfaceMode
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val bg = when (surface) {
        SurfaceMode.AMOLED -> androidx.compose.ui.graphics.Color(0xFF14161B)
        SurfaceMode.TRANS_DARK -> androidx.compose.ui.graphics.Color(0xFF2B1F3A)
        SurfaceMode.TRANS_LIGHT -> androidx.compose.ui.graphics.Color(0xFFDCE3EC)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(14.dp),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { FrameLayout(ctx) },
            update = { host ->
                host.removeAllViews()
                val rv = if (variant == DesignVariant.BEFORE) {
                    StyledWidgetRenderer(ctx).render(snap, WidgetStyle.forKind(kind), widthDp, heightDp, preview = true, allowLive = false)
                } else {
                    WidgetVariantRenderers(ctx).render(kind, variant, snap, widthDp, heightDp, surface)
                }
                val view = rv.apply(ctx, host)
                host.addView(
                    view,
                    FrameLayout.LayoutParams(
                        with(density) { widthDp.dp.toPx().roundToInt() },
                        with(density) { heightDp.dp.toPx().roundToInt() }
                    )
                )
            },
            modifier = Modifier.size(widthDp.dp, heightDp.dp)
        )
    }
}
