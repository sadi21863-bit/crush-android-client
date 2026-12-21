package com.crush.mobile.execution

import android.app.Application
import com.crush.mobile.data.project.RoomProjectStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * V2-16 A2/B host crash-point harness for the cancel path.
 *
 * The real [RunLeaseRegistry] persists `CANCELLING` before the cancel POST via
 * [ExecutionStore.markCancelling] and only settles the row after the option-(c)
 * outcome. A process death after that durable intent — while the POST/confirm
 * is in flight — must recover fail-closed to UNKNOWN, never COMPLETED/stopped.
 */
@RunWith(RobolectricTestRunner::class)
class CancelCrashPointHarnessTest {

    private lateinit var app: Application
    private val dbName = "cancel-crash-harness.db"

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        deleteDb()
    }

    @After
    fun tearDown() {
        deleteDb()
    }

    private fun deleteDb() {
        val db = app.getDatabasePath(dbName)
        listOf(db, File(db.path + "-wal"), File(db.path + "-shm"), File(db.path + "-journal"))
            .forEach { runCatching { it.delete() } }
    }

    private fun storeAt() = ExecutionStore(RoomProjectStore(app, dbName).executionDao(), clock = { 10L })

    private fun seedRunning(): ExecutionStore {
        val store = storeAt()
        runBlocking {
            store.persistIntent(
                executionId = "e-cancel",
                runId = "r-cancel",
                target = ExecutionTarget("pA", "ws-1", "sess-1"),
                engineKeyToken = "proj:test",
                workspacePath = "/tmp/workspace",
                generation = 7L,
                leaseEpochMs = 11L,
            )
            assertEquals(1, store.markSent("e-cancel"))
            assertEquals(1, store.markAcked("e-cancel"))
            assertEquals("running row", 1, store.markRunningForRun("r-cancel"))
        }
        val row = runBlocking { storeAt().byId("e-cancel") }!!
        assertEquals(ExecutionLifecycle.RUNNING.name, row.phase)
        assertEquals(ExecutionAckState.ACKED.name, row.ackState)
        return store
    }

    private fun identity(generation: Long = 7L) = RunIdentity(
        projectId = null,
        instanceKey = "pA",
        engineGeneration = generation,
        workspaceId = "ws-1",
        sessionId = "sess-1",
        turnId = "turn-cancel",
        executionId = "e-cancel",
        runId = "r-cancel",
        port = 1,
    )

    private fun reconcile(): ExecutionReconciler.Summary {
        val dao = RoomProjectStore(app, dbName).executionDao()
        return runBlocking {
            ExecutionReconciler(dao = dao, evidence = UnavailableEngineEvidence, clock = { 20L }).reconcile()
        }
    }

    @Test
    fun `crash while cancel POST is unacknowledged keeps CANCELLING and reconciles UNKNOWN`() =
        runBlocking {
            val store = seedRunning()
            val cancelEntered = CompletableDeferred<Unit>()
            val cancelGate = CompletableDeferred<Unit>()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            var cancelPosts = 0
            val registry = RunLeaseRegistry(
                generationOf = { 7L },
                scope = scope,
                cancelOnServer = {
                    cancelPosts++
                    cancelEntered.complete(Unit)
                    cancelGate.await()
                },
                confirmRunFinished = { true },
                persistCancelStarted = { id ->
                    store.markCancelling(id.executionId, id.runId, id.engineGeneration)
                },
                persistCancelSettled = { id, state, detail ->
                    if (state == RunLeaseState.CANCELLED) {
                        store.markCancelConfirmed(id.executionId, id.runId, id.engineGeneration, detail)
                    } else {
                        store.markCancelUnknown(id.executionId, id.runId, id.engineGeneration, detail)
                    }
                },
            )
            val grant = registry.acquire("pA", "turn-cancel") as RunLeaseGrant.Granted
            assertTrue(registry.bindIdentity(grant.ref, identity()))
            assertTrue(registry.requestCancellation(grant.ref))
            withTimeout(5_000L) { cancelEntered.await() }

            // Durable intent is written BEFORE the in-flight POST resolves.
            assertEquals("CANCELLING", storeAt().byId("e-cancel")!!.phase)
            assertEquals("cancel_requested", storeAt().byId("e-cancel")!!.terminalReason)
            assertEquals(1, cancelPosts)

            // Simulated process death: drop the registry scope, no outcome write.
            scope.cancel()

            val summary = reconcile()
            assertEquals(1, summary.unknown)
            val row = storeAt().byId("e-cancel")!!
            assertEquals(ExecutionLifecycle.UNKNOWN.name, row.phase)
            assertEquals("recovery:evidence_unavailable", row.terminalReason)
            assertEquals("no auto-resend of cancel", 1, cancelPosts)
        }

    @Test
    fun `crash after cancel accepted but before confirmed outcome reconciles UNKNOWN not CANCELLED`() =
        runBlocking {
            val store = seedRunning()
            val confirmEntered = CompletableDeferred<Unit>()
            val confirmGate = CompletableDeferred<Unit>()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            var cancelPosts = 0
            val registry = RunLeaseRegistry(
                generationOf = { 7L },
                scope = scope,
                cancelOnServer = { cancelPosts++ },
                confirmRunFinished = {
                    confirmEntered.complete(Unit)
                    confirmGate.await()
                    true
                },
                persistCancelStarted = { id ->
                    store.markCancelling(id.executionId, id.runId, id.engineGeneration)
                },
                persistCancelSettled = { id, state, detail ->
                    if (state == RunLeaseState.CANCELLED) {
                        store.markCancelConfirmed(id.executionId, id.runId, id.engineGeneration, detail)
                    } else {
                        store.markCancelUnknown(id.executionId, id.runId, id.engineGeneration, detail)
                    }
                },
            )
            val grant = registry.acquire("pA", "turn-cancel") as RunLeaseGrant.Granted
            assertTrue(registry.bindIdentity(grant.ref, identity()))
            assertTrue(registry.requestCancellation(grant.ref))
            withTimeout(5_000L) { confirmEntered.await() }

            // Option (c): accepted 2xx only; the durable row is still CANCELLING.
            assertEquals("CANCELLING", storeAt().byId("e-cancel")!!.phase)
            assertEquals(1, cancelPosts)

            scope.cancel()
            val summary = reconcile()
            assertEquals(1, summary.unknown)
            val row = storeAt().byId("e-cancel")!!
            assertEquals(ExecutionLifecycle.UNKNOWN.name, row.phase)
            assertTrue(row.terminalReason != "cancel_confirmed_idle")
            assertEquals(1, cancelPosts)
        }
}
