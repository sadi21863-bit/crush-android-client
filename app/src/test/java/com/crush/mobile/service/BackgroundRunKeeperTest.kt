package com.crush.mobile.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V2-16: the keeper is the only thing that maps an in-flight COUNT to the
 * foreground service. These tests pin the seams that a green build would not:
 *
 *  - the FIRST active run starts the service exactly once (a duplicate start
 *    re-runs startForeground and is the common "two hosts" defect);
 *  - a growing count only UPDATES the notification, never starts a second
 *    service;
 *  - a denied start is recorded and retried on the NEXT count change rather
 *    than looping on the same count;
 *  - Stop is a REQUEST forwarded to the run's owner, never a cancellation here.
 *
 * No real delays: the collector runs on an [UnconfinedTestDispatcher] tied to
 * the test scheduler, so every transition is processed synchronously.
 */
class BackgroundRunKeeperTest {

    /** Records every gateway call in order; can fail its first N starts. */
    private class RecordingGateway(private var startFailures: Int = 0) : KeepAliveGateway {
        val starts = mutableListOf<Int>()
        val updates = mutableListOf<Int>()
        var stops = 0
            private set

        override fun start(activeCount: Int) {
            starts += activeCount
            if (startFailures > 0) {
                startFailures--
                throw IllegalStateException("foreground service denied")
            }
        }

        override fun update(activeCount: Int) {
            updates += activeCount
        }

        override fun stop() {
            stops++
        }
    }

    /**
     * The keeper's collector is an infinite StateFlow collector, so it lives on
     * [TestScope.backgroundScope] (cancelled when the test ends) rather than on
     * the [TestScope] itself, which `runTest` would wait on forever.
     */
    private fun TestScope.keeper(
        inFlight: MutableStateFlow<Set<String>>,
        gateway: KeepAliveGateway,
    ) = BackgroundRunKeeper(
        scope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
        inFlight = inFlight,
        gateway = gateway,
    )

    @Test
    fun `no active run never starts the service`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()

