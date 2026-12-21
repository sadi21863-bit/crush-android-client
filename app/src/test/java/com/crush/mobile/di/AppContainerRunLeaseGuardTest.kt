package com.crush.mobile.di

import android.app.Application
import android.os.Looper
import com.crush.mobile.engine.EngineInvalidationProbe
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunLeaseGrant
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.project.ProjectRef
import java.io.File
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P2 (2026-12-13): the REAL container's guards against an unresolved
 * cancellation. Pure JVM cannot prove these - the authority is a
 * process-scoped container object, not a ViewModel field.
 *
 * The controllable canceller (a CompletableDeferred) makes "the server has not
 * answered yet" a deterministic state instead of a timing window. No engine is
 * started; the bundled arm64 binary cannot run here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppContainerRunLeaseGuardTest {

    private lateinit var gate: CompletableDeferred<Unit>
    private lateinit var container: AppContainer
    private lateinit var probeLabels: MutableList<Pair<String, String>>
    private var installedProbe: ((String, String) -> Unit)? = null

    @Before
    fun setUp() {
        gate = CompletableDeferred()
        container = AppContainer(
            RuntimeEnvironment.getApplication(),
            runCanceller = { gate.await() },
            // Option (c): the engine confirms the run finished (idle) immediately.
            runFinishedProbe = { true },
        )
        idleMain()
        // Observe the container's real listener without replacing its work.
        installedProbe = EngineInvalidationProbe.listener
        probeLabels = mutableListOf()
        EngineInvalidationProbe.listener = { source, key ->
            probeLabels += source to key
            installedProbe?.invoke(source, key)
        }
    }

    @After
    fun tearDown() {
        EngineInvalidationProbe.listener = installedProbe
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * 2026-12-16: the real container now persists the durable CANCELLING row
     * before the cancel POST (Gate B). Room's suspend DAO resumes off the main
     * looper, so a test must pump both main and let that IO finish rather than
     * assuming the cancel coroutine settles inside one idle().
     */
    // 20 s: Robolectric tests in the full suite have measured up to ~4–8 s of
    // scheduling/Room latency; 5 s produced a load-only failure on 2026-12-17
    // and 10 s still timed out once in the 1335-test full suite on 2026-12-18
    // (the class passed alone each time; same assertion, no production change).
    private fun awaitCondition(message: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idleMain()
            if (cond()) return
            Thread.sleep(10)
        }
        idleMain()
        if (!cond()) org.junit.Assert.fail(message)
    }

    private fun identity(key: String, turnId: String = "turn-1", sessionId: String = "sess-1") =
        RunIdentity(
            projectId = null,
            instanceKey = key,
            engineGeneration = container.engineGenerationOf(key),
            workspaceId = "ws-1",
            sessionId = sessionId,
            turnId = turnId,
            executionId = "exec-1",
            runId = "run-1",
            port = 1,
        )

    /** Acquires a lease, freezes its identity and starts a cancel the gate holds. */
    private fun cancellingLease(key: String, turnId: String = "turn-1"): String {
        val grant = container.runLeases.acquire(key, turnId)
        assertTrue(grant is RunLeaseGrant.Granted)
        val ref = (grant as RunLeaseGrant.Granted).ref
        assertTrue(container.runLeases.bindIdentity(ref, identity(key, turnId)))
        assertTrue(container.runLeases.requestCancellation(ref))
        idleMain()
        assertEquals(RunLeaseState.CANCELLING, container.runLeases.peek(key).state)
        return ref.leaseId
    }

    @Test
    fun `a project switch is refused and replayed after the cancellation settles`() {
        val key = "p1"
        container.runtimeFor(key) // register the instance that is cancelling
        cancellingLease(key)

        assertEquals("the hold is container-level", key, container.engineRunInFlightFor)
        assertTrue(container.runInFlight.value.contains(key))

        val target = ProjectRef(UUID.randomUUID(), "Beta", File("/tmp/beta"))
        assertFalse(
            "a switch away from an unresolved cancellation must be refused",
            container.setActiveProject(target),
        )
        assertEquals("legacy stays bound", "", container.activeInstanceKey.value)
        assertNull(container.activeProjectRef)
        assertNotNull(
            "the refusal must be user-visible, not silent",
            container.bindingBlockedReason.value,
        )
        assertFalse(
            "the outgoing engine must not be stopped",
            probeLabels.any { it.first == "shutdown" || (it.first == "registry.stop" && it.second == key) },
        )

        gate.complete(Unit)
        awaitCondition("the deferred switch applies after the cancellation settles") {
            container.activeInstanceKey.value == container.instanceKeyFor(target.id)
        }

        assertEquals(RunLeaseState.CANCELLED, container.runLeases.peek(key).state)
        assertEquals("the deferred switch is applied", container.instanceKeyFor(target.id), container.activeInstanceKey.value)
        assertEquals(target.id, container.activeProjectRef?.id)
        assertNull("the notice clears once applied", container.bindingBlockedReason.value)
        assertFalse(container.runInFlight.value.contains(key))
    }

    @Test
    fun `engine shutdown is refused for an instance whose cancellation is unresolved`() {
        val key = "p1"
        val runtime = container.runtimeFor(key)
        container.engineSupervisor // ensure the legacy singleton is in the plan
        cancellingLease(key)

        val stopped = container.shutdown()

        assertEquals("only the unblocked legacy supervisor is stopped", 1, stopped)
        assertTrue(
            "the blocked instance must not receive a shutdown stop",
            probeLabels.none { it.first == "shutdown" && it.second == key },
        )
        assertTrue(
            "the legacy engine still stops normally",
            probeLabels.any { it.first == "shutdown" && it.second == "" },
        )
        assertEquals(RunLeaseState.CANCELLING, container.runLeases.peek(key).state)

        gate.complete(Unit)
        awaitCondition("the lease settles CANCELLED after the gated POST resolves") {
            container.runLeases.peek(key).state == RunLeaseState.CANCELLED
        }
        assertEquals(RunLeaseState.CANCELLED, container.runLeases.peek(key).state)
        assertTrue(
            "the blocked supervisor was never stopped by the refused shutdown",
            probeLabels.none { it.first == "supervisor.stop" && it.second == key },
        )
    }

    @Test
    fun `a recreated screen reads the cancelling lease back from the container`() {
        val key = "p1"
        cancellingLease(key, turnId = "turn-earlier")

        // This is the whole point of container-level authority: a NEW reader
        // (the recreated ViewModel's adoptLeaseState) still sees the pending
        // cancellation, its turn and its identity - without any ViewModel field.
        val adopted = container.runLeases.peek(key)
        assertEquals(RunLeaseState.CANCELLING, adopted.state)
        assertEquals("turn-earlier", adopted.turnId)
        assertEquals("run-1", adopted.identity?.runId)
        assertTrue(container.runLeases.hasUnresolvedCancellation(key))
        assertTrue(container.runLeases.isHeld(key))

        gate.complete(Unit)
        awaitCondition("the lease settles CANCELLED and releases its hold") {
            container.runLeases.peek(key).state == RunLeaseState.CANCELLED &&
                !container.runLeases.isHeld(key)
        }
        assertEquals(RunLeaseState.CANCELLED, container.runLeases.peek(key).state)
        assertFalse(container.runLeases.isHeld(key))
    }

    @Test
    fun `a ViewModel unwind cannot clear the in-flight marker during a cancel`() {
        val key = "p1"
        cancellingLease(key)

        container.reportRunInFlight(key, false)

        assertTrue(
            "the old abandonRun-style clear must be refused while cancelling",
            container.runInFlight.value.contains(key),
        )
        assertEquals(key, container.engineRunInFlightFor)

        gate.complete(Unit)
        awaitCondition("the lease release clears the in-flight marker asynchronously") {
            !container.runInFlight.value.contains(key) &&
                container.engineRunInFlightFor == null
        }
        assertFalse(
            "the lease release is what clears the marker",
            container.runInFlight.value.contains(key),
        )
        assertNull(container.engineRunInFlightFor)
    }

    @Test
    fun `forgetting a project engine is refused during an unresolved cancellation`() {
        val id = UUID.randomUUID()
        val key = container.instanceKeyFor(id)
        container.runtimeFor(key)
        cancellingLease(key)

        assertFalse(container.forgetProjectEngine(id))

        assertTrue(
            "the engine must not be stopped while its cancel is unresolved",
            probeLabels.none { it.first == "registry.stop" && it.second == key },
        )
        assertEquals(RunLeaseState.CANCELLING, container.runLeases.peek(key).state)
    }

    @Test
    fun `overlapping runs on two instances keep keyed in-flight guards`() {
        val project = ProjectRef(UUID.randomUUID(), "Alpha", File("/tmp/alpha"))
        assertTrue(container.setActiveProject(project))
        val key = container.instanceKeyFor(project.id)
        container.runtimeFor(key)
        val controller = container.chatControllerFor(key)

        val projectGrant = container.runLeases.acquire(key, "turn-project")
        assertTrue(projectGrant is RunLeaseGrant.Granted)
        val projectRef = (projectGrant as RunLeaseGrant.Granted).ref
        assertTrue(container.isRunInFlight(key))

        // Switching to Chat while the project run is live keeps the project engine.
        assertTrue(container.setActiveProject(null))
        val chatGrant = container.runLeases.acquire("", "turn-chat")
        assertTrue(chatGrant is RunLeaseGrant.Granted)
        val chatRef = (chatGrant as RunLeaseGrant.Granted).ref
        assertTrue(container.isRunInFlight(key))
        assertTrue(container.isRunInFlight(""))

        // The chat run ends first. The project run is still live and must stay
        // protected even though the old single-key marker was overwritten/cleared.
        assertTrue(container.runLeases.release(chatRef, "chat_done"))
        assertFalse(container.isRunInFlight(""))
        assertTrue(container.isRunInFlight(key))

        assertTrue(container.setActiveProject(project))
        assertTrue(container.setActiveProject(null))

        assertTrue(
            "the live project engine must not be stopped by switching away",
            probeLabels.none { it.first == "registry.stop" && it.second == key },
        )
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(key).state)
        assertEquals(projectRef.leaseId, container.runLeases.peek(key).leaseId)
        assertSame(
            "the live project controller must not be released",
            controller,
            container.chatControllerFor(key),
        )

        assertTrue(container.runLeases.release(projectRef, "project_done"))
        assertFalse(container.isRunInFlight(key))
    }

    @Test
    fun `forgetting a project with an active run is refused while another instance runs`() {
        val project = ProjectRef(UUID.randomUUID(), "Beta", File("/tmp/beta"))
        assertTrue(container.setActiveProject(project))
        val key = container.instanceKeyFor(project.id)
        container.runtimeFor(key)

        val projectGrant = container.runLeases.acquire(key, "turn-project")
        assertTrue(projectGrant is RunLeaseGrant.Granted)
        val projectRef = (projectGrant as RunLeaseGrant.Granted).ref
        assertTrue(container.setActiveProject(null))

        val chatGrant = container.runLeases.acquire("", "turn-chat")
        assertTrue(chatGrant is RunLeaseGrant.Granted)
        val chatRef = (chatGrant as RunLeaseGrant.Granted).ref

        assertFalse(
            "active project run must block removal even when Chat has its own run",
            container.forgetProjectEngine(project.id),
        )
        assertTrue(container.isRunInFlight(key))
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(key).state)
        assertEquals(projectRef.leaseId, container.runLeases.peek(key).leaseId)
        assertTrue(
            "the active project engine must not be stopped",
            probeLabels.none { it.first == "registry.stop" && it.second == key },
        )

        assertTrue(container.runLeases.release(chatRef, "chat_done"))
        assertTrue(container.runLeases.release(projectRef, "project_done"))
        assertTrue("an idle project engine can be forgotten", container.forgetProjectEngine(project.id))
    }

    @Test
    fun `an accepted cancel the engine still reports busy settles UNKNOWN after the deadline`() {
        // Option (c), 2026-12-15: the container wires the real confirm callback
        // into the registry. A cancel the engine accepted but whose session it
        // still reports busy must never become CANCELLED.
        var confirmProbes = 0
        val busy = AppContainer(
            RuntimeEnvironment.getApplication(),
            runCanceller = { },
            runFinishedProbe = {
                confirmProbes++
                false
            },
        )
        idleMain()
        val key = "p1"
        val grant = busy.runLeases.acquire(key, "turn-1")
        assertTrue(grant is RunLeaseGrant.Granted)
        val ref = (grant as RunLeaseGrant.Granted).ref
        val frozen = RunIdentity(
            projectId = null,
            instanceKey = key,
            engineGeneration = busy.engineGenerationOf(key),
            workspaceId = "ws-1",
            sessionId = "sess-1",
            turnId = "turn-1",
            executionId = "exec-1",
            runId = "run-1",
            port = 1,
        )
        assertTrue(busy.runLeases.bindIdentity(ref, frozen))
        assertTrue(busy.runLeases.requestCancellation(ref))
        idleMain()
        assertEquals(RunLeaseState.CANCELLING, busy.runLeases.peek(key).state)

        // Let the durable CANCELLING write finish and the probe loop begin
        // before advancing the virtual clock past the 5 s confirm budget.
        awaitCondition("the confirm probe is polled while CANCELLING") {
            confirmProbes > 0
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        awaitCondition("the busy confirm budget expires to CANCELLATION_UNKNOWN") {
            busy.runLeases.peek(key).state == RunLeaseState.CANCELLATION_UNKNOWN
        }

        assertEquals(RunLeaseState.CANCELLATION_UNKNOWN, busy.runLeases.peek(key).state)
        assertEquals("cancel_accepted_but_busy", busy.runLeases.peek(key).detail)
        assertTrue(busy.runLeases.isSessionQuarantined(key, "sess-1"))
        assertFalse(busy.runLeases.isHeld(key))
    }
}
