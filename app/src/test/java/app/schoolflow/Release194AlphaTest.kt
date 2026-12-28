package app.schoolflow

import androidx.compose.ui.unit.dp
import app.schoolflow.ui.FlowSpace
import org.junit.Assert.assertEquals
import org.junit.Test

class Release194AlphaTest {
    @Test
    fun versionMetadataMatchesCurrentBuildAcrossBothEditions() {
        assertEquals(95, BuildConfig.VERSION_CODE)
        if (BuildConfig.IS_DEVELOPER_EDITION) {
            assertEquals("2.9.2-beta-dev", BuildConfig.VERSION_NAME)
        } else {
            assertEquals("2.9.2-beta", BuildConfig.VERSION_NAME)
        }
    }

    @Test
    fun originalDesignSpacingTokensRemainRestoredIntact() {
        assertEquals(56.dp, FlowSpace.row)
        assertEquals(48.dp, FlowSpace.touch)
        assertEquals(22.dp, FlowSpace.icon)
        assertEquals(16.dp, FlowSpace.gutter)
        assertEquals(12.dp, FlowSpace.compact)
        assertEquals(8.dp, FlowSpace.small)
    }
}
