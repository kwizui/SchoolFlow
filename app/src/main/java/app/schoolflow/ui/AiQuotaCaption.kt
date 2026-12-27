package app.schoolflow.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.schoolflow.ai.AiSettingsState
import app.schoolflow.ai.AiViewModel
import app.schoolflow.ai.entitlements
import kotlinx.coroutines.delay

@Composable
internal fun AiQuotaCaption(settings: AiSettingsState, aiVm: AiViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var failed by remember(settings.currentOwnerKey) { mutableStateOf(false) }
    val ent = remember(settings) { settings.entitlements() }
    val quota = settings.quota
    LaunchedEffect(lifecycleOwner, settings.currentOwnerKey, quota.resetAtEpochMs, quota.serverTimeEpochMs, failed) {
        if (!settings.usesAccountQuota) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (quota.resetAtEpochMs == 0L || quota.serverTimeEpochMs == 0L) {
                aiVm.refreshQuota { failed = it != null }
            }
            val untilReset = quota.resetAtEpochMs - quota.serverTimeEpochMs
            if (!failed && quota.resetAtEpochMs > 0L && untilReset > 0L) {
                delay(untilReset.coerceAtLeast(1_000L))
                aiVm.refreshQuota { failed = it != null }
                return@repeatOnLifecycle
            }
            var backoffMs = 60_000L
            repeat(4) {
                delay(backoffMs)
                aiVm.refreshQuota { failed = it != null }
                if (!failed) return@repeatOnLifecycle
                backoffMs = (backoffMs * 2L).coerceAtMost(300_000L)
            }
        }
    }
    when {
        ent.hasUnlimitedQuota -> Caption("Доступ к ИИ без дневного лимита")
        !settings.usesAccountQuota -> Caption("Для работы с облачным ИИ войдите в аккаунт SchoolFlow.")
        failed -> Caption("Осталось ${ent.remainingCloudToday} из ${ent.dailyCloudLimit} запросов")
        quota.resetAtEpochMs == 0L -> Caption("Проверяем дневной лимит ИИ…")
        ent.isQuotaBlocked -> Caption("Дневной лимит ИИ исчерпан. Доступ обновится завтра.")
        else -> Caption("Осталось ${ent.remainingCloudToday} из ${ent.dailyCloudLimit} запросов")
    }
}
