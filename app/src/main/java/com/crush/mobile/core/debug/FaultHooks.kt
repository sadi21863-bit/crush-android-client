package com.crush.mobile.core.debug

import com.crush.mobile.util.AppLog
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred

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
 *
 * P2 cancel fault seam (2026-12-15, docs/cancel-fault-seam-research.md): the
 * same pattern makes the cancel path's failure branches reachable on hardware.
 * `arm_cancel_hang` holds the next cancel POST before it is sent until
 * `release_cancel_hang` (or the registry's 15 s deadline cancels the wait);
 * `arm_cancel_fail` throws an IOException before the POST; `arm_confirm_busy`
 * makes the option-(c) idle probe answer "busy" for a bounded window. Every arm
 * is one-shot (the busy window is time-bounded), and none of it does anything
 * unless the debug bridge enabled the hooks.
 */
object FaultHooks {

    const val KILL_ENGINE = "kill_engine"
    const val CRASH_APP = "crash_app"
    const val STOP_FGS = "stop_fgs"
    const val ARM_QUESTION_ANSWER_CRASH = "arm_question_answer_crash"
    const val ARM_PERMISSION_ANSWER_CRASH = "arm_permission_answer_crash"
    const val ARM_CANCEL_HANG = "arm_cancel_hang"
    const val ARM_CANCEL_FAIL = "arm_cancel_fail"
    const val RELEASE_CANCEL_HANG = "release_cancel_hang"
    const val ARM_CONFIRM_BUSY = "arm_confirm_busy"

    /** The only commands the exported debug bridge accepts. */
    val ALLOWED_COMMANDS: Set<String> = setOf(
        KILL_ENGINE,
        CRASH_APP,
        STOP_FGS,
        ARM_QUESTION_ANSWER_CRASH,
        ARM_PERMISSION_ANSWER_CRASH,
        ARM_CANCEL_HANG,
        ARM_CANCEL_FAIL,
        RELEASE_CANCEL_HANG,
        ARM_CONFIRM_BUSY,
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

    // ---------------------------------------------------------------- P2 cancel fault seam

    private enum class CancelFault { NONE, HANG, FAIL }

    private val cancelLock = Any()
    private var cancelFault = CancelFault.NONE
    private var cancelGate: CompletableDeferred<Unit>? = null

    /** Monotonic ms clock for the busy window; injectable for JVM tests. */
    @Volatile
    internal var nowMs: () -> Long = { System.nanoTime() / 1_000_000 }

    @Volatile
    private var confirmBusyUntilMs = 0L

    /**
     * Arm the next cancel POST to be HELD before it is sent. It stays held
     * until [releaseCancelHang] (then the real POST runs and the normal
     * confirm-idle path settles) or until the registry's cancel deadline
     * cancels the wait (`cancel_timeout` -> CANCELLATION_UNKNOWN + quarantine).
     * One-shot. Re-arming releases a previously held waiter.
     */
    fun armCancelHang() {
        if (!enabled) return
        synchronized(cancelLock) {
            cancelGate?.complete(Unit)
            cancelGate = CompletableDeferred()
            cancelFault = CancelFault.HANG
        }
    }

    /** Arm the next cancel POST to fail with IOException before it is sent. One-shot. */
    fun armCancelFail() {
        if (!enabled) return
        synchronized(cancelLock) { cancelFault = CancelFault.FAIL }
    }

    /** Open the hang gate so a held cancel POST proceeds. Harmless when nothing is held. */
    fun releaseCancelHang() {
        if (!enabled) return
        synchronized(cancelLock) { cancelGate?.complete(Unit) }
    }

    /**
     * Called by the container immediately BEFORE the cancel POST. A no-op unless
     * the debug bridge enabled the hooks and a cancel fault is armed.
     */
    suspend fun beforeCancelPost() {
        if (!enabled) return
        val gate: CompletableDeferred<Unit>
        synchronized(cancelLock) {
            when (cancelFault) {
                CancelFault.NONE -> return
                CancelFault.FAIL -> {
                    cancelFault = CancelFault.NONE
                    AppLog.w("FaultHooks", "armed cancel FAIL firing before the POST")
                    throw IOException("fault: cancel_fail")
                }
                CancelFault.HANG -> {
                    cancelFault = CancelFault.NONE
                    gate = cancelGate ?: CompletableDeferred()
                }
            }
        }
        AppLog.w("FaultHooks", "armed cancel HANG holding the POST")
        try {
            gate.await()
        } finally {
            synchronized(cancelLock) { if (cancelGate === gate) cancelGate = null }
        }
        AppLog.w("FaultHooks", "cancel HANG released; POST proceeds")
    }

    /**
     * Option (c) probe fault: for [CONFIRM_BUSY_WINDOW_MS] the confirm probe
     * answers "busy" so a successful cancel runs the full 5 s confirm budget
     * and settles `cancel_accepted_but_busy` (UNKNOWN + quarantine).
     */
    fun armConfirmBusy() {
        if (enabled) confirmBusyUntilMs = nowMs() + CONFIRM_BUSY_WINDOW_MS
    }

    /** True while an armed busy window is open; always false unless enabled. */
    fun confirmBusyActive(): Boolean {
        if (!enabled) return false
        val until = confirmBusyUntilMs
        return until != 0L && nowMs() < until
    }

    /** Test-only reset; production code never calls this. */
    internal fun resetForTest() {
        questionAnswerArmed = false
        permissionAnswerArmed = false
        enabled = false
        killer = { android.os.Process.killProcess(android.os.Process.myPid()) }
        synchronized(cancelLock) {
            cancelGate?.complete(Unit)
            cancelGate = null
            cancelFault = CancelFault.NONE
        }
        confirmBusyUntilMs = 0L
        nowMs = { System.nanoTime() / 1_000_000 }
    }

    /** Time a confirm-busy fault lasts (longer than the registry's 5 s budget). */
    const val CONFIRM_BUSY_WINDOW_MS = 10_000L
}
