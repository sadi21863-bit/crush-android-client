package com.crush.mobile.execution

import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.util.AppLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * V2-16 A2 remediation: the approved evidence vocabulary made explicit.
 *
 * A missing observation is NOT proof that an execution is lost. The container
 * has no CrushApi/WorkspaceManager at boot, so the production port returns
 * UNAVAILABLE truthfully. Deterministic tests inject the other cases; no
 * engine history is invented here.
 */
data class EngineEvidence(
    val result: ReconciliationResult,
    /** Set only for CONFIRMED evidence that names a terminal engine outcome. */
    val terminalLifecycle: ExecutionLifecycle? = null,
    val detail: String = "",
)

/**
 * The recovery framework's only view of the engine's history.
 *
 * Implementations MUST let [kotlinx.coroutines.CancellationException] propagate
 * untouched. A cancelled probe is not an evidence verdict: the reconciler
 * treats a returned verdict as permission to persist a durable outcome, and a
 * coroutine that was merely cancelled must never produce one.
 */
interface ExecutionEvidencePort {
    suspend fun probe(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
    ): EngineEvidence
}

/** Production default: no engine query seam exists at container init. */
object UnavailableEngineEvidence : ExecutionEvidencePort {
    override suspend fun probe(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
    ) = EngineEvidence(
        result = ReconciliationResult.UNAVAILABLE,
        detail = "engine history unavailable at startup",
    )
}

// ---------------------------------------------------------------------------
// Production adapter (2026-12-10, P2). Research on the v0.100.0 surface:
//
// The engine exposes NO run/execution object. The evidence-bearing shapes are
// /workspaces/{id}/sessions/{sid} (is_busy, message_count, updated_at,
// attached_clients), /workspaces/{id}/sessions/{sid}/messages, and
// /current-session. "Run identity" is therefore an APP-SIDE concept; the port
// can only ever report what the SESSION proves. Three consequences are baked
// in below instead of being fabricated away:
//
//  - CONFIRMED_NOT_STARTED cannot come from the engine (absence of a session
//    is equally consistent with "never started" and "lost"), so the adapter
//    never returns it; that outcome belongs to the reconciler's own ack state.
//  - CONFIRMED_CANCELLED cannot be proven either: a user-driven cancel is not
//    recorded as a distinct engine fact, so it is reported AMBIGUOUS.
//  - CONFIRMED_FAILED is returned ONLY on a finish part with reason "error";
//    everything else a busy-free session can show is COMPLETED (provable
//    assistant reply) or AMBIGUOUS (prompt without a provable terminal reply).
//
// The reconciler maps CONFIRMED + terminal RUNNING to UNKNOWN ("live but not
// attachable without the §7 atomic wrapper") and CONFIRMED + null terminal to
// LOST - so this adapter MUST never return CONFIRMED with a null terminal.
// Every "session exists but the outcome cannot be proven" shape is INCOMPLETE or
// PLAUSIBLE_BUT_UNPROVEN, never CONFIRMED-with-null-terminal.
// ---------------------------------------------------------------------------

/** What the engine says about one session at query time. */
data class EngineSessionSnapshot(
    val id: String,
    val isBusy: Boolean,
    val messageCount: Int,
)

/** One message, reduced to the fields evidence needs. */
data class EngineMessageView(
    val role: String,
    /** reason of the terminal `finish` part, or null when the message has none. */
    val finishReason: String? = null,
)

/**
 * The query seam. Implementations throw when the engine is unreachable or the
 * transport cannot be resolved, and return null when the session id is unknown.
 *
 * [generation] is the engine generation the RUN was minted in (stored with the
 * execution row). A session id only means something inside the process that
 * minted it, so implementations MUST fail closed - throw - when it does not
 * match the generation now running. Cold-start reconciliation has no live
 * engine at all and throws for that reason too.
 *
 * Cancellation is not a query answer: implementations MUST let a
 * [kotlinx.coroutines.CancellationException] propagate unchanged rather than
 * mapping it to null/empty (see [EngineSessionEvidence]).
 */
interface EngineSessionQuery {
    suspend fun session(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
    ): EngineSessionSnapshot?

    /** The last [limit] messages, ordered oldest-first (as served). */
    suspend fun messages(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
        limit: Int = 8,
    ): List<EngineMessageView>
}

