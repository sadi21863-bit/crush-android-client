package com.crush.mobile.debug

import com.crush.mobile.util.AppLog

/**
 * R37: debug-only crash-point hooks for deterministic recovery evidence.
 *
 * The production call sites invoke these unconditionally; [enabled] defaults
 * to false, so every method is a no-op unless the debug-source
 * `FaultBridgeActivity` (absent from release builds) enables it. An armed hook
 * fires **once**.
 *
 * The process killer is injectable so JVM tests can prove arming, one-shot
 * consumption and the disabled path without killing the test process.
 */
object FaultHooks {

    const val KILL_ENGINE = "kill_engine"
    const val CRASH_APP = "crash_app"
    const val STOP_FGS = "stop_fgs"
    const val ARM_QUESTION_ANSWER_CRASH = "arm_question_answer_crash"
    const val ARM_PERMISSION_ANSWER_CRASH = "arm_permission_answer_crash"

    /** The only commands the exported debug bridge accepts. */
    val ALLOWED_COMMANDS: Set<String> = setOf(
        KILL_ENGINE,
        CRASH_APP,
        STOP_FGS,
        ARM_QUESTION_ANSWER_CRASH,
        ARM_PERMISSION_ANSWER_CRASH,
    )

    /** Returns the trimmed command when it is allowlisted, else null. */
    fun parse(raw: String?): String? =
        raw?.trim()?.takeIf { it in ALLOWED_COMMANDS }

    @Volatile
    internal var enabled: Boolean = false

    /**
     * Enables the hooks. Called only by the debug-source FaultBridgeActivity;
     * release builds do not contain that class, so this stays false there.
     */
    fun enableForDebugBridge() {
        enabled = true
    }

    @Volatile
    internal var killer: () -> Unit = {
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    @Volatile
    private var questionAnswerArmed = false

    @Volatile
    private var permissionAnswerArmed = false

    fun armQuestionAnswerCrash() {
        if (enabled) questionAnswerArmed = true
    }

    fun armPermissionAnswerCrash() {
        if (enabled) permissionAnswerArmed = true
    }

    /** Call after a question-answer POST resolves, before the dialog closes. */
    fun afterQuestionAnswerPost() = fire(question = true)

    /** Call after a permission-grant POST resolves, before the prompt clears. */
    fun afterPermissionAnswerPost() = fire(question = false)

    private fun fire(question: Boolean) {
        if (!enabled) return
        val armed = if (question) questionAnswerArmed else permissionAnswerArmed
        if (!armed) return
        if (question) questionAnswerArmed = false else permissionAnswerArmed = false
        AppLog.w("FaultHooks", "armed answer-post crash firing (question=$question)")
        killer()
    }

    /** Test-only reset; production code never calls this. */
    internal fun resetForTest() {
        questionAnswerArmed = false
        permissionAnswerArmed = false
        enabled = false
        killer = { android.os.Process.killProcess(android.os.Process.myPid()) }
    }
}
