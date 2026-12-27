package app.schoolflow.dev

import androidx.compose.runtime.Composable
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.SchoolData
import okhttp3.Interceptor

/**
 * Compile-time edition boundary separating Standard Edition from Developer Edition (Sections 10, 15, 16).
 * Standard Edition binds an empty no-op object; Developer Edition supplies Developer Tools 1.0,
 * Developer Account Manager 1.0, network diagnostics, and test fault simulation strictly in `src/developer/`.
 */
interface EditionFeatureSet {
    val isDeveloperEdition: Boolean

    /** Optional OkHttp interceptor (empty list in Standard Edition). */
    fun extraNetworkInterceptors(): List<Interceptor> = emptyList()

    /** Record sanitized request metrics for Developer Tools diagnostics (no-op in Standard Edition). */
    fun recordApiMetric(method: String, path: String, statusCode: Int, durationMs: Long, error: String? = null) {}

    /** Record app startup timing (no-op in Standard Edition). */
    fun markAppStartup(durationMs: Long) {}

    fun recordSocketReconnect() {}

    /** Optional Developer Tools entry on the main Settings screen (not rendered in Standard Edition). */
    @Composable
    fun SettingsDeveloperSection(
        aiVm: AiViewModel,
        openDeveloperTools: () -> Unit,
        openDeveloperAccounts: () -> Unit
    ) {}

    /** Developer Tools 1.0 screen (only compiled into Developer Edition). */
    @Composable
    fun DeveloperToolsRoute(
        data: SchoolData,
        aiVm: AiViewModel,
        openAccountManager: () -> Unit,
        back: () -> Unit
    ) {}

    /** Developer Account Manager 1.0 screen (only compiled into Developer Edition). */
    @Composable
    fun DeveloperAccountManagerRoute(
        data: SchoolData,
        aiVm: AiViewModel,
        back: () -> Unit
    ) {}
}
