package com.crush.mobile.service

import com.crush.mobile.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the UI may honestly say about the liveness host right now. */
data class BackgroundRunSnapshot(
    val activeCount: Int = 0,
    val serviceRunning: Boolean = false,
    val lastStartError: String? = null,
)

/**
 * The Android seam. Implemented by [AndroidKeepAliveGateway]; faked in tests.
 *
 * None of these methods may start, stop or cancel an execution - they only
 * control the foreground service and its notification.
 */
interface KeepAliveGateway {
    fun start(activeCount: Int)
    fun update(activeCount: Int)
    fun stop()
}

/**
 * Maps the container's in-flight run set to the foreground service lifecycle.
 *
 * The keeper is a PRODUCER of two side effects:
 *  - foreground service start/update/stop, driven by the ACTIVE COUNT; and
 *  - [stopRequests], one key per active run, when the notification's Stop
 *    action asks the owning ViewModel to run its ordinary stop path.
 *
 * It deliberately does not own a cancellation path: a stop request is only a
 * request, and only the ViewModel that created the run may cancel it.
 */
class BackgroundRunKeeper(
    private val scope: CoroutineScope,
    private val inFlight: StateFlow<Set<String>>,
    private val gateway: KeepAliveGateway,
) {
    private val lock = Any()

    /** Guarded by [lock]: whether the service should currently be running. */
    private var running = false
    private var collector: Job? = null

    private val _status = MutableStateFlow(BackgroundRunSnapshot())
    val status: StateFlow<BackgroundRunSnapshot> = _status.asStateFlow()

    /**
     * Keys whose run the user asked to stop from the notification. `tryEmit`
     * keeps the service's action callback non-suspending; DROP_OLDEST keeps a
     * slow collector from stalling it. No replay: a request emitted with no
     * ViewModel subscribed has no run owner left to consume it.
     */
    val stopRequests: MutableSharedFlow<String> = MutableSharedFlow(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Idempotent: the activity may call this on every onCreate. */
    fun start() {
        val job = synchronized(lock) {
            collector ?: scope.launch(start = CoroutineStart.LAZY) {
                inFlight.map { it.size }
                    .distinctUntilChanged()
                    .collect { count -> onActiveCount(count) }
            }.also { collector = it }
        }
        // Started outside the lock: the collector runs on the main dispatcher
        // and its first emission may synchronously start the service. Job.start()
        // is idempotent, so a concurrent second start() is harmless.
        job.start()
    }

    /** Cancels the collector and stops the gateway if it is running. */
    fun stop() {
        val job = synchronized(lock) {
            collector.also { collector = null }
        }
        job?.cancel()
        val wasRunning = synchronized(lock) { running }
        if (wasRunning) {
            stopGateway()
        }
        synchronized(lock) { running = false }
        publish(inFlight.value.size)
    }

    /**
     * The notification's Stop action. Emits every active key for the owning
     * ViewModel to cancel through its ordinary stop path; the keeper itself
     * never cancels an execution.
     *
     * P2 (2026-12-13): the host is deliberately NOT stopped here. A stop
     * request is not the end of the run: the container lease stays held while
     * the server-side cancel is unresolved, and that POST is exactly the work a
     * Doze freeze would break. The count-driven path ([onActiveCount]) stops the
     * host when the last lease settles, so the notification outlives the tap by
     * at most the cancellation deadline - and never claims the run is over.
     */
    fun requestStop() {
        inFlight.value.forEach { key -> stopRequests.tryEmit(key) }
        publish(inFlight.value.size)
    }

    /** Android may destroy the service independently (task removal, timeout). */
    fun onServiceDestroyed() {
        synchronized(lock) { running = false }
        _status.update { it.copy(serviceRunning = false) }
    }

    /**
     * Re-publishes the ongoing notification once POST_NOTIFICATIONS is granted
     * (API 33+, measured 2026-12-08 on a Samsung SM-G770F).
     *
     * The service starts WITH the run, and the permission prompt is triggered
     * by that same run-start event, so `startForeground()` can win the race.
     * Android 13 then posts nothing and does NOT post it retroactively when the
     * user taps Allow: the first run after a fresh install showed no
     * notification at all, while the very next run posted id 4127 normally.
     *
     * This only re-posts the CURRENT state through the normal update path -
     * same guarantees as [requestStop]: it never starts, stops or cancels a
     * run, and it is a no-op when nothing is in flight or the host is down.
     */
    fun onNotificationPermissionGranted() {
        val count = inFlight.value.size
        if (count <= 0) return
        val runningNow = synchronized(lock) { running }
        if (!runningNow) return
        updateService(count)
    }

    private fun onActiveCount(count: Int) {
        val active = count > 0
        val runningNow = synchronized(lock) { running }
        when {
            BackgroundRunPolicy.shouldStart(runningNow, active) -> startService(count)
            BackgroundRunPolicy.shouldStop(runningNow, active) -> stopServiceForCount(count)
            runningNow && active -> updateService(count)
            // Nothing to host; still publish the count so the status is not
            // stale between "run ended" and "service destroyed".
            else -> publish(count)
        }
    }

    private fun startService(count: Int) {
        try {
            gateway.start(count)
            synchronized(lock) { running = true }
            publish(count)
        } catch (t: Exception) {
            // A denied FGS start (API 31+ background-start rule, or a missing
            // type permission on API 34+) must not crash the process and must
            // not retry in a loop: distinctUntilChanged means the same count
            // will not be re-emitted, and running=false lets the NEXT count
            // change try once more.
            fail("start", count, t)
        }
    }

    private fun updateService(count: Int) {
        try {
            gateway.update(count)
            publish(count)
        } catch (t: Exception) {
            fail("update", count, t)
        }
    }

    private fun stopServiceForCount(count: Int) {
        stopGateway()
        synchronized(lock) { running = false }
        publish(count)
    }

    private fun fail(action: String, count: Int, t: Exception) {
        synchronized(lock) { running = false }
        val message = t.message ?: t.javaClass.simpleName
        AppLog.w(TAG, "$action failed for $count active run(s): $message", t)
        publish(count, message)
    }

    private fun stopGateway() {
        try {
            gateway.stop()
        } catch (t: Exception) {
            AppLog.w(TAG, "stop failed: ${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    private fun publish(count: Int, error: String? = null) {
        _status.value = BackgroundRunSnapshot(
            activeCount = count,
            serviceRunning = synchronized(lock) { running },
            lastStartError = error,
        )
    }

    private companion object {
        const val TAG = "BackgroundRun"
    }
}
