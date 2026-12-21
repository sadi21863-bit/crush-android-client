package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.data.crush.PermissionRequest
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.execution.RunIdentity
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5 characterization: the frame interpreter is driven with a fake sink
 * and a plain Flow, so the run loop is testable without a ViewModel, engine,
 * or Android. These pin the rows the extraction must preserve.
 */
class RunFrameInterpreterTest {

    private val gson = Gson()

    private class FakeSink : RunStreamSink {
        var promptOpen = false
        var reasoningOff = false
        var streaming = ChatMessage(id = "bubble", role = "assistant", text = "", isStreaming = true)
        val reports = mutableListOf<StreamMessage>()
        var busy: Boolean? = null
        var cancelCalls = 0
        val finishErrors = mutableListOf<StreamMessage>()
        val permissions = mutableListOf<PermissionRequest>()
        val questions = mutableListOf<PendingQuestion>()
        var completeCalls = 0
        var lastWaitingNote: String? = null

        override fun isPromptOpen(): Boolean = promptOpen
        override fun isReasoningOff(): Boolean = reasoningOff
        override fun updateStreaming(transform: (ChatMessage) -> ChatMessage) {
            streaming = transform(streaming)
        }
        override fun appendReport(message: StreamMessage) {
            reports += message
        }
        override suspend fun probeBusy(): Boolean? = busy
        override suspend fun cancelOnExpiry() {
            cancelCalls++
        }
        override suspend fun applyFinishError(message: StreamMessage) {
            finishErrors += message
        }
        override suspend fun onPermission(request: PermissionRequest) {
            permissions += request
        }
        override suspend fun onQuestion(question: PendingQuestion) {
            questions += question
        }
        override fun onRunComplete() {
            completeCalls++
        }
        override fun setWaitingNote(note: String?) {
            lastWaitingNote = note
        }
    }

    private fun ev(type: CrushEvent.PayloadType, body: String): CrushEvent =
        CrushEvent(type, CrushEvent.ChangeType.UPDATED, JsonParser.parseString(body).asJsonObject)

    private fun handle() = RunHandle(turnId = "turn-1", instanceKey = "pA")

    private fun identity() = RunIdentity(
        projectId = null,
        instanceKey = "pA",
        engineGeneration = 1L,
        workspaceId = "ws-1",
        sessionId = "sess-1",
        turnId = "turn-1",
        executionId = "exec-1",
        runId = "run-1",
        port = 1,
    )

    private fun interpreter(
        sink: FakeSink,
        clock: () -> Long = { 1_000L },
    ) = RunFrameInterpreter(
        gson = gson,
        sink = sink,
        clock = clock,
        streamIdleMs = 60_000L,
        idleExtensionsMax = 3,
        promptWaitMs = 600_000L,
    )

    @Test
    fun `assistant message and matching run_complete end the run`() = runTest {
        val sink = FakeSink()
        val flow = flowOf(
            ev(
                CrushEvent.PayloadType.MESSAGE,
                """{"id":"m1","role":"assistant","parts":[{"type":"text","data":{"text":"hello"}}]}""",
            ),
            ev(
                CrushEvent.PayloadType.RUN_COMPLETE,
                """{"session_id":"sess-1","run_id":"run-1","text":"hello","cancelled":false}""",
            ),
        )
        try {
            interpreter(sink).interpret(flow, "run-1", handle(), identity())
        } catch (_: StopStream) {
        }
        assertEquals("hello", sink.streaming.text)
        assertFalse(sink.streaming.isStreaming)
        assertEquals(1, sink.completeCalls)
    }

    @Test
    fun `a foreign run_complete is ignored and the matching one ends the run`() = runTest {
        val sink = FakeSink()
        val flow = flowOf(
            ev(
                CrushEvent.PayloadType.RUN_COMPLETE,
                """{"session_id":"sess-1","run_id":"other-run","text":"WRONG","cancelled":false}""",
            ),
            ev(
                CrushEvent.PayloadType.RUN_COMPLETE,
                """{"session_id":"sess-1","run_id":"run-1","text":"RIGHT","cancelled":false}""",
            ),
        )
        try {
            interpreter(sink).interpret(flow, "run-1", handle(), identity())
        } catch (_: StopStream) {
        }
        assertEquals("RIGHT", sink.streaming.text)
        assertEquals(1, sink.completeCalls)
    }

    @Test
    fun `a finish-error message reaches applyFinishError`() = runTest {
        val sink = FakeSink()
        val flow = flowOf(
            ev(
                CrushEvent.PayloadType.MESSAGE,
                """{"id":"m1","role":"assistant","parts":[{"type":"finish","data":{"reason":"error","message":"boom"}}]}""",
            ),
            ev(
                CrushEvent.PayloadType.RUN_COMPLETE,
                """{"session_id":"sess-1","run_id":"run-1","text":"","cancelled":false}""",
            ),
        )
        try {
            interpreter(sink).interpret(flow, "run-1", handle(), identity())
        } catch (_: StopStream) {
        }
        assertEquals(1, sink.finishErrors.size)
        assertEquals("boom", sink.finishErrors.single().finishError)
    }

    @Test
    fun `idle expiry probes the engine and cancels when not busy`() = runTest {
        val sink = FakeSink().apply { busy = false }
        val scheduler = testScheduler
        val never = MutableSharedFlow<CrushEvent>()
        var cancelled = false
        try {
            interpreter(sink, clock = { scheduler.currentTime }).interpret(never, "run-1", handle(), identity())
        } catch (_: StopStream) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(1, sink.cancelCalls)
    }
}
