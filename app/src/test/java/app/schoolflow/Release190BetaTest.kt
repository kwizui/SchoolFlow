package app.schoolflow

import app.schoolflow.auth.UsernameValidator
import app.schoolflow.domain.BackupFormat
import app.schoolflow.ui.AppIconRegistry
import app.schoolflow.ui.Glyph
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class Release190BetaTest {

    @Test
    fun floatingTimerPillIsCompletelyRemovedFromUiAndState() {
        val srcRoot = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val rootKt = File(srcRoot, "app/schoolflow/ui/Root.kt").readText()
        val providerKt = File(srcRoot, "app/schoolflow/ui/LiveScheduleProvider.kt").readText()
        val stateKt = File(srcRoot, "app/schoolflow/domain/LiveScheduleState.kt").readText()

        assertFalse("Root.kt must NOT render FloatingTimerPill", rootKt.contains("FloatingTimerPill"))
        assertFalse("LiveScheduleProvider.kt must NOT define FloatingTimerPill", providerKt.contains("fun FloatingTimerPill"))
        assertFalse("LiveScheduleState.kt must NOT expose showFloatingPill", stateKt.contains("showFloatingPill"))
        assertTrue("UniformAiTriggerButton MUST remain in Root.kt", rootKt.contains("UniformAiTriggerButton"))
        assertFalse("Connect tab MUST be removed in 2.8.1 Alpha", rootKt.contains("CONNECT(\"connect\""))
    }

    @Test
    fun usernameValidatorEnforcesStrictFormatHomoglyphAndReservedProtection() {
        assertTrue(UsernameValidator.validateUsername("@Alex_Dev").valid)
        assertEquals("alex_dev", UsernameValidator.validateUsername("@Alex_Dev").normalized)
        assertTrue(UsernameValidator.validateUsername("student.2026").valid)

        assertFalse(UsernameValidator.validateUsername("\u0430lex_dev").valid)
        assertFalse(UsernameValidator.validateUsername("admin").valid)
        assertFalse(UsernameValidator.validateUsername("skullflow").valid)
        assertFalse(UsernameValidator.validateUsername("skul1f1ow").valid)
        assertFalse(UsernameValidator.validateUsername("adm1n").valid)
        assertFalse(UsernameValidator.validateUsername("ab").valid)
        assertFalse(UsernameValidator.validateUsername("1student").valid)
        assertFalse(UsernameValidator.validateUsername("alex..dev").valid)
        assertFalse(UsernameValidator.validateUsername("alex_").valid)

        assertNotNull(UsernameValidator.validatePassword("short1", "short1"))
        assertNotNull(UsernameValidator.validatePassword("onlyletters", "onlyletters"))
        assertNotNull(UsernameValidator.validatePassword("StrongPass1", "Different1"))
        assertNull(UsernameValidator.validatePassword("StrongPass1!", "StrongPass1!"))
    }

    @Test
    fun iconRegistryMapsPrivacyRole() {
        assertEquals(Glyph.PRIVACY, AppIconRegistry.glyphFor(AppIconRegistry.Role.SETTINGS_PRIVACY))
    }

    @Test
    fun legacyAccountStateDeserializesCleanly() {
        val legacyJson = """{"signedIn":true,"userId":"u-1","email":"old@example.com","displayName":"Old User","tier":"FREE"}"""
        val decoded = BackupFormat.tolerant.decodeFromString<app.schoolflow.ai.AccountState>(legacyJson)
        assertTrue(decoded.signedIn)
        assertEquals("u-1", decoded.userId)
        assertEquals("", decoded.username)
        assertEquals("", decoded.bio)
    }
}
