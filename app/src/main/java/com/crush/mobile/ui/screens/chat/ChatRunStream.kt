package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.model.ToolActivityParser
import com.crush.mobile.domain.model.ToolState

import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.data.crush.PermissionRequest
import com.crush.mobile.data.crush.RunComplete
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunWaitPolicy
import com.crush.mobile.execution.WaitDecision
import com.crush.mobile.util.AppLog
import com.google.gson.Gson
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Thrown to end the frame loop when the run is over (complete, idle, prompt ceiling). */
internal class StopStream : RuntimeException(null, null, false, false)

/**
 * Phase 5 of the ChatViewModel split: what the frame interpreter may ask the
 * ViewModel/container to do. Narrow on purpose: the interpreter never writes
 * `_state`, never touches the container stores, and never owns a session.
 */
internal interface RunStreamSink {
    fun isPromptOpen(): Boolean
    fun isReasoningOff(): Boolean
    fun updateStreaming(transform: (ChatMessage) -> ChatMessage)
    fun appendReport(message: StreamMessage)
    suspend fun probeBusy(): Boolean?
    suspend fun cancelOnExpiry()
    suspend fun applyFinishError(message: StreamMessage)
    suspend fun onPermission(request: PermissionRequest)
    suspend fun onQuestion(question: PendingQuestion)
    fun onRunComplete()
    fun setWaitingNote(note: String?)
}

/**
 * The per-run SSE frame interpreter: parses frames, projects assistant/tool/
 * report rows through the sink, parks on prompts, enforces the idle and prompt
 * deadlines, and interprets terminal frames. Everything that identifies the
 * run (handle, identity) is passed in; nothing is read from ViewModel fields.
 */
