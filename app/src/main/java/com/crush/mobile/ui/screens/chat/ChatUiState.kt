package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.api.LiveZenModel
import com.crush.mobile.data.crush.PermissionRequest
import com.crush.mobile.data.crush.Session
import com.crush.mobile.domain.file.FileChangeSet
import com.crush.mobile.domain.model.ReasoningDisplay
import com.crush.mobile.domain.provider.Providers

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
     * whenever !engineReady, so the designed recovery path (send â†’ preflight
     * re-config â†’ ensureAgentReady with a healthy model) was unreachable and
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
     * A question batch the agent is blocked on (analysis Â§4 P0-3).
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
