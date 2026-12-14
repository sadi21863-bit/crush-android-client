package com.crush.mobile.execution

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 (2026-12-13): coroutine cancellation must never be converted into a
 * durable execution outcome.
 *
 * The mechanism under test is the recovery/evidence chain:
 *
 *   ExecutionReconciler -> ExecutionEvidencePort -> EngineSessionEvidence
 *       -> EngineSessionQuery -> RuntimeEngineSessionQuery -> engine
 *
 * A cancelled caller is signalled with [CancellationException]. Every layer
 * must let it through untouched: the evidence adapter must not classify it as
 * UNAVAILABLE/INCOMPLETE, and the reconciler must not persist UNKNOWN for a
 * question it never got to ask. Genuine failures keep the existing fail-closed
 * mapping (UNAVAILABLE -> UNKNOWN), which the last tests pin as the contrast.
 *
 * All tests are deterministic and timer-free: the fakes cancel the coroutine
 * exactly at the suspension boundary a real network/DB call would expose, and
 * [RecordingExecutionDao] proves whether any durable write was even attempted.
 */
class ExecutionCancellationTest {

    private fun row(
        id: String,
        phase: ExecutionLifecycle = ExecutionLifecycle.RUNNING,
    ) = ExecutionEntity(
        executionId = id,
        runId = "run-$id",
        sessionId = "sess-1",
        engineKeyToken = "legacy",
        workspacePath = "/ws",
        engineGeneration = 3L,
        phase = phase.name,
        createdAtMs = 1L,
        updatedAtMs = 1L,
        ackState = ExecutionAckState.ACKED.name,
    )

    private fun reconciler(
        dao: ExecutionDao,
        evidence: ExecutionEvidencePort,
    ) = ExecutionReconciler(dao, evidence, clock = { 9_000L })

    /**
     * Query double with a controllable cancellation point. `cancelOn*` models
     * the real cancellation arriving while the caller is suspended in the
     * engine call; the fake cancels the ambient coroutine and throws exactly
     * what a cancelled suspend call throws.
     */
    private class FakeQuery(
        private val sessionResult: EngineSessionSnapshot? = null,
        private val messagesResult: List<EngineMessageView> = emptyList(),
        private val cancelOnSession: Boolean = false,
        private val cancelOnMessages: Boolean = false,
    ) : EngineSessionQuery {
        var sessionCalls = 0
            private set
        var messageCalls = 0
            private set

        override suspend fun session(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
        ): EngineSessionSnapshot? {
            sessionCalls++
            if (cancelOnSession) {
                currentCoroutineContext().job.cancel()
                throw CancellationException("cancelled during session lookup")
            }
            return sessionResult
        }

        override suspend fun messages(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
            limit: Int,
        ): List<EngineMessageView> {
            messageCalls++
            if (cancelOnMessages) {
                currentCoroutineContext().job.cancel()
                throw CancellationException("cancelled during message history lookup")
            }
            return messagesResult
        }
    }

    /** A genuine (non-cancellation) lookup failure. */
    private class FailingEvidence(private val failure: Throwable) : ExecutionEvidencePort {
        override suspend fun probe(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
        ): EngineEvidence = throw failure
    }

    /**
     * The client-bug shape this contract exists for: an evidence port that
     * treats CancellationException as a normal failure, marks it handled and
     * returns a verdict anyway. The reconciler must refuse that verdict.
     */
    private class SwallowingEvidence : ExecutionEvidencePort {
        var calls = 0
            private set

        override suspend fun probe(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
        ): EngineEvidence {
            calls++
            currentCoroutineContext().job.cancel()
            return EngineEvidence(
                result = ReconciliationResult.UNAVAILABLE,
                detail = "swallowed cancellation",
            )
        }
    }

