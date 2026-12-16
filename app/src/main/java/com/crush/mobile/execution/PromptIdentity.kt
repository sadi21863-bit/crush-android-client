package com.crush.mobile.execution

/**
 * A3 prompt identity (decided 2026-12-16 with X1 evidence).
 *
 * X1 established that a live engine republishes a parked prompt with the same
 * batch/question/session/tool_call_id, while process death on the tested ROM
 * kills the engine too; read-back is textual and proven only for yes_no.
 *
 * Chosen D3 policy: prompts are attached ONLY when the frame names a session
 * matching exactly one currently-active execution on that engine generation.
 * Missing session id, zero/multiple matching executions, or a stale generation
 * are AMBIGUOUS: the prompt is shown as unmatched, must never be answered or
 * treated as belonging to the current session, and may only be released by a
 * non-ownership action (workspace-level cancel/Stop) or left to the engine
 * ceiling. App-side prompt persistence is deliberately NOT used for recovery:
 * process death reconciles durable runs fail-closed and an orphan republished
 * prompt has no active execution to own it, so it lands in the same ambiguous
 * state.
 */
data class PromptOwner(
    val sessionId: String,
    val runId: String,
    val generation: Long,
    val executionId: String,
)

sealed interface PromptVerdict {
    data class Owned(
        val owner: PromptOwner,
        val toolCallId: String?,
    ) : PromptVerdict

    data class Ambiguous(val reason: String) : PromptVerdict
}

object PromptIdentity {
    fun resolve(
        frameSessionId: String?,
        toolCallId: String?,
        active: List<PromptOwner>,
        currentGeneration: Long,
    ): PromptVerdict {
        val session = frameSessionId?.trim().orEmpty()
        if (session.isEmpty()) return PromptVerdict.Ambiguous("missing_session_id")
        val matches = active.filter { it.sessionId == session }
        if (matches.isEmpty()) return PromptVerdict.Ambiguous("no_active_execution_for_session")
        if (matches.size > 1) return PromptVerdict.Ambiguous("multiple_active_executions_for_session")
        val owner = matches.single()
        if (owner.generation != currentGeneration) {
            return PromptVerdict.Ambiguous("stale_generation")
        }
        return PromptVerdict.Owned(
            owner = owner,
            toolCallId = toolCallId?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}
