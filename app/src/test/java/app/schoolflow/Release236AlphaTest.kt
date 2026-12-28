package app.schoolflow

import org.junit.Assert.*
import org.junit.Test

class Release236AlphaTest {

    @Test
    fun versionIs236AlphaBuild66AndDefaultsToHttps() {
        val expectedVersion = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.2-beta-dev" else "2.9.2-beta"
        val expectedHost = if (BuildConfig.IS_DEVELOPER_EDITION) "https://dev-api.example.com" else "https://api.example.com"
        assertEquals(95, BuildConfig.VERSION_CODE)
        assertEquals(expectedVersion, BuildConfig.VERSION_NAME)
        assertTrue("DEFAULT_SERVER_URL must use HTTPS: ${BuildConfig.DEFAULT_SERVER_URL}", BuildConfig.DEFAULT_SERVER_URL.startsWith("https://"))
        assertFalse("DEFAULT_SERVER_URL must not expose internal port", BuildConfig.DEFAULT_SERVER_URL.contains(":8787") || BuildConfig.DEFAULT_SERVER_URL.contains(":8788"))
        assertEquals(expectedHost, BuildConfig.DEFAULT_SERVER_URL)
    }
}
