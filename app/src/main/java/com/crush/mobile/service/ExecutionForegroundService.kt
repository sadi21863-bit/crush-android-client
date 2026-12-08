package com.crush.mobile.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import com.crush.mobile.CrushMobileApp
import com.crush.mobile.util.AppLog

/**
 * Foreground liveness host for an in-flight chat/code run (V2-16).
 *
 * WHAT IT IS: a notification, a wake lock, and a process priority bump while a
 * run already exists. WHAT IT IS NOT: an execution owner. It never starts or
 * stops the engine, never creates or cancels a run, and never retries work.
 * The run remains owned by the chat ViewModel / execution layer; if this
 * service dies, the run is unaffected in ownership and only loses the
 * background liveness guarantee.
 *
 * START_NOT_STICKY: a killed process has no run to host (the in-flight set
 * lives in that process), so the system must not resurrect a notification for
 * work that no longer exists.
 */
class ExecutionForegroundService : Service() {

    private val notificationFactory by lazy { RunNotificationFactory(this) }
    private val handler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null

    private val renewWakeLock = object : Runnable {
        override fun run() {
            // Release/re-acquire resets the platform deadline. A second
            // acquire() on a non-reference-counted lock does not extend the
            // existing timeout, so renewal must cycle the lock.
            acquireWakeLock()
            handler.postDelayed(this, BackgroundRunPolicy.WAKE_LOCK_RENEW_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationFactory.ensureChannel()
        val power = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            BackgroundRunPolicy.WAKE_LOCK_TAG,
        ).apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == BackgroundRunPolicy.ACTION_STOP) {
            // The Stop action only ASKS the owning ViewModel to stop; the
            // keeper emits each active key on its stopRequests flow. Nothing
            // here can cancel a run directly.
            runCatching {
                (application as CrushMobileApp).container.backgroundRuns.requestStop()
            }.onFailure {
                AppLog.w(TAG, "stop action failed: ${it.message}", it)
            }
            return START_NOT_STICKY
        }

        val count = (intent?.getIntExtra(BackgroundRunPolicy.EXTRA_COUNT, 0) ?: 0)
            .coerceAtLeast(1)
        notificationFactory.ensureChannel()
        // API 34+ requires a declared type and the matching permission at
        // startForeground time; below 34 the type argument is ignored.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            BackgroundRunPolicy.NOTIFICATION_ID,
            notificationFactory.build(count),
            type,
        )

        acquireWakeLock()
        handler.removeCallbacks(renewWakeLock)
        handler.postDelayed(renewWakeLock, BackgroundRunPolicy.WAKE_LOCK_RENEW_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(renewWakeLock)
        releaseWakeLock()
        runCatching {
            (application as CrushMobileApp).container.backgroundRuns.onServiceDestroyed()
        }.onFailure {
            AppLog.w(TAG, "onServiceDestroyed failed: ${it.message}", it)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * API 34 deadline path. It exists so a system-imposed stop is logged and
     * completed deterministically instead of throwing after the grace period.
     */
    @Suppress("DEPRECATION")
    override fun onTimeout(startId: Int) {
        AppLog.w(TAG, "foreground service timeout for startId=$startId; stopping")
        stopSelf()
    }

    /** API 35+ carries the type that timed out; same deterministic stop. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w(TAG, "foreground service timeout for startId=$startId type=$fgsType; stopping")
        stopSelf()
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) lock.release()
            lock.acquire(BackgroundRunPolicy.WAKE_LOCK_TIMEOUT_MS)
        } catch (t: Exception) {
            // Never crash the process over a liveness optimisation.
            AppLog.w(TAG, "wake lock acquire failed: ${t.message}", t)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) lock.release()
        } catch (t: Exception) {
            AppLog.w(TAG, "wake lock release failed: ${t.message}", t)
        }
        wakeLock = null
    }

    private companion object {
        const val TAG = "ExecutionForegroundService"
    }
}
