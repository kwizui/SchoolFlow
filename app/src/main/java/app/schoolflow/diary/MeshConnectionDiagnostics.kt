package app.schoolflow.diary

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

internal data class ConnectionNotice(
    val text: String,
    val vpnRelated: Boolean,
    val title: String = ""
)

internal fun vpnActive(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return try {
        @Suppress("DEPRECATION")
        manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: SecurityException) {
        false
    }
}

internal fun internetAvailable(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return try {
        val active = manager.activeNetwork ?: return false
        manager.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: SecurityException) {
        false
    }
}

internal fun DiaryProviderError?.isMeshConnectionFailure(): Boolean =
    this is DiaryProviderError.NetworkUnavailable || this is DiaryProviderError.ServiceUnavailable

internal fun decideConnectionNotice(
    errorType: DiaryProviderError?,
    vpn: Boolean,
    internet: Boolean,
    lastShownMs: Long,
    nowMs: Long,
    dismissedMs: Long = 0L
): ConnectionNotice? {
    if (!errorType.isMeshConnectionFailure() || !internet) return null
    val last = maxOf(lastShownMs, dismissedMs)
    if (last > 0L && nowMs - last in 0 until 15 * 60_000L) return null
    return if (vpn) {
        ConnectionNotice(
            title = "Рекомендуем отключить VPN",
            text = "VPN может влиять на стабильность подключения к МЭШ. При возникновении проблем попробуйте временно отключить его, если это безопасно.",
            vpnRelated = true
        )
    } else {
        ConnectionNotice(
            title = "Нет связи с МЭШ",
            text = "Не удалось подключиться к МЭШ. Данные дневника сохранены.",
            vpnRelated = false
        )
    }
}
