package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.model.ToolActivityParser
import com.crush.mobile.domain.model.ToolActivity
import com.crush.mobile.domain.model.ToolState

import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.data.crush.ToolResult

/**
 * Converts one persisted engine message into its history-replay row, or null.
 *
 * The standalone-day audit (2026-10-25) exposed the cost of dropping rows too
 * eagerly: provider-failure turns persist as an assistant message whose only
 * part is a `finish` with reason "error" (real example: `dial tcp: lookup
 * openrouter.ai ... connection refused` after a DNS outage). The live bubble
 * showed the failure, but the replay dropped the row, so every failed turn
 * rendered as NOTHING after a reopen - the user's "the app sometimes doesn't
 * work". Failed turns must stay visible: rows carrying a finish-error are kept
 * with the error text even when they have no other content.
 *
 * Assistant messages with NO parts at all stay dropped. Wire truth: those are
 * mid-stream snapshots that an abrupt stop/loss persisted (`"parts":[]`, from
 * the same audit); they carry no error and no content to attribute. The live
 * path already surfaces "no reply received" for such turns, and fabricating a
 * row from an empty message would invent history. Tool activity is replayed
 * too: a reopened chat that showed the answer but hid the fact the agent read
 * six files would misrepresent what happened.
 */
internal fun replayRow(m: StreamMessage, keepReasoning: Boolean = true): ChatMessage? {
    val text = m.text
    val tools = m.toolCalls.mapNotNull(ToolActivityParser::from)
    val reports = m.subAgentReports
    val error = m.finishError
    return when {
        // A v0.100.0 sub-agent report is a USER message with no text part at
        // all. Dropping it because `text.isBlank()` is what made completed
        // detached agents invisible after a reopen (the live frame was
        // ignored for the same reason until both halves were fixed).
        m.role == "user" && (text.isNotBlank() || reports.isNotEmpty()) ->
            ChatMessage(
                id = "h-u-${m.id}",
                role = "user",
                text = text,
                reports = reports
            )
        m.role == "assistant" &&
            (text.isNotBlank() || tools.isNotEmpty() || reports.isNotEmpty() || error != null) ->
            ChatMessage(
                id = "h-a-${m.id}",
                role = "assistant",
                text = text,
                thinking = if (keepReasoning) m.thinking else "",
                tools = tools,
                error = error,
                reports = reports,
                unknownText = m.unknownText
            )
        else -> null
    }
}

/**
 * Gate Part 3: history replay joins each `role="tool"` result message to the
 * assistant tool-call row it belongs to (by `tool_call_id`, never by position).
 * Replayed rows therefore keep the engine's own duration, failure flag and
 * real output/error text instead of showing a bare "completed" call.
 */
internal fun applyToolResultRows(
    replayed: List<ChatMessage>,
    history: List<StreamMessage>,
): List<ChatMessage> {
    val results = LinkedHashMap<String, ToolResult>()
    history.forEach { m ->
        if (m.role == "tool") {
            m.toolResults.forEach { r ->
                if (r.toolCallId.isNotBlank()) results[r.toolCallId] = r
            }
        }
    }
    if (results.isEmpty()) return replayed
    return replayed.map { row ->
        if (row.tools.isEmpty()) return@map row
        row.copy(
            tools = row.tools.map { tool ->
                val r = results[tool.id] ?: return@map tool
                tool.copy(
                    state = if (r.failed) ToolState.FAILED else ToolState.COMPLETED,
                    durationMs = if (r.durationMs > 0L) r.durationMs else tool.durationMs,
                    output = if (r.failed) tool.output else r.output.ifBlank { tool.output },
                    error = if (r.failed) r.error ?: tool.error else tool.error,
                )
            }
        )
    }
}

/**
 * Merges a freshly fetched transcript with any live turn rows a concurrent
 * send has already appended (analysis R1).
 *
 * This is a race SEAM, not a cosmetic dedupe: [openSession] fetches history
 * over the network, and between that fetch landing and its state write the
 * user can finish sending a turn - send() claims `isStreaming` synchronously,
 * so the window is real. The merge keeps replayed order first (it defines the
 * transcript), and appends any live rows the replay does not contain: the
 * user row, the streaming bubble, and - when the auto-deny (S4/P5) already
 * fired mid-turn - the turn's transfer-note system row, which the engine
 * replay can never contain because it is render-only view state.
 * Pure so the shape stays pinned by a test.
 */
internal fun mergeReplay(
    replayed: List<ChatMessage>,
    live: List<ChatMessage>
): List<ChatMessage> {
    val replayedIds = replayed.map { it.id }.toSet()
    return replayed + live.filter { it.id !in replayedIds }
}

/**
 * Decides which of the on-screen rows may ride along when a session's
 * transcript is (re)opened.
 *
 * Pure and pinned because 2026-11-02 the call site fed the PREVIOUS session's
 * whole transcript into [mergeReplay] on every switch, which is the reported
 * "the other session's chats get transferred to the chat I am currently in".
 * The only legitimate carry-over is a live turn's rows in the R1
 * reopen-during-run case: the target session was already on screen AND a run
 * is still in flight in it. Everything else keeps a clean transcript; a
 * completed turn reappears through the engine's own history replay.
 */
