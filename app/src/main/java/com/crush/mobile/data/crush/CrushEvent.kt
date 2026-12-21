package com.crush.mobile.data.crush

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * A decoded frame from `GET /v1/workspaces/{id}/events`.
 *
 * Crush writes only `data:` lines — no `event:`, no `id:`, no heartbeat — so
 * every message is a default SSE event and callers must discriminate on [type].
 * The payload is two levels deep:
 *
 *   {"type":"<PayloadType>","payload":{"type":"created|updated|deleted","payload":{...}}}
 */
data class CrushEvent(
    val type: PayloadType,
    val change: ChangeType,
    val body: JsonObject
) {
    enum class PayloadType(val wire: String) {
        MESSAGE("message"),
        RUN_COMPLETE("run_complete"),
        PERMISSION_REQUEST("permission_request"),
        PERMISSION_NOTIFICATION("permission_notification"),
        QUESTION_REQUEST("question_batch_request"),
        QUESTION_NOTIFICATION("question_batch_notification"),
        SESSION("session"),
        AGENT_EVENT("agent_event"),
        CONFIG_CHANGED("config_changed"),
        FILE("file"),
        LSP_EVENT("lsp_event"),
        MCP_EVENT("mcp_event"),
        SKILLS_EVENT("skills_event"),
        UPDATE_AVAILABLE("update_available"),
        /** wrapEvent silently drops unknown types, so tolerate them. */
        UNKNOWN("");

        companion object {
            fun from(wire: String) = entries.firstOrNull { it.wire == wire } ?: UNKNOWN
        }
    }

    enum class ChangeType(val wire: String) {
        CREATED("created"), UPDATED("updated"), DELETED("deleted"), UNKNOWN("");
        companion object {
            fun from(wire: String) = entries.firstOrNull { it.wire == wire } ?: UNKNOWN
        }
    }
}

/** Authoritative end-of-turn signal, emitted once per top-level agent turn. */
data class RunComplete(
    @com.google.gson.annotations.SerializedName("session_id") val sessionId: String = "",
    @com.google.gson.annotations.SerializedName("run_id") val runId: String = "",
    @com.google.gson.annotations.SerializedName("message_id") val messageId: String = "",
    val text: String = "",
    val cancelled: Boolean = false
)

/**
 * V2-7: the part types this build renders explicitly. Everything else goes
 * through [StreamMessage.unknownText] instead of vanishing.
 */
private val KNOWN_PART_TYPES = setOf(
    "text",
    "reasoning",
    "finish",
    "tool_call",
    "tool_result",
    "sub_agent_report",
)

/** Fields worth showing for an unknown part before falling back to raw JSON. */
private val DISPLAY_FIELDS = listOf("text", "content", "message", "title", "thinking")

private const val UNKNOWN_PART_MAX_CHARS = 1_200
private const val UNKNOWN_TOTAL_MAX_CHARS = 3_000

/**
 * A message as delivered by `message` events.
 *
 * CRITICAL: Crush republishes the WHOLE message on every update rather than
 * appending a delta, so text parts must be REPLACED, never appended. Appending
 * produces quadratic duplicated text — the single most likely integration bug.
 */
