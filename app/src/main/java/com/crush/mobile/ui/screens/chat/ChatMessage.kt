package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.model.ToolActivity

import androidx.compose.runtime.Immutable
import com.crush.mobile.data.crush.SubAgentReport
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * [Immutable] is an ASSERTION, not a derivation (analysis Â§4 P0-1): without it
 * Compose sees a data class carrying a List and treats every row as
 * possible-mutating, so a role/stability meta cannot mark bubble rows skippable
 * and each streaming frame recomposes every visible cell. Text and tool lists
 * are replaced wholesale here - never mutated in place - so the claim is
 * sound.
 */
@Immutable
data class ChatMessage(
    val id: String,
    val role: String,
    val text: String,
    val thinking: String = "",
    val isStreaming: Boolean = false,
    val error: String? = null,
    /**
     * Tool invocations made by the agent, in the order it made them.
     *
     * Populated from the engine's `tool_call` parts. The engine already emitted
     * these and the client already parsed them into `StreamMessage.toolCalls`;
     * they were then dropped on the floor, so the agent read files and ran
     * commands with nothing on screen to show for it.
     *
     * The engine republishes WHOLE messages, so this is replaced wholesale on
     * every frame rather than appended to - appending would duplicate rows
     * every time a tool's state advanced. The per-turn accumulation in
     * [RunHandle.mergeTools] is what keeps rows from an earlier LLM step from
     * disappearing when the next step starts a fresh assistant message.
     */
    val tools: List<ToolActivity> = emptyList(),
    /**
     * Detached sub-agent results (engine v0.100.0+).
     *
     * Reports arrive as user-role messages with a `sub_agent_report` part and
     * no text. They are rendered as their own card and retained on replay;
     * before this field existed the row was silently dropped both live and
     * after a reopen.
     */
    val reports: List<SubAgentReport> = emptyList(),
    /**
     * V2-7: bounded plain text for message parts this build does not render.
     * Defaulted so every existing construction and test fixture compiles.
     */
    val unknownText: String = ""
)

/**
 * One question batch raised by `question_batch_request` (analysis Â§4 P0-3).
 *
 * The wire shape per the engine is `{"id","session_id","tool_call_id",
 * "questions":[...]}` (the ids that CrushApi.answerQuestions wants back are a
 * top-level batch id and per-question request ids). Only the batch id is
 * extracted; the RAW payload is kept verbatim so a real answer-choosing UI -
 * which needs the option lists of every question - is built later without
 * having ever thrown that information away mid-stream.
 */
@Immutable
data class PendingQuestion(
    /** Engine batch id (top-level `id`); empty when the engine sent none. */
    val id: String,
    /** The whole batch object as the engine published it. */
    val raw: JsonElement,
    /** A12: sanitized prompts/choices; null when the payload is unparseable. */
    val batch: AskBatch? = null,
    /** A3/X1 provenance: frame's session id; blank when the engine omitted it. */
    val sessionId: String = "",
    /** A3/X1 provenance: read-back key (`tool_call_id`) observed on the frame. */
    val toolCallId: String = "",
)

/** Where a human-readable ask MOST LIKELY lives, ordered by confidence. */
private val QUESTION_TEXT_KEYS =
    listOf("question", "title", "text", "message", "prompt", "label", "description")

/** Candidate names for the question batch id, per the engine's known wire shape. */
internal val QUESTION_ID_KEYS = listOf("id", "request_id", "batch_id")

/** First present, non-blank STRING member among [keys], else null. */
internal fun JsonObject.firstText(keys: List<String>): String? =
    keys.firstNotNullOfOrNull { k ->
        val e = get(k) ?: return@firstNotNullOfOrNull null
        val v = (e as? com.google.gson.JsonPrimitive)?.takeIf { it.isString }?.asString
        v?.takeIf { it.isNotBlank() }
    }

/**
 * The question text the dialog gets as its title.
 *
 * Tries the top-level object first, then the first element of `questions[]`.
 * The option field names are engine-versioned, so this reads defensively: any
 * miss degrades to an empty string and the dialog falls back to a generic
 * title rather than crashing on a shape it did not anticipate.
 */
internal fun PendingQuestion.displayTitle(): String {
    val obj = raw as? JsonObject ?: return ""
    val top = obj.firstText(QUESTION_TEXT_KEYS)
    if (!top.isNullOrBlank()) return top.take(240)
    val questions = obj.get("questions") as? JsonArray ?: return ""
    val first = questions.firstOrNull() as? JsonObject ?: return ""
    val text = first.firstText(QUESTION_TEXT_KEYS)?.take(240) ?: ""
    return if (questions.size() > 1) "$text (+${questions.size() - 1} more)" else text
}
