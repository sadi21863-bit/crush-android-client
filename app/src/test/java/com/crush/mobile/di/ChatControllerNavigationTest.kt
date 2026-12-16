package com.crush.mobile.di

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunLeaseGrant
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.project.ProjectRef
import com.crush.mobile.ui.screens.chat.ChatViewModel
import com.crush.mobile.ui.navigation.CrushShell
import com.crush.mobile.ui.theme.CrushMobileTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * D7 (Priority 2) execution ownership regression.
 *
 * The defect this prevents: execution lived in the navigation-entry-scoped
 * ChatViewModel. A Projects round trip (and any popUpTo(chat, inclusive))
 * cleared that ViewModel, cancelling the run coroutine, abandoning the RUNNING
 * lease and hiding the live run. Modern navigation now keeps ONE controller
 * per engine instance in [AppContainer]; screens only observe it.
 *
 * This host test drives the REAL shell/NavController and the REAL container
 * lease registry with a deterministic deferred run coroutine in the
 * controller's own scope (the engine binary cannot run on the JVM). It proves:
 *  - Code -> Chat -> Settings -> Projects -> Code never clears the controller;
 *  - the same run/turn/lease stays active with no cancel request or duplicate;
 *  - progress emitted while Code is hidden is present on return;
 *  - the final result lands in the same controller's state.
 * The real-engine navigation matrix remains a device gate row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatControllerNavigationTest {

    @get:Rule
    val compose = createComposeRule()

    private val projectKey = "p1234abcd"

    @Test(timeout = 120_000)
    fun `Code to Chat to Settings to Code never clears the live controller or cancels its run`() {
        val container = AppContainer(RuntimeEnvironment.getApplication())
        val controller = container.chatControllerFor(projectKey)

        // A real container lease marks the in-flight instance exactly like the
        // send path does (acquire -> notifyHold -> engineRunInFlightFor).
        val grant = container.runLeases.acquire(projectKey, "turn-nav-1")
        assertTrue(grant is RunLeaseGrant.Granted)
        val ref = (grant as RunLeaseGrant.Granted).ref
        val identity = RunIdentity(
            projectId = UUID.randomUUID().toString(),
            instanceKey = projectKey,
            engineGeneration = container.engineGenerationOf(projectKey),
            workspaceId = "ws-1",
            sessionId = "sess-1",
            turnId = "turn-nav-1",
            executionId = "exec-nav-1",
            runId = "run-nav-1",
            port = 1,
        )
        assertTrue(container.runLeases.bindIdentity(ref, identity))
        assertEquals(projectKey, container.engineRunInFlightFor)
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(projectKey).state)

        val started = CompletableDeferred<Unit>()
        val progress = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        // The "agent task": runs in the controller's lifecycle scope, records
        // progress while Code is hidden, then completes and releases the lease
        // naturally (the same releaseOnUnwind path a real turn uses).
        controller.ownedScopeForTest().launch {
            controller.setInput("run:started")
            events += "started"
            started.complete(Unit)
            progress.await()
            controller.setInput("run:progress-while-away")
            events += "progress"
            finish.await()
            controller.setInput("run:done")
            events += "done"
            container.runLeases.release(ref, "turn_ended")
        }

        var codeActive by mutableStateOf(true)

        compose.setContent {
            CrushMobileTheme(themeMode = "light") {
                val nav = rememberNavController()
                CrushShell(
                    navController = nav,
                    fallbackRoute = "chat",
                    codeActive = codeActive,
                    onSelectChat = {
                        codeActive = false
                        true
                    },
                ) {
                    NavHost(navController = nav, startDestination = "chat") {
                        composable("chat") {
                            ChatProbe(
                                controller = container.chatControllerFor(
                                    if (codeActive) projectKey else "",
                                ),
                                tag = if (codeActive) "code-controller" else "chat-controller",
                            )
                        }
                        composable("projects") {
                            Column {
                                Text("projects-screen", Modifier.testTag("projects-screen"))
                                Button(onClick = {
                                    codeActive = true
                                    nav.navigate("chat") {
                                        popUpTo("chat") { inclusive = true }
                                        launchSingleTop = true
                                    }
                                }) { Text("Open project") }
                            }
                        }
                        composable("settings") {
                            Text("settings-screen", Modifier.testTag("settings-screen"))
                        }
                    }
                }
            }
        }

        // 1. Task started and visible on Code.
        compose.waitUntil(10_000) { started.isCompleted && controller.state.value.input == "run:started" }
        compose.onNodeWithTag("code-controller:run:started").assertIsDisplayed()

        // 2. Code -> Chat (binding switch); same project controller stays alive
        //    because its run is still active in the container.
        compose.onNodeWithText("Crush Chat").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-controller:").assertIsDisplayed()
        assertSame("controller survives the Chat tab switch", controller,
            container.chatControllerFor(projectKey))
        val leaseAfterChat = container.runLeases.peek(projectKey)
        assertEquals(RunLeaseState.RUNNING, leaseAfterChat.state)
        assertEquals(ref.leaseId, leaseAfterChat.leaseId)
        assertTrue("no cancellation was requested by navigation", container.runLeases.isHeld(projectKey))

        // 3. Chat -> Settings; task keeps running while hidden.
        compose.onNodeWithText("Settings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-screen").assertIsDisplayed()

        // Progress emitted while Code/Chat are not visible is retained by the
        // controller and observed on return (no lost observer state).
        compose.runOnIdle { progress.complete(Unit) }
        compose.waitUntil(10_000) { controller.state.value.input == "run:progress-while-away" }
        assertTrue("the run is still the same active run", container.runLeases.isHeld(projectKey))

        // 4. Settings -> Crush Code -> project row opens Code again. This is
        //    the popUpTo(chat, inclusive) transition that used to clear the
        //    ViewModel and interrupt the task.
        compose.onNodeWithText("Crush Code").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("projects-screen").assertIsDisplayed()
        compose.onNodeWithText("Open project").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("code-controller:run:progress-while-away").assertIsDisplayed()
        assertSame("opening the project reuses the same controller", controller,
            container.chatControllerFor(projectKey))
        assertEquals("run:progress-while-away", controller.state.value.input)
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(projectKey).state)
        assertTrue("no duplicate run/lease was created", container.runLeases.isHeld(projectKey))

        // 5. Task finishes; result and lease settle honestly on the same run.
        compose.runOnIdle { finish.complete(Unit) }
        compose.waitUntil(10_000) {
            controller.state.value.input == "run:done" &&
                container.runLeases.peek(projectKey).state == RunLeaseState.IDLE
        }
        assertEquals(listOf("started", "progress", "done"), events)
        assertNull("natural completion clears the in-flight marker", container.engineRunInFlightFor)
        assertNull("no stop notice was ever set by navigation", controller.state.value.stopNotice)
        assertSame(controller, container.chatControllerFor(projectKey))
    }

    @Composable
    private fun ChatProbe(controller: ChatViewModel, tag: String) {
        val state by controller.state.collectAsState()
        Text(
            "chat-probe",
            Modifier.testTag("$tag:${state.input}"),
        )
    }
}