internal class RunFrameInterpreter(
    private val gson: Gson,
    private val sink: RunStreamSink,
    private val clock: () -> Long = System::currentTimeMillis,
    private val streamIdleMs: Long = 60_000L,
    @Suppress("unused") private val idleExtensionsMax: Int = 3,
    private val promptWaitMs: Long = 600_000L,
) {

    suspend fun interpret(
        events: Flow<CrushEvent>,
        runId: String,
        handle: RunHandle,
        identity: RunIdentity,
    ) {
        coroutineScope {
            // The two event sources have different shapes: the shared router
            // hands over a Channel, the per-turn fallback is a callbackFlow.
            // Funneling both into ONE local channel gives the frame loop a
            // plain receiveCatching() that CAN be raced against the idle
            // deadline.
            val frames = Channel<CrushEvent>(Channel.BUFFERED)
            // Catch-all, not rethrow: consumer exit (stop, idle, thrown) makes
            // the feeder see a closed/cancelled channel - normal teardown. A
            // flow failure (SSE socket dropped) is rethrown through the closed
            // channel so it is painted as an honest error.
            val feeder = launch {
                try {
                    events.collect { frames.send(it) }
                } catch (e: Exception) {
                    if (!frames.isClosedForSend) frames.close(e)
                } finally {
                    frames.close()
                }
            }
            suspend fun receiveWhilePromptOpen(): kotlinx.coroutines.channels.ChannelResult<CrushEvent> {
                AppLog.w(TAG, "prompt-wait: entering (run ${handle.turnId})")
                var promptStartMs: Long? = null
                while (true) {
                    val nowMs = clock()
                    val start = promptStartMs ?: nowMs.also { promptStartMs = it }
                    val remaining = promptWaitMs - (nowMs - start)
                    if (remaining <= 0L) {
                        if (!handle.isStopped) {
                            AppLog.w(
                                TAG,
                                "prompt unanswered > ${promptWaitMs / 60000}min " +
                                    "for run ${handle.turnId}; requesting engine cancel"
                            )
                            sink.cancelOnExpiry()
                        }
                        throw StopStream()
                    }
                    val waiting = withTimeoutOrNull(remaining) { frames.receiveCatching() }
                    if (waiting != null) {
                        AppLog.w(TAG, "prompt-wait: frame received; loop resumes (run ${handle.turnId})")
                        return waiting
                    }
                }
            }
            try {
                var foreignRunCompletes = 0
                var silenceStartedAtMs = clock()
                while (true) {
                    val waitingOnPrompt = sink.isPromptOpen()
                    // D4 (2026-12-16): one named bounded wait per tool class.
                    // A busy-but-silent bash tool is AWAITING under its class
                    // policy, not stalled at a global 240s wall.
                    val activeTool = handle.snapshotTools().lastOrNull { it.isRunning }
                    val waitClass = if (waitingOnPrompt) {
                        null
                    } else {
                        RunWaitPolicy.classify(activeTool?.name, activeTool?.args)
                    }
                    val silentForMs = (clock() - silenceStartedAtMs).coerceAtLeast(0L)
                    val waitWindow = if (waitClass == null) {
                        streamIdleMs
                    } else {
                        minOf(
                            RunWaitPolicy.PROBE_INTERVAL_MS,
                            (waitClass.budgetMs - silentForMs).coerceAtLeast(1L),
                        )
                    }
                    val got =
                        if (waitingOnPrompt) receiveWhilePromptOpen()
                        else withTimeoutOrNull(waitWindow) { frames.receiveCatching() }
                    if (got == null) {
                        if (!handle.isStopped) {
                            val busy = sink.probeBusy()
                            val elapsedMs =
                                (clock() - silenceStartedAtMs).coerceAtLeast(0L)
                            val cls = waitClass ?: RunWaitPolicy.classify(
                                activeTool?.name, activeTool?.args
                            )
                            when (val decision = RunWaitPolicy.decide(cls, elapsedMs, busy)) {
                                WaitDecision.KeepWaiting -> {
                                    handle.idleExtensions++
                                    val label = RunWaitPolicy.awaitingLabel(cls)
                                    AppLog.w(
                                        TAG,
                                        "stream silent ${elapsedMs / 1000}s for run " +
                                            "${handle.turnId}; engine reports busy - $label " +
                                            "(budget ${cls.budgetMs / 60_000}m)",
                                    )
                                    sink.setWaitingNote(label)
                                    continue
                                }
                                is WaitDecision.Cancel -> {
                                    AppLog.w(
                                        TAG,
                                        "wait policy ended run ${handle.turnId}: " +
                                            "${decision.reason} after ${elapsedMs / 1000}s",
                                    )
                                    sink.setWaitingNote(null)
                                    sink.updateStreaming { m ->
                                        m.copy(error = decision.notice)
                                    }
                                    sink.cancelOnExpiry()
                                }
                            }
                        }
                        throw StopStream()
                    }
                    // Any frame restarts the silence window and ends the
                    // awaiting notice; class is recomputed on next wait.
                    silenceStartedAtMs = clock()
                    sink.setWaitingNote(null)
                    val failure = got.exceptionOrNull()
                    val ev = got.getOrNull()
                    if (ev == null) {
                        if (failure != null) throw failure
                        break
                    }
                    when (ev.type) {
                        CrushEvent.PayloadType.MESSAGE -> {
                            val m = gson.fromJson(ev.body, StreamMessage::class.java)
                            // W2: the per-turn stream already owns the exact
                            // execution/run/generation identity.
                            if (m.finishError != null) {
                                sink.applyFinishError(m)
                            }
                            if (m.role == "assistant") {
                                // Crush republishes the WHOLE message, so tool
                                // rows accumulate by call id across LLM steps.
                                val merge = handle.mergeTools(
                                    m.toolCalls.mapNotNull(ToolActivityParser::from)
                                )
                                merge.added.forEach { t ->
                                    if (t.name in DELEGATION_TOOLS) {
                                        handle.dispatchedSubAgent = true
                                    }
                                    AppLog.i(
                                        TAG,
                                        "tool_call observed instance=${identity.instanceKey} " +
                                            "name=${t.name} run=${handle.turnId.take(8)}"
                                    )
                                }
                                val reasoningOff = sink.isReasoningOff()
                                sink.updateStreaming {
                                    it.copy(
                                        text = m.text.ifBlank { it.text },
                                        thinking = if (reasoningOff) "" else m.thinking.ifBlank { it.thinking },
                                        tools = merge.tools.ifEmpty { it.tools },
                                        unknownText = m.unknownText,
                                        error = m.finishError ?: it.error
                                    )
                                }
                            } else if (m.role == "tool" && m.toolResults.isNotEmpty()) {
                                var completedAny = false
                                m.toolResults.forEach { r ->
                                    if (r.toolCallId.isNotBlank() &&
                                        handle.completeTool(
                                            callId = r.toolCallId,
                                            failed = r.failed,
                                            durationMs = r.durationMs,
                                            output = r.output,
                                            error = r.error,
                                        )
                                    ) {
                                        completedAny = true
                                        AppLog.i(
                                            TAG,
                                            "tool_result observed instance=${identity.instanceKey} " +
                                                "call=${r.toolCallId.take(12)} " +
                                                "failed=${r.failed} " +
                                                "duration=${r.durationMs}ms " +
                                                "outputChars=${r.output.length} " +
                                                "errorChars=${r.error?.length ?: 0}"
                                        )
                                    }
                                }
                                if (completedAny) {
                                    sink.updateStreaming { it.copy(tools = handle.snapshotTools()) }
                                }
                            } else if (m.subAgentReports.isNotEmpty()) {
                                sink.appendReport(m)
                            }
                        }

                        CrushEvent.PayloadType.PERMISSION_REQUEST -> {
                            val req = gson.fromJson(ev.body, PermissionRequest::class.java)
                            if (req.id.isNotBlank()) {
                                sink.onPermission(req)
                            } else {
                                AppLog.w(TAG, "permission request with BLANK id dropped; pendingPermission NOT set")
                            }
                        }

                        CrushEvent.PayloadType.QUESTION_REQUEST -> {
                            val parsed = QuestionBatchParser.parse(ev.body)
                            val qSession = ev.body.firstText(listOf("session_id")).orEmpty()
                            val qTool = ev.body.firstText(listOf("tool_call_id")).orEmpty()
                            val q = PendingQuestion(
                                id = ev.body.firstText(QUESTION_ID_KEYS)
                                    ?: parsed?.batchId.orEmpty(),
                                raw = ev.body,
                                batch = parsed,
                                sessionId = qSession,
                                toolCallId = qTool,
                            )
                            sink.onQuestion(q)
                        }

                        CrushEvent.PayloadType.RUN_COMPLETE -> {
                            val rc = gson.fromJson(ev.body, RunComplete::class.java)
                            if (rc.runId == runId) {
                                sink.onRunComplete()
                                // STRICT MATCH: an empty/foreign run_complete
                                // must not finalise this turn. Count them
                                // (bounded) and keep waiting.
                                val nowMs = clock()
                                sink.updateStreaming {
                                    it.copy(
                                        isStreaming = false,
                                        text = rc.text.ifBlank { it.text },
                                        // C18: a cancelled completion is not a
                                        // successful answer.
                                        error = if (rc.cancelled) "Cancelled" else it.error,
                                        tools = it.tools.map { t ->
                                            if (t.isRunning) {
                                                t.copy(
                                                    state = ToolState.COMPLETED,
                                                    finishedAt = if (t.finishedAt > 0L) {
                                                        t.finishedAt
                                                    } else {
                                                        nowMs
                                                    }
                                                )
                                            } else {
                                                t
                                            }
                                        }
                                    )
                                }
                                throw StopStream()
                            } else {
                                foreignRunCompletes++
                                if (foreignRunCompletes <= 3) {
                                    AppLog.w(
                                        TAG,
                                        "run_complete ignored: runId='${rc.runId}' " +
                                            "while waiting for '$runId' (turn ${handle.turnId}, " +
                                            "foreign #$foreignRunCompletes)"
                                    )
                                }
                            }
                        }

                        else -> Unit
                    }
                }
            } finally {
                frames.close()
                feeder.cancel()
                sink.setWaitingNote(null)
            }
        }
    }

    private companion object {
        const val TAG = "ChatViewModel"
    }
}
