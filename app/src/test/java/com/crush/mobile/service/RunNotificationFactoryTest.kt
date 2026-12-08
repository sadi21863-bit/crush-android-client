package com.crush.mobile.service

import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * V2-16: the notification is the only user-visible part of the liveness host,
 * so its channel and its wording are pinned.
 *
 * Robolectric is used for the real NotificationChannel/NotificationManager
 * behaviour; the PendingIntents are NOT inspected because their internals are
 * platform bookkeeping, not a decision this app makes. The Stop action's TITLE
 * is asserted because that is the affordance the user actually sees.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RunNotificationFactoryTest {

    @Test
    fun `ensureChannel creates the low importance background channel`() {
        val context = RuntimeEnvironment.getApplication()
        RunNotificationFactory(context).ensureChannel()

        val manager = requireNotNull(
            context.getSystemService(NotificationManager::class.java)
        )
        val channel = requireNotNull(
            manager.getNotificationChannel(BackgroundRunPolicy.CHANNEL_ID)
        ) { "background channel was not created" }

        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
    }

    @Test
    fun `two runs build an ongoing progress notification with Stop all`() {
        val context = RuntimeEnvironment.getApplication()
        val notification = RunNotificationFactory(context).build(2)

        assertTrue(
            "the notification must not be dismissible while the host runs",
            (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
        )
        assertEquals(Notification.CATEGORY_PROGRESS, notification.category)
        assertEquals(
            BackgroundRunPolicy.title(2),
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            BackgroundRunPolicy.text(2),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(1, notification.actions.size)
        assertEquals("Stop all", notification.actions[0].title.toString())
    }

    @Test
    fun `one run's action is the singular Stop`() {
        val context = RuntimeEnvironment.getApplication()
        val notification = RunNotificationFactory(context).build(1)

        assertEquals(1, notification.actions.size)
        assertEquals("Stop", notification.actions[0].title.toString())
        assertEquals(
            BackgroundRunPolicy.title(1),
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
    }
}
