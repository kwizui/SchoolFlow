package app.schoolflow.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.animateSizeAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal const val SEGMENT_ANIMATION_MILLIS = 240

private val SelectedSegmentFill = Color(0xFF172744)
private val SelectedSegmentText = Color(0xFF8EB9FF)
private val SegmentText = Color(0xFFC1C4CC)
private val DisabledSegmentText = Color(0xFF80838D)

@Composable
internal fun <T> UnifiedSlidingSegmentedControl(
    segments: List<T>,
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    segmentEnabled: (T) -> Boolean = { true },
    segmentModifier: (T) -> Modifier = { Modifier },
    minSegmentWidth: Dp = 0.dp,
    vertical: Boolean = false,
    role: Role = if (vertical) Role.RadioButton else Role.Tab,
    allowReselect: Boolean = false,
    hapticFeedback: Boolean = true,
    content: @Composable (T, Boolean) -> Unit
) {
    if (segments.isEmpty()) return
    val haptics = LocalHaptics.current
    val animations = LocalSchoolConfig.current.animations
    val bounds = remember(segments) { mutableStateMapOf<T, Rect>() }
    val shape = RoundedCornerShape(13.dp)
    val scroll = rememberScrollState()

    val c = LocalFlow.current
    val containerFill = if (c.isLight) c.raised else c.surface
    val selectedFill = if (c.isLight) c.accent.copy(alpha = 0.14f) else SelectedSegmentFill
    val selectedTextColor = if (c.isLight) c.accent else SelectedSegmentText
    val normalTextColor = if (c.isLight) c.secondary else SegmentText
    val disabledTextColor = if (c.isLight) c.tertiary else DisabledSegmentText

    BoxWithConstraints(modifier.fillMaxWidth().clip(shape).background(containerFill)) {
        val width = maxOf(maxWidth, minSegmentWidth * segments.size)
        val scrolling = !vertical && width > maxWidth
        Box(
            if (vertical) Modifier.fillMaxWidth()
            else Modifier.then(if (scrolling) Modifier.horizontalScroll(scroll) else Modifier).width(width)
        ) {
            val target = segments.indexOfFirst { it == selected }
                .takeIf { it >= 0 }?.let { bounds[segments[it]] }
            if (target != null) {
                val offset by animateOffsetAsState(
                    target.topLeft,
                    if (animations) tween(SEGMENT_ANIMATION_MILLIS, easing = FastOutSlowInEasing) else snap(),
                    label = "segment indicator position"
                )
                val size by animateSizeAsState(
                    target.size,
                    if (animations) tween(SEGMENT_ANIMATION_MILLIS, easing = FastOutSlowInEasing) else snap(),
                    label = "segment indicator size"
                )
                Canvas(Modifier.matchParentSize()) {
                    val inset = 3.dp.toPx()
                    drawRoundRect(
                        color = selectedFill,
                        topLeft = offset + Offset(inset, inset),
                        size = Size((size.width - 2 * inset).coerceAtLeast(0f), (size.height - 2 * inset).coerceAtLeast(0f)),
                        cornerRadius = CornerRadius(10.dp.toPx())
                    )
                }
            }

            val cells: @Composable (Modifier) -> Unit = { cellModifier ->
                segments.forEach { item ->
                    key(item) {
                        val isSelected = item == selected
                        val isEnabled = enabled && segmentEnabled(item)
                        Box(
                            cellModifier
                                .heightIn(min = 48.dp)
                                .onPlaced { coordinates ->
                                    val rect = Rect(
                                        coordinates.positionInParent(),
                                        Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())
                                    )
                                    if (bounds[item] != rect) bounds[item] = rect
                                }
                                .then(segmentModifier(item))
                                .selectable(
                                    selected = isSelected,
                                    interactionSource = null,
                                    indication = null,
                                    enabled = isEnabled,
                                    role = role
                                ) {
                                    if (!isSelected || allowReselect) {
                                        if (!isSelected && hapticFeedback) haptics.tabSwitch()
                                        onSelect(item)
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            contentAlignment = if (vertical) Alignment.CenterStart else Alignment.Center
                        ) {
                            val targetContentColor = when {
                                !isEnabled -> disabledTextColor
                                isSelected -> selectedTextColor
                                else -> normalTextColor
                            }
                            val animatedContentColor by animateColorAsState(
                                targetValue = targetContentColor,
                                animationSpec = if (animations) tween(SEGMENT_ANIMATION_MILLIS, easing = FastOutSlowInEasing) else snap(),
                                label = "segment text color"
                            )
                            CompositionLocalProvider(
                                LocalContentColor provides animatedContentColor
                            ) { content(item, isSelected) }
                        }
                    }
                }
            }
            if (vertical) {
                Column(Modifier.fillMaxWidth().selectableGroup()) { cells(Modifier.fillMaxWidth()) }
            } else {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
                    cells(Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
        if (scrolling) {
            val viewport = constraints.maxWidth
            val cell = with(LocalDensity.current) { (width / segments.size).roundToPx() }
            LaunchedEffect(selected, viewport) {
                val index = segments.indexOfFirst { it == selected }
                if (index >= 0) {
                    val left = index * cell
                    val right = left + cell
                    val desired = when {
                        left < scroll.value -> left
                        right > scroll.value + viewport -> right - viewport
                        else -> scroll.value
                    }
                    if (animations) scroll.animateScrollTo(desired) else scroll.scrollTo(desired)
                }
            }
        }
    }
}

@Composable
internal fun SegmentLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}
