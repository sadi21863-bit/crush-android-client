package com.crush.mobile.service

/**
 * Pure policy for the background-run foreground service (V2-16).
 *
 * The service is a LIVENESS HOST only: it keeps the process and CPU awake
 * while a chat/code run is already executing. It never starts, stops or
 * owns a run, so every decision here is about the notification and the
 * service, never about the agent.
 *
 * Kept free of Android types so the policy can be asserted from plain JVM
 * tests.
 */
object BackgroundRunPolicy {
    const val CHANNEL_ID = "crush_background_runs"
    const val NOTIFICATION_ID = 4127

    const val ACTION_START = "com.crush.mobile.action.BACKGROUND_RUN_START"
    const val ACTION_STOP = "com.crush.mobile.action.BACKGROUND_RUN_STOP"
    const val EXTRA_COUNT = "com.crush.mobile.extra.BACKGROUND_RUN_COUNT"

    /** Held only while a run is active; renewed by the service's Handler. */
    const val WAKE_LOCK_TAG = "crush:background-run"
    /** Platform deadline: the wake lock is never held past this without renewal. */
    const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
    /** Renew well before the deadline so a live run never loses the CPU. */
    const val WAKE_LOCK_RENEW_MS = 9 * 60 * 1000L

    fun title(count: Int): String =
        if (count == 1) "Crush is working" else "Crush is working on $count runs"

    fun text(count: Int): String =
        if (count == 1) "A run is active. Tap to open." else "$count runs are active. Tap to open."

    fun stopLabel(count: Int): String = if (count == 1) "Stop" else "Stop all"

    fun shouldStart(running: Boolean, active: Boolean): Boolean = active && !running

    fun shouldStop(running: Boolean, active: Boolean): Boolean = !active && running
}
