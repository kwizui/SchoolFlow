package app.schoolflow.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.schoolflow.diary.ConnectionNotice

/**
 * Pure AMOLED `#000000` connection/VPN advisory banner.
 * Double-height spacious layout with smooth vertical expand + fade and zero gray fill or ripples.
 */
@Composable
internal fun MeshConnectionBanner(notice: ConnectionNotice?, animations: Boolean, dismiss: () -> Unit) {
    var lastNotice by remember { mutableStateOf(notice) }
    SideEffect { if (notice != null) lastNotice = notice }

    AnimatedVisibility(
        visible = notice != null,
        enter = if (animations) {
            expandVertically(
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Bottom
            ) + fadeIn(animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing))
        } else EnterTransition.None,
        exit = if (animations) {
            shrinkVertically(
                animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Bottom
            ) + fadeOut(animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing))
        } else ExitTransition.None
    ) {
        val current = notice ?: lastNotice ?: return@AnimatedVisibility
        var showSplitTunnelTip by remember(current.vpnRelated) { mutableStateOf(false) }
        val title = current.title.ifBlank {
            if (current.vpnRelated) "Рекомендуем отключить VPN" else "Нет связи с МЭШ"
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF000000))
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(Color(0xFF1A1A1D))
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 104.dp)
                    .background(Color(0xFF000000))
                    .padding(start = FlowSpace.gutter, end = 6.dp, top = 18.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Top
            ) {
                FlowIcon(
                    if (current.vpnRelated) Glyph.SHIELD else Glyph.FLAG,
                    Color.White.copy(alpha = 0.88f),
                    Modifier.padding(top = 2.dp).size(22.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = current.text,
                        color = Color(0xFFA0A0A6),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (current.vpnRelated) {
                        Text(
                            text = if (showSplitTunnelTip) "Скрыть подсказку" else "Как настроить исключение?",
                            color = LocalFlow.current.accent,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .springClickable(role = Role.Button) { showSplitTunnelTip = !showSplitTunnelTip }
                        )
                        AnimatedVisibility(
                            visible = showSplitTunnelTip,
                            enter = expandVertically(tween(220)) + fadeIn(tween(180)),
                            exit = shrinkVertically(tween(180)) + fadeOut(tween(140))
                        ) {
                            Text(
                                text = "Если ваш VPN поддерживает раздельное туннелирование, добавьте SchoolFlow или домены МЭШ в список исключений — тогда отключать VPN полностью не понадобится.",
                                color = Color(0xFF8E8E93),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .semanticsLabel("Закрыть уведомление о соединении")
                        .springClickable(role = Role.Button, pressedScale = 0.9f, onClick = dismiss),
                    contentAlignment = Alignment.Center
                ) {
                    FlowIcon(Glyph.CLOSE, Color(0xFF8E8E93), Modifier.size(16.dp))
                }
            }
        }
    }
}
