package com.crush.mobile.ui.screens.chat

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.crush.mobile.debug.FaultHooks
import com.crush.mobile.execution.ConfirmedApply
import com.crush.mobile.execution.PromptIdentity
import com.crush.mobile.execution.PromptOwner
import com.crush.mobile.execution.PromptVerdict
import com.crush.mobile.execution.RunWaitPolicy
import com.crush.mobile.execution.WaitDecision
import com.crush.mobile.execution.EventConnectionPort
import com.crush.mobile.execution.CancellationOutcome
import com.crush.mobile.execution.ExecutionLifecycle
import com.crush.mobile.execution.ExecutionPersistenceGuard
import com.crush.mobile.execution.ExecutionSendPolicy
import com.crush.mobile.execution.ExecutionTarget
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunLeaseGrant
import com.crush.mobile.execution.RunLeaseRegistry
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.data.api.LiveZenModel
import com.crush.mobile.data.api.ZenModelsApi
import com.crush.mobile.data.crush.AgentMessageRequest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import com.crush.mobile.data.crush.CreateSessionRequest
import com.crush.mobile.data.crush.DeleteOutcome
import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.CrushConnection
import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.data.crush.CrushEventRouter
import com.crush.mobile.data.crush.CrushEventStream
import com.crush.mobile.data.crush.CrushSession
import com.crush.mobile.data.crush.EngineProtocol
import com.crush.mobile.data.crush.PermissionGrant
import com.crush.mobile.data.crush.PermissionRequest
import com.crush.mobile.data.crush.RunComplete
import com.crush.mobile.data.crush.SelectedModel
import com.crush.mobile.data.crush.SubAgentReport
import com.crush.mobile.data.crush.Session
import com.crush.mobile.domain.file.FileChangeCollector
import com.crush.mobile.domain.provider.Provider
import com.crush.mobile.domain.provider.Providers
import com.crush.mobile.domain.file.FileChangeSet
import com.crush.mobile.domain.file.WorkspaceSnapshotter
import com.crush.mobile.data.crush.SetModelRequest
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.data.crush.ToolResult
import com.crush.mobile.data.crush.WorkspaceLease
import com.crush.mobile.data.crush.PermissionPolicyException
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.data.local.SecureKeyStore
import com.crush.mobile.di.AppContainer
import com.crush.mobile.domain.model.ReasoningDisplay
import com.crush.mobile.domain.model.TuningPolicy
import com.crush.mobile.engine.EnginePaths
import com.crush.mobile.engine.EngineSockets
import com.crush.mobile.engine.EngineState
import com.crush.mobile.project.ProjectRef
import com.crush.mobile.util.AppLog
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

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
private val DELEGATION_TOOLS = setOf("agent_dispatch", "agent_send")

/**
 * The S-4 "smart transfer" denial note (decisions-open §10 P5).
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
 * Wording variants considered (§10 asks for polish plus honesty; 1 picked):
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

/**
 * [Immutable] is an ASSERTION, not a derivation (analysis §4 P0-1): without it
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
 * One question batch raised by `question_batch_request` (analysis §4 P0-3).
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
private val QUESTION_ID_KEYS = listOf("id", "request_id", "batch_id")

/** First present, non-blank STRING member among [keys], else null. */
private fun JsonObject.firstText(keys: List<String>): String? =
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

data class ChatUiState(
    val phase: String = "starting engine",
    val engineReady: Boolean = false,
    /**
     * V2-16: the named reason a contextual engine start was refused. Null once
     * a later start is attempted, so the list can never replay a stale refusal
     * after the engine has since come up and gone down again.
     */
    val engineStartError: String? = null,
    /**
     * A SETTLED bootstrap failure the send-preflight can recover from.
     *
     * 2026-11-03 wedge (user-measured): the beam-free catalog-drift incident
     * left the phase reading "agent not ready: ..." while the engine itself
     * stayed Running - and with prewarm on, the composer was HARD-DISABLED
     * whenever !engineReady, so the designed recovery path (send → preflight
     * re-config → ensureAgentReady with a healthy model) was unreachable and
     * the screen wedged until a provider switch. Recoverable=true is set
     * exactly at that settle point; it enables TYPING and the send button so
     * the preflight can re-drive the handshake. Transient states (starting,
     * the auto-retry loop) stay false: pressing send mid-retry would be a
     * silent no-op, which is the exact anti-pattern the sendEnabled guard
     * exists to prevent.
     */
    val recoverable: Boolean = false,
    val isStreaming: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val models: List<LiveZenModel> = emptyList(),
    val modelsError: String? = null,
    /**
     * V2-4 F-B: true while a picker-triggered catalogue fetch is in flight.
     * The sheet needs to tell "still fetching" from "provider returned no
     * models"; both used to render as an empty list.
     */
    val modelsLoading: Boolean = false,
    /**
     * Non-null when a stop was requested but the server did not confirm the run
     * ended. Null means either nothing was stopped, or the stop was confirmed.
     *
     * Distinguishing these matters: the agent can keep generating and running
     * tools after the UI stops listening, and saying "stopped" when it did not
     * is a false claim about work still happening.
     */
    val stopNotice: String? = null,
    /** D4: named "awaiting under policy" status while a busy engine is silent. */
    val waitingNote: String? = null,
    /** A3/D3: visible state for a prompt that could not be matched to this run. */
    val ambiguousPrompt: String? = null,
    /**
     * Non-null when a delete could not be confirmed. The session may still
     * exist, and the chat is deliberately left bound rather than optimistically
     * removed - telling a user a conversation is gone when it is not is worse
     * than showing them the failure.
     */
    val deleteError: String? = null,
    /**
 * No default model id.
 *
 * It used to be "space-bunny-free", hardcoded in two places and written to both
 * the large and small slots before agent/init. Crush validates the id against
 * the provider's per-credential catalogue and rejects the entire handshake when
 * it is not there:
 *
 *   HTTP 500 /agent/init {"message":"large model not found in provider"}
 *
 * which is what a friend saw on a fresh install whose key could not see that
 * model. A hardcoded id is a guess, and this engine treats a guess as fatal.
 * The model now comes from a live catalogue fetch - see ModelChoice.
 */
val selectedModel: String = "",
    val input: String = "",
    /** A tool call awaiting the user's decision. See PermissionMode.ASK. */
    val pendingPermission: PermissionRequest? = null,
    /**
     * A question batch the agent is blocked on (analysis §4 P0-3).
     *
     * `question_batch_request` is the permission-ask's sibling for multiple
     * questions. A12 parses the batch into sanitized prompts/choices and
     * answers it through `answerQuestions`; an unparseable payload keeps the
     * cancel-only path. Whole-object replace, never mutated in place.
     */
    val pendingQuestion: PendingQuestion? = null,
    /** A12: a failed answer POST, shown in the still-open question dialog. */
    val questionError: String? = null,
    /** Phase E remediation: the in-flight Submit/Cancel for the current batch. */
    val questionOperation: QuestionOperation? = null,
    /** Sessions in the current workspace, newest first. See SessionList. */
    val sessions: List<Session> = emptyList(),
    val sessionsLoading: Boolean = false,
    /**
     * True when the last sheet refresh could not ask the engine for its
     * session list (no live port, or the workspace pool is not built yet).
     *
     * Finding 11: this exists so an UNQUERIED list is never rendered as the
     * explanatory "No chats yet" state. The sheet says the list is
     * unavailable instead, and the flag clears on the next live query.
     * It is ignored when [sessions] is non-empty - a cached list stays
     * visible rather than being hidden by a stopped engine.
     */
    val sessionsUnavailable: Boolean = false,
    /** The session this chat is bound to. Survives re-attach via the session map. */
    val activeSessionId: String? = null,
    /**
     * Files this session changed.
     *
     * Null means "not collected", which is NOT the same as "nothing changed". The
     * UI must not render an empty list as proof the agent edited nothing: a missing
     * pre-turn snapshot, or a file we could not read, leaves this null or reports
     * the path in [FileChangeSet.unreadable].
     */
    val fileChanges: FileChangeSet? = null,
    /**
     * Crush provider id for this chat.
     *
     * Resolved through [Provider] rather than a literal at each call site. The
     * id is the engine's vocabulary - `opencode` does not exist and 500s - so it
     * is never assembled from a provider's public name.
     */
    val providerId: String = Providers.DEFAULT.id,

    /**
     * V2-7: mirrors the persisted reasoning display mode for the turn loop.
     *
     * `OFF` drops reasoning as it arrives; `COLLAPSED` keeps it in
     * [ChatMessage]. Defaulted so every existing construction compiles; the
     * observer updates it from settings.
     */
    val reasoningDisplay: ReasoningDisplay = ReasoningDisplay.COLLAPSED,
) {
    val fileChangesLabel: String? get() {
        val s = fileChanges ?: return null
        if (s.isEmpty) return null
        return buildString {
            append("${s.fileCount} file(s) +${s.totalAdded} -${s.totalRemoved}")
            if (s.unreadable.isNotEmpty()) append(", ${s.unreadable.size} unreadable")
            if (s.snapshotUnavailable) append(" (no before-image)")
        }
    }
}

/** A3/X1 mixed outcome: the answer may or may not have reached the agent. */
internal const val ANSWER_AMBIGUOUS_NOTICE =
    "Could not confirm whether the answer was applied. It may or may not " +
        "have reached the agent; check the conversation before trying again."

/**
 * Phase 4 chat: real sessions, real streaming, a live model picker.
 *
 * The backend contract this relies on was all proven by the Phase 3 end-to-end
 * test, so this layer is deliberately thin - it owns UI state and nothing else.
 */
