package app.schoolflow

import app.schoolflow.auth.UsernameValidator
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Release192AlphaTest {
    @Test
    fun passwordValidationEnforcesUnifiedEightCharMinimum() {
        assertNotNull(UsernameValidator.validatePassword("abc123"))
        assertNotNull(UsernameValidator.validatePassword("Pass12!"))
        assertNotNull(UsernameValidator.validatePassword("onlyletters"))
        assertNotNull(UsernameValidator.validatePassword("12345678"))
        assertNull(UsernameValidator.validatePassword("Pass1234"))
        assertNull(UsernameValidator.validatePassword("Pass1234", "Pass1234"))
        assertNotNull(UsernameValidator.validatePassword("Pass1234", "Pass1235"))
    }
}
