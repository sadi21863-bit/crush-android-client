package com.crush.mobile.ui.screens.chat

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.data.project.RoomProjectStore
import com.crush.mobile.di.AppContainer
import com.crush.mobile.engine.EngineInstanceId
import com.crush.mobile.engine.EngineRunGeneration
import com.crush.mobile.execution.ExecutionAckState
import com.crush.mobile.execution.ExecutionLifecycle
import com.crush.mobile.execution.ExecutionReconciler
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.execution.UnavailableEngineEvidence
import com.crush.mobile.util.AppLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * V2-16 A2 host crash-point harness around the REAL send kernel.
 *
 * Each case arms one durable boundary in [ChatViewModel.streamSend] (the real
 * `persistIntent` -> `markSent` -> POST -> `markAcked` sequence), simulates
 * process death at that boundary, then starts a fresh [ExecutionReconciler]
 * from the same Room database and asserts the durable outcome and that no
 * duplicate `/agent` POST is ever issued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SendCrashPointHarnessTest {

    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private lateinit var container: AppContainer
    private lateinit var vm: ChatViewModel
    private lateinit var vmStore: ViewModelStore
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val key = "p-send-crash"

    private class SimulatedProcessDeath(boundary: String) :
        CancellationException("simulated process death at $boundary")

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        AppLog.init(app)
        deleteProjectsDb()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += (request.method.orEmpty() to path)
                return when {
                    request.method == "POST" && path.endsWith("/agent") ->
                        MockResponse().setResponseCode(202)
                    request.method == "POST" && path.contains("/current-session") ->
                        MockResponse().setResponseCode(200)
                    request.method == "GET" && path.contains("/filetracker/files") ->
                        MockResponse().setResponseCode(200).setBody("[]")
                    request.method == "GET" && path.contains("/sessions/") &&
                        path.contains("/messages") ->
                        MockResponse().setResponseCode(200).setBody("[]")
                    else -> MockResponse().setResponseCode(200).setBody("{}")
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        container = AppContainer(app)
        // Let AppContainer's startup reconcile coroutine finish before this
        // test inserts its deliberate crash row; otherwise that real startup
        // reconciler races the harness's row and can mark it terminal.
        awaitLog("container startup reconcile must settle") {
            val log = File(app.filesDir, "app.log")
            log.exists() && (
                log.readText().contains("reconcile rows=") ||
                    log.readText().contains("reconcile failed")
                )
        }
        val manager = WorkspaceManager(
            CrushApi(server.port, baseUrlOverride = base),
            EngineRunGeneration(EngineInstanceId(key)),
        )
        manager.seedFreshWorkspaceForTest("ws-1")
        vmStore = ViewModelStore()
        vm = ViewModelProvider(
            vmStore,
            ChatViewModel.Factory(app, container, key),
        )[ChatViewModel::class.java]
        vm.prepareBoundSessionForTest(
            manager = manager,
            port = server.port,
            workspaceId = "ws-1",
            sessionId = "sess-1",
            apiFactory = { CrushApi(it, baseUrlOverride = base) },
        )
    }

    @After
    fun tearDown() {
        vm.sendCrashPointHookForTest = null
        vmStore.clear()
        runCatching { container.shutdown() }
        server.shutdown()
    }

    private fun awaitLog(message: String, timeoutMs: Long = 8_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(10L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(message, cond())
    }

    private fun deleteProjectsDb() {
        val db = app.getDatabasePath("projects.db")
        listOf(db, File(db.path + "-wal"), File(db.path + "-shm"), File(db.path + "-journal"))
            .forEach { runCatching { it.delete() } }
    }

    private fun agentPosts(): List<Pair<String, String>> =
        requests.filter { it.first == "POST" && it.second.endsWith("/agent") }

    private fun awaitUntil(message: String, timeoutMs: Long = 8_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(10L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(message, cond())
    }

    private fun armCrash(boundary: String): AtomicBoolean {
        val hit = AtomicBoolean(false)
        val armed = AtomicReference(boundary)
        vm.sendCrashPointHookForTest = { point ->
            if (armed.compareAndSet(point, null)) {
                hit.set(true)
                throw SimulatedProcessDeath(point)
            }
        }
        return hit
    }

    private fun runSendAndCrash(boundary: String): Pair<String, ExecutionReconciler.Summary> {
        val hit = armCrash(boundary)
        vm.setInput("hello crash harness")
        vm.send()
        awaitUntil("crash boundary $boundary must fire") { hit.get() }
        awaitUntil("crashed turn must unwind") {
            !vm.state.value.isStreaming &&
                container.runLeases.peek(key).state == RunLeaseState.IDLE
        }
        val rows = runBlocking { container.executionStore.recoverableRows() }
        assertEquals("exactly one durable execution row", 1, rows.size)
        val row = rows.single()
        return row.executionId to reconcile()
    }

    private fun reconcile(): ExecutionReconciler.Summary {
        val dao = RoomProjectStore(app).executionDao()
        return runBlocking { ExecutionReconciler(dao = dao, evidence = UnavailableEngineEvidence).reconcile() }
    }

    private fun row(id: String) = runBlocking { container.executionStore.byId(id) }

    @Test
    fun `crash after durable intent before send marker recovers UNSENT with no HTTP post`() {
        val (execId, summary) = runSendAndCrash("AFTER_INTENT_PERSISTED")
        assertEquals("intent recorded before crash", 1, summary.unsent)
        assertEquals(ExecutionLifecycle.UNSENT.name, row(execId)!!.phase)
        assertEquals("recovery:send_not_attempted", row(execId)!!.terminalReason)
        assertEquals(0, agentPosts().size)
        assertEquals(0, summary.completed + summary.ambiguous + summary.unknown)
    }

    @Test
    fun `crash after sent marker before POST recovers AMBIGUOUS and never auto-resends`() {
        val (execId, summary) = runSendAndCrash("AFTER_SENT_MARKED")
        assertEquals("1 pre-ACK ambiguous row", 1, summary.ambiguous)
        val r = row(execId)!!
        assertEquals(ExecutionLifecycle.SEND_ATTEMPTED.name, r.phase)
        assertEquals(ExecutionAckState.AMBIGUOUS.name, r.ackState)
        assertEquals(0, agentPosts().size)
    }

    @Test
    fun `crash after accepted POST before durable ACK recovers AMBIGUOUS with one POST only`() {
        val (execId, summary) = runSendAndCrash("AFTER_POST_BEFORE_ACK")
        assertEquals("one request reached the engine before the simulated crash", 1, agentPosts().size)
        assertEquals(1, summary.ambiguous)
        val r = row(execId)!!
        assertEquals(ExecutionLifecycle.SEND_ATTEMPTED.name, r.phase)
        assertEquals(ExecutionAckState.AMBIGUOUS.name, r.ackState)
        assertEquals("recovery must never auto-resend", 1, agentPosts().size)
    }

    @Test
    fun `crash after durable ACK before stream recovers UNKNOWN and never auto-resends`() {
        val (execId, summary) = runSendAndCrash("AFTER_ACK_PERSISTED")
        assertEquals(1, agentPosts().size)
        assertEquals(1, summary.unknown)
        val r = row(execId)!!
        assertEquals(ExecutionLifecycle.UNKNOWN.name, r.phase)
        assertTrue(r.terminalReason!!.startsWith("recovery:evidence_"))
        assertEquals("recovery must never auto-resend", 1, agentPosts().size)
    }
}
