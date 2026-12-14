package com.crush.mobile.ui.screens.chat

/**
 * P4 recovery (2026-12-12): decides when a bound chat must throw away its
 * engine-derived handles and re-bootstrap.
 *
 * Crush reports the SENTINEL port 1 for every engine process, so a supervisor
 * restart produces `Running(port = 1)` indistinguishable from the dead
 * instance, and bindEngine's old `p != port` check never fired. The workspace
 * id is minted per engine PROCESS (the path is the durable identity), so the
 * app kept addressing a workspace the new process had not created: measured
 * twice as HTTP 409 "client not attached" and a UI wedged on "Starting the
 * agent..." until a cold restart.
 *
 * The engine GENERATION (the owning supervisor's per-instance run clock,
 * advanced once per successful engine start) is what distinguishes the two
 * runs. Pure so this dangerous decision is pinned by tests without a live
 * engine.
 */
internal object EngineRebind {

    fun needsReset(
        boundPort: Int?,
        reportedPort: Int,
        boundGeneration: Long,
        currentGeneration: Long,
    ): Boolean = boundPort != reportedPort || boundGeneration != currentGeneration
}