class ChatViewModel(
    // LINT StaticFieldLeak waived 2026-10-31: the ONLY construction site
    // (the factory, ~line 2410) passes context.applicationContext, so this
    // field holds the app context and outlives no Activity - the generic
    // Context parameter type is what trips the detector.
    @Suppress("StaticFieldLeak") private val context: Context,
    private val container: AppContainer,
    /**
     * D7: the engine instance this controller is bound to. Production
     * controllers are created per instance by [AppContainer.chatControllerFor]
     * and live for the process, not for a navigation entry. Null keeps the
     * legacy construction shape used by older tests/callers.
     */
    initialInstanceKey: String? = null
) : ViewModel() {

    private val boundInstanceKey: String? = initialInstanceKey

    /**
     * The project this controller belongs to, captured once. A per-instance
     * controller continues its run while another project is on screen; reading
     * the container's mutable ACTIVE project in workspaceRoot()/send() would
     * retarget that run to the newly visible project.
     */
    private val boundProject: ProjectRef? =
        initialInstanceKey?.let { container.projectRefForInstance(it) }

    private val gson = Gson()
    private val secureKeys = SecureKeyStore(context)

    /**
     * Engine client bound to the UDS socket path **at call time** (P1 pivot).
     *
     * Every engine call goes through here so each client sees the socket file
     * as it exists right now: building once at construction time would pin a
     * plain-TCP client whenever the engine had not yet created the file.
     * The URL host/port are shape-only - CrushApi routes them through
     * junixsocket's factory onto the socket file.
     */
    /**
     * Host-test seam for the api factory (MockWebServer via
     * `CrushApi(baseUrlOverride = ...)`). Production leaves this null and uses
     * the per-instance UDS path only.
     */
    @Volatile
    internal var apiFactoryForTest: ((Int) -> CrushApi)? = null

    /**
     * Test seams for the D4/A4 clock and busy probe. Production leaves both
     * null; the loop then uses the system clock and the real `agentInfo` probe.
     */
    @Volatile
    internal var nowMsForTest: (() -> Long)? = null

    @Volatile
    internal var busyProbeForTest: (suspend (RunIdentity) -> Boolean?)? = null

    /**
     * Host crash-point harness seam (deterministic, test-only). Production
     * leaves it null; a test arms one boundary and throws to simulate process
     * death without killing the test JVM. The durable writes at each boundary
     * are the real send-kernel writes, not a test double.
     */
    @Volatile
    internal var sendCrashPointHookForTest: ((String) -> Unit)? = null

    private fun clockNow(): Long = nowMsForTest?.invoke() ?: System.currentTimeMillis()

    private suspend fun probeEngineBusy(identity: RunIdentity): Boolean? {
        // A test override that returns null means "unprobeable" — do not let
        // the elvis operator fall through to the real engine probe.
        busyProbeForTest?.let { return it(identity) }
        return runCatchingNonCancellation {
            crushApi(identity.port).agentInfo(identity.workspaceId).isBusy
        }.getOrNull()
    }

    /**
     * Host-test seam: binds a prepared session without bootstrapping an engine.
     * Used only by deterministic send/crash and question-readback harnesses.
     */
    internal fun prepareBoundSessionForTest(
        manager: WorkspaceManager,
        port: Int,
        workspaceId: String,
        sessionId: String,
        apiFactory: (Int) -> CrushApi,
    ) {
        apiFactoryForTest = apiFactory
        this.workspaces = manager
        this.port = port
        this.wsId = workspaceId
        this.sessionId = sessionId
        this.existingSessionWorkspace = workspaceId
        _state.update {
            it.copy(
                phase = "ready",
                engineReady = true,
                selectedModel = "",
                input = "test prompt",
            )
        }
    }

    /** Host-test seam: seed the live bubble `awaitStream` finalises. */
    internal fun seedStreamingBubbleForTest(id: String = "test-bubble"): String {
        _state.update {
            it.copy(
                isStreaming = true,
                messages = it.messages + ChatMessage(
                    id = id,
                    role = "assistant",
                    text = "",
                    isStreaming = true,
                ),
            )
        }
        return id
    }

    /** Host-test seam: seed a prompt for the parked-prompt ceiling test. */
    internal fun seedPendingQuestionForTest(question: PendingQuestion) {
        _state.update { it.copy(pendingQuestion = question) }
    }

    /** Host-test seam: drive the real awaitStream loop in a test scope. */
    internal suspend fun awaitStreamForTest(
        events: kotlinx.coroutines.flow.Flow<CrushEvent>,
        runId: String,
        handle: RunHandle,
        identity: RunIdentity,
    ) = awaitStream(events, runId, handle, identity)

    private fun crushApi(port: Int, key: String = instanceKey): CrushApi =
        apiFactoryForTest?.invoke(port)
            ?: CrushApi(port, socketPath = EngineSockets.socketPath(context, key))

    /**
     * The engine INSTANCE this session binds to (ADR-0001 accepted shape,
     * slice 2 2026-11-03): "" = the legacy workspace on the process-single
     * engine, "p<uuid8>" = a project on ITS OWN engine child (own socket +
     * own state dir - the measured isolation unit). Written ONLY through
     * [bindProject], which is what the Projects surface drives via the
     * composition; [container.activeProjectRef] stays the single source of
     * truth for WHICH project (the ViewModel mirrors it to survive process
     * death naturally: repoDir is re-read from the container, not stored as
     * ViewModel state).
     */
    private var instanceKey: String = initialInstanceKey ?: ""

    /** The workspace cwd handed to the engine for THIS instance. */
    private fun workspacePathFor(): String {
        val dir = boundProject?.repoDir
            ?: if (boundInstanceKey == null) container.activeProjectRef?.repoDir else null
        return dir?.absolutePath ?: File(context.filesDir, "workspace").absolutePath
    }

    /** The engine state dir for THIS instance (isolated per project). */
    private fun engineStateDirFor(): String =
        container.runtimeFor(instanceKey).engine.paths.dataDir.absolutePath

    /** The supervisor of the engine instance THIS session is bound to. */
    private val engineSupervisorFor: com.crush.mobile.engine.EngineSupervisor
        get() = container.runtimeFor(instanceKey).supervisor

    /**
     * Idempotent start of the ACTIVE instance's supervisor (legacy singleton
     * or per-project engine child). The composition's start path calls this,
     * and the composer's first keystroke defers here under prewarm=off - both
     * must target the bound instance, never hard-code the legacy singleton.
     */
    fun startEngine() {
        _state.update { it.copy(engineStartError = null) }
        // Gate-7 §1 liveness budget (2026-11-05): at most TWO non-legacy
        // instances with live children - two non-legacy projects; chat runs on
        // the legacy key, which is outside this budget. The refusal is
        // fail-closed with a named reason; surface it EXACTLY in the shape
        // bindEngine gives an EngineState.Failed ("engine failed: ...",
        // engineReady=false) - the state flow itself lives inside each
        // key's supervisor and is deliberately not writable from here.
        container.requestEngineStart(instanceKey)?.let { refusal ->
            AppLog.w(TAG, "engine start refused for instance '$instanceKey': $refusal")
            _state.update {
                it.copy(
                    phase = "engine failed: $refusal",
                    engineReady = false,
                    engineStartError = refusal,
                )
            }
            return
        }
        engineSupervisorFor.start()
    }

    /**
     * What the ENGINE still knows for [engineVisibleProviderId] (the
     * agent/init-validatable id set, measured from the engine's /providers
     * payload at bootstrap). The picker filters through this so a
     * retired-upstream id can never be offered again after any successful
     * bootstrap. Empty set = engine returned no models (or boot failed before
     * the fetch) - callers keep the raw list in that state.
     */
    @Volatile private var engineVisibleIdsCache: Set<String> = emptySet()
    @Volatile private var engineVisibleProviderId: String = ""

    /**
     * Image-capable ids for [engineVisionProviderId], from the same
     * `/providers` payload. Fail-closed: an empty cache means "no model here
     * is known to accept images", never "assume it can".
     */
    @Volatile private var engineVisionIdsCache: Set<String> = emptySet()
    @Volatile private var engineVisionProviderId: String = ""

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /**
     * Phase E remediation: the sole Submit/Cancel lifecycle gate. Claims are
     * synchronous (see [claimQuestionOperation]), so a double tap cannot enqueue
     * two POSTs. Callbacks are identity-checked again at the state boundary.
     */
    private val questionOps = QuestionOperationController(
        current = {
            _state.value.pendingQuestion?.let { q ->
                QuestionRef(q.id, q.batch?.batchId)
            }
        },
        onOperation = { ref, operation ->
            _state.update { st ->
                if (questionMatches(ref, st)) st.copy(questionOperation = operation) else st
            }
        },
        onError = { ref, message ->
            _state.update { st ->
                if (questionMatches(ref, st)) st.copy(questionError = message) else st
            }
        },
        onClear = { ref ->
            _state.update { st ->
                if (questionMatches(ref, st)) {
                    st.copy(
                        pendingQuestion = null,
                        questionError = null,
                        questionOperation = null,
                    )
                } else {
                    st
                }
            }
        },
    )

    private fun questionMatches(ref: QuestionRef, st: ChatUiState): Boolean =
        st.pendingQuestion?.let { q ->
            q.id == ref.questionId && q.batch?.batchId == ref.batchId
        } == true

    private fun claimQuestionOperation(
        ref: QuestionRef,
        operation: QuestionOperation,
    ): QuestionOperationLease? =
        questionOps.claim(ref, operation)

    /**
     * S4: the sheet's surface label - what pool the CURRENT binding hosts
     * ("Chats - conversation only" / "Project - <label>" / "Workspace
     * (legacy)"). Derived from the container's binding, never stored
     * separately: the binding is the single authority (S3).
     */
    val surfaceLabel: StateFlow<String> = container.activeBinding.map { binding ->
        when (binding) {
            is AppContainer.EngineBinding.ChatPool -> "Chats - conversation only"
            is AppContainer.EngineBinding.Project -> "Project - ${binding.ref.label}"
            is AppContainer.EngineBinding.Legacy -> "Workspace (legacy)"
        }
    }.stateIn(
        viewModelScope,
        kotlinx.coroutines.flow.SharingStarted.Eagerly,
        "Workspace (legacy)"
    )

    /**
     * Phase 2a (V2 plan §5.2.1): one coherent host snapshot for the future
     * `ChatContent` seam.
     *
     * The binding/key pair rides [AppContainer.bindingSnapshot], and the
     * engine state rides [AppContainer.engineStateForKey], so a collector can
     * never combine a new binding with the previous engine's state. The seed
     * is [ChatHostState.initial] (`snapshotReady = false`), which projects as
     * `Starting`, never `Ready`.
     */
    val hostState: StateFlow<ChatHostState> = combine(
        _state,
        container.bindingSnapshot,
        container.engineStateForKey,
        container.settingsRepository.settings,
        // Key availability is an invalidation source, not a projected fact:
        // an unlock can change what this snapshot is allowed to say, so the
        // first coherent emission must pair it with the rest. ChatHostInputs
        // deliberately grows only `snapshotReady` (Appendix C.1).
        container.keyAvailable,
    ) { chat, snapshot, engine, settings, _ ->
        val binding = snapshot.binding
        ChatHostState(
            chat = chat,
            inputs = ChatHostInputs(
                binding = binding.toBindingKind(),
                projectLabel = (binding as? AppContainer.EngineBinding.Project)?.ref?.label,
                instanceKey = snapshot.instanceKey,
                engineStateKey = engine.instanceKey,
                engineState = engine.state,
                snapshotReady = true,
                prewarm = container.settingsRepository.resolvedTuning(settings).prewarmEngine,
                enterSendMode = if (settings.enterSendMode == "send") {
                    EnterSendMode.Send
                } else {
                    EnterSendMode.Newline
                },
                reasoningDisplay = settings.reasoningDisplay,
                providerDisplayName = Providers.byId(chat.providerId)?.displayName ?: chat.providerId,
            ),
        )
    }
        // A2 remediation: recovered outcomes must reach the presentation
        // state, not stop at the controller map. A second combine keeps each
        // combine call within the typed five-flow limit.
        .combine(container.executionController.executions) { host, executions ->
            host.copy(
                inputs = host.inputs.copy(
                    recoveredOutcomes = executions.values
                        .filter { it.recovered }
                        .toRecoveredOutcomes(),
                ),
            )
        }
        // A dismissal must reach the list without waiting for a restart. The
        // controller map still holds the records; this is presentation only.
        .combine(container.recoveredAckStore.acknowledged) { host, acknowledged ->
            val visible = host.inputs.recoveredOutcomes.withoutAcknowledged(acknowledged)
            if (visible.size == host.inputs.recoveredOutcomes.size) host
            else host.copy(inputs = host.inputs.copy(recoveredOutcomes = visible))
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            ChatHostState.initial(),
        )

    private fun AppContainer.EngineBinding.toBindingKind(): BindingKind = when (this) {
        is AppContainer.EngineBinding.Legacy -> BindingKind.Legacy
        is AppContainer.EngineBinding.ChatPool -> BindingKind.ChatPool
        is AppContainer.EngineBinding.Project -> BindingKind.Project
    }

    /**
     * Phase 2a action seam. Exhaustive by construction: every [ChatAction]
     * either mutates through an existing public ViewModel method or returns an
     * explicit host continuation. There is no `else` and no silent no-op.
     */
    fun dispatch(action: ChatAction): ChatHostEffect {
        ChatDispatch.permissionDecision(action)?.let { decision ->
            val requestId = when (action) {
                is ChatAction.AllowOnce -> action.requestId
                is ChatAction.AllowForSession -> action.requestId
                is ChatAction.DenyPermission -> action.requestId
                else -> ""
            }
            if (_state.value.pendingPermission?.id == requestId) {
                resolvePermission(decision.allow, decision.forSession)
            } else {
                AppLog.w(TAG, "permission decision dropped: request '$requestId' is no longer pending")
            }
            return ChatHostEffect.None
        }

        ChatDispatch.hostEffect(action)?.let { return it }

        when (action) {
            is ChatAction.DraftChanged -> setInput(action.text)
            ChatAction.Send -> send()
            ChatAction.Stop -> stopStreaming()

            ChatAction.NewChat -> startChatSession()
            ChatAction.StartEngine -> startEngine()
            ChatAction.OpenSessions -> loadSessions()
            ChatAction.OpenModels -> loadModels()

            is ChatAction.SelectModel -> setModel(action.id)
            ChatAction.ReloadModels -> loadModels()

            is ChatAction.SelectSession -> openSession(action.id)
            is ChatAction.DeleteSession -> deleteSession(action.id)

            ChatAction.ReleaseQuestion -> resolveQuestion()
            is ChatAction.SubmitQuestion -> submitQuestion(action.answers)

            is ChatAction.Retry -> {
                setInput(action.text)
                send()
            }

            // Host-owned and permission actions returned above. Kept explicit
            // so the compiler still enforces exhaustiveness if the sealed set
            // grows later.
            ChatAction.OpenReview,
            ChatAction.OpenDiagnostics,
            is ChatAction.AllowOnce,
            is ChatAction.AllowForSession,
            is ChatAction.DenyPermission -> Unit
        }
        return ChatHostEffect.None
    }

    /**
     * The turn currently claimed by send(), or null when none is in flight.
     *
     * This is Stop's ONLY input (audit P1-05). Stop used to read the mutable
     * streamJob/wsId/sessionId/port at tap time; through the whole preflight -
     * re-attach plus newSession, two network round-trips - those still
     * described the PREVIOUS turn, so Stop cancelled a job that had already
     * finished and the new prompt was posted anyway. The handle is created in
     * send() before any work starts and carries immutable turn identity.
     *
     * P2 (2026-12-13): the handle is NOT the authority on whether the engine
     * may be reused. That lives in [com.crush.mobile.di.AppContainer.runLeases],
     * so a recreated ViewModel still knows a cancellation is pending and a
     * destroyed ViewModel cannot drop the cancel POST.
     */
    @Volatile
    private var activeRun: RunHandle? = null

    /**
     * The run this screen asked to stop whose outcome is still pending.
     *
     * P2: the CONTAINER owns the cancellation, so this is only the UI's memory
     * of which bubble to finalise. If the ViewModel is destroyed, the
     * container's lease survives; a new ViewModel adopts it via
     * [adoptLeaseState]. Null once the outcome has been applied.
     */
    @Volatile
    private var pendingCancellation: RunHandle? = null

    private var wsId: String? = null
    private var sessionId: String? = null

    /**
     * Monotonic id of the chat VIEW. Every session switch bumps it; history
     * fetches and turn preflights snapshot it and DROP their effects when it
     * has moved on.
     *
     * 2026-11-02 measured defect (user report, device traces): rapid switches
     * between existing chats let the compartment with the slower network call
     * win - either a stale history fetch writing the OLD session's replayed
     * transcript over the CURRENT chat, or a turn's rows being inserted into
     * whatever transcript the user later switched to - which read as exactly
     * "the other session's chats get transferred to the chat I am currently
     * in". One epoch guards the three writers: [openSession], [newThread] and
     * the send preflight/stream-insert seam.
     */
    @Volatile
    private var sessionViewEpoch = 0

    /**
     * Drops [handle] as the active run if it still is one; safe either way.
     *
     * P2 (2026-12-13): this used to report the engine idle here, which is the
     * exact defect - it ran BEFORE the server cancel was requested, so the
     * container believed the engine was free while the run was still alive.
     * The container lease is now the authority: [release] only frees a RUNNING
     * lease (a turn that ended on its own). A CANCELLING lease is deliberately
     * left held until its outcome is known, and the registry - not this method
     * - clears the in-flight marker.
     */
    private fun abandonRun(handle: RunHandle) {
        if (activeRun === handle) {
            activeRun = null
        }
        // P2 (2026-12-15): the turn's unwind runs INLINE inside
        // handle.stop()'s job cancellation (Main.immediate), i.e. BEFORE
        // stopStreaming can request the server cancel. The registry keeps a
        // stopped run's lease for the container, which is what makes the cancel
        // request possible at all.
        handle.lease?.let { container.runLeases.releaseOnUnwind(it, handle.isStopped) }
    }

    /**
     * A provider switch that was chosen in Settings while a run was in flight.
     *
     * Applied at run exit instead of under a streaming turn (audit P1-07):
     * applying it mid-run dropped the workspace id and cached key underneath
     * the stream and stopped the SSE connection feeding it, so the in-flight
     * reply died silently. The persisted setting already says "new", so a
     * relaunch lands on the new provider regardless of this field.
     */
    @Volatile
    private var pendingProviderId: String? = null

    /**
     * Applies a deferred provider switch when nothing is running.
     *
     * Returns true when it applied, so callers that would otherwise bootstrap
     * themselves can ask for it INSTEAD of bootstrapping and forking two
     * workspaces in a row.
     */
    private fun applyPendingProviderIfIdle(): Boolean {
        val pending = pendingProviderId ?: return false
        // P2: a provider switch tears the reader down, which bumps the
        // per-instance generation. Applying it while a cancellation is
        // unresolved would make the cancel's own identity stale, so it waits
        // for the outcome exactly like a turn in flight.
        if (activeRun != null) return false
        if (container.runLeases.hasUnresolvedCancellation(instanceKey)) return false
        pendingProviderId = null
        setProvider(pending)
        return true
    }

    /**
     * The workspace as it looked before the prompt in flight.
     *
     * Reused across turns rather than rebuilt: reading every file on every prompt
     * would be a real cost, and WorkspaceSnapshotter skips files whose size and
     * mtime are unchanged. Null when no turn is in flight.
     */
    private var workspaceSnapshot: WorkspaceSnapshotter.Snapshot? = null

    private val collector: FileChangeCollector by lazy { FileChangeCollector() }

    /**
     * Long-lived workspace event connection, plus the router that feeds it.
     *
     * Crush reaps a workspace with no attached client after ~30s, so the app
     * used to open a stream per turn and the workspace died between every pair
     * of turns. Holding one connection open keeps the workspace attached and
     * removes the reap, which in turn removes the re-attach-and-retry paths
     * that existed only to cope with it.
     *
     * The per-turn [CrushEventStream] is kept as a fallback: if this connection
     * is not healthy the app must still be able to run a turn rather than hang
     * waiting on a socket that will never arrive.
     */
    @Volatile
    private var eventRouter = CrushEventRouter()
    @Volatile
    private var eventConnection: EventConnectionPort? = null

    /** Engine port the current connection is bound to; a change means a restart. */
    @Volatile
    private var connectionIdentity: String? = null

    /**
     * Process-unique observer epoch of THIS VM (Gate-7 §3, 2026-11-05).
     * Handed out ONCE from the container's connection registry. Unlike the
     * per-view epochs above ([sessionViewEpoch], [modelSelection]) it must be
     * unique ACROSS ViewModels, because the registry compares it against
     * other VMs' registrations for the same instance key: same epoch means
     * "the same reader", a different epoch means "a newer VM owns the key".
     */
    private val connectionOwnerEpoch: Long = container.connectionRegistry.nextOwnerEpoch()

    /**
     * L3 (2026-11-24): the instance key THIS VM's event connection was
     * REGISTERED under - the latest successful attach (a VM owns one event
     * connection at a time; a rebind replaces it, and the container revokes
     * the previous key on the switch). Captured beside the attach and never
     * re-derived from the mutable [instanceKey], so the stale check and
     * [onCleared] ask about the key the registry actually holds for this VM,
     * not the binding the screen shows now.
     */
    @Volatile
    private var registeredConnectionKey: String? = null

    /**
     * Set once when the registry says this VM's connection was superseded for
     * its key (Gate-7 §3 reclaim). A stale VM logs ONE line and gives up
     * observing permanently - its back-stack entry is gone and it must never
     * disturb (or resurrect a ladder against) the live reader.
     */
    @Volatile
    private var reclaimedBySupersession: Boolean = false
    private var workspaces: WorkspaceManager? = null

    /**
     * The instance key whose bootstrap must mint a fresh chat instead of
     * resuming the last session. Set by [startChatSession] and by
     * [newThread]'s bootstrap fallback; consumed by [doBootstrap] only when
     * that boot lands on the same instance, so a switch that overtakes the
     * intent cannot mint a chat in the wrong workspace.
     */
    private var pendingNewChatKey: String? = null

    private var port: Int? = null

    /**
     * The engine GENERATION this ViewModel's [port]/[wsId]/[sessionId]
     * belonged to (P4 recovery, 2026-12-12).
     *
     * Every Crush run reports the sentinel port 1, so a supervisor restart is
     * invisible to the port check in [bindEngine]. This field, compared against
     * [WorkspaceManager.currentEngineGeneration], is what tells a restart
     * apart from the same run and forces a re-bootstrap on the new process.
     */
    private var bindGeneration: Long =
        WorkspaceManager.currentEngineGeneration(instanceKey)

    /**
     * True when bootstrap stopped because the key exists but is locked. Kept
     * because bootstrap() only runs when engine state CHANGES, so without an
     * explicit retry unlocking the app was not enough to recover - the user had
     * to kill the engine. That is the actual cause of B2, not the missing prompt.
     */
    private var keyBlocked: Boolean = false

    /**
     * Which workspace [sessionId] belongs to.
     *
     * Sessions die with their workspace, so a cached session id is only usable
     * while it is paired with the workspace that created it. Without this the
     * send path would reuse a session against a re-attached (different) workspace
     * and 404 on the session instead of the workspace.
     *
     * OBSOLETE, and kept only so the assignments still compile.
     *
     * That comment stated the wrong model. Sessions do NOT die with their
     * workspace: they are persistent engine state keyed by the workspace's cwd,
     * and the workspace is an attachment handle that the ~30s reap takes away and
     * hands back. The send path used to require `existingSessionWorkspace == ws`
     * before reusing a session, so every re-attach failed that check and started
     * a new chat - the "only 2-3 messages per session" bug. The path now reuses
     * whatever session id it holds and detects a genuinely missing session from
     * the server's own "session not found" response. Delete this field and its
     * assignments once nothing references it.
     */
    private var existingSessionWorkspace: String? = null

    /**
     * Generation token for model picks (analysis R3). Incremented on every
     * tap; only the coroutine whose token still equals the field after each
     * await may settle, so a slow verify from an earlier tap can never
     * overwrite a later decision.
     */
    private var modelSelection = 0

    /**
     * A rejected pick restores [model] (the pre-tap selection) and shows
     * [error] - but ONLY while the same tap still owns the selection; a newer
     * tap meanwhile has already written its own optimistic value, and an old
     * rejection must not undo it.
     */
    private fun revertModelSelection(model: String, error: String) {
        _state.update { it.copy(selectedModel = model, modelsError = error) }
    }

    /** Guards against two concurrent bootstraps racing to create two workspaces. */
    private var bootstrapping: Boolean = false

    /** Latest persisted provider, fed by observeProviderChanges. */
    @Volatile
    private var observedProvider: String = ""

    /**
     * Called after a successful unlock. Retries bootstrap only when the key was
     * the thing blocking it, so this is cheap to call on every unlock.
     */
    fun onKeyAvailable() {
        if (!keyBlocked || wsId != null) return
        bootstrap()
    }

    /**
     * Watches the persisted provider and re-bootstraps when it changes.
     *
     * Necessary because Settings is a different screen with a different
     * ViewModel: it persists the choice and this screen never hears about it.
     * Without this, switching provider in Settings appears to do nothing until
     * the app is killed - and until then the chat keeps the OLD provider's model
     * in the slots while the NEW provider key is injected, which fails with a
     * message about the wrong provider.
     *
     * Guarded on the previous value rather than on any emission, because the
     * settings flow re-emits on every other preference change too and rebuilding
     * the workspace for a theme tweak would be absurd.
     */
    @Volatile
    private var providerObserverBound: Boolean = false
    @Volatile
    private var reasoningObserverBound: Boolean = false

    fun observeProviderChanges() {
        if (providerObserverBound) return
        providerObserverBound = true
        viewModelScope.launch {
            container.settingsRepository.settings
                .map { it.providerId }
                .distinctUntilChanged()
                .collect { persisted ->
                    observedProvider = persisted
                    // Not ready: applying here would tear down a bootstrap
                    // already in flight (the guard below predates the switch
                    // policy and exists for this emission noise alone).
                    if (wsId == null && !engineReadyNow()) return@collect
                    // setProvider is the single reducer (audit P1-07): it
                    // decides no-op, revert-clears-pending, apply-now and
                    // defer-while-a-turn-runs in one place.
                    setProvider(Providers.resolve(persisted).id)
                }
        }
    }

    /** True only when a workspace is live, so an early emission is ignored. */
    private fun engineReadyNow(): Boolean = _state.value.engineReady && wsId != null

    /**
     * V2-7: mirrors the persisted reasoning display mode into [ChatUiState] for
     * the live turn loop. The turn loop cannot read DataStore per frame, and
     * `OFF` has to discard reasoning at arrival rather than only at render.
     */
    fun observeReasoningDisplay() {
        if (reasoningObserverBound) return
        reasoningObserverBound = true
        viewModelScope.launch {
            container.settingsRepository.settings
                .map { it.reasoningDisplay }
                .distinctUntilChanged()
                .collect { display ->
                    _state.update { it.copy(reasoningDisplay = display) }
                }
        }
    }

    fun bindEngine(engineState: EngineState) {
        // S5 wedge instrumentation (2026-11-05): the two overnight hangs showed
        // a HEALTHY child with a UI pinned on "engine stopped", and system
        // logcat was proven lossy for our process lines - so every bind goes
        // to the persistent app.log too, making the supervisor<->UI state
        // pair reconstructible after a sleep.
        com.crush.mobile.util.AppLog.d(
            TAG, "bindEngine state=$engineState instance=$instanceKey"
        )
        val p = (engineState as? EngineState.Running)?.port
        if (p == null) {
            // Flow.update, not read-modify-write (analysis §4 P2 on races):
            // every `_state.value = _state.value.copy(...)` re-reads the state
            // in between and two writers can interleave, silently dropping one
            // side's fields. _state.update is a single atomic CAS loop.
            _state.update {
                it.copy(
                    phase = when (engineState) {
                        is EngineState.Failed -> "engine failed: ${engineState.reason}"
                        is EngineState.Starting -> "starting engine (attempt ${engineState.attempt})"
                        else -> "engine stopped"
                    },
                    engineReady = false
                )
            }
            return
        }
        // A port change means the engine was replaced: workspace id is dead and
        // must be rebuilt. This is the single most important piece of state.
        // P4 recovery (2026-12-12): the port check ALONE is blind here. Every
        // Crush run reports the sentinel port 1, so a supervisor restart
        // produces a Running state identical to the dead one and this branch
        // never fired - the app kept addressing a workspace the new process had
        // not created (measured 2/2 after engine kills: HTTP 409 "client not
        // attached" and a UI wedged on "Starting the agent..." until a cold
        // restart). The engine GENERATION, bumped on every successful start,
        // distinguishes the runs; EngineRebind keeps the decision pure/testable.
        val generation = WorkspaceManager.currentEngineGeneration(instanceKey)
        if (EngineRebind.needsReset(port, p, bindGeneration, generation)) {
            bindGeneration = generation
            port = p
            wsId = null
            sessionId = null
            workspaces = null
        }
        if (wsId == null) bootstrap()
    }

    /**
     * Projects-surface entry (ADR-0001 slice 2, 2026-11-03): binds this
     * session to a project's OWN engine instance, or to the legacy workspace
     * for null. The container's [com.crush.mobile.di.AppContainer.activeProjectRef]
     * is the single source of truth for WHICH project (the Projects surface
     * writes it) - this method reads it and re-targets everything
     * engine-derived.
     *
     * A no-op when the key did not change, so composition-time callbacks can
     * fire it freely.
     */
    fun bindProject() {
        // S3: the container's ENGINE BINDING decides the instance. The
        // method name predates modes; it re-targets everything engine-derived
        // for whatever surface the user is on (legacy / chat pool / project).
        val derivation = when (val binding = container.activeBinding.value) {
            is AppContainer.EngineBinding.Project ->
                container.instanceKeyFor(binding.ref.id) to "switching to ${binding.ref.label}..."
            is AppContainer.EngineBinding.ChatPool ->
                EnginePaths.CHAT_INSTANCE_KEY to "switching to the chat pool..."
            is AppContainer.EngineBinding.Legacy ->
                "" to "switching to the workspace..."
        }
        val (key, phaseText) = derivation
        // A per-instance controller must never re-target itself on a stale
        // composition: its run identity and workspace root are fixed to its
        // own instance key. The screen swaps the controller when the binding
        // changes, so mismatch here means a stale effect and is ignored.
        if (boundInstanceKey != null && key != boundInstanceKey) {
            AppLog.w(
                TAG,
                "bindProject ignored: controller is fixed to '$boundInstanceKey' " +
                    "but active binding is '$key'"
            )
            return
        }
        if (key == instanceKey) {
            // P2: same binding, but this screen may be a recreation that never
            // saw the stop. Adopting is idempotent.
            adoptLeaseState(key)
            return
        }
        instanceKey = key
        // A New chat intent belongs to the instance that asked for it; an
        // overtaking binding change retires it.
        pendingNewChatKey = null
        // An instance switch invalidates every engine-derived handle: the
        // new engine owns its own workspace/session id space (the same reset
        // bindEngine does on an engine replacement - here the switch IS the
        // replacement).
        port = null
        wsId = null
        sessionId = null
        workspaces = null
        // This switch resets everything engine-derived anyway; record the
        // generation running NOW so the next bindEngine does not treat it as a
        // restart and re-bootstrap a second time.
        bindGeneration = WorkspaceManager.currentEngineGeneration(key)
        // The container owns the switch, and since P2 (2026-12-13) the run
        // lease is the authority that can refuse or defer it while a
        // cancellation is unresolved. This method only re-targets local
        // mirrors; it must not report the outgoing engine idle.
        _state.update {
            it.copy(
                phase = phaseText,
                engineReady = false,
                // 2026-12-12 (owner): switching between Crush Chat and Crush
                // Code must never keep showing the OTHER engine's sessions or
                // transcript. The list is re-loaded for this binding; until
                // then it must read as loading, not as history that belongs
                // to the mode the user just left (this is what made the two
                // modes look identical after a project was open).
                sessions = emptyList(),
                sessionsLoading = true,
                sessionsUnavailable = false,
                activeSessionId = null,
                messages = emptyList(),
                fileChanges = null,
                pendingPermission = null,
                pendingQuestion = null,
                isStreaming = false,
                waitingNote = null,
                ambiguousPrompt = null,
            )
        }
        // Re-drive the target instance immediately: if it is already Running
        // (a previously-opened project, or the kept-warm legacy engine), no
        // later state TRANSITION will announce it.
        bindEngine(container.runtimeFor(key).supervisor.state.value)
        // P2: after any switch, adopt a cancellation left on the NEW instance
        // by an earlier screen. Read from the container, never guessed.
        adoptLeaseState(key)
    }

/**
     * True while the lock gate demands authentication.
     *
     * The overlay used to be purely visual: NavGraph composes regardless of gate
     * state, so this ViewModel booted the engine and decrypted the key BEHIND the
     * lock screen. Cancelling the prompt therefore appeared to do nothing, because
     * the privileged work had already started.
     */
    @Volatile
    private var locked: Boolean = false

    /**
     * Called by the composition whenever the lock gate changes.
     *
     * On lock: no NEW work starts. This cannot retract work already in flight - an
     * agent mid-turn is inside the engine and cancelling it is a separate problem
     * - but it prevents the far worse case of the key being decrypted and the
     * engine configured while the user has not authenticated.
     *
     * On unlock: resumes. The workspace was deliberately never built while locked,
     * so it cannot already exist and nothing needs tearing down.
     */
    fun onLockStateChanged(isLocked: Boolean) {
        if (locked == isLocked) return
        locked = isLocked
        if (isLocked) {
            AppLog.i(TAG, "lock engaged; refusing to bootstrap")
            return
        }
        if (port != null) {
            AppLog.i(TAG, "lock released; resuming")
            bootstrap()
        }
    }

    private fun bootstrap() {
        if (bootstrapping) return
        // THE EXECUTION BOUNDARY. Checked before anything with a side effect: the
        // whole point is that a locked app performs no privileged work at all.
        if (locked) {
            AppLog.i(TAG, "bootstrap refused: locked")
            return
        }
        bootstrapping = true
        viewModelScope.launch {
            try {
                doBootstrap()
            } catch (t: Throwable) {
                // MUST NOT let this escape. viewModelScope has no
                // CoroutineExceptionHandler, so an escaping exception reaches
                // Android's default handler and kills the process. doBootstrap
                // makes unguarded network calls (createWorkspace, newSession),
                // and the engine can be mid-restart at any moment - which is
                // routine, not exceptional.
                AppLog.e(TAG, "bootstrap failed: ${t.javaClass.simpleName}: ${t.message}")
                keyBlocked = false
                _state.update {
                    it.copy(
                        phase = "Could not start the agent. Retrying...",
                        engineReady = false
                    )
                }
            } finally {
                bootstrapping = false
            }
        }
    }

    private suspend fun doBootstrap() {
        _state.update { it.copy(phase = "connecting to agent", engineReady = false, recoverable = false) }
        // S5/A11+A12 (2026-11-05): resolve the RESTORED binding before any
        // instance-derived path (workspacePathFor, engineStateDirFor, the
        // supervisor handle) is read. The container's own cold-start launch
        // usually finished long before; this await closes the race where the
        // VM's first boot starts faster than that DataStore read. Also the
        // boot's own profile-of-truth sync (same principle as the persisted
        // provider read below): configure the binding the CONTAINER holds,
        // never a stale ViewModel key. The command style mirrors
        // bindEngine's replacement reset - handles nulled, engine_state
        // observed once - because bindProject()'s normal path deliberately
        // parks on port=null and waits for the next state emission, which
        // would end THIS boot without opening anything.
        runCatchingNonCancellation { container.restoreLastBinding() }
        val boundKey = container.activeInstanceKey.value
        if (boundKey != instanceKey) {
            AppLog.i(TAG, "bootstrap adopting the container's binding '$boundKey' (was '$instanceKey')")
            instanceKey = boundKey
            port = null
            wsId = null
            sessionId = null
            workspaces = null
            bindEngine(container.runtimeFor(boundKey).supervisor.state.value)
        }
        val p = port ?: return
        val api = crushApi(p)
        val mgr = WorkspaceManager(api)
        val session = CrushSession(api, mgr)
        val d = File(context.filesDir, "").absolutePath

        // Other things below still use $d for paths unrelated to the engine
        // state; keep the meaning intact here.
        AppLog.d(TAG, "bootstrap instance=$instanceKey workspacePath=${workspacePathFor()}")

        // WHICH PROVIDER, resolved ONCE, from the PERSISTED settings we await
        // right below - not from any in-memory mirror.
        // Read from PERSISTED settings, not from in-memory state, because Settings
        // is a different screen with its own ViewModel and the user can change the
        // provider there while this one still holds the old value.
        // The bug this order kills (device 2026-10-20 15:40): the old code read
        // `currentPersistedProvider()`, which is the OBSERVED MIRROR of the
        // settings flow - `observedProvider` or the ChatUiState default. A
        // freshly recreated ViewModel races DataStore's first emission: the
        // mirror is still blank, so the handshake configured the DEFAULT
        // provider (`opencode-zen`), found no ciphertext under that id, and the
        // app showed "no API key - add one in Settings" to a user whose intact
        // openrouter key was sitting in secure_api_keys.xml the whole time. The
        // branch also logged nothing and never retried, so one loss latched the
        // banner for the life of the process. Reading the provider from the SAME
        // emission the permission mode comes from makes resolution deterministic:
        // await persisted settings, then use them.
        // Seven call sites used to pass the literal "opencode-zen". Resolving it
        // here means the key, the model slots, the price lookup and the agent init
        // can never disagree about which provider they are configuring - which is
        // the failure mode when a provider is changed in only some of them: Zen
        // prices read for one provider while the model is set on another, and
        // nothing complains.
        // Fails safe to ASK/AUTO-approve defaults on read errors; the provider
        // read failing is rarer but the same principle - resolve from the last
        // KNOWN persisted value rather than a blank mirror. If the flow had not
        // emitted at all we cannot configure safely: fall back to the mirror
        // (pre-race behaviour, warmed by the ViewModel's own collector) and log
        // loudly, because a wrong provider here undoes the whole handshake.
        val persisted = runCatchingNonCancellation {
            container.settingsRepository.settings.first()
        }
        val permissionMode = persisted.getOrNull()?.permissionMode
            ?: com.crush.mobile.domain.model.PermissionMode.ASK
        // S3 belt-and-braces: the chat pool is conversation-only, so yolo can
        // never be armed for it even if a later global auto-approve setting
        // ships - the engine-side tool hiding is the boundary, this is the
        // second lock on the same door.
        val effectivePermissionMode =
            if (instanceKey == EnginePaths.CHAT_INSTANCE_KEY)
                com.crush.mobile.domain.model.PermissionMode.ASK
            else permissionMode
        val providerId = Providers.resolve(
            persisted.getOrNull()?.providerId ?: currentPersistedProvider()
        ).id
        if (persisted.isFailure) {
            AppLog.w(TAG, "settings read failed; configuring provider from mirror: $providerId")
        }
        AppLog.i(TAG, "permissionMode=$effectivePermissionMode providerId=$providerId")

        // SYNC THE VIEW with the provider this boot actually configures
        // (2026-11-02, user-audit request "check all places OpenCode Zen is
        // hardcoded"): state.providerId used to stay at the DEFAULT
        // ("opencode-zen") until a manual setProvider(), because bootstrap
        // only ever wrote it there. The visible cost was measured live: cold
        // boot on OpenCode Go, the model sheet's subtitle interpolated the
        // stale state and read "Live list from OpenCode Zen" under a Go
        // catalogue - and every other consumer of _state.value.providerId
        // (send preflight re-config) risks disagreeing with the engine the
        // same way. The resolution above is the boot's truth; publish it
        // before any decision composes off it. Guard: a switch chosen during
        // this window (pendingProviderId, P1-07) must win over this write.
        _state.update {
            if (pendingProviderId == null && it.providerId != providerId) {
                AppLog.d(TAG, "state.providerId synced to the boot's provider: ${it.providerId} -> $providerId")
                it.copy(providerId = providerId)
            } else {
                it
            }
        }

        // The bound engine's OWN version — EngineProtocol keys the permission
        // wire family from it (v0.99.0: yolo bool + /permissions/skip;
        // v0.100.0+: permission_mode enum + /permissions/mode).
        val boundEngineVersion =
            (container.runtimeFor(boundKey).supervisor.state.value as? EngineState.Running)?.version
        AppLog.d(
            TAG,
            "bootstrap permission wire: instance=$boundKey engineVersion=$boundEngineVersion " +
                "wire=${EngineProtocol.permissionWireFor(boundEngineVersion)}"
        )
        val opened = try {
            session.openWorkspace(
                workspacePathFor(),
                engineStateDirFor(),
                effectivePermissionMode,
                providerId,
                engineVersion = boundEngineVersion
            )
        } catch (e: PermissionPolicyException) {
            // A7 (2026-11-23): fail CLOSED. The engine accepted the workspace but
            // did not accept the requested policy, so no turn may run under an
            // unknown effective mode. agent/init was skipped by open().
            AppLog.e(
                TAG,
                "bootstrap: engine rejected permission policy '${e.requestedMode}'",
                e
            )
            _state.update {
                it.copy(
                    phase = "engine rejected the permission policy (${e.requestedMode}). " +
                        "Nothing was sent; check the engine version and try again.",
                    engineReady = false
                )
            }
            return
        }
        // Read the key for the provider we are about to configure, not for whatever
        // was cached last.
        val key = container.keySession.require(secureKeys, providerId)
        if (key.isBlank()) {
            // The old copy here was a lie. read() returns null for BOTH "the
            // user never gave us a key" and "the key is fine, the auth window
            // lapsed", so telling the user to add a key they had already added
            // sent them to Settings for nothing. Now that the app locks at
            // entry, a blank key here almost always means we are locked.
            // This branch MUST say what happened before giving up: device log
            // 2026-10-20 15:40 spent this path SILENTLY - an app.log window with
            // nothing in it - while the user saw "no API key" for a key that was
            // provably intact on disk. providerId and the ciphertext state are
            // ids, not secrets; the key itself is never logged anywhere.
            val stored = secureKeys.hasStoredCiphertext(providerId)
            AppLog.i(
                TAG,
                "bootstrap key empty: provider=$providerId storedCiphertext=$stored " +
                    "providersWithKeys=${secureKeys.providersWithKeys().joinToString(",")}"
            )
            keyBlocked = stored
            _state.update {
                it.copy(
                    phase = if (stored) {
                        "unlocking your saved key..."
                    } else {
                        "no API key - add one in Settings"
                    },
                    engineReady = false
                )
            }
            return
        }
        keyBlocked = false

        // STEP 1 - claim the workspace immediately.
        // ORDER IS THE WHOLE FIX HERE. Crush reaps an unattached workspace after
        // roughly 30 seconds. Model discovery (provider prices, the Zen
        // catalogue, then up to 24 one-token probes to find one that actually
        // answers) routinely takes longer than that. Discovering the model FIRST
        // therefore let the workspace die mid-bootstrap, and every subsequent
        // agent call 404'd with "workspace not found" - a wall of errors that
        // reads like a broken install rather than an expired workspace.
        // So: handshake and discovery both need the workspace, so do the cheap
        // one first and re-verify after the slow one.
        val preferred = _state.value.selectedModel.ifBlank { null }
        // The workspace claim itself happened above, in openWorkspace. Early
        // agent init happens ONLY when the user already has a model chosen:
        // with none selected, the old code fed a HARDCODED RETIRED id
        // ("space-bunny-free") into the provider's model slots, and Crush
        // treats a hardcoded guess as fatal - the exact "large model not found
        // in provider" a friend hit on a fresh install (CrushSession refused
        // to carry a default for this reason). STEP 2/3 below run the live
        // catalogue, probe, and init with the probed id, and the key reaches
        // the engine there too.
        if (preferred != null) {
            val ready = session.ensureAgentReady(
                key,
                providerId = providerId,
                modelId = preferred,
                mainAgent = Providers.byId(providerId)?.mainAgent?.takeIf { it.isNotBlank() }
            )
            if (!ready.isReady) {
                AppLog.w(TAG, "early init: ${ready.notes.firstOrNull()}")
            }
        }

        // STEP 2 - discover a model that is actually callable.
        // The catalogue comes from the SELECTED provider's own /models, never
        // from Zen by default: constructing the client with Zen's base for a
        // non-Zen provider would probe opencode.ai with that provider's key and
        // fail with an opaque 401 that described nothing.
        // 2026-11-01 (promoted from the v099 lane): the OpenCode/Console
        // family serves the list on a DIFFERENT, plan-dependent base than
        // chat - Provider.modelsListBase covers that split.
        val provider = Providers.byId(providerId) ?: return
        val modelsBase = provider.modelsBase ?: provider.modelsListBase
        if (modelsBase == null) {
            AppLog.w(TAG, "no compat base for provider '$providerId'; cannot fetch a catalogue")
            _state.update {
                it.copy(
                    phase = "This provider has no live model list in this build yet.",
                    models = emptyList(),
                    modelsError = "provider \"$providerId\" has no OpenAI-compatible /models base configured",
                    engineReady = false
                )
            }
            return
        }
        val zen = ZenModelsApi(
            keyProvider = { key },
            baseUrl = modelsBase,
            listBaseOverride = provider.modelsListBase ?: provider.modelsBase,
            chatBaseCandidates = provider.chatBases
        )

        // Load REAL prices + the ENGINE'S VISIBLE model set before parsing the catalogue.
        // Without this the shortlist had no free-first ordering and fell back to
        // raw catalogue order, which begins with paid Claude models. Measured on
        // device: the probe gave up after 8 (probed=8 denied=8) while the one
        // model the key CAN call, space-bunny-free, sits at position 78 of 86.
        // So the fix is not a bigger probe budget - it is knowing which models
        // are free, which is exactly what this supplies.
        // 2026-11-03 (user-reported catalog drift): the engine's /providers
        // payload is ALSO the ground truth of what agent/init will accept. The
        // app's own list endpoint still advertised `beam-free` and the gateway
        // even answered its probe with 200, but the engine's refreshed catalog
        // had dropped it, and init died with "large model not found in provider
        // config" for exactly the id the app then configured. The visible set
        // below is what keeps retired-upstream ids out of the picker and out of
        // the probe shortlist.
        val engineProviders = runCatchingNonCancellation {
            api.providers(opened.workspaceId)
        }.getOrDefault(emptyList())
        val visibleEngineIds = ZenModelsApi.engineVisibleModelIds(engineProviders, providerId)
        // Cache for the picker path (loadModels re-fetching through the cache
        // when the workspace-attach already proved what the engine accepts).
        engineVisibleIdsCache = visibleEngineIds
        engineVisibleProviderId = providerId
        // #11 stage 1: read the engine's vision capability now, while the
        // catalogue is in hand. No attachment UI ships in this stage; this is
        // what lets the transcript gate/explain image input later, and it is
        // logged as a count so the claim is checkable on device.
        val visionIds = runCatchingNonCancellation {
            ZenModelsApi.visionCapableModelIds(engineProviders, providerId)
        }.getOrDefault(emptySet())
        engineVisionIdsCache = visionIds
        engineVisionProviderId = providerId
        val prices = runCatchingNonCancellation {
            ZenModelsApi.pricesFromProviders(engineProviders, providerId)
        }.getOrDefault(emptyMap())
        if (prices.isNotEmpty()) {
            zen.applyPricing(prices)
        }
        AppLog.i(TAG, "catalogue prices loaded for ${prices.size} models")

        val catalogue = runCatchingNonCancellation { zen.fetch() }.getOrNull()
        // ONE bounded retry of the whole catalogue read (measured on device
        // 2026-11-02, traces 02:15 + 12:44): the same fetch succeeded seconds
        // later on both occasions, and a transient 200-empty/dial flake used to
        // strand the chat in a dead "no usable model" state that only a manual
        // provider re-tap healed. ZenModelsApi returns labelled errors for
        // everything short of a hard throw, so "unusable" == null or empty
        // models with any error state.
        val usable = if (catalogue?.models.orEmpty().isEmpty()) {
            AppLog.w(TAG, "catalogue fetch unusable (${catalogue?.error}); retrying once")
            delay(1_200)
            val retried = runCatchingNonCancellation { zen.fetch() }.getOrNull()
            if (retried?.models.isNullOrEmpty()) catalogue else retried
        } else catalogue
        val models = usable?.models.orEmpty().let { listed ->
            if (visibleEngineIds.isEmpty()) {
                if (listed.isNotEmpty()) {
                    AppLog.w(
                        TAG,
                        "engine /providers returned no models for '$providerId'; " +
                            "keeping the raw list (filter would hide everything)"
                    )
                }
                listed
            } else {
                val dropped = listed.filter { it.id !in visibleEngineIds }.map { it.id }
                if (dropped.isNotEmpty()) {
                    AppLog.w(
                        TAG,
                        "hiding ${dropped.size} model(s) the engine no longer knows: " +
                            dropped.joinToString(",")
                    )
                }
                // Preserve catalogue order probe-shortlist assumptions.
                listed.filter { it.id in visibleEngineIds }
            }
        }.map { m -> m.copy(supportsImages = m.id in visionIds) }
        // Count only: the claim is checkable on device without logging ids.
        AppLog.i(
            TAG,
            "engine capabilities: ${models.count { it.supportsImages }}/${models.size} " +
                "offered model(s) accept images"
        )
        if (models.isEmpty()) {
            AppLog.w(TAG, "no usable model: ${usable?.error}")
            _state.update {
                it.copy(
                    phase = ModelChoice.explainFetchFailure(
                        usable?.error,
                        Providers.byId(providerId)?.displayName ?: providerId
                    ),
                    models = models,
                    modelsError = usable?.error,
                    engineReady = false
                )
            }
            return
        }

        // PROVE the model works before configuring it. Being listed is not
        // enough: Zen's /models is public and still advertises retired ids, so a
        // listed-but-dead model produced "Model is unavailable" on every turn
        // while the app reported a healthy catalogue. Probe with a 1-token
        // request and take the first id that actually answers. The provider's
        // verified ids (if any) are probed first - see Provider.preferredModelIds.
        // 2026-11-09 fix (the D+F drive's obs 6, user-reported as "the model
        // changes back to haiku... and it failed to reply"): the shortlist
        // never consulted the user's PERSISTED selection (the AppSettings
        // slot setModel writes), so every fresh instance (new chat, unlock
        // re-bind) probed the registry's static preferred list first and
        // landed on whatever answered first - lately claude-haiku-5-5 -
        // regardless of whether it could actually serve a turn. The persisted
        // slot now leads the shortlist, while the probe keeps deciding:
        // firstWorking stays fail-safe when a preferred head is dead.
        val persistedModel = runCatchingNonCancellation {
            container.settingsRepository.settings.first().selectedModel
        }
            .onFailure { AppLog.w(TAG, "persisted model read failed: ${it.message}") }
            .getOrNull()
            ?.trim()
            .takeIf { !it.isNullOrEmpty() }
        val preferredHead = persistedModel
        val shortlist = ModelChoice.shortlist(
            models,
            (listOfNotNull(preferredHead) + (Providers.byId(providerId)?.preferredModelIds.orEmpty())).distinct(),
        )
        val result = zen.firstWorking(shortlist)
        val chosen = result.model
        if (chosen == null) {
            AppLog.w(
                TAG,
                "no usable model: probed=${result.probed} retired=${result.retired} " +
                    "denied=${result.denied} badKey=${result.badKey}"
            )
            // Device 2026-12-06: the verdict used to live ONLY in `phase`. The
            // empty-state copy shows `phase` only for a settled Failed or
            // Recoverable engine, so a live engine whose probe failed rendered
            // "Starting the agent..." forever with no explanation, and the list
            // claimed the engine was not running. Record the verdict on the
            // catalogue as well: it is a model-access fact, the empty state and
            // the list can both surface it, and loadModels/bootstrap clear it
            // when a later attempt succeeds.
            val verdict = ModelChoice.explainNoUsableModel(
                // Name the ACTIVE provider: the message is the model
                // access verdict for THIS key, and every registry row
                // (hyper measured 2026-11-01) must be described by its
                // own display name, never by the Zen-era constant.
                providerName = Providers.byId(providerId)?.displayName ?: providerId,
                listed = models.size,
                result = result
            )
            _state.update {
                it.copy(
                    phase = verdict,
                    models = models,
                    modelsError = verdict,
                    engineReady = false
                )
            }
            return
        }
        AppLog.i(
            TAG,
            "probed ${result.probed} candidate(s), using $chosen (of ${models.size} listed)"
        )

        // STEP 3 - the workspace may have expired during the probe, so apply the
        // probed model and treat a 404 as "re-open", not as a fatal error.
        var wsNow = opened.workspaceId
        // The provider's main-agent choice rides on every init, because a
        // restarted engine recreates the coordinator with its own default
        // (the build agent), which would silently undo the seating.
        val mainAgent = Providers.byId(providerId)?.mainAgent?.takeIf { it.isNotBlank() }
        var init = runCatchingNonCancellation {
            session.ensureAgentReady(key, providerId = providerId, modelId = chosen, mainAgent = mainAgent)
        }.getOrElse {
            AppLog.w(TAG, "init with probed model threw: ${it.message}")
            session.ensureAgentReady(key, providerId = providerId, modelId = chosen, mainAgent = mainAgent)
        }

        if (!init.isReady && init.notes.any { it.contains("workspace not found", true) }) {
            AppLog.w(TAG, "workspace reaped during probe; forcing re-open")
            // force=true so the freshness shortcut cannot short-circuit this.
            // Without it the lease may still look fresh and we would "retry"
            // against the very id that just 404'd.
            val back = runCatchingNonCancellation { mgr.reattachIfStale(force = true) }
                .onFailure { AppLog.w(TAG, "re-open failed: ${it.message}") }
                .getOrDefault(false)
            val freshWs = mgr.currentWorkspaceId
            if (back && freshWs != null) {
                wsNow = freshWs
                init = session.ensureAgentReady(
                    key,
                    providerId = providerId,
                    modelId = chosen,
                    mainAgent = mainAgent
                )
                if (init.isReady) AppLog.i(TAG, "recovered on workspace $freshWs")
            }
        }

        if (!init.isReady) {
            // Trim the note list: it holds one string per failed call and the
            // same cause repeats, burying the single useful fact.
            val summary = init.notes.distinct().take(2).joinToString("; ")
            _state.update {
                it.copy(
                    phase = "agent not ready: $summary",
                    engineReady = false,
                    // Settled failure: hand recovery back to the user via the
                    // send preflight (recoverable=true arms the composer and
                    // the send button - the 2026-11-03 wedge fix). The engine
                    // itself is Running, so the preflight's re-config chain is
                    // live; a healthy model resolves it on the next send.
                    recoverable = true
                )
            }
            return
        }
        wsId = wsNow
        workspaces = mgr

        // A New chat intent is consumed only by the boot that landed on the
        // instance that requested it. This is the cold-boot half of the fix:
        // the old path resumed the last session here, which could leave a
        // project transcript under a chat-pool binding.
        val mintFresh = consumesPendingNewChat(pendingNewChatKey, instanceKey)
        if (mintFresh) pendingNewChatKey = null

        // STEP 4 - resume the last real conversation instead of minting another
        // empty chat. Do this LAST so the workspace is already claimed and
        // settled; an earlier attempt at this point was what allowed the reap.
        val wsForResume = wsId
        val resumable: String? = if (mintFresh || wsForResume == null) {
            null
        } else {
            runCatchingNonCancellation { findSessionToResume(wsForResume) }
                .onFailure { AppLog.w(TAG, "session resume lookup failed: ${it.message}") }
                .getOrNull()
        }

        sessionId = if (mintFresh) {
            AppLog.i(TAG, "new chat: minting a fresh session on '$instanceKey'")
            runCatchingNonCancellation { mgr.newSession("chat").id }.getOrNull()
        } else {
            resumable ?: run {
                AppLog.i(TAG, "no prior session with content; creating one")
                runCatchingNonCancellation { mgr.newSession("chat").id }.getOrNull()
            }
        }
        // A boot with nothing to resume is also a fresh surface: clear any
        // transcript left by the previous binding instead of presenting it as
        // this session's history.
        val freshSession = resumable == null

        // Bootstrap also retires any prompt from the session it left behind:
        // a permission or question addressed to a pre-restart run can never be
        // validly answered after the workspace was rebuilt (analysis §4 P1-7).
        _state.update {
            it.copy(
                phase = "ready",
                engineReady = true,
                recoverable = false,
                selectedModel = chosen,
                models = models,
                pendingPermission = null,
                pendingQuestion = null,
                messages = if (freshSession) emptyList() else it.messages,
                activeSessionId = if (freshSession) sessionId else it.activeSessionId,
                fileChanges = if (freshSession) null else it.fileChanges
            )
        }
        loadModels()
        // A newly opened session has no measured diff. Null rather than an empty
        // list, so the UI reports "not collected" instead of "no files changed".
        workspaceSnapshot = null
        _state.update { it.copy(fileChanges = null) }
        // Attach the long-lived stream LAST, once the agent is configured and
        // the session is settled. Attaching earlier means a workspace that dies
        // during the slow model probe leaves a socket pointed at nothing.
        attachEventStream(freshWsOrCurrent(), mgr.clientId)
        // The stream speaks the client id the prompt scoping is keyed on from
        // this moment, so the session report belongs right after it. The
        // resumable path re-reports inside openSession; this covers the
        // freshly minted session (no resume), where nothing else would.
        reportCurrentSession(sessionId)
        if (freshSession) loadSessions()
        resumable?.let { openSession(it) }
    }

    /**
     * Keeps [CrushConnection] alive for [ws], reconnecting when the workspace id
     * changes.
     *
     * Safe to call repeatedly: [CrushConnection.ensureAttached] is a no-op when
     * already attached to the same workspace, and replaces the socket when the
     * id differs.
     */
    private fun attachEventStream(ws: String?, clientId: String) {
        // Gate-7 §3 reclaim (2026-11-05): the stale-VM check FIRST, before
        // anything else this method would do. If this VM's registration has
        // lost its key (round trips through the Projects surface create
        // overlapping chat entries), this reader must NOT re-enter the
        // reconnect ladder - the container's revoke or a newer VM's
        // attach already owns the key. Stop, log once, observe never again.
        if (reclaimedBySupersession) return
        val registeredKey = registeredConnectionKey
        if (registeredKey != null &&
            container.connectionRegistry.isSuperseded(registeredKey, connectionOwnerEpoch)
        ) {
            reclaimedBySupersession = true
            AppLog.i(
                TAG,
                "event connection superseded for instance '$registeredKey'; stale observer retires, " +
                    "no reconnect retries"
            )
            // A newer observer already superseded this registration in
            // ConnectionRegistry.attach. Do not revoke here: revoke stops the
            // process-owned reader, which a stale screen must never do.
            return
        }
        if (ws.isNullOrBlank()) return
        val p = port ?: return
        // THE IDENTITY (S0/F03): a connection belongs to a SOCKET FILE, not to a
        // port. Every engine reports the sentinel port 1, so the old
        // `p == connectionPort` guard was always true and an instance switch
        // within one ViewModel lifetime REUSED the previous instance's
        // connection. Two measured failure shapes follow: (a) the reused socket
        // serves the WRONG engine, whose workspace router 404s every keyed id;
        // (b) after stop-on-switch the old engine's socket file was unlinked,
        // so the pinned factory connected into ENOENT forever while call-time
        // REST kept succeeding - the turn completed, the banner lied. Rebuild
        // whenever the CURRENTLY BOUND instance's socket file differs.
        val socketFile = EngineSockets.socketPath(context, instanceKey)
        val identity = socketFile.absolutePath
        // Same identity is not enough: an invalidation (engine restart, model
        // switch via stop()) bumps the adapter epoch, and a reader from the old
        // epoch has every frame silently rejected. Reusing it would keep the UI
        // live through per-run channels while the durable execution never gets
        // terminal evidence. Rebuild whenever the reader is not current.
        val current = eventConnection
        val adapter = container.executionEventAdapter
        val sseBase = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        // Same socket identity with a CURRENT adapter epoch is a reclaim, not
        // an engine invalidation. This covers both a returning controller whose
        // registry entry was revoked while idle and a new controller adopting
        // the live process-scoped reader. Re-register ownership (clearing any
        // deferred revocation for this same connection) and restart a stopped
        // reader; NEVER call adapter.close/EngineInvalidationProbe here, which
        // would mark a live run UNKNOWN and retire its declaration (device
        // 2026-12-17).
        val reusable = (current != null && identity == connectionIdentity &&
            adapter.isConnectionCurrent(instanceKey)) ||
            adapter.isConnectionCurrentFor(instanceKey, socketFile)
        if (reusable) {
            adapter.attach(
                instanceKey,
                ws,
                clientId,
                p,
                socketFile,
                connectionOwnerEpoch,
                runInFlightOnKey = { container.engineRunInFlightFor == instanceKey },
                clientSource = { file -> EngineSockets.okClient(file, sseBase) },
            )
            eventRouter = adapter.router(instanceKey) ?: return
            eventConnection = adapter.connection(instanceKey)
            connectionIdentity = identity
            registeredConnectionKey = instanceKey
            return
        }
        // Only a genuine transport identity change (not a same-socket reclaim)
        // fires the invalidation probe; a stale epoch was already invalidated
        // by its engine lifecycle source and adapter.attach replaces the reader
        // and retires its old declarations without a second bump.
        if (connectionIdentity != null && connectionIdentity != identity) {
            adapter.close(instanceKey)
        }
        AppLog.i(
            TAG,
            "event transport identity change -> ${CrushConnection.scrubbedPath(identity)}; rebuilding connection"
        )
        // A1: the process-scoped adapter now owns the CrushConnection and
        // CrushEventRouter. The VM keeps references only for per-turn
        // register/complete/unregister; it no longer constructs or stops them.
        adapter.attach(
            instanceKey,
            ws,
            clientId,
            p,
            socketFile,
            connectionOwnerEpoch,
            runInFlightOnKey = { container.engineRunInFlightFor == instanceKey },
            clientSource = { file -> EngineSockets.okClient(file, sseBase) },
        )
        eventRouter = adapter.router(instanceKey) ?: return
        eventConnection = adapter.connection(instanceKey)
        connectionIdentity = identity
        registeredConnectionKey = instanceKey
        AppLog.i(TAG, "long-lived event stream attached to $ws")
    }

    /**
     * D7: called when the screen re-attaches to a still-live controller (for
     * example returning to a project whose engine kept running in the
     * background). Makes sure the long-lived event reader is registered and
     * started again without touching any run or lease. A no-op until this
     * controller has a ready workspace.
     */
    fun ensureEventStreamAttached() {
        if (locked) return
        if (!engineReadyNow()) return
        val ws = wsId ?: return
        val cid = workspaces?.clientId ?: return
        attachEventStream(ws, cid)
    }

    /** The workspace we should be attached to right now, preferring the newest. */
    private fun freshWsOrCurrent(): String? = wsId

    /**
     * Tells the engine which session this client is viewing (POST
     * current-session, engine v0.98.2).
     *
     * This is half of the v0.98.2 prompt-scoping contract; the other half lives
     * in [attachEventStream] and [CrushApi.currentSession]: the SSE stream must
     * be attached with the client id sent here, because the engine keys prompt
     * delivery on that identity pair. On v0.98.1 the route does not exist, the
     * POST logs a failure, and everything degrades to the old open-broadcast.
     *
     * Fire-and-forget by design: a failed report must never block opening a
     * conversation or starting a run. [null] clears (landing state).
     */
    private fun reportCurrentSession(sid: String?) {
        val mgr = workspaces ?: return
        val p = port ?: return
        val ws = wsId ?: mgr.currentWorkspaceId ?: return
        viewModelScope.launch {
            // The engine requires the SSE attach (same client id) to be KNOWN
            // before current-session, and on a FRESH engine the attach
            // registration lands slower than this POST - measured 22:18
            // (test-project's first ever boot: HTTP 409 "client not attached"
            // on the very first call, repeated on the next boot). After an
            // engine RESTART the reconnect ladder can take several seconds
            // (cap 10s), and the original 4x500ms window (2s) expired first.
            // Keep firing-and-forgetting, but give the attach a realistic
            // window: 4 quick attempts, then 8 slower ones (~12s total). Only
            // THAT race is retried; a genuinely different failure (missing
            // route on old engines) still fails fast.
            val attempts = 12
            var lastFailure: String? = null
            for (n in 1..attempts) {
                val outcome = runCatchingNonCancellation { crushApi(p).currentSession(ws, mgr.clientId, sid.orEmpty()) }
                if (outcome.isSuccess) {
                    AppLog.i(TAG, "current-session reported: ${sid?.take(8) ?: "(cleared)"}")
                    return@launch
                }
                lastFailure = outcome.exceptionOrNull()?.message
                if (lastFailure?.contains("client not attached") != true) break
                if (n < attempts) delay(if (n < 4) 500 else 1500)
            }
            AppLog.w(
                TAG,
                "current-session report failed after $attempts attempts: $lastFailure"
            )
        }
    }

    init {
        // V2-16: the notification's Stop action is only a REQUEST, keyed by
        // the engine instance that owns the run. Consume it solely when it
        // names the run this ViewModel currently holds, and go through the one
        // existing stop path - never add a second cancellation mechanism.
        viewModelScope.launch {
            container.backgroundRunStopRequests.collect { requestedKey ->
                if (activeRun?.instanceKey == requestedKey) {
                    stopStreaming()
                }
            }
        }
        // P2 (2026-12-13): the container is the authority on a pending
        // cancellation. This collector is the UI's only path to "the outcome
        // is known now"; it survives nothing, but the FACT does - a recreated
        // ViewModel reads it back through adoptLeaseState().
        viewModelScope.launch {
            container.runLeases.outcomes.collect { outcome -> onCancellationOutcome(outcome) }
        }
        // P2: a binding change deferred behind an unresolved cancellation is a
        // visible wait, not a silent no-op. The snackbar names it once.
        viewModelScope.launch {
            container.bindingBlockedReason.collect { reason ->
                if (reason != null) {
                    _state.update { it.copy(stopNotice = reason) }
                }
            }
        }
    }

    override fun onCleared() {
        AppLog.i(
            TAG,
            "controller cleared: observation detaches; execution belongs to the container"
        )
        // D7: the controller is container-scoped and cleared only when its
        // instance/process goes away. A screen leaving never clears it and
        // therefore never abandons a live lease or cancels the run coroutine.
        // A run lease is settled by the registry (cancel / run_complete /
        // onEngineStopped); a clear during shell shutdown is covered by that
        // same path.
        container.executionController.unsubscribeOwner(connectionOwnerEpoch)
        registeredConnectionKey = null
        activeRun = null
        pendingCancellation = null
    }

    /**
     * D7 test seam: the controller's own lifecycle scope. Tests launch a
     * deferred "run" through it to prove navigation never cancels the owner.
     * Production code never calls this.
     */
    internal fun ownedScopeForTest(): kotlinx.coroutines.CoroutineScope = viewModelScope

    /**
     * Finds the newest session that actually has content, so a relaunch resumes
     * the user's last real conversation instead of a blank one.
     *
     * Prefers sessions WITH messages over merely the newest. The empty sessions
     * this bug generated are all equally recent, so ordering by recency alone
     * would resume a blank thread - and look like nothing had been fixed.
     *
     * @return the session id to resume, or null when nothing is worth resuming.
     */
    private suspend fun findSessionToResume(ws: String): String? {
        val p = port ?: return null
        val list = runCatchingNonCancellation { crushApi(p).listSessions(ws) }
            .onFailure { AppLog.w(TAG, "listSessions failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (list.isEmpty()) return null

        // Publish the list so the drawer is populated before we pick. A live
        // listing also clears Finding 11's unavailable state: the app HAS
        // now asked the engine, so the list may be trusted again.
        _state.update {
            it.copy(
                sessions = list,
                sessionsLoading = false,
                sessionsUnavailable = false
            )
        }

        val withMessages = list.filter { it.messageCount > 0 }
        val target = withMessages.maxByOrNull { it.updatedAt }
            ?: list.maxByOrNull { it.updatedAt }
            ?: return null
        AppLog.i(TAG, "resuming session ${target.id} (${target.messageCount} msgs)")
        return target.id
    }

/** Live catalogue for the current provider, so the picker cannot offer a retired model. */
    fun loadModels() {
        viewModelScope.launch {
            _state.update { it.copy(modelsLoading = true) }
            try {
                // Resolve the provider ONCE, here in the suspend context, per the
                // same race that broke bootstrap (see currentPersistedProvider):
                // the key factory lambda below is `() -> String`, so it cannot
                // suspend, and a mirror read inside it can still be cold.
                val providerId = currentProviderId()
                // 2026-11-01 (promoted from the v099 lane): OpenCode/Console
                // families serve the list on a plan-dependent base - prefer
                // Provider.modelsListBase, then the plain compat base. resolve()
                // guarantees a known id, so the ?: exit is unreachable in
                // practice but keeps the checker honest without !!.
                val providerRow = Providers.byId(providerId) ?: return@launch
                val base = providerRow.modelsBase ?: providerRow.modelsListBase
                if (base == null) {
                    _state.update {
                        it.copy(
                            models = emptyList(),
                            modelsError =
                                "provider \"$providerId\" has no OpenAI-compatible /models base configured"
                        )
                    }
                    return@launch
                }
                val r = ZenModelsApi(
                    { container.keySession.require(secureKeys, providerId) },
                    baseUrl = base,
                    chatBaseCandidates = providerRow.chatBases
                ).fetch()
                // Engine-aware filtering (2026-11-03): drop ids the engine's
                // config no longer knows, using the cache bootstrap recorded for
                // THIS provider. Without the cache (failed boot) the raw list
                // stands - the picker must not lie about availability it cannot
                // verify yet.
                val visible = engineVisibleIdsCache
                    .takeIf { engineVisibleProviderId == providerId && it.isNotEmpty() }
                val vision = engineVisionIdsCache
                    .takeIf { engineVisionProviderId == providerId }
                    .orEmpty()
                val models = (if (visible == null) {
                    r.models
                } else {
                    val dropped = r.models.filter { it.id !in visible }.map { it.id }
                    if (dropped.isNotEmpty()) {
                        AppLog.w(
                            TAG,
                            "picker: hiding ${dropped.size} model(s) the engine no longer knows: " +
                                dropped.joinToString(",")
                        )
                    }
                    r.models.filter { it.id in visible }
                }).map { m -> m.copy(supportsImages = m.id in vision) }
                _state.update {
                    it.copy(
                        models = models,
                        modelsError = r.error
                    )
                }
            } finally {
                // Every exit - including the two early returns above - clears
                // the spinner. A fetch that never reports loading=false would
                // leave the sheet claiming "loading" forever.
                _state.update { it.copy(modelsLoading = false) }
            }
        }
    }

    /**
     * The provider id as PERSISTED, read synchronously.
     *
     * Settings is a separate screen with a separate ViewModel, so a change there
     * is invisible to the in-memory ChatUiState until something rebuilds it. The
     * provider decides the key, both model slots and the agent init, so reading a
     * stale value here would configure the old provider with the new provider key.
     *
     * Falls back to the in-memory value if the flow has not emitted yet, and to
     * the default if there is nothing at all - never throws, because failing to
     * read a preference must not stop the app from starting.
     */
    private suspend fun currentPersistedProvider(): String {
        // THE persisted value, awaited. The in-memory mirror (observedProvider)
        // is fed by a separate collector, so a freshly recreated ViewModel can
        // reach a send or a bootstrap BEFORE the mirror has warmed; trusting the
        // mirror there is what configured "opencode-zen" against an intact
        // openrouter key and showed "no API key" for a key that was on disk the
        // whole time (device log 2026-10-20 15:40). Await the real DataStore
        // emission - first() answers immediately because DataStore serves the
        // in-process cache after the first read - and keep the mirror only as
        // the fallback if DataStore itself errors.
        val persisted = runCatchingNonCancellation {
            container.settingsRepository.settings.first().providerId
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return persisted
            ?: observedProvider.takeIf { it.isNotBlank() }
            ?: _state.value.providerId
    }

    /** Resolved provider id, for call sites that need the key scoped to it. */
    private suspend fun currentProviderId(): String =
        Providers.resolve(currentPersistedProvider()).id

    /**
     * (retired 2026-11-01, 0.99.0 promotion) — replaced by provider-aware
     * construction of [ZenModelsApi] at its three call sites: the
     * OpenCode/Console family needs list-vs-chat split bases
     * ([Provider.modelsListBase], [Provider.chatBases]) which a single-base
     * read cannot express.
     */

    /**
     * Switches provider and re-bootstraps - the single switch reducer.
     *
     * The whole handshake is redone rather than patched: the key, BOTH model
     * slots, and the agent init are all provider-scoped, so changing only the
     * provider id leaves the previous provider's model in the slots and the turn
     * fails with a message about the wrong provider.
     *
     * A provider change invalidates the model choice - a model id from one
     * provider's catalogue means nothing to another, and passing it through would
     * reproduce "large model not found in provider" on a different route.
     *
     * When to apply comes from [ProviderSwitchPolicy] (audit P1-07): a switch
     * during a run is DEFERRED, because applying it the old way dropped the
     * workspace id, the cached key and the shared SSE connection underneath a
     * streaming turn, and the reply died while the UI kept its bubble. The
     * deferred id is applied at run exit via [applyPendingProviderIfIdle], and
     * reverting to the already-active provider cancels the deferral instead of
     * honouring it.
     */
    fun setProvider(id: String) {
        val provider = Providers.resolve(id)
        when (ProviderSwitchPolicy.resolve(
            current = _state.value.providerId,
            requested = provider.id,
            // P2: a cancellation in flight is as busy as a turn for this
            // decision - the adapter teardown would bump the generation the
            // cancel is validated against.
            runInFlight = activeRun != null ||
                container.runLeases.hasUnresolvedCancellation(instanceKey),
            pending = pendingProviderId
        )) {
            ProviderSwitchPolicy.Decision.NoOp -> return
            ProviderSwitchPolicy.Decision.ClearPending -> {
                AppLog.i(TAG, "provider reverted to ${provider.id}; deferred switch cancelled")
                pendingProviderId = null
                return
            }
            ProviderSwitchPolicy.Decision.Defer -> {
                if (pendingProviderId != provider.id) {
                    AppLog.i(TAG, "provider switch to ${provider.id} deferred; a turn is in flight")
                }
                pendingProviderId = provider.id
                return
            }
            ProviderSwitchPolicy.Decision.ApplyNow -> pendingProviderId = null
        }
        // The engine-visible cache is provider-scoped: a new provider must not
        // inherit the old one's accepted-id set.
        engineVisibleIdsCache = emptySet()
        engineVisibleProviderId = ""
        engineVisionIdsCache = emptySet()
        engineVisionProviderId = ""
        AppLog.i(TAG, "provider switched to ${provider.id}; re-bootstrapping")
        _state.update {
            it.copy(
                providerId = provider.id,
                selectedModel = "",
                models = emptyList(),
                modelsError = null,
                modelsLoading = false,
                fileChanges = null
            )
        }
        // Drop the cached decrypted key with the workspace. It belongs to the
        // provider being left, and a stale key in memory is a usable credential
        // for a provider the user is no longer looking at: switching back would
        // serve it without a fresh unlock. Re-bootstrap reads the new provider's
        // key from storage, and if it has none, the chat says so.
        container.keySession.clear()
        // Force a clean re-bootstrap: drop the workspace and any connection so
        // nothing carries over from the previous provider.
        wsId = null
        sessionId = null
        workspaces = null
        workspaceSnapshot = null
        container.executionEventAdapter.stop(instanceKey)
        bootstrap()
    }

    fun setModel(id: String) {
        // STATEFLOW RACE R3 (analysis 2026-10-31): the tap optimistically
        // wrote `selectedModel = id` and the VERIFY below could reject - but
        // nothing reverted the optimistic write, so the TopBar showed a model
        // the engine slots had actually refused. Two writers (tap vs verified
        // slots) disagreed, and the tap always won on screen.
        // Fix: capture the pre-tap value, keep, and (a) revert to it when this
        // tap's verification rejects, (b) ignore the result entirely when a
        // NEWER tap replaced this one - the generation token makes the latest
        // tap the only writer that may settle. Both writers now agree.
        val previousModel = _state.value.selectedModel
        _state.update { it.copy(selectedModel = id) }
        val myTap = ++modelSelection
        val ws = wsId ?: return
        val p = port ?: return
        val providerId = Providers.resolve(_state.value.providerId).id
        viewModelScope.launch {
            // Verify before writing to the slots. The picker is fed the public
            // /models list, which contains retired ids, so a tap could otherwise
            // configure a model that fails every later turn with
            // "Model is unavailable" - the same class of failure as the original
            // hardcoded default, just user-triggered.
            val key = runCatchingNonCancellation { container.keySession.require(secureKeys, currentProviderId()) }
                .getOrNull()
            if (myTap != modelSelection) return@launch
            if (key == null) {
                // Superseded taps never own the error or the revert: the latest
                // tap decides what the picker shows.
                revertModelSelection(previousModel, "No API key is stored yet. Add one in Settings.")
                return@launch
            }
            val providerName = Providers.byId(providerId)?.displayName ?: providerId
            // 2026-11-01 (promoted from the v099 lane): resolve() guarantees a
            // known id, so a missing row cannot happen; the ?: exit keeps the
            // nullability checker honest without !!.
            val providerRow = Providers.byId(providerId) ?: return@launch
            val base = providerRow.modelsBase ?: providerRow.modelsListBase
            val probe = if (base == null) null else ZenModelsApi(
                keyProvider = { key },
                baseUrl = base,
                listBaseOverride = providerRow.modelsListBase ?: providerRow.modelsBase,
                chatBaseCandidates = providerRow.chatBases
            ).probe(id)
            // The plan-walk turns 404s into NEXT-base attempts, so what remains
            // after the walk is a real gateway verdict on the right base; the
            // message now explains WHY rather than saying "did not answer".
            AppLog.w(TAG, "probe $id -> ${probe?.verdict} detail=${probe?.detail}")
            val rejection = when {
                base == null ->
                    "Cannot verify \"$id\": provider \"$providerName\" has no live " +
                        "model list in this build, so taps cannot be trusted."
                probe == null -> "Verification did not run (no reachable base)."
                probe.verdict == com.crush.mobile.data.api.ProbeVerdict.WORKS -> null
                // 2026-11-01, officially explained: the OpenCode gateway bills
                // the WORKSPACE the key was minted in ("each key works in one
                // workspace, chosen when it is created"). A Go-entitled model
                // 402ing "Insufficient account funds" on the Go base means this
                // key's workspace is not the subscribed one - a fresh key
                // minted there fixes it, not a top-up.
                probe.verdict == com.crush.mobile.data.api.ProbeVerdict.PAYMENT_REQUIRED &&
                    providerRow.chatBases.isNotEmpty() ->
                    "\"$id\" returned \"Insufficient account funds\" on the Go " +
                        "gateway: this key was minted in a workspace without the " +
                        "Go subscription. Create a new personal API key inside the " +
                        "Go-subscribed workspace (Console > Account > Personal API " +
                        "keys > choose the Workspace), then paste that key here."
                probe.verdict == com.crush.mobile.data.api.ProbeVerdict.RETIRED ->
                    "\"$id\" is not callable on your plan's gateway right now " +
                        "(\"Model is unavailable\"). Pick another."
                else -> "\"$id\" answered ${probe.verdict}: ${probe.detail ?: "no detail"}"
            }
            if (rejection != null) {
                if (myTap != modelSelection) return@launch
                revertModelSelection(previousModel, rejection)
                return@launch
            }
            // Superseded taps do not write the slots either: they lost the race
            // and their verification belongs to a selection nobody made.
            if (myTap != modelSelection) return@launch
            // Both slots: Crush uses the small one for session titles.
            runCatchingNonCancellation {
                val api = crushApi(p)
                for (slot in listOf(SetModelRequest.LARGE, SetModelRequest.SMALL)) {
                    api.setModel(ws, slot, SelectedModel(model = id, provider = providerId))
                }
            }.onFailure { AppLog.w(TAG, "setModel failed: ${it.message}") }
            // 2026-11-09 fix: the VERIFIED choice now persists - the
            // AppSettings slot the bootstrap probe reads first. The model tag
            // used to reset on every relaunch/new instance (the honest note
            // capabilities carried), handing fresh instances to the pool's
            // static preferred probe and lately to haiku; this write closes it.
            runCatchingNonCancellation { container.settingsRepository.saveSelectedModel(id) }
                .onFailure { AppLog.w(TAG, "persist model selection failed: ${it.message}") }
        }
    }

    /**
     * Loads the chat list for the current workspace.
     *
     * Re-attaches FIRST, for the same reason send() does: an unattached
     * workspace is reaped after ~30s, so listing sessions on a workspace that
     * has been idle since the last turn returns 404 and the drawer silently
     * shows nothing. A silent empty list is indistinguishable from "no history",
     * which is the exact lie this project keeps hitting.
     */
    fun loadSessions() {
        val mgr = workspaces
        val p = port
        if (p == null || mgr == null) {
            // Finding 11: settle the sheet in an HONEST unavailable state.
            // The old early return left sessionsLoading=false and the list
            // empty, so the sheet's empty branch claimed "No chats yet" for
            // a workspace the app never asked about. The engine may simply
            // be stopped (new chats start it on the first message) or the
            // bootstrap may still be building the workspace pool.
            _state.update {
                it.copy(sessionsLoading = false, sessionsUnavailable = true)
            }
            return
        }
        _state.update { it.copy(sessionsLoading = true, sessionsUnavailable = false) }
        viewModelScope.launch {
            // O11 harness: a debuggable launch may inject a stall so the
            // loading row is observable on device. Always 0 in release.
            val stall = container.debugSessionListStallMs
            if (stall > 0L) {
                AppLog.i(TAG, "O11 session-list stall injected: ${stall}ms")
                delay(stall)
            }
            val ok = runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)
            val ws = if (ok) mgr.currentWorkspaceId else null
            val list = if (ws == null) {
                emptyList()
            } else {
                runCatchingNonCancellation { crushApi(p).listSessions(ws) }
                    .onFailure { AppLog.w(TAG, "listSessions failed: ${it.message}") }
                    .getOrDefault(emptyList())
            }
            _state.update {
                it.copy(
                    sessions = SessionList.sort(list),
                    sessionsLoading = false,
                    sessionsUnavailable = false
                )
            }
        }
    }

    /**
     * Binds the chat to an existing session and replays its history.
     *
     * This is what makes a conversation resumable rather than a single turn:
     * without it every send was its own throwaway thread with its own
     * auto-generated title and nothing could ever be reopened.
     */
    fun openSession(sessionId: String) {
        if (!sessionChangeAllowed("openSession")) return
        val mgr = workspaces ?: return
        val p = port ?: return
        val epoch = ++sessionViewEpoch
        viewModelScope.launch {
            if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) return@launch
            val ws = mgr.currentWorkspaceId ?: return@launch
            val history = runCatchingNonCancellation { crushApi(p).messages(ws, sessionId) }
                .onFailure { AppLog.w(TAG, "history failed: ${it.message}") }
                .getOrDefault(emptyList())

            // Stale-switch guard (2026-11-02): while this history fetch was in
            // flight the user may have switched to another session (or a new
            // thread). Without this check the last fetch to land won - writing
            // the OLD session's replayed transcript, wsId and sessionId over
            // the user's CURRENT chat. Only the newest switch may write.
            if (epoch != sessionViewEpoch) {
                AppLog.w(TAG, "openSession($sessionId) dropped: the view moved on while the history loaded")
                return@launch
            }

            // Replay through the one seam that decides what a row is worth
            // keeping: tool activity is replayed too, finish-error rows are
            // preserved (the audit's invisible failed turns - see [replayRow]),
            // and mid-stream empty snapshots stay dropped.
            val replayed = applyToolResultRows(
                history.mapNotNull { m ->
                    replayRow(
                        m,
                        keepReasoning = _state.value.reasoningDisplay != ReasoningDisplay.OFF
                    )
                },
                history,
            )

            wsId = ws
            // Fully qualified: inside launch{} a bare `this` is the
            // CoroutineScope, and the sessionId PARAMETER shadows the property,
            // so `sessionId = sessionId` cannot resolve either way.
            this@ChatViewModel.sessionId = sessionId
            existingSessionWorkspace = ws
            // First act after the session becomes the viewed one: report it,
            // so a permission prompt raised by THIS session can reach us. The
            // prompt can only arrive while the stream is attached and the
            // report is in - ordering this before any replayed UI settles
            // costs nothing and cannot race a turn the user sends later.
            reportCurrentSession(sessionId)
            // No streaming-id reset needed: a turn's bubble is identified by
            // its own RunHandle, and the replayed message list contains none
            // of the previous turn's rows, so a still-running old turn cannot
            // touch it.
            // Reopening a session is not the session the last diff was measured
            // on. Clearing here prevents the drawer's diff from one chat being
            // displayed under another - which reads as this session having made
            // edits it never made.
            workspaceSnapshot = null
            // Switching chats also retires a prompt the OLD session raised:
            // an unanswered permission or question belongs to the run stream
            // that was being watched, and answering it from a different chat
            // forwards the wrong session's context (analysis §4 P1-7).
            // STATEFLOW RACE R1 (analysis 2026-10-31): between the history
            // fetch above and this write, the user can finish sending a turn -
            // send() claims isStreaming synchronously, so the window is real on
            // a slow network. The old unconditional `messages = replayed,
            // isStreaming = false` erased that turn's user row + streaming
            // bubble and dead-stopped the UI while the run was live.
            // Fix, inside the CAS loop so the freshest state is what wins:
            // MERGE - replayed rows first (they define the transcript order),
            // then any live rows the replay does not contain (the user row and
            // the streaming bubble of the turn that beat the history) - and
            // only drop isStreaming when no live run exists. [mergeReplay]
            // is the extracted, unit-pinned shape.
            _state.update {
                // MERGE ONLY WHAT BELONGS TO THIS TRANSCRIPT (2026-11-02). At
                // this moment it.messages still holds the PREVIOUS session's
                // rows, and mergeReplay appends every live row the fetched
                // history does not contain - so switching A->B rendered A's
                // whole transcript under B's. Live rows only ever belong here
                // in the R1 reopen-during-run case: the target session was
                // ALREADY on screen when the write lands AND a turn is still
                // streaming in it. Switching away drops the old rows from
                // view; switching back replays the engine's own history,
                // which by then includes the completed turn.
                val liveRows = liveRowsForOpenSession(
                    currentlyViewedSession = it.activeSessionId,
                    targetSession = sessionId,
                    runInFlight = activeRun != null,
                    onScreen = it.messages
                )
                it.copy(
                    messages = mergeReplay(replayed, liveRows),
                    isStreaming = if (activeRun != null) it.isStreaming else false,
                    activeSessionId = sessionId,
                    fileChanges = null,
                    pendingPermission = null,
                    pendingQuestion = null
                )
            }
        }
    }

    /**
     * V2-5 IA: the list's new-chat action.
     *
     * - Crush Chat: binds the legacy workspace (the Chat engine) and mints a
     *   fresh chat there.
     * - Crush Code: mints a fresh session on the ACTIVE project's engine; it
     *   never jumps to Chat.
     *
     * Existing history stays intact and reachable through the list.
     */
    fun startChatSession() {
        if (!sessionChangeAllowed("startChatSession")) return
        // V2-5 IA: Crush Chat is the legacy workspace. A "+" inside a Code
        // project must instead mint a session on that project's engine (the
        // sketch: every project has its own chats/sessions).
        val active = container.activeBinding.value
        if (active is com.crush.mobile.di.AppContainer.EngineBinding.Project) {
            // A fresh Code session stays on this project's engine. If the
            // project engine is cold (prewarm off), start it here; the pending
            // mint is consumed by bootstrap once the port lands.
            if (workspaces == null) startEngine()
            clearForNewThread()
            pendingNewChatKey = instanceKey
            newThread()
            return
        }
        // A refused switch (cancellation unresolved on the outgoing engine) must
        // not wipe a transcript the user is still reading.
        if (!container.setActiveProject(null)) return
        bindProject()
        if (workspaces == null) startEngine()
        clearForNewThread()
        pendingNewChatKey = instanceKey
        newThread()
    }

    /** Clears the view before a new thread, including a cold bootstrap fallback. */
    private fun clearForNewThread() {
        _state.update {
            it.copy(
                messages = emptyList(),
                activeSessionId = null,
                isStreaming = false,
                fileChanges = null,
                stopNotice = null,
                pendingPermission = null,
                pendingQuestion = null,
            )
        }
    }

    /** Starts a fresh thread, leaving history intact and reachable. */
    fun newThread() {
        if (!sessionChangeAllowed("newThread")) return
        val mgr = workspaces
        if (mgr == null) {
            pendingNewChatKey = instanceKey
            bootstrap()
            return
        }
        val epoch = ++sessionViewEpoch
        viewModelScope.launch {
            if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
                pendingNewChatKey = instanceKey
                bootstrap()
                return@launch
            }
            pendingNewChatKey = null
            val ws = mgr.currentWorkspaceId ?: return@launch
            val sid = runCatchingNonCancellation { mgr.newSession("chat").id }.getOrNull() ?: return@launch
            // Same stale-switch contract as openSession: creating the engine
            // session across the network must not let a slower write of a
            // PREVIOUS switch overwrite the view the user is actually on.
            if (epoch != sessionViewEpoch) {
                AppLog.w(TAG, "newThread dropped: the view moved on while the session was created")
                return@launch
            }
            wsId = ws
            sessionId = sid
            existingSessionWorkspace = ws
            // An empty-but-live session is a real viewing target: the first
            // turn can raise a permission prompt before there is any history
            // to replay, so report immediately.
            reportCurrentSession(sid)
            // A fresh chat must not inherit the previous session's file changes.
            // They describe what the agent did on the OTHER session, and showing
            // them here would claim edits this session never made.
            // The snapshot is dropped too, not just the rendered diff: keeping it
            // would diff the new turn against files captured for the old one.
            workspaceSnapshot = null
            // Same lifecycle rule as openSession: a fresh thread must not
            // inherit a prompt addressed to the previous session's run.
            _state.update {
                it.copy(
                    messages = emptyList(),
                    isStreaming = false,
                    activeSessionId = sid,
                    fileChanges = null,
                    pendingPermission = null,
                    pendingQuestion = null
                )
            }
            loadSessions()
        }
    }

    /**
     * Deletes a session and repairs whatever local state pointed at it.
     *
     * Deleting the session the chat is currently bound to is the interesting
     * case: the cached session id would then address something the engine no
     * longer has, producing a 404 on the next send. So the binding is cleared
     * and a fresh thread started, rather than leaving a dangling id.
     */
    fun deleteSession(sessionId: String) {
        if (!sessionChangeAllowed("deleteSession")) return
        val mgr = workspaces ?: return
        val p = port ?: return
        viewModelScope.launch {
            _state.update { it.copy(deleteError = null) }

            if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
                AppLog.w(TAG, "deleteSession: could not re-attach")
                _state.update {
                    it.copy(deleteError = "Could not reach the engine. Try again.")
                }
                return@launch
            }
            val ws = mgr.currentWorkspaceId
            if (ws == null) {
                _state.update {
                    it.copy(deleteError = "Could not reach the engine. Try again.")
                }
                return@launch
            }

            // Re-acquire with force=true on failure. A "fresh" lease can still
            // address a workspace the engine has already dropped, because the
            // lease is wall-clock based and the reap is attachment based.
            var outcome = crushApi(p).deleteSession(ws, sessionId)
            if (outcome is DeleteOutcome.Failed) {
                AppLog.w(TAG, "delete attempt 1 unknown: ${outcome.reason}")
                val back = runCatchingNonCancellation { mgr.reattachIfStale(force = true) }
                    .onFailure { AppLog.w(TAG, "delete re-open failed: ${it.message}") }
                    .getOrDefault(false)
                val ws2 = mgr.currentWorkspaceId
                if (back && ws2 != null) {
                    outcome = crushApi(p).deleteSession(ws2, sessionId)
                    if (outcome !is DeleteOutcome.Failed) wsId = ws2
                }
            }

            when (outcome) {
                is DeleteOutcome.Failed -> {
                    // The session may well still exist. Say so, and DO NOT touch
                    // local state - clearing the bound session here is what
                    // produced a conversation that reappeared after the app had
                    // already told the user it was deleted.
                    AppLog.w(TAG, "deleteSession unknown outcome: ${outcome.reason}")
                    _state.update {
                        it.copy(deleteError = "Could not delete that chat. It may still exist.")
                    }
                    loadSessions()
                }
                DeleteOutcome.Deleted, DeleteOutcome.AlreadyGone -> {
                    // Confirmed gone, either by a successful delete or by a 404
                    // on a workspace we know is live.
                    AppLog.i(TAG, "deleteSession confirmed ($outcome) for $sessionId")
                    if (sessionId == this@ChatViewModel.sessionId ||
                        sessionId == _state.value.activeSessionId
                    ) {
                        this@ChatViewModel.sessionId = null
                        existingSessionWorkspace = null
                        // The deleted session's prompt dies with it (P1-7).
                        _state.update {
                            it.copy(
                                messages = emptyList(),
                                activeSessionId = null,
                                pendingPermission = null,
                                pendingQuestion = null
                            )
                        }
                        newThread()
                    }
                    loadSessions()
                }
            }
        }
    }

    /**
     * Answers a permission request the agent is blocked on.
     *
     * Only reachable in PermissionMode.ASK. In AUTO_APPROVE the engine never asks
     * and this is never called, which is exactly why ASK is the default.
     *
     * The whole request object is echoed back, not just its id - Crush matches on
     * tool_call_id, so sending only the id silently leaves the agent blocked.
     *
     * LIFECYCLE (analysis §4 P1-7): the dialog previously closed BEFORE the
     * grant POST, on failure paths re-attach/window included - so a grant that
     * never landed closed the dialog AND left the run blocked, invisible. It
     * now stays open until the grant POST itself resolves; only a successful
     * (2xx) grant clears [ChatUiState.pendingPermission]. grant()'s
     * PermissionGrantResponse.resolved flag is logged when false - some engine
     * versions return it false on grants they did accept - but a 2xx is the
     * confirmation available, so the dialog clears on it.
     */
    fun resolvePermission(allow: Boolean, allowForSession: Boolean = false) {
        val req = _state.value.pendingPermission ?: return
        val mgr = workspaces ?: return
        val p = port ?: return
        viewModelScope.launch {
            if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
                AppLog.w(TAG, "grant aborted: could not re-attach; dialog kept open")
                return@launch
            }
            val ws = mgr.currentWorkspaceId ?: run {
                AppLog.w(TAG, "grant aborted: no workspace attached; dialog kept open")
                return@launch
            }
            val action = when {
                !allow -> PermissionGrant.DENY
                allowForSession -> PermissionGrant.ALLOW_SESSION
                else -> PermissionGrant.ALLOW
            }
            val granted = runCatchingNonCancellation {
                crushApi(p).grant(ws, PermissionGrant(permission = req, action = action))
            }
            granted.onFailure {
                AppLog.w(TAG, "grant failed: ${it.message}; dialog kept open")
            }
            granted.getOrNull()?.let { resp ->
                if (!resp.resolved) {
                    AppLog.w(TAG, "grant 200 but engine reported resolved=false; " +
                        "request id ${req.id.take(12)}")
                }
            }
            // Cleared ONLY after the POST resolved: a failed grant keeps the
            // dialog open so the user can retry instead of a silently blocked
            // turn (P1-7).
            if (granted.isSuccess) {
                // R37 C6: the POST resolved, but the ack is not recorded yet.
                // A debug-armed hook can crash the process exactly here.
                FaultHooks.afterPermissionAnswerPost()
                // SOAK DIAGNOSTIC (2026-11-01): the idle guard fired once with
                // a card standing; log this clear so the transition timeline
                // is first-hand next run.
                AppLog.w(TAG, "prompt CLOSED (grant ok; id=${req.id.take(8)}); pendingPermission cleared")
                _state.update { it.copy(pendingPermission = null) }
            }
        }
    }

    /**
     * A3/X1: bounded history read-back after an ambiguous answer POST.
     *
     * Only proven shapes can confirm; a fetch failure/timeout is simply not
     * confirmed (the caller reports the answer as ambiguous, never as success
     * or failure). Never logs the raw tool_call_id.
     */
    private suspend fun readBackQuestionAnswer(
        q: PendingQuestion,
        batch: AskBatch,
        answers: List<AskAnswerDraft>,
        ws: String,
        portNow: Int,
    ): QuestionReadbackOutcome {
        if (q.toolCallId.isBlank()) return QuestionReadbackOutcome.Unsupported
        // Shape check before any history fetch: unsupported batches must not
        // even query (and can never confirm) the X1-proven text shape.
        if (QuestionReadback.check(batch, answers, q.toolCallId, emptyList()) ==
            QuestionReadbackOutcome.Unsupported
        ) {
            return QuestionReadbackOutcome.Unsupported
        }
        val sid = q.sessionId.ifBlank { sessionId.orEmpty() }
        if (sid.isBlank()) return QuestionReadbackOutcome.Unsupported
        val fetched = withTimeoutOrNull(QUESTION_READBACK_TIMEOUT_MS) {
            runCatchingNonCancellation { crushApi(portNow).messages(ws, sid) }
        }
        if (fetched == null) {
            AppLog.w(TAG, "question answer read-back timed out after ${QUESTION_READBACK_TIMEOUT_MS}ms")
            return QuestionReadbackOutcome.NotConfirmed
        }
        val history = fetched.getOrNull()
        if (history == null) {
            AppLog.w(
                TAG,
                "question answer read-back failed: " +
                    (fetched.exceptionOrNull()?.message ?: "empty result"),
            )
            return QuestionReadbackOutcome.NotConfirmed
        }
        return QuestionReadback.check(batch, answers, q.toolCallId, history)
    }

    /** True when the agent is waiting on the user, so the UI can show a badge. */
    val awaitingPermission: Boolean get() = _state.value.pendingPermission != null

    /**
     * Cancels an agent blocked on a question batch (analysis §4 P0-3).
     *
     * A12 adds the answering path in [submitQuestion]; this function remains
     * the explicit release: the user declines to answer, the batch is
     * cancelled, and the blocked run resumes without one. The dialog also
     * routes back/dismiss here, so a gesture never sends a partial answer.
     */
    fun resolveQuestion() {
        val q = _state.value.pendingQuestion ?: return
        val ref = QuestionRef(q.id, q.batch?.batchId)
        val lease = claimQuestionOperation(ref, QuestionOperation.CANCEL) ?: return
        val mgr = workspaces
        val p = port
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            questionOps.executeWithReattach(
                lease = lease,
                reattach = {
                    val manager = mgr
                    if (manager == null) {
                        "No workspace is attached. The question is still open."
                    } else if (!runCatchingNonCancellation { manager.reattachIfStale() }.getOrDefault(false)) {
                        AppLog.w(TAG, "question release aborted: could not re-attach; dialog kept open")
                        "Could not reach the engine. The question is still open."
                    } else {
                        null
                    }
                },
                post = {
                    val manager = mgr
                    val portNow = p
                    val ws = manager?.currentWorkspaceId
                    if (manager == null || portNow == null || ws == null) {
                        AppLog.w(TAG, "question release aborted: no workspace attached; dialog kept open")
                        "No workspace is attached. The question is still open."
                    } else {
                        val confirmed = runCatchingNonCancellation { crushApi(portNow).cancelQuestions(ws) }
                            .onFailure {
                                AppLog.w(TAG, "question cancel failed: ${it.message}; dialog kept open")
                            }
                            .isSuccess
                        if (!confirmed) {
                            "Could not cancel the question. Try again."
                        } else {
                            AppLog.i(
                                TAG,
                                "question batch ${q.id.take(12)} cancelled; agent released without an answer"
                            )
                            null
                        }
                    }
                },
            )
        }
    }

    /**
     * A12: sends the user's choices for every prompt in the open batch.
     *
     * E5: the submission is validated against the parsed batch before an
     * operation is claimed or HTTP is issued. E2: the claim is synchronous, so
     * two taps cannot enqueue two POSTs; Cancel is mutually exclusive with
     * Submit for the same batch. E1: [QuestionOperationController] clears or
     * reports only when the displayed batch still has the claimed identity.
     */
    fun submitQuestion(answers: List<AskAnswerDraft>) {
        val q = _state.value.pendingQuestion ?: return
        val batch = q.batch ?: return
        val ref = QuestionRef(q.id, batch.batchId)

        val invalid = QuestionAnswerValidator.validate(batch, answers)
        if (invalid != null) {
            _state.update { st ->
                if (questionMatches(ref, st)) st.copy(questionError = invalid) else st
            }
            return
        }

        val lease = claimQuestionOperation(ref, QuestionOperation.SUBMIT) ?: return
        val mgr = workspaces
        val p = port
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            questionOps.executeWithReattach(
                lease = lease,
                reattach = {
                    val manager = mgr
                    if (manager == null) {
                        "No workspace is attached. The question is still open."
                    } else if (!runCatchingNonCancellation { manager.reattachIfStale() }.getOrDefault(false)) {
                        AppLog.w(TAG, "question answer aborted: could not re-attach; dialog kept open")
                        "Could not reach the engine. The question is still open."
                    } else {
                        null
                    }
                },
                post = {
                    val manager = mgr
                    val portNow = p
                    val ws = manager?.currentWorkspaceId
                    if (manager == null || portNow == null || ws == null) {
                        AppLog.w(TAG, "question answer aborted: no workspace attached; dialog kept open")
                        "No workspace is attached. The question is still open."
                    } else {
                        val payload = QuestionAnswerBuilder.build(
                            batchId = batch.batchId.ifBlank { q.id },
                            answers = answers,
                        )
                        val attempted = runCatchingNonCancellation {
                            crushApi(portNow).answerQuestions(ws, payload)
                        }
                        val resolution = attempted.getOrNull()
                        if (attempted.isSuccess && resolution?.resolved == true) {
                            // R37 C6: the POST resolved, but the ack is not
                            // recorded yet. A debug-armed hook can crash here.
                            FaultHooks.afterQuestionAnswerPost()
                            AppLog.i(
                                TAG,
                                "question batch ${batch.batchId.take(12)} answered " +
                                    "(${answers.size} responses)"
                            )
                            null
                        } else {
                            val reason = when {
                                attempted.isFailure -> "post_failed:" +
                                    (attempted.exceptionOrNull()?.javaClass?.simpleName ?: "error")
                                else -> "resolved_false"
                            }
                            // A3/X1 lost-ack follow-through: a failed POST or
                            // `resolved=false` is NOT proof the answer did not
                            // land. Try the proven textual history read-back
                            // before deciding; an unproven shape stays an
                            // explicit ambiguous submission (never auto-retried).
                            val readback = readBackQuestionAnswer(q, batch, answers, ws, portNow)
                            if (readback == QuestionReadbackOutcome.Confirmed) {
                                FaultHooks.afterQuestionAnswerPost()
                                AppLog.w(
                                    TAG,
                                    "question batch ${batch.batchId.take(12)} answer " +
                                        "confirmed by history read-back ($reason)"
                                )
                                null
                            } else {
                                AppLog.w(
                                    TAG,
                                    "question batch ${batch.batchId.take(12)} answer " +
                                        "AMBIGUOUS ($reason, readback=${readback.name.lowercase()}); " +
                                        "dialog kept open, not auto-retried"
                                )
                                ANSWER_AMBIGUOUS_NOTICE
                            }
                        }
                    }
                },
            )
        }
    }

    fun setInput(v: String) {
        _state.update { it.copy(input = v) }
    }

    fun send() {
        val text = _state.value.input.trim()
        if (text.isEmpty() || _state.value.isStreaming) return
        // P2 (2026-12-13): an unresolved cancellation on this session is never
        // reusable. Reusing it would post a second run into a session the
        // engine may still be working on, and the late frames of both runs
        // would be indistinguishable to the user.
        //
        // The overflow case is checked first because it is not about ONE
        // session: the registry stopped tracking them individually, so the
        // per-session advice below ("start another chat") would be false.
        if (container.runLeases.isQuarantineOverflowed(instanceKey)) {
            AppLog.w(
                TAG,
                "send refused: instance '$instanceKey' has more unresolved " +
                    "cancellations than the lease registry tracks"
            )
            _state.update {
                it.copy(stopNotice = RunLeaseRegistry.QUARANTINE_OVERFLOW_REASON)
            }
            return
        }
        val boundSession = sessionId
        if (boundSession != null &&
            container.runLeases.isSessionQuarantined(instanceKey, boundSession)
        ) {
            AppLog.w(
                TAG,
                "send refused: session ${boundSession.take(8)} is quarantined by an " +
                    "unresolved cancellation on instance '$instanceKey'"
            )
            _state.update {
                it.copy(
                    stopNotice = "The last turn on this chat could not be confirmed " +
                        "stopped. Open or start another chat before sending.",
                )
            }
            return
        }
        // View epoch snapshot (2026-11-02): if the user switches chats while
        // the send's preflight (two network round-trips) is in flight, the
        // turn no longer belongs to the chat on screen - it is dropped BEFORE
        // any prompt is posted, the same policy the app already applies to a
        // permission prompt raised by the chat that was switched away from
        // (analysis §4 P1-7).
        val sendEpoch = sessionViewEpoch
        // Claim the send IMMEDIATELY. isStreaming was previously only set inside
        // streamSend, which runs after re-attach and newSession - two network
        // round-trips. The composable keeps the Send button enabled for that
        // whole window, so a double-tap started two runs; both wrote to the same
        // streamingId and the replies interleaved into one bubble.
        // Clear any stale stop notice from a previous run.
        _state.update {
            it.copy(
                isStreaming = true,
                stopNotice = null,
                waitingNote = null,
                ambiguousPrompt = null,
            )
        }
        val p = port ?: run { _state.update { it.copy(isStreaming = false) }; return }
        val mgr = workspaces ?: run {
            _state.update { it.copy(isStreaming = false) }
            bootstrap()
            return
        }

        // P3: identity facts that are known BEFORE the engine is touched. The
        // rest (workspace/session/execution/run/port) is frozen later, exactly
        // once, immediately before the POST.
        val turnId = UUID.randomUUID().toString()
        val projectId = (
            boundProject?.id
                ?: if (boundInstanceKey == null) container.activeProjectRef?.id else null
            )?.toString()

        // P2: the engine lease is acquired BEFORE any work starts and is the
        // ONLY gate for a new run. Fails closed while a previous run is
        // RUNNING or still CANCELLING - including a cancellation this VM never
        // saw because it was recreated.
        val leaseRef = when (val grant = container.runLeases.acquire(instanceKey, turnId)) {
            is RunLeaseGrant.Granted -> grant.ref
            is RunLeaseGrant.Refused -> {
                AppLog.w(TAG, "send refused for instance '$instanceKey': ${grant.reason}")
                _state.update { it.copy(isStreaming = false, stopNotice = grant.reason) }
                return
            }
        }

        // The stop identity for this turn, created before any work starts so a
        // Stop can never race a half-initialised run (audit P1-05).
        val handle = RunHandle(
            turnId = turnId,
            instanceKey = instanceKey,
            projectId = projectId,
        )
        handle.lease = leaseRef
        activeRun = handle

        // LAZY + record-then-start: a main-dispatcher launch{} runs its body
        // eagerly up to the first suspension, so a Stop landing during the
        // preflight would find a coroutine already suspended in a network call
        // with no job recorded to cancel. With LAZY the job exists on the
        // handle before any body runs.
        val preflight = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // THE fix for "HTTP 404 /v1/workspaces/... workspace not found".
            // Crush reaps an unattached workspace after ~30s (MEASURED: alive at
            // 15s, gone at 30s). The id captured at bootstrap is therefore
            // normally dead before the user finishes typing, so re-attach first.
            if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
                AppLog.w(TAG, "could not re-attach workspace; re-bootstrapping")
                workspaces = null
                wsId = null
                abandonRun(handle)
                _state.update { it.copy(isStreaming = false) }
                // A deferred provider switch (P1-07) applies here instead of
                // the old-provider bootstrap - not in addition to it.
                if (!applyPendingProviderIfIdle()) bootstrap()
                return@launch
            }
            val ws = mgr.currentWorkspaceId ?: run {
                abandonRun(handle)
                _state.update { it.copy(isStreaming = false) }
                applyPendingProviderIfIdle()
                return@launch
            }

            // RECOVERY BEFORE SEND - the re-attach above may have reported
            // success while its agent/init FAILED: the engine rejects init
            // with "large model provider not configured" whenever the model
            // slots still name a provider the CURRENT config does not know
            // (device 2026-10-27: yesterday's opencode-zen slots outlived the
            // provider in crush.json, and every send died at init with no
            // visible trace). Instead of letting the prompt fail, re-seat the
            // key + both model slots + coordinator right here, using the same
            // probe-verified model bootstrap chose.
            if (_state.value.selectedModel.isNotBlank()) {
                val precheck = runCatchingNonCancellation { crushApi(p).agentInfo(ws) }.getOrNull()
                if (precheck?.isReady != true) {
                    AppLog.w(TAG, "send preflight: agent not ready, re-configuring")
                    val key = runCatchingNonCancellation {
                        container.keySession.require(secureKeys, currentProviderId())
                    }.getOrNull()
                    val providerId = Providers.resolve(_state.value.providerId).id
                    if (key != null) {
                        val healed = runCatchingNonCancellation {
                            CrushSession(crushApi(p), mgr).ensureAgentReady(
                                key,
                                providerId = providerId,
                                modelId = _state.value.selectedModel,
                                mainAgent = Providers.byId(providerId)?.mainAgent?.takeIf { it.isNotBlank() }
                            )
                        }.getOrNull()
                        if (healed?.isReady != true) {
                            AppLog.w(
                                TAG,
                                "send preflight: re-configure did not produce a ready " +
                                    "agent: ${healed?.notes?.distinct()?.take(2)?.joinToString("; ")}"
                            )
                        }
                    } else {
                        AppLog.w(TAG, "send preflight: no key in session; cannot re-configure")
                    }
                }
            }

            // REUSE the session so the conversation is a thread. Creating a
            // throwaway session per send was why there was never anything to
            // resume, list, or show in a history drawer - each turn was an
            // isolated conversation with its own auto-generated title.
            // The guard used to be `existingSessionWorkspace == ws`, which looked
            // defensive but caused the exact bug it was meant to prevent: every
            // re-attach produces a NEW workspace id, so the comparison failed
            // after roughly 30s of inactivity and a new session was minted. That
            // is why the app appeared to hold only 2-3 messages - the 3rd landed
            // in a fresh chat, the 4th in another.
            // The workspace is an ATTACHMENT HANDLE that comes and goes with the
            // reap; the session is persistent engine state. A session id we
            // already hold stays valid across a re-attach, so the only question
            // is whether we have one. If the server has genuinely lost it, the
            // send path detects "session not found" and starts a new one there.
            val existing = sessionId
            val sid = existing ?: runCatchingNonCancellation { mgr.newSession("chat").id }.getOrNull()
            if (sid == null) {
                AppLog.w(TAG, "could not obtain a session; re-bootstrapping")
                abandonRun(handle)
                if (!applyPendingProviderIfIdle()) bootstrap()
                return@launch
            }

            // Stale-view drop (2026-11-02): nothing has been posted yet, and
            // everything below - binding writes, the current-session report
            // and the prompt POST itself - belongs to the session the user
            // was on at [send()] entry. If they switched while the re-attach
            // and (possibly) session creation ran, the honest move is to stop
            // here: the prompt was for a chat the user navigated away from.
            if (sendEpoch != sessionViewEpoch) {
                AppLog.w(TAG, "send dropped: the chat view switched while the prompt was being prepared; nothing was posted")
                abandonRun(handle)
                _state.update { it.copy(isStreaming = false) }
                return@launch
            }

            wsId = ws
            sessionId = sid
            existingSessionWorkspace = ws
            // Same scoping contract as openSession: the run about to start in
            // [sid] may hit a permission ask before the stream shows anything,
            // and the ask only finds this client if the report landed first.
            reportCurrentSession(sid)
            // P3: the target is NOT frozen here any more. This preflight only
            // learned WHERE the turn would go; the POST has not happened, so a
            // Stop right now is still "nothing posted" and must not fire a
            // server cancel at a session that holds no run. streamSend freezes
            // the one immutable identity immediately before the POST.
            val stream = viewModelScope.launch(start = CoroutineStart.LAZY) {
                streamSend(text, ws, sid, mgr, p, handle, sendEpoch)
            }
            handle.streamJob = stream
            // Safety net: however the stream ends (including a throw before its
            // own try/finally), a RUNNING lease cannot outlive it. A stop's own
            // cancellation is NOT a natural end - handle.isStopped keeps the
            // lease for the container's cancel (see releaseOnUnwind).
            stream.invokeOnCompletion {
                container.runLeases.releaseOnUnwind(leaseRef, handle.isStopped)
            }
            stream.start()
        }
        handle.preflightJob = preflight
        preflight.start()
    }

    private suspend fun streamSend(
        text: String,
        ws: String,
        sid: String,
        mgr: WorkspaceManager,
        p: Int,
        handle: RunHandle,
        sendEpoch: Int
    ) {
        // FREEZE THE CAPTURE ROOT (S0/F02): everything this turn diffs -
        // before-image and after-image alike - belongs to the directory the
        // run's engine was bound to at start, not to whatever the Projects
        // surface has active when the turn ENDS.
        val frozenRoot = workspaceRoot()
        runFileRoot = frozenRoot
        // Review history (P4 v1): mark THIS scope's fly flag and retire its
        // older cards NOW, so the Review surface can refuse mid-run file
        // surgery and only ever offers that scope's latest completed turn.
        // The flag falls in this turn's finally, after collectFileChanges saw
        // the workspace settled. Other projects' cards are untouched (V2-5 D1).
        turnStartedAtMs = System.currentTimeMillis()
        container.reviewHistory.beginTurn(frozenRoot.absolutePath)
        // Fresh id per turn, owned by the handle. ChatScreen keys its
        // LazyColumn by message id, and a constant sentinel produced
        // `IllegalArgumentException: Key "streaming" was already used` once
        // sessions were reused; the handle additionally guarantees that only
        // THIS turn can update this bubble.
        val bubbleId = "streaming-${UUID.randomUUID()}"
        handle.bubbleId = bubbleId
        _state.update { st ->
            // The transcript write is VIEW-SCOPED (2026-11-02): if the user
            // switched chats while the preflight ran, this turn's rows must
            // not be appended to the chat now on screen; isStreaming must
            // stay honest and the other chat's composer must keep its text.
            // The preflight epoch guard normally drops the turn before this
            // point - this is the second fastener for any future asynchrony
            // added above it.
            if (sendEpoch != sessionViewEpoch) {
                AppLog.w(TAG, "run rows withheld: the chat view moved on; turn continues for session ${sid.take(8)}")
                st
            } else st.copy(
                input = "",
                isStreaming = true,
                activeSessionId = sid,
                messages = st.messages + ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = "user",
                    text = text
                ) + ChatMessage(
                    id = bubbleId,
                    role = "assistant",
                    text = "",
                    isStreaming = true
                )
            )
        }

        // Tell the supervisor a long request is live so hang detection cannot
        // restart the engine underneath the stream.
        engineSupervisorFor.setWorkActive(true)

        // P3: the one identity frozen for this run (mirrors the handle's own,
        // which is the authority). Everything in the finally that talks to the
        // engine uses THIS, never the mutable ViewModel fields. It also
        // replaced the old acceptedSid mirror: the accepted attempt posts to
        // exactly this identity's session.
        var runIdentity: RunIdentity? = null

        try {
            val api = crushApi(p)
            var targetWs = ws
            var targetSid = sid
            var failure: String? = null
            var accepted = false
            // A retried turn must not keep consuming the first attempt's
            // subscription, or it would read a run id that was never posted.
            var routerUsedHere = false

            // One retry, because a reaped workspace is routine rather than a
            // fault and the user's message must survive it. Two attempts max:
            // retrying more could duplicate a run that actually landed.
            // mayPost() is re-checked per attempt: a turn stopped during
            // preflight must never reach the engine, and a stop that lands
            // between attempts must not retry (audit P1-05).
            // for-loop enforces the documented two-attempt ceiling even if the
            // retry policy flag is ever enabled; a while without attempt++
            // would spin forever in that case.
            for (attempt in 0 until 2) {
                if (accepted || !handle.mayPost()) break
                val runId = UUID.randomUUID().toString()
                // A1 submission ordering: register the in-memory intent and the
                // pre-send attempt marker BEFORE any HTTP call, so an engine
                // acceptance can never leave an untracked execution. This is
                // not durable until A2; ambiguity is preserved below.
                val execution = container.executionController.onIntent(
                    ExecutionTarget(instanceKey, targetWs, targetSid),
                    runId,
                )
                // P3 (2026-12-13): ONE immutable identity, frozen exactly once
                // before the POST. Everything after this point - the durable
                // intent, the adapter declaration, the stream, cancellation,
                // history lookups and event attribution - validates against
                // this value and never against the ViewModel's mutable fields.
                val lease = handle.lease
                if (lease == null) {
                    // A turn without a container lease must not reach the engine.
                    AppLog.e(TAG, "run lease missing for turn ${handle.turnId}; nothing posted")
                    container.executionController.markTerminal(
                        execution.executionId,
                        ExecutionLifecycle.UNSENT,
                        "run_lease_missing",
                    )
                    failure = "run lease unavailable"
                    break
                }
                val identity = RunIdentity(
                    projectId = handle.projectId,
                    instanceKey = instanceKey,
                    engineGeneration = lease.engineGeneration,
                    workspaceId = targetWs,
                    sessionId = targetSid,
                    turnId = handle.turnId,
                    executionId = execution.executionId,
                    runId = runId,
                    port = p,
                )
                val identityFrozen =
                    // The engine must still be the process that acquire() saw:
                    // a restart between lease acquisition and the POST makes
                    // every frame this run would produce a stale-generation
                    // frame, so the run is not posted at all.
                    container.engineGenerationOf(instanceKey) == lease.engineGeneration &&
                        handle.freezeIdentity(identity) &&
                        container.runLeases.bindIdentity(lease, identity) &&
                        container.executionController.bindIdentity(execution.executionId, identity)
                if (!identityFrozen) {
                    // Never post a run the container cannot name. The lease is
                    // only refusable here if a stop or a restart already claimed
                    // the turn, which is exactly the case that must not reach
                    // the engine.
                    AppLog.e(
                        TAG,
                        "run identity could not be frozen for turn ${handle.turnId}; nothing posted",
                    )
                    container.executionController.markTerminal(
                        execution.executionId,
                        ExecutionLifecycle.UNSENT,
                        "identity_freeze_refused",
                    )
                    failure = "run identity unavailable"
                    break
                }
                if (!handle.mayPost()) {
                    // The stop landed between the loop guard and the freeze.
                    // Nothing has been posted and nothing will be: the local
                    // cancellation is complete, and the lease's CANCELLING (or
                    // nothing_posted) answer is the caller's.
                    container.executionController.markTerminal(
                        execution.executionId,
                        ExecutionLifecycle.UNSENT,
                        "stopped_before_post",
                    )
                    break
                }
                runIdentity = identity
                // A2 slice 1, boundary 1: the durable intent MUST exist before
                // any HTTP call. A failed write is a named failure - never a
                // send-on-belief. This generation is the DURABLE one the row
                // stores (the C1-C3 recovery contract compares it) and it is
                // the same per-engine clock the identity captured: restarting
                // another project's engine can no longer invalidate this row.
                val generation = WorkspaceManager.currentEngineGeneration(instanceKey)
                val durable = runCatchingNonCancellation {
                    container.executionStore.persistIntent(
                        executionId = execution.executionId,
                        runId = runId,
                        target = ExecutionTarget(instanceKey, targetWs, targetSid),
                        engineKeyToken = AppContainer.bindingToToken(container.activeBinding.value),
                        workspacePath = workspacePathFor(),
                        generation = generation,
                        leaseEpochMs = mgr.lastAttachedAtMs,
                    )
                }
                if (!ExecutionPersistenceGuard.committed(durable.map { 1 })) {
                    val why = "durable intent failed: ${durable.exceptionOrNull()?.message}"
                    AppLog.e(TAG, why)
                    container.executionController.markSubmitRejected(execution.executionId, why)
                    failure = why
                    break
                }
                sendCrashPointHookForTest?.invoke("AFTER_INTENT_PERSISTED")
                // Let the adapter recognize this run's real frames as CONFIRMED
                // and record this screen as an observer (detach is separate).
                // P3: the declaration carries the per-instance generation and
                // the session, so the adapter can reject a frame from another
                // engine generation or another session before it reaches the
                // controller - and the controller re-checks both.
                container.executionEventAdapter.declare(
                    instanceKey,
                    runId,
                    generation,
                    execution.executionId,
                    identityGeneration = identity.engineGeneration,
                    sessionId = identity.sessionId,
                )
                container.executionController.subscribe(execution.executionId, connectionOwnerEpoch)
                // Subscribe BEFORE prompting, on the long-lived connection when
                // it is healthy.
                // The engine dispatches a run detached, so an event can arrive
                // before the POST even returns. The old per-turn callbackFlow
                // only started reading on collection, i.e. AFTER the POST, which
                // lost early frames - a race that worsens the faster the engine
                // replies. Here registration happens first, so nothing is missed.
                // Falls back to a dedicated per-turn stream if the shared
                // connection is not up: waiting on a socket that will never
                // arrive would hang the turn, and a degraded stream beats a
                // frozen app.
                val conn = eventConnection
                val useShared = conn != null &&
                    conn.state.value == CrushConnection.State.CONNECTED &&
                    !routerUsedHere
                var sharedChannel: kotlinx.coroutines.channels.Channel<CrushEvent>? = null
                val events: kotlinx.coroutines.flow.Flow<CrushEvent> = if (useShared) {
                    val ch = eventRouter.register(runId)
                    sharedChannel = ch
                    routerUsedHere = true
                    ch.receiveAsFlow()
                } else {
                    CrushEventStream(api, gson).events(targetWs, mgr.clientId)
                }

                // MUST NOT use launch{} here. A launch creates an independent
                // coroutine, so an exception thrown by api.send() escapes the
                // surrounding try/catch and kills the process. That is exactly
                // how a 404 closed the app with no visible error.
                // A2 slice 1, boundary 1→2: record the send attempt before the
                // POST. If the marker cannot be written the POST is not made.
                val marked = runCatchingNonCancellation { container.executionStore.markSent(execution.executionId) }
                if (!ExecutionPersistenceGuard.committed(marked)) {
                    val why = marked.exceptionOrNull()?.let {
                        "durable send marker failed: ${it.message}"
                    } ?: "durable send marker refused (0 rows)"
                    AppLog.e(TAG, why)
                    container.executionController.markSubmitRejected(execution.executionId, why)
                    failure = why
                    break
                }
                sendCrashPointHookForTest?.invoke("AFTER_SENT_MARKED")
                // A4: the snapshot has its own bounded budget and completes
                // BEFORE the dedicated send budget starts. It runs off the main
                // thread so a pathological tree cannot block UI; a timeout is
                // an honest "not measured" snapshot (null), never an abort of
                // the prompt POST itself.
                val captured = SendBudget.snapshot {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        collector.captureBefore(
                            runFileRoot ?: workspaceRoot(),
                            workspaceSnapshot,
                        )
                    }
                }
                workspaceSnapshot = captured
                if (captured == null) {
                    AppLog.w(
                        TAG,
                        "pre-turn snapshot unavailable after " +
                            "${SendBudget.SNAPSHOT_TIMEOUT_MS}ms; send keeps its own budget",
                    )
                }
                _state.update { it.copy(fileChanges = null) }
                val sent = SendBudget.send {
                    runCatchingNonCancellation {
                        api.send(targetWs, AgentMessageRequest(targetSid, text, runId))
                    }
                }
                val msg = when {
                    sent == null -> "send timed out"
                    sent.isFailure -> sent.exceptionOrNull()?.message.orEmpty()
                    else -> null
                }

                if (!handle.mayPost()) {
                    // Stop claimed this turn while the POST was in flight. The
                    // result no longer matters: the engine is being asked to
                    // cancel this run and this coroutine is cancelled.
                    // Interpreting the resulting cancellation exception (the
                    // runCatching around api.send() catches it like any other
                    // failure) as a send error would rename the user's own
                    // action into a model failure. A2: the POST may already
                    // have landed, so the durable record becomes AMBIGUOUS -
                    // never auto-resend, and no false "not sent" claim.
                    val stoppedAmb = runCatchingNonCancellation {
                        container.executionStore.markAmbiguous(execution.executionId)
                    }
                    if (!ExecutionPersistenceGuard.committed(stoppedAmb)) {
                        AppLog.e(
                            TAG,
                            "durable stop-during-send ambiguity not recorded: " +
                                (stoppedAmb.exceptionOrNull()?.message ?: "0 rows"),
                        )
                    }
                    break
                }

                if (msg == null) {
                    accepted = true
                    failure = null
                    sendCrashPointHookForTest?.invoke("AFTER_POST_BEFORE_ACK")
                    // A2 remediation: the durable ack must COMMIT before the
                    // in-memory controller is allowed to claim acknowledgement.
                    // A refused (0-row) or failed write leaves an honest
                    // ambiguous outcome and never advances the phase.
                    val acked = runCatchingNonCancellation { container.executionStore.markAcked(execution.executionId) }
                    if (!ExecutionPersistenceGuard.committed(acked)) {
                        val why = acked.exceptionOrNull()?.let {
                            "durable ack failed: ${it.message}"
                        } ?: "durable ack refused (0 rows)"
                        AppLog.e(TAG, why)
                        container.executionController.markAmbiguousSend(execution.executionId, why)
                        val fallbackAmb = runCatchingNonCancellation {
                            container.executionStore.markAmbiguous(execution.executionId)
                        }
                        if (!ExecutionPersistenceGuard.committed(fallbackAmb)) {
                            AppLog.e(
                                TAG,
                                "durable fallback ambiguity not recorded: " +
                                    (fallbackAmb.exceptionOrNull()?.message ?: "0 rows"),
                            )
                        }
                        failure = why
                        break
                    }
                    sendCrashPointHookForTest?.invoke("AFTER_ACK_PERSISTED")
                    // 202 is NOT running/completed; only now advance in memory.
                    container.executionController.markSubmissionAcknowledged(execution.executionId)
                    // A confirmed frame may have beaten the durable ack; replay
                    // it now that the guard can accept it. Never manufacture ACKED.
                    container.replayConfirmedAfterAck(instanceKey, runId)
                    try {
                        awaitStream(events, runId, handle, identity, execution.executionId, generation)
                    } finally {
                        // Release the subscription either way. Completing the run
                        // closes the channel; an abandoned one must be
                        // unregistered or it leaks for the process lifetime.
                        sharedChannel?.let { eventRouter.completeRun(runId) }
                    }
                } else {
                    failure = msg
                    // A2 remediation (Finding B): no engine contract in this
                    // repo proves that a POST failure - including a 404 naming
                    // a workspace or session - happened before dispatch. HTTP
                    // status alone is not evidence of non-dispatch. Every
                    // unacknowledged POST is therefore AMBIGUOUS, never a
                    // proven rejection and never automatically re-sent.
                    container.executionController.markAmbiguousSend(execution.executionId, msg)
                    val amb = runCatchingNonCancellation {
                        container.executionStore.markAmbiguous(execution.executionId)
                    }
                    if (!ExecutionPersistenceGuard.committed(amb)) {
                        AppLog.e(
                            TAG,
                            "durable ambiguity not recorded: " +
                                (amb.exceptionOrNull()?.message ?: "0 rows"),
                        )
                    }
                    // A failed attempt must not leave a subscription behind.
                    sharedChannel?.let { eventRouter.unregister(runId, it) }
                    // A2 remediation (Finding B): a POST whose outcome is not
                    // proven is AMBIGUOUS. No engine contract in this repo
                    // establishes that a workspace/session 404 proves
                    // non-dispatch, so there is NO automatic second POST and
                    // no second execution/run identity. Pre-POST reattachment
                    // (the LAZY preflight above) remains the only safe recovery.
                    if (!ExecutionSendPolicy.mayAutoRetryAfterUnacknowledgedPost) break
                }
            }

            val err = failure
            if (err != null && !handle.isStopped) {
                updateStreaming(handle) {
                    it.copy(
                        isStreaming = false,
                        error = WorkspaceLease.explainReattach(err).take(200)
                    )
                }
                if (err.contains("workspace not found", ignoreCase = true)) {
                    AppLog.w(TAG, "workspace gone; re-bootstrapping")
                    wsId = null
                    workspaces = null
                    sessionId = null
                    existingSessionWorkspace = null
                    keyBlocked = false
                    bootstrap()
                }
            }
        } catch (_: StopStream) {
        } catch (e: CancellationException) {
            // Stop, or the view model going away - not a failure. The finally
            // below finalises this turn's bubble; without this catch the
            // generic handler would paint the cancellation as a red error
            // ("JobCancellationException...") the moment the user pressed Stop.
            throw e
        } catch (e: Exception) {
            updateStreaming(handle) {
                it.copy(isStreaming = false, error = "${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            // Release the hang detector only when this turn was NOT stopped. A
            // stopped turn keeps workActive true until stopStreaming's server
            // cancel has actually completed (audit CANCEL-01); releasing it
            // here - the moment the local job unwinds - would let hang
            // detection judge the engine idle while it is still working on the
            // run we just asked it to stop.
            // P2: the CONTAINER now owns that release for a stopped turn. The
            // lease registry clears workActive when the cancellation outcome is
            // known, so a ViewModel destroyed while the cancel is in flight
            // cannot leave the hang detector permanently disabled.
            if (!handle.isStopped) {
                container.runtimeFor(handle.instanceKey).supervisor.setWorkActive(false)
            }
            abandonRun(handle)
            // P2 (2026-12-13): a local unwind is NOT a stopped run. While the
            // server-side cancel is unresolved the UI must not flip to "done":
            // isStreaming stays claimed (so send() stays closed) and the bubble
            // keeps its live marker. [onCancellationOutcome] finalises both when
            // the outcome is known - CANCELLED or CANCELLATION_UNKNOWN.
            val cancellationPending =
                handle.lease?.let { container.runLeases.isCancelling(it) } == true
            // The turn is over in every sense: any permission or question this
            // run raised is addressed to a run that no longer exists, and once
            // the turn ends there is no one left to answer it. Clearing here
            // (P1-7) completes the prompt lifecycle; live prompts raised by a
            // STILL-RUNNING turn are re-raised by its own frames.
            if (!cancellationPending) {
                _state.update {
                    it.copy(
                        isStreaming = false,
                        pendingPermission = null,
                        pendingQuestion = null,
                        waitingNote = null,
                        ambiguousPrompt = null,
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        pendingPermission = null,
                        pendingQuestion = null,
                        waitingNote = null,
                    )
                }
            }
            // Finalise the live bubble no matter how the turn ended.
            // Only state.isStreaming used to be cleared here. The bubble's own
            // isStreaming flag was cleared by `run_complete` inside awaitStream, so
            // any turn that ended WITHOUT one - the prompt-wait ceiling, an SSE that
            // delivered nothing, an exception between the POST and the first frame -
            // left a permanent "thinking..." bubble.
            // Worse, the UI-level flag was clear, so send() accepted the next
            // message: two turns then produced two bubbles streaming at once, which
            // is exactly what a slow free model reproduces. Finalising here means
            // the bubble is honest about having ended, and empty is shown as the
            // timeout it is rather than as a reply that never arrived.
            if (!cancellationPending) {
                updateStreaming(handle) { m ->
                    m.copy(
                        isStreaming = false,
                        // Rows still RUNNING here can never produce another live
                        // signal: the turn ended by stop, idle cancel, transport
                        // death, or a quiet close. Their spinner must end with the
                        // bubble. No duration is invented - the chip requires a
                        // tool_result's engine metadata - so this marks the row
                        // finished WITHOUT claiming how long it ran (2026-11-14:
                        // part-final frames no longer complete rows).
                        tools = m.tools.map { t ->
                            if (t.isRunning) {
                                t.copy(
                                    state = ToolState.COMPLETED,
                                    finishedAt = if (t.finishedAt > 0L) {
                                        t.finishedAt
                                    } else {
                                        System.currentTimeMillis()
                                    }
                                )
                            } else {
                                t
                            }
                        },
                        // Keep whatever text arrived. An empty bubble is finalised as
                        // empty and marked, so the user is told the turn ended rather
                        // than left watching "thinking..." forever.
                        // A stopped turn is not a failed turn: "no reply received"
                        // would tell the user their model broke when they pressed
                        // Stop, so the marker is reserved for turns that ended on
                        // their own.
                        error = m.error
                            ?: if (m.text.isBlank() && !handle.isStopped) "no reply received" else null
                    )
                }
            }
            // Collect the file changes AFTER the turn, however it ended - success,
            // failure or Stop. Doing it in the success path only would mean a turn
            // that errored halfway left the user with no record of what the agent had
            // already written, which is exactly when they most want to see it.
            // Runtime, not persisted: this is what the agent did on THIS turn, so a
            // new session starts empty rather than inheriting a stale diff.
            // runSettled is in a finally so a failure while recording the card
            // cannot leave the scope's fly flag up forever (V2-5 D1).
            val reviewRoot = runFileRoot ?: workspaceRoot()
            try {
                collectFileChanges(runIdentity)
            } finally {
                container.reviewHistory.runSettled(reviewRoot.absolutePath)
            }
            // The capture root belongs to THIS run alone; drop it so the next
            // send re-freezes against the instance it starts on.
            runFileRoot = null

            // A provider switch that waited for this turn (P1-07) applies now:
            // the turn's events are done being consumed, so rebuilding the
            // workspace underneath it can no longer kill the stream mid-reply or
            // lose the measurement above. The run has already been abandoned,
            // so setProvider's own "is a turn in flight" check passes.
            applyPendingProviderIfIdle()

            // A detached sub-agent report is persisted only AFTER this turn's
            // run closed (device 2026-11-14: report 6 s after dispatch, parent
            // reply later still), so no run is registered when it arrives and
            // the event router has nowhere to deliver it. The accepted attempt
            // knows the session that holds the report; a bounded re-read is the
            // live path to it. Scheduled here, after the turn is fully settled,
            // so the refresh cannot race this turn's own finalisation.
            if (handle.dispatchedSubAgent && !handle.isStopped) {
                // P3: the refresh reads the session the run was FROZEN to, not
                // whatever the view model points at by now.
                val reportIdentity = runIdentity
                if (reportIdentity != null) scheduleLateReportRefresh(reportIdentity)
            }
        }
    }

    /**
     * The diff-capture root for the BOUND instance (S0/F02): the ACTIVE
     * project's repo directory, or the legacy workspace when no project is
     * bound. This is the same source [workspacePathFor] feeds the engine cwd
     * from, so what the engine edits and what we snapshot ALWAYS meet in one
     * directory. The shipped version returned the legacy workspace
     * unconditionally, so an imported-folder turn was captured against the
     * wrong tree and every engine-made file rendered as
     * "(unreadable, binary, or too large)" while the true folder held them.
     */
    private fun workspaceRoot(): File {
        val bound = boundProject?.repoDir
            ?: if (boundInstanceKey == null) container.activeProjectRef?.repoDir else null
        return bound ?: EnginePaths(context).workspace
    }

    /**
     * Run-frozen capture root (S0/F02 acceptance): resolved ONCE at
     * [streamSend] entry. captureBefore and collectFileChanges must measure
     * THE SAME root even if the user navigates between projects while a turn
     * is in flight - the engine's tracked-file list belongs to the cwd the
     * run started on. Cleared in the turn's finally.
     */
    @Volatile
    private var runFileRoot: File? = null

    /**
     * When the CURRENT turn's prompt was sent - the Review card's label and
     * the name of the window its revert covers. Owned by the same lifecycle
     * as [runFileRoot]: set at streamSend entry, read at collect time.
     */
    @Volatile
    private var turnStartedAtMs: Long = 0L

    /**
     * Reads the engine's tracked-file list and diffs it against the pre-turn
     * snapshot.
     *
     * Every failure path leaves [ChatUiState.fileChanges] NULL rather than
     * fabricating a diff, because a one-sided read would claim the agent wrote
     * whole files. It also means the UI cannot distinguish "no changes" from "not
     * measured" - which is why the UI says "not collected" instead of "no files
     * changed" whenever this is null.
     */
    private suspend fun collectFileChanges(runIdentity: RunIdentity? = null) {
        val snap = workspaceSnapshot ?: run {
            AppLog.w(TAG, "no pre-turn snapshot; file changes not measured")
            _state.update { it.copy(fileChanges = null) }
            recordUnmeasuredTurn(runIdentity?.sessionId ?: sessionId)
            return
        }
        // P3: once a run identity is frozen it is the ONLY source for this
        // lookup. The mutable fields may already point at another workspace or
        // session (project switch / openSession during the turn), and asking
        // them would measure files this run never touched.
        val ws = runIdentity?.workspaceId ?: wsId ?: run {
            _state.update { it.copy(fileChanges = null) }
            return
        }
        val sid = runIdentity?.sessionId ?: sessionId ?: run {
            _state.update { it.copy(fileChanges = null) }
            return
        }
        val callPort = runIdentity?.port ?: port

        val result = runCatchingNonCancellation {
            val api = crushApi(callPort ?: return@runCatchingNonCancellation null)
            val tracked = api.trackedFiles(ws, sid)
            collector.collectFull(runFileRoot ?: workspaceRoot(), tracked, snap)
        }.getOrNull()

        // The rail keeps its semantics: null is "not measured", an empty set
        // is "measured, nothing diffable".
        val set = result?.changes?.copy(sessionId = sid)
        _state.update { it.copy(fileChanges = set) }
        if (set == null) {
            AppLog.w(TAG, "file-change collection failed; not reporting changes")
        } else {
            AppLog.i(TAG, "file changes: ${set.stat()}, ${set.unreadable.size} unreadable")
        }

        // Retain the turn for the Review surface (P4 v1). BEFORE re-reading
        // would give the card images a second, later instant; both maps are
        // keyed per rendered diff path and the card copies them now, ahead of
        // the NEXT capture that replaces the workspaceSnapshot slot.
        if (result != null && set != null) {
            val root = runFileRoot ?: workspaceRoot()
            container.reviewHistory.recordTurn(
                sessionId = sid,
                startedAtMs = turnStartedAtMs,
                rootPath = root.absolutePath,
                changes = set,
                beforeTexts = result.changes.diffs.associate { it.path to snap.before(it.path) },
                afterTexts = result.afterTexts
            )
        }
    }

    /**
     * V2-5 D2: a turn with no pre-turn snapshot is "not measured", not "no
     * changes". The card is retained so Review can say which it is; there is
     * nothing to revert, so the maps stay empty.
     */
    private fun recordUnmeasuredTurn(sessionId: String?) {
        val root = runFileRoot ?: workspaceRoot()
        container.reviewHistory.recordTurn(
            sessionId = sessionId,
            startedAtMs = turnStartedAtMs,
            rootPath = root.absolutePath,
            changes = FileChangeSet(
                sessionId = sessionId,
                diffs = emptyList(),
                unreadable = emptyList(),
                snapshotUnavailable = true,
                capturedAtMs = System.currentTimeMillis(),
            ),
            beforeTexts = emptyMap(),
            afterTexts = emptyMap(),
        )
    }

    /**
     * Collects the SSE stream until this run completes.
     *
     * `run_complete` also carries the final text, which is used as a fallback:
     * replayed message frames can arrive before the text part lands, and an
     * empty assistant bubble reads as "no reply" rather than "still loading".
     *
     * TIMEOUTS (analysis §4 P0-2) - layered, all ending in a SERVER-SIDE
     * cancel:
     *
     *  - STREAM_IDLE_MS per-frame idle: the previously single
     *    withTimeoutOrNull(collect) treated the whole turn as one winner-takes-
     *    all gap, so a tool call that thought for 20 minutes (or a model that
     *    streams one token every slow minute) died at exactly 180s even though
     *    the agent was demonstrably alive. Frames now reset the idle clock via
     *    a per-receive race, so only a genuinely SILENT agent expires early.
     *  - PROMPT_WAIT_MS per parked prompt: while an ask/question dialog
     *    stands, the engine is legitimately silent - it parks ON the user's
     *    decision - so the idle race is suspended there (device 2026-10-29:
     *    the z4 ask was cancelled by its own 20s idle race exactly 20s after
     *    the dialog opened, with the turn healthy). The STREAM_TIMEOUT_MS
     *    TOTAL cap was then only able to kill the other healthy cases: a long
     *    multi-tool turn streamed past 180s, and a user reading the ask
     *    parked past it (both proven live, z6/z7); with real silence covered
     *    by idle and parked silence covered by PROMPT_WAIT_MS, the total cap
     *    had no job left and is removed. A never-answered dialog still ends
     *    the turn via the prompt ceiling - awaited server cancel first.
     *
     * Expiry is not the old silent give-up: ask the engine to cancel the run
     * first and AWAIT that POST (via the handle's frozen target, exactly like
     * StopAction.CancelOnServer in stopStreaming), and only then return.
     * streamSend's finally releases workActive, so awaiting the cancel here is
     * what keeps the hang detector honest until the engine acknowledged it
     * (CANCEL-01). On StopStream and CancellationException nothing changed.
     */
    /** A3/D3: the single live execution allowed to own a prompt on this run. */
    private fun activePromptOwners(identity: RunIdentity): List<PromptOwner> {
        val lease = container.runLeases.peek(identity.instanceKey)
        if (lease.state != RunLeaseState.RUNNING) return emptyList()
        if (lease.identity?.runId != identity.runId) return emptyList()
        return listOf(
            PromptOwner(
                sessionId = identity.sessionId,
                runId = identity.runId,
                generation = identity.engineGeneration,
                executionId = identity.executionId,
            )
        )
    }

    /** A3/X1: persist the correlated prompt's tool_call_id as read-back key. */
    private suspend fun recordPromptProvenance(identity: RunIdentity, toolCallId: String?) {
        val ref = toolCallId?.trim().orEmpty()
        if (ref.isEmpty()) return
        runCatchingNonCancellation {
            container.executionStore.recordPromptRef(
                identity.executionId,
                identity.runId,
                identity.engineGeneration,
                ref,
            )
        }.onFailure {
            AppLog.w(TAG, "prompt provenance not recorded for run=${identity.runId.take(8)}: ${it.message}")
        }
    }

    private suspend fun awaitStream(
        events: kotlinx.coroutines.flow.Flow<CrushEvent>,
        runId: String,
        handle: RunHandle,
        identity: RunIdentity,
        executionId: String? = null,
        generation: Long? = null,
    ) {
        coroutineScope {
                // The two event sources have different shapes: the shared
                // router hands over a Channel, the per-turn fallback is a
                // callbackFlow. Funneling both into ONE local channel gives the
                // frame loop a plain receiveCatching() that CAN be raced
                // against the idle deadline - receiveAsFlow() itself has no
                // "wait N seconds for the next frame" primitive, and
                // transformWhile-style tricks drop the frame raced on.
                val frames = Channel<CrushEvent>(Channel.BUFFERED)
                // Catch-all, not rethrow: when the consumer exits (stop, idled
                // out, thrown), the still-collecting feeder sees a closed or
                // cancelled channel and that is NORMAL teardown, not an error
                // to paint. The finally closes the channel so the feeder can
                // never block forever.
                val feeder = launch {
                    try {
                        events.collect { frames.send(it) }
                    } catch (e: Exception) {
                        // Teardown vs failure are distinguished: a cancelled or
                        // already-closed channel is normal shutdown (stop,
                        // consumer exit), but the flow itself failing (e.g. the
                        // SSE socket dropped mid-turn) must stay an HONEST
                        // error. Closing the channel with the cause delivers it
                        // to the consumer, which rethrows it so it is painted
                        // on the bubble exactly as the old events.collect
                        // propagated it.
                        if (!frames.isClosedForSend) frames.close(e)
                    } finally {
                        frames.close()
                    }
                }
                // While an ask/question dialog stands open the engine is
                // PARKED, not silent, so the (then-20s, now-60s) idle race
                // must not fire (z4, 2026-10-29). Parked receives race the remaining
                // PROMPT_WAIT ceiling instead, so a prompt nobody answers
                // still ends the turn with the same awaited server cancel
                // the other expiries use; answering the dialog (or any
                // stray frame) hands control back to the frame loop's
                // normal idle regime.
                suspend fun receiveWhilePromptOpen(): kotlinx.coroutines.channels.ChannelResult<CrushEvent> {
                    // SOAK DIAGNOSTIC (2026-11-01): the backgrounding soak
                    // measured the idle branch firing while a card should
                    // have held this loop OPEN. Log entry/exit here so the
                    // next run states the transition timeline directly.
                    AppLog.w(TAG, "prompt-wait: entering (run ${handle.turnId})")
                    var promptStartMs: Long? = null
                    while (true) {
                        val nowMs = clockNow()
                        val start = promptStartMs ?: nowMs.also { promptStartMs = it }
                        val remaining = PROMPT_WAIT_MS - (nowMs - start)
                        if (remaining <= 0L) {
                            if (!handle.isStopped) {
                                AppLog.w(
                                    TAG,
                                    "prompt unanswered > ${PROMPT_WAIT_MS / 60000}min " +
                                        "for run ${handle.turnId}; requesting engine cancel"
                                )
                                awaitServerCancel(handle, identity)
                            }
                            throw StopStream()
                        }
                        val waiting = withTimeoutOrNull(remaining) { frames.receiveCatching() }
                        if (waiting != null) {
                            AppLog.w(TAG, "prompt-wait: frame received; loop resumes (run ${handle.turnId})")
                            return waiting
                        }
                    }
                }
                try {
                    var foreignRunCompletes = 0
                    var silenceStartedAtMs = clockNow()
                    while (true) {
                        // A pending permission/question is NOT engine silence:
                        // in ASK mode the run parks ON the user's decision, so
                        // racing the idle deadline cancels a healthy turn
                        // exactly 20s after the dialog opens - the z4 probe
                        // died this way on 2026-10-29 ("stream idle > 20s" 20s
                        // after "permission requested") while its own dialog
                        // stood open. Parked prompts wait in
                        // [receiveWhilePromptOpen], which races the prompt
                        // ceiling instead; the frame loop relies on the
                        // per-frame idle race for everything else.
                        val waitingOnPrompt =
                            _state.value.pendingPermission != null ||
                                _state.value.pendingQuestion != null
                        // D4 (2026-12-16): one named bounded wait per tool class.
                        // A busy-but-silent bash tool is AWAITING under its
                        // class policy, not stalled at a global 240s wall.
                        val activeTool = handle.snapshotTools().lastOrNull { it.isRunning }
                        val waitClass = if (waitingOnPrompt) {
                            null
                        } else {
                            RunWaitPolicy.classify(activeTool?.name, activeTool?.args)
                        }
                        val silentForMs =
                            (clockNow() - silenceStartedAtMs).coerceAtLeast(0L)
                        val waitWindow = if (waitClass == null) {
                            STREAM_IDLE_MS
                        } else {
                            minOf(
                                RunWaitPolicy.PROBE_INTERVAL_MS,
                                (waitClass.budgetMs - silentForMs).coerceAtLeast(1L),
                            )
                        }
                        val got =
                            if (waitingOnPrompt) receiveWhilePromptOpen()
                            else withTimeoutOrNull(waitWindow) { frames.receiveCatching() }
                        if (got == null) {
                            if (!handle.isStopped) {
                                // P3: the probe addresses the FROZEN identity,
                                // never the view model's current fields.
                                val busy = probeEngineBusy(identity)
                                val elapsedMs =
                                    (clockNow() - silenceStartedAtMs)
                                        .coerceAtLeast(0L)
                                val cls = waitClass ?: RunWaitPolicy.classify(
                                    activeTool?.name, activeTool?.args
                                )
                                when (val decision = RunWaitPolicy.decide(cls, elapsedMs, busy)) {
                                    WaitDecision.KeepWaiting -> {
                                        handle.idleExtensions++
                                        val label = RunWaitPolicy.awaitingLabel(cls)
                                        AppLog.w(
                                            TAG,
                                            "stream silent ${elapsedMs / 1000}s for run " +
                                                "${handle.turnId}; engine reports busy - $label " +
                                                "(budget ${cls.budgetMs / 60_000}m)",
                                        )
                                        if (_state.value.waitingNote != label) {
                                            _state.update { it.copy(waitingNote = label) }
                                        }
                                        continue
                                    }
                                    is WaitDecision.Cancel -> {
                                        AppLog.w(
                                            TAG,
                                            "wait policy ended run ${handle.turnId}: " +
                                                "${decision.reason} after ${elapsedMs / 1000}s",
                                        )
                                        _state.update { st ->
                                            if (st.waitingNote == null) st
                                            else st.copy(waitingNote = null)
                                        }
                                        // Name the reason on the bubble itself: a
                                        // silent StopStream would be a silent end.
                                        updateStreaming(handle) { m ->
                                            m.copy(error = decision.notice)
                                        }
                                        awaitServerCancel(handle, identity)
                                    }
                                }
                            }
                            throw StopStream()
                        }
                        // Any frame restarts the silence window and ends the
                        // awaiting notice; class is recomputed on next wait.
                        silenceStartedAtMs = clockNow()
                        if (_state.value.waitingNote != null) {
                            _state.update { it.copy(waitingNote = null) }
                        }
                        // Source flow ENDED without a run_complete (per-turn
                        // stream closed): a quiet end of turn exactly like the
                        // old events.collect returning, UNLESS the flow FAILED
                        // - in which case the close carried the failure and it
                        // is rethrown so the bubble still tells the truth.
                        val failure = got.exceptionOrNull()
                        val ev = got.getOrNull()
                        if (ev == null) {
                            if (failure != null) throw failure
                            break
                        }
                        when (ev.type) {
                            CrushEvent.PayloadType.MESSAGE -> {
                                val m = gson.fromJson(ev.body, StreamMessage::class.java)
                                // W2: the per-turn stream already owns the exact
                                // execution/run/generation identity. A MESSAGE
                                // has no wire run id, so this is the ONLY safe
                                // path for a confirmed finish(error) write.
                                val finishError = m.finishError
                                if (finishError != null && executionId != null && generation != null) {
                                    val applied = runCatchingNonCancellation {
                                        container.executionStore.applyConfirmedFailure(
                                            executionId,
                                            runId,
                                            generation,
                                            finishError,
                                        )
                                    }
                                    when (val result = applied.getOrNull()) {
                                        ConfirmedApply.Applied, ConfirmedApply.AlreadyApplied -> {
                                            // A duplicate durable failure still
                                            // has to reach the in-memory view.
                                            container.executionController.markTerminal(
                                                executionId,
                                                ExecutionLifecycle.FAILED,
                                                finishError,
                                            )
                                            container.executionEventAdapter.retireRun(instanceKey, runId)
                                        }
                                        ConfirmedApply.NotApplicable -> Unit
                                        ConfirmedApply.Deferred, is ConfirmedApply.Unavailable -> {
                                            // The bubble already carries finishError;
                                            // keep it visible without claiming a
                                            // durable terminal state.
                                        }
                                        ConfirmedApply.Stale, ConfirmedApply.Conflict,
                                        ConfirmedApply.IntegrityFailure -> {
                                            val reason = "recovery:finish_error_${result.toString().lowercase()}"
                                            runCatchingNonCancellation {
                                                container.executionStore.markUnknown(executionId, reason)
                                            }
                                            container.executionController.markTerminal(
                                                executionId,
                                                ExecutionLifecycle.UNKNOWN,
                                                reason,
                                            )
                                        }
                                        null -> Unit
                                    }
                                }
                                if (m.role == "assistant") {
                                    // Crush republishes the WHOLE message, so a
                                    // single frame's tool list REPLACES itself.
                                    // Across frames it must not replace the
                                    // turn's earlier steps: the engine starts a
                                    // new assistant message per LLM step, so
                                    // step 2's first tool would erase step 1's
                                    // rows. [RunHandle.mergeTools] accumulates
                                    // by call id and stamps app-observed times.
                                    val merge = handle.mergeTools(
                                        m.toolCalls.mapNotNull(ToolActivityParser::from)
                                    )
                                    // Rail 3 needs CALL evidence, not shape
                                    // evidence: the parser logs a shape once,
                                    // which cannot prove "a second bash call
                                    // never executed". Content-free by design.
                                    merge.added.forEach { t ->
                                        if (t.name in DELEGATION_TOOLS) {
                                            handle.dispatchedSubAgent = true
                                        }
                                        AppLog.i(
                                            TAG,
                                            "tool_call observed instance=$instanceKey " +
                                                "name=${t.name} run=${handle.turnId.take(8)}"
                                        )
                                    }
                                    updateStreaming(handle) {
                                        it.copy(
                                            text = m.text.ifBlank { it.text },
                                            thinking = if (
                                                _state.value.reasoningDisplay ==
                                                ReasoningDisplay.OFF
                                            ) {
                                                ""
                                            } else {
                                                m.thinking.ifBlank { it.thinking }
                                            },
                                            tools = merge.tools.ifEmpty { it.tools },
                                            unknownText = m.unknownText,
                                            error = m.finishError ?: it.error
                                        )
                                    }
                                } else if (m.role == "tool" && m.toolResults.isNotEmpty()) {
                                    // The engine's REAL completion signal: a
                                    // role="tool" message carries the result,
                                    // its is_error flag, and the engine's own
                                    // start/end metadata. Live rows stay
                                    // RUNNING until this lands because the
                                    // assistant frame's `finished` flag is
                                    // only part-final (device finding
                                    // 2026-11-14: sleep-8 "finished" in
                                    // 274 ms, executed 2m20s later).
                                    var completedAny = false
                                    m.toolResults.forEach { r ->
                                        if (r.toolCallId.isNotBlank() &&
                                            handle.completeTool(
                                                callId = r.toolCallId,
                                                failed = r.failed,
                                                durationMs = r.durationMs,
                                                output = r.output,
                                                error = r.error,
                                            )
                                        ) {
                                            completedAny = true
                                            AppLog.i(
                                                TAG,
                                                "tool_result observed instance=$instanceKey " +
                                                    "call=${r.toolCallId.take(12)} " +
                                                    "failed=${r.failed} " +
                                                    "duration=${r.durationMs}ms " +
                                                    "outputChars=${r.output.length} " +
                                                    "errorChars=${r.error?.length ?: 0}"
                                            )
                                        }
                                    }
                                    if (completedAny) {
                                        updateStreaming(handle) {
                                            it.copy(tools = handle.snapshotTools())
                                        }
                                    }
                                } else if (m.subAgentReports.isNotEmpty()) {
                                    // v0.100.0 reports are user-role messages
                                    // with no text part. They used to be
                                    // ignored here and dropped on replay.
                                    appendReportRow(handle, m)
                                }
                            }

                            // In ASK mode the agent BLOCKS here until answered, so the
                            // request must reach the UI or the turn hangs silently. In
                            // AUTO_APPROVE the engine never emits this.
                            CrushEvent.PayloadType.PERMISSION_REQUEST -> {
                                val req = gson.fromJson(ev.body, PermissionRequest::class.java)
                                if (req.id.isNotBlank()) {
                                    val verdict = PromptIdentity.resolve(
                                        frameSessionId = req.sessionId,
                                        toolCallId = req.toolCallId,
                                        active = activePromptOwners(identity),
                                        currentGeneration = container.engineGenerationOf(identity.instanceKey),
                                    )
                                    if (verdict !is PromptVerdict.Owned) {
                                        val reason = (verdict as? PromptVerdict.Ambiguous)?.reason
                                            ?: "unowned"
                                        AppLog.w(
                                            TAG,
                                            "permission prompt AMBIGUOUS ($reason); not attached or " +
                                                "answered for run $runId",
                                        )
                                        _state.update {
                                            it.copy(
                                                ambiguousPrompt =
                                                    "An approval request could not be matched to " +
                                                    "this active run ($reason). It was not answered " +
                                                    "here; stop the run or leave it to the engine.",
                                            )
                                        }
                                    } else {
                                        recordPromptProvenance(identity, req.toolCallId)
                                        if (instanceKey == EnginePaths.CHAT_INSTANCE_KEY) {
                                            // S4 DEFENSE LAYER (Q2): Chat is
                                            // conversation-only. The spawn-time
                                            // disabled_tools list hides the built-ins
                                            // (S1-verified), so a grant request here can
                                            // only come from a surface that list cannot
                                            // see (e.g. an MCP server name). Auto-DENY -
                                            // we NEVER park an approval dialog on a
                                            // chat session - and say WHY in the
                                            // transcript: the take-this-to-Code
                                            // affordance the user asked for at
                                            // decision time.
                                            AppLog.i(
                                                TAG,
                                                "chat deny-all: ${req.toolName} auto-denied on the pool"
                                            )
                                            _state.update { st ->
                                                st.copy(
                                                    pendingPermission = req,
                                                    // P5 (§10): the small transfer hint -
                                                    // one system line per turn, not a
                                                    // fabricated assistant paragraph.
                                                    // See [turnDenialNote] for the
                                                    // render-only persistence and the
                                                    // engine-signal finding.
                                                    messages = appendDenialNote(
                                                        st.messages,
                                                        turnDenialNote(handle.turnId, req.toolName)
                                                    )
                                                )
                                            }
                                            resolvePermission(allow = false)
                                        } else {
                                            AppLog.i(
                                                TAG,
                                                "permission requested: ${req.toolName} (id=${req.id.take(8)}); pendingPermission SET for run $runId"
                                            )
                                            _state.update { it.copy(pendingPermission = req) }
                                        }
                                    }
                                } else {
                                    AppLog.w(TAG, "permission request with BLANK id dropped; pendingPermission NOT set")
                                }
                            }

                            CrushEvent.PayloadType.QUESTION_REQUEST -> {
                                // The agent is blocked on an ask-the-user question
                                // batch (analysis §4 P0-3). Strict A3 correlation:
                                // only an exact live session owner may answer it;
                                // anything else is visible ambiguous state and is
                                // never auto-answered.
                                val parsed = QuestionBatchParser.parse(ev.body)
                                val qSession = ev.body.firstText(listOf("session_id")).orEmpty()
                                val qTool = ev.body.firstText(listOf("tool_call_id")).orEmpty()
                                val verdict = PromptIdentity.resolve(
                                    frameSessionId = qSession,
                                    toolCallId = qTool,
                                    active = activePromptOwners(identity),
                                    currentGeneration = container.engineGenerationOf(identity.instanceKey),
                                )
                                if (verdict !is PromptVerdict.Owned) {
                                    val reason = (verdict as? PromptVerdict.Ambiguous)?.reason
                                        ?: "unowned"
                                    AppLog.w(
                                        TAG,
                                        "question batch AMBIGUOUS ($reason); not attached or " +
                                            "answerable for run $runId",
                                    )
                                    _state.update {
                                        it.copy(
                                            ambiguousPrompt =
                                                "The agent asked a question that could not be " +
                                                "matched to this active run ($reason). It was not " +
                                                "answered here; stop the run or leave it to the engine.",
                                        )
                                    }
                                } else {
                                    recordPromptProvenance(identity, verdict.toolCallId ?: qTool)
                                    val q = PendingQuestion(
                                        id = ev.body.firstText(QUESTION_ID_KEYS)
                                            ?: parsed?.batchId.orEmpty(),
                                        raw = ev.body,
                                        batch = parsed,
                                        sessionId = qSession,
                                        toolCallId = qTool,
                                    )
                                    AppLog.i(TAG, "question batch requested (raw ${ev.body})")
                                    _state.update {
                                        it.copy(
                                            pendingQuestion = q,
                                            questionError = null,
                                            questionOperation = null,
                                        )
                                    }
                                }
                            }

                            CrushEvent.PayloadType.RUN_COMPLETE -> {
                                val rc = gson.fromJson(ev.body, RunComplete::class.java)
                                if (rc.runId == runId) {
                                    // P2/P3: the engine's own terminal evidence
                                    // for THIS run settles a pending cancellation
                                    // without waiting for the cancel POST. Matched
                                    // on the frozen run id, so a late completion
                                    // for an older run cannot touch a newer lease.
                                    container.runLeases.onRunComplete(identity.instanceKey, runId)
                                    // STRICT MATCH (analysis §4 P2): the old
                                    // `|| rc.runId.isEmpty()` condition let an
                                    // empty/foreign run_complete finalise THIS
                                    // turn, but bubble ids are always minted as
                                    // UUIDs, so an empty id can only belong to a
                                    // run this client never posted. Count them
                                    // (bounded, not spammed) and keep waiting.
                                    // A finished run also implies its tools
                                    // finished (§4 P2 live rows): flip only
                                    // THIS bubble's RUNNING rows to COMPLETED,
                                    // never on timeout/stop, where the run did
                                    // not complete.
                                    val nowMs = clockNow()
                                    updateStreaming(handle) {
                                        it.copy(
                                            isStreaming = false,
                                            text = rc.text.ifBlank { it.text },
                                            // C18: a cancelled completion is not
                                            // a successful answer. Keep the
                                            // truthful label on the live bubble.
                                            error = if (rc.cancelled) "Cancelled" else it.error,
                                            tools = it.tools.map { t ->
                                                if (t.isRunning) {
                                                    t.copy(
                                                        state = ToolState.COMPLETED,
                                                        finishedAt = if (t.finishedAt > 0L) {
                                                            t.finishedAt
                                                        } else {
                                                            nowMs
                                                        }
                                                    )
                                                } else {
                                                    t
                                                }
                                            }
                                        )
                                    }
                                    throw StopStream()
                                } else {
                                    foreignRunCompletes++
                                    if (foreignRunCompletes <= 3) {
                                        AppLog.w(
                                            TAG,
                                            "run_complete ignored: runId='${rc.runId}' " +
                                                "while waiting for '$runId' (turn ${handle.turnId}, " +
                                                "foreign #$foreignRunCompletes)"
                                        )
                                    }
                                }
                            }

                            else -> Unit
                        }
                    }
                } finally {
                    frames.close()
                    feeder.cancel()
                    if (_state.value.waitingNote != null) {
                        _state.update { it.copy(waitingNote = null) }
                    }
                }
        }
    }

    /**
     * Asks the engine to cancel this turn's run and waits for the POST.
     *
     * Target comes ONLY from the frozen [identity]. The isStopped re-check
     * narrows (eliminates on the happy path) the race where an expiry-driven
     * cancel would fire at a NEWER run on the same session - the documented
     * reason StopAction exists at all.
     *
     * P2 (2026-12-13): an expiry is a server-side cancellation too, so its
     * outcome is recorded on the container lease instead of being forgotten:
     * a confirmed POST releases the engine hold, a failed/timeout POST
     * classifies CANCELLATION_UNKNOWN and quarantines the session. The UI is
     * told in both cases - the one thing it is never told is "stopped" on an
     * unproven outcome.
     */
    private suspend fun awaitServerCancel(handle: RunHandle, identity: RunIdentity) {
        if (handle.isStopped) return
        val lease = handle.lease ?: return
        // Proceed ONLY from RUNNING: a user Stop already owns the cancellation
        // (CANCELLING), and a settled lease must not be re-cancelled.
        if (container.runLeases.isCancelling(lease) ||
            container.runLeases.peek(lease.instanceKey).state != RunLeaseState.RUNNING
        ) {
            return
        }
        // Gate B: persist the expiry cancel intent BEFORE the POST (mirrors
        // RunLeaseRegistry.runCancellation's ordering for a user Stop).
        runCatchingNonCancellation {
            container.executionStore.markCancelling(
                identity.executionId,
                identity.runId,
                identity.engineGeneration,
                "expiry_cancel_requested",
            )
        }.onFailure {
            AppLog.w(TAG, "durable expiry cancel start not recorded: ${it.message}")
        }
        val result = try {
            runCatchingNonCancellation {
                crushApi(identity.port).cancel(identity.workspaceId, identity.sessionId)
            }
        } catch (c: CancellationException) {
            // P2 (2026-12-13): the local coroutine dying is NOT proof the server
            // cancel did not land. Classify the lease UNKNOWN (quarantines the
            // session) under NonCancellable, then propagate. Without this the
            // stream's completion handler could release a RUNNING lease and the
            // container would call the engine idle while a cancel was in flight.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                container.runLeases.markCancellationUnconfirmed(lease, "expiry_cancel_aborted")
                runCatchingNonCancellation {
                    container.executionStore.markCancelUnknown(
                        identity.executionId,
                        identity.runId,
                        identity.engineGeneration,
                        "expiry_cancel_aborted",
                    )
                }
            }
            throw c
        }
        if (result.isSuccess) {
            // Option (c) applied to the expiry clock: a 2xx only means the
            // engine accepted the cancel. Only the engine's own per-session
            // idle proof may settle this as CANCELLED.
            val idle = container.runLeases.confirmRunFinishedForExpiry(identity)
            if (idle) {
                container.runLeases.markServerCancelConfirmed(lease, "cancel_confirmed_idle")
                runCatchingNonCancellation {
                    container.executionStore.markCancelConfirmed(
                        identity.executionId,
                        identity.runId,
                        identity.engineGeneration,
                        "cancel_confirmed_idle",
                    )
                }
            } else {
                container.runLeases.markCancellationUnconfirmed(
                    lease,
                    "cancel_accepted_but_busy",
                )
                runCatchingNonCancellation {
                    container.executionStore.markCancelUnknown(
                        identity.executionId,
                        identity.runId,
                        identity.engineGeneration,
                        "cancel_accepted_but_busy",
                    )
                }
                _state.update { it.copy(stopNotice = UNCONFIRMED_STOP_NOTICE) }
            }
        } else {
            AppLog.w(
                TAG,
                "expiry cancel not confirmed for ${identity.sessionId}: " +
                    "${result.exceptionOrNull()?.message}",
            )
            container.runLeases.markCancellationUnconfirmed(lease, "expiry_cancel_failed")
            runCatchingNonCancellation {
                container.executionStore.markCancelUnknown(
                    identity.executionId,
                    identity.runId,
                    identity.engineGeneration,
                    "expiry_cancel_failed",
                )
            }
            _state.update { it.copy(stopNotice = UNCONFIRMED_STOP_NOTICE) }
        }
    }

    /**
     * Updates the live assistant bubble owned by [handle]'s turn.
     *
     * The bubble id lives on the handle, so a turn can only ever touch its own
     * row. The previous single mutable `streamingId` meant the sole way to
     * identify "the" in-flight bubble was global mutable state, which is how a
     * stop finishing late could finalise a bubble it never owned (audit P1-05).
     */
    private fun updateStreaming(handle: RunHandle, transform: (ChatMessage) -> ChatMessage) {
        val target = handle.bubbleId
        _state.update { st ->
            st.copy(
                messages = st.messages.map { m ->
                    if (target != null && m.id == target) transform(m) else m
                }
            )
        }
    }

    /**
     * Appends (or refreshes) one detached sub-agent report row.
     *
     * Reports precede the assistant message they feed, so when this turn's
     * streaming bubble is already on screen the report is inserted ABOVE it -
     * appending would draw the result below the reply that used it. Keyed by
     * the engine message id so a republish updates in place.
     */
    private fun appendReportRow(handle: RunHandle, m: StreamMessage) {
        val rowId = "live-report-${m.id.ifBlank { handle.turnId }}"
        val reports = m.subAgentReports
        _state.update { st ->
            val existing = st.messages.indexOfFirst { it.id == rowId }
            if (existing >= 0) {
                val next = st.messages.toMutableList()
                next[existing] = next[existing].copy(reports = reports)
                st.copy(messages = next)
            } else {
                val row = ChatMessage(
                    id = rowId,
                    role = "user",
                    text = m.text,
                    reports = reports
                )
                val bubble = handle.bubbleId?.let { id ->
                    st.messages.indexOfFirst { it.id == id }
                } ?: -1
                val next = st.messages.toMutableList()
                if (bubble >= 0) next.add(bubble, row) else next.add(row)
                st.copy(messages = next)
            }
        }
    }

    /**
     * Bounded post-turn refresh for detached sub-agent reports.
     *
     * WHY THE LIVE STREAM CANNOT DO THIS: the dispatching turn's run ends at
     * its own `run_complete` (`end_turn`) while the sub-agent keeps running.
     * The engine then persists the report and the primary agent's wake reply
     * as ordinary session messages, but publishes them under no run this
     * client registered - the router only forwards to registered run ids, so
     * they are dropped. Reopening the session re-reads it and renders them;
     * this performs the same read a few times so a reopen is not required.
     *
     * Bounded on purpose (15 polls, ~5 minutes): a sub-agent that never
     * reports must leave nothing polling. Every iteration re-checks the three
     * things that make the transcript someone else's to write - bound engine,
     * active session, and a run in flight - and the state write re-checks
     * them plus "the transcript did not change since this fetch began", so a
     * brand-new turn's rows can never be replaced by a stale replay.
     */
    private fun scheduleLateReportRefresh(runIdentity: RunIdentity) {
        val boundKey = instanceKey
        val sid = runIdentity.sessionId
        val port = runIdentity.port
        viewModelScope.launch {
            repeat(LATE_REPORT_POLLS) { attempt ->
                delay(
                    if (attempt == 0) LATE_REPORT_FIRST_DELAY_MS else LATE_REPORT_POLL_MS
                )
                if (instanceKey != boundKey) return@launch
                // P3: the engine generation this refresh was scheduled for must
                // still be the running one; a restarted engine cannot answer for
                // the old session, and reading it would be a foreign lookup.
                if (container.engineGenerationOf(boundKey) != runIdentity.engineGeneration) {
                    return@launch
                }
                val st = _state.value
                if (st.activeSessionId != sid || st.isStreaming || activeRun != null) {
                    return@repeat
                }
                val mgr = workspaces ?: return@launch
                // The workspace is an attachment handle that reaps (~30 s) even
                // though the session persists under the project's cwd, so every
                // poll re-attaches first - the same contract as openSession.
                if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
                    return@repeat
                }
                val ws = mgr.currentWorkspaceId ?: return@repeat
                val history = runCatchingNonCancellation { crushApi(port).messages(ws, sid) }
                    .onFailure { AppLog.w(TAG, "late report refresh failed: ${it.message}") }
                    .getOrNull() ?: return@repeat
                val replayed = applyToolResultRows(
                    history.mapNotNull { m ->
                        replayRow(
                            m,
                            keepReasoning = _state.value.reasoningDisplay != ReasoningDisplay.OFF
                        )
                    },
                    history,
                )
                if (!lateReportRefreshDue(st.messages, replayed)) return@repeat
                AppLog.i(
                    TAG,
                    "late sub-agent report due for session ${sid.take(8)}; replaying transcript"
                )
                _state.update { cur ->
                    if (cur.activeSessionId == sid &&
                        !cur.isStreaming &&
                        activeRun == null &&
                        cur.messages == st.messages
                    ) {
                        cur.copy(messages = replayed)
                    } else {
                        cur
                    }
                }
            }
        }
    }

    /**
     * Stops the in-flight run.
     *
     * CANCELLATION IS SERVER-SIDE FIRST (audit CANCEL-01).
     *
     * This previously cancelled only the local collection job. The engine kept
     * generating tokens, could keep executing tools, and kept mutating the
     * persisted session - so the UI said "stopped" while the agent was still
     * working. It also cleared workActive immediately, which let the hang
     * detector judge the engine idle and restart it mid-run.
     *
     * P2 (2026-12-13) - THE ORDER WAS STILL WRONG: this method called
     * `abandonRun(handle)` (clearing the container's in-flight marker) BEFORE
     * the cancel POST, and ran the POST in `viewModelScope`, so a destroyed
     * ViewModel cancelled the cancel itself. Now the container's lease is the
     * authority:
     *
     *   RUNNING -> CANCELLING   here, synchronously; the key stays held
     *   CANCELLING -> CANCELLED / CANCELLATION_UNKNOWN  by the registry's own
     *                           coroutine (or the engine's run_complete)
     *
     * `abandonRun` is deliberately NOT called in the cancel branch, and the
     * UI is finalised from [onCancellationOutcome], never from the local
     * unwind. A stop during preflight still suppresses the POST instead of
     * firing a cancel at a run that does not exist (audit P1-05).
     */
    fun stopStreaming() {
        // Everything Stop needs comes from the handle for THIS turn (audit
        // P1-05): the jobs to cancel, and the frozen identity to tell the
        // engine about. Reading the view model's fields here is what made Stop
        // cancel the wrong run during preflight.
        val handle = activeRun
        if (handle == null) {
            AppLog.w(TAG, "stop tapped with no active run; nothing to cancel")
            return
        }
        AppLog.i(
            TAG,
            "stop tapped run=${handle.turnId.take(8)} " +
                "lease=${handle.lease?.leaseId?.take(8)}"
        )

        when (val action = handle.stop()) {
            StopAction.AlreadyStopped -> return

            StopAction.NothingPosted -> {
                // Preflight window: nothing was posted, no bubble exists, and
                // mayPost() keeps it that way. Local cancellation is complete -
                // and the lease records that as an explicit outcome rather than
                // a silently vanished turn.
                handle.lease?.let { container.runLeases.cancelNothingPosted(it) }
                abandonRun(handle)
                container.runtimeFor(handle.instanceKey).supervisor.setWorkActive(false)
                // A prompt raised during preflight belongs to a run that was
                // never posted and can never be answered; retire it (P1-7).
                _state.update {
                    it.copy(pendingPermission = null, pendingQuestion = null)
                }
                finalizeStoppedRun(handle, requestConfirmed = true)
            }

            is StopAction.CancelOnServer -> {
                val lease = handle.lease
                if (lease == null) {
                    // A frozen identity with no container lease cannot happen
                    // in the wired app. Fail closed: never claim stopped.
                    AppLog.e(TAG, "stop: frozen identity without a run lease")
                    finalizeStoppedRun(handle, requestConfirmed = false)
                    return
                }
                // Register the pending handle and the interim notice BEFORE
                // asking the container to cancel. The cancel coroutine runs on
                // Main.immediate, and a cancel that fails with no suspension
                // point settles and emits its outcome INLINE inside
                // requestCancellation (measured 2026-12-15 with the debug
                // cancel-fail fault). onCancellationOutcome must see this
                // handle, and the interim "Stopping..." notice must not
                // overwrite the final notice afterwards.
                pendingCancellation = handle
                // The answer to this prompt can no longer be consumed by the
                // stream being stopped here; retire it now (P1-7) rather than
                // leaving a dialog pointed at a run about to die. The cancel
                // MAY fail, which is a stop-confirmation problem - it does not
                // make the prompt answerable again.
                _state.update {
                    it.copy(
                        pendingPermission = null,
                        pendingQuestion = null,
                        // Honest while the outcome is unknown: not "stopped".
                        stopNotice = "Stopping the agent...",
                    )
                }
                // The container owns the POST (its scope outlives this VM) and
                // keeps the engine held until the outcome is known.
                val started = container.runLeases.requestCancellation(lease)
                if (!started) {
                    // Duplicate Stop, or a newer event already settled it.
                    // Adopt the known outcome; never fire a second cancel.
                    if (pendingCancellation === handle) pendingCancellation = null
                    val known = container.runLeases.peek(lease.instanceKey)
                    finalizeStoppedRun(
                        handle,
                        requestConfirmed = known.state == RunLeaseState.CANCELLED,
                    )
                    return
                }
                // Deliberately NO abandonRun here: the lease is CANCELLING and
                // must stay held. The identity in [action] is the frozen target
                // the container cancels; nothing below re-reads VM fields.
                AppLog.i(
                    TAG,
                    "stop requested run=${action.identity.runId.take(8)} " +
                        "session=${action.identity.sessionId.take(8)}",
                )
            }
        }
    }

    /**
     * The container's answer to a stop this screen requested.
     *
     * The write is guarded by lease id: a result for another screen's run, or
     * one that arrived after the ViewModel was recreated, can never finalise a
     * bubble it does not own. When the screen has no handle (recreation) the
     * notice is still corrected, so the next render never keeps saying
     * "stopping" after the outcome is known.
     */
    private fun onCancellationOutcome(outcome: CancellationOutcome) {
        val handle = pendingCancellation
        if (handle != null && handle.lease?.leaseId == outcome.leaseId) {
            pendingCancellation = null
            finalizeStoppedRun(
                handle,
                requestConfirmed = outcome.state == RunLeaseState.CANCELLED,
            )
            // A provider switch that was waiting on this cancellation can now
            // apply: the run's identity is settled, so its teardown is safe.
            applyPendingProviderIfIdle()
            return
        }
        if (outcome.instanceKey != instanceKey) return
        // No handle on this screen (recreated mid-cancellation): only the
        // notice applies - there is no bubble of ours to finalise.
        _state.update {
            it.copy(
                stopNotice = when (outcome.state) {
                    RunLeaseState.CANCELLED -> null
                    else -> UNCONFIRMED_STOP_NOTICE
                }
            )
        }
        applyPendingProviderIfIdle()
    }

    /**
     * Adopts a container-level cancellation this VM never witnessed (it was
     * created after the stop). Called on every binding change, so the screen
     * can never silently look idle while the engine is still stopping.
     */
    private fun adoptLeaseState(key: String) {
        val lease = container.runLeases.peek(key)
        val notice = when {
            lease.state == RunLeaseState.CANCELLING ->
                "A previous turn on this agent is still stopping."
            lease.state == RunLeaseState.CANCELLATION_UNKNOWN &&
                lease.identity?.let {
                    container.runLeases.isSessionQuarantined(key, it.sessionId)
                } == true ->
                "The previous turn may still be running on this agent. " +
                    "Start a new chat to continue here."
            else -> return
        }
        AppLog.i(TAG, "adopted container lease state ${lease.state} for instance '$key'")
        _state.update { it.copy(stopNotice = notice) }
    }

    /**
     * P2 fail-closed gate for anything that would reuse, replace or delete the
     * session a run was posted into while its cancellation is unresolved.
     *
     * @return true when the caller may proceed.
     */
    private fun sessionChangeAllowed(action: String): Boolean {
        if (!container.runLeases.hasUnresolvedCancellation(instanceKey)) return true
        AppLog.w(
            TAG,
            "$action refused: cancellation unresolved on instance '$instanceKey'",
        )
        _state.update {
            it.copy(stopNotice = "Please wait - the previous turn is still being stopped.")
        }
        return false
    }

    private fun finalizeStoppedRun(handle: RunHandle, requestConfirmed: Boolean) {
        AppLog.i(
            TAG,
            "finalize stopped run=${handle.turnId.take(8)} " +
                "confirmed=$requestConfirmed"
        )
        val bubble = handle.bubbleId
        _state.update { st ->
            st.copy(
                isStreaming = false,
                // Only the bubble THIS run owned. The old finaliser cleared the
                // streaming flag on every streaming row, so a stop finishing late
                // could flip a newer turn's bubble to "done" mid-stream.
                messages = st.messages.map { m ->
                    if (bubble != null && m.id == bubble && m.isStreaming) {
                        m.copy(isStreaming = false)
                    } else {
                        m
                    }
                },
                // Do not assert the agent has stopped when we could not tell the
                // server to. The user is told the truth either way.
                stopNotice = if (requestConfirmed) null else UNCONFIRMED_STOP_NOTICE
            )
        }
    }

    private fun updateAssistant(id: String, transform: (ChatMessage) -> ChatMessage) {
        _state.update { st ->
            st.copy(messages = st.messages.map { m -> if (m.id == id) transform(m) else m })
        }
    }

    private class StopStream : RuntimeException(null, null, false, false)

    class Factory(
        private val context: Context,
        private val container: AppContainer,
        private val instanceKey: String? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(context.applicationContext, container, instanceKey) as T
    }

    private companion object {
        const val TAG = "ChatViewModel"
        const val SEND_TIMEOUT_MS = SendBudget.SEND_TIMEOUT_MS

        /** A3/X1: bound for the lost-ack history read-back fetch. */
        const val QUESTION_READBACK_TIMEOUT_MS = 5_000L

        /**
         * P2: the only wording allowed after a cancellation whose server-side
         * outcome is unknown. Never "stopped": the engine may still be working.
         */
        const val UNCONFIRMED_STOP_NOTICE =
            "Stop requested. The agent may still be finishing."

        /**
         * Per-frame idle deadline (analysis §4 P0-2). A single
         * withTimeoutOrNull(collect) around the whole collect treated ANY hung
         * moment as the whole budget: a turn that streamed steadily died at
         * exactly 180s, and a silent-but-alive agent wasted the window. Idle
         * resets on every received frame, so only a genuinely SILENT agent
         * expires early.
         *
         * 60s (2026-11-10, the D+F drive's obs-1 specimen #3): at 20s the
         * watchdog killed a LIVE turn exactly 20s after the owner granted its
         * last ask (07:23:27 grant ok -> 07:23:47 "stream idle > 20s ...
         * requesting engine cancel", file scan +0 -0 / 2 unreadable) - the
         * post-grant resume executes tools server-side WITHOUT SSE frames for
         * >20s, and the parked-prompt loop hands back to the frame race at
         * exactly that silent moment. The grant was proof of life; the race
         * read it as silence. Three specimens now share the signature (the
         * 2026-10-29 z4 ask was #1). 60s still covers the intended catch - a
         * genuinely dead socket goes quiet for good - while the workspace's
         * own ~30s reap window remains the earlier, honest terminator for
         * engine-side corpses. The 2026-11-10 follow-up shipped 2026-11-13:
         * on idle expiry the frame loop now probes [CrushApi.agentInfo] and
         * extends a run the engine reports busy, up to
         * [IDLE_EXTENSIONS_MAX] extra windows, before cancelling.
         */
        const val STREAM_IDLE_MS = 60_000L

        /**
         * Extra idle windows a BUSY engine earns before the watchdog wins.
         *
         * Three windows (180s) covers a slow provider first token / long
         * server-side tool phase without letting a wedged-busy run hang
         * forever. Extensions are per turn and reset with the handle.
         */
        const val IDLE_EXTENSIONS_MAX = 3

        /**
         * Bounded post-turn detached-report refresh (2026-11-14 device
         * finding): the report landed ~6 s after `agent_dispatch` but after the
         * turn's own stream had closed, so the open transcript stayed on
         * "waiting for its report" until a reopen. First look at 10 s, then
         * every 20 s for 15 polls (~5 minutes) - long enough for a slow
         * sub-agent, short enough that a lost report leaves nothing polling.
         */
        const val LATE_REPORT_FIRST_DELAY_MS = 10_000L
        const val LATE_REPORT_POLL_MS = 20_000L
        const val LATE_REPORT_POLLS = 15

        /**
         * Ceiling for ONE parked prompt - the ask/question dialog the user is
         * still reading. Replaces the old STREAM_TIMEOUT_MS total (180s),
         * which device evidence (z4/z6/z7, 2026-10-29) showed can only ever
         * kill the healthy cases: parked-past-it ask reading, and a fast-
         * but-long multi-tool turn. Real silence is the idle deadline's job;
         * parked silence is this ceiling's job, so the total cap is gone. 10
         * minutes is a product default, recorded as decision item 8 in
         * docs/decisions-open.md.
         */
        const val PROMPT_WAIT_MS = 600_000L

    }
}

/**
 * A New chat intent is bound to the instance that requested it. Only a
 * bootstrap that lands on that same instance may consume it and mint; a boot
 * for another instance leaves the intent alone, so a switch that overtakes the
 * request cannot create a chat in the wrong workspace.
 */
internal fun consumesPendingNewChat(pendingKey: String?, instanceKey: String): Boolean =
    pendingKey != null && pendingKey == instanceKey

