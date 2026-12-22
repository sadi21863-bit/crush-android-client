package com.crush.mobile.execution

import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

        /** Option (c): the engine's answer to "is the run finished?" (idle). */
        var confirmCalls = 0
        var onConfirm: suspend (RunIdentity) -> Boolean = { true }

        suspend fun cancel(identity: RunIdentity) {
            calls += identity
            onCancel(identity)
        }

        suspend fun confirm(identity: RunIdentity): Boolean {
            confirmCalls++
            return onConfirm(identity)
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

    private class Harness(
        val canceller: Canceller,
        registryContext: CoroutineContext,
    ) {
        var generation = 7L

        /** Per-key override; an unset key reads [generation]. */
        val generationByKey = mutableMapOf<String, Long>()
        val holds = mutableListOf<Pair<String, Boolean>>()
        val outcomes = mutableListOf<CancellationOutcome>()
        /**
         * Eager by default: the unconfined dispatcher starts the registry's
         * cancel coroutine immediately while keeping virtual time (so
         * `advanceTimeBy` / `advanceUntilIdle` drive its `delay`s and timeouts).
         *
         * A QUEUED harness (standard dispatcher) is used when a test must move
         * the world between `requestCancellation` and the cancel POST.
         *
         * Both contexts are FOREGROUND (a fresh child `Job` of the background
         * scope's job, NOT `backgroundScope.coroutineContext` itself): work
         * carrying `backgroundScope`'s `BackgroundWork` marker is skipped by
         * `TestScope.advanceUntilIdle()` (coroutines-test 1.11 stops as soon as
         * no FOREGROUND event remains), so the cancel coroutine and its confirm
         * polling would never advance.
         */
        private val registryScope = CoroutineScope(registryContext)
        val registry = RunLeaseRegistry(
            generationOf = { key -> generationByKey[key] ?: generation },
            scope = registryScope,
            cancelOnServer = { canceller.cancel(it) },
            confirmRunFinished = { canceller.confirm(it) },
            cancelDeadlineMs = 15_000L,
            confirmDeadlineMs = 1_000L,
            confirmPollIntervalMs = 100L,
            onHoldChanged = { key, held -> holds += key to held },
        )
    }

    private fun TestScope.harness(queuedCancel: Boolean = false): Harness {
        val context = if (queuedCancel) {
            Job(backgroundScope.coroutineContext[Job]) +
                StandardTestDispatcher(testScheduler)
        } else {
            Job(backgroundScope.coroutineContext[Job]) +
                UnconfinedTestDispatcher(testScheduler)
        }
        val h = Harness(Canceller(), context)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            h.registry.outcomes.collect { h.outcomes += it }
        }
        runCurrent()
        return h
    }

    private fun Harness.acquire(key: String = "pA", turnId: String = "turn-1"): RunLeaseRef {
        val grant = registry.acquire(key, turnId)
        return (grant as RunLeaseGrant.Granted).ref
    }

    /**
     * One full ambiguous cancellation on [key]: acquire, freeze the identity,
     * ask to stop, and fail the server-side POST so the lease settles UNKNOWN
     * and the session is quarantined.
     */
    private fun TestScope.unresolvedCancel(
        h: Harness,
        sessionId: String,
        key: String = "pA",
    ) {
        val turnId = "turn-$sessionId"
        val grant = h.registry.acquire(key, turnId)
        if (grant is RunLeaseGrant.Refused) {
            fail("acquire for $sessionId must be granted: ${grant.reason}")
        }
        val ref = (grant as RunLeaseGrant.Granted).ref
        assertTrue(
            h.registry.bindIdentity(
                ref,
                identity(
                    instanceKey = key,
                    turnId = turnId,
                    generation = h.generationByKey[key] ?: h.generation,
                    sessionId = sessionId,
                    runId = "run-$sessionId",
                ),
            ),
        )
        assertTrue(h.registry.requestCancellation(ref))
        advanceUntilIdle()
        assertEquals(
            "every ambiguous cancel must settle as UNKNOWN, never CANCELLED",
            RunLeaseState.CANCELLATION_UNKNOWN,
            h.registry.peek(key).state,
        )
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
        assertEquals("cancel_confirmed_idle", h.registry.peek("pA").detail)
        assertEquals("exactly one POST", 1, h.canceller.calls.size)
        assertEquals("run-1", h.canceller.calls[0].runId)
        assertFalse("the holder must be free after confirmation", h.registry.isHeld("pA"))
        assertEquals(listOf("pA" to true, "pA" to false), h.holds)
        assertEquals(1, h.outcomes.size)
        assertEquals(RunLeaseState.CANCELLED, h.outcomes[0].state)
    }

    // OPTION (c), 2026-12-15: a cancel 2xx only means the engine ACCEPTED the
    // cancel. Crush cancels the run's context and keeps IsSessionBusy true until
    // the run goroutine fully finishes, so CANCELLED additionally requires the
    // engine to report the session idle inside a bounded budget. Still busy,
    // unanswerable, or throwing is UNKNOWN + quarantine, never a claimed stop.

    @Test
    fun `an accepted cancel that the engine still reports busy is UNKNOWN and quarantines`() = runTest {
        val h = harness()
        h.canceller.onConfirm = { false }

        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        advanceUntilIdle()

        val view = h.registry.peek("pA")
        assertEquals(
            "an accepted cancel without proof the run finished is never CANCELLED",
            RunLeaseState.CANCELLATION_UNKNOWN,
            view.state,
        )
        assertEquals("cancel_accepted_but_busy", view.detail)
        assertEquals("the POST was sent exactly once", 1, h.canceller.calls.size)
        assertTrue(
            "the probe really ran more than once inside the budget",
            h.canceller.confirmCalls > 1,
        )
        assertTrue(
            "the still-busy session must stay quarantined",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
        assertFalse("UNKNOWN still releases the instance key", h.registry.isHeld("pA"))
    }

    @Test
    fun `a busy session that becomes idle within the budget settles CANCELLED`() = runTest {
        val h = harness()
        var probes = 0
        h.canceller.onConfirm = { probes++; probes >= 3 }

        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        advanceUntilIdle()

        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("cancel_confirmed_idle", h.registry.peek("pA").detail)
        assertEquals("three probes were needed", 3, probes)
        assertFalse(
            "proof of idle must not quarantine the session",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
    }

    @Test
    fun `a probe that throws is not proof of idle`() = runTest {
        val h = harness()
        h.canceller.onConfirm = { throw IOException("no socket") }

        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        advanceUntilIdle()

        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, h.registry.peek("pA").state)
        assertEquals("cancel_accepted_but_busy", h.registry.peek("pA").detail)
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))
    }

    @Test
    fun `a failed cancel POST never probes the engine for idle`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        h.canceller.onConfirm = { error("must not be called after a failed POST") }

        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        advanceUntilIdle()

        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, h.registry.peek("pA").state)
        assertTrue(h.registry.peek("pA").detail!!.startsWith("cancel_failed"))
        assertEquals("no idle probe without an accepted cancel", 0, h.canceller.confirmCalls)
    }

    @Test
    fun `a run_complete during the confirm budget wins over a still-busy probe`() = runTest {
        // Measured shape (2026-12-15, debug confirm-busy fault): the POST is
        // accepted, the engine publishes RUN_COMPLETE while the confirm probes
        // still answer busy. RUN_COMPLETE settles CANCELLED; the later expiry of
        // the confirm budget must neither overwrite that nor quarantine.
        val h = harness()
        h.canceller.onConfirm = { false }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        h.registry.requestCancellation(ref)
        assertEquals(RunLeaseState.CANCELLING, h.registry.peek("pA").state)

        assertTrue(h.registry.onRunComplete("pA", "run-1"))
        advanceUntilIdle()

        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertEquals("run_complete", h.registry.peek("pA").detail)
        assertFalse(
            "a proven completion must not end up quarantined by a late busy expiry",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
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

    // DEVICE-DISCOVERED DEFECT (2026-12-15, API 29). `stopStreaming` calls
    // `handle.stop()`, which cancels the stream job; on `Main.immediate` the
    // cancelled turn's finally (abandonRun) resumes INLINE inside that cancel,
    // before `requestCancellation` runs. Releasing the lease from that unwind
    // freed a RUNNING lease, the cancel request was then refused ("no lease"),
    // and the engine kept running the tool to completion while the UI showed
    // "Stop requested. The agent may still be finishing." These two tests pin
    // the unwind rule that makes the server cancel possible.

    @Test
    fun `a stopped run's unwind keeps the lease so the cancel can still start`() = runTest {
        val h = harness()
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        assertFalse(
            "a stopped run's unwind must not free the lease",
            h.registry.releaseOnUnwind(ref, stopped = true),
        )
        assertTrue("the container still holds the engine", h.registry.isHeld("pA"))

        // THE point: with the lease held, the server cancel can be requested.
        assertTrue(h.registry.requestCancellation(ref))
        advanceUntilIdle()
        assertEquals(RunLeaseState.CANCELLED, h.registry.peek("pA").state)
        assertFalse(h.registry.isHeld("pA"))
        assertEquals(1, h.canceller.calls.size)
    }

    @Test
    fun `a natural turn's unwind still releases the lease`() = runTest {
        val h = harness()
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())

        assertTrue(
            "a turn that was never stopped must release its lease",
            h.registry.releaseOnUnwind(ref, stopped = false),
        )
        assertEquals(RunLeaseState.IDLE, h.registry.peek("pA").state)
        assertFalse(h.registry.isHeld("pA"))
    }

    @Test
    fun `a cancel that races an engine replacement never becomes a claimed stop`() = runTest {
        val h = harness(queuedCancel = true)
        h.canceller.onCancel = { throw IOException("must not be called") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity(generation = 7L))
        assertTrue(h.registry.requestCancellation(ref))
        assertEquals(RunLeaseState.CANCELLING, h.registry.peek("pA").state)

        // The engine is replaced BEFORE the queued cancel reaches the wire.
        h.generation = 8L
        advanceUntilIdle()

        val view = h.registry.peek("pA")
        assertEquals(
            "a cancel whose engine vanished cannot be reported as a stop",
            RunLeaseState.CANCELLATION_UNKNOWN,
            view.state,
        )
        assertEquals("engine_generation_changed", view.detail)
        assertEquals(
            "no POST may be sent to an engine that is already gone",
            0,
            h.canceller.calls.size,
        )
        assertFalse("the replaced engine's hold is gone", h.registry.isHeld("pA"))
        assertFalse(
            "the old session is free because its whole engine generation is dead",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
        assertFalse(
            "a dead generation must not accumulate a quarantine entry",
            h.registry.isQuarantineOverflowed("pA"),
        )
    }

    @Test
    fun `a late run_complete retires the quarantine but keeps the reported outcome`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity())
        h.registry.requestCancellation(ref)
        advanceUntilIdle()
        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, h.registry.peek("pA").state)
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))

        // The engine itself now says the run is over. That is proof the session
        // can be reused, but it is NOT proof the earlier cancel was answered.
        assertTrue(h.registry.onRunComplete("pA", "run-1"))

        assertFalse(
            "authoritative completion releases the session",
            h.registry.isSessionQuarantined("pA", "sess-1"),
        )
        assertEquals(
            "the unanswered cancel is still reported as unanswered",
            RunLeaseState.CANCELLATION_UNKNOWN,
            h.registry.peek("pA").state,
        )
        assertEquals("cancel_failed:IOException", h.registry.peek("pA").detail)
    }

    @Test
    fun `a completion for a different run cannot release a quarantine`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        val ref = h.acquire()
        h.registry.bindIdentity(ref, identity(runId = "run-1"))
        h.registry.requestCancellation(ref)
        advanceUntilIdle()
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))

        assertFalse(
            "another run's completion proves nothing about this session",
            h.registry.onRunComplete("pA", "run-2"),
        )
        assertTrue(h.registry.isSessionQuarantined("pA", "sess-1"))
    }

    // QUARANTINE BOUND (2026-12-14): the previous bound evicted the OLDEST entry
    // once 32 were held, so the 33rd unresolved cancellation silently made the
    // 1st session reusable while its old run might still be alive on the same
    // engine generation. These four tests pin the replacement policy: retire
    // only provably-dead entries, escalate to an instance-wide gate, never drop
    // a live entry.

    @Test
    fun `quarantine overflow never revives the oldest unresolved session`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }

        repeat(32) { index -> unresolvedCancel(h, sessionId = "sess-$index") }
        assertFalse(
            "32 live entries are exactly the bound, not an overflow",
            h.registry.isQuarantineOverflowed("pA"),
        )
        val probe = h.acquire(turnId = "turn-probe")
        assertTrue(
            "the instance still accepts a run AT the bound",
            h.registry.release(probe),
        )

        unresolvedCancel(h, sessionId = "sess-32")

        assertEquals("every ambiguous cancel reached the server", 33, h.canceller.calls.size)
        assertTrue(
            "the FIRST ambiguous session must still be quarantined after overflow",
            h.registry.isSessionQuarantined("pA", "sess-0"),
        )
        assertTrue(
            "the newest ambiguous session must be covered too",
            h.registry.isSessionQuarantined("pA", "sess-32"),
        )
        assertTrue(
            "the registry must admit it can no longer track this instance",
            h.registry.isQuarantineOverflowed("pA"),
        )
    }

    @Test
    fun `an overflowed instance refuses new runs with the documented reason`() = runTest {
        val h = harness()
        h.generationByKey["pB"] = 3L
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        repeat(33) { index -> unresolvedCancel(h, sessionId = "sess-$index") }

        val refused = h.registry.acquire("pA", "turn-later")
        assertTrue(
            "a new run must fail closed once the quarantine overflowed",
            refused is RunLeaseGrant.Refused,
        )
        assertEquals(
            "the refusal is the documented overflow reason, not a generic one",
            RunLeaseRegistry.QUARANTINE_OVERFLOW_REASON,
            (refused as RunLeaseGrant.Refused).reason,
        )
        assertTrue(
            "an untracked session is untrusted, not assumed free",
            h.registry.isSessionQuarantined("pA", "sess-never-seen"),
        )
        assertFalse(
            "a second engine instance is a different generation clock",
            h.registry.isQuarantineOverflowed("pB"),
        )
        assertTrue(
            "the unaffected instance still accepts runs",
            h.registry.acquire("pB", "turn-1") is RunLeaseGrant.Granted,
        )
    }

    @Test
    fun `overflow clears when the engine generation changes`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }
        repeat(33) { index -> unresolvedCancel(h, sessionId = "sess-$index") }
        assertTrue(h.registry.isQuarantineOverflowed("pA"))

        // A new engine process cannot host any of the old runs.
        h.generation = 8L

        assertFalse(
            "the instance-wide gate must retire with the old engine",
            h.registry.isQuarantineOverflowed("pA"),
        )
        assertFalse(
            "and so must the individual entries",
            h.registry.isSessionQuarantined("pA", "sess-0"),
        )
        assertTrue(
            "the fresh engine accepts runs again",
            h.registry.acquire("pA", "turn-new") is RunLeaseGrant.Granted,
        )
    }

    @Test
    fun `superseded entries retire instead of counting toward the bound`() = runTest {
        val h = harness()
        h.canceller.onCancel = { throw IOException("engine unreachable") }

        repeat(20) { index -> unresolvedCancel(h, sessionId = "gen7-$index") }

        // Engine replaced: generation-7 entries protect nothing any more and
        // may be dropped. Only LIVE entries count toward the bound.
        h.generation = 8L
        repeat(20) { index -> unresolvedCancel(h, sessionId = "gen8-$index") }

        assertFalse(
            "40 total entries, but only 20 live ones: no overflow",
            h.registry.isQuarantineOverflowed("pA"),
        )
        assertFalse(
            "the superseded generation is free",
            h.registry.isSessionQuarantined("pA", "gen7-0"),
        )
        assertTrue(
            "the live generation stays quarantined",
            h.registry.isSessionQuarantined("pA", "gen8-19"),
        )
    }

    @Test
    fun `durable cancel callbacks record start before POST and settled only on winner`() = runTest {
        val recorded = mutableListOf<String>()
        val scope = CoroutineScope(
            Job(backgroundScope.coroutineContext[Job]) +
                UnconfinedTestDispatcher(testScheduler)
        )
        var confirm = true
        val registry = RunLeaseRegistry(
            generationOf = { 7L },
            scope = scope,
            cancelOnServer = { recorded += "post" },
            confirmRunFinished = { recorded += "confirm"; confirm },
            cancelDeadlineMs = 15_000L,
            confirmDeadlineMs = 1_000L,
            confirmPollIntervalMs = 100L,
            persistCancelStarted = { recorded += "started" },
            persistCancelSettled = { _, state, detail ->
                recorded += "settled:${state.name}:$detail"
            },
        )
        val ref = (registry.acquire("pA", "turn-1") as RunLeaseGrant.Granted).ref
        assertTrue(registry.bindIdentity(ref, identity()))
        assertTrue(registry.requestCancellation(ref))
        advanceUntilIdle()
        assertEquals(
            listOf(
                "started",
                "post",
                "confirm",
                "settled:CANCELLED:cancel_confirmed_idle",
            ),
            recorded,
        )

        // A cancel whose observed outcome is UNKNOWN records UNKNOWN, never
        // CANCELLED. The prior recorded list above already proved ordering.
        recorded.clear()
        confirm = false
        val scope2 = CoroutineScope(
            Job(backgroundScope.coroutineContext[Job]) +
                StandardTestDispatcher(testScheduler)
        )
        val registry2 = RunLeaseRegistry(
            generationOf = { 7L },
            scope = scope2,
            cancelOnServer = { throw IOException("refused") },
            confirmRunFinished = { recorded += "confirm-should-not-run"; true },
            cancelDeadlineMs = 15_000L,
            confirmDeadlineMs = 1_000L,
            confirmPollIntervalMs = 100L,
            persistCancelStarted = { recorded += "started" },
            persistCancelSettled = { _, state, detail ->
                recorded += "settled:${state.name}:$detail"
            },
        )
        val ref2 = (registry2.acquire("pA", "turn-2") as RunLeaseGrant.Granted).ref
        assertTrue(registry2.bindIdentity(ref2, identity(turnId = "turn-2")))
        assertTrue(registry2.requestCancellation(ref2))
        advanceUntilIdle()
        assertEquals(
            listOf("started", "settled:CANCELLATION_UNKNOWN:cancel_failed:IOException"),
            recorded,
        )
    }
}