/**
 * Evidence from the REAL engine session API, through an injected query seam.
 *
 * Workspace identity is deliberately NOT resolved here: a workspace id is
 * minted per engine process (P1-11) and dies with it, so an id from an older
 * generation cannot be used to answer anything. The seam implementation is the
 * one that knows how to resolve a CURRENT id for this engine key; when it
 * cannot, it throws and this port reports UNAVAILABLE - the engine can say
 * nothing about a run whose process is gone.
 *
 * CANCELLATION IS NOT EVIDENCE. A cancelled caller is signalled with a
 * [kotlinx.coroutines.CancellationException]; converting that into UNAVAILABLE
 * or INCOMPLETE would let the reconciler persist a durable UNKNOWN for a run
 * nobody actually asked about. Both lookups therefore rethrow cancellation
 * untouched ([runCatchingNonCancellation]) and re-check the caller's liveness
 * before a verdict is handed back.
 */
class EngineSessionEvidence(
    private val query: EngineSessionQuery,
    private val log: (String) -> Unit = { AppLog.i("EngineEvidence", it) },
) : ExecutionEvidencePort {

    override suspend fun probe(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
    ): EngineEvidence {
        // No verdict - not even the blank-session one below - is produced for a
        // caller that was already cancelled on entry.
        currentCoroutineContext().ensureActive()
        if (sessionId.isBlank()) {
            // The run never opened a session. This is NOT "not started": an
            // engine accept that crashed before creating a session looks the
            // same. AMBIGUOUS is the honest answer, and the reconciler's own
            // ack state is what distinguishes UNSENT from send_ambiguous.
            return EngineEvidence(
                result = ReconciliationResult.INCOMPLETE,
                detail = "engine: no session was ever opened for this run",
            )
        }
        val snap = runCatchingNonCancellation {
            query.session(engineKeyToken, workspacePath, sessionId, generation)
        }.getOrElse { t ->
            return EngineEvidence(
                result = ReconciliationResult.UNAVAILABLE,
                detail = "engine query failed (${t.javaClass.simpleName})",
            )
        }
        // A cancelled caller is NOT an evidence verdict. runCatchingNonCancellation
        // above rethrows CancellationException, and this checkpoint covers the
        // loader that blocks through cancellation and still returns a value:
        // the reconciler must never receive evidence computed for a dead caller.
        currentCoroutineContext().ensureActive()
        if (snap == null) {
            return EngineEvidence(
                result = ReconciliationResult.NO_EVIDENCE,
                detail = "engine: session absent at query time (cannot separate " +
                    "never-started from deleted)",
            )
        }
        if (snap.isBusy) {
            return EngineEvidence(
                result = ReconciliationResult.CONFIRMED,
                terminalLifecycle = ExecutionLifecycle.RUNNING,
                detail = "engine session busy (${snap.messageCount} messages)",
            )
        }
        val msgs = runCatchingNonCancellation {
            query.messages(engineKeyToken, workspacePath, sessionId, generation = generation)
        }.getOrElse { t ->
            return EngineEvidence(
                result = ReconciliationResult.INCOMPLETE,
                detail = "engine session present, history unreadable (${t.javaClass.simpleName})",
            )
        }
        // Same rule as the session lookup above: a cancelled caller is never
        // converted into "history unreadable", and a history read that returned
        // despite cancellation is discarded rather than classified.
        currentCoroutineContext().ensureActive()
        val last = msgs.lastOrNull()
        if (last == null) {
            return EngineEvidence(
                result = ReconciliationResult.NO_EVIDENCE,
                detail = "engine session present with no recorded messages",
            )
        }
        if (last.role != "assistant") {
            // The user prompt is the newest message: the engine recorded the
            // prompt but no assistant reply. Accept-then-crash mid-turn is
            // exactly this shape, and resending it blindly is forbidden.
            return EngineEvidence(
                result = ReconciliationResult.INCOMPLETE,
                detail = "engine: prompt present without an assistant reply",
            )
        }
        return when (val reason = last.finishReason) {
            null -> EngineEvidence(
                result = ReconciliationResult.PLAUSIBLE_BUT_UNPROVEN,
                detail = "engine: assistant message without a terminal finish",
            )
            "error" -> EngineEvidence(
                result = ReconciliationResult.CONFIRMED,
                terminalLifecycle = ExecutionLifecycle.FAILED,
                detail = "engine finish reason: error",
            )
            else -> EngineEvidence(
                result = ReconciliationResult.CONFIRMED,
                terminalLifecycle = ExecutionLifecycle.COMPLETED,
                detail = "engine finish reason: $reason",
            )
        }
    }
}

