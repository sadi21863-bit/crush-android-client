package com.crush.mobile.ui.screens.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4 recovery (2026-12-12): the rebind decision that used to be invisible
 * because every Crush run reports the sentinel port 1.
 *
 * A false negative here leaves the app addressing a workspace the restarted
 * engine does not know - measured twice as HTTP 409 "client not attached" with
 * the UI wedged on "Starting the agent..." until a cold restart. A false
 * positive would re-bootstrap a perfectly healthy run.
 */
class EngineRebindTest {

    @Test
    fun `the same run on the same port does not reset`() {
        assertFalse(
            EngineRebind.needsReset(
                boundPort = 1,
                reportedPort = 1,
                boundGeneration = 7,
                currentGeneration = 7,
            )
        )
    }

    @Test
    fun `a new engine generation on the SAME sentinel port resets`() {
        // The measured post-kill bug: Running(port=1) after a restart looked
        // identical to the dead instance.
        assertTrue(
            EngineRebind.needsReset(
                boundPort = 1,
                reportedPort = 1,
                boundGeneration = 7,
                currentGeneration = 8,
            )
        )
    }

    @Test
    fun `a changed port resets even within one generation`() {
        assertTrue(
            EngineRebind.needsReset(
                boundPort = 1,
                reportedPort = 2,
                boundGeneration = 7,
                currentGeneration = 7,
            )
        )
    }

    @Test
    fun `the first bind resets`() {
        assertTrue(
            EngineRebind.needsReset(
                boundPort = null,
                reportedPort = 1,
                boundGeneration = 0,
                currentGeneration = 0,
            )
        )
    }
}
