package com.crush.mobile.execution

import com.crush.mobile.data.crush.CrushConnection
import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.data.crush.CrushEventRouter
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 (2026-12-13): an immutable run identity.
 *
 * The defect: `RunHandle` had immutable `turnId`/`instanceKey` but mutable
 * `ws`/`sid`/`port` until a `freezeTarget()` that carried NO engine generation.
 * A late frame from an earlier engine process, or a frame for another session
 * on the same engine, could therefore be attributed to whatever run was on
 * screen. These tests pin the identity contract at every consumer:
 *
 *  - [RunIdentity] itself (generation, session, run id);
 *  - [ExecutionController] attribution (stale generation / foreign session /
 *    superseded / late terminal never overwrites a newer execution);
 *  - [ExecutionEventAdapter] wiring (declaration generation + session);
 *  - reattachment does not mint a new identity.
 */
class RunIdentityValidationTest {

    private fun identity(
        executionId: String = "exec-1",
        runId: String = "run-1",
        generation: Long = 7L,
        sessionId: String = "sess-1",
        workspaceId: String = "ws-1",
        projectId: String? = "project-a",
    ) = RunIdentity(
        projectId = projectId,
        instanceKey = "pA",
        engineGeneration = generation,
        workspaceId = workspaceId,
        sessionId = sessionId,
        turnId = "turn-1",
        executionId = executionId,
        runId = runId,
        port = 1,
    )

    @Test
    fun `identity accepts only its own generation and session`() {
        val id = identity(generation = 7L, sessionId = "sess-1")

        assertTrue(id.acceptsEvent(7L, "sess-1"))
        assertTrue("an anonymous frame carries no session to contradict", id.acceptsEvent(7L, null))
        assertTrue(id.acceptsEvent(7L, ""))

        assertFalse("a stale generation is rejected", id.acceptsEvent(6L, "sess-1"))
        assertFalse("a newer generation is not this run", id.acceptsEvent(8L, "sess-1"))
        assertFalse("no generation can never prove ownership", id.acceptsEvent(null, "sess-1"))
        assertFalse("another project's session is rejected", id.acceptsEvent(7L, "sess-2"))
    }

    @Test
    fun `identity captures the engine instance, project, workspace, session and run`() {
        val id = identity()
        assertEquals("pA", id.instanceKey)
        assertEquals("project-a", id.projectId)
        assertEquals("ws-1", id.workspaceId)
        assertEquals("sess-1", id.sessionId)
        assertEquals("turn-1", id.turnId)
        assertEquals("exec-1", id.executionId)
        assertEquals("run-1", id.runId)
        assertEquals(1, id.port)
        assertEquals(7L, id.engineGeneration)
        assertTrue(
            id.acceptsTarget("pA", 7L, "ws-1", "sess-1", 1),
        )
        assertFalse(
            "a retargeted workspace is not this run",
            id.acceptsTarget("pA", 7L, "ws-2", "sess-1", 1),
        )
        assertFalse(
            "a stale generation cannot act",
            id.acceptsTarget("pA", 6L, "ws-1", "sess-1", 1),
        )
    }

    // ------------------------------------------------------------------ controller

    private fun ackedWithIdentity(
        generation: Long = 7L,
        sessionId: String = "sess-1",
        runId: String = "run-1",
    ): Triple<ExecutionController, String, RunIdentity> {
        val c = ExecutionController()
        val view = c.onIntent(ExecutionTarget("pA", "ws-1", sessionId), runId)
        c.markSubmissionAcknowledged(view.executionId)
        val id = identity(executionId = view.executionId, runId = runId, generation = generation, sessionId = sessionId)
        assertTrue(c.bindIdentity(view.executionId, id))
        return Triple(c, view.executionId, id)
    }

