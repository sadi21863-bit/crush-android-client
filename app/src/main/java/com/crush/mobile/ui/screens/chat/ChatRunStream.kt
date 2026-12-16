package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.CrushEvent
import com.crush.mobile.data.crush.PermissionRequest
import com.crush.mobile.data.crush.RunComplete
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.execution.RunIdentity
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
    fun onPermission(request: PermissionRequest)
    fun onQuestion(question: PendingQuestion)
    fun onRunComplete()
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
    private val idleExtensionsMax: Int = 3,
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
                var promptStartMs = 0L
                while (true) {
                    val nowMs = clock()
                    if (promptStartMs == 0L) promptStartMs = nowMs
                    val remaining = promptWaitMs - (nowMs - promptStartMs)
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
                while (true) {
                    val waitingOnPrompt = sink.isPromptOpen()
                    val got =
                        if (waitingOnPrompt) receiveWhilePromptOpen()
                        else withTimeoutOrNull(streamIdleMs) { frames.receiveCatching() }
                    if (got == null) {
                        if (!handle.isStopped) {
                            val busy = sink.probeBusy()
                            if (busy == true && handle.idleExtensions < idleExtensionsMax) {
                                handle.idleExtensions++
                                AppLog.w(
                                    TAG,
                                    "stream idle > ${streamIdleMs / 1000}s for run " +
                                        "${handle.turnId}; engine reports busy - extending " +
                                        "(${handle.idleExtensions}/$idleExtensionsMax)"
                                )
                                continue
                            }
                            AppLog.w(
                                TAG,
                                "stream idle > ${streamIdleMs / 1000}s for run " +
                                    "${handle.turnId}" +
                                    if (busy == true) {
                                        " (extension budget spent); requesting engine cancel"
                                    } else {
                                        "; requesting engine cancel"
                                    }
                            )
                            sink.cancelOnExpiry()
                        }
                        throw StopStream()
                    }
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
                                            durationMs = r.durationMs
                                        )
                                    ) {
                                        completedAny = true
                                        AppLog.i(
                                            TAG,
                                            "tool_result observed instance=${identity.instanceKey} " +
                                                "call=${r.toolCallId.take(12)} " +
                                                "failed=${r.failed} " +
                                                "duration=${r.durationMs}ms"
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
                            val q = PendingQuestion(
                                id = ev.body.firstText(QUESTION_ID_KEYS)
                                    ?: parsed?.batchId.orEmpty(),
                                raw = ev.body,
                                batch = parsed,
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
            }
        }
    }

    private companion object {
        const val TAG = "ChatViewModel"
    }
}