/** A tiny controller-store contract test independent of Compose. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppContainerChatControllerStoreTest {

    @Test
    fun `controllers are per instance and released only explicitly`() {
        val container = AppContainer(RuntimeEnvironment.getApplication())
        val project = container.chatControllerFor("pAAAA0001")
        project.setInput("kept")
        val legacy = container.chatControllerFor("")
        assertNotSame(project, legacy)
        assertSame(project, container.chatControllerFor("pAAAA0001"))
        assertEquals("kept", container.chatControllerFor("pAAAA0001").state.value.input)

        container.releaseChatController("pAAAA0001")
        val fresh = container.chatControllerFor("pAAAA0001")
        assertNotSame("release clears the old controller explicitly", project, fresh)
        assertEquals("", fresh.state.value.input)
        assertSame("the legacy controller is independent", legacy, container.chatControllerFor(""))
    }

    @Test
    fun `switching to chat and back during a running project lease keeps controller lease and hold`() {
        val container = AppContainer(RuntimeEnvironment.getApplication())
        val project = ProjectRef(UUID.randomUUID(), "Nav project", File("/tmp/nav-project"))
        assertTrue(container.setActiveProject(project))
        val key = container.instanceKeyFor(project.id)
        container.runtimeFor(key)
        val controller = container.chatControllerFor(key)
        controller.setInput("live-run")

        val grant = container.runLeases.acquire(key, "turn-nav")
        assertTrue(grant is RunLeaseGrant.Granted)
        val lease = (grant as RunLeaseGrant.Granted).ref
        assertTrue(
            container.runLeases.bindIdentity(
                lease,
                RunIdentity(
                    projectId = project.id.toString(),
                    instanceKey = key,
                    engineGeneration = container.engineGenerationOf(key),
                    workspaceId = "ws-1",
                    sessionId = "sess-1",
                    turnId = "turn-nav",
                    executionId = "exec-nav",
                    runId = "run-nav",
                    port = 1,
                ),
            ),
        )
        assertEquals(key, container.engineRunInFlightFor)

        // The production Chat-tab action now calls exactly this instead of
        // vetoing: binding switches to legacy while the project run stays held.
        assertTrue(container.setActiveProject(null))
        assertEquals("", container.activeInstanceKey.value)
        assertEquals(key, container.engineRunInFlightFor)
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(key).state)
        assertEquals(lease.leaseId, container.runLeases.peek(key).leaseId)
        assertSame("project controller survives the Chat switch", controller, container.chatControllerFor(key))
        assertNotSame("legacy Chat gets its own controller", controller, container.chatControllerFor(""))
        assertEquals("live-run", container.chatControllerFor(key).state.value.input)

        // Reopening the project restores the SAME controller and run lease.
        assertTrue(container.setActiveProject(project))
        assertSame(controller, container.chatControllerFor(key))
        assertEquals("live-run", container.chatControllerFor(key).state.value.input)
        assertEquals(lease.leaseId, container.runLeases.peek(key).leaseId)
        assertEquals(RunLeaseState.RUNNING, container.runLeases.peek(key).state)

        assertTrue(container.runLeases.release(lease, "test_turn_end"))
        assertNull(container.engineRunInFlightFor)
    }
}
