package com.crush.mobile.execution

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 (2026-12-13): the explicit run-lease lifecycle.
 *
 * The shipped defect this replaces: `stopStreaming()` called `abandonRun()`
 * BEFORE asking the engine to cancel, so the container reported the engine idle
 * while the server-side cancellation was unresolved. A switch, a session reuse
 * or a new run could then start against an engine still working, and a
 * recreated ViewModel forgot the pending stop entirely.
 *
 * Every test is deterministic: virtual time only, a controllable canceller, no
 * sleeps. The assertions are on BEHAVIOUR (state transitions, number of POSTs,
 * hold transitions), never on absence-of-crash.
 */
class RunLeaseRegistryTest {

    /** Records every cancel POST and lets a test decide when/how it resolves. */
    private class Canceller {
        val calls = mutableListOf<RunIdentity>()
        var onCancel: suspend (RunIdentity) -> Unit = { }

        suspend fun cancel(identity: RunIdentity) {
            calls += identity
            onCancel(identity)
        }
    }

    private fun identity(
        instanceKey: String = "pA",
        turnId: String = "turn-1",
        generation: Long = 7L,
        workspaceId: String = "ws-1",
        sessionId: String = "sess-1",
        runId: String = "run-1",
    ) = RunIdentity(
        projectId = "project-a",
        instanceKey = instanceKey,
        engineGeneration = generation,
        workspaceId = workspaceId,
        sessionId = sessionId,
        turnId = turnId,
        executionId = "exec-1",
        runId = runId,
        port = 1,
    )

    private class Harness(scope: TestScope, val canceller: Canceller) {
        var generation = 7L
        val holds = mutableListOf<Pair<String, Boolean>>()
        val outcomes = mutableListOf<CancellationOutcome>()
        /**
         * Eager test scope: `backgroundScope.launch` alone stays queued until
         * the test body suspends, so `advanceUntilIdle()` would never start the
         * registry's cancel coroutine. Overriding the dispatcher with the test
         * scheduler keeps virtual time (and `advanceTimeBy`) while starting the
         * launch immediately.
         */
        private val eager = CoroutineScope(
            scope.backgroundScope.coroutineContext + UnconfinedTestDispatcher(scope.testScheduler)
        )
        val registry = RunLeaseRegistry(
            generationOf = { generation },
            scope = eager,
            cancelOnServer = { canceller.cancel(it) },
            cancelDeadlineMs = 15_000L,
            onHoldChanged = { key, held -> holds += key to held },
        )
    }