    private fun event(
        id: RunIdentity,
        generation: Long? = id.engineGeneration,
        sessionId: String? = id.sessionId,
        type: ExecutionEvent.Type = ExecutionEvent.Type.RUN_COMPLETE,
        detail: String? = "confirmed_completion",
        superseded: Boolean = false,
        executionId: String? = id.executionId,
        runId: String? = id.runId,
    ) = ExecutionEvent(
        type = type,
        attribution = Attribution.CONFIRMED,
        runId = runId,
        sessionId = sessionId,
        detail = detail,
        generation = 7L, // durable generation, unchanged by P3
        executionId = executionId,
        superseded = superseded,
        identityGeneration = generation,
    )

    @Test
    fun `a stale-generation frame cannot complete the current execution`() {
        val (c, executionId, id) = ackedWithIdentity(generation = 7L)

        c.onConfirmedEvent("pA", event(id, generation = 6L))
        assertEquals(
            "a frame from an older engine process must not advance this run",
            ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED,
            c.executions.value[executionId]?.lifecycle,
        )

        c.onConfirmedEvent("pA", event(id, generation = 7L))
        assertEquals(ExecutionLifecycle.COMPLETED, c.executions.value[executionId]?.lifecycle)
    }

    @Test
    fun `a frame with no identity generation is rejected for an identified run`() {
        val (c, executionId, id) = ackedWithIdentity()
        c.onConfirmedEvent("pA", event(id, generation = null))
        assertEquals(
            ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED,
            c.executions.value[executionId]?.lifecycle,
        )
    }

    @Test
    fun `a frame for another session cannot complete this run`() {
        val (c, executionId, id) = ackedWithIdentity(sessionId = "sess-1")
        c.onConfirmedEvent("pA", event(id, sessionId = "sess-2"))
        assertEquals(
            "a foreign session's completion is not this run's evidence",
            ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED,
            c.executions.value[executionId]?.lifecycle,
        )
    }

    @Test
    fun `a superseded declaration's frame cannot mutate a newer run`() {
        // The adapter marks a frame from a superseded/retired declaration
        // read-only; the controller must honour that before any phase write.
        val (c, executionId, id) = ackedWithIdentity()
        c.onConfirmedEvent("pA", event(id, superseded = true))
        assertEquals(
            ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED,
            c.executions.value[executionId]?.lifecycle,
        )
    }

    @Test
    fun `a late terminal for a superseded run cannot overwrite the newer run`() {
        val c = ExecutionController()
        val older = c.onIntent(ExecutionTarget("pA", "ws-1", "sess-1"), "run-old")
        c.markSubmissionAcknowledged(older.executionId)
        c.markTerminal(older.executionId, ExecutionLifecycle.COMPLETED, "confirmed_completion")
        val olderId = identity(executionId = older.executionId, runId = "run-old")
        assertFalse("a terminal record accepts no identity rebind", c.bindIdentity(older.executionId, olderId))

        val newer = c.onIntent(ExecutionTarget("pA", "ws-1", "sess-1"), "run-new")
        c.markSubmissionAcknowledged(newer.executionId)
        val newerId = identity(executionId = newer.executionId, runId = "run-new")
        assertTrue(c.bindIdentity(newer.executionId, newerId))

        // The OLD run's completion arrives late.
        c.onConfirmedEvent("pA", event(olderId, runId = "run-old"))
        assertEquals(
            "the older record keeps its original outcome",
            "confirmed_completion",
            c.executions.value[older.executionId]?.reasonCode,
        )
        assertEquals(
            "the newer run must be untouched",
            ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED,
            c.executions.value[newer.executionId]?.lifecycle,
        )
        assertNotEquals(olderId, newerId)
    }

    @Test
    fun `a run id alone cannot rebind an execution to another identity`() {
        val (c, executionId, id) = ackedWithIdentity()
        val retargeted = id.copy(workspaceId = "ws-2", sessionId = "sess-2")
        assertFalse(c.bindIdentity(executionId, retargeted))
        assertSame(id, c.executions.value[executionId]?.identity)
    }

    // -------------------------------------------------------------------- adapter

    private class FakePort : EventConnectionPort {
        override val state: StateFlow<CrushConnection.State> =
            MutableStateFlow(CrushConnection.State.CONNECTED)
        override fun ensureAttached(workspaceId: String, clientId: String) = Unit
        override fun stop() = Unit
    }

