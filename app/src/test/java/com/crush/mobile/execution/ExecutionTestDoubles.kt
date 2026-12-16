package com.crush.mobile.execution

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlin.coroutines.coroutineContext

/**
 * Test-only in-memory [ExecutionDao].
 *
 * WHY THIS EXISTS: "a cancelled reconciler wrote nothing" cannot be proven
 * against a real Room database - its suspend machinery rejects a cancelled job
 * before the query runs, so the assertion would pass even if the reconciler had
 * TRIED to persist an UNKNOWN. This double records every mutation ATTEMPT
 * separately from the COMMITTED writes and applies the same phase predicates
 * as the production SQL, so a test can assert the stronger property: no write
 * was even attempted.
 *
 * It is a controllable stand-in, not a SQL oracle; guards are mirrored for the
 * transitions the recovery paths use.
 */
class RecordingExecutionDao(initial: List<ExecutionEntity> = emptyList()) : ExecutionDao {

    private val rows = LinkedHashMap<String, ExecutionEntity>()

    /** Every mutation-method invocation, whether or not its guard matched. */
    val attempts = mutableListOf<String>()

    /** Only mutations that changed a row (production's affected-row count 1). */
    val writes = mutableListOf<String>()

    /** Optional hook run inside [recoverableRows], before the rows return. */
    var beforeRecoverableRows: (suspend () -> Unit)? = null

    init {
        initial.forEach { rows[it.executionId] = it }
    }

    fun stored(id: String): ExecutionEntity? = rows[id]

    private fun mutate(
        label: String,
        id: String,
        allowed: (ExecutionEntity) -> Boolean,
        transform: (ExecutionEntity) -> ExecutionEntity,
    ): Int {
        attempts += label
        val row = rows[id] ?: return 0
        if (!allowed(row)) return 0
        rows[id] = transform(row)
        writes += label
        return 1
    }

    private fun mutateByRunId(
        label: String,
        runId: String,
        allowed: (ExecutionEntity) -> Boolean,
        transform: (ExecutionEntity) -> ExecutionEntity,
    ): Int {
        attempts += label
        val row = rows.values.lastOrNull { it.runId == runId } ?: return 0
        if (!allowed(row)) return 0
        rows[row.executionId] = transform(row)
        writes += label
        return 1
    }

    /** The five phases the recovery SQL still treats as live. */
    private fun ExecutionEntity.isLivePhase(): Boolean = phase in setOf(
        ExecutionLifecycle.INTENT_RECORDED.name,
        ExecutionLifecycle.SEND_ATTEMPTED.name,
        ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
        ExecutionLifecycle.RUNNING.name,
        ExecutionLifecycle.CANCELLING.name,
    )

    override suspend fun insert(row: ExecutionEntity) {
        attempts += "insert:${row.executionId}"
        rows[row.executionId] = row
        writes += "insert:${row.executionId}"
    }

    override suspend fun byId(id: String): ExecutionEntity? = rows[id]

    override suspend fun recoverableRows(): List<ExecutionEntity> {
        beforeRecoverableRows?.invoke()
        return rows.values
            .filter {
                it.phase == ExecutionLifecycle.UNKNOWN.name || it.isLivePhase()
            }
            .sortedByDescending { it.createdAtMs }
    }

