package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.StreamMessage
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A3/X1 lost-ack read-back is deliberately narrow: only the proven yes_no
 * textual shape can confirm an answer. Every unsupported shape stays an
 * explicit ambiguous submission handled by [ChatViewModel.submitQuestion].
 */
class QuestionReadbackTest {

    private val gson = Gson()

    private fun history(toolCallId: String, content: String, failed: Boolean = false): List<StreamMessage> {
        val json = """
            {"role":"tool","parts":[{"type":"tool_result","data":{
              "tool_call_id":"$toolCallId",
              "name":"question",
              "is_error":$failed,
              "content":${gson.toJson(content)}
            }}]}
        """.trimIndent()
        return listOf(gson.fromJson(json, StreamMessage::class.java))
    }

    private fun batch(kind: AskKind, promptId: String = "q1", count: Int = 1) = AskBatch(
        batchId = "batch-1",
        prompts = (1..count).map { i ->
            AskPrompt(
                id = if (i == 1) promptId else "q$i",
                kind = kind,
                text = "Proceed?",
                choices = if (kind == AskKind.SINGLE_CHOICE || kind == AskKind.MULTI_CHOICE) {
                    listOf(AskChoice("c1", "A"), AskChoice("c2", "B"))
                } else {
                    emptyList()
                },
            )
        },
    )

    @Test
    fun `yes_no textual history confirms the matching answer`() {
        val b = batch(AskKind.YES_NO)
        val yes = listOf(AskAnswerDraft("q1", yes = true))
        val no = listOf(AskAnswerDraft("q1", yes = false))

        assertEquals(
            QuestionReadbackOutcome.Confirmed,
            QuestionReadback.check(
                b, yes, "call_1",
                history("call_1", "Q1: Proceed?\nUser answered: yes"),
            ),
        )
        assertEquals(
            QuestionReadbackOutcome.Confirmed,
            QuestionReadback.check(
                b, no, "call_1",
                history("call_1", "Q1: Proceed?\nUser answered: no"),
            ),
        )
    }

    @Test
    fun `mismatched value or wrong tool call is not confirmed`() {
        val b = batch(AskKind.YES_NO)
        val yes = listOf(AskAnswerDraft("q1", yes = true))
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(b, yes, "call_1", history("call_1", "User answered: no")),
        )
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(b, yes, "call_1", history("call_other", "User answered: yes")),
        )
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(b, yes, "call_1", history("call_1", "User answered: yes please")),
        )
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(b, yes, "call_1", emptyList()),
        )
    }

    @Test
    fun `failed or cancelled tool result never confirms`() {
        val b = batch(AskKind.YES_NO)
        val yes = listOf(AskAnswerDraft("q1", yes = true))
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(
                b, yes, "call_1",
                history("call_1", "User answered: yes", failed = true),
            ),
        )
        assertEquals(
            QuestionReadbackOutcome.NotConfirmed,
            QuestionReadback.check(
                b, yes, "call_1",
                history("call_1", "User cancelled this question"),
            ),
        )
    }

    @Test
    fun `unsupported shapes stay unsupported even if history matches text`() {
        val single = listOf(AskAnswerDraft("q1", selectedIds = listOf("c1")))
        assertEquals(
            QuestionReadbackOutcome.Unsupported,
            QuestionReadback.check(
                batch(AskKind.SINGLE_CHOICE), single, "call_1",
                history("call_1", "User answered: yes"),
            ),
        )
        val freeText = listOf(AskAnswerDraft("q1", fillInText = "yes"))
        assertEquals(
            QuestionReadbackOutcome.Unsupported,
            QuestionReadback.check(
                batch(AskKind.FREE_TEXT), freeText, "call_1",
                history("call_1", "User answered: yes"),
            ),
        )
        val multi = batch(AskKind.YES_NO, count = 2)
        val multiAnswers = listOf(
            AskAnswerDraft("q1", yes = true),
            AskAnswerDraft("q2", yes = true),
        )
        assertEquals(
            QuestionReadbackOutcome.Unsupported,
            QuestionReadback.check(
                multi, multiAnswers, "call_1",
                history("call_1", "User answered: yes"),
            ),
        )
        assertEquals(
            QuestionReadbackOutcome.Unsupported,
            QuestionReadback.check(
                batch(AskKind.YES_NO), listOf(AskAnswerDraft("wrong-id", yes = true)), "call_1",
                history("call_1", "User answered: yes"),
            ),
        )
        assertEquals(
            QuestionReadbackOutcome.Unsupported,
            QuestionReadback.check(
                batch(AskKind.YES_NO), listOf(AskAnswerDraft("q1", yes = true)), " ",
                history("call_1", "User answered: yes"),
            ),
        )
    }
}
