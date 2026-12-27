package app.schoolflow.dev

import org.junit.Assert.*
import org.junit.Test

class DeveloperDiagnosticsStoreTest {
    @Test
    fun exportCapsRecordsAndUsesOnlySafeMethodsAndRouteTemplates() {
        repeat(90) {
            DeveloperDiagnosticsStore.record(
                "private-method", "/v1/dev/accounts/private-user/session?token=private-token", 503, 1500
            )
        }
        DeveloperDiagnosticsStore.record(
            "POST", "/v1/class-rating/entry?classScopeHash=private-scope", 200, 80
        )

        val export = DeveloperDiagnosticsStore.export()
        assertEquals(80, DeveloperDiagnosticsStore.metrics.value.size)
        assertTrue(export.contains("OTHER /v1/dev/* 503 1500"))
        assertTrue(export.contains("POST /v1/class-rating/* 200 80"))
        assertFalse(export.contains("private-"))
        assertFalse(export.contains("?"))
    }
}
