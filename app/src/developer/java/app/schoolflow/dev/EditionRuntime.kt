package app.schoolflow.dev

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import app.schoolflow.ai.AiViewModel
import app.schoolflow.data.SchoolData
import app.schoolflow.ui.Glyph
import app.schoolflow.ui.SettingLink
import okhttp3.Interceptor

object EditionRuntime : EditionFeatureSet {
    override val isDeveloperEdition = true

    override fun extraNetworkInterceptors(): List<Interceptor> = listOf(DeveloperNetworkInterceptor)

    override fun recordApiMetric(method: String, path: String, statusCode: Int, durationMs: Long, error: String?) {
        DeveloperDiagnosticsStore.record(method, path, statusCode, durationMs)
    }

    override fun markAppStartup(durationMs: Long) {
        DeveloperDiagnosticsStore.startupMs.value = durationMs
    }

    override fun recordSocketReconnect() {
        DeveloperDiagnosticsStore.recordReconnect()
    }

    @Composable
    override fun SettingsDeveloperSection(aiVm: AiViewModel, openDeveloperTools: () -> Unit, openDeveloperAccounts: () -> Unit) {
        Column {
            SettingLink(Glyph.TOOLS, "Инструменты разработчика", "Сеть, производительность и тесты", openDeveloperTools)
            SettingLink(Glyph.USER_PLUS, "Менеджер тестовых аккаунтов", null, openDeveloperAccounts)
        }
    }

    @Composable
    override fun DeveloperToolsRoute(
        data: SchoolData, aiVm: AiViewModel, openAccountManager: () -> Unit, back: () -> Unit
    ) = DeveloperToolsScreen(aiVm, openAccountManager, back)

    @Composable
    override fun DeveloperAccountManagerRoute(
        data: SchoolData, aiVm: AiViewModel, back: () -> Unit
    ) = DeveloperAccountManagerScreen(aiVm, back)
}
