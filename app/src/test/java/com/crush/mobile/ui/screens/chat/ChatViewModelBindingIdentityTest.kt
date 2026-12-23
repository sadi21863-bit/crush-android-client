package com.crush.mobile.ui.screens.chat

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.crush.mobile.core.binding.EngineRuntime
import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.di.AppContainer
import com.crush.mobile.engine.EngineInstanceId
import com.crush.mobile.engine.EngineRunGeneration
import com.crush.mobile.engine.EngineState
import com.crush.mobile.execution.RunLeaseGrant
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.feature.chat.ChatRuntimePort
import com.crush.mobile.project.ProjectRef
import com.crush.mobile.util.AppLog
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Phase 0a/0b: a controller created for one engine instance is permanently bound
 * to that instance. A stale controller may survive a binding switch (D7) and
 * later start bootstrap on its own collector; it must never adopt the newly
 * active instance's runtime/API identity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatViewModelBindingIdentityTest {

    private lateinit var app: Application
    private lateinit var container: AppContainer
    private val stores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        AppLog.init(app)
        container = AppContainer(app)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        stores.forEach { it.clear() }
        stores.clear()
        runCatching { container.shutdown() }
    }

    private fun project(label: String): ProjectRef =
        ProjectRef(UUID.randomUUID(), label, File(app.filesDir, label.lowercase()))

    private fun newStore(): ViewModelStore =
        ViewModelStore().also { stores += it }

    private fun createController(
        store: ViewModelStore,
        runtime: ChatRuntimePort,
        key: String,
        apiFactory: (Int, String) -> CrushApi,
    ): ChatViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ChatViewModel(app, runtime, key, apiFactory = apiFactory) as T
        }
        return ViewModelProvider(store, factory)[ChatViewModel::class.java]
    }

    private class TestPort(
        private val delegate: AppContainer,
        private val restoreGate: CompletableDeferred<Unit>? = null,
    ) : ChatRuntimePort by delegate {
        val restoreEntered = CompletableDeferred<Unit>()
        val runtimeForKeys = CopyOnWriteArrayList<String>()

        override suspend fun restoreLastBinding() {
            if (restoreGate == null) {
                delegate.restoreLastBinding()
            } else {
                restoreEntered.complete(Unit)
                restoreGate.await()
            }
        }

        override fun runtimeFor(instanceKey: String): EngineRuntime {
            runtimeForKeys.add(instanceKey)
            return delegate.runtimeFor(instanceKey)
        }
    }

    @Test
    fun `bound controller never adopts another active instance during bootstrap`() {
        val projectA = project("Alpha")
        val projectB = project("Beta")
        val keyA = container.instanceKeyFor(projectA.id)
        val keyB = container.instanceKeyFor(projectB.id)
        assertTrue(container.setActiveProject(projectA))

        val gate = CompletableDeferred<Unit>()
        val port = TestPort(container, restoreGate = gate)
        val apiKeys = CopyOnWriteArrayList<String>()
        val vm = createController(newStore(), port, keyA) { _, key ->
            apiKeys.add(key)
            throw IllegalStateException("stop bootstrap after identity resolution")
        }

        vm.bindEngine(EngineState.Running(pid = 1, port = 1, version = "test", bootMs = 0))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("bootstrap must suspend at the restore barrier", port.restoreEntered.isCompleted)

        assertTrue(container.setActiveProject(projectB))
        assertEquals(keyB, container.activeInstanceKey.value)
        val bGrant = container.runLeases.acquire(keyB, "turn-b")
        assertTrue(bGrant is RunLeaseGrant.Granted)
        val bRef = (bGrant as RunLeaseGrant.Granted).ref
        val bController = container.chatControllerFor(keyB)
        bController.setInput("B stays B")

        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(
            "controller bound to A must never ask for B's runtime",
            port.runtimeForKeys.contains(keyB),
        )
        assertEquals(
            "controller A must keep resolving its API on its own instance key",
            listOf(keyA),
            apiKeys.toList(),
        )
        assertEquals(
            "B's active binding must remain B",
            keyB,
            container.activeInstanceKey.value,
        )
        assertEquals(
            "B's in-flight lease must be untouched by A's bootstrap",
            RunLeaseState.RUNNING,
            container.runLeases.peek(keyB).state,
        )
        assertEquals(bRef.leaseId, container.runLeases.peek(keyB).leaseId)
        assertEquals("B's controller must stay independent", "B stays B", bController.state.value.input)
        assertSame(bController, container.chatControllerFor(keyB))
        assertTrue(container.runLeases.release(bRef, "test_done"))
    }

    @Test
    fun `stale bound controller provider switch after binding switch stays on A`() {
        val projectA = project("Alpha")
        val projectB = project("Beta")
        val keyA = container.instanceKeyFor(projectA.id)
        val keyB = container.instanceKeyFor(projectB.id)
        assertTrue(container.setActiveProject(projectA))

        val port = TestPort(
            container,
            restoreGate = CompletableDeferred<Unit>().apply { complete(Unit) },
        )
        val apiPorts = CopyOnWriteArrayList<Int>()
        val vm = createController(newStore(), port, keyA) { _, _ ->
            throw IllegalStateException("stop bootstrap after identity resolution")
        }
        val manager = WorkspaceManager(
            CrushApi(1, baseUrlOverride = "http://localhost/"),
            EngineRunGeneration(EngineInstanceId(keyA)),
        )
        manager.seedFreshWorkspaceForTest("ws-A")
        vm.prepareBoundSessionForTest(
            manager = manager,
            port = 1,
            workspaceId = "ws-A",
            sessionId = "sess-A",
            apiFactory = { apiPort ->
                apiPorts.add(apiPort)
                throw IllegalStateException("stop bootstrap after identity resolution")
            },
        )
        vm.observeProviderChanges()

        assertTrue(container.setActiveProject(projectB))
        assertEquals(keyB, container.activeInstanceKey.value)
        val bController = container.chatControllerFor(keyB)
        bController.setInput("B stays B")

        vm.setProvider("openrouter")
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(
            "stale A controller must not adopt B's runtime after provider switch",
            port.runtimeForKeys.contains(keyB),
        )
        assertEquals(
            "stale A controller's bootstrap must stay on its own API path",
            listOf(1),
            apiPorts.toList(),
        )
        assertEquals("B's active binding must remain B", keyB, container.activeInstanceKey.value)
        assertEquals("B's controller must stay independent", "B stays B", bController.state.value.input)
        assertSame(bController, container.chatControllerFor(keyB))
    }
}
