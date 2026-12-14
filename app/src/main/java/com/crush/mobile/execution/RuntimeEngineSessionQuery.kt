package com.crush.mobile.execution

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * P2 production wiring (2026-12-12): the [EngineSessionQuery] the app runs
 * against its LIVE engine instances.
 *
 * WHY EVERY CHECK THROWS INSTEAD OF ANSWERING:
 * a run's session id is only meaningful inside the engine PROCESS that minted
 * it. The workspace id dies with the process (the PATH is the durable
 * identity, P1-11), so answering "session absent" from a different generation
 * would let the reconciler prove LOST from a question that was never asked -
 * the forbidden inference this whole framework exists to prevent. Each
 * unprovable condition therefore throws, and [EngineSessionEvidence] maps any
 * throw to UNAVAILABLE ("the engine can say nothing"), never to LOST.
 *
 * The checks, in order:
 *  1. the binding token must resolve to a real instance key; a malformed
 *     project token fails closed rather than silently reading as legacy;
 *  2. the run must have been minted by the CURRENT engine generation (cold
 *     start has none - nothing is provable before the engine runs);
 *  3. the instance's engine child must be alive right now;
 *  4. only then is the deterministic path-derived workspace id queried. If
 *     this process never opened that workspace the engine errors, which the
 *     caller maps to UNAVAILABLE - still no guess.
 *
 * Every answer is returned only to a caller that is still live. The loaders are
 * injected (and a blocking HTTP call can complete after cancellation), so each
 * query re-checks the coroutine before answering: cancellation is propagated,
 * never turned into a session observation.
 *
 * Everything here is lambda-injected: the class holds no Android types, so
 * the decision logic is pinned by plain JVM tests. The wiring in
 * `AppContainer` supplies the engine registry peek, the UDS socket path and
 * the Crush HTTP calls.
 */
class RuntimeEngineSessionQuery(
    private val instanceKeyForToken: (String) -> String,
    private val engineAliveFor: (String) -> Boolean,
    private val currentGeneration: (instanceKey: String) -> Long,
    private val workspaceIdForPath: (String) -> String,
    private val loadSessions: suspend (instanceKey: String, workspaceId: String) -> List<EngineSessionSnapshot>,
    private val loadMessages: suspend (
        instanceKey: String,
        workspaceId: String,
        sessionId: String,
    ) -> List<EngineMessageView>,
) : EngineSessionQuery {

    override suspend fun session(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
    ): EngineSessionSnapshot? {
        val key = answeredBy(engineKeyToken, generation)
        val workspaceId = workspaceIdForPath(workspacePath)
        val sessions = loadSessions(key, workspaceId)
        // The loader is injected and a blocking transport can return after the
        // caller was cancelled. An answer is only valid for a live caller:
        // proving absence for a dead one would become a durable LOST upstream.
        currentCoroutineContext().ensureActive()
        return sessions.firstOrNull { it.id == sessionId }
    }

    override suspend fun messages(
        engineKeyToken: String,
        workspacePath: String,
        sessionId: String,
        generation: Long?,
        limit: Int,
    ): List<EngineMessageView> {
        val key = answeredBy(engineKeyToken, generation)
        val workspaceId = workspaceIdForPath(workspacePath)
        // The adapter's contract is the LAST messages; Crush serves the whole
        // history oldest-first, so bound it here rather than at the caller.
        val messages = loadMessages(key, workspaceId, sessionId)
        currentCoroutineContext().ensureActive()
        return messages.takeLast(limit.coerceAtLeast(1))
    }

    /**
     * The fail-closed admission check. Returns the instance key to query, or
     * throws when the engine cannot honestly answer for this run.
     */
    private fun answeredBy(engineKeyToken: String, generation: Long?): String {
        val key = instanceKeyForToken(engineKeyToken)
        val current = currentGeneration(key)
        if (generation == null || generation != current) {
            throw IllegalStateException(
                "run was minted by engine generation ${generation ?: "unknown"}, " +
                    "the engine now running is generation $current: session unprovable"
            )
        }
        if (!engineAliveFor(key)) {
            throw IllegalStateException("engine instance '$key' is not running")
        }
        return key
    }

    companion object {
        /**
         * The SAME derivation `WorkspaceManager.open` sends to the engine
         * (UUID.nameUUIDFromBytes of the path). Kept as one pure function so
         * the two sides cannot drift: the engine keys a workspace by PATH, so
         * the id is a stable label for that path, not a per-call value.
         */
        fun workspaceIdForPath(path: String): String =
            java.util.UUID.nameUUIDFromBytes(path.toByteArray()).toString()
    }
}
