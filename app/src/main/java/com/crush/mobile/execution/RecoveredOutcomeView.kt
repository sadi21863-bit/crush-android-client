package com.crush.mobile.execution

/**
 * A recovered run outcome as one honest line of text. No prompt actions and
 * no claim that execution resumed.
 */
data class RecoveredOutcomeView(
    val id: String,
    val statusLabel: String,
    val detail: String?,
    val detached: Boolean,
    val requiresUserAction: Boolean,
    val active: Boolean,
)

/** Pure projection of controller records; never touches Android or I/O. */
fun List<ExecutionView>.toRecoveredOutcomes(): List<RecoveredOutcomeView> = map { e ->
    RecoveredOutcomeView(
        id = e.executionId,
        statusLabel = when (e.lifecycle) {
            ExecutionLifecycle.UNSENT -> "not sent"
            ExecutionLifecycle.SEND_AMBIGUOUS -> "send unclear"
            ExecutionLifecycle.UNKNOWN -> "unknown - evidence incomplete"
            ExecutionLifecycle.LOST -> "lost"
            ExecutionLifecycle.COMPLETED -> if (e.isCancelled) "Cancelled" else "completed"
            ExecutionLifecycle.FAILED -> "failed"
            else -> "unfinished"
        },
        detail = e.reasonCode,
        detached = e.observation == ObservationState.DETACHED,
        requiresUserAction = e.lifecycle == ExecutionLifecycle.SEND_AMBIGUOUS ||
            e.lifecycle == ExecutionLifecycle.UNKNOWN ||
            e.lifecycle == ExecutionLifecycle.UNSENT,
        active = !e.isTerminal,
    )
}

/** One honest display line; the chat list shows only a count, Diagnostics the details. */
fun RecoveredOutcomeView.displayLine(): String = buildString {
    append("Recovered run: ").append(statusLabel)
    if (detached) append(" - detached from current engine")
    if (requiresUserAction) append(" - your decision needed")
    if (!active) append(" - not active work")
    detail?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
}

/** Dismissed outcomes are hidden from every surface; the Room row stays as evidence. */
fun List<RecoveredOutcomeView>.withoutAcknowledged(ids: Set<String>): List<RecoveredOutcomeView> =
    if (ids.isEmpty()) this else filterNot { it.id in ids }

