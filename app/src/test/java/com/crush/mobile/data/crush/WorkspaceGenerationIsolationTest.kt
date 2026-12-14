package com.crush.mobile.data.crush

import com.crush.mobile.engine.EngineInstanceId
import com.crush.mobile.engine.EngineRunGeneration
import com.crush.mobile.engine.EngineRunGenerations
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P1 engine-generation isolation (2026-12-13).
 *
 * The defect this class pins: the old workspace trust rule used ONE
 * process-global counter. A supervisor restart of project A therefore made
 * every manager (including project B's) flush a perfectly live workspace id,
 * and execution evidence minted by B stopped matching the "current"
 * generation. The fix scopes the clock to the engine identity and requires a
 * lease to match BOTH identity and run.
 *
 * Two independent managers/APIs/engines are exercised here, with no sleeps:
 * MockWebServer answers every call and the run clocks are advanced explicitly,
 * exactly the moment a supervisor would advance them.
 */
class WorkspaceGenerationIsolationTest {

    private lateinit var serverA: MockWebServer
    private lateinit var serverB: MockWebServer
    private lateinit var apiA: CrushApi
    private lateinit var apiB: CrushApi

    private val workspacePostsA = AtomicInteger(0)
    private val workspacePostsB = AtomicInteger(0)
    private val requestsA = CopyOnWriteArrayList<String>()
    private val requestsB = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        serverA = engineServer("ws-a", workspacePostsA, requestsA)
        serverB = engineServer("ws-b", workspacePostsB, requestsB)
        apiA = CrushApi(0, baseUrlOverride = serverA.url("/").toString().trimEnd('/'))
        apiB = CrushApi(0, baseUrlOverride = serverB.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        serverA.shutdown()
        serverB.shutdown()
    }

    @Test
    fun `restarting engine A rejects only A's lease and leaves B's workspace and session state valid`() {
        val clockA = EngineRunGeneration(EngineInstanceId("project-a"))
        val clockB = EngineRunGeneration(EngineInstanceId("project-b"))
        // A supervisor advances its clock before publishing Running; both
        // engines are legitimately on run 1 at the same time.
        clockA.beginRun()
        clockB.beginRun()
        val leaseA1 = clockA.current()
        val leaseB1 = clockB.current()
        assertEquals(
            "the fixture must exercise IDENTICAL numeric generations",
            1L,
            leaseA1.run,
        )
        assertEquals(leaseA1.run, leaseB1.run)
        assertNotEquals(
            "different engine identities must never compare equal",
            leaseA1,
            leaseB1,
        )

        val managerA = WorkspaceManager(apiA, clockA)
        val managerB = WorkspaceManager(apiB, clockB)
        runBlocking {
            managerA.open("/repo/a", "/state/a", yolo = false, permissionModeWire = "ask")
            managerB.open("/repo/b", "/state/b", yolo = false, permissionModeWire = "ask")
        }

        assertEquals("ws-a-1", managerA.currentWorkspaceId)
        assertEquals("ws-b-1", managerB.currentWorkspaceId)
        assertNotNull(managerB.lastAttachedAtMs)
        val bLeaseAt = managerB.lastAttachedAtMs
        val bSession = runBlocking { managerB.newSession("b") }
        assertEquals("sess-1", bSession.id)
        assertTrue(
            "B's session must be created against B's workspace id: $requestsB",
            requestsB.any { it.startsWith("/v1/workspaces/ws-b-1/sessions") },
        )
        val bRequestsBeforeRestart = requestsB.size

        // ---- Project A's engine restarts once. -----------------------------
        clockA.beginRun()

        assertNull(
            "A's cached id was minted by the previous run and must be rejected",
            managerA.currentWorkspaceId,
        )
        assertEquals(
            "B's workspace id belongs to B's still-running engine",
            "ws-b-1",
            managerB.currentWorkspaceId,
        )
        assertEquals(
            "B's lease timestamp must not be invalidated by A",
            bLeaseAt,
            managerB.lastAttachedAtMs,
        )
        assertEquals(
            "A's restart must not cause any request to B's engine",
            bRequestsBeforeRestart,
            requestsB.size,
        )
        assertTrue(
            "B's lease must still be usable without a re-POST",
            runBlocking { managerB.reattachIfStale(nowMs = bLeaseAt!! + 1_000L) },
        )
        assertEquals(bRequestsBeforeRestart, requestsB.size)

        // Identical run numbers cannot cross engines: A's run-1 lease is not
        // accepted by B even though B is also on run 1.
        val aLease1 = WorkspaceLeaseToken(engine = leaseA1, attachedAtMs = 1L)
        val bLease = WorkspaceLeaseToken(engine = leaseB1, attachedAtMs = 1L)
        assertFalse(WorkspaceLease.isCurrent(aLease1, clockB.current()))
        assertFalse(WorkspaceLease.isUsable(aLease1, clockB.current(), nowMs = 2L))
        assertTrue(WorkspaceLease.isCurrent(bLease, clockB.current()))

        // A re-attaches under its NEW run; the old token cannot touch it.
        assertTrue(runBlocking { managerA.reattachIfStale(force = true) })
        assertEquals("ws-a-2", managerA.currentWorkspaceId)
        assertTrue(
            "the re-attach must POST A's workspace exactly once more",
            workspacePostsA.get() == 2,
        )
        assertEquals(
            "B's engine must remain untouched by A's recovery",
            bRequestsBeforeRestart,
            requestsB.size,
        )
        assertFalse(
            "A's run-1 lease must not be current for A's run-2 state",
            WorkspaceLease.isCurrent(aLease1, clockA.current()),
        )
        assertEquals(
            "a stale lease cannot mutate the freshly re-attached state",
            "ws-a-2",
            managerA.currentWorkspaceId,
        )
        assertEquals(
            "B's session/workspace state is still addressable",
            "ws-b-1",
            managerB.currentWorkspaceId,
        )
        val bSessionAfter = runBlocking { managerB.newSession("b-after") }
        assertEquals("sess-1", bSessionAfter.id)
        assertTrue(
            "B's post-restart session must still use B's workspace id: $requestsB",
            requestsB.last().startsWith("/v1/workspaces/ws-b-1/sessions"),
        )
    }

    @Test
    fun `advancing one engine clock never moves another engine clock`() {
        val clockA = EngineRunGeneration(EngineInstanceId("project-a"))
        val clockB = EngineRunGeneration(EngineInstanceId("project-b"))

        clockA.beginRun()
        clockB.beginRun()
        val bAtRunOne = clockB.current()

        clockA.beginRun()
        clockA.beginRun()

        assertEquals(3L, clockA.current().run)
        assertEquals(
            "B must not observe A's restarts at all",
            bAtRunOne,
            clockB.current(),
        )
        assertEquals(1L, clockB.current().run)
    }

    @Test
    fun `the shared lookup yields exactly one clock per engine identity`() {
        val first = EngineRunGenerations.forInstance(EngineInstanceId("project-shared"))
        val second = EngineRunGenerations.forInstance(EngineInstanceId("project-shared"))
        val other = EngineRunGenerations.forInstance(EngineInstanceId("project-other"))

        assertSame(
            "a supervisor and a default manager for the same key must share one clock",
            first,
            second,
        )
        assertNotSame(first, other)
    }

    @Test
    fun `a manager with no explicit clock derives it from the engine state dir`() {
        val manager = WorkspaceManager(apiA)

        assertSame(
            "chat's state dir must map to the SAME clock its supervisor owns",
            EngineRunGenerations.forInstance(EngineInstanceId("chat")),
            manager.engineClockForTest("/tmp/crush-chat/state"),
        )
        assertSame(
            "the legacy state dir maps to the legacy clock",
            EngineRunGenerations.forInstance(EngineInstanceId("")),
            WorkspaceManager(apiA).engineClockForTest("/tmp/crush/state"),
        )
        val isolated = WorkspaceManager(apiA).engineClockForTest("/tmp/not-an-engine/state")
        assertNotSame(
            "an unrecognised state dir must get an isolated clock, never a shared one",
            EngineRunGenerations.forInstance(EngineInstanceId("chat")),
            isolated,
        )
    }

    @Test
    fun `a default manager's lease follows its own state-dir clock`() {
        val clock = EngineRunGenerations.forInstance(EngineInstanceId("chat"))
        clock.beginRun()
        val manager = WorkspaceManager(apiA)
        runBlocking {
            manager.open("/repo/chat", "/tmp/crush-chat/state", yolo = false, permissionModeWire = "ask")
        }
        assertNotNull(manager.currentWorkspaceId)

        clock.beginRun()

        assertNull(
            "the chat engine restart must invalidate the default manager's lease",
            manager.currentWorkspaceId,
        )
    }

    @Test
    fun `a previous run of the same engine is not current even when fresh`() {
        val clock = EngineRunGeneration(EngineInstanceId("project-a"))
        clock.beginRun()
        val old = WorkspaceLeaseToken(engine = clock.current(), attachedAtMs = 1_000L)
        assertTrue(WorkspaceLease.isCurrent(old, clock.current()))
        assertTrue(WorkspaceLease.isUsable(old, clock.current(), nowMs = 2_000L))

        clock.beginRun()
        assertFalse(WorkspaceLease.isCurrent(old, clock.current()))
        assertFalse(
            "a fresh timestamp must not rescue a lease from the dead run",
            WorkspaceLease.isUsable(old, clock.current(), nowMs = 2_000L),
        )
        assertTrue(
            "an unknown lease fails closed",
            !WorkspaceLease.isUsable(null, clock.current(), nowMs = 2_000L),
        )
    }

    /**
     * Minimal deterministic engine: one workspace id per POST, policy/init
     * accepted, and a session response. Paths are recorded so the test can
     * prove which engine a call reached.
     */
    private fun engineServer(
        workspaceIdPrefix: String,
        workspacePosts: AtomicInteger,
        requests: MutableList<String>,
    ): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += path
                val body = when {
                    path.endsWith("/workspaces") -> {
                        val n = workspacePosts.incrementAndGet()
                        """{"id":"$workspaceIdPrefix-$n","path":"/tmp","yolo":false}"""
                    }

                    path.endsWith("/permissions/mode") -> "{}"
                    path.endsWith("/agent/init") -> "{}"
                    path.contains("/sessions") -> """{"id":"sess-1","title":"t"}"""
                    else -> "{}"
                }
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        server.start()
        return server
    }
}
