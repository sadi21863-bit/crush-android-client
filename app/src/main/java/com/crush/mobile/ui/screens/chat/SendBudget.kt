package com.crush.mobile.ui.screens.chat

import kotlinx.coroutines.withTimeoutOrNull

/**
 * V2-16 A4: the send-side clocks are split, never one shared wall.
 *
 * The old path wrapped the pre-turn workspace snapshot and the prompt POST in
 * the same 30 s `withTimeoutOrNull`; a slow snapshot stole time from the POST
 * (or a timed-out snapshot suppressed the send). The snapshot keeps a named,
 * bounded budget of its own; the POST keeps the full dedicated 30 s budget.
 * A snapshot timeout is honest ("not measured": the later diff collector
 * records `snapshotUnavailable`), never a fabricated empty before-image.
 */
internal object SendBudget {
    /** Own bound for the capped pre-turn workspace snapshot. */
    const val SNAPSHOT_TIMEOUT_MS = 10_000L

    /** Dedicated bound for the prompt POST only. */
    const val SEND_TIMEOUT_MS = 30_000L

    suspend fun <T> snapshot(
        timeoutMs: Long = SNAPSHOT_TIMEOUT_MS,
        block: suspend () -> T,
    ): T? = withTimeoutOrNull(timeoutMs) { block() }

    suspend fun send(
        timeoutMs: Long = SEND_TIMEOUT_MS,
        block: suspend () -> Result<Unit>,
    ): Result<Unit>? = withTimeoutOrNull(timeoutMs) { block() }
}
