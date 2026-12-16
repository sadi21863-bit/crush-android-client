package com.crush.mobile.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A3/D3 prompt identity + orphan policy from the X1 evidence. */
class PromptIdentityTest {

    private val owner = PromptOwner(
        sessionId = "sess-1",
        runId = "run-1",
        generation = 7L,
        executionId = "exec-1",
    )

    @Test
    fun `a prompt with the active session and current generation is owned`() {
        val verdict = PromptIdentity.resolve(
            frameSessionId = "sess-1",
            toolCallId = "call_1",
            active = listOf(owner),
            currentGeneration = 7L,
        )
        assertTrue(verdict is PromptVerdict.Owned)
        val owned = verdict as PromptVerdict.Owned
        assertEquals(owner, owned.owner)
        assertEquals("call_1", owned.toolCallId)
    }

    @Test
    fun `missing session or zero or multiple matching executions is ambiguous`() {
        assertReason(
            PromptIdentity.resolve(null, "c1", listOf(owner), 7L),
            "missing_session_id",
        )
        assertReason(
            PromptIdentity.resolve("  ", "c1", listOf(owner), 7L),
            "missing_session_id",
        )
        assertReason(
            PromptIdentity.resolve("other", "c1", listOf(owner), 7L),
            "no_active_execution_for_session",
        )
        assertReason(
            PromptIdentity.resolve("sess-1", "c1", emptyList(), 7L),
            "no_active_execution_for_session",
        )
        val second = owner.copy(runId = "run-2", executionId = "exec-2")
        assertReason(
            PromptIdentity.resolve("sess-1", "c1", listOf(owner, second), 7L),
            "multiple_active_executions_for_session",
        )
    }

    @Test
    fun `a changed engine generation is ambiguous regardless of session match`() {
        assertReason(
            PromptIdentity.resolve("sess-1", "c1", listOf(owner), 8L),
            "stale_generation",
        )
    }

    @Test
    fun `an orphan republished prompt has no owner and lands ambiguous not answerable`() {
        // Process death killed the in-process execution list; a republished
        // prompt cannot be matched and is never auto-answered.
        assertReason(
            PromptIdentity.resolve("sess-1", "c1", emptyList(), 7L),
            "no_active_execution_for_session",
        )
    }

    private fun assertReason(verdict: PromptVerdict, expected: String) {
        assertTrue("expected Ambiguous but was $verdict", verdict is PromptVerdict.Ambiguous)
        assertEquals(expected, (verdict as PromptVerdict.Ambiguous).reason)
    }
}
