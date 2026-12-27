package app.schoolflow

import app.schoolflow.digital.DigitalAnswer
import app.schoolflow.digital.DigitalAssignment
import app.schoolflow.digital.DigitalAssignmentAiAssistant
import app.schoolflow.digital.DigitalContentBlock
import app.schoolflow.digital.DigitalQuestion
import app.schoolflow.digital.DigitalQuestionType
import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzParser
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Release2312AlphaTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun versionMatches2312Alpha() {
        val expected = if (BuildConfig.IS_DEVELOPER_EDITION) "2.9.0-beta-dev" else "2.9.0-beta"
        assertEquals(expected, BuildConfig.VERSION_NAME)
        assertEquals(93, BuildConfig.VERSION_CODE)
    }

    /**
     * Exact anonymized regression fixture reproducing the 2.3.11 screenshot bug:
     * Element 0 = instruction ("Put the verb in brackets..."), Element 1 = gap sentence ("I  (say) hello...").
     * Previously, slot.textId was ignored and {p1} was injected at offset 2 inside "Put" -> "Pu[ 1 ]t"!
     */
    @Test
    fun regressionPutWordCorruptionAndVerbPreservation() = runBlocking {
        val raw = """
        {
          "challenge_attempt_id": 72008,
          "challenge_test_groups": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 8008,
                  "task_order": 7,
                  "question_elements": [
                    {
                      "id": "instr-8",
                      "type": "content/text",
                      "text": "Put the verb in brackets into the right form (do not use contractions)."
                    },
                    {
                      "id": "sentence-8",
                      "type": "content/text",
                      "text": "I  (say) hello if I had noticed you."
                    }
                  ],
                  "answer": {
                    "answer.type": "answer/gap/text/input",
                    "text_position": [
                      {"position_id": "p1", "text_id": "sentence-8", "position": 2}
                    ]
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val q = MeshCdzParser.parseAttemptTasks(json.parseToJsonElement(raw).jsonObject).single()
        assertEquals(DigitalQuestionType.FILL_BLANKS, q.type)
        assertEquals("Put the verb in brackets into the right form (do not use contractions).", q.prompt)
        assertFalse("Instruction must never be corrupted with gap marker", q.prompt.contains("{p1}"))
        assertFalse("Blank template must not replace separate instruction", q.blankTemplateReplacesPrompt)
        assertEquals("I {p1} (say) hello if I had noticed you.", q.blankTemplate)
        assertFalse("Template must not contain Pu{p1}t", q.blankTemplate.contains("Pu{p1}t"))
        assertTrue("Consumed gap sentence must not be duplicated in blocks", q.blocks.none { it is DigitalContentBlock.TextBlock })

        // Round-trip serialization preserves instruction, verb, template, and flag intact
        val encoded = json.encodeToString(DigitalQuestion.serializer(), q)
        val decoded = json.decodeFromString(DigitalQuestion.serializer(), encoded)
        assertEquals(q.prompt, decoded.prompt)
        assertEquals(q.blankTemplate, decoded.blankTemplate)
        assertEquals(q.blankTemplateReplacesPrompt, decoded.blankTemplateReplacesPrompt)
        assertEquals(q.blankSlots, decoded.blankSlots)

        // Ensure AI request context receives FULL instruction + FULL gap template with (say) verb
        var sentPrompt = ""
        val assistant = DigitalAssignmentAiAssistant(
            aiPreferences = null,
            streamRunner = { req ->
                sentPrompt = req.messages.first().content
                if (req.taskKind == "cdz_recheck") Result.success("""{"agrees":true,"summary":"ok","issue":""}""")
                else Result.success("""{"answerText":"would have said","blanks":{"p1":"would have said"},"explanation":"Third Conditional","ambiguous":false}""")
            },
            serverVerifier = null,
            retryDelayMs = {}
        )
        val assignment = DigitalAssignment(
            id = "a-8", homeworkId = "hw-8", materialExternalId = "m8",
            subjectId = "en", subjectName = "Английский язык", title = "Conditionals",
            sourceKind = DigitalSourceKind.MESH_LIVE, questions = listOf(decoded)
        )
        val result = assistant.analyzeAssignment(assignment) {}.getOrThrow()
        assertTrue("AI prompt must contain instruction", sentPrompt.contains("Put the verb in brackets"))
        assertTrue("AI prompt must contain full sentence with (say)", sentPrompt.contains("I {p1} (say) hello if I had noticed you."))
        assertEquals(DigitalAnswer.FillBlanks(mapOf("p1" to "would have said")), result.analyses.single().proposedAnswer)
    }

    @Test
    fun gapsAtStartMiddleEndAndMultipleBlocksKeepExactOffsets() {
        val raw = """
        {
          "challenge_attempt_id": 72009,
          "challenge_test_groups": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 9001,
                  "task_order": 0,
                  "question_elements": [
                    {"id": "instr", "type": "content/text", "text": "Fill in the gaps."},
                    {"id": "t1", "type": "content/text", "text": " went to school and saw ."},
                    {"id": "t2", "type": "content/text", "text": "She  home."}
                  ],
                  "answer": {
                    "answer.type": "answer/gap/text/input",
                    "text_position": [
                      {"position_id": "g1", "text_id": "t1", "position": 0, "hint": "pronoun"},
                      {"position_id": "g2", "text_id": "t1", "position": 24},
                      {"position_id": "g3", "text_id": "t2", "position": 4, "word": "walk"}
                    ]
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val q = MeshCdzParser.parseAttemptTasks(json.parseToJsonElement(raw).jsonObject).single()
        assertEquals("Fill in the gaps.", q.prompt)
        assertFalse(q.blankTemplateReplacesPrompt)
        assertEquals("{g1} went to school and saw {g2}.\n\nShe {g3} home.", q.blankTemplate)
        assertEquals("pronoun", q.blankSlots.first { it.id == "g1" }.hint)
        assertEquals("walk", q.blankSlots.first { it.id == "g3" }.hint)
    }

    @Test
    fun htmlEntitiesTagsLeadingSpacesAndUtf16SurrogatesNeverShiftOffsets() {
        val rawHtml = "  &nbsp;<b>I</b>&rsquo;d &nbsp; (say) hello"
        val (decoded, map) = MeshCdzParser.decodeHtmlEntitiesWithOffsetMap(rawHtml)
        assertTrue(decoded.contains("I'd"))
        assertTrue(decoded.contains("(say)"))
        // Offset mapping stays monotonic and within decoded bounds
        for (i in 0 until rawHtml.length) {
            assertTrue(map[i] <= map[i + 1])
            assertTrue(map[i] in 0..decoded.length)
        }
        assertEquals(decoded.length, map[rawHtml.length])

        // Gap after "&nbsp;&nbsp;" must land strictly between I'd and (say), never splitting text
        val gapRaw = "  I&rsquo;d  (say) hello"
        // Index right after "  I&rsquo;d " = 12
        val tpl = MeshCdzParser.buildBlankTemplateForRawText(
            gapRaw,
            listOf(app.schoolflow.digital.DigitalBlankSlot(id = "p1", textId = "x", position = 12))
        )
        assertEquals("I'd {p1} (say) hello", tpl)

        // UTF-16 surrogate pair boundary safety: emoji occupies 2 code units (indices 0,1)
        val emojiRaw = "\uD83D\uDE00 hi"
        val emojiTpl = MeshCdzParser.buildBlankTemplateForRawText(
            emojiRaw,
            listOf(app.schoolflow.digital.DigitalBlankSlot(id = "p1", textId = "e", position = 1))
        )
        assertTrue("Surrogate pair must remain intact", emojiTpl.startsWith("\uD83D\uDE00{p1}"))
    }

    @Test
    fun unmatchedTextIdAcrossMultipleBlocksNeverCorruptsInstructionPrompt() {
        val raw = """
        {
          "challenge_attempt_id": 72010,
          "challenge_test_groups": [
            {
              "test_group_num": 1,
              "challenge_tasks": [
                {
                  "id": 9002,
                  "task_order": 0,
                  "question_elements": [
                    {"id": "instr", "type": "content/text", "text": "Put the verb in brackets."},
                    {"id": "other", "type": "content/text", "text": "I (go) home."}
                  ],
                  "answer": {
                    "answer.type": "answer/gap/text/input",
                    "text_position": [
                      {"position_id": "g1", "text_id": "missing-id", "position": 2}
                    ]
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
        val q = MeshCdzParser.parseAttemptTasks(json.parseToJsonElement(raw).jsonObject).single()
        assertEquals("Put the verb in brackets.", q.prompt)
        assertEquals("", q.blankTemplate)
        assertEquals(1, q.blocks.size)
        assertEquals("I (go) home.", (q.blocks.single() as DigitalContentBlock.TextBlock).text)
    }
}
