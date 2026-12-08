package com.crush.mobile.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * V2-16: the pure half of the liveness host.
 *
 * The wording is what the notification and the Diagnostics screen show, so it
 * is pinned verbatim rather than asserted with `contains`. The two predicates
 * are pinned as a FULL truth table: `shouldStart`/`shouldStop` are the only
 * things deciding whether the service is started or stopped, and a missing
 * cell is exactly how a "stop when idle" path silently goes dead.
 */
class BackgroundRunPolicyTest {

    @Test
    fun `a single run is described in the singular`() {
        assertEquals("Crush is working", BackgroundRunPolicy.title(1))
        assertEquals("A run is active. Tap to open.", BackgroundRunPolicy.text(1))
        assertEquals("Stop", BackgroundRunPolicy.stopLabel(1))
    }

    @Test
    fun `multiple runs state how many are active`() {
        listOf(2, 3).forEach { count ->
            assertEquals(
                "Crush is working on $count runs",
                BackgroundRunPolicy.title(count),
            )
            assertEquals(
                "$count runs are active. Tap to open.",
                BackgroundRunPolicy.text(count),
            )
            assertEquals("Stop all", BackgroundRunPolicy.stopLabel(count))
        }
    }

    @Test
    fun `shouldStart is true only for active work with no service running`() {
        val expected = mapOf(
            (false to false) to false,
            (false to true) to true,
            (true to false) to false,
            (true to true) to false,
        )

        expected.forEach { (state, want) ->
            val (running, active) = state
            assertEquals(
                "shouldStart(running=$running, active=$active)",
                want,
                BackgroundRunPolicy.shouldStart(running, active),
            )
        }
    }

    @Test
    fun `shouldStop is true only when the service runs with no active work`() {
        val expected = mapOf(
            (false to false) to false,
            (false to true) to false,
            (true to false) to true,
            (true to true) to false,
        )

        expected.forEach { (state, want) ->
            val (running, active) = state
            assertEquals(
                "shouldStop(running=$running, active=$active)",
                want,
                BackgroundRunPolicy.shouldStop(running, active),
            )
        }
    }

    @Test
    fun `the predicates never ask for a start and a stop at the same time`() {
        val states = listOf(false to false, false to true, true to false, true to true)

        states.forEach { (running, active) ->
            assertFalse(
                "both fired for running=$running, active=$active",
                BackgroundRunPolicy.shouldStart(running, active) &&
                    BackgroundRunPolicy.shouldStop(running, active),
            )
        }
    }
}
