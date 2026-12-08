package com.crush.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.crush.mobile.MainActivity
import com.crush.mobile.R

/**
 * Builds the ongoing "a run is active" notification.
 *
 * LOW importance on purpose (V2-16 policy): the service is perceptible and
 * stoppable without buzzing or vibrating on every run. The notification is
 * informational plus one real Stop action; it never implies the app is doing
 * work it is not.
 */
internal class RunNotificationFactory(private val context: Context) {

    fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(BackgroundRunPolicy.CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            BackgroundRunPolicy.CHANNEL_ID,
            "Background runs",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows while Crush is working on a run"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun build(count: Int): Notification {
        ensureChannel()
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, ExecutionForegroundService::class.java)
                .setAction(BackgroundRunPolicy.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, BackgroundRunPolicy.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_crush)
            .setContentTitle(BackgroundRunPolicy.title(count))
            .setContentText(BackgroundRunPolicy.text(count))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(0, BackgroundRunPolicy.stopLabel(count), stopIntent)
            // IMMEDIATE: the user just started a run in the foreground; the
            // service may show its notification without the 10s deferral.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
