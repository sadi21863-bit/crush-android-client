package com.crush.mobile.ui.screens.chat

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** H-03: relative-time labels must not freeze at first composition. */
@RunWith(RobolectricTestRunner::class)
class RelativeTimeClockTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the clock advances after the interval`() {
        var fakeNow = 1_000L
        var observed = 0L
        compose.mainClock.autoAdvance = false
        compose.setContent {
            observed = rememberTickingNowMs(intervalMs = 1_000L, nowMs = { fakeNow })
        }

        // First tick: the injected clock has not moved yet.
        compose.mainClock.advanceTimeBy(1_000L)
        compose.waitForIdle()
        assertEquals(1_000L, observed)

        // Second tick: the injected wall clock has advanced.
        fakeNow = 2_000L
        compose.mainClock.advanceTimeBy(1_000L)
        compose.waitForIdle()
        assertEquals(2_000L, observed)
    }
}
