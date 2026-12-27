package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class Release193AlphaTest {
    @Test
    fun homeworkDisplayDescriptionSuppressesDuplicateTitleAndPreservesDistinctBody() {
        val dup = HomeworkEntity(
            subjectId = "math",
            dueDay = 20000L,
            title = "Номера 214 и 215",
            text = "  номера 214 и 215  "
        )
        assertEquals("Номера 214 и 215", dup.displayTitle)
        assertEquals("", dup.displayDescription)

        val distinct = HomeworkEntity(
            subjectId = "math",
            dueDay = 20000L,
            title = "Параграф 14",
            text = "Решить задачи №1–5 на стр. 82"
        )
        assertEquals("Параграф 14", distinct.displayTitle)
        assertEquals("Решить задачи №1–5 на стр. 82", distinct.displayDescription)
    }
}
