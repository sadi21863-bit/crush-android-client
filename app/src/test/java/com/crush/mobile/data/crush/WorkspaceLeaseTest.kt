package com.crush.mobile.data.crush

import com.crush.mobile.engine.EngineGeneration
import com.crush.mobile.engine.EngineInstanceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the 404 that made every send fail.
 *
 * Crush reaps an unattached workspace in about 30 seconds (measured on the
 * reference device), so a workspace id cached at bootstrap is normally already
 * dead by the time the user hits send. These tests pin the decision that the
 * send path uses to decide whether the cached id can be trusted.
 *
 * The bias is deliberate: a redundant re-attach costs one idempotent POST,
 * whereas trusting a stale id silently swallows the user's message.
 */
class WorkspaceLeaseTest {

    @Test
    fun `just attached is fresh`() {
        assertTrue(WorkspaceLease.isFresh(lastAttachedAtMs = 1_000L, nowMs = 1_000L))
    }

    @Test
    fun `fresh just inside the window`() {
        assertTrue(WorkspaceLease.isFresh(lastAttachedAtMs = 0L, nowMs = 14_999L))
    }

    @Test
    fun `stale past the measured reap boundary`() {
        assertFalse(WorkspaceLease.isFresh(lastAttachedAtMs = 0L, nowMs = 30_000L))
    }

    @Test
    fun `unknown attach time reattaches`() {
        // Fails closed: we cannot prove freshness, so we re-attach.
        assertFalse(WorkspaceLease.isFresh(lastAttachedAtMs = null, nowMs = 5_000L))
    }

    @Test
    fun `backwards clock reattaches`() {
        assertFalse(WorkspaceLease.isFresh(lastAttachedAtMs = 10_000L, nowMs = 9_000L))
    }

    @Test
    fun `zero window always reattaches`() {
        assertFalse(WorkspaceLease.isFresh(lastAttachedAtMs = 5_000L, nowMs = 5_000L, freshSec = 0))
    }

    @Test
    fun `window is shorter than the reap so a fresh id cannot expire mid-send`() {
        // If FRESH_SEC ever reached the ~30s reap, a user could pause between the
        // freshness check and the POST and 404 anyway.
        assertTrue(
            "FRESH_SEC must stay well inside the 30s reap window",
            WorkspaceLease.FRESH_SEC <= 20
        )
    }

    @Test
    fun `workspace-gone gets a human explanation`() {
        assertEquals(
            "The engine released the workspace. Retrying...",
            WorkspaceLease.explainReattach(
                "HTTP 404 on /v1/workspaces/x/agent: {\"message\":\"workspace not found\"}"
            )
        )
    }

    @Test
    fun `other errors are not mislabelled as a workspace problem`() {
        assertEquals("Send failed", WorkspaceLease.explainReattach("HTTP 500 internal"))
        assertEquals("Send failed", WorkspaceLease.explainReattach(null))
    }

    @Test
    fun `workspace-not-found is matched case-insensitively`() {
        assertEquals(
            "The engine released the workspace. Retrying...",
            WorkspaceLease.explainReattach("WORKSPACE NOT FOUND")
        )
    }

    // ---------------------------------------------------------------------
    // Per-engine lease rule (P1-11 isolation). The process-global counter was
    // removed: the token pins `(instance, run)`, and the per-engine clock is
    // pinned in WorkspaceGenerationIsolationTest.
    // ---------------------------------------------------------------------

    private fun engine(key: String, run: Long) = EngineGeneration(EngineInstanceId(key), run)

    @Test
    fun `a lease minted by the previous run of the same engine is dead even when fresh`() {
        val current = engine("pA", run = 2)
        val previous = WorkspaceLeaseToken(engine("pA", run = 1), attachedAtMs = 1_000L)
        assertFalse(WorkspaceLease.isUsable(previous, current, nowMs = 1_001L))
    }

    @Test
    fun `a lease minted by the current run is usable inside the freshness window`() {
        val current = engine("pA", run = 2)
        val lease = WorkspaceLeaseToken(current, attachedAtMs = 1_000L)
        assertTrue(WorkspaceLease.isUsable(lease, current, nowMs = 1_001L))
    }

    @Test
    fun `the same run number on another engine is rejected`() {
        // Two project engines are routinely on run 1 at the same time; the
        // numeric value must never be treated as an identity.
        val leaseA = WorkspaceLeaseToken(engine("pA", run = 1), attachedAtMs = 1_000L)
        assertFalse(WorkspaceLease.isUsable(leaseA, engine("pB", run = 1), nowMs = 1_001L))
    }

    @Test
    fun `unknown lease fails closed`() {
        assertFalse(
            WorkspaceLease.isUsable(null, engine("pA", run = 1), nowMs = 1_000L)
        )
    }
}
