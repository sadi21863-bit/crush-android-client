package com.crush.mobile.execution

/**
 * P3 (2026-12-13): ONE engine run's immutable identity.
 *
 * WHY THIS EXISTS
 *
 * Turn identity used to be split across mutable ViewModel fields (`wsId`,
 * `sessionId`, `port`) and a `RunHandle` whose target fields were assigned by a
 * `freezeTarget()` call with no engine-generation component. A late frame from
 * an earlier engine process, a frame for another session on the same engine, or
 * a reattached workspace could therefore be attributed to the run currently on
 * screen. `RunHandle` is still the per-turn *stop* owner; this type is the
 * *identity* every consumer validates against.
 *
 * CONTRACT
 *
 *  - Captured BEFORE the run reaches the engine (before the POST), frozen once,
 *    immutable afterwards. Reconnection and workspace re-attach never mint a
 *    new one; a new run, retry or execution gets a new one.
 *  - [engineGeneration] is the engine instance's generation at capture time,
 *    read from [EngineGenerationSource]. Production points that source at the
 *    owning supervisor's per-instance run clock (through
 *    `WorkspaceManager.currentEngineGeneration(instanceKey)`), the same clock
 *    that mints workspace leases and stamps the durable execution row. It is
 *    NOT a process-global counter: restarting project A cannot move project
 *    B's identity. This field rejects stale-generation frames and cancellation
 *    requests in memory; the durable row keeps its own column so the C1-C3
 *    recovery contract is unchanged.
 *  - [instanceKey] is the engine instance identity ("" legacy, "chat" pool,
 *    "p<uuid8>" project) and is what isolates sockets, state dirs and sessions.
 *  - [projectId] is the project ROW id (null for legacy and the chat pool); the
 *    binding TOKEN is not an instance key and is deliberately never stored here.
 *  - [turnId], [executionId] and [runId] are three different facts and all three
 *    are needed: turn = this UI turn, execution = the durable intent row,
 *    run = the engine's wire run id. None may be inferred from another.
 */
data class RunIdentity(
    val projectId: String?,
    val instanceKey: String,
    val engineGeneration: Long,
    val workspaceId: String,
    val sessionId: String,
    val turnId: String,
    val executionId: String,
    val runId: String,
    val port: Int,
) {

    /**
     * True when [other] names the same engine process generation. Used to
     * decide whether a cached workspace id / session id still means anything.
     */
    fun sameEngineGenerationAs(other: RunIdentity): Boolean =
        instanceKey == other.instanceKey && engineGeneration == other.engineGeneration

    /**
     * P3 event gate: a frame may only be attributed to this run when its
     * generation is known AND matches, and its session - when the wire names
     * one - is this run's session.
     *
     * A null [identityGeneration] can never prove ownership of an identified
     * run, so it is rejected. A null [eventSessionId] is tolerated only for
     * frames that genuinely carry no session (the engine's anonymous MESSAGE
     * republishes do not); when they DO name a session it must match.
     */
    fun acceptsEvent(identityGeneration: Long?, eventSessionId: String?): Boolean {
        if (identityGeneration == null) return false
        if (identityGeneration != engineGeneration) return false
        if (!eventSessionId.isNullOrBlank() && eventSessionId != sessionId) return false
        return true
    }

    /**
     * P3 cancellation / history gate: the request must address the exact
     * workspace, session and port this run was posted to, on this instance's
     * current generation. A mismatch means the caller is holding a stale
     * target and must not be allowed to act on the engine.
     */
    fun acceptsTarget(
        instanceKey: String,
        engineGeneration: Long,
        workspaceId: String,
        sessionId: String,
        port: Int,
    ): Boolean =
        this.instanceKey == instanceKey &&
            this.engineGeneration == engineGeneration &&
            this.workspaceId == workspaceId &&
            this.sessionId == sessionId &&
            this.port == port
}

/**
 * P3: the engine instance's generation, behind a seam.
 *
 * Production currently reads the execution/adapter invalidation epoch for the
 * instance. The engine layer also owns an authoritative per-engine run clock
 * (`com.crush.mobile.engine.EngineRunGeneration`, read per instance through
 * `WorkspaceManager.currentEngineGeneration(instanceKey)`); repointing this
 * implementation (and `ExecutionEventAdapter.identityGenerationOf`) at that
 * clock changes no caller of [RunIdentity].
 *
 * A generation must be monotonic for one instance: equal values mean "the same
 * engine process as far as anything observable is concerned", different values
 * mean "an older process". It is deliberately opaque - never compared to the
 * durable generation stored with an execution row.
 */
fun interface EngineGenerationSource {
    fun generationOf(instanceKey: String): Long
}
