package app.schoolflow

import app.schoolflow.dev.EditionRuntime
import app.schoolflow.ui.Tab
import org.junit.Assert.*
import org.junit.Test

class Release191AlphaTest {
    @Test
    fun versionsAndEndpointsAreBoundToTheEdition() {
        assertTrue(BuildConfig.VERSION_CODE >= 40)
        assertEquals(BuildConfig.IS_DEVELOPER_EDITION, EditionRuntime.isDeveloperEdition)
        if (BuildConfig.IS_DEVELOPER_EDITION) {
            assertEquals("2.9.0-beta-dev", BuildConfig.VERSION_NAME)
            assertEquals("app.schoolflow.dev", BuildConfig.APPLICATION_ID)
            assertEquals("Development", BuildConfig.SERVER_ENVIRONMENT)
            assertTrue(BuildConfig.DEFAULT_SERVER_URL.endsWith(":8788") || BuildConfig.DEFAULT_SERVER_URL.startsWith("https://"))
            assertTrue(EditionRuntime.extraNetworkInterceptors().isNotEmpty())
        } else {
            assertEquals("2.9.0-beta", BuildConfig.VERSION_NAME)
            assertEquals("app.schoolflow", BuildConfig.APPLICATION_ID)
            assertEquals("Production", BuildConfig.SERVER_ENVIRONMENT)
            assertTrue(BuildConfig.DEFAULT_SERVER_URL.endsWith(":8787") || BuildConfig.DEFAULT_SERVER_URL.startsWith("https://"))
            assertTrue(EditionRuntime.extraNetworkInterceptors().isEmpty())
        }
    }

    @Test
    fun bottomNavigationHasFiveTabsWithoutConnect() {
        assertEquals(
            listOf("schedule", "grades", "tasks", "school", "settings"),
            Tab.entries.map { it.path }
        )
    }
}