    override suspend fun markSent(id: String, at: Long): Int = mutate(
        "markSent:$id",
        id,
        allowed = { it.phase == ExecutionLifecycle.INTENT_RECORDED.name },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.SEND_ATTEMPTED.name,
                ackState = ExecutionAckState.SENT_UNCONFIRMED.name,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markAcked(id: String, at: Long): Int = mutate(
        "markAcked:$id",
        id,
        allowed = {
            it.phase == ExecutionLifecycle.SEND_ATTEMPTED.name &&
                it.ackState == ExecutionAckState.SENT_UNCONFIRMED.name
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                ackState = ExecutionAckState.ACKED.name,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markAmbiguous(id: String, at: Long): Int = mutate(
        "markAmbiguous:$id",
        id,
        allowed = {
            it.phase == ExecutionLifecycle.SEND_ATTEMPTED.name &&
                it.ackState == ExecutionAckState.SENT_UNCONFIRMED.name
        },
        transform = {
            it.copy(ackState = ExecutionAckState.AMBIGUOUS.name, updatedAtMs = at)
        },
    )

    override suspend fun markRejected(id: String, reason: String, at: Long): Int = mutate(
        "markRejected:$id:$reason",
        id,
        allowed = {
            it.phase == ExecutionLifecycle.SEND_ATTEMPTED.name &&
                it.ackState == ExecutionAckState.SENT_UNCONFIRMED.name
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.FAILED.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markRunning(id: String, at: Long): Int = mutate(
        "markRunning:$id",
        id,
        allowed = { it.phase == ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name },
        transform = { it.copy(phase = ExecutionLifecycle.RUNNING.name, updatedAtMs = at) },
    )

    override suspend fun markRunningByRunId(runId: String, at: Long): Int = mutateByRunId(
        "markRunningByRunId:$runId",
        runId,
        allowed = {
            it.phase == ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name &&
                it.ackState == ExecutionAckState.ACKED.name
        },
        transform = { it.copy(phase = ExecutionLifecycle.RUNNING.name, updatedAtMs = at) },
    )

    override suspend fun byRunId(runId: String): ExecutionEntity? =
        rows.values.lastOrNull { it.runId == runId }

    override suspend fun byExecutionAndRun(
        executionId: String,
        runId: String,
    ): ExecutionEntity? = rows[executionId]?.takeIf { it.runId == runId }

    override suspend fun markRunningExact(
        executionId: String,
        runId: String,
        generation: Long,
        at: Long,
    ): Int = mutate(
        "markRunningExact:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase == ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = { it.copy(phase = ExecutionLifecycle.RUNNING.name, updatedAtMs = at) },
    )

    override suspend fun recordPromptRef(
        executionId: String,
        runId: String,
        generation: Long,
        promptRef: String,
        at: Long,
    ): Int = mutate(
        "recordPromptRef:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase in setOf(
                    ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                    ExecutionLifecycle.RUNNING.name,
                    ExecutionLifecycle.CANCELLING.name,
                ) &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = { it.copy(promptRef = promptRef, updatedAtMs = at) },
    )

    override suspend fun markCancellingExact(
        executionId: String,
        runId: String,
        generation: Long,
        reason: String,
        at: Long,
    ): Int = mutate(
        "markCancellingExact:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase in setOf(
                    ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                    ExecutionLifecycle.RUNNING.name,
                ) &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.CANCELLING.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markCancelUnknownExact(
        executionId: String,
        runId: String,
        generation: Long,
        reason: String,
        at: Long,
    ): Int = mutate(
        "markCancelUnknownExact:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase in setOf(
                    ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                    ExecutionLifecycle.RUNNING.name,
                    ExecutionLifecycle.CANCELLING.name,
                ) &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.UNKNOWN.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markTerminalExact(
        executionId: String,
        runId: String,
        generation: Long,
        phase: String,
        reason: String,
        at: Long,
    ): Int = mutate(
        "markTerminalExact:$executionId:$phase",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase in setOf(
                    ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                    ExecutionLifecycle.RUNNING.name,
                    ExecutionLifecycle.CANCELLING.name,
                ) &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = { it.copy(phase = phase, terminalReason = reason, updatedAtMs = at) },
    )

    override suspend fun correctGenericCompletionToFailed(
        executionId: String,
        runId: String,
        generation: Long,
        reason: String,
        at: Long,
    ): Int = mutate(
        "correctGenericCompletionToFailed:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase == ExecutionLifecycle.COMPLETED.name &&
                it.terminalReason == "confirmed_completion" &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.FAILED.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markFailedExact(
        executionId: String,
        runId: String,
        generation: Long,
        reason: String,
        at: Long,
    ): Int = mutate(
        "markFailedExact:$executionId",
        executionId,
        allowed = {
            it.runId == runId &&
                it.phase in setOf(
                    ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                    ExecutionLifecycle.RUNNING.name,
                    ExecutionLifecycle.CANCELLING.name,
                ) &&
                it.ackState == ExecutionAckState.ACKED.name &&
                it.engineGeneration == generation
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.FAILED.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markTerminalByRunId(
        runId: String,
        phase: String,
        reason: String,
        at: Long,
    ): Int = mutateByRunId(
        "markTerminalByRunId:$runId:$phase",
        runId,
        allowed = {
            it.phase in setOf(
                ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
                ExecutionLifecycle.RUNNING.name,
            ) && it.ackState == ExecutionAckState.ACKED.name
        },
        transform = { it.copy(phase = phase, terminalReason = reason, updatedAtMs = at) },
    )

    override suspend fun markTerminal(
        id: String,
        phase: String,
        reason: String?,
        at: Long,
    ): Int = mutate(
        "markTerminal:$id:$phase",
        id,
        allowed = { it.isLivePhase() },
        transform = { it.copy(phase = phase, terminalReason = reason, updatedAtMs = at) },
    )

    override suspend fun markUnsent(id: String, reason: String, at: Long): Int = mutate(
        "markUnsent:$id",
        id,
        allowed = {
            it.phase in setOf(
                ExecutionLifecycle.INTENT_RECORDED.name,
                ExecutionLifecycle.SEND_ATTEMPTED.name,
            ) && it.ackState !in setOf(
                ExecutionAckState.ACKED.name,
                ExecutionAckState.AMBIGUOUS.name,
            )
        },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.UNSENT.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markUnknown(id: String, reason: String, at: Long): Int = mutate(
        "markUnknown:$id:$reason",
        id,
        allowed = { it.isLivePhase() },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.UNKNOWN.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun markLost(id: String, reason: String, at: Long): Int = mutate(
        "markLost:$id:$reason",
        id,
        allowed = { it.isLivePhase() },
        transform = {
            it.copy(
                phase = ExecutionLifecycle.LOST.name,
                terminalReason = reason,
                updatedAtMs = at,
            )
        },
    )

    override suspend fun observeProgress(id: String, at: Long): Int = mutate(
        "observeProgress:$id",
        id,
        allowed = {
            it.phase in setOf(
                ExecutionLifecycle.RUNNING.name,
                ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED.name,
            )
        },
        transform = { it.copy(progressAtMs = at, updatedAtMs = at) },
    )
}

/**
 * Runs [block] on an INDEPENDENT job and returns whatever escaped it.
 *
 * A test that cancels the CURRENT coroutine to model "the user pressed Stop"
 * would otherwise cancel the test body itself. The detached job confines the
 * cancellation to the code under test, while `await()` still rethrows it
 * exactly as the production caller would observe it.
 */
suspend fun failureOnDetachedJob(block: suspend () -> Unit): Throwable? {
    val job = Job()
    val scope = CoroutineScope(coroutineContext + job)
    return try {
        scope.async { block() }.await()
        null
    } catch (t: Throwable) {
        t
    } finally {
        scope.cancel()
    }
}
