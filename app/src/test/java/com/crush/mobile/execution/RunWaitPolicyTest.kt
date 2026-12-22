package com.crush.mobile.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D4: per-class bounded waits; a healthy busy bash tool is never false-stalled. */
class RunWaitPolicyTest {

    @Test
    fun `healthy busy sleep 260 survives the old 240s boundary`() {
        val cls = RunWaitPolicy.classify("bash", "{\"command\":\"sleep 260\"}")
        assertEquals(WaitClass.LONG_SHELL, cls)
        assertTrue(RunWaitPolicy.decide(cls, 240_000L, true) is WaitDecision.KeepWaiting)
        assertTrue(RunWaitPolicy.decide(cls, 260_000L, true) is WaitDecision.KeepWaiting)
        assertEquals(
            "Awaiting long-running shell (engine busy)",
            RunWaitPolicy.awaitingLabel(cls),
        )
    }

    @Test
    fun `job_output waiting on a backgrounded shell uses the long shell budget`() {
        val cls = RunWaitPolicy.classify("job_output", """{"job_id":"job_1"}""")
        assertEquals(WaitClass.LONG_SHELL, cls)
        assertTrue(RunWaitPolicy.decide(cls, 20 * 60_000L, true) is WaitDecision.KeepWaiting)
        val cancel = RunWaitPolicy.decide(cls, WaitClass.LONG_SHELL.budgetMs, true)
            as WaitDecision.Cancel
        assertEquals("wait_budget_exceeded:long_shell", cancel.reason)
        assertTrue(cancel.notice.contains(WaitClass.LONG_SHELL.label))
        // Killing a job is not a long wait; it keeps the generic tool budget.
        assertEquals(WaitClass.TOOL, RunWaitPolicy.classify("job_kill", """{"job_id":"job_1"}"""))
    }

    @Test
    fun `each class has a named bounded wait and cancels at its own ceiling`() {
        val cases = listOf(
            Triple(null, null, WaitClass.MODEL_RESPONSE),
            Triple("fetch", "\"https://example.com\"", WaitClass.NETWORK),
            Triple("write", "{\"file_path\":\"a.kt\"}", WaitClass.CODE_EDIT),
            Triple("list", "{}", WaitClass.TOOL),
            Triple("bash", "{\"command\":\"npm install\"}", WaitClass.BUILD_TEST),
            Triple("bash", "{\"command\":\"pytest -q\"}", WaitClass.BUILD_TEST),
            Triple("bash", "{\"command\":\"gradlew assembleDebug\"}", WaitClass.BUILD_TEST),
            Triple("bash", "{\"command\":\"sleep 30 && echo done\"}", WaitClass.LONG_SHELL),
        )
        cases.forEach { (tool, args, expected) ->
            assertEquals("class for $tool $args", expected, RunWaitPolicy.classify(tool, args))
            val justBefore = RunWaitPolicy.decide(expected, expected.budgetMs - 1, true)
            assertTrue("$expected still awaiting before budget", justBefore is WaitDecision.KeepWaiting)
            val atBudget = RunWaitPolicy.decide(expected, expected.budgetMs, true)
            assertTrue("$expected cancels at budget", atBudget is WaitDecision.Cancel)
            val cancel = atBudget as WaitDecision.Cancel
            assertEquals("wait_budget_exceeded:${expected.name.lowercase()}", cancel.reason)
            assertTrue(cancel.notice.contains(expected.label))
        }
        val budgets = WaitClass.entries.map { it.budgetMs }
        assertTrue("every class has a positive bounded budget", budgets.all { it in 60_000L..1_800_000L })
        assertEquals("no unbounded wait", 1_800_000L, WaitClass.LONG_SHELL.budgetMs)
    }

    @Test
    fun `engine reporting not busy or unprobeable cancels with distinct named reasons`() {
        val idle = RunWaitPolicy.decide(WaitClass.LONG_SHELL, 60_000L, false)
        val idleCancel = idle as WaitDecision.Cancel
        assertEquals("engine_idle_while_stream_silent", idleCancel.reason)

        val unknown = RunWaitPolicy.decide(WaitClass.LONG_SHELL, 60_000L, null)
        val unknownCancel = unknown as WaitDecision.Cancel
        assertEquals("engine_state_unavailable_while_stream_silent", unknownCancel.reason)
    }

    @Test
    fun `not-busy is never masked by a large remaining budget`() {
        val decision = RunWaitPolicy.decide(WaitClass.LONG_SHELL, 1_000L, false)
        assertFalse(decision is WaitDecision.KeepWaiting)
    }
}
