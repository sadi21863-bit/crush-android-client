package com.crush.mobile.execution

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A1 process-scoped execution owner.
 *
 * Scope: in-process execution identity, the four independent state dimensions,
 * explicit intents, observation subscription, and keyed invalidation. There is
 * NO durable record yet: the "durable intent before send" guarantee belongs to
 * A2. Until then a started execution is in-memory only and must not be
 * described as recoverable across process death.
 *
 * The controller never starts, stops, restarts or kills an engine, never
 * writes Compose state, and never cancels on a screen leaving. Cancellation is
 * an explicit intent; subscribe/unsubscribe only change observation state.
 */
class ExecutionController(
    private val epochOf: (String) -> Long = { 0L },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val records = ConcurrentHashMap<String, ExecutionView>()
    /**
     * A concurrent SET per instance key, not a plain `mutableSetOf`. The map
     * being concurrent is not enough: `start()` adds while `onInvalidated()`
     * snapshots and `hasActive()` iterates, so the values must be safe to
     * mutate/read concurrently as well. All compound operations additionally
     * hold the `records` monitor so a start and an invalidation cannot interleave.
     */
    private val activeByKey = ConcurrentHashMap<String, MutableSet<String>>()
    private val observerEpochs = ConcurrentHashMap<String, Long>()
    private val _executions = MutableStateFlow<Map<String, ExecutionView>>(emptyMap())
    val executions: StateFlow<Map<String, ExecutionView>> = _executions

    /**
     * Snapshot AND assign under the same monitor as every record mutation.
     * Taking the snapshot outside the lock allowed an older snapshot to be
     * assigned after a newer one had already been published, permanently
     * regressing what observers see until the next publish. Reentrant: callers
     * that already hold [records] simply re-enter it here.
     */
    private fun publish() {
        synchronized(records) {
            _executions.value = records.toMap()
        }
    }

    /**
     * I-01: terminal records are kept for a bounded recovery window, then
     * evicted oldest-first. Active/in-flight records are never touched. Called
     * under the [records] monitor from every insertion point.
     */
    private fun pruneTerminalLocked() {
        val overflow = records.size - MAX_RECORDS
        if (overflow <= 0) return
        records.entries
            .filter { it.value.isTerminal }
            .sortedBy { it.value.lastObservedProgressAt }
            .take(overflow)
            .forEach { (id, _) ->
                records.remove(id)
                observerEpochs.remove(id)
                activeByKey.entries.forEach { it.value.remove(id) }
            }
    }

    companion object {
        private const val MAX_RECORDS = 128
    }

    private fun mutate(id: String, block: (ExecutionView) -> ExecutionView): Boolean {
        synchronized(records) {
            val current = records[id] ?: return false
            if (current.isTerminal) return false
            records[id] = block(current)
        }
        publish()
        return true
    }

    /** Mint a new execution. The controller itself is in-memory; A2 slice 1
     * writes the durable intent from the send path before this is called. */
    fun start(target: ExecutionTarget, runId: String = UUID.randomUUID().toString()): ExecutionView {
        val id = UUID.randomUUID().toString()
        val view = ExecutionView(
            executionId = id,
            runId = runId,
            target = target,
            lifecycle = ExecutionLifecycle.INTENT_RECORDED,
            interaction = InteractionState.NONE,
            observation = ObservationState.DETACHED,
            cancellation = CancellationState.NOT_REQUESTED,
            epoch = epochOf(target.instanceKey),
            lastObservedProgressAt = clock(),
        )
        synchronized(records) {
            records[id] = view
            activeByKey
                .computeIfAbsent(target.instanceKey) { ConcurrentHashMap.newKeySet<String>() }
                .add(id)
            pruneTerminalLocked()
        }
        publish()
        return view
    }

    /**
     * A2 slice 1: adopt a row whose outcome startup reconciliation determined.
     * This is observation of a DECIDED outcome - it never claims a live engine
     * attach and never re-enters an already terminal phase. The controller
     * still owns no I/O and starts/stops no engine.
     */
    fun onRecovered(
        executionId: String,
        runId: String,
        target: ExecutionTarget,
        lifecycle: ExecutionLifecycle,
        reasonCode: String?,
    ): ExecutionView {
        val view = ExecutionView(
            executionId = executionId,
            runId = runId,
            target = target,
            lifecycle = lifecycle,
            interaction = InteractionState.NONE,
            observation = ObservationState.DETACHED,
            cancellation = CancellationState.NOT_REQUESTED,
            epoch = epochOf(target.instanceKey),
            lastObservedProgressAt = clock(),
            reasonCode = reasonCode,
            recovered = true,
        )
        synchronized(records) {
            records[executionId] = view
            activeByKey
                .computeIfAbsent(target.instanceKey) { ConcurrentHashMap.newKeySet<String>() }
                .add(executionId)
            pruneTerminalLocked()
        }
        publish()
        return view
    }

    /**
     * Registers the intent and the pre-send attempt marker BEFORE the HTTP
     * call. The controller performs no I/O: A2 slice 1's durable intent write
     * happens in the send path immediately before this call. This prevents
     * "engine accepted, app has no record" in the live process and never
     * pretends the POST succeeded.
     */
    fun onIntent(target: ExecutionTarget, runId: String): ExecutionView {
        val view = start(target, runId)
        markAttempt(view.executionId)
        return records[view.executionId]!!
    }

    /**
     * P3: freeze the run's immutable identity on its execution record. Called
     * once, after the intent row exists and before the POST. A repeated bind of
     * the same identity is idempotent; a different identity on the same
     * execution is refused rather than retargeted.
     */
    fun bindIdentity(executionId: String, identity: RunIdentity): Boolean {
        synchronized(records) {
            val current = records[executionId] ?: return false
            if (current.isTerminal) return false
            val existing = current.identity
            if (existing != null) return existing == identity
            if (identity.executionId != executionId) return false
            records[executionId] = current.copy(identity = identity)
        }
        publish()
        return true
    }

    /**
     * P3 gate. A view with no frozen identity (recovered rows, pre-P3 records,
     * unit-test fixtures) keeps the run-id contract. A view WITH an identity
     * only accepts frames whose engine generation is known and equal, and whose
     * session - when the wire names one - is this run's session.
     */
    private fun ExecutionView.accepts(event: ExecutionEvent): Boolean {
        val frozen = identity ?: return true
        if (frozen.runId != event.runId) return false
        if (event.executionId != null && event.executionId != executionId) return false
        return frozen.acceptsEvent(event.identityGeneration, event.sessionId)
    }

    fun markAttempt(id: String): Boolean =
        mutate(id) { it.copy(lifecycle = ExecutionLifecycle.SEND_ATTEMPTED) }

    /** Definitive rejection only. Never inferred from a timeout or reset. */
    fun markSubmitRejected(id: String, reasonCode: String): Boolean =
        markTerminal(id, ExecutionLifecycle.FAILED, reasonCode)

    /** Ambiguous POST outcome: terminal UNKNOWN, no automatic retry. */
    fun markAmbiguousSend(id: String, reasonCode: String): Boolean =
        markTerminal(id, ExecutionLifecycle.UNKNOWN, reasonCode)

    fun markSubmissionAcknowledged(id: String): Boolean =
        mutate(id) { it.copy(lifecycle = ExecutionLifecycle.SUBMISSION_ACKNOWLEDGED) }

    /** Only a Confirmed event may advance to RUNNING. */
    fun markRunning(id: String, attribution: Attribution): Boolean {
        if (attribution != Attribution.CONFIRMED) return false
        return mutate(id) { it.copy(lifecycle = ExecutionLifecycle.RUNNING) }
    }

    /** Confirmed routed events are the only engine-side phase authority. */
    fun onConfirmedEvent(instanceKey: String, event: ExecutionEvent) {
        if (event.attribution != Attribution.CONFIRMED) return
        // A superseded/retired declaration is read-only: its late frame may
        // resolve to its own identity durably, but must never mutate a newer
        // execution's in-memory view.
        if (event.superseded) return
        val resolved = synchronized(records) {
            val candidates = activeByKey[instanceKey] ?: return@synchronized null
            // Explicit execution identity is authoritative: an id that cannot
            // be resolved is REJECTED, never silently replaced by a run-id
            // match. Run-id fallback is allowed only when the event has no
            // execution id AND the match is unambiguous.
            val explicit = event.executionId
            if (explicit != null) {
                if (!candidates.contains(explicit)) return@synchronized null
                val view = records[explicit]
                if (view == null || view.runId != event.runId ||
                    view.target.instanceKey != instanceKey
                ) null else explicit to view
            } else {
                val matches = candidates.filter { records[it]?.runId == event.runId }
                val only = if (matches.size == 1) matches.first() else null
                val view = only?.let { records[it] }
                if (view == null || view.target.instanceKey != instanceKey) null else only!! to view
            }
        } ?: return
        val (id, view) = resolved
        // P3: a bound identity is the authority. A frame from another engine
        // generation, another session, or with no generation at all cannot
        // prove this run, so it is REJECTED rather than attributed by run id.
        if (!view.accepts(event)) {
            com.crush.mobile.util.AppLog.w(
                "ExecutionController",
                "confirmed event REJECTED key=$instanceKey id=$id run=${event.runId} " +
                    "type=${event.type}: identity/generation mismatch",
            )
            return
        }
        com.crush.mobile.util.AppLog.i(
            "ExecutionController",
            "confirmed key=$instanceKey id=$id run=${event.runId} type=${event.type}",
        )
        when (event.type) {
            ExecutionEvent.Type.RUN_COMPLETE -> {
                markRunning(id, Attribution.CONFIRMED)
                // W1: the lifecycle stays COMPLETED per the approved contract,
                // but the reason carries the machine-readable cancellation
                // outcome. Never hard-code "success" over a cancelled wire event.
                val reason = event.detail?.takeIf { it.isNotBlank() } ?: "confirmed_completion"
                markTerminal(id, ExecutionLifecycle.COMPLETED, reason)
            }
            ExecutionEvent.Type.MESSAGE, ExecutionEvent.Type.TOOL_CALL,
            ExecutionEvent.Type.TOOL_RESULT, ExecutionEvent.Type.PERMISSION,
            ExecutionEvent.Type.QUESTION -> {
                markRunning(id, Attribution.CONFIRMED)
                observeProgress(id, Attribution.CONFIRMED)
            }
            else -> observeProgress(id, Attribution.CONFIRMED)
        }
    }

    /** Plausible activity updates observation freshness only, never phase. */
    fun observeProgress(id: String, attribution: Attribution, at: Long = clock()): Boolean {
        if (attribution == Attribution.UNATTRIBUTED) return false
        return mutate(id) { it.copy(lastObservedProgressAt = at) }
    }

    fun setNoObservableProgress(id: String): Boolean =
        mutate(id) { it.copy(observation = ObservationState.NO_OBSERVABLE_PROGRESS) }

    fun setInteraction(id: String, state: InteractionState, attribution: Attribution): Boolean {
        if (state != InteractionState.NONE && attribution != Attribution.CONFIRMED) return false
        return mutate(id) { it.copy(interaction = state) }
    }

    /** Resolving a prompt clears interaction only; it never implies resumed execution. */
    fun resolvePrompt(id: String): Boolean =
        mutate(id) { it.copy(interaction = InteractionState.NONE) }

    fun requestCancel(id: String, reasonCode: String): Boolean =
        mutate(id) {
            it.copy(
                lifecycle = ExecutionLifecycle.CANCELLING,
                cancellation = CancellationState.REQUESTED,
                reasonCode = reasonCode,
            )
        }

    /** `resolved` is a request fact, never an execution-terminal fact. */
    fun markCancelResolved(id: String): Boolean =
        mutate(id) { it.copy(cancellation = CancellationState.REQUEST_RESOLVED) }

    fun markTerminal(id: String, lifecycle: ExecutionLifecycle, reasonCode: String? = null): Boolean {
        if (!lifecycle.isTerminal()) return false
        return mutate(id) { it.copy(lifecycle = lifecycle, reasonCode = reasonCode) }
    }

    fun markUnknown(id: String, reasonCode: String): Boolean =
        markTerminal(id, ExecutionLifecycle.UNKNOWN, reasonCode)

    /** Retry is always a NEW execution linked to the old one. */
    fun retry(id: String): ExecutionView? {
        val old = synchronized(records) { records[id] ?: return null }
        val fresh = start(
            target = old.target,
            runId = UUID.randomUUID().toString(),
        )
        synchronized(records) {
            records[fresh.executionId] = fresh.copy(retrySourceExecutionId = id)
        }
        publish()
        return records[fresh.executionId]
    }

    fun subscribe(id: String, ownerEpoch: Long): Flow<ExecutionView> {
        observerEpochs[id] = ownerEpoch
        mutate(id) { it.copy(observation = ObservationState.OBSERVING) }
        return executions.map { it[id] }.filterNotNull()
    }

    /** Detach only. It never cancels, fails, or loses an execution. */
    fun unsubscribe(id: String, ownerEpoch: Long) {
        if (observerEpochs[id] != ownerEpoch) return
        observerEpochs.remove(id)
        mutate(id) { it.copy(observation = ObservationState.DETACHED) }
    }

    /** Called from a destroyed screen: observation only, never cancellation. */
    fun unsubscribeOwner(ownerEpoch: Long) {
        observerEpochs.filter { it.value == ownerEpoch }.keys.toList().forEach { id ->
            observerEpochs.remove(id)
            mutate(id) { it.copy(observation = ObservationState.DETACHED) }
        }
    }

    fun hasActive(instanceKey: String): Boolean = synchronized(records) {
        activeByKey[instanceKey]?.any { id -> records[id]?.isTerminal == false } == true
    }

    /** Called by the container's invalidation listener. Never claims completion. */
    fun onInvalidated(instanceKey: String, source: String) {
        // A1 device evidence: a production invalidation route actually reached
        // the controller. No prompt, transcript or credential is logged.
        com.crush.mobile.util.AppLog.i(
            "ExecutionController",
            "invalidated key=$instanceKey source=$source epoch=${epochOf(instanceKey)}",
        )
        // Snapshot and rewrite under one monitor: a start() on the same key
        // cannot slip between the snapshot and the phase writes.
        synchronized(records) {
            val ids = activeByKey[instanceKey]?.toList().orEmpty()
            ids.forEach { id ->
                val current = records[id] ?: return@forEach
                if (!current.isTerminal) {
                    records[id] = current.copy(
                        epoch = epochOf(instanceKey),
                        lifecycle = ExecutionLifecycle.UNKNOWN,
                        reasonCode = "invalidated:$source",
                    )
                }
            }
        }
        publish()
    }

    private fun ExecutionLifecycle.isTerminal(): Boolean = when (this) {
        ExecutionLifecycle.UNSENT, ExecutionLifecycle.SEND_AMBIGUOUS,
        ExecutionLifecycle.COMPLETED,
        ExecutionLifecycle.FAILED, ExecutionLifecycle.LOST, ExecutionLifecycle.UNKNOWN -> true
        else -> false
    }
}
