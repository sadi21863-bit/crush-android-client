package com.crush.mobile.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * [KeepAliveGateway] backed by the real foreground service.
 *
 * All three methods are fire-and-forget by design: the keeper catches and
 * reports failures, and nothing here may throw into the run's own path.
 */
class AndroidKeepAliveGateway(private val context: Context) : KeepAliveGateway {

    private val notificationFactory by lazy { RunNotificationFactory(context) }

    override fun start(activeCount: Int) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, ExecutionForegroundService::class.java)
                .setAction(BackgroundRunPolicy.ACTION_START)
                .putExtra(BackgroundRunPolicy.EXTRA_COUNT, activeCount),
        )
    }

    /**
     * Updates the ongoing notification's count without restarting the service
     * (a restart would re-run startForeground needlessly).
     *
     * The notification is best-effort. If POST_NOTIFICATIONS is denied on
     * API 33+, notify() is hidden by the platform but the service still runs
     * and remains visible in the Task Manager; that is the documented,
     * accepted denial UX (V2-16 feasibility F6).
     */
    @SuppressLint("MissingPermission", "NotificationPermission")
    override fun update(activeCount: Int) {
        notificationFactory.ensureChannel()
        NotificationManagerCompat.from(context).notify(
            BackgroundRunPolicy.NOTIFICATION_ID,
            notificationFactory.build(activeCount),
        )
    }

    override fun stop() {
        context.stopService(Intent(context, ExecutionForegroundService::class.java))
        NotificationManagerCompat.from(context).cancel(BackgroundRunPolicy.NOTIFICATION_ID)
    }
}