    private fun TestScope.harness(): Harness {
        val h = Harness(this, Canceller())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            h.registry.outcomes.collect { h.outcomes += it }
        }
        runCurrent()
        return h
    }    private fun Harness.acquire(key: String = "pA", turnId: String = "turn-1"): RunLeaseRef {
        val grant = registry.acquire(key, turnId)
        return (grant as RunLeaseGrant.Granted).ref
    }

    @Test
    fun `a confirmed server cancel moves the lease to CANCELLED and releases the hold`() = runTest {
        val h = harness()
        val gate = CompletableDeferred<Unit>()
        h.canceller.onCancel = { gate.await() }
        val ref = h.acquire()
        assertTrue(h.registry.bindIdentity(ref, identity()))
        assertTrue("hold taken on acquire", h.registry.isHeld("pA"))

        assertTrue(h.registry.requestCancellation(ref))
        assertEquals(
            "the lease must stay CANCELLING while the POST is unresolved",
            RunLeaseState.CANCELLING,
            h.registry.peek("pA").state,
        )
        assertTrue("the engine stays held during cancellation", h.registry.isHeld("pA"))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("cancel_confirmed", h.registry.peek("pA").detail)
        assertEquals("exactly one POST", 1, h.canceller.calls.size)
        assertEquals("run-1", h.canceller.calls[0].runId)
        assertFalse("the holder must be free after confirmation", h.registry.isHeld("pA"))
        assertEquals(listOf("pA" to true, "pA" to false), h.holds)
        assertEquals(1, h.outcomes.size)
        assertEquals(RunLeaseState.CANCELLED, h.outcomes[0].state)
    }

    @Test
    fun `an unreachable engine becomes CANCELLATION_UNKNOWN and quarantines the session`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        h.registry.requestCancellation(ref)
        advanceUntilIdle()

        val view = h.registry.peek("pA")
        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, view.state)
        assertTrue(
            "a failed cancel is never reported as success: ${view.detail}",
            view.detail!!.startsWith("cancel_failed"),
        )
        assertFalse("unknown still releases the instance key", h.registry.isHeld("pA"))
        assertTrue(
            "the run's session must not be reused",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
        assertFalse(
            "another session is not implicated",
            h.registry.isSessionQuarantined("pA", "sess-2"),
        )
    }

    @Test
    fun `a cancellation request that times out is UNKNOWN, never CANCELLED`() = runTest {
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        h.registry.requestCancellation(ref)
        advanceTimeBy(14_000L)
        runCurrent()
        assertEquals(
            "the lease must still be held before the deadline",
            RunLeaseState.CANCELLING,
            h.registry.peek("pA").state,
        )
        assertTrue(h.registry.isHeld("pA"))

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, h.registry.peek("pA").state)
        assertEquals("cancel_timeout", h.registry.peek("pA").detail)
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))
    }

    @Test
    fun `a second run is refused while the first holds the instance`() = runTest {
        val h = harness()
        h.acquire()
        val refused = h.registry.acquire("pA", "turn-2")
        assertTrue(
            "one engine instance holds one run at a time",
            refused is RunLeaseGrant.Refused,
        )
    }

    @Test
    fun `a new run is refused while a cancellation is unresolved`() = runTest {
        val h = harness()
        val gate = CompletableDeferred<Unit>()
        h.canceller.onCancel = { gate.await() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        runCurrent()

        val refused = h.registry.acquire("pA", "turn-2")
        assertTrue("a new run must not be granted while cancelling", refused is RunLeaseGrant.Refused)
        val why = (refused as RunLeaseGrant.Refused).reason
        assertTrue("the refusal must say why: $why", why.contains("still stopping"))

        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(h.registry.acquire("pA", "turn-2") is RunLeaseGrant.Granted)
    }

    @Test
    fun `a local release cannot free a lease while its cancellation is unresolved`() = runTest {
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        runCurrent()

        assertTrue(
            "a turn unwind must not drop a CANCELLING lease",
            !h.registry.release(ref),
        )
        assertTrue(h.registry.hasUnresolvedCancellation("pA"))
        assertTrue(h.registry.isHeld("pA"))
        assertEquals(
            "the hold must not be cleared while the outcome is unknown",
            listOf("pA" to true),
            h.holds,
        )
    }

    @Test
    fun `a duplicate stop never fires a second cancel POST`() = runTest {
        val h = harness()
        val gate = CompletableDeferred<Unit>()
        h.canceller.onCancel = { gate.await() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        assertTrue(h.registry.requestCancellation(ref))
        assertFalse("a second request is refused", h.registry.requestCancellation(ref))
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("nor after it settled", h.registry.requestCancellation(ref))
        assertEquals(1, h.canceller.calls.size)
    }

    @Test
    fun `a late RUN_COMPLETE settles a cancellation in flight`() = runTest {
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        runCurrent()

        assertTrue(h.registry.onRunComplete("pA", "run-1"))
        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("run_complete", h.registry.peek("pA").detail)
        assertFalse(h.registry.isHeld("pA"))
        assertFalse(
            "the engine's own completion is positive evidence, not a quarantine",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
    }

    @Test
    fun `a cancellation response arriving after a newer terminal event cannot rewrite it`() = runTest {
        val h = harness()
        val gate = CompletableDeferred<Unit>()
        h.canceller.onCancel = { gate.await(); throw IOException("late failure") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        assertEquals(
            "the cancel POST is still in flight",
            RunLeaseState.CANCELLING,
            h.registry.peek("pA").state,
        )

        // The engine proves the run is over BEFORE the cancel POST resolves.
        assertTrue(h.registry.onRunComplete("pA", "run-1"))
        assertEquals("run_complete", h.registry.peek("pA").detail)

        gate.complete(Unit) // the late cancel now fails
        advanceUntilIdle()
        val view = h.registry.peek("pA")
        assertEquals(RunLeaseState.CANCELLED, view.state)
        assertEquals("the newer outcome is authoritative", "run_complete", view.detail)
        assertFalse(
            "a proven completion must not become quarantined",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
    }

    @Test
    fun `a run_complete for another run cannot settle this lease`() = runTest {
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity(runId = "run-1"))
        h.registry.requestCancellation(ref)
        runCurrent()

        assertFalse(
            "a superseded run's completion is not this lease's evidence",
            h.registry.onRunComplete("pA", "run-0"),
        )
        assertEquals(RunLeaseState.CANCELLING, h.registry.peek("pA").state)
        assertTrue(h.registry.isHeld("pA"))
    }

    @Test
    fun `the session quarantine lifts when the engine generation changes`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("no engine") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity(generation = 7L))
        h.registry.requestCancellation(ref)
        advanceUntilIdle()
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))

        // A new engine process cannot host the old run: the quarantine retires.
        h.generation = 8L
        assertFalse(h.registry.isSessionQuarantined("pA", "sess-1"))
    }

    @Test
    fun `a stale-generation identity cannot be bound to the lease`() = runTest {
        val h = harness()
        val ref = h.acquire()
        assertFalse(
            "the identity must carry the generation captured at acquire",
            h.registry.bindIdentity(ref, identity(generation = 6L)),
        )
        assertTrue(h.registry.bindIdentity(ref, identity(generation = 7L)))
        assertFalse(
            "a second, different identity is refused",
            h.registry.bindIdentity(ref, identity(generation = 7L, workspaceId = "ws-2")),
        )
    }

    @Test
    fun `a stop before the identity is frozen completes locally as nothing posted`() = runTest {
        val h = harness()
        val ref = h.acquire()
        assertTrue(h.registry.cancelNothingPosted(ref))
        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("nothing_posted", h.registry.peek("pA").detail)
        assertEquals("no POST for a run that never reached the engine", 0, h.canceller.calls.size)
        assertFalse(h.registry.isHeld("pA"))
    }

    @Test
    fun `a detached RUNNING lease is UNKNOWN and quarantines the session`() = runTest {
        // The screen left mid-run: the engine may still be working, so the
        // container must not silently forget it.
        val h = harness()
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        assertTrue(h.registry.abandonOnDetach(ref))
        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, h.registry.peek("pA").state)
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))
        assertFalse(h.registry.isHeld("pA"))
    }

    @Test
    fun `a detached CANCELLING lease is left to the container`() = runTest {
        // The ViewModel that pressed Stop is gone; its cancel must not be.
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        runCurrent()

        assertFalse("detach is not a decision about a cancel in flight", h.registry.abandonOnDetach(ref))
        assertEquals(RunLeaseState.CANCELLING, h.registry.peek("pA").state)
        assertTrue(h.registry.isHeld("pA"))
    }

    @Test
    fun `engine shutdown proves the run cannot continue`() = runTest {
        val h = harness()
        h.canceller.onCancel = { awaitCancellation() }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        runCurrent()

        h.registry.onEngineStopped("pA")
        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("engine_stopped", h.registry.peek("pA").detail)
        assertFalse(h.registry.isHeld("pA"))
    }

    @Test
    fun `a natural turn end releases only a RUNNING lease`() = runTest {
        val h = harness()
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        assertTrue(h.registry.release(ref))
        assertEquals(RunLeaseState.IDLE, h.registry.peek("pA").state)
        assertEquals(listOf("pA" to true, "pA" to false), h.holds)
        assertEquals("a natural end is not a cancellation outcome", 0, h.outcomes.size)
    }
}
