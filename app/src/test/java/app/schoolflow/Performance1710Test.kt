package app.schoolflow

import app.schoolflow.data.HomeworkEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubtaskItem
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.BackupFormat
import app.schoolflow.ui.prettyLatexToUnicode
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Performance1710Test {

    @Test
    fun schoolDataSubjectLookupIsFastAndSurvivesSerializationRoundtrip() {
        val subjects = (1..200).map { i -> SubjectEntity(id = "sub-$i", name = "Предмет $i") }
        val data = SchoolData(subjects = subjects)
        assertEquals("Предмет 1", data.subject("sub-1")?.name)
        assertEquals("Предмет 200", data.subject("sub-200")?.name)
        assertNull(data.subject("missing"))

        val encoded = BackupFormat.encode(data)
        val decoded = BackupFormat.decodeBundle(encoded).data
        assertEquals(200, decoded.subjects.size)
        assertEquals("Предмет 142", decoded.subject("sub-142")?.name)
    }

    @Test
    fun homeworkDecodedHelpersFastPathEmptyAndDecodeValidJson() {
        val emptyTask = HomeworkEntity(subjectId = "s1", text = "Задача", dueDay = 20_000L)
        assertTrue(emptyTask.decodedSubtasks().isEmpty())
        assertTrue(emptyTask.decodedAttachments().isEmpty())

        val blankTask = emptyTask.copy(subtasksJson = "", attachmentsJson = "[]")
        assertTrue(blankTask.decodedSubtasks().isEmpty())
        assertTrue(blankTask.decodedAttachments().isEmpty())

        val subtasks = listOf(SubtaskItem(id = "1", text = "Прочитать параграф", done = true))
        val attachments = listOf("/data/img1.jpg", "/data/img2.jpg")
        val populated = emptyTask.copy(
            subtasksJson = Json.encodeToString(subtasks),
            attachmentsJson = Json.encodeToString(attachments)
        )
        assertEquals(subtasks, populated.decodedSubtasks())
        assertEquals(attachments, populated.decodedAttachments())

        val broken = emptyTask.copy(subtasksJson = "{invalid", attachmentsJson = "{invalid")
        assertTrue(broken.decodedSubtasks().isEmpty())
        assertTrue(broken.decodedAttachments().isEmpty())
    }

    @Test
    fun prettyLatexToUnicodePreservesMathFormatting() {
        assertEquals("(a + b) / (2)", prettyLatexToUnicode("""\frac{a + b}{2}"""))
        assertEquals("√(x² + 1) ≤ π", prettyLatexToUnicode("""\sqrt{x^2 + 1} \leq \pi"""))
        assertEquals("α → β ± γ", prettyLatexToUnicode("""\alpha \to \beta \pm \gamma"""))
    }
}
