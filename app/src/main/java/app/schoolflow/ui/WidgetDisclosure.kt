package app.schoolflow.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun WidgetDisclosure(open: Boolean, reveal: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val duration = if (LocalSchoolConfig.current.animations) 180 else 0
    val accent = LocalFlow.current.accent
    val anchor = remember { BringIntoViewRequester() }
    AnimatedVisibility(open,
        enter = expandVertically(tween(duration)) + fadeIn(tween(duration)),
        exit = shrinkVertically(tween(duration)) + fadeOut(tween(duration))) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(accent.copy(alpha = .30f)).bringIntoViewRequester(anchor))
            content()
        }
        LaunchedEffect(reveal) {
            if (reveal) {
                delay(duration.toLong())
                anchor.bringIntoView()
            }
        }
    }
}
