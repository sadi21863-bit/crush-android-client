package com.crush.mobile.debug

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** R37: the debug fault-hook allowlist and one-shot firing semantics. */
class FaultHooksTest {

    @After
    fun tearDown() {
        FaultHooks.resetForTest()
    }

    @Test
    fun `parse accepts exactly the allowlisted commands`() {
        FaultHooks.ALLOWED_COMMANDS.forEach { command ->
            assertEquals(command, FaultHooks.parse(command))
            assertEquals(command, FaultHooks.parse("  $command  "))
        }
        assertNull(FaultHooks.parse("rm -rf /"))
        assertNull(FaultHooks.parse(""))
        assertNull(FaultHooks.parse(null))
    }

    @Test
    fun `disabled hooks never fire`() {
        var fired = 0
        FaultHooks.enabled = false
        FaultHooks.killer = { fired++ }
        FaultHooks.armQuestionAnswerCrash()
        FaultHooks.armPermissionAnswerCrash()
        FaultHooks.afterQuestionAnswerPost()
        FaultHooks.afterPermissionAnswerPost()
        assertEquals(0, fired)
    }

    @Test
    fun `an armed question hook fires once and then disarms`() {
        var fired = 0
        FaultHooks.enabled = true
        FaultHooks.killer = { fired++ }
        FaultHooks.armQuestionAnswerCrash()
        FaultHooks.afterQuestionAnswerPost()
        FaultHooks.afterQuestionAnswerPost()
        assertEquals(1, fired)
    }

    @Test
    fun `question and permission hooks are independent`() {
        var fired = 0
        FaultHooks.enabled = true
        FaultHooks.killer = { fired++ }
        FaultHooks.armPermissionAnswerCrash()
        FaultHooks.afterQuestionAnswerPost()
        assertEquals(0, fired)
        FaultHooks.afterPermissionAnswerPost()
        assertEquals(1, fired)
        FaultHooks.afterQuestionAnswerPost()
        assertEquals(1, fired)
    }
}
