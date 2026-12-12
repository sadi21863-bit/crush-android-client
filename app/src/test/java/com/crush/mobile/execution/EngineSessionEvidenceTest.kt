package com.crush.mobile.execution

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P2: the production engine-evidence decision, driven for EVERY outcome the
 * recovery framework must handle. The query seam is faked, so each scenario is
 * deterministic - which is exactly what the real engine cannot guarantee under
 * failure injection (engine unreachable, mid-crash, ambiguous states).
 *
 * The vocabulary constraint under test:
 *  - CONFIRMED + RUNNING  -> the reconciler renders UNKNOWN (live but not
 *    attachable without the §7 atomic wrapper).
 *  - CONFIRMED + COMPLETED/FAILED -> the reconciler renders COMPLETED/FAILED.
 *  - every non-CONFIRMED verdict -> the reconciler renders UNKNOWN and never resends.
 *  - CONFIRMED + null terminal would render LOST, so the adapter must NEVER
 *    produce it (every non-provable case asserts INCOMPLETE/PLAUSIBLE/etc).
 *
 * NOT covered by the engine, by design of upstream v0.100.0, and therefore
 * never emitted: CONFIRMED_NOT_STARTED (session absence cannot be separated
 * from "lost") and CONFIRMED_CANCELLED (a user cancel is not a distinct
 * engine fact). Both are documented in the adapter's KDoc.
 */
class EngineSessionEvidenceTest {

    private class FakeQuery(
        private val session: EngineSessionSnapshot?,
        private val messages: List<EngineMessageView>? = emptyList(),
        private val sessionThrows: Throwable? = null,
        private val messagesThrows: Throwable? = null,
    ) : EngineSessionQuery {
        var sessionCalled = 0
            private set

        override suspend fun session(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
        ): EngineSessionSnapshot? {
            sessionCalled++
            sessionThrows?.let { throw it }
            return session
        }

        override suspend fun messages(
            engineKeyToken: String,
            workspacePath: String,
            sessionId: String,
            generation: Long?,
            limit: Int,
        ): List<EngineMessageView> {
            messagesThrows?.let { throw it }
            return messages ?: emptyList()
        }
    }

    private suspend fun evidence(
        query: EngineSessionQuery,
        sessionId: String = "sess-1",
    ) = EngineSessionEvidence(query).probe(
        engineKeyToken = "k1",
        workspacePath = "/ws",
        sessionId = sessionId,
        generation = 3L,
    )

    private fun snap(busy: Boolean, messages: Int = 1) =
        EngineSessionSnapshot(id = "sess-1", isBusy = busy, messageCount = messages)

    @Test
    fun `an engine query failure is UNAVAILABLE and never a guess`() = runTest {
        val ev = evidence(FakeQuery(null, sessionThrows = java.io.IOException("socket gone")))
        assertEquals(ReconciliationResult.UNAVAILABLE, ev.result)
    }

    @Test
    fun `an absent session is NO_EVIDENCE, not NOT_STARTED`() = runTest {
        val q = FakeQuery(null)
        val ev = evidence(q)
        assertEquals(ReconciliationResult.NO_EVIDENCE, ev.result)
        assertEquals("absence cannot separate never-started from lost", 1, q.sessionCalled)
    }

    @Test
    fun `a blank session id is INCOMPLETE because accept-then-crash looks the same`() = runTest {
        val ev = evidence(FakeQuery(EngineSessionSnapshot("x", false, 0)), sessionId = "")
        assertEquals(ReconciliationResult.INCOMPLETE, ev.result)
    }

    @Test
    fun `a busy session is CONFIRMED RUNNING`() = runTest {
        val ev = evidence(FakeQuery(snap(busy = true, messages = 3)))
        assertEquals(ReconciliationResult.CONFIRMED, ev.result)
        assertEquals(ExecutionLifecycle.RUNNING, ev.terminalLifecycle)
    }

    @Test
    fun `a quiet session with an unreadable history is INCOMPLETE`() = runTest {
        val ev = evidence(FakeQuery(snap(busy = false), messagesThrows = java.io.IOException("io")))
        assertEquals(ReconciliationResult.INCOMPLETE, ev.result)
    }

    @Test
    fun `a quiet session with no messages is NO_EVIDENCE`() = runTest {
        val ev = evidence(FakeQuery(snap(busy = false), messages = emptyList()))
        assertEquals(ReconciliationResult.NO_EVIDENCE, ev.result)
    }

    @Test
    fun `a prompt without an assistant reply is INCOMPLETE - never blindly resent`() = runTest {
        // The accept-then-crash shape: the engine recorded the user prompt but
        // no assistant turn. Resending would duplicate side effects.
        val ev = evidence(FakeQuery(snap(busy = false), messages = listOf(EngineMessageView("user"))))
        assertEquals(ReconciliationResult.INCOMPLETE, ev.result)
    }

    @Test
    fun `an assistant message without a terminal finish is PLAUSIBLE_BUT_UNPROVEN`() = runTest {
        val ev = evidence(
            FakeQuery(snap(busy = false), messages = listOf(EngineMessageView("assistant"))),
        )
        assertEquals(ReconciliationResult.PLAUSIBLE_BUT_UNPROVEN, ev.result)
    }

    @Test
    fun `a finish error is CONFIRMED FAILED`() = runTest {
        val ev = evidence(
            FakeQuery(
                snap(busy = false),
                messages = listOf(EngineMessageView("assistant", finishReason = "error")),
            ),
        )
        assertEquals(ReconciliationResult.CONFIRMED, ev.result)
        assertEquals(ExecutionLifecycle.FAILED, ev.terminalLifecycle)
    }

    @Test
    fun `a non-error finish is CONFIRMED COMPLETED`() = runTest {
        val ev = evidence(
            FakeQuery(
                snap(busy = false),
                messages = listOf(EngineMessageView("assistant", finishReason = "end_turn")),
            ),
        )
        assertEquals(ReconciliationResult.CONFIRMED, ev.result)
        assertEquals(ExecutionLifecycle.COMPLETED, ev.terminalLifecycle)
    }
}
