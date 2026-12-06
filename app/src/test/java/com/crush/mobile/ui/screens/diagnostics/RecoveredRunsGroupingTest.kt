package com.crush.mobile.ui.screens.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Diagnostics card is the DETAIL home for recovered runs, so it may group
 * identical outcomes - but it must never undercount them.
 */
class RecoveredRunsGroupingTest {

    @Test
    fun `identical outcomes collapse to one counted line`() {
        val line = "Recovered run: unknown - evidence incomplete"
        assertEquals(
            listOf(line to 3),
            groupRecoveredLines(listOf(line, line, line)),
        )
    }

    @Test
    fun `distinct outcomes keep their own lines and order`() {
        val first = "Recovered run: send unclear"
        val second = "Recovered run: unknown - evidence incomplete"
        assertEquals(
            listOf(first to 1, second to 2),
            groupRecoveredLines(listOf(first, second, second)),
        )
    }

    @Test
    fun `an empty list produces no card content`() {
        assertEquals(emptyList<Pair<String, Int>>(), groupRecoveredLines(emptyList()))
    }
}
