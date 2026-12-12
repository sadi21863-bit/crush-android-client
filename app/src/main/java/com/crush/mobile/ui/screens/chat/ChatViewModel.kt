package com.crush.mobile.ui.screens.chat

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.crush.mobile.debug.FaultHooks
import com.crush.mobile.execution.ConfirmedApply
import com.crush.mobile.execution.EventConnectionPort
import com.crush.mobile.execution.ExecutionLifecycle
import com.crush.mobile.execution.ExecutionPersistenceGuard
import com.crush.mobile.execution.ExecutionSendPolicy
import com.crush.mobile.execution.ExecutionTarget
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
import com.crush.mobile.domain.file.ProjectTreeFingerprint
import com.crush.mobile.domain.provider.Provider
import com.crush.mobile.domain.provider.Providers
import com.crush.mobile.domain.file.FileChangeSet
import com.crush.mobile.domain.file.WorkspaceSnapshotter
import com.crush.mobile.data.crush.SetModelRequest
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.data.crush.WorkspaceLease
import com.crush.mobile.data.crush.PermissionPolicyException
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.data.handoff.HandoffDao
import com.crush.mobile.data.handoff.HandoffEntity
import com.crush.mobile.data.local.SecureKeyStore
import com.crush.mobile.data.project.PendingProjectTrust
import com.crush.mobile.data.project.TrustVerdict
import com.crush.mobile.di.AppContainer
import com.crush.mobile.domain.handoff.HandoffPackage
import com.crush.mobile.domain.handoff.HandoffPackageDraft
import com.crush.mobile.domain.handoff.RedactionVerdict
import com.crush.mobile.domain.handoff.firstPrompt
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

    // ------------------------------------------------------------------
    // P6 Batch C - the Chat->Code handoff consent surface.
    // ------------------------------------------------------------------

    /**
     * Non-null while the consent sheet is open. Carries the Batch B prefill
     * product (the summary the composer initialises from plus the source
     * provenance the first turn renders) and, when present, the untouched
     * Draft row the current-draft lookup re-opened. The sheet itself holds
     * no state - see HandoffConsentSheet.
     */
    val handoffSheet: HandoffSheetState? = null,

    /**
     * The destination picker's rows: a read-only view of the Room projects
     * table (plan Batch D (d1) - the row's stable UUID is the only thing
     * Confirm ever writes). Loaded when the sheet opens; refreshable.
     */
    val handoffProjects: List<ProjectRef> = emptyList(),

    /**
     * The handoff flow's honest one-liner (consent refusal, a failed
     * dispatch that leaves the row APPROVED and resumable, unavailable
     * stores). Shown through the same snackbar channel deleteError and
     * stopNotice use; null means nothing to say.
     */
    val handoffNotice: String? = null,

    /**
     * The replay-surviving resume affordance (the D+F drive's UX
     * enhancement): when the ACTIVE chat's newest handoff row is
     * DISPATCHED and the view is NOT the target Code session, the bar
     * shows "Handed off to X - Continue in Code" - built FROM THE ROW
     * (the table truth), never from the ephemeral dispatch note. Cleared
     * whenever the active session changes ([refreshHandoffResumeHint]).
     */
    val handoffResumeHint: HandoffResumeHint? = null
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
    private val container: AppContainer
) : ViewModel() {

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
    private fun crushApi(port: Int, key: String = instanceKey): CrushApi =
        CrushApi(port, socketPath = EngineSockets.socketPath(context, key))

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
    private var instanceKey: String = ""

    /** The workspace cwd handed to the engine for THIS instance. */
    private fun workspacePathFor(): String {
        val ref = container.activeProjectRef
        return ref?.repoDir?.absolutePath ?: File(context.filesDir, "workspace").absolutePath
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
        // A new attempt invalidates any previous refusal reason.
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
            is ChatAction.UsePlanInCode -> openHandoffSheet(action.messageIndex)

            ChatAction.DiscardHandoff -> discardHandoff()
            ChatAction.CloseHandoffSheet -> closeHandoffSheet()

            // Host-owned and permission actions returned above. Kept explicit
            // so the compiler still enforces exhaustiveness if the sealed set
            // grows later.
            ChatAction.OpenReview,
            ChatAction.OpenDiagnostics,
            is ChatAction.ConfirmHandoff,
            ChatAction.OpenHandoffInCode,
            is ChatAction.GrantHandoffTrust,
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
     * send() before any work starts and is immutable identity for that turn.
     */
    @Volatile
    private var activeRun: RunHandle? = null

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
     * The one-shot model preference the NEXT bootstrap init honors first
     * in its probe shortlist, consumed exactly once. Its only setters are
     * the handoff dispatch and the jump (the source chat's stamped model -
     * the 2026-11-09 drive's obs-6 fix: the pool's default probe claimed
     * every fresh attach with claude-haiku-5-5, and haiku failed to
     * reply). The persisted AppSettings slot (readSelectedModel) stays
     * the standing preference everywhere else.
     */
    private var handoffPreferredModel: String? = null

    /** Drops [handle] as the active run if it still is one; safe either way. */
    private fun abandonRun(handle: RunHandle) {
        if (activeRun === handle) {
            activeRun = null
            // Use the run's own frozen key: a project switch retargets the
            // ViewModel field, not the run that is being abandoned.
            container.reportRunInFlight(handle.instanceKey, false)
        }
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
        if (activeRun != null) return false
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
    private var bindGeneration: Long = WorkspaceManager.currentEngineGeneration()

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
    fun observeProviderChanges() {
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
        //
        // P4 recovery (2026-12-12): the port check ALONE is blind here. Every
        // Crush run reports the sentinel port 1, so a supervisor restart
        // produces a Running state identical to the dead one and this branch
        // never fired - the app kept addressing a workspace the new process had
        // not created (measured 2/2 after engine kills: HTTP 409 "client not
        // attached" and a UI wedged on "Starting the agent..." until a cold
        // restart). The engine GENERATION, bumped on every successful start,
        // distinguishes the runs; EngineRebind keeps the decision pure/testable.
        val generation = WorkspaceManager.currentEngineGeneration()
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
        if (key == instanceKey) return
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
        bindGeneration = WorkspaceManager.currentEngineGeneration()
        // Run-in-flight reporting moved WITH the stop to the container
        // (reportRunInFlight + setActiveProject, 2026-11-04): the ViewModel
        // is scoped to the nav back-stack entry, so its knowledge of the
        // outgoing key cannot be trusted to survive a projects<->chat round
        // trip - measured on device: the stop branch never fired from here,
        // and the project engine outlived the switch. This method keeps the
        // re-targeting only.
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
            )
        }
        // Re-drive the target instance immediately: if it is already Running
        // (a previously-opened project, or the kept-warm legacy engine), no
        // later state TRANSITION will announce it.
        bindEngine(container.runtimeFor(key).supervisor.state.value)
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
        //
        // Read from PERSISTED settings, not from in-memory state, because Settings
        // is a different screen with its own ViewModel and the user can change the
        // provider there while this one still holds the old value.
        //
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
        //
        // Seven call sites used to pass the literal "opencode-zen". Resolving it
        // here means the key, the model slots, the price lookup and the agent init
        // can never disagree about which provider they are configuring - which is
        // the failure mode when a provider is changed in only some of them: Zen
        // prices read for one provider while the model is set on another, and
        // nothing complains.
        //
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
            //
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
        //
        // ORDER IS THE WHOLE FIX HERE. Crush reaps an unattached workspace after
        // roughly 30 seconds. Model discovery (provider prices, the Zen
        // catalogue, then up to 24 one-token probes to find one that actually
        // answers) routinely takes longer than that. Discovering the model FIRST
        // therefore let the workspace die mid-bootstrap, and every subsequent
        // agent call 404'd with "workspace not found" - a wall of errors that
        // reads like a broken install rather than an expired workspace.
        //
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
        //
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
        //
        // Without this the shortlist had no free-first ordering and fell back to
        // raw catalogue order, which begins with paid Claude models. Measured on
        // device: the probe gave up after 8 (probed=8 denied=8) while the one
        // model the key CAN call, space-bunny-free, sits at position 78 of 86.
        // So the fix is not a bigger probe budget - it is knowing which models
        // are free, which is exactly what this supplies.
        //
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
        //
        // 2026-11-09 fix (the D+F drive's obs 6, user-reported as "the model
        // changes back to haiku... and it failed to reply"): the shortlist
        // never consulted the user's PERSISTED selection (the AppSettings
        // slot setModel writes) or the handoff's stamped model, so every
        // fresh instance (new chat, handoff attach, unlock re-bind) probed
        // the registry's static preferred list first and landed on whatever
        // answered first - lately claude-haiku-5-5 - regardless of whether
        // it could actually serve a turn. The persisted slot - and, for a
        // handoff, the stamped id ahead of it - now leads the shortlist,
        // while the probe keeps deciding: firstWorking stays fail-safe when
        // a preferred head is dead.
        val persistedModel = runCatchingNonCancellation {
            container.settingsRepository.settings.first().selectedModel
        }
            .onFailure { AppLog.w(TAG, "persisted model read failed: ${it.message}") }
            .getOrNull()
            ?.trim()
            .takeIf { !it.isNullOrEmpty() }
        val preferredHead = handoffPreferredModel ?: persistedModel
        handoffPreferredModel = null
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
        // The activity decided the session; the affordance follows the table
        // (the drive's UX enhancement - the cold-boot mint path nothing else
        // refreshes).
        refreshHandoffResumeHint()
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
        val current = eventConnection
        if (current != null && identity == connectionIdentity) {
            container.executionEventAdapter.ensureAttached(instanceKey, ws, clientId)
            return
        }
        AppLog.i(
            TAG,
            "event transport identity change -> ${CrushConnection.scrubbedPath(identity)}; rebuilding connection"
        )
        // A1: the process-scoped adapter now owns the CrushConnection and
        // CrushEventRouter. The VM keeps references only for per-turn
        // register/complete/unregister; it no longer constructs or stops them.
        val adapter = container.executionEventAdapter
        adapter.close(instanceKey)
        val sseBase = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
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
    }

    override fun onCleared() {
        AppLog.i(TAG, "A1 onCleared: detach only; process transport stays")
        // A1: leaving a screen only detaches observation. The controller keeps
        // the execution; no cancel, no engine stop, no prompt discard, and
        // NO registry revoke: revoke stops the process-owned reader, and the
        // registry's epoch-checked attach already supersedes stale observers.
        container.executionController.unsubscribeOwner(connectionOwnerEpoch)
        registeredConnectionKey = null
    }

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

        // Batch G: a cold-boot DISPATCHED trace publishes its target session
        // BEFORE the binding lands; claim it here when this workspace really
        // has it (a listing mismatch = the wrong instance's bootstrap - leave
        // the intent for the right one). This is the deterministic resume the
        // restart proof needs, never "last-with-content".
        val pendingOpen = container.pendingOpenSession.value
        if (pendingOpen != null) {
            val match = list.firstOrNull { it.id == pendingOpen }
            if (match != null) {
                container.clearPendingOpenSession()
                AppLog.i(TAG, "resuming session ${match.id} (${match.messageCount} msgs; the handoff trace's target)")
                return match.id
            }
            AppLog.w(TAG, "pending handoff session $pendingOpen not in this workspace's listing; using last-with-content")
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
            runInFlight = activeRun != null,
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
        //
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
            val replayed = history.mapNotNull { m ->
                replayRow(
                    m,
                    keepReasoning = _state.value.reasoningDisplay != ReasoningDisplay.OFF
                )
            }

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
            //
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
            //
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
            // The activity decided the session; the resume affordance follows
            // the table (the drive's UX enhancement).
            refreshHandoffResumeHint()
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
        container.setActiveProject(null)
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
                handoffResumeHint = null
            )
        }
    }

    /** Starts a fresh thread, leaving history intact and reachable. */
    fun newThread() {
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
            //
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
            // A fresh thread is empty by definition; refresh anyway so a
            // stale hint from the previous session cannot survive the switch.
            refreshHandoffResumeHint()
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
        val mgr = workspaces ?: return
        val p = port ?: return
        viewModelScope.launch {
            // Clear any previous failure banner at the start of a new attempt.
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
                        val sent = runCatchingNonCancellation { crushApi(portNow).answerQuestions(ws, payload) }
                            .onFailure {
                                AppLog.w(TAG, "question answer failed: ${it.message}; dialog kept open")
                            }
                            .isSuccess
                        if (!sent) {
                            "Could not send the answer. The question is still open."
                        } else {
                            // R37 C6: the POST resolved, but the ack is not
                            // recorded yet. A debug-armed hook can crash here.
                            FaultHooks.afterQuestionAnswerPost()
                            AppLog.i(
                                TAG,
                                "question batch ${batch.batchId.take(12)} answered " +
                                    "(${answers.size} responses)"
                            )
                            null
                        }
                    }
                },
            )
        }
    }

    // ==================================================================
    // P6 Batch C - the Chat->Code handoff (consent sheet + dispatch
    // route), build plan `build-plan-handoff-p6-2026-11-08` §Batch C/D/E.
    //
    // STATE MAPPING (decide-and-document):
    // - Cancel (silent) maps to "never inserted": the sheet writes no row
    //   before Confirm, so a pre-approval cancel UNDOES NOTHING - no
    //   abandon() runs. The plan's Batch D note's explicit post-approval
    //   cancel (an orientable ABANDONED row via HandoffDao.abandon) is a
    //   later batch's move on an ALREADY-written row.
    // - Confirm is the only writer: seal -> insertDraft(DRAFT row, the
    //   fingerprint column staying NULL until Batch F's stat walk) ->
    //   markApproved (guarded) -> dispatch. Every guarded miss is an
    //   honest notice; a dispatch failure leaves the row APPROVED and
    //   resumable - never a half-claimed DISPATCHED (plan e1).
    // - The row IS the cross-restart trace (Batch D's G scenario); a
    //   cold-boot resume route is NOT built in this batch (documented
    //   deferral: Batch D+ reads the DISPATCHED row and re-opens the
    //   target session from it).
    // ==================================================================
    //
    // P6 Batch D - the POST-approval surface (the deferrals above, kept):
    // - Resume: a resurfaced APPROVED row (a dispatch that failed or never
    //   started) dispatches ON its existing approval - the S-02 gate re-runs
    //   on every attach (trust is never transferable, plan d2), the approve
    //   step does NOT (markApproved is single-shot), markDispatched stays
    //   the guarded single stamp, and the FINGERPRINT stays the Batch F
    //   NULL.. - an approved row's summary is immutable, so it rides the
    //   row verbatim (its redaction verdict was carried by the approval).
    // - No-alias replace: a destination CHANGE on an APPROVED row abandons
    //   it (the approval never transfers, plan :416) and the SAME Confirm
    //   approves a fresh draft (new handoffId, fresh stamp, the sheet's
    //   summary text carried over).
    // - Discard: the explicit abandon move via [discardHandoff] -
    //   HandoffDao.abandon (DRAFT/APPROVED only; the guard refuses
    //   DISPATCHED), leaving every other column untouched. Cancel stays
    //   SILENT even over written rows; the button is the decision.
    // - Re-open: a resurfaced DISPATCHED row ([openHandoffInCode]) jumps to
    //   the target session through openSession - the session drawer's own
    //   route (epoch guard + history replay), after the same
    //   gate->record-before-bind order and the same settle beat. The
    //   COLD-BOOT extension beside restoreLastBinding stays Batch G.
    // - F04 rewire (the piece the confirm gate left as Batch D's): the
    //   Required / movedInsideWindow verdicts no longer stop at a notice -
    //   they publish to the screen's own CrushrcTrustDialog (the Projects
    //   row-tap pattern, onTrustRequired callback) whose Allow RE-CALLS the
    //   same entry; the second gate finds Allow and the flow continues
    //   through the identical code path (the dialog's Cancel keeps the
    //   sheet exactly as it was).
    // ==================================================================

    /**
     * Opens the consent sheet from the "Use this plan in Code" chip under a
     * completed assistant bubble at [tappedIndex]. [handoffEntryVisible] is
     * the row's own gate; a tap that no longer matches it (a re-render race)
     * is quietly ignored rather than opening a sheet for a row the screen
     * would not offer the entry chip for.
     */
    fun openHandoffSheet(tappedIndex: Int) {
        val s = _state.value
        if (s.messages.getOrNull(tappedIndex)?.takeIf(::handoffEntryVisible) == null) return
        val sourceId = s.activeSessionId
        val active = s.sessions.firstOrNull { it.id == s.activeSessionId }
        viewModelScope.launch {
            // ONE state write after both reads: the machine prefill and the
            // trace classification settle in the same breath, so the composer
            // never flashes the prefill text before the sheet's mode lands.
            val sheet = handoffSheetFor(
                messages = _state.value.messages,
                tappedIndex = tappedIndex,
                sourceChatId = sourceId,
                sourceSessionTitle = active?.let(SessionList::label) ?: "New chat",
                sourceUpdatedAtSec = active?.updatedAt ?: 0L,
            )
            // The Batch D classification read (HandoffDao.rowsForSource - the
            // source chat's whole trace, newest first). Priority: the durable
            // DISPATCHED trace is the jump surface, a resumable APPROVED row
            // (failed/never-started dispatch) is the resume surface, then
            // Batch C's untouched-draft re-open, else the fresh prefill. An
            // ABANDONED head stays invisible here: a re-tap of the chip asks
            // for a FRESH handoff, and the trace rows were never deleted.
            val surfaces = sourceId?.let { id ->
                runCatchingNonCancellation { container.projectStore.handoffDao().rowsForSource(id) }
                    .onFailure { AppLog.w(TAG, "handoff trace read failed: ${it.message}") }
                    .getOrDefault(emptyList())
            } ?: emptyList()
            val classified = surfaces.firstOrNull { it.status == "DISPATCHED" }
                ?.let { sheet.withDispatched(it) }
                ?: surfaces.firstOrNull { it.status == "APPROVED" }
                    ?.let { sheet.withApproved(it) }
                ?: surfaces.firstOrNull { handoffUsableExistingDraft(it) }
                    ?.let { sheet.withExisting(it) }
                ?: sheet
            _state.update {
                it.copy(
                    handoffSheet = classified,
                    handoffNotice = null,
                )
            }
            loadHandoffProjects()
        }
    }

    /**
     * Silent cancel: nothing was written, nothing is undone, nothing binds.
     * No Room row exists to be abandoned (Batch A guarantee) and the trust
     * gate never ran (nothing attached, plan proof row (a)).
     */
    fun closeHandoffSheet() {
        AppLog.i(TAG, "handoff sheet cancelled; no row was written, nothing bound")
        _state.update { it.copy(handoffSheet = null) }
    }

    /** Refreshes the destination picker's rows (the projects table). */
    fun loadHandoffProjects() {
        viewModelScope.launch {
            val rows = runCatchingNonCancellation { container.projectStore.list() }
                .onFailure { AppLog.w(TAG, "handoff project rows read failed: ${it.message}") }
                .getOrDefault(emptyList())
            _state.update { it.copy(handoffProjects = rows) }
        }
    }

    /**
     * Refreshes the replay-surviving resume affordance FROM THE TABLE
     * (`rowsForSource` over the ACTIVE session) - the D+F drive's UX
     * enhancement. Called at the three places the active session changes
     * by design: openSession (drawer/restore), newThread (a fresh empty
     * thread), and the dispatch's own view write. The projects-row label
     * resolves through the ADR-0001 row; a gone row says "its project"
     * honestly. A stale refresh (the session moved on mid-read) drops
     * itself rather than writing a bar for a session the user left.
     */
    fun refreshHandoffResumeHint() {
        val sourceId = _state.value.activeSessionId
        if (sourceId == null) {
            _state.update { it.copy(handoffResumeHint = null) }
            return
        }
        viewModelScope.launch {
            val rows = runCatchingNonCancellation { container.projectStore.handoffDao().rowsForSource(sourceId) }
                .onFailure { AppLog.w(TAG, "handoff hint read failed: ${it.message}") }
                .getOrDefault(emptyList())
            val classified = handoffResumeHint(rows, sourceId) { it.targetCodeSessionId } ?: run {
                if (_state.value.activeSessionId == sourceId) {
                    _state.update { it.copy(handoffResumeHint = null) }
                }
                return@launch
            }
            val labeled = rowWithLabel(classified, rows)
            if (_state.value.activeSessionId != sourceId) return@launch
            _state.update { it.copy(handoffResumeHint = labeled) }
        }
    }

    /** The hint's display label: the ADR-0001 row's name, or the honest
     *  "its project" fallback when the row is gone (no FK by design). */
    private suspend fun rowWithLabel(
        classified: HandoffResumeHint,
        rows: List<HandoffEntity>,
    ): HandoffResumeHint {
        val projectId = rows.firstOrNull { it.handoffId == classified.handoffId }?.targetProjectId
        val label = projectId
            ?.let { id -> runCatchingNonCancellation { java.util.UUID.fromString(id) }.getOrNull() }
            ?.let { id -> runCatchingNonCancellation { container.projectStore.byId(id) }.getOrNull() }
            ?.label
            ?: "its project"
        return classified.copy(targetLabel = label)
    }

    /**
     * Confirm (Batch D mode-aware): DRAFT mode approves the summary into a
     * row and dispatches it ([confirmFreshHandoff], Batch C's path with the
     * F04 dialog rewired in); RESUME mode dispatches a resumable APPROVED
     * row on its existing approval ([confirmResumeHandoff]). Refusals
     * before any row write keep the sheet open with an honest notice; the
     * trust Required / moved-inside-window verdicts publish to the screen's
     * own F04 dialog (the [onTrustRequired] callback - the Projects row-tap
     * pattern) whose Allow re-calls this entry, so the SECOND gate finds
     * Allow and the identical code path runs on. Once the trace is safe the
     * sheet closes and the dispatch's own notices ride the snackbar.
     */
    fun confirmHandoff(
        summary: String,
        destinationId: String?,
        onTrustRequired: (PendingProjectTrust) -> Unit = {},
    ) {
        val sheet = _state.value.handoffSheet ?: return
        if (destinationId == null) {
            // The Confirm gate makes this unreachable on device (a belt, and
            // the programmatic counterpart of the composable contract).
            AppLog.w(TAG, "handoff confirm refused: no destination chosen")
            return
        }
        if (_state.value.isStreaming) {
            AppLog.w(TAG, "handoff confirm refused: a turn is in flight")
            _state.update {
                it.copy(handoffNotice = "A turn is running - stop or finish it before handing off.")
            }
            return
        }
        viewModelScope.launch {
            val dao = runCatchingNonCancellation { container.projectStore.handoffDao() }.getOrElse { failure ->
                AppLog.e(TAG, "handoff store unavailable: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update { it.copy(handoffNotice = "The handoff store is unavailable. Nothing approved.") }
                return@launch
            }
            // The source chat id is the seal's only hard requirement (Batch B:
            // "a handoff draft seals only with the app's best-known source chat
            // id"). A completed bubble with no bound session id is a degraded
            // open whose trace would be a lie - refuse honestly.
            if (sheet.sourceChatId == null) {
                AppLog.w(TAG, "handoff confirm refused: no source chat id to trace")
                _state.update {
                    it.copy(handoffNotice = "This chat has no session id to trace - the handoff cannot start.")
                }
                return@launch
            }
            val resumeRow = sheet.approvedRow
            if (resumeRow != null) {
                confirmResumeHandoff(sheet, resumeRow, summary, destinationId, dao, onTrustRequired)
            } else {
                confirmFreshHandoff(sheet, summary, destinationId, dao, onTrustRequired)
            }
        }
    }

    /**
     * The S-02 prelude shared by EVERY handoff destination consumer (the
     * fresh confirm, the no-alias replace, the resume dispatch): resolve
     * through the projects TABLE (the ADR-0001 row id, never a label or
     * path alias), gate BEFORE anything writes ("a plan approval is never
     * folder access", plan :304), record ONLY the gate-observed state, and
     * surface the Required / moved-inside-window verdicts through the
     * screen's own F04 dialog ([onTrustRequired]) whose Allow re-calls the
     * SAME entry and finds Allow here. Re-call safety is structural:
     * nothing in this prelude WRITES (gate read + confirmAtGate's own
     * gate-observed re-record), so a repeat pass repeats read-only steps.
     * Returns the project ref; null after an honest notice or a published
     * dialog (whatever happened, nothing outside this prelude writes).
     *
     * [label] carries the verb form for the failure notices ("approved" /
     * "dispatched" / "replaced"); [goneNotice] is the destination-gone
     * wording, which differs per surface.
     */
    private suspend fun gateAndRecordTarget(
        destinationId: String,
        label: String,
        goneNotice: String,
        onTrustRequired: (PendingProjectTrust) -> Unit,
    ): ProjectRef? {
        val targetUuid = runCatchingNonCancellation { java.util.UUID.fromString(destinationId) }.getOrNull()
        val ref = targetUuid?.let { id ->
            runCatchingNonCancellation { container.projectStore.byId(id) }
                .onFailure { AppLog.w(TAG, "handoff project read failed: ${it.message}") }
                .getOrNull()
        }
        if (ref == null) {
            AppLog.w(TAG, "handoff: destination row gone ($destinationId)")
            _state.update { it.copy(handoffNotice = goneNotice) }
            return null
        }
        val verdict = runCatchingNonCancellation { container.projectTrust.gate(ref) }.getOrElse { failure ->
            AppLog.w(TAG, "handoff trust gate failed: ${failure.javaClass.simpleName}: ${failure.message}")
            _state.update {
                it.copy(handoffNotice = "Trust state unreadable - nothing was $label.")
            }
            return null
        }
        if (verdict is TrustVerdict.Required) {
            // The F04 dialog rewire (the piece the Batch C gate left as
            // Batch D's): the interactive consent the Projects row-tap
            // drives - the screen's own dialog - takes over. NOTHING
            // writes; consent happens in the dialog, whose Allow re-calls
            // the same entry and finds Allow here.
            AppLog.i(TAG, "handoff blocked: consent required (${verdict.reason})")
            container.clearPendingProjectTrust()
            onTrustRequired(PendingProjectTrust(ref, verdict.kind))
            return null
        }
        val allow = verdict as TrustVerdict.Allow
        val record = runCatchingNonCancellation {
            container.projectTrust.confirmAtGate(ref, allow.observedFingerprint)
        }.getOrElse { failure ->
            AppLog.w(TAG, "handoff consent record failed: ${failure.javaClass.simpleName}: ${failure.message}")
            _state.update {
                it.copy(handoffNotice = "Consent could not be recorded - nothing was $label.")
            }
            return null
        }
        val movedInsideWindow = record.movedTo
        if (movedInsideWindow != null) {
            // Local capture: `record.movedTo` is a custom-getter property,
            // so the compiler cannot smart-cast it through the null check.
            // Wired EXACTLY like the Required verdict, restore parity.
            AppLog.i(TAG, "handoff blocked: folder moved inside the gate-record window (${movedInsideWindow.text})")
            container.clearPendingProjectTrust()
            onTrustRequired(PendingProjectTrust(ref, movedInsideWindow))
            return null
        }
        // The same consumption the Projects row-open performs when it takes
        // a pending restore prompt's decision over.
        container.clearPendingProjectTrust()
        return ref
    }

    /**
     * RESUME mode (Batch D): the row is already APPROVED - the summary is
     * what the user approved (read-only in the sheet), so it rides the row
     * verbatim and skips the redaction net a second time (its verdict was
     * carried by the approval stamp; the row is immutable). Two shapes:
     * - SAME destination: belt-check the row, the S-02 prelude re-runs
     *   (consent is never transferable, plan d2), then the guarded single
     *   markDispatched - no insert, no re-approve (markApproved is
     *   single-shot and a second stamp would be a lie). The fingerprint
     *   column keeps its approval-time NULL until THIS dispatch stamps
     *   it: the Batch F stat-walk runs at every dispatch (design §4(5)),
     *   never at approval, so the recorded digest is always the tree AS
     *   DISPATCHED.
     * - CHANGED destination: the no-alias rule (plan :416) - the approval
     *   NEVER transfers. ORDER MATTERS: the new destination's gate+record
     *   (the same prelude) resolves FIRST - nothing writes until trust is
     *   green, so the F04 dialog's re-call repeats read-only steps instead
     *   of double-abandoning - and only THEN: abandon the approved row,
     *   mint a fresh draft, approve it with this same Confirm's stamp,
     *   dispatch it.
     */
    private suspend fun confirmResumeHandoff(
        sheet: HandoffSheetState,
        row: HandoffEntity,
        summary: String,
        destinationId: String,
        dao: HandoffDao,
        onTrustRequired: (PendingProjectTrust) -> Unit,
    ) {
        if (destinationId != row.targetProjectId) {
            val freshRef = gateAndRecordTarget(
                destinationId,
                label = "replaced",
                goneNotice = "That project row no longer exists - the approved trace stays; pick another destination.",
                onTrustRequired = onTrustRequired,
            ) ?: return
            // The abandon is the ROW's record-keeping fact: status
            // ABANDONED, every other column untouched (the approval stamp
            // survives "what was approved, then replaced").
            val replaced = runCatchingNonCancellation { dao.abandon(row.handoffId) }
                .onFailure { AppLog.w(TAG, "handoff abandon (no-alias) failed: ${it.message}") }
                .getOrDefault(0)
            if (replaced != 1) {
                AppLog.w(TAG, "handoff no-alias replace refused: the trace moved on for ${row.handoffId}")
                _state.update {
                    it.copy(handoffNotice = "The handoff trace moved on - nothing was replaced.")
                }
                return
            }
            AppLog.i(TAG, "handoff ${row.handoffId} ABANDONED for the no-alias replace; a fresh draft re-approves")
            sealAndDispatch(sheet, summary, freshRef, dao)
            return
        }
        // Belt, not ceremony: the classification was read at sheet-open time.
        // The guarded machine arbitrates anything that happened since - an
        // APPROVED row is the only state a dispatch accepts.
        val live = runCatchingNonCancellation { dao.getById(row.handoffId) }
            .onFailure { AppLog.w(TAG, "handoff trace read failed: ${it.message}") }
            .getOrNull()
        if (live == null || live.status != "APPROVED") {
            AppLog.w(TAG, "handoff resume refused: ${row.handoffId} is not a live APPROVED trace")
            _state.update {
                it.copy(
                    handoffSheet = null,
                    handoffNotice = "The handoff trace moved on - nothing to resume.",
                )
            }
            return
        }
        val freshRef = gateAndRecordTarget(
            destinationId,
            label = "dispatched",
            goneNotice = "The approved project row no longer exists - the trace stays; pick another destination to replace it.",
            onTrustRequired = onTrustRequired,
        ) ?: return
        // The approved package: display provenance re-carries from the sheet
        // (the row stores none); userApprovedAt rides from(live) verbatim -
        // the first turn's provenance stamp is the ORIGINAL approval.
        val pkg = HandoffPackage.from(live).copy(
            sourceChatTitle = sheet.draft.sourceChatTitle,
            sourceChatTime = sheet.draft.sourceChatTime,
        )
        AppLog.i(TAG, "handoff ${live.handoffId} RESUMED from the approved trace; dispatching to '${freshRef.label}'")
        _state.update { it.copy(handoffSheet = null) }
        val dispatched = dispatchHandoff(pkg, freshRef, live.handoffId)
        if (dispatched == null) {
            AppLog.i(TAG, "handoff ${live.handoffId} resume dispatch failed; the row stays APPROVED and resumable")
            _state.update {
                it.copy(
                    handoffNotice = "Handoff dispatch failed - the approved plan stays resumable " +
                        "from its trace row, and \"${freshRef.label}\" stayed untouched."
                )
            }
        } else {
            AppLog.i(TAG, "handoff ${live.handoffId} DISPATCHED; target session $dispatched")
        }
    }

    /**
     * DRAFT mode (Batch C's confirm, F04-rewired): the shared prelude
     * (resolve + gate + record), then the fresh seal into a row and its
     * dispatch.
     */
    private suspend fun confirmFreshHandoff(
        sheet: HandoffSheetState,
        summary: String,
        destinationId: String,
        dao: HandoffDao,
        onTrustRequired: (PendingProjectTrust) -> Unit,
    ) {
        val ref = gateAndRecordTarget(
            destinationId,
            label = "approved",
            goneNotice = "That project row no longer exists - pick another destination.",
            onTrustRequired = onTrustRequired,
        ) ?: return
        sealAndDispatch(sheet, summary, ref, dao)
    }

    /**
     * The writer half of a fresh seal (the redaction net BEFORE any row
     * write, the DRAFT insert - an untouched draft rewritten by its OWN id
     * per the covenant, otherwise a mint - the guarded APPROVED stamp, then
     * the dispatch). The provider stamp resolves here, at seal time. Any
     * refusal keeps the sheet's written state as it was left.
     */
    private suspend fun sealAndDispatch(
        sheet: HandoffSheetState,
        summary: String,
        ref: ProjectRef,
        dao: HandoffDao,
    ) {
        // 3. The redaction net runs BEFORE approval (Batch B b4, the
        // composer's gate): a blocked shape never writes a row and the
        // verdict never echoes the secret.
        val providerStamp = handoffProviderStamp(currentProviderId(), _state.value.selectedModel)
        val edited = sheet.draft.copy(
            summaryMarkdown = summary,
            sourceProvider = providerStamp,
        )
        when (val net = edited.verifyContent()) {
            is RedactionVerdict.Blocked -> {
                AppLog.w(TAG, "handoff blocked by the redaction net: ${net.patternId}")
                _state.update {
                    it.copy(handoffNotice = "Remove the ${net.patternId} from the summary first - " +
                        "the net only stops machine-secret shapes: ${net.reason}")
                }
                return
            }
            RedactionVerdict.Green -> Unit
        }
        // 4. PERSIST: the DRAFT row (fingerprint column NULL - Batch F's
        // stat walk is not in this tree yet; the row stores null until then
        // per the DAO's contract), then the guarded APPROVED stamp. A
        // re-opened untouched draft is rewritten in place by its OWN id
        // (the DAO covenant) - a target change NEVER rides an approved row.
        val approvedAtMs = System.currentTimeMillis()
        val existingRow = sheet.existingDraft
        val packageForTurn: HandoffPackage = if (
            existingRow != null && handoffUsableExistingDraft(existingRow)
        ) {
            val rebuilt = existingRow.copy(
                summaryMarkdown = summary,
                targetProjectId = ref.id.toString(),
                sourceProvider = providerStamp,
            )
            dao.insertDraft(rebuilt)
            // The row stores no display provenance (HandoffPackage.from
            // re-materializes the documented defaults); the turn re-carries
            // it from the sheet the dispatch was made on.
            HandoffPackage.from(rebuilt).copy(
                sourceChatTitle = sheet.draft.sourceChatTitle,
                sourceChatTime = sheet.draft.sourceChatTime,
                userApprovedAt = approvedAtMs,
            )
        } else {
            val pkg = edited.toPackage(ref.id.toString())
            dao.insertDraft(pkg.toEntity(null))
            pkg.copy(userApprovedAt = approvedAtMs)
        }
        val sealedId = packageForTurn.handoffId
        val approved = runCatchingNonCancellation { dao.markApproved(sealedId, approvedAtMs) }
            .onFailure { AppLog.w(TAG, "handoff approve failed: ${it.message}") }
            .getOrDefault(0)
        if (approved != 1) {
            AppLog.w(TAG, "handoff approve: guarded transition refused for $sealedId")
            _state.update {
                it.copy(handoffNotice = "The draft could not be approved in its current trace state - nothing dispatches.")
            }
            return
        }
        AppLog.i(TAG, "handoff $sealedId APPROVED at $approvedAtMs; dispatching to '${ref.label}'")
        _state.update { it.copy(handoffSheet = null) }
        // 5. DISPATCH - plan e1/e2: bind through the Projects row-open
        // route's bind half, mint the fresh Code session via the exact
        // WorkspaceManager.newSession API, guarded DISPATCHED stamp, then
        // the FIRST TURN through the same send machinery a bound Code
        // session uses. A failure above this line leaves the row APPROVED
        // and resumable (the Batch A guarantee the tests pin at the DAO
        // sequencing level).
        val dispatched = dispatchHandoff(packageForTurn, ref, sealedId)
        if (dispatched == null) {
            AppLog.i(TAG, "handoff $sealedId dispatch failed; the row stays APPROVED and resumable")
            _state.update {
                it.copy(
                    handoffNotice = "Handoff dispatch failed - the approved plan stays resumable " +
                        "from its trace row, and \"${ref.label}\" stayed untouched."
                )
            }
        } else {
            AppLog.i(TAG, "handoff $sealedId DISPATCHED; target session $dispatched")
        }
    }

    /**
     * The explicit post-approval abandon (Batch D; the DAO guard allows it
     * from DRAFT and APPROVED only): "Discard this handoff" writes ABANDONED
     * on the trace row with every other column untouched - the approval
     * stamp survives as the record of what had been approved. Cancel stays
     * silent always; DISPATCHED rows are refused by the guard and offer no
     * discard at all (the trace is the proof-row-(b) record).
     */
    fun discardHandoff() {
        val sheet = _state.value.handoffSheet ?: return
        val rowId = sheet.approvedRow?.handoffId ?: sheet.existingDraft?.handoffId ?: return
        viewModelScope.launch {
            val dao = runCatchingNonCancellation { container.projectStore.handoffDao() }.getOrElse { failure ->
                AppLog.e(TAG, "handoff store unavailable: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update {
                    it.copy(handoffNotice = "The handoff store is unavailable. Nothing was discarded.")
                }
                return@launch
            }
            val moved = runCatchingNonCancellation { dao.abandon(rowId) }
                .onFailure { AppLog.w(TAG, "handoff abandon failed: ${it.message}") }
                .getOrDefault(0)
            if (moved == 1) {
                AppLog.i(TAG, "handoff $rowId DISCARDED: the trace row is ABANDONED")
                _state.update {
                    it.copy(
                        handoffSheet = null,
                        handoffNotice = "Handoff discarded; its trace row stays as the ABANDONED record.",
                    )
                }
            } else {
                // A guard miss: the row moved on (DISPATCHED by the dispatch
                // surface, or an external surprise) - nothing is written and
                // the trace stays exactly what it is.
                AppLog.w(TAG, "handoff abandon was refused for $rowId")
                _state.update {
                    it.copy(handoffNotice = "The handoff trace moved on - nothing was discarded.")
                }
            }
        }
    }

    /**
     * The F04 dialog's Allow for the HANDOFF surfaces (the 2026-11-11 P5
     * drive's bug, fixed here): the dialog callback used to re-call
     * [confirmHandoff]/[openHandoffInCode] directly, but NOTHING on this
     * path ever recorded consent - the second gate returned Required
     * again, re-published, and the dialog re-opened forever (27 loop
     * cycles logged, zero DB writes; the Projects site never showed the
     * bug because ITS dialog calls grantTrustAndOpen, which records).
     * This is that missing step: record consent for the CURRENT bytes
     * (the service re-hashes at record time, so an approval can never be
     * persisted for a stale fingerprint), then run [then] - the
     * same-entry re-call whose second gate now finds Allow. A record
     * failure is fail-closed: the sheet stays open with an honest notice,
     * nothing was approved, and the next Confirm re-gates.
     */
    fun grantHandoffTrust(ref: ProjectRef, then: () -> Unit) {
        viewModelScope.launch {
            val failure = recordConsentThen({ container.projectTrust.recordConsent(ref) }, then)
            if (failure != null) {
                AppLog.e(TAG, "handoff consent record failed: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update {
                    it.copy(handoffNotice = "Consent could not be recorded - nothing was approved.")
                }
            }
        }
    }

    /**
     * The jump to a dispatched handoff's target session (Batch D + the
     * drive's UX enhancement): the ACTIVE chat's own trace decides
     * (`rowsForSource`, newest DISPATCHED) - no sheet required, which is
     * what lets the replay-surviving resume bar call it directly. The
     * same gate->record order dispatch and restore honor (plan d2:
     * consent never transfers - a DISPATCHED row is the reason to
     * re-open, never a substitute for consent), the F04 dialog where
     * Required/moved answers (the screen-local re-call pattern), then
     * [bindCodeForHandoff] and the session drawer's own open route
     * ([openSession] - epoch guard + history replay included). The
     * COLD-BOOT extension beside restoreLastBinding stays Batch G.
     */
    fun openHandoffInCode(onTrustRequired: (PendingProjectTrust) -> Unit = {}) {
        val sourceId = _state.value.activeSessionId
        if (sourceId == null) {
            AppLog.w(TAG, "handoff open refused: no active session to trace from")
            return
        }
        if (_state.value.isStreaming) {
            AppLog.w(TAG, "handoff open refused: a turn is in flight")
            _state.update {
                it.copy(handoffNotice = "A turn is running - stop or finish it before opening.")
            }
            return
        }
        viewModelScope.launch {
            val dao = runCatchingNonCancellation { container.projectStore.handoffDao() }.getOrElse { failure ->
                AppLog.e(TAG, "handoff store unavailable: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update { it.copy(handoffNotice = "The handoff store is unavailable.") }
                return@launch
            }
            val row = runCatchingNonCancellation { dao.rowsForSource(sourceId).firstOrNull { it.status == "DISPATCHED" } }
                .onFailure { AppLog.w(TAG, "handoff trace read failed: ${it.message}") }
                .getOrNull()
            if (row == null) {
                AppLog.w(TAG, "handoff open refused: no DISPATCHED trace for $sourceId")
                _state.update {
                    it.copy(handoffNotice = "No dispatched handoff traces from this chat yet.")
                }
                return@launch
            }
            val target = row.targetCodeSessionId
            if (target == null) {
                // Impossible by the state machine (DISPATCHED writes the id)
                // - a data-shaped lie refuses honestly rather than opening
                // nothing silently.
                AppLog.w(TAG, "handoff jump: DISPATCHED row ${row.handoffId} carries no session id")
                _state.update {
                    it.copy(
                        handoffSheet = null,
                        handoffNotice = "The handoff trace carries no session id - it cannot be opened.",
                    )
                }
                return@launch
            }
            val targetUuid = runCatchingNonCancellation { java.util.UUID.fromString(row.targetProjectId) }.getOrNull()
            val ref = targetUuid?.let { id ->
                runCatchingNonCancellation { container.projectStore.byId(id) }
                    .onFailure { AppLog.w(TAG, "handoff project read failed: ${it.message}") }
                    .getOrNull()
            }
            if (ref == null) {
                AppLog.w(TAG, "handoff jump: trace target project row gone (${row.targetProjectId})")
                _state.update {
                    it.copy(
                        handoffNotice = "The handoff's project row is gone - the trace stays in the record; " +
                            "re-create the project to open its session.",
                    )
                }
                return@launch
            }
            val verdict = runCatchingNonCancellation { container.projectTrust.gate(ref) }.getOrElse { failure ->
                AppLog.w(TAG, "handoff trust gate failed: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update {
                    it.copy(handoffNotice = "Trust state unreadable - the session was not opened.")
                }
                return@launch
            }
            if (verdict is TrustVerdict.Required) {
                AppLog.i(TAG, "handoff jump blocked: consent required (${verdict.reason})")
                container.clearPendingProjectTrust()
                onTrustRequired(PendingProjectTrust(ref, verdict.kind))
                return@launch
            }
            val allow = verdict as TrustVerdict.Allow
            val record = runCatchingNonCancellation {
                container.projectTrust.confirmAtGate(ref, allow.observedFingerprint)
            }.getOrElse { failure ->
                AppLog.w(TAG, "handoff consent record failed: ${failure.javaClass.simpleName}: ${failure.message}")
                _state.update {
                    it.copy(handoffNotice = "Consent could not be recorded - the session was not opened.")
                }
                return@launch
            }
            val movedInsideWindow = record.movedTo
            if (movedInsideWindow != null) {
                // Local capture (custom-getter property); wired EXACTLY like
                // the Required verdict, restore parity.
                AppLog.i(TAG, "handoff jump blocked: folder moved inside the gate-record window (${movedInsideWindow.text})")
                container.clearPendingProjectTrust()
                onTrustRequired(PendingProjectTrust(ref, movedInsideWindow))
                return@launch
            }
            container.clearPendingProjectTrust()
            AppLog.i(TAG, "handoff ${row.handoffId}: reopening Code session $target in '${ref.label}'")
            // The stamped model rides the jump's attach too (obs 6): the
            // bootstrap's probe honors it ahead of the registry default.
            handoffPreferredModel = handoffStampAsModel(
                row.sourceProvider,
                Providers.ALL.map { it.id }.toSet(),
            )
            bindCodeForHandoff(ref) ?: return@launch
            openSession(target)
            _state.update { it.copy(handoffSheet = null, handoffResumeHint = null) }
        }
    }

    /**
     * The dispatch route (plan Batch E). Every engine mechanic rides an
     * EXISTING seam - [bindProject], [startEngine] (the registry's budget
     * gate lives inside requestEngineStart), the [bindEngine] the
     * composition drives on the engine state flow ([bootstrap] through it),
     * and the FIRST TURN through [send], the same path a bound Code
     * session sends through. Nothing here re-implements the re-attach, the
     * agent healing, or the stream protocol; [firstPrompt] is Batch B's
     * only wording source.
     *
     * Returns the target Code session id once DISPATCHED was stamped;
     * null on any failure before it - the notice is already on state.
     */
    private suspend fun dispatchHandoff(
        pkg: HandoffPackage,
        ref: ProjectRef,
        handoffId: String,
    ): String? {
        // The binding half of the Projects row-open route (gate + record ran
        // at confirm; the row-open's record->bind order is honoured) - the
        // Batch D extraction [bindCodeForHandoff], shared with the
        // dispatched-trace jump so there is exactly ONE choreography. The
        // stamped model rides the attach: the bootstrap's probe honors it
        // ahead of the registry default (obs 6 - haiku used to claim every
        // fresh attach ahead of the user's actual choice).
        handoffPreferredModel = handoffStampAsModel(
            pkg.sourceProvider,
            Providers.ALL.map { it.id }.toSet(),
        )
        val mgr = bindCodeForHandoff(ref) ?: return null
        // (e1) THE dispatch session - the plan's exact API and title shape.
        if (!runCatchingNonCancellation { mgr.reattachIfStale() }.getOrDefault(false)) {
            AppLog.w(TAG, "handoff: workspace re-attach failed before session creation")
            _state.update {
                it.copy(handoffNotice = "Could not reach the workspace in \"${ref.label}\".")
            }
            return null
        }
        val target = runCatchingNonCancellation { mgr.newSession(handoffSessionTitle(java.time.LocalTime.now())) }
            .getOrElse { failure ->
                AppLog.w(TAG, "handoff session creation failed: ${failure.message}")
                _state.update {
                    it.copy(
                        handoffNotice = "No Code session could be created: " +
                            "${failure.message ?: "unknown failure"}."
                    )
                }
                return null
            }
        // (a3) APPROVED -> DISPATCHED, guarded - now carrying the Batch F
        // fingerprint VALUE: the stat-walk over the bound folder AT dispatch
        // (design §4(5)) fills the row column AND the first turn's
        // provenance line. Fail-soft: a walk that cannot run stores null -
        // the "(not recorded)" degradation stays owned by the walk's
        // failure, never a forged digest.
        val treeDigest = runCatchingNonCancellation { ProjectTreeFingerprint.of(ref.repoDir) }
            .onFailure { AppLog.w(TAG, "handoff tree fingerprint walk failed: ${it.message}") }
            .getOrNull()
        val moved = runCatchingNonCancellation {
            container.projectStore.handoffDao().markDispatched(handoffId, target.id, treeDigest)
        }.onFailure { AppLog.w(TAG, "handoff dispatch stamp failed: ${it.message}") }.getOrDefault(0)
        if (moved != 1) {
            AppLog.w(TAG, "handoff dispatch: guarded DISPATCHED move refused for $handoffId")
            _state.update {
                it.copy(handoffNotice = "The handoff trace moved on - nothing was dispatched.")
            }
            return null
        }
        // The handoff session becomes the viewed thread, the machinery's own
        // stale-view guard doing the work: bumping the epoch makes any
        // replay/bootstrap [openSession] still in flight drop its write, the
        // exact rule liveRowsForOpenSession was extracted for.
        sessionId = target.id
        sessionViewEpoch++
        _state.update {
            it.copy(
                messages = listOf(handoffDispatchNote(handoffId, ref.label)),
                activeSessionId = target.id,
                fileChanges = null,
                pendingPermission = null,
                pendingQuestion = null,
                handoffResumeHint = null,
            )
        }
        workspaceSnapshot = null
        // THE FIRST TURN (Batch B's FirstTurn wording, the only source).
        // It rides the same send machinery a bound Code session uses:
        // setInput + send() -> preflight (re-attach + agent healing) ->
        // session reuse (the id this dispatch minted) -> streamSend.
        setInput(
            firstPrompt(
                draft = pkg,
                projectName = ref.label,
                fingerprint = treeDigest,
                sourceProvider = pkg.sourceProvider,
            )
        )
        send()
        return target.id
    }

    /**
     * The ONE Code-bind choreography (Batch D extraction of dispatch's bind
     * half - the jump reuses it verbatim): gate + record already ran at the
     * caller (consent precedes every attach), then setActiveProject + the
     * synchronous re-target ([bindProject]), idempotent [startEngine] (the
     * liveness budget gate lives inside), the bounded Running wait, the
     * [bindEngine] the composition also drives, the engineReady wait, and
     * the SETTLE BEAT: bootstrap's tail claims the last-resumed session the
     * moment engineReady flipped true - its own [openSession] bumps the view
     * epoch synchronously a few statements after the ready write. Any later
     * epoch write (dispatch's view bump, the jump's openSession) has to be
     * the NEWEST epoch write, or the resume's replay would legitimately
     * write this view over; the beat gives that tail room to pass, and any
     * replay body already in flight drops its write against the newer epoch
     * (the machinery's own stale-view guard, the rule liveRowsForOpenSession
     * was extracted for).
     *
     * Returns the live workspace manager; null on any failure - the honest
     * notice for each stage is already on state, never a half-attached view.
     */
    private suspend fun bindCodeForHandoff(ref: ProjectRef): WorkspaceManager? {
        container.clearPendingProjectTrust()
        container.setActiveProject(ref)
        // The same re-target the composition's LaunchedEffect would drive,
        // done synchronously so the caller does not wait for the next
        // composition frame (the later composition call is the designed no-op).
        bindProject()
        val boundKey = instanceKey
        // Idempotent: a warm project engine re-survives it. The liveness
        // budget gate (two non-legacy projects; chat runs on the legacy key,
        // which is outside this budget - Gate-7 §1) is enforced inside.
        startEngine()
        // The spawn is bounded and idempotent; wait for the target engine to
        // answer before binding its port - the honest fail state is a notice,
        // never a half-sent turn.
        val started = withTimeoutOrNull(HANDOFF_ENGINE_WAIT_MS) {
            container.runtimeFor(boundKey).supervisor.state.first { it is EngineState.Running }
        }
        if (started !is EngineState.Running) {
            AppLog.w(TAG, "handoff: engine wait failed on instance '$boundKey'")
            _state.update {
                it.copy(handoffNotice = "The Code engine for \"${ref.label}\" did not start.")
            }
            return null
        }
        // The same bind the composition's engineState LaunchedEffect drives:
        // sets the port and begins the workspace boot for the target instance.
        bindEngine(started)
        // engineReady flips true exactly when bootstrap has claimed the
        // workspace and settled the agent - the SAME signal the composer's
        // own send button gates on. No private polling, no new accessor.
        val ready = withTimeoutOrNull(HANDOFF_BOOT_WAIT_MS) {
            while (!_state.value.engineReady) delay(100)
            true
        }
        if (ready != true) {
            AppLog.w(TAG, "handoff: bootstrap wait failed on instance '$boundKey'")
            _state.update {
                it.copy(handoffNotice = "Code did not become ready in \"${ref.label}\".")
            }
            return null
        }
        delay(HANDOFF_SETTLE_MS)
        return workspaces ?: run {
            AppLog.w(TAG, "handoff: machinery workspace absent after ready=true")
            _state.update {
                it.copy(handoffNotice = "The workspace for \"${ref.label}\" is not attached.")
            }
            null
        }
    }

    fun setInput(v: String) {
        _state.update { it.copy(input = v) }
    }

    fun send() {
        val text = _state.value.input.trim()
        if (text.isEmpty() || _state.value.isStreaming) return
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
        _state.update { it.copy(isStreaming = true, stopNotice = null) }
        val p = port ?: run { _state.update { it.copy(isStreaming = false) }; return }
        val mgr = workspaces ?: run {
            _state.update { it.copy(isStreaming = false) }
            bootstrap()
            return
        }

        // The stop identity for this turn, created before any work starts so a
        // Stop can never race a half-initialised run (audit P1-05).
        val handle = RunHandle(
            turnId = UUID.randomUUID().toString(),
            instanceKey = instanceKey,
        )
        activeRun = handle
        // Give the container the in-flight signal while THIS instance runs
        // (the run-in-flight guard for the container-owned stop on switch).
        container.reportRunInFlight(instanceKey, true)

        // LAZY + record-then-start: a main-dispatcher launch{} runs its body
        // eagerly up to the first suspension, so a Stop landing during the
        // preflight would find a coroutine already suspended in a network call
        // with no job recorded to cancel. With LAZY the job exists on the
        // handle before any body runs.
        val preflight = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // THE fix for "HTTP 404 /v1/workspaces/... workspace not found".
            //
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
            //
            // The guard used to be `existingSessionWorkspace == ws`, which looked
            // defensive but caused the exact bug it was meant to prevent: every
            // re-attach produces a NEW workspace id, so the comparison failed
            // after roughly 30s of inactivity and a new session was minted. That
            // is why the app appeared to hold only 2-3 messages - the 3rd landed
            // in a fresh chat, the 4th in another.
            //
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
            // Freeze the target on the handle BEFORE the stream can start, so a
            // Stop from this instant on cancels exactly this ws/session - not
            // whatever the view model points at when the tap arrives.
            handle.freezeTarget(ws = ws, sid = sid, port = p)
            val stream = viewModelScope.launch(start = CoroutineStart.LAZY) {
                streamSend(text, ws, sid, mgr, p, handle, sendEpoch)
            }
            handle.streamJob = stream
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

        // Where the accepted attempt actually posted. A retry can move the
        // session (a genuinely lost session is replaced), so the late
        // detached-report reader must use this - not the preflight's frozen
        // handle target. Null until an attempt was accepted.
        var acceptedSid: String? = null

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
            //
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
                // A2 slice 1, boundary 1: the durable intent MUST exist before
                // any HTTP call. A failed write is a named failure - never a
                // send-on-belief. Generation is captured from the live manager
                // and carried on the event so a stale frame can be rejected.
                // It is process-local, so cross-process recovery still fails
                // closed instead of guessing.
                val generation = WorkspaceManager.currentEngineGeneration()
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
                // Let the adapter recognize this run's real frames as CONFIRMED
                // and record this screen as an observer (detach is separate).
                container.executionEventAdapter.declare(
                    instanceKey,
                    runId,
                    generation,
                    execution.executionId,
                )
                container.executionController.subscribe(execution.executionId, connectionOwnerEpoch)
                // Subscribe BEFORE prompting, on the long-lived connection when
                // it is healthy.
                //
                // The engine dispatches a run detached, so an event can arrive
                // before the POST even returns. The old per-turn callbackFlow
                // only started reading on collection, i.e. AFTER the POST, which
                // lost early frames - a race that worsens the faster the engine
                // replies. Here registration happens first, so nothing is missed.
                //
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
                val sent = withTimeoutOrNull(SEND_TIMEOUT_MS) {
                    // CAPTURE THE WORKSPACE JUST BEFORE THE PROMPT.
                    //
                    // The engine's filetracker names the files a session touched but
                    // carries no before-image, and the workspace is our own
                    // filesDir/workspace. So the before side has to be read now: this
                    // is the only moment the file exists in its pre-edit state.
                    //
                    // Snapshotting AFTER the turn would capture the after-image twice
                    // and every touched file would render as "+N -0", telling the user
                    // the agent rewrote a file when it changed one line. Clearing any
                    // stale rows first means a failed turn leaves no phantom diff.
                    workspaceSnapshot = collector.captureBefore(
                        runFileRoot ?: workspaceRoot(),
                        workspaceSnapshot
                    )
                    _state.update { it.copy(fileChanges = null) }
                    runCatchingNonCancellation { api.send(targetWs, AgentMessageRequest(targetSid, text, runId)) }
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
                    acceptedSid = targetSid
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
                    // 202 is NOT running/completed; only now advance in memory.
                    container.executionController.markSubmissionAcknowledged(execution.executionId)
                    // A confirmed frame may have beaten the durable ack; replay
                    // it now that the guard can accept it. Never manufacture ACKED.
                    container.replayConfirmedAfterAck(instanceKey, runId)
                    try {
                        awaitStream(events, runId, handle, execution.executionId, generation)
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
            // expected: normal end of turn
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
            if (!handle.isStopped) {
                container.runtimeFor(handle.instanceKey).supervisor.setWorkActive(false)
            }
            abandonRun(handle)
            // The turn is over in every sense: any permission or question this
            // run raised is addressed to a run that no longer exists, and once
            // the turn ends there is no one left to answer it. Clearing here
            // (P1-7) completes the prompt lifecycle; live prompts raised by a
            // STILL-RUNNING turn are re-raised by its own frames.
            _state.update {
                it.copy(
                    isStreaming = false,
                    pendingPermission = null,
                    pendingQuestion = null
                )
            }
            // Finalise the live bubble no matter how the turn ended.
            //
            // Only state.isStreaming used to be cleared here. The bubble's own
            // isStreaming flag was cleared by `run_complete` inside awaitStream, so
            // any turn that ended WITHOUT one - the prompt-wait ceiling, an SSE that
            // delivered nothing, an exception between the POST and the first frame -
            // left a permanent "thinking..." bubble.
            //
            // Worse, the UI-level flag was clear, so send() accepted the next
            // message: two turns then produced two bubbles streaming at once, which
            // is exactly what a slow free model reproduces. Finalising here means
            // the bubble is honest about having ended, and empty is shown as the
            // timeout it is rather than as a reply that never arrived.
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
                    //
                    // A stopped turn is not a failed turn: "no reply received"
                    // would tell the user their model broke when they pressed
                    // Stop, so the marker is reserved for turns that ended on
                    // their own.
                    error = m.error
                        ?: if (m.text.isBlank() && !handle.isStopped) "no reply received" else null
                )
            }
            // Collect the file changes AFTER the turn, however it ended - success,
            // failure or Stop. Doing it in the success path only would mean a turn
            // that errored halfway left the user with no record of what the agent had
            // already written, which is exactly when they most want to see it.
            //
            // Runtime, not persisted: this is what the agent did on THIS turn, so a
            // new session starts empty rather than inheriting a stale diff.
            //
            // runSettled is in a finally so a failure while recording the card
            // cannot leave the scope's fly flag up forever (V2-5 D1).
            val reviewRoot = runFileRoot ?: workspaceRoot()
            try {
                collectFileChanges()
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
                val reportSid = acceptedSid
                if (reportSid != null) scheduleLateReportRefresh(reportSid, p)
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
    private fun workspaceRoot(): File =
        container.activeProjectRef?.repoDir ?: EnginePaths(context).workspace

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
    private suspend fun collectFileChanges() {
        val snap = workspaceSnapshot ?: run {
            AppLog.w(TAG, "no pre-turn snapshot; file changes not measured")
            _state.update { it.copy(fileChanges = null) }
            recordUnmeasuredTurn(sessionId)
            return
        }
        val ws = wsId ?: run {
            _state.update { it.copy(fileChanges = null) }
            return
        }
        val sid = sessionId ?: run {
            _state.update { it.copy(fileChanges = null) }
            return
        }

        val result = runCatchingNonCancellation {
            val api = crushApi(port ?: return@runCatchingNonCancellation null)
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
    private suspend fun awaitStream(
        events: kotlinx.coroutines.flow.Flow<CrushEvent>,
        runId: String,
        handle: RunHandle,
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
                    var promptStartMs = 0L
                    while (true) {
                        val nowMs = System.currentTimeMillis()
                        if (promptStartMs == 0L) promptStartMs = nowMs
                        val remaining = PROMPT_WAIT_MS - (nowMs - promptStartMs)
                        if (remaining <= 0L) {
                            if (!handle.isStopped) {
                                AppLog.w(
                                    TAG,
                                    "prompt unanswered > ${PROMPT_WAIT_MS / 60000}min " +
                                        "for run ${handle.turnId}; requesting engine cancel"
                                )
                                awaitServerCancel(handle)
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
                        val got =
                            if (waitingOnPrompt) receiveWhilePromptOpen()
                            else withTimeoutOrNull(STREAM_IDLE_MS) { frames.receiveCatching() }
                        if (got == null) {
                            // Idle deadline expired. Before declaring the turn
                            // dead, ASK THE ENGINE: a long provider call or a
                            // server-side tool phase emits no SSE frames while
                            // the run is demonstrably busy. The recorded
                            // follow-up to the 60s retune (2026-11-10) was
                            // "probe the run state first, cancel only when not
                            // busy"; this is that probe. The extension budget
                            // keeps a wedged-busy engine from hanging forever.
                            if (!handle.isStopped) {
                                val p = handle.port
                                val w = handle.ws
                                val busy = if (p != null && w != null) {
                                    runCatchingNonCancellation { crushApi(p).agentInfo(w).isBusy }
                                        .getOrNull()
                                } else {
                                    null
                                }
                                if (busy == true && handle.idleExtensions < IDLE_EXTENSIONS_MAX) {
                                    handle.idleExtensions++
                                    AppLog.w(
                                        TAG,
                                        "stream idle > ${STREAM_IDLE_MS / 1000}s for run " +
                                            "${handle.turnId}; engine reports busy - extending " +
                                            "(${handle.idleExtensions}/$IDLE_EXTENSIONS_MAX)"
                                    )
                                    continue
                                }
                                AppLog.w(
                                    TAG,
                                    "stream idle > ${STREAM_IDLE_MS / 1000}s for run " +
                                        "${handle.turnId}" +
                                        if (busy == true) {
                                            " (extension budget spent); requesting engine cancel"
                                        } else {
                                            "; requesting engine cancel"
                                        }
                                )
                                awaitServerCancel(handle)
                            }
                            throw StopStream()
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
                                                durationMs = r.durationMs
                                            )
                                        ) {
                                            completedAny = true
                                            AppLog.i(
                                                TAG,
                                                "tool_result observed instance=$instanceKey " +
                                                    "call=${r.toolCallId.take(12)} " +
                                                    "failed=${r.failed} " +
                                                    "duration=${r.durationMs}ms"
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
                                } else {
                                    AppLog.w(TAG, "permission request with BLANK id dropped; pendingPermission NOT set")
                                }
                            }

                            CrushEvent.PayloadType.QUESTION_REQUEST -> {
                                // The agent is blocked on an ask-the-user question
                                // batch (analysis §4 P0-3). The option vocabulary is
                                // engine-versioned, so the raw body stays as a
                                // fallback title while the parsed batch drives the
                                // answer dialog. Never swapped out: like permissions,
                                // a question must reach this client or the run blocks
                                // invisibly until the idle timeout cancels it. (A12,
                                // 2026-11-23.)
                                val parsed = QuestionBatchParser.parse(ev.body)
                                val q = PendingQuestion(
                                    id = ev.body.firstText(QUESTION_ID_KEYS)
                                        ?: parsed?.batchId.orEmpty(),
                                    raw = ev.body,
                                    batch = parsed,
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

                            CrushEvent.PayloadType.RUN_COMPLETE -> {
                                val rc = gson.fromJson(ev.body, RunComplete::class.java)
                                if (rc.runId == runId) {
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
                                    val nowMs = System.currentTimeMillis()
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
                }
        }
    }

    /**
     * Asks the engine to cancel this turn's run and waits for the POST.
     *
     * Target comes from the handle's frozen snapshot (same rule as
     * stopStreaming), or does nothing at all when no target was frozen. The
     * isStopped re-check narrows (eliminates on the happy path) the race where
     * an expiry-driven cancel would fire at a NEWER run on the same session -
     * the documented reason StopAction exists at all. Cancel POSTs are
     * idempotent enough per RunHandle's contract, so an unlucky interleave is
     * an accepted cost rather than a redesign.
     */
    private suspend fun awaitServerCancel(handle: RunHandle) {
        val p = handle.port ?: return
        val w = handle.ws ?: return
        val s = handle.sid ?: return
        if (handle.isStopped) return
        runCatchingNonCancellation { crushApi(p).cancel(w, s) }
            .onFailure { AppLog.w(TAG, "expiry cancel not confirmed for $s: ${it.message}") }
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
    private fun scheduleLateReportRefresh(sid: String, port: Int) {
        val boundKey = instanceKey
        viewModelScope.launch {
            repeat(LATE_REPORT_POLLS) { attempt ->
                delay(
                    if (attempt == 0) LATE_REPORT_FIRST_DELAY_MS else LATE_REPORT_POLL_MS
                )
                if (instanceKey != boundKey) return@launch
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
                val replayed = history.mapNotNull { m ->
                    replayRow(
                        m,
                        keepReasoning = _state.value.reasoningDisplay != ReasoningDisplay.OFF
                    )
                }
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

    /** Stop button: cancels the stream without tearing the engine down. */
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
     * Now: ask the server to cancel, and only release workActive once that
     * request has actually completed. If the cancel cannot be confirmed we
     * still stop the UI, but say "stop requested" rather than claiming the
     * agent has stopped.
     *
     * The cancel addresses this turn's frozen target from its RunHandle, and a
     * stop during preflight suppresses the POST instead of firing a cancel at
     * a run that does not exist yet (audit P1-05).
     */
    fun stopStreaming() {
        // Everything Stop needs comes from the handle for THIS turn (audit
        // P1-05): the jobs to cancel, and the exact ws/session/port to tell the
        // engine about. Reading the view model's fields here is what made Stop
        // cancel the wrong run during preflight.
        val handle = activeRun ?: return

        when (val action = handle.stop()) {
            StopAction.AlreadyStopped -> return

            StopAction.NothingPosted -> {
                // Preflight window: nothing was posted, no bubble exists, and
                // mayPost() keeps it that way. Local cancellation is complete.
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
                abandonRun(handle)
                // The answer to this prompt can no longer be consumed by the
                // stream being stopped here; retire it now (P1-7) rather than
                // leaving a dialog pointed at a run about to die. The cancel
                // MAY fail, which is a stop-confirmation problem - it does not
                // make the prompt answerable again.
                _state.update {
                    it.copy(pendingPermission = null, pendingQuestion = null)
                }
                // Keep workActive true until the server acknowledges. A
                // transient failure here must not be reported to the user as
                // "stopped".
                viewModelScope.launch {
                    val confirmed = runCatchingNonCancellation {
                        crushApi(action.port, handle.instanceKey).cancel(action.ws, action.sid)
                    }.isSuccess
                    if (!confirmed) {
                        AppLog.w(TAG, "stop: server cancel not confirmed for ${action.sid}")
                    }
                    engineSupervisorFor.setWorkActive(false)
                    finalizeStoppedRun(handle, requestConfirmed = confirmed)
                }
            }
        }
    }

    private fun finalizeStoppedRun(handle: RunHandle, requestConfirmed: Boolean) {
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
                stopNotice = if (requestConfirmed) {
                    null
                } else {
                    "Stop requested. The agent may still be finishing."
                }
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
        private val container: AppContainer
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(context.applicationContext, container) as T
    }

    private companion object {
        const val TAG = "ChatViewModel"
        const val SEND_TIMEOUT_MS = 30_000L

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

        // P6 Batch C dispatch waits: the engine spawn's own budget ("~3s on
        // the reference device, measured" - the START comment in ChatScreen)
        // times an order above here, and bootstrap's model probe can take up
        // to 24 one-token calls; both waits are bounded notice-or-continue
        // ceilings, not tuned paddings. A miss leaves the row APPROVED and
        // resumable, never a half-claimed DISPATCHED (plan e1).
        const val HANDOFF_ENGINE_WAIT_MS = 45_000L
        const val HANDOFF_BOOT_WAIT_MS = 90_000L

        /**
         * The dispatch's view-epoch settle beat (see dispatchHandoff): longer
         * than the synchronous gap between bootstrap's ready write and its
         * resume openSession's epoch bump, and an order below any turnaround
         * the user could notice (a sub-beat between "the sheet closes" and
         * the handoff view landing).
         */
        const val HANDOFF_SETTLE_MS = 300L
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

/**
 * The F04-Allow ordering the 2026-11-11 P5 drive's bug fixed (extracted so
 * the ordering has a JVM-pinned regression net): record consent for the
 * observed state FIRST, run [then] (the same-entry re-call) ONLY on
 * success, and surface a record failure to the caller as the returned
 * Throwable - a failed record is fail-closed (nothing approved, the
 * dialog's next Confirm re-gates).
 */
internal suspend fun recordConsentThen(
    record: suspend () -> Unit,
    then: () -> Unit,
): Throwable? {
    val failure = try {
        record()
        null
    } catch (t: Throwable) {
        t
    }
    if (failure == null) then()
    return failure
}

