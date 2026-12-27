package app.schoolflow.dev

import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal enum class NetworkSimulation { OFFLINE, SLOW, UNAVAILABLE }

internal data class DeveloperApiMetric(
    val method: String,
    val route: String,
    val status: Int,
    val elapsedMs: Long,
    val atMs: Long
)

internal object DeveloperDiagnosticsStore {
    private const val CAPACITY = 80
    private val _metrics = MutableStateFlow(emptyList<DeveloperApiMetric>())
    val metrics = _metrics.asStateFlow()
    val simulations = MutableStateFlow(emptySet<NetworkSimulation>())
    val startupMs = MutableStateFlow<Long?>(null)
    val reconnects = MutableStateFlow(0)
    val includeSuccesses = MutableStateFlow(false)

    fun record(method: String, path: String, code: Int, elapsedMs: Long) {
        val safeMethod = when (method) {
            "GET", "POST", "PUT", "PATCH", "DELETE" -> method
            else -> "OTHER"
        }
        // Every stored route is a literal. IDs, query params, URLs and response data never enter the buffer.
        val route = when {
            path == "/v1/health" -> "/v1/health"
            path.startsWith("/v1/auth/") -> "/v1/auth/*"
            path.startsWith("/v1/dev/") -> "/v1/dev/*"
            path.startsWith("/v1/developer-keys/") -> "/v1/developer-keys/*"
            path.startsWith("/v1/sync/") -> "/v1/sync/*"
            path.startsWith("/v1/class-rating") -> "/v1/class-rating/*"
            path.startsWith("/v1/account") -> "/v1/account/*"
            else -> "/other"
        }
        val record = DeveloperApiMetric(safeMethod, route, code.coerceIn(0, 599), elapsedMs.coerceAtLeast(0), System.currentTimeMillis())
        _metrics.update { old -> (old + record).takeLast(CAPACITY) }
    }

    fun recordReconnect() = reconnects.update { it + 1 }

    fun setSimulation(mode: NetworkSimulation, enabled: Boolean) {
        simulations.update { if (enabled) it + mode else it - mode }
    }

    fun export(): String = buildString {
        appendLine("epoch_ms method route status duration_ms")
        metrics.value.forEach {
            appendLine("${it.atMs} ${it.method} ${it.route} ${it.status} ${it.elapsedMs}")
        }
    }
}

internal object DeveloperNetworkInterceptor : Interceptor {
    @Throws(IOException::class)
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        val started = SystemClock.elapsedRealtime()
        var status = 0
        try {
            val simulations = DeveloperDiagnosticsStore.simulations.value
            if (NetworkSimulation.OFFLINE in simulations) throw IOException("offline")
            if (NetworkSimulation.SLOW in simulations) {
                try {
                    Thread.sleep(1500)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted", error)
                }
            }
            val response = if (NetworkSimulation.UNAVAILABLE in simulations) {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(503).message("Service Unavailable").body("".toResponseBody()).build()
            } else {
                chain.proceed(request)
            }
            status = response.code
            return response
        } finally {
            EditionRuntime.recordApiMetric(request.method, path, status, SystemClock.elapsedRealtime() - started)
        }
    }
}