        assertTrue("started with no run: ${gateway.starts}", gateway.starts.isEmpty())
        assertTrue(gateway.updates.isEmpty())
        assertEquals(0, gateway.stops)
        assertEquals(0, keeper.status.value.activeCount)
        assertFalse(keeper.status.value.serviceRunning)
    }

    @Test
    fun `the first active run starts the service exactly once`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()

        assertEquals(listOf(1), gateway.starts)
        assertTrue("an update must not replace the first start", gateway.updates.isEmpty())
        assertEquals(0, gateway.stops)
        assertEquals(1, keeper.status.value.activeCount)
        assertTrue(keeper.status.value.serviceRunning)
        assertNull(keeper.status.value.lastStartError)
    }

    @Test
    fun `a second active run updates the notification without a second start`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()
        inFlight.value = setOf("run-a", "run-b")
        advanceUntilIdle()

        assertEquals(listOf(1), gateway.starts)
        assertEquals(listOf(2), gateway.updates)
        assertEquals(0, gateway.stops)
        assertEquals(2, keeper.status.value.activeCount)
        assertTrue(keeper.status.value.serviceRunning)
    }

    @Test
    fun `the last run ending stops the service and reports idle`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()
        inFlight.value = setOf("run-a", "run-b")
        advanceUntilIdle()
        inFlight.value = emptySet()
        advanceUntilIdle()

        assertEquals(listOf(1), gateway.starts)
        assertEquals(listOf(2), gateway.updates)
        assertEquals(1, gateway.stops)
        assertEquals(0, keeper.status.value.activeCount)
        assertFalse(keeper.status.value.serviceRunning)
    }

    @Test
    fun `a failed start is reported, not thrown, and does not retry in place`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway(startFailures = 1)
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()

        assertEquals(listOf(1), gateway.starts)
        val failed = keeper.status.value
        assertEquals(1, failed.activeCount)
        assertFalse("a failed start must not claim the service runs", failed.serviceRunning)
        assertEquals("foreground service denied", failed.lastStartError)

        // distinctUntilChanged means the SAME count is not re-emitted, so a
        // failed start cannot spin into a retry loop.
        advanceUntilIdle()
        assertEquals("retried without a count change", listOf(1), gateway.starts)
    }

    @Test
    fun `a later count change retries a failed start`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway(startFailures = 1)
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()
        assertFalse(keeper.status.value.serviceRunning)

        // 1 -> 2 is a real count change: running=false lets this try once more.
        inFlight.value = setOf("run-a", "run-b")
        advanceUntilIdle()

        assertEquals(listOf(1, 2), gateway.starts)
        assertEquals(2, keeper.status.value.activeCount)
        assertTrue(keeper.status.value.serviceRunning)
        assertNull("a successful retry must clear the old error", keeper.status.value.lastStartError)
    }

    @Test
    fun `a run starting again after a failure retries the service`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway(startFailures = 1)
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()
        assertFalse(keeper.status.value.serviceRunning)

        // 1 -> 0 publishes the idle count; 0 -> 1 is then a fresh start.
        inFlight.value = emptySet()
        advanceUntilIdle()
        assertEquals(listOf(1), gateway.starts)

        inFlight.value = setOf("run-a")
        advanceUntilIdle()

        assertEquals(listOf(1, 1), gateway.starts)
        assertTrue(keeper.status.value.serviceRunning)
        assertNull(keeper.status.value.lastStartError)
    }

    @Test
    fun `requestStop asks the owner to stop every active run and keeps the host until the count falls`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(setOf("run-a", "run-b"))
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)
        keeper.start()
        advanceUntilIdle()
        assertEquals(listOf(2), gateway.starts)

        val received = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            keeper.stopRequests.collect { received += it }
        }
        runCurrent()

        keeper.requestStop()
        runCurrent()

        // One request per ACTIVE KEY - the keeper never cancels the run itself.
        assertEquals(listOf("run-a", "run-b"), received)
        // P2: the runs are still in flight (the lease is held until the cancel
        // outcome is known), so the host must stay up to protect that POST.
        assertEquals("the host must survive the stop request", 0, gateway.stops)
        assertTrue(keeper.status.value.serviceRunning)
        assertEquals(2, keeper.status.value.activeCount)

        // The last lease settling is what ends the host.
        inFlight.value = emptySet()
        advanceUntilIdle()
        assertEquals(1, gateway.stops)
        assertFalse(keeper.status.value.serviceRunning)
    }

    @Test
    fun `service destruction only clears the running flag`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(setOf("run-a"))
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)
        keeper.start()
        advanceUntilIdle()
        assertTrue(keeper.status.value.serviceRunning)

        val received = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            keeper.stopRequests.collect { received += it }
        }
        runCurrent()

        keeper.onServiceDestroyed()
        runCurrent()

        assertFalse(keeper.status.value.serviceRunning)
        assertEquals("the run itself is unaffected", 1, keeper.status.value.activeCount)
        assertTrue("destruction is not a user stop request", received.isEmpty())
        assertEquals("the kernel already destroyed the service", 0, gateway.stops)
    }

    @Test
    fun `a granted notification permission re-posts the current run state`() = runTest {
        // API 33 measured 2026-12-08: startForeground() can run BEFORE the
        // POST_NOTIFICATIONS answer, and Android 13 does not post the dropped
        // notification retroactively. The first run after a fresh install was
        // notification-less; the next run posted id 4127 normally. The refresh
        // must re-publish the CURRENT count through the ordinary update path.
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a", "run-b")
        advanceUntilIdle()
        assertEquals(listOf(2), gateway.starts)
        assertTrue(gateway.updates.isEmpty())

        keeper.onNotificationPermissionGranted()
        advanceUntilIdle()

        assertEquals("the current count is re-published", listOf(2), gateway.updates)
        assertEquals("a refresh is not a second service start", listOf(2), gateway.starts)
        assertEquals("a refresh never stops the host", 0, gateway.stops)
    }

    @Test
    fun `a notification refresh does nothing when no run is active`() = runTest {
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway()
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        keeper.onNotificationPermissionGranted()
        advanceUntilIdle()

        assertTrue("nothing to post for an idle app", gateway.updates.isEmpty())
        assertTrue(gateway.starts.isEmpty())
        assertEquals(0, gateway.stops)
    }

    @Test
    fun `a notification refresh cannot resurrect a host that never started`() = runTest {
        // A denied FGS start (API 31+ background rule, missing type permission)
        // leaves running=false. Granting notifications must not start the
        // service from a context the platform already refused.
        val inFlight = MutableStateFlow<Set<String>>(emptySet())
        val gateway = RecordingGateway(startFailures = 1)
        val keeper = keeper(inFlight, gateway)

        keeper.start()
        advanceUntilIdle()
        inFlight.value = setOf("run-a")
        advanceUntilIdle()
        assertFalse(keeper.status.value.serviceRunning)

        keeper.onNotificationPermissionGranted()
        advanceUntilIdle()

        assertEquals("no retry outside a count change", listOf(1), gateway.starts)
        assertTrue(gateway.updates.isEmpty())
        assertFalse(keeper.status.value.serviceRunning)
    }
}
