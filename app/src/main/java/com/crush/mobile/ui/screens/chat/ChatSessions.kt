package com.crush.mobile.ui.screens.chat

import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.Session
import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.util.AppLog
import kotlinx.coroutines.delay

/**
 * The send path's session-continuity rule (Phase 0.2 of the split research).
 *
 * A session id already held stays valid across a workspace re-attach: the
 * workspace is an attachment handle that comes and goes with the ~30 s reap,
 * while the session is persistent engine state keyed by the workspace cwd.
 * Only a missing id mints a new session; a genuinely lost session is detected
 * from the server's own "session not found" path, never by comparing workspace
 * ids.
 */
internal inline fun heldSessionId(existing: String?, mint: () -> String?): String? =
    existing ?: mint()

/**
 * Phase 4 of the split research: the stateless session wire calls.
 *
 * The ViewModel keeps the session ids, the epoch guard and the `_state` writes;
 * this gateway owns only the retry/ordering rules around the engine calls:
 * a failed listing degrades to empty, resume prefers content over recency, and
 * current-session retries only the client-not-attached race.
 */
internal class SessionGateway(
    private val apiFor: (port: Int) -> CrushApi,
) {

    suspend fun list(port: Int, workspaceId: String): List<Session> =
        runCatchingNonCancellation { apiFor(port).listSessions(workspaceId) }
            .onFailure { AppLog.w(TAG, "listSessions failed: ${it.message}") }
            .getOrDefault(emptyList())

    /**
     * Reports the viewed session. Fire-and-forget callers launch this; a
     * failed report returns false and never throws. [null] clears (landing
     * state).
     */
    suspend fun report(
        port: Int,
        workspaceId: String,
        clientId: String,
        sid: String?,
    ): Boolean {
        // The engine requires the SSE attach (same client id) to be KNOWN
        // before current-session, and on a FRESH engine the attach registration
        // lands slower than this POST - measured 22:18 (test-project's first
        // ever boot: HTTP 409 "client not attached" on the very first call,
        // repeated on the next boot). After an engine RESTART the reconnect
        // ladder can take several seconds (cap 10s), and the original 4x500ms
        // window (2s) expired first. Only THAT race is retried; a genuinely
        // different failure (missing route on old engines) still fails fast.
        var lastFailure: String? = null
        for (n in 1..REPORT_ATTEMPTS) {
            val outcome = runCatchingNonCancellation {
                apiFor(port).currentSession(workspaceId, clientId, sid.orEmpty())
            }
            if (outcome.isSuccess) {
                AppLog.i(TAG, "current-session reported: ${sid?.take(8) ?: "(cleared)"}")
                return true
            }
            lastFailure = outcome.exceptionOrNull()?.message
            if (lastFailure?.contains("client not attached") != true) break
            if (n < REPORT_ATTEMPTS) delay(if (n < 4) 500 else 1500)
        }
        AppLog.w(TAG, "current-session report failed after $REPORT_ATTEMPTS attempts: $lastFailure")
        return false
    }

    companion object {
        private const val TAG = "Sessions"

        /** The 4 quick + 8 slower cadence (~12s total). */
        internal const val REPORT_ATTEMPTS = 12

        /**
         * The newest session that actually has content, else the newest; null
         * when the list is empty. Ordering by recency alone would resume an
         * empty thread created by a bug and look like nothing was fixed.
         */
        internal fun pickResumeSession(list: List<Session>): Session? {
            if (list.isEmpty()) return null
            val withMessages = list.filter { it.messageCount > 0 }
            return withMessages.maxByOrNull { it.updatedAt }
                ?: list.maxByOrNull { it.updatedAt }
        }
    }
}
