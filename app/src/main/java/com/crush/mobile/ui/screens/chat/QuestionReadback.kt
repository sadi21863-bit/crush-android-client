package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.StreamMessage

/**
 * A3/X1 answer lost-ack read-back.
 *
 * X1 (`V2-16-ENGINE-CONTRACT.md` F4) observed that after a `yes_no` answer the
 * session history contains a `tool_result` whose `tool_call_id` matches the
 * question frame and whose content ends with `User answered: yes|no`. That is
 * textual read-back only; multi-choice and free-text history formats were not
 * observed, and there is no structured selected-id field. This helper therefore
 * confirms only the proven shape and returns [Outcome.Unsupported] for every
 * other batch — an unsupported shape must stay an explicit ambiguous
 * submission, never a guess.
 */
internal enum class QuestionReadbackOutcome {
    /** History proves the expected answer landed for this exact tool call. */
    Confirmed,

    /** Read-back was applicable but history does not prove this answer. */
    NotConfirmed,

    /** Shape is outside the X1-proven read-back contract (or no key). */
    Unsupported,
}

internal object QuestionReadback {

    private val ANSWERED_LINE = Regex("""(?im)^\s*user answered:\s*(yes|no)\s*$""")

    fun check(
        batch: AskBatch,
        answers: List<AskAnswerDraft>,
        toolCallId: String,
        history: List<StreamMessage>,
    ): QuestionReadbackOutcome {
        val ref = toolCallId.trim()
        if (ref.isEmpty()) return QuestionReadbackOutcome.Unsupported

        // X1-proven shape only: one yes_no prompt answered yes/no with the
        // exact prompt id. Anything else is explicitly ambiguous.
        if (batch.prompts.size != 1 || answers.size != 1) {
            return QuestionReadbackOutcome.Unsupported
        }
        val prompt = batch.prompts.single()
        val answer = answers.single()
        if (prompt.kind != AskKind.YES_NO || answer.promptId != prompt.id) {
            return QuestionReadbackOutcome.Unsupported
        }
        val expected = answer.yes ?: return QuestionReadbackOutcome.Unsupported
        val expectedWord = if (expected) "yes" else "no"

        val result = history.asSequence()
            .flatMap { it.toolResults.asSequence() }
            .firstOrNull { it.toolCallId == ref && !it.failed }
            ?: return QuestionReadbackOutcome.NotConfirmed
        val observed = ANSWERED_LINE.find(result.output)?.groupValues?.get(1)?.lowercase()
            ?: return QuestionReadbackOutcome.NotConfirmed
        return if (observed == expectedWord) {
            QuestionReadbackOutcome.Confirmed
        } else {
            QuestionReadbackOutcome.NotConfirmed
        }
    }
}