data class StreamMessage(
    val id: String = "",
    val role: String = "",
    @com.google.gson.annotations.SerializedName("session_id") val sessionId: String = "",
    val parts: List<JsonObject> = emptyList()
) {
    /** Concatenated text across all non-hidden text parts. */
    val text: String
        get() = parts.filter { it.optString("type") == "text" }
            .joinToString("") { it.data()?.optString("text").orEmpty() }
            .takeIf { part -> parts.none { it.optString("type") == "text" && it.data()?.optBoolean("hidden") == true } }
            .orEmpty()

    val thinking: String
        get() = parts.filter { it.optString("type") == "reasoning" }
            .joinToString("\n") { it.data()?.optString("thinking").orEmpty() }

    /**
     * V2-7 / acceptance-kit row 6: parts this build does not render.
     *
     * The renderer must tolerate new part types (sub-agent and question shapes
     * reach the pipe on v0.100+) without crashing and without silently
     * dropping them. This produces a bounded, plain-text fallback: a known
     * display field when the part has one, otherwise the part's JSON, capped so
     * one new type cannot turn a bubble into a payload dump.
     *
     * Hidden parts stay hidden: `data.hidden == true` is the engine's own
     * suppression signal and is already honoured for text parts.
     */
    val unknownText: String
        get() = parts
            .filter { part ->
                val type = part.optString("type").orEmpty()
                type !in KNOWN_PART_TYPES && part.data()?.optBoolean("hidden") != true
            }
            .mapNotNull { part ->
                val type = part.optString("type").orEmpty().ifBlank { "unknown" }
                val data = part.data()
                val body = data?.let { d ->
                    DISPLAY_FIELDS.firstNotNullOfOrNull { key ->
                        d.optString(key)?.takeIf { it.isNotBlank() }
                    } ?: d.toString()
                }.orEmpty()
                if (body.isBlank()) {
                    null
                } else {
                    "Unsupported content ($type):\n" +
                        body.take(UNKNOWN_PART_MAX_CHARS)
                }
            }
            .joinToString("\n\n")
            .take(UNKNOWN_TOTAL_MAX_CHARS)

    val isFinished: Boolean
        get() = parts.any { it.optString("type") == "finish" }

    /**
     * A `finish` part with reason "error" means the turn produced no text because
     * the provider call failed (e.g. `Unauthorized / Invalid API key.`). A turn
     * can be `isFinished` and still have failed, so callers must check this too.
     *
     * Real provider errors arrive in at least two shapes: `message` plus a
     * STRING `details`, and — on the ChatCompletions error bodies Crush forwards
     * verbatim — `details` as a nested OBJECT (`{"message":"…","error":{…}}`).
     * Reading an object with asString throws, which crashed the stream-update
     * lambda and replaced the server's actual wording with a generic exception
     * string mid-turn. Both shapes are handled; object `details` is mined one
     * level deep, and a reason-error with no extractable text falls back to an
     * explicit marker so the bubble cannot render as a mistimed "no reply
     * received" when the turn actually FAILED.
     */
    val finishError: String?
        get() = parts.firstOrNull { it.optString("type") == "finish" }
            ?.data()
            ?.takeIf { it.optString("reason") == "error" }
            ?.let { d ->
                val message = d.optString("message")
                val details = detailsText(d)
                listOfNotNull(message, details)
                    .filter { it.isNotBlank() }
                    .joinToString(": ")
                    .takeIf { it.isNotBlank() } ?: "provider error with no message"
            }

    /**
     * The `details` field of a finish-error, as text when it is one:
     * a string is taken verbatim, an object is mined for a nested `message`
     * or `error` STRING (one level; second-level nesting is dropped rather
     * than guessed at), and anything else contributes nothing.
     */
    private fun detailsText(d: JsonObject): String? {
        return when {
            d.has("details") && d.get("details").isJsonObject ->
                d.optObject("details")?.let { obj ->
                    obj.optString("message") ?: obj.optString("error")
                }
            else -> d.optString("details")
        }
    }

    val toolCalls: List<JsonObject>
        get() = parts.filter { it.optString("type") == "tool_call" }

    /**
     * Engine `tool_result` parts, i.e. the result of a call that ACTUALLY ran.
     *
     * v0.100.0 persists each result as its own `role="tool"` message whose
     * only part is `{"type":"tool_result","data":{...}}`. The data carries
     * `tool_call_id`, `is_error`, and a `metadata` field that is a
     * JSON-ENCODED STRING (not an object) of engine execution facts:
     * `{"start_time":1794621312209,"end_time":…,"output":"…"}` (epoch ms,
     * confirmed from the on-device DB 2026-11-14).
     *
     * The start/end pair is the ONLY real execution duration on the wire.
     * The assistant tool-call frame's `finished` flag is part-final and can
     * precede execution by minutes (sleep-8 finding, 2026-11-14), so this
     * accessor is what lets the UI complete a row honestly and show a true
     * duration instead of frame latency.
     */
    val toolResults: List<ToolResult>
        get() = parts.filter { it.optString("type") == "tool_result" }
            .mapNotNull { part ->
                val d = part.data() ?: return@mapNotNull null
                val failed = d.optBoolean("is_error") ?: false
                val meta = parseResultMetadata(d.get("metadata"))
                val content = d.optString("content").orEmpty()
                val metaOutput = meta?.let { it.optString("output") }.orEmpty()
                val text = content.ifBlank { metaOutput }
                ToolResult(
                    toolCallId = d.optString("tool_call_id").orEmpty(),
                    failed = failed,
                    durationMs = parseResultDurationMs(meta),
                    // A failed result's text is its error; keep the two slots
                    // disjoint so the expandable row never renders it twice.
                    output = if (failed) "" else boundToolOutput(text),
                    error = if (failed) boundToolOutput(text).takeIf { it.isNotBlank() } else null,
                )
            }

    /**
     * Detached sub-agent reports attached to this message.
     *
     * v0.100.0 writes a completed/failed sub-agent run back as a NEW USER
     * message whose only part is `{"type":"sub_agent_report","data":{...}}`
     * (upstream `internal/proto/message.go`, `internal/agent/agent.go`). The
     * part carries `label`, `output`, and optional `failed`/`model`. A report
     * has no text part, which is exactly why the old replay dropped it.
     */
    val subAgentReports: List<SubAgentReport>
        get() = parts.filter { it.optString("type") == "sub_agent_report" }
            .mapNotNull { part ->
                val d = part.data() ?: return@mapNotNull null
                SubAgentReport(
                    label = d.optString("label").orEmpty(),
                    output = d.optString("output").orEmpty(),
                    failed = d.optBoolean("failed") ?: false,
                    model = d.optString("model").orEmpty()
                )
            }
}

