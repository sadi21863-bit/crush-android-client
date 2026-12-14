package com.crush.mobile.execution

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2/P4 (2026-12-14): APPLICATION PROCESS DEATH during an unresolved stop.
 *
 * What death actually means here: every process-scoped object - the
 * [RunLeaseRegistry] above all - is GONE. No in-memory lease, no cancel
 * coroutine, no outcome that was waiting to be delivered. The only surviving
 * facts are the durable execution row and whatever the engine can still prove.
 * This test class therefore constructs no registry at all: the
 * [ExecutionReconciler] is the whole recovery authority, exactly as it is in a
 * cold start.
 *
 * The properties pinned:
 *  - a row left in CANCELLING is reconciled by EVIDENCE, never by the fact that
 *    somebody had pressed Stop before the process died (no assumed stop, no
 *    assumed completion, no LOST);
 *  - an evidence gap stays UNKNOWN and stable across a second death;
 *  - when the engine does answer, its answer decides (completed vs absent).
 *
 * The in-memory DAO mirrors the production SQL guards, so a write the real
 * database would reject cannot make a test pass.
 */
class ProcessDeathRecoveryTest {

    private fun row(
        id: String,
        phase: ExecutionLifecycle,
        sessionId: String = "sess-1",
    ) = ExecutionEntity(
        executionId = id,
        runId = "run-$id",
        sessionId = sessionId,
        engineKeyToken = "legacy",
        workspacePath = "/ws",
        engineGeneration = 3L,
        phase = phase.name,
        createdAtMs = 1L,
        updatedAtMs = 1L,
        ackState = ExecutionAckState.ACKED.name,
    )

    /** The evidence the engine can still give for one session. */
    private class EvidenceBySession(
        private val bySession: Map<String, EngineEvidence>,
    ) : ExecutionEvidencePort {
        override suspend fun probe(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
        ): EngineEvidence = bySession.getValue(sessionId)
    }

    @Test
    fun `process death during an unresolved stop is UNKNOWN, never a stop or a completion`() = runTest {
        // The row a real crash leaves behind: the stop was requested, the server
        // never confirmed it, and then the process died.
        val dao = RecordingExecutionDao(listOf(row("pd1", ExecutionLifecycle.CANCELLING)))

        val summary = ExecutionReconciler(dao, clock = { 9_000L }).reconcile()

        assertEquals("the dead process' question is left open", 1, summary.unknown)
        assertEquals("a crash is not proof the turn finished", 0, summary.completed)
        assertEquals("a crash is not proof the run was lost", 0, summary.lost)
        assertEquals("a stop was already sent; it is not a send ambiguity", 0, summary.ambiguous)
        assertEquals("nor an unsent intent", 0, summary.unsent)

        val stored = dao.stored("pd1")!!
        assertEquals(ExecutionLifecycle.UNKNOWN.name, stored.phase)
        assertEquals("recovery:evidence_unavailable", stored.terminalReason)
        assertEquals(
            "the only write names an evidence gap, not a cancellation outcome",
            listOf("markUnknown:pd1:recovery:evidence_unavailable"),
            dao.writes,
        )
    }

    @Test
    fun `a second process death keeps the post-mortem UNKNOWN stable`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("pd2", ExecutionLifecycle.CANCELLING)))
        val first = ExecutionReconciler(dao, clock = { 9_000L }).reconcile()
        assertEquals(1, first.unknown)
        val writesAfterFirst = dao.writes.toList()
        val decided = dao.stored("pd2")!!

        // Death before the user ever saw anything, then a fresh process.
        val second = ExecutionReconciler(dao, clock = { 20_000L }).reconcile()

        assertEquals("the re-adopted outcome is the same answer", 1, second.unknown)
        assertEquals(
            "a decided unknown is not rewritten by a later process",
            writesAfterFirst,
            dao.writes,
        )
        assertEquals(decided, dao.stored("pd2"))
    }

    @Test
    fun `the engine's answer, not the crash, decides a post-mortem stop`() = runTest {
        val dao = RecordingExecutionDao(
            listOf(
                row("done", ExecutionLifecycle.CANCELLING, sessionId = "sess-done"),
                row("gone", ExecutionLifecycle.CANCELLING, sessionId = "sess-gone"),
            )
        )
        val evidence = EvidenceBySession(
            mapOf(
                "sess-done" to EngineEvidence(
                    result = ReconciliationResult.CONFIRMED,
                    terminalLifecycle = ExecutionLifecycle.COMPLETED,
                    detail = "engine finish reason: end_turn",
                ),
                "sess-gone" to EngineEvidence(
                    result = ReconciliationResult.CONFIRMED,
                    terminalLifecycle = null,
                    detail = "history: no live execution",
                ),
            )
        )

        val summary = ExecutionReconciler(dao, evidence, clock = { 9_000L }).reconcile()

        assertEquals(1, summary.completed)
        assertEquals(1, summary.lost)
        assertEquals(0, summary.unknown)
        assertEquals(
            "a completed run is not downgraded because a stop was pending",
            ExecutionLifecycle.COMPLETED.name,
            dao.stored("done")!!.phase,
        )
        assertEquals(
            "confirmed absence is the only evidence-backed loss",
            ExecutionLifecycle.LOST.name,
            dao.stored("gone")!!.phase,
        )
        assertTrue(
            "the completion recorded is the engine's, not a guess",
            dao.stored("done")!!.terminalReason!!.startsWith("engine finish reason"),
        )
        assertFalse(
            "nothing here may claim a cancellation outcome",
            dao.writes.any { it.contains("cancel", ignoreCase = true) },
        )
    }
}
