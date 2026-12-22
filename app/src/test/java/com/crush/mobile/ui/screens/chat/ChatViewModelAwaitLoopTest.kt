package com.crush.mobile.ui.screens.chat

import android.app.Application
import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.di.AppContainer
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunWaitPolicy
import com.crush.mobile.execution.WaitClass
import com.crush.mobile.execution.WaitDecision
import com.crush.mobile.util.AppLog
import com.google.gson.JsonParser
import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * V2-16 D4/A4: fake-clock tests at the real ChatViewModel awaitStream loop
 * boundary (not just the pure policy). The clock, busy probe and stream are
 * deterministic; no wall-clock sleeps are used inside the loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatViewModelAwaitLoopTest {

    private lateinit var app: Application
    private lateinit var container: AppContainer
    private lateinit var vm: ChatViewModel

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        AppLog.init(app)
        container = AppContainer(app)
        vm = ChatViewModel(app, container, "p-await-test")
    }

    private fun identity() = RunIdentity(
        projectId = null,
        instanceKey = "p-await-test",
        engineGeneration = 0L,
        workspaceId = "ws-1",
        sessionId = "sess-1",
        turnId = "turn-1",
        executionId = "exec-1",
        runId = "run-1",
        port = 1,
    )

    private fun event(type: CrushEvent.PayloadType, bodyJson: String): CrushEvent =
        CrushEvent(type, CrushEvent.ChangeType.UPDATED, JsonParser.parseString(bodyJson).asJsonObject)

    private fun bashToolFrame(command: String = "sleep 260"): CrushEvent {
        val input = "{\\\"command\\\":\\\"$command\\\"}"
        return event(
            CrushEvent.PayloadType.MESSAGE,
            """{"role":"assistant","parts":[{"type":"tool_call","data":{
                "id":"call_1","name":"bash","input":"$input"}}]}""",
        )
    }

    private fun jobOutputToolFrame(): CrushEvent {
        val input = "{\\\"job_id\\\":\\\"job_1\\\"}"
        return event(
            CrushEvent.PayloadType.MESSAGE,
            """{"role":"assistant","parts":[{"type":"tool_call","data":{
                "id":"call_job","name":"job_output","input":"$input"}}]}""",
        )
    }

    private fun textFrame(text: String): CrushEvent =
        event(
            CrushEvent.PayloadType.MESSAGE,
            """{"role":"assistant","parts":[{"type":"text","data":{"text":"$text"}}]}""",
        )

    private fun runCompleteFrame(): CrushEvent =
        event(
            CrushEvent.PayloadType.RUN_COMPLETE,
            """{"run_id":"run-1","session_id":"sess-1","text":"done"}""",
        )

    private fun logText(): String =
        File(app.filesDir, "app.log").takeIf { it.exists() }?.readText().orEmpty()

    private fun seedHandle(): RunHandle {
        val handle = RunHandle("turn-1", "p-await-test")
        val bubble = vm.seedStreamingBubbleForTest("bubble-1")
        handle.bubbleId = bubble
        return handle
    }

    @Test
    fun `healthy busy long shell survives the old 240s boundary, shows awaiting, and completes`() =
        runTest {
            vm.nowMsForTest = { testScheduler.currentTime }
            val probes = mutableListOf<Long>()
            vm.busyProbeForTest = {
                probes += testScheduler.currentTime
                true
            }
            val handle = seedHandle()
            val ch = Channel<CrushEvent>(Channel.UNLIMITED)
            val job = launch {
                runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
            }
            runCurrent()
            ch.send(bashToolFrame())
            runCurrent()

            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(
                RunWaitPolicy.awaitingLabel(WaitClass.LONG_SHELL),
                vm.state.value.waitingNote,
            )
            assertEquals(listOf(60_000L), probes)

            // Through the old 240 s wall (~60 s + 180 s): still running.
            advanceTimeBy(180_000L)
            runCurrent()
            assertFalse("old 240s wall must not cancel a busy long shell", job.isCompleted)
            assertTrue(probes.size >= 4)
            assertEquals(
                RunWaitPolicy.awaitingLabel(WaitClass.LONG_SHELL),
                vm.state.value.waitingNote,
            )

            // Complete well before the 30 min class budget.
            ch.send(runCompleteFrame())
            runCurrent()
            assertTrue(job.isCompleted)
            assertNull("waiting note clears at run end", vm.state.value.waitingNote)
            assertNull(
                "no cancellation error on healthy completion",
                vm.state.value.messages.first { it.id == "bubble-1" }.error,
            )
        }

    @Test
    fun `job_output wait survives the old generic 10 minute tool budget and cancels at 30 minutes`() =
        runTest {
            vm.nowMsForTest = { testScheduler.currentTime }
            vm.busyProbeForTest = { true }
            val handle = seedHandle()
            val ch = Channel<CrushEvent>(Channel.UNLIMITED)
            val job = launch {
                runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
            }
            runCurrent()
            ch.send(jobOutputToolFrame())
            runCurrent()

            // The engine backgrounded a long shell command; the model is
            // blocking on job_output. At the old 10-minute generic TOOL
            // budget a healthy 20-minute job must still be running.
            advanceTimeBy(WaitClass.TOOL.budgetMs)
            runCurrent()
            assertFalse("generic 10m TOOL budget must not cancel job_output", job.isCompleted)
            assertEquals(
                RunWaitPolicy.awaitingLabel(WaitClass.LONG_SHELL),
                vm.state.value.waitingNote,
            )
            val atTenMinutes = logText()
            assertTrue(atTenMinutes.contains("Awaiting long-running shell (engine busy)"))
            assertFalse(atTenMinutes.contains("wait_budget_exceeded:tool"))

            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertFalse("healthy 20-minute job still within the 30m class budget", job.isCompleted)
            assertFalse(logText().contains("wait_budget_exceeded:long_shell"))

            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertTrue(job.isCompleted)
            val expected = RunWaitPolicy.decide(WaitClass.LONG_SHELL, WaitClass.LONG_SHELL.budgetMs, true)
                as WaitDecision.Cancel
            assertEquals("wait_budget_exceeded:long_shell", expected.reason)
            assertEquals(
                expected.notice,
                vm.state.value.messages.first { it.id == "bubble-1" }.error,
            )
            assertTrue(logText().contains("wait_budget_exceeded:long_shell"))
        }

    @Test
    fun `long shell cancels at its 30 minute class budget with the named notice`() = runTest {
        vm.nowMsForTest = { testScheduler.currentTime }
        vm.busyProbeForTest = { true }
        val handle = seedHandle()
        val ch = Channel<CrushEvent>(Channel.UNLIMITED)
        val job = launch {
            runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
        }
        runCurrent()
        ch.send(bashToolFrame())
        runCurrent()

        advanceTimeBy(WaitClass.LONG_SHELL.budgetMs)
        runCurrent()

        assertTrue(job.isCompleted)
        val expected = RunWaitPolicy.decide(WaitClass.LONG_SHELL, WaitClass.LONG_SHELL.budgetMs, true)
            as WaitDecision.Cancel
        assertEquals("wait_budget_exceeded:long_shell", expected.reason)
        assertEquals(
            expected.notice,
            vm.state.value.messages.first { it.id == "bubble-1" }.error,
        )
        assertNull(vm.state.value.waitingNote)
        assertTrue(logText().contains("wait_budget_exceeded:long_shell"))
    }

    @Test
    fun `engine reporting idle or unprobeable cancels with distinct logged reasons`() = runTest {
        // Idle: 60 s silence + busy probe false.
        vm.nowMsForTest = { testScheduler.currentTime }
        vm.busyProbeForTest = { false }
        val handle = seedHandle()
        val ch = Channel<CrushEvent>(Channel.UNLIMITED)
        val idleJob = launch {
            runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
        }
        runCurrent()
        ch.send(bashToolFrame())
        runCurrent()
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(idleJob.isCompleted)
        val idleNotice = (RunWaitPolicy.decide(WaitClass.LONG_SHELL, 60_000L, false) as WaitDecision.Cancel).notice
        assertEquals(idleNotice, vm.state.value.messages.first { it.id == "bubble-1" }.error)
        assertTrue(logText().contains("engine_idle_while_stream_silent"))
    }

    @Test
    fun `unprobeable engine cancels at silence deadline with its distinct reason`() = runTest {
        vm.nowMsForTest = { testScheduler.currentTime }
        vm.busyProbeForTest = { null }
        val handle = seedHandle()
        val ch = Channel<CrushEvent>(Channel.UNLIMITED)
        val job = launch {
            runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
        }
        runCurrent()
        ch.send(bashToolFrame())
        runCurrent()
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(logText().contains("engine_state_unavailable_while_stream_silent"))
    }

    @Test
    fun `a frame resets silence and clears the awaiting note`() = runTest {
        vm.nowMsForTest = { testScheduler.currentTime }
        vm.busyProbeForTest = { true }
        val handle = seedHandle()
        val ch = Channel<CrushEvent>(Channel.UNLIMITED)
        val job = launch {
            runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
        }
        runCurrent()
        ch.send(bashToolFrame())
        runCurrent()
        advanceTimeBy(60_000L)
        runCurrent()
        assertNotNull(vm.state.value.waitingNote)

        ch.send(textFrame("still working"))
        runCurrent()
        assertNull("first frame clears awaiting note", vm.state.value.waitingNote)
        assertFalse(job.isCompleted)

        ch.send(runCompleteFrame())
        runCurrent()
        assertTrue(job.isCompleted)
    }

    @Test
    fun `parked prompt keeps its separate 10 minute ceiling`() = runTest {
        vm.nowMsForTest = { testScheduler.currentTime }
        vm.busyProbeForTest = { true }
        val batch = AskBatch("batch-1", listOf(AskPrompt("q1", AskKind.YES_NO, "Continue?")))
        vm.seedPendingQuestionForTest(
            PendingQuestion(
                id = "batch-1",
                raw = JsonParser.parseString("""{"id":"batch-1"}"""),
                batch = batch,
                sessionId = "sess-1",
                toolCallId = "call_q1",
            ),
        )
        val handle = seedHandle()
        val ch = Channel<CrushEvent>(Channel.UNLIMITED)
        val job = launch {
            runCatching { vm.awaitStreamForTest(ch.receiveAsFlow(), "run-1", handle, identity()) }
        }
        runCurrent()

        advanceTimeBy(599_999L)
        runCurrent()
        assertFalse("prompt ceiling is 10 minutes", job.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue("prompt ceiling releases the turn", job.isCompleted)
        assertEquals(600_000L, testScheduler.currentTime)
        assertTrue(logText().contains("prompt unanswered > 10min"))
    }
}
