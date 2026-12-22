package com.crush.mobile.debug

import com.crush.mobile.core.debug.FaultHooks

import java.io.IOException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    // P2 cancel fault seam (2026-12-16, docs/cancel-fault-seam-research.md).

    @Test
    fun `the cancel fault commands are allowlisted`() {
        listOf(
            FaultHooks.ARM_CANCEL_HANG,
            FaultHooks.ARM_CANCEL_FAIL,
            FaultHooks.RELEASE_CANCEL_HANG,
            FaultHooks.ARM_CONFIRM_BUSY,
        ).forEach { command ->
            assertEquals(command, FaultHooks.parse("  $command "))
        }
    }

    @Test
    fun `disabled cancel hooks never hold, fail or report busy`() = runTest {
        FaultHooks.enabled = false
        FaultHooks.armCancelHang()
        FaultHooks.armCancelFail()
        FaultHooks.armConfirmBusy()
        FaultHooks.beforeCancelPost()
        FaultHooks.beforeCancelPost()
        assertFalse(FaultHooks.confirmBusyActive())
    }

    @Test
    fun `armed cancel fail throws once and then disarms`() = runTest {
        FaultHooks.enabled = true
        FaultHooks.armCancelFail()
        val first = runCatching { FaultHooks.beforeCancelPost() }
        assertTrue("first cancel must fail", first.exceptionOrNull() is IOException)
        // One-shot: the next cancel goes straight through.
        FaultHooks.beforeCancelPost()
    }

    @Test
    fun `armed cancel hang holds until released and fires once`() = runTest {
        FaultHooks.enabled = true
        FaultHooks.armCancelHang()
        var proceeded = false
        val job = launch {
            FaultHooks.beforeCancelPost()
            proceeded = true
        }
        runCurrent()
        assertFalse("the POST must stay held while armed", proceeded)
        FaultHooks.releaseCancelHang()
        runCurrent()
        assertTrue("release lets the POST proceed", proceeded)
        assertTrue(job.isCompleted)
        // One-shot: the next cancel is not held (runTest would time out if it were).
        FaultHooks.beforeCancelPost()
    }

    @Test
    fun `a held cancel is cancelled by the registry timeout path`() = runTest {
        FaultHooks.enabled = true
        FaultHooks.armCancelHang()
        val result = withTimeoutOrNull(1_000L) { FaultHooks.beforeCancelPost() }
        assertNull("an unanswered hang times out like cancelDeadlineMs", result)
        // The arm was consumed before the wait; the next cancel is not held.
        FaultHooks.beforeCancelPost()
    }

    @Test
    fun `re-arming the hang releases a previously held waiter`() = runTest {
        FaultHooks.enabled = true
        FaultHooks.armCancelHang()
        var firstProceeded = false
        val job = launch {
            FaultHooks.beforeCancelPost()
            firstProceeded = true
        }
        runCurrent()
        assertFalse(firstProceeded)
        FaultHooks.armCancelHang()
        runCurrent()
        assertTrue("the old waiter must not be orphaned", firstProceeded)
        job.join()
        FaultHooks.releaseCancelHang()
    }

    @Test
    fun `release without an armed hang is a harmless no-op`() {
        FaultHooks.enabled = true
        FaultHooks.releaseCancelHang()
    }

    @Test
    fun `armed confirm busy reports busy only inside its window`() {
        FaultHooks.enabled = true
        var now = 1_000L
        FaultHooks.nowMs = { now }
        FaultHooks.armConfirmBusy()
        assertTrue(FaultHooks.confirmBusyActive())
        now += FaultHooks.CONFIRM_BUSY_WINDOW_MS - 1
        assertTrue(FaultHooks.confirmBusyActive())
        now += 2
        assertFalse(FaultHooks.confirmBusyActive())
    }
}
