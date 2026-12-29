package app.schoolflow.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.schoolflow.R
import app.schoolflow.copyText
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.styledSubject
import app.schoolflow.domain.status
import app.schoolflow.widget.StyledWidgetRenderer
import app.schoolflow.widget.ReminderSystem
import app.schoolflow.widget.WidgetSnapshot
import app.schoolflow.widget.WidgetStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.roundToInt

internal enum class PreviewMoment(@param:StringRes val labelRes: Int, val minute: Int) {
    ACTUAL(R.string.widget_preview_moment_actual, -1), START(R.string.widget_preview_moment_start, 480),
    MIDDLE(R.string.widget_preview_moment_middle, 503), LEFT_20(R.string.widget_preview_moment_left_20, 505),
    LEFT_10(R.string.widget_preview_moment_left_10, 515), LEFT_7(R.string.widget_preview_moment_left_7, 518),
    LEFT_5(R.string.widget_preview_moment_left_5, 520), LEFT_3(R.string.widget_preview_moment_left_3, 522),
    LEFT_1(R.string.widget_preview_moment_left_1, 524),
    BREAK(R.string.widget_preview_moment_break, 530), BEFORE(R.string.widget_preview_moment_before, 460),
    FINISHED(R.string.widget_preview_moment_finished, 1320), FREE(R.string.widget_preview_moment_free, 1440),
    EMPTY(R.string.widget_preview_moment_empty, 120);

    val label: String get() = copyText(labelRes)
}

internal enum class PreviewBackdrop(@param:StringRes val labelRes: Int, val color: Color) {
    DARK(R.string.widget_preview_backdrop_dark, Color(0xFF202633)),
    LIGHT(R.string.widget_preview_backdrop_light, Color(0xFFE0E7EE)),
    COLOR(R.string.widget_preview_backdrop_color, Color(0xFF69578E)),
    PHOTO(R.string.widget_preview_backdrop_photo, Color(0xFF252633));

    val label: String get() = copyText(labelRes)
}

internal enum class PreviewNight(@param:StringRes val labelRes: Int) {
    SYSTEM(R.string.widget_preview_night_system),
    DARK(R.string.widget_preview_night_dark),
    LIGHT(R.string.widget_preview_night_light);

    val label: String get() = copyText(labelRes)
}

internal data class WidgetPreviewSize(val label: String, val width: Int, val height: Int)

internal val previewSizes = listOf(
    WidgetPreviewSize("1×1", 55, 55), WidgetPreviewSize("2×1", 113, 56), WidgetPreviewSize("2×2", 112, 110),
    WidgetPreviewSize("3×1", 165, 58), WidgetPreviewSize("3×2", 165, 115), WidgetPreviewSize("3×3", 165, 180),
    WidgetPreviewSize("4×1", 218, 48), WidgetPreviewSize("4×2", 218, 115), WidgetPreviewSize("4×3", 218, 180),
    WidgetPreviewSize("4×4", 218, 236), WidgetPreviewSize("5×1", 275, 60), WidgetPreviewSize("5×2", 275, 120),
    WidgetPreviewSize("5×4", 275, 240)
)

internal fun previewSnapshot(data: SchoolData, now: ZonedDateTime, moment: PreviewMoment, subjectName: String,
                             longName: Boolean, rows: Int): WidgetSnapshot {
    if (moment == PreviewMoment.ACTUAL) return WidgetSnapshot(data, data.status(now))
    val monday = LocalDate.of(2026, 12, 7)
    val subjects = listOf(
        subjectName,
        copyText(R.string.widget_preview_sample_physics),
        copyText(R.string.widget_preview_sample_history),
        copyText(R.string.widget_preview_sample_english)
    ).map(::styledSubject)
    val first = subjects.first()
    val shown = if (longName) first.copy(name = copyText(R.string.widget_preview_sample_long, first.name)) else first
    val slots = if (moment == PreviewMoment.EMPTY) emptyList() else (0 until rows.coerceIn(2, 16)).map { i ->
        LessonEntity(subjectId = subjects[i % subjects.size].id, weekday = 1, position = i + 1,
            room = if (i % 3 != 1) "30${i + 1}" else "", startMinute = 480 + i * 55, endMinute = 525 + i * 55)
    }
    val fixture = SchoolData(
        subjects = listOf(shown) + subjects.drop(1), lessons = slots,
        grades = listOf(5, 4, 5).map { value ->
            GradeEntity(subjectId = first.id, value = value, weight = 1.0, typeId = "answer", epochDay = monday.toEpochDay())
        },
        homework = listOf(HomeworkEntity(subjectId = first.id, text = copyText(R.string.widget_preview_sample_hw), dueDay = monday.toEpochDay() + 1)),
        config = data.config
    )
    val previewTime = monday.atStartOfDay(now.zone).plusMinutes(moment.minute.toLong())
    return WidgetSnapshot(fixture, fixture.status(previewTime))
}

