package com.crush.mobile.ui.screens.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Diagnostics card is the DETAIL home for recovered runs, so it groups
 * identical outcomes - but it must never undercount them, and a Dismiss tap
 * must acknowledge exactly the rows that line represents.
 */
class RecoveredRunsGroupingTest {

    @Test
    fun `identical outcomes collapse to one group that carries every id`() {
        val line = "Recovered run: unknown - evidence incomplete"
        val groups = groupRecoveredRuns(
            listOf(
                RecoveredRunEntry("e1", line),
                RecoveredRunEntry("e2", line),
                RecoveredRunEntry("e3", line),
            ),
        )

        assertEquals(1, groups.size)
        assertEquals(line, groups.single().line)
        assertEquals(listOf("e1", "e2", "e3"), groups.single().ids)
    }

    @Test
    fun `distinct outcomes keep their own groups and order`() {
        val first = "Recovered run: send unclear"
        val second = "Recovered run: unknown - evidence incomplete"
        val groups = groupRecoveredRuns(
            listOf(
                RecoveredRunEntry("e1", first),
                RecoveredRunEntry("e2", second),
                RecoveredRunEntry("e3", second),
            ),
        )

        assertEquals(listOf(first, second), groups.map { it.line })
        assertEquals(listOf("e1"), groups[0].ids)
        assertEquals(listOf("e2", "e3"), groups[1].ids)
    }

    @Test
    fun `an empty list produces no card content`() {
        assertEquals(emptyList<RecoveredRunGroup>(), groupRecoveredRuns(emptyList()))
    }
}
