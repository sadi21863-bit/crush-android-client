package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.file.FileChangeCollector
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * V2-16 A4: the pre-turn snapshot has its own bound and the prompt POST keeps
 * a dedicated budget. The old single 30 s timeout wrapped both operations.
 */
class SendBudgetTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `snapshot and send budgets are independent`() = runTest {
        val snapshot = SendBudget.snapshot(timeoutMs = 10_000L) {
            delay(5_000L)
            "captured"
        }
        assertEquals("captured", snapshot)
        assertEquals(5_000L, currentTime)

        // 5 s snapshot + 25 s POST would have hit the old combined 30 s wall.
        val sent = SendBudget.send(timeoutMs = 30_000L) {
            delay(25_000L)
            Result.success(Unit)
        }
        assertTrue(sent!!.isSuccess)
        assertEquals(30_000L, currentTime)
    }

    @Test
    fun `a snapshot timeout does not consume the send budget`() = runTest {
        val start = currentTime
        val snapshot = SendBudget.snapshot(timeoutMs = 10_000L) {
            delay(15_000L)
            "late"
        }
        assertNull(snapshot)
        assertEquals(10_000L, currentTime - start)

        val sent = SendBudget.send(timeoutMs = 30_000L) {
            delay(29_000L)
            Result.success(Unit)
        }
        assertTrue("POST keeps its full budget after snapshot timeout", sent!!.isSuccess)
        assertEquals(39_000L, currentTime - start)
    }

    @Test
    fun `only the send times out after snapshot succeeds`() = runTest {
        val snapshot = SendBudget.snapshot(timeoutMs = 10_000L) {
            delay(9_000L)
            "ok"
        }
        assertEquals("ok", snapshot)

        val sent = SendBudget.send(timeoutMs = 30_000L) {
            delay(30_001L)
            Result.success(Unit)
        }
        assertNull("send timeout is scoped to the POST", sent)
        assertEquals(39_000L, currentTime)
    }

    @Test
    fun `large capped workspace snapshot completes inside its bound and send proceeds`() =
        runBlocking {
            val root = tmp.newFolder("large-workspace")
            val payload = "x".repeat(1024)
            repeat(400) { i ->
                File(root, "file-$i.txt").writeText(payload)
            }
            val collector = FileChangeCollector()
            val snapshot = SendBudget.snapshot(timeoutMs = 10_000L) {
                withContext(Dispatchers.IO) { collector.captureBefore(root) }
            }
            assertNotNull("capped tree must snapshot inside its own bound", snapshot)
            assertEquals("default snapshot cap holds", 400, snapshot!!.contents.size)

            val sent = SendBudget.send(timeoutMs = 30_000L) {
                // The send budget begins after snapshot completion; a small
                // virtual-free real path proves the split sequencing works.
                Result.success(Unit)
            }
            assertTrue(sent!!.isSuccess)
        }
}
