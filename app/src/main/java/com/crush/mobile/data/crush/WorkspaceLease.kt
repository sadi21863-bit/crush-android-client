package com.crush.mobile.data.crush

import com.crush.mobile.engine.EngineGeneration

/**
 * One successfully attached workspace, scoped to the engine run that minted
 * its id.
 *
 * Both halves travel together on purpose: the timestamp alone cannot see a
 * restart (an id attached 3 s before a restart is "fresh" and dead), and a
 * numeric generation alone cannot tell two independent engines' run 1 apart.
 */
data class WorkspaceLeaseToken(
    /** `(instance, run)` of the engine process that minted the cached id. */
    val engine: EngineGeneration,
    /** When the workspace was last attached under [engine]. */
    val attachedAtMs: Long,
)

/**
 * Why sends 404, established by measurement on the reference device.
 *
 * MEASURED, not assumed: a workspace created and then left alone is GONE after
 * roughly 30 seconds.
 *
 *     t=0s   ALIVE
 *     t=15s  ALIVE
 *     t=30s  GONE (404)
 *
 * Crush reaps a workspace that has no attached clients. So the sequence in the
 * UI was always doomed:
 *
 *   bootstrap -> workspace created -> "ready" shown
 *   ... user reads the screen, types a message ...        (30s+ elapsed)
 *   send -> POST /workspaces/{stale-id}/agent -> 404
 *
 * Every symptom already investigated was a red herring: it is not the port, not
 * the API key, not engine restarts, and not the send/re-bootstrap logic. The id
 * was already dead before send() ever ran.
 *
 * THE FIX: re-attach on every send. POST /workspaces is idempotent and keyed on
 * canonical path, so it returns a live workspace with the SAME id for the same
 * path. That makes the cached id safe to re-acquire rather than persist.
 *
 * Engine-generation half (P1-11): the lease ALSO pins the engine instance and
 * run that minted the id. A restart of one project engine must invalidate only
 * that engine's ids; see [WorkspaceLeaseToken] and [isCurrent].
 */
object WorkspaceLease {

    /** Comfortably inside the measured ~30s window. */
    const val FRESH_SEC = 15

    /** Whether an attached-and-current lease may skip the idempotent re-POST. */
    fun isUsable(
        lease: WorkspaceLeaseToken?,
        current: EngineGeneration,
        nowMs: Long,
        freshSec: Int = FRESH_SEC,
    ): Boolean = isCurrent(lease, current) && isFresh(lease?.attachedAtMs, nowMs, freshSec)

    /**
     * A lease is trustworthy for an engine run only when BOTH halves of the
     * token match: the instance identity AND the run number.
     *
     * Numeric equality alone is not enough. Every engine instance starts its
     * own clock at 0, so A and B are routinely on the same run number; an id
     * minted by A must never be accepted by B's manager just because both
     * read "run 1". Full-token equality is the isolation rule.
     *
     * Fails closed on a missing token (never opened/attached), exactly like
     * [isFresh] on an unknown timestamp.
     */
    fun isCurrent(lease: WorkspaceLeaseToken?, current: EngineGeneration): Boolean =
        lease != null && lease.engine == current

    /**
     * Whether the cached workspace id can still be trusted.
     *
     * Fails closed on an unknown timestamp: if we cannot prove the id is fresh,
     * re-attach. A redundant re-attach costs one cheap idempotent POST, whereas
     * trusting a stale id costs the user their message.
     */
    fun isFresh(lastAttachedAtMs: Long?, nowMs: Long, freshSec: Int = FRESH_SEC): Boolean {
        val last = lastAttachedAtMs ?: return false
        val age = nowMs - last
        // A backwards clock means we cannot reason about the age.
        if (age < 0) return false
        return age < freshSec * 1000L
    }

    /**
     * A user-visible message for a 404, so the app never shows a raw HTTP dump.
     *
     * The engine dropped the workspace mid-turn; this is recoverable and the
     * message must not read as a server fault.
     */
    fun explainReattach(error: String?): String =
        if (error != null && error.contains("workspace not found", ignoreCase = true)) {
            "The engine released the workspace. Retrying..."
        } else {
            "Send failed"
        }
}