    @Test
    fun `cancel during session lookup propagates and no outcome is persisted`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("c1")))
        val query = FakeQuery(cancelOnSession = true)

        val failure = failureOnDetachedJob {
            reconciler(dao, EngineSessionEvidence(query)).reconcile()
        }

        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
        assertEquals("the session lookup really ran", 1, query.sessionCalls)
        assertTrue("no durable write may be attempted: ${dao.attempts}", dao.attempts.isEmpty())
        assertEquals(ExecutionLifecycle.RUNNING.name, dao.stored("c1")!!.phase)
        assertNull(dao.stored("c1")!!.terminalReason)
    }

    @Test
    fun `cancel during message history lookup propagates and no outcome is persisted`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("c2")))
        val query = FakeQuery(
            sessionResult = EngineSessionSnapshot("sess-1", isBusy = false, messageCount = 1),
            cancelOnMessages = true,
        )

        val failure = failureOnDetachedJob {
            reconciler(dao, EngineSessionEvidence(query)).reconcile()
        }

        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
        assertEquals("the history lookup really ran", 1, query.messageCalls)
        assertTrue("no durable write may be attempted: ${dao.attempts}", dao.attempts.isEmpty())
        assertEquals(ExecutionLifecycle.RUNNING.name, dao.stored("c2")!!.phase)
    }

    @Test
    fun `a swallowed cancellation immediately before persistence never becomes UNKNOWN`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("c3")))
        val evidence = SwallowingEvidence()

        val failure = failureOnDetachedJob {
            reconciler(dao, evidence).reconcile()
        }

        assertEquals("the probe was consulted", 1, evidence.calls)
        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
        // The defect this pins: an UNAVAILABLE verdict returned under a
        // cancelled job must NOT be written as recovery:evidence_unavailable.
        assertTrue("no durable write may be attempted: ${dao.attempts}", dao.attempts.isEmpty())
        val stored = dao.stored("c3")!!
        assertEquals(ExecutionLifecycle.RUNNING.name, stored.phase)
        assertNull(stored.terminalReason)
    }

    @Test
    fun `a cancellation thrown by the evidence port is rethrown, not mapped to UNKNOWN`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("c4")))

        val failure = failureOnDetachedJob {
            reconciler(dao, FailingEvidence(CancellationException("stop pressed"))).reconcile()
        }

        // Without the rethrow this becomes EngineEvidence(UNAVAILABLE) and a
        // durable recovery:evidence_unavailable write.
        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
        assertTrue("no durable write may be attempted: ${dao.attempts}", dao.attempts.isEmpty())
        assertEquals(ExecutionLifecycle.RUNNING.name, dao.stored("c4")!!.phase)
    }

    @Test
    fun `cancellation between reading rows and deciding writes nothing`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("c5")))
        dao.beforeRecoverableRows = { currentCoroutineContext().job.cancel() }

        val failure = failureOnDetachedJob {
            // UnavailableEngineEvidence would answer UNAVAILABLE immediately;
            // the row must never reach it, let alone a durable UNKNOWN.
            reconciler(dao, UnavailableEngineEvidence).reconcile()
        }

        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
        assertTrue("no durable write may be attempted: ${dao.attempts}", dao.attempts.isEmpty())
        assertEquals(ExecutionLifecycle.RUNNING.name, dao.stored("c5")!!.phase)
    }

    @Test
    fun `a genuine probe failure still follows the fail-closed UNKNOWN path`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("fail")))

        val summary = reconciler(dao, FailingEvidence(IOException("socket gone"))).reconcile()

        assertEquals(ExecutionReconciler.Outcome.UNKNOWN, summary.recovered.single().outcome)
        assertEquals(0, summary.lost)
        assertEquals(
            listOf("markUnknown:fail:recovery:evidence_unavailable"),
            dao.writes,
        )
        val stored = dao.stored("fail")!!
        assertEquals(ExecutionLifecycle.UNKNOWN.name, stored.phase)
        assertEquals("recovery:evidence_unavailable", stored.terminalReason)
    }

    @Test
    fun `ambiguous engine history stays UNKNOWN and is never guessed`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("amb")))
        val query = FakeQuery(
            sessionResult = EngineSessionSnapshot("sess-1", isBusy = false, messageCount = 1),
            // A reply without a terminal finish: neither success nor failure.
            messagesResult = listOf(EngineMessageView(role = "assistant", finishReason = null)),
        )

        val summary = reconciler(dao, EngineSessionEvidence(query)).reconcile()

        assertEquals(ExecutionReconciler.Outcome.UNKNOWN, summary.recovered.single().outcome)
        val stored = dao.stored("amb")!!
        assertEquals(ExecutionLifecycle.UNKNOWN.name, stored.phase)
        assertEquals("recovery:evidence_plausible_but_unproven", stored.terminalReason)
        assertTrue(
            "ambiguous evidence must never claim a terminal outcome: ${dao.writes}",
            dao.writes.none { it.startsWith("markTerminal") || it.startsWith("markLost") },
        )
    }

    @Test
    fun `an active caller still persists a confirmed completion`() = runTest {
        val dao = RecordingExecutionDao(listOf(row("done")))
        val confirmed = object : ExecutionEvidencePort {
            override suspend fun probe(
                engineKeyToken: String,
                workspacePath: String,
                sessionId: String,
                generation: Long?,
            ) = EngineEvidence(
                result = ReconciliationResult.CONFIRMED,
                terminalLifecycle = ExecutionLifecycle.COMPLETED,
                detail = "engine finish reason: end_turn",
            )
        }

        val summary = reconciler(dao, confirmed).reconcile()

        assertEquals(ExecutionReconciler.Outcome.COMPLETED, summary.recovered.single().outcome)
        assertEquals(listOf("markTerminal:done:COMPLETED"), dao.writes)
        assertEquals(ExecutionLifecycle.COMPLETED.name, dao.stored("done")!!.phase)
    }

    @Test
    fun `a cancelled session list is never answered as a session`() = runTest {
        val query = RuntimeEngineSessionQuery(
            instanceKeyForToken = { "" },
            engineAliveFor = { true },
            currentGeneration = { _ -> 3L },
            workspaceIdForPath = RuntimeEngineSessionQuery::workspaceIdForPath,
            loadSessions = { _, _ ->
                currentCoroutineContext().job.cancel()
                listOf(EngineSessionSnapshot("sess-1", isBusy = true, messageCount = 1))
            },
            loadMessages = { _, _, _ -> emptyList() },
        )

        val failure = failureOnDetachedJob {
            query.session("legacy", "/ws", "sess-1", generation = 3L)
        }

        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
    }

    @Test
    fun `a cancelled history read is never answered as messages`() = runTest {
        val query = RuntimeEngineSessionQuery(
            instanceKeyForToken = { "" },
            engineAliveFor = { true },
            currentGeneration = { _ -> 3L },
            workspaceIdForPath = RuntimeEngineSessionQuery::workspaceIdForPath,
            loadSessions = { _, _ -> emptyList() },
            loadMessages = { _, _, _ ->
                currentCoroutineContext().job.cancel()
                listOf(EngineMessageView(role = "assistant", finishReason = "end_turn"))
            },
        )

        val failure = failureOnDetachedJob {
            query.messages("legacy", "/ws", "sess-1", generation = 3L)
        }

        assertTrue("cancellation must reach the caller, got $failure", failure is CancellationException)
    }
}
