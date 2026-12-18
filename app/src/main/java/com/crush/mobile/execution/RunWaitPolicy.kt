package com.crush.mobile.execution

/**
 * D4 long-run wait policy (decided 2026-12-16).
 *
 * The shipped 60 s x 4 busy-extension budget cancelled a healthy `sleep 260`
 * bash tool at 240 s because Crush v0.100.0 emits no progress frames for bash
 * tools; only `agentInfo().isBusy` is observable. Raising one global timeout
 * would just move the same false-stall failure. Instead each tool family gets
 * a named, bounded wait; a busy-but-silent run is shown as "awaiting" under
 * that policy, and the engine admitting the run is no longer active cancels
 * immediately. No class is unbounded.
 *
 * Long shell commands are backgrounded by the engine and the model's blocking
 * wait arrives as `job_output`, not `bash`, so that wait shares the
 * long-running-shell class rather than the generic 10-minute tool budget.
 */
enum class WaitClass(val label: String, val budgetMs: Long) {
    MODEL_RESPONSE("model response", 5 * 60_000L),
    NETWORK("network/download", 5 * 60_000L),
    CODE_EDIT("code edit", 10 * 60_000L),
    TOOL("tool execution", 10 * 60_000L),
    BUILD_TEST("build/install/test", 25 * 60_000L),
    LONG_SHELL("long-running shell", 30 * 60_000L),
}

sealed interface WaitDecision {
    data object KeepWaiting : WaitDecision
    data class Cancel(val reason: String, val notice: String) : WaitDecision
}

object RunWaitPolicy {
    /** Cadence of the engine busy probe while frames are silent. */
    const val PROBE_INTERVAL_MS = 60_000L

    private val INSTALL_RE = Regex(
        "\\b(npm|yarn|pnpm|bun|pip|pip3|apt|apt-get|apk|gem|cargo)\\s+" +
            "(install|add|get|mod)\\b|\\b(install|package install|download)\\b"
    )
    private val TEST_RE = Regex(
        "\\b(pytest|jest|vitest|mocha|unittest|go test|cargo test|npm test|" +
            "yarn test|gradlew?\\s+[^\"']*test|test)\\b"
    )
    private val BUILD_RE = Regex(
        "\\b(build|compile|gradle|gradlew|make|cmake|ninja|xcodebuild|tsc|" +
            "webpack|vite build|assemble)\\b"
    )

    fun classify(toolName: String?, args: String?): WaitClass {
        val name = toolName.orEmpty().lowercase()
        if (name.isBlank()) return WaitClass.MODEL_RESPONSE
        // The engine backgrounds long shell commands (at its 60 s foreground
        // cap) and the model then blocks on `job_output`. That active wait is
        // the long shell's wait, so it must not fall into the 10-minute
        // generic TOOL class and cancel a healthy 20-minute job.
        if (name in SHELL_JOB_WAIT_TOOLS) return WaitClass.LONG_SHELL
        if (name in NETWORK_TOOLS) return WaitClass.NETWORK
        if (name in CODE_TOOLS) return WaitClass.CODE_EDIT
        if (name in SHELL_TOOLS) {
            val a = args.orEmpty().lowercase()
            return when {
                INSTALL_RE.containsMatchIn(a) -> WaitClass.BUILD_TEST
                TEST_RE.containsMatchIn(a) -> WaitClass.BUILD_TEST
                BUILD_RE.containsMatchIn(a) -> WaitClass.BUILD_TEST
                else -> WaitClass.LONG_SHELL
            }
        }
        return WaitClass.TOOL
    }

    /**
     * Decide after [silentMs] with no frame under [waitClass].
     *
     * - `engineBusy != true` is NOT a silent stall: the engine no longer
     *   reports the run as active, so cancel with a named reason.
     * - a busy engine may stay silent through a long tool; keep awaiting until
     *   the class budget is reached, then cancel with a named budget reason.
     */
    fun decide(waitClass: WaitClass, silentMs: Long, engineBusy: Boolean?): WaitDecision {
        if (engineBusy != true) {
            val reason = if (engineBusy == false) {
                "engine_idle_while_stream_silent"
            } else {
                "engine_state_unavailable_while_stream_silent"
            }
            return WaitDecision.Cancel(
                reason = reason,
                notice = "Cancelled: the engine stopped reporting this run as active while " +
                    "the stream was silent.",
            )
        }
        if (silentMs >= waitClass.budgetMs) {
            return WaitDecision.Cancel(
                reason = "wait_budget_exceeded:${waitClass.name.lowercase()}",
                notice = "Cancelled: ${waitClass.label} exceeded its " +
                    "${waitClass.budgetMs / 60_000}-minute wait limit.",
            )
        }
        return WaitDecision.KeepWaiting
    }

    fun awaitingLabel(waitClass: WaitClass): String =
        "Awaiting ${waitClass.label} (engine busy)"

    private val NETWORK_TOOLS = setOf(
        "fetch", "download", "webfetch", "web_fetch", "websearch", "web_search", "http",
    )
    private val CODE_TOOLS = setOf("write", "edit", "patch", "multiedit", "apply_patch")
    private val SHELL_TOOLS = setOf("bash", "shell", "exec", "exec_command", "run_command")
    private val SHELL_JOB_WAIT_TOOLS = setOf("job_output")
}