/**
 * One detached sub-agent's result, as v0.100.0 publishes it.
 *
 * Field names and the user-role carrier are confirmed from the v0.100.0
 * source (not guessed): `proto/message.go` builds the part and
 * `agent/agent.go` appends it as a user message. `failed` and `model` are
 * omitempty on the wire, hence the safe defaults.
 */
data class SubAgentReport(
    val label: String = "",
    val output: String = "",
    val failed: Boolean = false,
    val model: String = ""
)

/**
 * One tool execution result, as a v0.100.0 `role="tool"` message carries it.
 *
 * [durationMs] is the engine's own `end_time - start_time` from the metadata
 * string, or 0 when the metadata is absent/malformed or the pair is inverted -
 * the UI then shows no duration rather than a guessed one.
 */
data class ToolResult(
    val toolCallId: String = "",
    val failed: Boolean = false,
    val durationMs: Long = 0L,
    /** Engine result text (bounded); empty on failure, where [error] holds it. */
    val output: String = "",
    /** Failure text from `is_error` results; null on success or blank result. */
    val error: String? = null
)

/** Shared display cap for tool output/error text; full text is never kept. */
internal const val MAX_TOOL_OUTPUT_CHARS = 4000

/** Truncate with an explicit marker rather than silently cutting text. */
internal fun boundToolOutput(s: String): String =
    if (s.length <= MAX_TOOL_OUTPUT_CHARS) s else s.take(MAX_TOOL_OUTPUT_CHARS) + "\n… (truncated)"

/**
 * Reads `tool_result.metadata` as an object. v0.100.0 encodes it as a JSON
 * STRING; a few fixtures/history shapes send an object directly. Anything
 * malformed yields null - never throws and never invents fields.
 */
private fun parseResultMetadata(raw: JsonElement?): JsonObject? {
    if (raw == null || raw.isJsonNull) return null
    if (raw.isJsonObject) return runCatching { raw.asJsonObject }.getOrNull()
    if (!raw.isJsonPrimitive) return null
    val text = runCatching { raw.asString }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
    val root = runCatching { JsonParser.parseString(text) }.getOrNull() ?: return null
    return if (root.isJsonObject) runCatching { root.asJsonObject }.getOrNull() else null
}

/**
 * Extracts `end_time - start_time` (epoch ms) from a tool result's metadata.
 * Anything unexpected yields 0: a wrong duration is worse than none.
 */
private fun parseResultDurationMs(obj: JsonObject?): Long {
    if (obj == null) return 0L
    val start = obj.optLongOrNull("start_time") ?: return 0L
    val end = obj.optLongOrNull("end_time") ?: return 0L
    return if (end >= start) end - start else 0L
}

/**
 * Reads the `data` sub-object, or null when absent/null/not an object.
 *
 * Must NOT use getAsJsonObject(): that throws ClassCastException when the value
 * is JsonNull (i.e. `"data": null`), which crashes the app on malformed engine
 * output. Caught by a unit test using {"type":"text","data":null}.
 */
private fun JsonObject.data(): JsonObject? {
    val d = get("data")
    return if (d != null && d.isJsonObject) d.asJsonObject else null
}

/**
 * Reads the named member as a Json object, or null when absent/not an object.
 * Pair of [data] for nested-size access, same safety rule.
 */
private fun JsonObject.optObject(key: String): JsonObject? {
    val d = get(key)
    return if (d != null && d.isJsonObject) d.asJsonObject else null
}

/**
 * Reads the member as its string value ONLY when it is a JSON primitive.
 *
 * Must NOT use getAsJsonPrimitive().asString blindly: asString throws
 * UnsupportedOperationException on objects/arrays, which turned a nested
 * provider error (`"details":{...}`) into a mid-turn crash instead of a
 * message. Non-primitive members and JsonNull both return null.
 */
internal fun JsonObject.optString(key: String): String? =
    if (has(key) && get(key).isJsonPrimitive) get(key).asString else null

internal fun JsonObject.optBoolean(key: String): Boolean? =
    if (has(key) && !get(key).isJsonNull) get(key).asBoolean else null

/**
 * Reads a numeric primitive as Long, or null when it is absent, null, or not
 * a parseable number. Same safety rule as [optString]: never let a malformed
 * engine field throw out of a parser.
 */
private fun JsonObject.optLongOrNull(key: String): Long? =
    if (has(key) && get(key).isJsonPrimitive) {
        runCatching { get(key).asLong }.getOrNull()
    } else {
        null
    }