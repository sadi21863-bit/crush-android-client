package com.crush.mobile.debug

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.crush.mobile.CrushMobileApp
import com.crush.mobile.core.debug.FaultHooks
import com.crush.mobile.service.ExecutionForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * R37: the reachable debug-only fault bridge.
 *
 * Debug source set + debug manifest only. It accepts exactly the allowlisted
 * commands in [FaultHooks.ALLOWED_COMMANDS]; it is not a shell and cannot read
 * app data. The activity has no UI and finishes as soon as the fault is issued.
 *
 * Usage:
 *   adb shell am start -n com.crush.mobile/.debug.FaultBridgeActivity \
 *     -a com.crush.mobile.FAULT --es fault kill_engine
 *
 * Optional `--es instance <key>` selects a project engine; omitted means the
 * container's active instance.
 */
class FaultBridgeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This class exists only in the debug source set. Enabling here keeps
        // the release default (false) with no BuildConfig dependency.
        FaultHooks.enableForDebugBridge()
        val command = FaultHooks.parse(intent?.getStringExtra(EXTRA_FAULT))
        if (command == null) {
            Log.w(TAG, "rejected fault: ${intent?.getStringExtra(EXTRA_FAULT)}")
            finish()
            return
        }
        val app = application as CrushMobileApp
        when (command) {
            FaultHooks.KILL_ENGINE -> {
                val key = intent.getStringExtra(EXTRA_INSTANCE)
                    ?: app.container.activeInstanceKey.value
                val supervisor = app.container.runtimeFor(key).supervisor
                lifecycleScope.launch {
                    supervisor.start()
                    delay(KILL_SETTLE_MS)
                    val signalled = supervisor.killEngineForFaultInjection()
                    Log.i(TAG, "kill_engine instance='$key' signalled=$signalled")
                    finish()
                }
            }
            FaultHooks.CRASH_APP -> {
                Log.i(TAG, "crash_app requested")
                finish()
                Process.killProcess(Process.myPid())
            }
            FaultHooks.STOP_FGS -> {
                // V2-16 P4 failure matrix: the foreground service is a liveness
                // host, not an execution owner. Stopping it from inside the app
                // (the shell cannot reach the non-exported service on API 29)
                // must leave the in-flight run untouched.
                val stopped = stopService(
                    Intent(this, ExecutionForegroundService::class.java),
                )
                Log.i(TAG, "stop_fgs requested stopped=$stopped")
                finish()
            }
            FaultHooks.ARM_QUESTION_ANSWER_CRASH -> {
                FaultHooks.armQuestionAnswerCrash()
                Log.i(TAG, "armed question answer-post crash")
                finish()
            }
            FaultHooks.ARM_PERMISSION_ANSWER_CRASH -> {
                FaultHooks.armPermissionAnswerCrash()
                Log.i(TAG, "armed permission answer-post crash")
                finish()
            }
            FaultHooks.ARM_CANCEL_HANG -> {
                FaultHooks.armCancelHang()
                Log.i(TAG, "armed cancel hang (next cancel POST held until release)")
                finish()
            }
            FaultHooks.ARM_CANCEL_FAIL -> {
                FaultHooks.armCancelFail()
                Log.i(TAG, "armed cancel fail (next cancel POST throws)")
                finish()
            }
            FaultHooks.RELEASE_CANCEL_HANG -> {
                FaultHooks.releaseCancelHang()
                Log.i(TAG, "released cancel hang")
                finish()
            }
            FaultHooks.ARM_CONFIRM_BUSY -> {
                FaultHooks.armConfirmBusy()
                Log.i(TAG, "armed confirm busy (next probes report busy)")
                finish()
            }
        }
    }

    private companion object {
        const val TAG = "R37Fault"
        const val EXTRA_FAULT = "fault"
        const val EXTRA_INSTANCE = "instance"
        const val KILL_SETTLE_MS = 1_000L
    }
}