internal fun liveRowsForOpenSession(
    currentlyViewedSession: String?,
    targetSession: String,
    runInFlight: Boolean,
    onScreen: List<ChatMessage>
): List<ChatMessage> =
    if (currentlyViewedSession == targetSession && runInFlight) onScreen else emptyList()

/**
 * Whether a post-turn history fetch should replace the on-screen transcript.
 *
 * Detached sub-agent reports are persisted AFTER the dispatching turn's run
 * closed (measured on device 2026-11-14), so the live screen stays on
 * "waiting for its report" until the session is reopened. The bounded refresh
 * reads the session a few times; this decides whether what came back is worth
 * writing:
 *
 *  - a transcript with NO report must never be replaced - a normal turn that
 *    happens to poll (it should not, but the guard is cheap) keeps its own
 *    live rows;
 *  - an identical replay is a no-op. Equality covers the continuing wake
 *    reply too: the engine persists the parent's post-report answer (DONE) as
 *    a new assistant row, so a later poll differing only by that row (or by
 *    its streamed text) refreshes and the final poll goes quiet.
 */
internal fun lateReportRefreshDue(
    current: List<ChatMessage>,
    replayed: List<ChatMessage>
): Boolean = replayed.any { it.reports.isNotEmpty() } && replayed != current

/**
 * Engine tool ids that create or feed a detached sub-agent run (v0.100.0).
 * `agent_status` / `agent_stop` observe or end one but never produce the
 * report this refresh exists for.
 */
internal val DELEGATION_TOOLS = setOf("agent_dispatch", "agent_send")

/**
 * The S-4 "smart transfer" denial note (decisions-open Â§10 P5).
 *
 * When a Chat (conversation-only, S-4 auto-deny) turn visibly attempts a
 * capability the chat pool denies, ONE small honest hint is attached to the
 * turn: a `role = "system"` row the transcript renders as a centered
 * bodySmall line - NOT the formerly-fabricated assistant paragraph (which
 * read as model speech and even picked up the copy/save affordances), NOT an
 * error card, and never a scroll trigger beyond the transcript's own
 * near-bottom-only autoscroll.
 *
 * PERSISTENCE - RENDER-ONLY, ephemeral per-session view state. The note is
 * appended to the view model's message list only; the engine transcript never
 * holds it (the engine already records the denied permission itself), so
 * [replayRow] - which rebuilds a reopened session from engine records - can
 * never emit one, and a note recorded today disappears when the session's
 * history is re-fetched (its only survival path is [liveRowsForOpenSession]
 * carrying it within an in-flight run, where [mergeReplay]'s id dedupe keeps
 * it there exactly once).
 *
 * DEDUPE PER TURN: the note id is derived from the RUNNING TURN's id, so a
 * second deny inside the same turn (the model retrying another tool after
 * the first was denied) collapses onto the row already on screen - one hint
 * per turn, not one per attempt. Idempotent re-render comes free from the
 * same id, on screen and through [mergeReplay].
 *
 * ENGINE-SIDE REJECTED TOOLS - NOT WIRED, and why: a tool call the ENGINE
 * itself rejects (rather than merely failing) has no clean typed signal on
 * this app's stream. CrushEvent tool_call parts carry only the `finished`
 * boolean plus non-typed `state`/`error` strings (ToolActivity.kt, wire
 * evidence pinned there); they map to ToolState.FAILED, which
 * indistinguishably covers every runtime failure (a bash exit code, a
 * missing file), so keying the hint on it would mislabel healthy failed
 * calls as "take this to Code". Parsing the model's own English for
 * "not available" was ruled out for this batch (dishonest guesswork) - a v2
 * idea only if a typed unavailable/denied signal ever appears on the wire.
 *
 * Wording variants considered (Â§10 asks for polish plus honesty; 1 picked):
 *  1. "write" - enclosed in straight quotes in the line - is off in Chat; a
 *     project (Code mode) session can run this. (names the attempted
 *     capability; the fallback is the generic form when the request name is
 *     blank)
 *  2. "Crush tools stay off in Chat - this capability lives in a project
 *     (Code mode) session." (generic; ignores WHICH tool was attempted)
 *  3. "Chat can't run tools - a project (Code mode) session can do this."
 *     (bluntest; "can't" understates that the pool is off by design)
 */
internal fun turnDenialNote(turnId: String, toolName: String): ChatMessage =
    ChatMessage(
        id = "s4-deny-$turnId",
        role = "system",
        text = denialNoteText(toolName)
    )

/** The note's one-line text; sees the tool name only when it is known. */
internal fun denialNoteText(toolName: String): String =
    if (toolName.isBlank()) {
        "Crush tools are off in Chat - a project (Code mode) session can run this."
    } else {
        "\"$toolName\" is off in Chat - a project (Code mode) session can run this."
    }

/**
 * Appends [note] unless a note for the same turn is already in [messages],
 * or the turn raised no denial at all ([note] null): a list is returned
 * unchanged in both cases, so the caller never re-prints and a quiet turn
 * stays quiet.
 */
internal fun appendDenialNote(messages: List<ChatMessage>, note: ChatMessage?): List<ChatMessage> =
    if (note == null || messages.any { it.id == note.id }) messages else messages + note
