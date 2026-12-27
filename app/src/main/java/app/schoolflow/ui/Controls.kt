package app.schoolflow.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

/**
 * Tactile, zero-ripple toggle switch with spring thumb slide & subtle physical compression on press.
 * Never renders any gray rectangular Material overlay, ripple ring, or gray outline border.
 */
@Composable
internal fun FlowSwitch(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    val colors = LocalFlow.current
    val animate = LocalSchoolConfig.current.animations
    val haptics = LocalHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val track by animateColorAsState(
        if (checked) colors.accent else colors.selectedSurface,
        FlowMotion.control(animate),
        label = "switch_track"
    )
    val thumb by animateColorAsState(
        if (checked) colors.onAccent else colors.secondary,
        FlowMotion.control(animate),
        label = "switch_thumb"
    )
    val thumbWidth by animateDpAsState(
        if (pressed) 24.dp else 20.dp,
        FlowMotion.press(animate),
        label = "switch_thumb_stretch"
    )
    val travel by animateDpAsState(
        when {
            checked && pressed -> 20.dp
            checked -> 24.dp
            else -> 4.dp
        },
        FlowMotion.control(animate),
        label = "switch_position"
    )

    Box(
        Modifier
            .size(FlowSpace.row, FlowSpace.touch)
            .pressScale(interactionSource, pressedScale = 0.94f)
            .semanticsLabel(label)
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Switch
            ) { next ->
                haptics.toggle(next)
                onChange(next)
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(48.dp, 28.dp)
                .background(track, CircleShape),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                Modifier
                    .offset { IntOffset(travel.roundToPx(), 0) }
                    .size(width = thumbWidth, height = 20.dp)
                    .background(thumb, CircleShape)
            )
        }
    }
}

/**
 * Minimal animated binary checkmark toggle for homework completion.
 * One tap marks done/undone with spring scale, smooth checkmark stroke draw, and light haptic feedback.
 * Zero gray ripple, zero border clutter, always >= 48 dp touch target.
 */
@Composable
internal fun FlowCheckmarkToggle(
    checked: Boolean,
    label: String,
    modifier: Modifier = Modifier,
    visualSize: Dp = 24.dp,
    enabled: Boolean = true,
    onToggle: (Boolean) -> Unit
) {
    val c = LocalFlow.current
    val animate = LocalSchoolConfig.current.animations
    val haptics = LocalHaptics.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val fill by animateColorAsState(
        targetValue = if (checked) c.green else if (c.isLight) Color(0xFFEEEEF2) else Color(0xFF1A1A20),
        animationSpec = if (animate) tween(180) else FlowMotion.control(false),
        label = "hw_check_fill"
    )
    val checkColor = if (c.isLight) Color.White else Color.Black
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (animate) tween(200) else FlowMotion.control(false),
        label = "hw_check_draw"
    )
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> 0.86f
            checked -> 1.0f
            else -> 0.96f
        },
        animationSpec = if (animate) spring(dampingRatio = 0.55f, stiffness = 620f) else FlowMotion.control(false),
        label = "hw_check_scale"
    )

    Box(
        modifier = modifier
            .size(FlowSpace.touch)
            .semanticsLabel(label)
            .toggleable(
                value = checked,
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Checkbox
            ) { next ->
                haptics.toggle(next)
                onToggle(next)
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(visualSize)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(RoundedCornerShape(8.dp))
                .background(fill),
            contentAlignment = Alignment.Center
        ) {
            if (progress > 0.01f) {
                val clampedProgress = progress.coerceIn(0f, 1f)
                Spacer(
                    Modifier
                        .size(visualSize * 0.58f)
                        .drawWithCache {
                            val fullPath = Path().apply {
                                moveTo(size.width * 0.12f, size.height * 0.54f)
                                lineTo(size.width * 0.40f, size.height * 0.82f)
                                lineTo(size.width * 0.90f, size.height * 0.22f)
                            }
                            val measure = PathMeasure().apply { setPath(fullPath, false) }
                            val drawn = Path()
                            val stroke = Stroke(
                                width = 2.4.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                            onDrawBehind {
                                drawn.reset()
                                measure.getSegment(0f, measure.length * clampedProgress, drawn, true)
                                drawPath(path = drawn, color = checkColor, style = stroke)
                            }
                        }
                )
            }
        }
    }
}