    private fun frame(runId: String, sessionId: String? = null): CrushEvent {
        val body = JsonObject().apply {
            addProperty("run_id", runId)
            sessionId?.let { addProperty("session_id", it) }
        }
        return CrushEvent(CrushEvent.PayloadType.RUN_COMPLETE, CrushEvent.ChangeType.UPDATED, body)
    }

    @Test
    fun `a declaration from an older generation is rejected by the adapter`() = runTest {
        var epoch = 2L
        val received = mutableListOf<ExecutionEvent>()
        val adapter = ExecutionEventAdapter(
            epochOf = { epoch },
            newRouter = { CrushEventRouter() },
            newConnection = { _, _, _, _ -> FakePort() },
            onConfirmedEvent = { _, e -> received += e },
            scope = this,
        )
        fun attach() = adapter.attach(
            key = "pA", workspaceId = "ws-1", clientId = "cid", port = 1,
            socketFile = java.io.File("crush-pA.sock"), ownerEpoch = 1L,
            runInFlightOnKey = { true }, clientSource = { null },
        )
        attach()
        adapter.declare(
            "pA", "run-1", 7L, "exec-1",
            identityGeneration = 1L, sessionId = "sess-1",
        )
        adapter.router("pA")!!.dispatch(frame("run-1", "sess-1"))
        advanceUntilIdle()
        assertTrue("a declaration from generation 1 is stale at 2", received.isEmpty())
        adapter.close("pA")
    }

    @Test
    fun `a frame naming another session is rejected by the adapter`() = runTest {
        val received = mutableListOf<ExecutionEvent>()
        val adapter = ExecutionEventAdapter(
            epochOf = { 2L },
            newRouter = { CrushEventRouter() },
            newConnection = { _, _, _, _ -> FakePort() },
            onConfirmedEvent = { _, e -> received += e },
            scope = this,
        )
        adapter.attach(
            key = "pA", workspaceId = "ws-1", clientId = "cid", port = 1,
            socketFile = java.io.File("crush-pA.sock"), ownerEpoch = 1L,
            runInFlightOnKey = { true }, clientSource = { null },
        )
        adapter.declare(
            "pA", "run-1", 7L, "exec-1",
            identityGeneration = 2L, sessionId = "sess-1",
        )
        adapter.router("pA")!!.dispatch(frame("run-1", "sess-2"))
        advanceUntilIdle()
        assertTrue("another session's frame is not this run's", received.isEmpty())

        adapter.router("pA")!!.dispatch(frame("run-1", "sess-1"))
        advanceUntilIdle()
        assertEquals(1, received.size)
        assertEquals("sess-1", received[0].sessionId)
        assertEquals(2L, received[0].identityGeneration)
        adapter.close("pA")
    }

    @Test
    fun `reattaching the reader does not mint a new declaration identity`() = runTest {
        val adapter = ExecutionEventAdapter(
            epochOf = { 2L },
            newRouter = { CrushEventRouter() },
            newConnection = { _, _, _, _ -> FakePort() },
            scope = this,
        )
        fun attach() = adapter.attach(
            key = "pA", workspaceId = "ws-1", clientId = "cid", port = 1,
            socketFile = java.io.File("crush-pA.sock"), ownerEpoch = 1L,
            runInFlightOnKey = { true }, clientSource = { null },
        )
        attach()
        adapter.declare(
            "pA", "run-1", 7L, "exec-1",
            identityGeneration = 2L, sessionId = "sess-1",
        )
        val before = adapter.resolveDeclaration("pA", "run-1")
        assertNotNull(before)

        // A workspace re-attach is routine (the engine reaps unattached
        // workspaces); it must not create a second identity for the same run.
        attach()
        val after = adapter.resolveDeclaration("pA", "run-1")
        assertSame("the declaration identity is the same object", before, after)
        assertEquals(2L, after!!.identityGeneration)
        assertEquals("sess-1", after.sessionId)
        adapter.close("pA")
    }
}
