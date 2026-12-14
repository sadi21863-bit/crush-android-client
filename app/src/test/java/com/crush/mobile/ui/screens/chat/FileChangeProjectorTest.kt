package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.file.FileChangeCollector
import com.crush.mobile.domain.file.ReviewHistory
import com.crush.mobile.execution.RunIdentity
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Phase 2 split: the file-change projector's honest-outcome contract.
 *
 * These are the pins the ViewModel no longer owns:
 *  - no before-image -> Unmeasured + a Review card that says "not measured";
 *  - a frozen identity is the lookup target, never the fallbacks;
 *  - a failed engine/workspace read -> Unavailable and NO card;
 *  - cancellation propagates and never becomes an outcome.
 */
class FileChangeProjectorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val review = ReviewHistory()

    private fun projector(
        collector: FileChangeCollector = FileChangeCollector(),
        tracked: suspend (String, String, Int?) -> List<String>,
    ) = FileChangeProjector(
        collector = collector,
        reviewHistory = review,
        trackedFiles = tracked,
    )

    private fun identity(
        workspaceId: String = "ws-id",
        sessionId: String = "sess-id",
        port: Int = 1,
    ) = RunIdentity(
        projectId = null,
        instanceKey = "pA",
        engineGeneration = 7L,
        workspaceId = workspaceId,
        sessionId = sessionId,
        turnId = "turn-1",
        executionId = "exec-1",
        runId = "run-1",
        port = port,
    )

    @Test
    fun `no snapshot is unmeasured and records the not-measured card`() = runBlocking {
        var engineCalled = false
        val outcome = projector { _, _, _ ->
            engineCalled = true
            emptyList()
        }.collect(
            capture = RunCapture(temp.root, startedAtMs = 123L),
            snapshot = null,
            identity = null,
            fallbackWorkspace = "ws",
            fallbackSession = "sess",
            fallbackPort = 1,
        )

        assertTrue(outcome is FileChangeOutcome.Unmeasured)
        assertFalse("no engine lookup without a before-image", engineCalled)
        val card = review.cards.value.single()
        assertTrue("the card must say it was not measured", card.changes.snapshotUnavailable)
        assertEquals(123L, card.startedAtMs)
    }

    @Test
    fun `a measured turn uses the frozen identity and records the card`() = runBlocking {
        val file = File(temp.root, "a.txt")
        file.writeText("one\n")
        val collector = FileChangeCollector()
        val snapshot = collector.captureBefore(temp.root, null)
        file.writeText("two\n")

        var lookedUp: Triple<String, String, Int?>? = null
        val capture = RunCapture(temp.root, startedAtMs = 456L)
        val outcome = projector(collector) { ws, sid, port ->
            lookedUp = Triple(ws, sid, port)
            listOf("a.txt")
        }.collect(
            capture = capture,
            snapshot = snapshot,
            identity = identity(),
            fallbackWorkspace = "other-ws",
            fallbackSession = "other-session",
            fallbackPort = 9,
        )

        assertTrue(outcome is FileChangeOutcome.Measured)
        val set = (outcome as FileChangeOutcome.Measured).changes
        assertEquals("sess-id", set.sessionId)
        assertEquals(1, set.fileCount)
        assertEquals(
            "the run identity, not the ViewModel fallbacks",
            Triple("ws-id", "sess-id", 1),
            lookedUp,
        )
        val card = review.cards.value.single()
        assertEquals(temp.root.absolutePath, card.rootPath)
        assertEquals(456L, card.startedAtMs)
        assertEquals("sess-id", card.sessionId)
    }

    @Test
    fun `a lookup failure is unavailable and records no card`() = runBlocking {
        val file = File(temp.root, "a.txt")
        file.writeText("one\n")
        val collector = FileChangeCollector()
        val snapshot = collector.captureBefore(temp.root, null)
        file.writeText("two\n")

        val outcome = projector(collector) { _, _, _ ->
            throw IOException("engine unreachable")
        }.collect(
            capture = RunCapture(temp.root, startedAtMs = 1L),
            snapshot = snapshot,
            identity = identity(),
            fallbackWorkspace = "ws-id",
            fallbackSession = "sess-id",
            fallbackPort = 1,
        )

        assertTrue(outcome is FileChangeOutcome.Unavailable)
        assertTrue("a failed measurement must not fabricate a card", review.cards.value.isEmpty())
    }

    @Test
    fun `cancellation propagates and never becomes an outcome`() = runBlocking {
        val file = File(temp.root, "a.txt")
        file.writeText("one\n")
        val collector = FileChangeCollector()
        val snapshot = collector.captureBefore(temp.root, null)
        file.writeText("two\n")

        var cancelled = false
        try {
            projector(collector) { _, _, _ ->
                throw CancellationException("caller cancelled")
            }.collect(
                capture = RunCapture(temp.root, startedAtMs = 1L),
                snapshot = snapshot,
                identity = identity(),
                fallbackWorkspace = "ws-id",
                fallbackSession = "sess-id",
                fallbackPort = 1,
            )
        } catch (c: CancellationException) {
            cancelled = true
        }

        assertTrue("cancellation must reach the caller", cancelled)
        assertTrue(review.cards.value.isEmpty())
    }
}