@Composable
internal fun WidgetCardPreview(
    snapshot: WidgetSnapshot, style: WidgetStyle, size: WidgetPreviewSize, backdrop: PreviewBackdrop,
    night: PreviewNight, imageUri: Uri?, modifier: Modifier = Modifier, maximum: Dp = 226.dp,
    sharedRenderer: StyledWidgetRenderer? = null,
    framelessPureBlack: Boolean = false
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val themed = remember(context, configuration, night) {
        if (night == PreviewNight.SYSTEM) context else {
            val override = Configuration(configuration)
            val mode = if (night == PreviewNight.DARK) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            override.uiMode = (override.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            context.createConfigurationContext(override)
        }
    }
    val isLocalRenderer = !(night == PreviewNight.SYSTEM && sharedRenderer != null)
    val renderer = if (!isLocalRenderer) checkNotNull(sharedRenderer)
        else remember(themed, configuration) { StyledWidgetRenderer(themed) }
    if (isLocalRenderer) {
        DisposableEffect(renderer) {
            onDispose { renderer.clearCaches() }
        }
    }
    // The same exact-update safety check is used on the launcher and in the editor.
    var liveAllowed by androidx.compose.runtime.remember(context) {
        androidx.compose.runtime.mutableStateOf(ReminderSystem.canScheduleExact(context))
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(context) {
        liveAllowed = ReminderSystem.canScheduleExact(context)
        onPauseOrDispose { }
    }
    val initialRemote = remember(renderer, snapshot, style, size, liveAllowed) {
        if (app.schoolflow.widget.QuietQuartzWidgetRenderer.canRender(style)) {
            runCatching {
                renderer.render(snapshot, style, size.width.toFloat(), size.height.toFloat(), preview = true, allowLive = liveAllowed)
            }.onFailure { err ->
                android.util.Log.w("WidgetPreview", "Sync preview render failed for ${size.label}", err)
            }.getOrNull()
        } else null
    }
    val remote by produceState(initialRemote, renderer, snapshot, style, size, liveAllowed) {
        if (initialRemote != null) {
            value = initialRemote
        } else {
            value = withContext(Dispatchers.Default) {
                runCatching {
                    renderer.render(snapshot, style, size.width.toFloat(), size.height.toFloat(), preview = true, allowLive = liveAllowed)
                }.onFailure { err ->
                    android.util.Log.w("WidgetPreview", "Preview render failed for ${size.label}", err)
                }.getOrNull()
            }
        }
    }
    val previewPicture by produceState<Bitmap?>(null, context, imageUri, backdrop) {
        value = if (imageUri == null || backdrop != PreviewBackdrop.PHOTO) null
        else withContext(Dispatchers.IO) { loadPreview(context, imageUri) }
    }

    val backdropModifier = when {
        framelessPureBlack -> modifier.fillMaxWidth().background(Color.Black)
        backdrop == PreviewBackdrop.COLOR -> modifier.fillMaxWidth().clip(FlowShape.card).background(Brush.linearGradient(
            listOf(Color(0xFF3E2D68), Color(0xFF5A4988), Color(0xFF236E86), Color(0xFF1A3A5C))
        ))
        else -> modifier.fillMaxWidth().clip(FlowShape.card).background(backdrop.color)
    }
    BoxWithConstraints(backdropModifier, contentAlignment = Alignment.Center) {
        val horizontalInset = if (framelessPureBlack) 8.dp else 16.dp
        val verticalPad = if (framelessPureBlack) 12.dp else 8.dp
        val scale = minOf(1f, (maxWidth - horizontalInset).value.coerceAtLeast(32f) / size.width, maximum.value / size.height)
        if (!framelessPureBlack && previewPicture != null) {
            Image(checkNotNull(previewPicture).asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        }
        AndroidView(
            factory = { FrameLayout(themed) },
            update = { host ->
                val views = remote
                if (views != null && host.tag !== views) {
                    host.removeAllViews()
                    val child = views.apply(themed, host)
                    host.addView(child, FrameLayout.LayoutParams(
                        with(density) { size.width.dp.toPx().roundToInt() },
                        with(density) { size.height.dp.toPx().roundToInt() }
                    ))
                    host.tag = views
                    host.requestLayout()
                    host.invalidate()
                }
                host.getChildAt(0)?.apply {
                    pivotX = 0f
                    pivotY = 0f
                    scaleX = scale
                    scaleY = scale
                }
            },
            onReset = { host ->
                host.removeAllViews()
                host.tag = null
            },
            onRelease = { host ->
                host.removeAllViews()
                host.tag = null
            },
            modifier = Modifier.padding(vertical = verticalPad).size((size.width * scale).dp, (size.height * scale).dp)
        )
    }
    if (backdrop == PreviewBackdrop.PHOTO && imageUri != null && previewPicture == null) {
        Text(copyText(R.string.widget_preview_photo_unavailable), style = MaterialTheme.typography.labelSmall)
    }
}

private fun loadPreview(context: Context, uri: Uri): Bitmap? = runCatching {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000)
    var sample = 1
    while (maxOf(bounds.outHeight, bounds.outWidth) / sample > 768) sample *= 2
    resolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}.getOrNull()
