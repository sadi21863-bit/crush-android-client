package com.crush.mobile.ui.screens.chat

import com.crush.mobile.domain.file.FileChangeCollector
import com.crush.mobile.domain.file.FileChangeSet
import com.crush.mobile.domain.file.ReviewHistory
import com.crush.mobile.domain.file.WorkspaceSnapshotter
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.util.AppLog
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * Phase 2 of the ChatViewModel split: the file-change measurement pipeline.
 *
 * The ViewModel keeps two things: the pre-turn snapshot slot (it is reset by
 * bootstrap/provider/session paths) and the `_state.fileChanges` write. This
 * class owns the diff, the Review card, and the fail-closed rule: a failed or
 * unmeasured capture never fabricates a one-sided diff.
 */

/** The frozen facts one turn's diff is measured against. */
internal data class RunCapture(
    val root: File,
    val startedAtMs: Long,
)

/** What a turn's file-change capture can honestly say. */
internal sealed interface FileChangeOutcome {

    /** A real diff (possibly empty) was measured and the Review card recorded. */
    data class Measured(val changes: FileChangeSet) : FileChangeOutcome

    /** No pre-turn snapshot: the Review card says "not measured". */
    data object Unmeasured : FileChangeOutcome

    /** The engine/workspace lookup failed: report nothing, record no card. */
    data object Unavailable : FileChangeOutcome
}

internal class FileChangeProjector(
    private val collector: FileChangeCollector,
    private val reviewHistory: ReviewHistory,
    /**
     * The engine's tracked-file list for the frozen run. MUST throw
     * [CancellationException] through untouched.
     */
    private val trackedFiles: suspend (workspaceId: String, sessionId: String, port: Int?) -> List<String>,
) {

    /** Captures the before-image at POST time; the ViewModel stores the slot. */
    fun captureBefore(
        capture: RunCapture,
        previous: WorkspaceSnapshotter.Snapshot?,
    ): WorkspaceSnapshotter.Snapshot? = collector.captureBefore(capture.root, previous)

    suspend fun collect(
        capture: RunCapture,
        snapshot: WorkspaceSnapshotter.Snapshot?,
        identity: RunIdentity?,
        fallbackWorkspace: String?,
        fallbackSession: String?,
        fallbackPort: Int?,
    ): FileChangeOutcome {
        if (snapshot == null) {
            AppLog.w(TAG, "no pre-turn snapshot; file changes not measured")
            recordUnmeasured(capture, identity?.sessionId ?: fallbackSession)
            return FileChangeOutcome.Unmeasured
        }
        // P3: once a run identity is frozen it is the ONLY source for this
        // lookup. The mutable fields may already point at another workspace or
        // session (project switch / openSession during the turn).
        val ws = identity?.workspaceId ?: fallbackWorkspace ?: return FileChangeOutcome.Unavailable
        val sid = identity?.sessionId ?: fallbackSession ?: return FileChangeOutcome.Unavailable
        val callPort = identity?.port ?: fallbackPort

        val result = try {
            val tracked = trackedFiles(ws, sid, callPort)
            collector.collectFull(capture.root, tracked, snapshot)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            AppLog.w(TAG, "file-change collection failed; not reporting changes (${t.javaClass.simpleName})")
            return FileChangeOutcome.Unavailable
        }

        val set = result.changes.copy(sessionId = sid)
        // Retain the turn for Review BEFORE the next capture replaces the
        // snapshot slot; the card copies the maps now.
        reviewHistory.recordTurn(
            sessionId = sid,
            startedAtMs = capture.startedAtMs,
            rootPath = capture.root.absolutePath,
            changes = set,
            beforeTexts = result.changes.diffs.associate { it.path to snapshot.before(it.path) },
            afterTexts = result.afterTexts,
        )
        return FileChangeOutcome.Measured(set)
    }

    /**
     * V2-5 D2: a turn with no pre-turn snapshot is "not measured", not "no
     * changes". The card is retained so Review can say which it is; there is
     * nothing to revert, so the maps stay empty.
     */
    private fun recordUnmeasured(capture: RunCapture, sessionId: String?) {
        reviewHistory.recordTurn(
            sessionId = sessionId,
            startedAtMs = capture.startedAtMs,
            rootPath = capture.root.absolutePath,
            changes = FileChangeSet(
                sessionId = sessionId,
                diffs = emptyList(),
                unreadable = emptyList(),
                snapshotUnavailable = true,
                capturedAtMs = System.currentTimeMillis(),
            ),
            beforeTexts = emptyMap(),
            afterTexts = emptyMap(),
        )
    }

    private companion object {
        const val TAG = "FileChanges"
    }
}
