package com.crush.mobile.execution

import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * P2 (2026-12-13): the explicit lifecycle of one engine run's lease.
 *
 * IDLE is the absence of a lease for an instance key (nothing running, nothing
 * being stopped). The other four states are the lease itself:
 *
 *  RUNNING             the run may be live on the engine; the instance key is
 *                      held (in-flight marker, switch/stop guards).
 *  CANCELLING          a stop was requested and the SERVER-SIDE cancel is in
 *                      flight. The key is STILL held. Local coroutine
 *                      cancellation is not server-side cancellation.
 *  CANCELLED           the server accepted the cancel AND the engine proved the
 *                      run finished (its session is no longer busy), the
 *                      engine's own `run_complete` arrived, the engine process
 *                      was stopped, or nothing had been posted. The key is
 *                      released.
 *  CANCELLATION_UNKNOWN the cancel could not be confirmed inside the deadline
 *                      (timeout, transport failure, engine-generation change, or
 *                      the server accepted the cancel but the session was still
 *                      busy at the confirmation deadline).
 *                      The key is released under the documented policy below,
 *                      and the run's SESSION is quarantined so its identity is
 *                      never reused while the old run might still exist.
 *
 * WHY IT LIVES HERE (the container) AND NOT IN THE VIEW MODEL
 *
 * The defect this replaces: `stopStreaming()` called `abandonRun(handle)`
 * BEFORE asking the engine to cancel, so the container's in-flight marker said
 * "idle" while the cancel was unresolved - a switch, a session reuse or a new
 * run could all start against an engine that was still working, and a recreated
 * ViewModel lost the fact that a stop was pending altogether.
 *
 * This registry is process-scoped (constructed by AppContainer), owns the
 * cancel coroutine on a container scope (so ViewModel destruction cannot cancel
 * the POST), and is the ONE authority the guards read.
 *
 * DOCUMENTED RECOVERY POLICY FOR CANCELLATION_UNKNOWN
 *
 * Releasing the instance key on an unconfirmed cancel is only safe because the
 * RUN's session id is quarantined for the engine generation the cancel was
 * issued on. A new run may start on the instance, but:
 *  - it may not reuse the quarantined session (the old run might still be alive
 *    there), and
 *  - the quarantine LIFTS BY ITSELF when the engine generation changes, because
 *    a new engine process cannot host the old run.
 * Nothing in the UNKNOWN path ever claims the run stopped; the UI is told
 * "stop requested, the agent may still be finishing".
 *
 * QUARANTINE IS BOUNDED WITHOUT EVER DROPPING A LIVE ENTRY
 *
 * Per-session entries are only retired by authoritative proof that the session
 * cannot still host its old run: the engine generation changed, or the stop was
 * confirmed. A memory bound that silently evicted a LIVE entry would put the app
 * back in the exact state this registry exists to prevent - a session reused
 * while its previous cancellation was never answered.
 *
 * So the bound escalates instead of evicting. When one instance would exceed
 * [MAX_QUARANTINED_PER_INSTANCE] unresolved cancellations on the same
 * generation, that instance is marked overflowed: every session on it counts as
 * quarantined (the registry can no longer tell them apart) and [acquire] fails
 * closed until the engine generation changes. The alternative - forgetting the
 * oldest entry - traded a proven safety invariant for 32 pointers.
 */
enum class RunLeaseState {
    IDLE,
    RUNNING,
    CANCELLING,
    CANCELLED,
    /** A resolved cancellation question that was answered "we cannot tell". */
    CANCELLATION_UNKNOWN,
}

/** Immutable snapshot of one instance key's lease. Always present (IDLE when none). */
data class RunLeaseView(
    val instanceKey: String,
    val state: RunLeaseState = RunLeaseState.IDLE,
    val leaseId: String? = null,
    val turnId: String? = null,
    val identity: RunIdentity? = null,
    /** Why the lease reached its terminal state (never a free-text prompt). */
    val detail: String? = null,
) {
    /** A cancellation was requested and its server-side outcome is not known yet. */
    val isCancellationUnresolved: Boolean get() = state == RunLeaseState.CANCELLING

    /** Whether this rental blocks a switch / shutdown / new run on the key. */
    val holdsEngine: Boolean
        get() = state == RunLeaseState.RUNNING || state == RunLeaseState.CANCELLING
}

/**
 * The handle a caller keeps for one acquired lease. Opaque identity only: the
 * registry never trusts a caller-provided instance key/state pair, it compares
 * this reference (and the frozen engine generation) on every transition.
 */
class RunLeaseRef internal constructor(
    val leaseId: String,
    val instanceKey: String,
    val turnId: String,
    /** Engine generation at acquisition; the frozen identity must match it. */
    val engineGeneration: Long,
)

sealed class RunLeaseGrant {
    data class Granted(val ref: RunLeaseRef) : RunLeaseGrant()

    /** Fail closed: the caller must NOT post a run and should say why. */
    data class Refused(val reason: String) : RunLeaseGrant()
}

/** One terminal cancellation observation, delivered to whoever is on screen. */
data class CancellationOutcome(
    val instanceKey: String,
    val leaseId: String,
    val turnId: String?,
    val identity: RunIdentity?,
    val state: RunLeaseState,
    val detail: String?,
)

class RunLeaseRegistry(
    private val generationOf: (String) -> Long,
    private val scope: CoroutineScope,
    /** The ONLY server-side cancellation path. Must throw on anything unproven. */
    private val cancelOnServer: suspend (RunIdentity) -> Unit,
    /**
     * Option (c), 2026-12-15: the engine's answer to "is this run finished?".
     * ONE probe: true only when the engine says the run's session is no longer
     * busy (Crush's `IsSessionBusy == false`). A cancel 2xx only means the
     * cancel was ACCEPTED; this is the proof the run ended. Must throw rather
     * than guess.
     */
    private val confirmRunFinished: suspend (RunIdentity) -> Boolean,
    private val cancelDeadlineMs: Long = DEFAULT_CANCEL_DEADLINE_MS,
    /** Budget for [confirmRunFinished] polling after a cancel was accepted. */
    private val confirmDeadlineMs: Long = DEFAULT_CONFIRM_DEADLINE_MS,
    private val confirmPollIntervalMs: Long = CONFIRM_POLL_INTERVAL_MS,
    /** Called whenever an instance key starts/stops being held. */
    private val onHoldChanged: (String, Boolean) -> Unit = { _, _ -> },
    /**
     * Gate B durable cancel lifecycle. Called on the registry's scope BEFORE
     * the cancel POST; an exception is logged and does not prevent attempting
     * the server cancel (the in-memory lease still fails closed).
     */
    private val persistCancelStarted: suspend (RunIdentity) -> Unit = {},
    /**
     * Called only when THIS cancellation settled the lease (never when a
     * `run_complete` already decided it). Records the confirmed or UNKNOWN
     * outcome against the exact durable execution row.
     */
    private val persistCancelSettled:
        suspend (RunIdentity, RunLeaseState, String) -> Unit = { _, _, _ -> },
) {

    private class Lease(
        val ref: RunLeaseRef,
        var state: RunLeaseState,
        var identity: RunIdentity?,
        var detail: String? = null,
    )

    private val lock = Any()
    private val leases = LinkedHashMap<String, Lease>()

    /**
     * (instanceKey, sessionId) -> engine generation the ambiguous cancel was
     * issued on. Only ever retired by proof that the entry is dead (generation
     * changed, stop confirmed) - never by an age/size sweep.
     */
    private val quarantinedSessions = LinkedHashMap<Pair<String, String>, Long>()

    /**
     * instanceKey -> generation at which the instance's live quarantine could
     * not be represented any more. While this matches the current generation
     * EVERY session on the instance is untrusted and [acquire] fails closed.
     */
    private val quarantineOverflow = HashMap<String, Long>()

    private val _state = MutableStateFlow<Map<String, RunLeaseView>>(emptyMap())
    val state: StateFlow<Map<String, RunLeaseView>> = _state.asStateFlow()

    private val _outcomes = MutableSharedFlow<CancellationOutcome>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Terminal cancellation observations; no replay (a recreated VM reads [peek]). */
    val outcomes: SharedFlow<CancellationOutcome> = _outcomes.asSharedFlow()

    private fun publishLocked() {
        val views = HashMap<String, RunLeaseView>(maxOf(4, leases.size))
        leases.forEach { (key, lease) ->
            views[key] = RunLeaseView(
                instanceKey = key,
                state = lease.state,
                leaseId = lease.ref.leaseId,
                turnId = lease.ref.turnId,
                identity = lease.identity,
                detail = lease.detail,
            )
        }
        _state.value = views
    }

    private fun notifyHold(key: String, held: Boolean) {
        runCatching { onHoldChanged(key, held) }.onFailure {
            AppLog.w(TAG, "hold callback failed for '$key': ${it.message}", it)
        }
    }

    fun peek(instanceKey: String): RunLeaseView = synchronized(lock) {
        val lease = leases[instanceKey]
        if (lease == null) {
            RunLeaseView(instanceKey)
        } else {
            RunLeaseView(
                instanceKey = instanceKey,
                state = lease.state,
                leaseId = lease.ref.leaseId,
                turnId = lease.ref.turnId,
                identity = lease.identity,
                detail = lease.detail,
            )
        }
    }

    /** True while a stop request exists whose server-side outcome is unknown. */
    fun hasUnresolvedCancellation(instanceKey: String): Boolean = synchronized(lock) {
        leases[instanceKey]?.state == RunLeaseState.CANCELLING
    }

    /** Any key with an unresolved cancellation (container guard / shutdown). */
    fun unresolvedKeys(): Set<String> = synchronized(lock) {
        leases.filterValues { it.state == RunLeaseState.CANCELLING }.keys.toSet()
    }

    /** True while THIS lease is the one whose server-side cancel is pending. */
    fun isCancelling(ref: RunLeaseRef): Boolean = synchronized(lock) {
        leases[ref.instanceKey]?.let {
            it.ref === ref && it.state == RunLeaseState.CANCELLING
        } == true
    }

    fun isHeld(instanceKey: String): Boolean = synchronized(lock) {
        leases[instanceKey]?.let {
            it.state == RunLeaseState.RUNNING || it.state == RunLeaseState.CANCELLING
        } == true
    }

    /**
     * Acquire the engine lease for a new run. Fails closed while any earlier
     * lease on the same instance is RUNNING or CANCELLING, and while the
     * instance's quarantine overflowed (see the class KDoc); the caller must
     * not post, and must surface the reason.
     */
    fun acquire(instanceKey: String, turnId: String): RunLeaseGrant {
        val granted = synchronized(lock) {
            if (isQuarantineOverflowedLocked(instanceKey)) {
                return@synchronized RunLeaseGrant.Refused(QUARANTINE_OVERFLOW_REASON)
            }
            val existing = leases[instanceKey]
            when (existing?.state) {
                RunLeaseState.RUNNING -> RunLeaseGrant.Refused(
                    "A turn is already running on this engine."
                )
                RunLeaseState.CANCELLING -> RunLeaseGrant.Refused(
                    "The previous turn is still stopping. Wait for the engine to " +
                        "confirm, then send again."
                )
                else -> {
                    val ref = RunLeaseRef(
                        leaseId = UUID.randomUUID().toString(),
                        instanceKey = instanceKey,
                        turnId = turnId,
                        engineGeneration = generationOf(instanceKey),
                    )
                    leases[instanceKey] = Lease(ref, RunLeaseState.RUNNING, null)
                    publishLocked()
                    RunLeaseGrant.Granted(ref)
                }
            }
        }
        if (granted is RunLeaseGrant.Granted) notifyHold(instanceKey, true)
        return granted
    }

    /**
     * Freeze the run's immutable identity. ONE call per lease; a second call is
     * accepted only when it repeats the identical identity. The identity must
     * belong to this lease: same instance key, same engine generation.
     */
    fun bindIdentity(ref: RunLeaseRef, identity: RunIdentity): Boolean {
        synchronized(lock) {
            val lease = leases[ref.instanceKey] ?: return false
            if (lease.ref !== ref) return false
            if (lease.state != RunLeaseState.RUNNING) return false
            val frozen = lease.identity
            if (frozen != null) return frozen == identity
            if (identity.instanceKey != ref.instanceKey) return false
            if (identity.engineGeneration != ref.engineGeneration) return false
            lease.identity = identity
            publishLocked()
            return true
        }
    }

    /**
     * A stop request whose target was never posted (preflight). There is no
     * server-side run to cancel, so the local answer is the complete one - but
     * the lease still goes through the state machine so the outcome is explicit.
     */
    fun cancelNothingPosted(ref: RunLeaseRef): Boolean =
        settle(ref, RunLeaseState.CANCELLED, "nothing_posted")

    /**
     * Request the server-side cancel for a frozen run.
     *
     * @return true when THIS call started the cancellation; false when the
     * lease is gone, already cancelling (a duplicate Stop must not fire a second
     * POST) or already terminal.
     */
    fun requestCancellation(ref: RunLeaseRef): Boolean {
        val identity = synchronized(lock) {
            val lease = leases[ref.instanceKey]
            if (lease == null) {
                AppLog.w(TAG, "cancel refused: no lease for key=${ref.instanceKey}")
                return false
            }
            if (lease.ref !== ref) {
                AppLog.w(TAG, "cancel refused: ${ref.leaseId.take(8)} is not the holder")
                return false
            }
            if (lease.state != RunLeaseState.RUNNING) {
                AppLog.i(
                    TAG,
                    "cancel not started: lease ${ref.leaseId.take(8)} is already ${lease.state}"
                )
                return false
            }
            lease.state = RunLeaseState.CANCELLING
            lease.detail = "cancel_requested"
            publishLocked()
            lease.identity
        }
        if (identity == null) {
            // No identity means no POST ever carried this run.
            return settle(ref, RunLeaseState.CANCELLED, "nothing_posted")
        }
        val key = identity.instanceKey
        scope.launch { runCancellation(ref, identity) }
        AppLog.i(TAG, "cancel requested key=$key run=${identity.runId.take(8)}")
        return true
    }

    private suspend fun runCancellation(ref: RunLeaseRef, identity: RunIdentity) {
        // Gate B: persist the cancel intent BEFORE any HTTP request. A crash
        // after this line leaves a durable CANCELLING row for reconciliation;
        // failure to write is logged but never blocks the actual cancel.
        runCatchingNonCancellation { persistCancelStarted(identity) }.onFailure {
            AppLog.w(
                TAG,
                "durable cancel start not recorded for run=${identity.runId.take(8)}: " +
                    "${it.message}",
            )
        }
        // A generation change before the POST means the engine process this run
        // was minted in is gone (or going). We cannot observe its cancel; say so.
        val generationNow = generationOf(identity.instanceKey)
        if (generationNow != identity.engineGeneration) {
            val settled = settle(ref, RunLeaseState.CANCELLATION_UNKNOWN, "engine_generation_changed")
            if (settled) {
                runCatchingNonCancellation {
                    persistCancelSettled(
                        identity,
                        RunLeaseState.CANCELLATION_UNKNOWN,
                        "engine_generation_changed",
                    )
                }.onFailure {
                    AppLog.w(TAG, "durable cancel outcome not recorded: ${it.message}")
                }
            }
            return
        }
        val result = withTimeoutOrNull(cancelDeadlineMs) {
            runCatchingNonCancellation { cancelOnServer(identity) }
        }
        val (terminal, detail) = when {
            result == null -> RunLeaseState.CANCELLATION_UNKNOWN to "cancel_timeout"
            result.isFailure -> RunLeaseState.CANCELLATION_UNKNOWN to
                "cancel_failed:${result.exceptionOrNull()?.javaClass?.simpleName ?: "error"}"
            // Option (c), 2026-12-15: a 2xx only means the cancel was ACCEPTED.
            // Crush's Cancel cancels the run's context and keeps IsSessionBusy
            // true until the run goroutine fully finishes, so the engine is
            // asked for proof (session not busy) inside a bounded budget. Only
            // then is the outcome CANCELLED; a still-busy or unanswerable engine
            // is UNKNOWN and the session stays quarantined.
            else -> if (confirmFinished(identity)) {
                RunLeaseState.CANCELLED to "cancel_confirmed_idle"
            } else {
                RunLeaseState.CANCELLATION_UNKNOWN to "cancel_accepted_but_busy"
            }
        }
        val settledNow = settle(ref, terminal, detail)
        if (settledNow) {
            // Record the outcome only when THIS transition won. If a
            // run_complete already settled the lease, the adapter writes its
            // own terminal row; writing here would race and potentially
            // overwrite a confirmed completion with UNKNOWN.
            runCatchingNonCancellation {
                persistCancelSettled(identity, terminal, detail)
            }.onFailure {
                AppLog.w(
                    TAG,
                    "durable cancel outcome not recorded for run=${identity.runId.take(8)}: " +
                        "${it.message}",
                )
            }
        }
        if (settledNow && terminal == RunLeaseState.CANCELLATION_UNKNOWN) {
            // Only when THIS transition won: a run_complete that arrived during
            // the confirm budget already settled the lease CANCELLED, and
            // claiming a quarantine that was never applied would be a lie
            // (measured 2026-12-15 with the debug confirm-busy fault).
            AppLog.w(
                TAG,
                "cancel NOT confirmed for run=${identity.runId.take(8)} ($detail); " +
                    "session quarantined, outcome UNKNOWN"
            )
        }
    }

    /**
     * Option (c) confirmation for an expiry-initiated cancel. The expiry path
     * in the stream loop owns its own cancel POST (it is driven by the clock,
     * not by RunHandle.stop); this exposes the SAME bounded idle probe so an
     * accepted 2xx is never misreported as stopped.
     */
    suspend fun confirmRunFinishedForExpiry(identity: RunIdentity): Boolean =
        confirmFinished(identity)

    /**
     * Poll [confirmRunFinished] until it answers true or [confirmDeadlineMs]
     * elapses. One immediate probe first (the normal case), then one per
     * [confirmPollIntervalMs]. A throw or a timeout is "not proven", never idle.
     */
    private suspend fun confirmFinished(identity: RunIdentity): Boolean {
        var idle = false
        withTimeoutOrNull(confirmDeadlineMs) {
            while (!idle) {
                idle = runCatchingNonCancellation { confirmRunFinished(identity) }
                    .getOrDefault(false)
                if (!idle) delay(confirmPollIntervalMs)
            }
        }
        return idle
    }

    /** A server-side cancel that already returned success (expiry path). */
    fun markServerCancelConfirmed(ref: RunLeaseRef, detail: String = "cancel_confirmed"): Boolean =
        settle(ref, RunLeaseState.CANCELLED, detail)

    /** An attempted server-side cancel whose outcome could not be proven. */
    fun markCancellationUnconfirmed(ref: RunLeaseRef, detail: String): Boolean =
        settle(ref, RunLeaseState.CANCELLATION_UNKNOWN, detail)

    /**
     * Engine evidence that a run really ended (`run_complete`), used to settle a
     * CANCELLING lease without waiting for the cancel POST. Matched on the RUN
     * id, so a late completion for an older run can never settle a newer lease.
     *
     * When the lease already settled CANCELLATION_UNKNOWN the reported outcome
     * is NOT rewritten (the cancel question really was unanswered), but the
     * completion is authoritative proof that the run cannot still be alive, so
     * the session's quarantine is retired. Without this the app would keep
     * refusing a session the engine itself just proved free.
     *
     * @return true when this frame was accepted as evidence for the lease.
     */
    fun onRunComplete(instanceKey: String, runId: String): Boolean {
        val (ref, state) = synchronized(lock) {
            val lease = leases[instanceKey] ?: return false
            if (lease.identity?.runId != runId) return false
            when (lease.state) {
                RunLeaseState.CANCELLING,
                RunLeaseState.CANCELLATION_UNKNOWN,
                -> lease.ref to lease.state
                else -> return false
            }
        }
        if (state == RunLeaseState.CANCELLATION_UNKNOWN) {
            val released = synchronized(lock) {
                val lease = leases[instanceKey] ?: return false
                if (lease.ref !== ref) return false
                if (lease.state != RunLeaseState.CANCELLATION_UNKNOWN) return false
                val identity = lease.identity ?: return false
                if (identity.runId != runId) return false
                val removed = quarantinedSessions.remove(identity.instanceKey to identity.sessionId)
                if (removed != null) {
                    AppLog.i(
                        TAG,
                        "late run_complete for run=${runId.take(8)} released the " +
                            "quarantine on session ${identity.sessionId.take(8)}"
                    )
                }
                removed != null
            }
            return released
        }
        return settle(ref, RunLeaseState.CANCELLED, "run_complete")
    }

    /**
     * The engine instance was stopped (process gone). That is proof no run on it
     * can continue: a CANCELLING lease becomes CANCELLED - never a silent
     * success for a run that might still be alive - and a RUNNING lease (a
     * natural turn whose engine was torn down) is released without claiming a
     * cancellation outcome.
     */
    fun onEngineStopped(instanceKey: String) {
        val snapshot = synchronized(lock) {
            leases[instanceKey]?.let { it.ref to it.state }
        } ?: return
        when (snapshot.second) {
            RunLeaseState.CANCELLING ->
                settle(snapshot.first, RunLeaseState.CANCELLED, "engine_stopped")
            RunLeaseState.RUNNING ->
                release(snapshot.first, "engine_stopped")
            else -> Unit
        }
    }

    /**
     * The turn ended on its own (RUN_COMPLETE, failure, preflight abort). Only a
     * RUNNING lease is released here: a CANCELLING lease belongs to the cancel
     * coroutine and must not be dropped by a local unwind.
     */
    fun release(ref: RunLeaseRef, detail: String = "turn_ended"): Boolean {
        val removed = synchronized(lock) {
            val lease = leases[ref.instanceKey] ?: return false
            if (lease.ref !== ref) return false
            if (lease.state != RunLeaseState.RUNNING) return false
            leases.remove(ref.instanceKey)
            publishLocked()
            true
        }
        if (removed) notifyHold(ref.instanceKey, false)
        return removed
    }

    /**
     * P2 (2026-12-15): the LOCAL unwind of a turn (the stream job's `finally`).
     *
     * A run whose Stop was pressed belongs to the container from that moment.
     * `RunHandle.stop()` cancels the stream job, and on `Main.immediate` the
     * cancelled coroutine resumes INLINE inside that `cancel()` call - before
     * `stopStreaming` reaches [requestCancellation]. Releasing the lease from
     * that unwind would free a still-RUNNING lease, the cancel request would
     * then be refused as "no lease", and the engine would keep working while the
     * UI showed the unconfirmed stop notice. MEASURED on API 29 on 2026-12-15:
     * the tool ran to natural completion and no cancel was ever posted.
     *
     * @return true when the lease was released (a natural end), false when the
     * container still owns it (a stop is in progress or already settled).
     */
    fun releaseOnUnwind(
        ref: RunLeaseRef,
        stopped: Boolean,
        detail: String = "turn_ended",
    ): Boolean {
        if (stopped) {
            AppLog.i(
                TAG,
                "unwind kept lease ${ref.leaseId.take(8)}: the container owns a stopped run"
            )
            return false
        }
        return release(ref, detail)
    }

    /**
     * The observer of a RUNNING run is gone (ViewModel cleared): the engine may
     * still be working, so this is an UNKNOWN outcome, never "stopped" and never
     * a silent release. A CANCELLING lease is deliberately left alone - the
     * container's cancel coroutine owns it and survives the ViewModel.
     */
    fun abandonOnDetach(ref: RunLeaseRef, detail: String = "observer_detached"): Boolean {
        val should = synchronized(lock) {
            leases[ref.instanceKey]?.let { it.ref === ref && it.state == RunLeaseState.RUNNING } == true
        }
        if (!should) return false
        return settle(ref, RunLeaseState.CANCELLATION_UNKNOWN, detail)
    }

    /** Terminal transition; never overwrites an already-terminal lease. */
    private fun settle(ref: RunLeaseRef, terminal: RunLeaseState, detail: String): Boolean {
        require(terminal == RunLeaseState.CANCELLED || terminal == RunLeaseState.CANCELLATION_UNKNOWN)
        val settled: Lease = synchronized(lock) {
            val lease = leases[ref.instanceKey] ?: return false
            if (lease.ref !== ref) return false
            if (lease.state != RunLeaseState.RUNNING && lease.state != RunLeaseState.CANCELLING) {
                // A newer event already decided this run's outcome. A late
                // cancel response must never rewrite it.
                return false
            }
            lease.state = terminal
            lease.detail = detail
            if (terminal == RunLeaseState.CANCELLATION_UNKNOWN) {
                val id = lease.identity
                if (id != null && id.sessionId.isNotBlank()) {
                    quarantineLocked(id.instanceKey, id.sessionId, id.engineGeneration)
                }
            } else {
                // A confirmed stop proves the session is free again.
                lease.identity?.let {
                    quarantinedSessions.remove(it.instanceKey to it.sessionId)
                }
            }
            publishLocked()
            lease
        }
        notifyHold(ref.instanceKey, false)
        _outcomes.tryEmit(
            CancellationOutcome(
                instanceKey = ref.instanceKey,
                leaseId = ref.leaseId,
                turnId = ref.turnId,
                identity = settled.identity,
                state = terminal,
                detail = detail,
            )
        )
        AppLog.i(
            TAG,
            "lease ${ref.leaseId.take(8)} key=${ref.instanceKey} -> $terminal ($detail)"
        )
        return true
    }

    /**
     * True when this session belonged to an unresolved cancellation on the
     * CURRENT engine generation. A generation change means the old engine
     * process (and therefore the old run) is gone, so the entry retires itself.
     *
     * While the instance's quarantine has overflowed every session on it is
     * untrusted: the registry stopped recording individual entries, so it can
     * no longer tell which session is the safe one.
     */
    fun isSessionQuarantined(instanceKey: String, sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        return synchronized(lock) {
            if (isQuarantineOverflowedLocked(instanceKey)) return true
            val key = instanceKey to sessionId
            val generation = quarantinedSessions[key] ?: return false
            if (generation != generationOf(instanceKey)) {
                quarantinedSessions.remove(key)
                false
            } else {
                true
            }
        }
    }

    /**
     * True when this instance has more unresolved cancellations than the
     * registry is willing to track individually. New runs are refused (see the
     * class KDoc); the flag clears by itself on the next engine generation,
     * because a new engine process cannot host any of the old runs.
     */
    fun isQuarantineOverflowed(instanceKey: String): Boolean = synchronized(lock) {
        isQuarantineOverflowedLocked(instanceKey)
    }

    /**
     * Record one unresolved cancellation. Never evicts a live entry: entries
     * whose generation is no longer current are retired first (their engine
     * process, and therefore their run, is provably gone), and if the live
     * count still exceeds the bound the whole instance escalates to overflow
     * rather than losing the oldest protection.
     */
    private fun quarantineLocked(instanceKey: String, sessionId: String, generation: Long) {
        retireSupersededLocked()
        if (isQuarantineOverflowedLocked(instanceKey)) return
        quarantinedSessions[instanceKey to sessionId] = generation
        if (liveQuarantineCountLocked(instanceKey) > MAX_QUARANTINED_PER_INSTANCE) {
            quarantineOverflow[instanceKey] = generation
            AppLog.w(
                TAG,
                "quarantine overflow for '$instanceKey' at generation $generation: " +
                    "more than $MAX_QUARANTINED_PER_INSTANCE unresolved cancellations; " +
                    "all sessions on this engine are untrusted and new runs are " +
                    "refused until it is replaced"
            )
        }
    }

    /**
     * Drops entries an engine replacement already proved dead. This is the ONLY
     * bulk retirement; a live entry is never removed to make room.
     */
    private fun retireSupersededLocked() {
        val sessions = quarantinedSessions.entries.iterator()
        while (sessions.hasNext()) {
            val (key, generation) = sessions.next()
            if (generation != generationOf(key.first)) sessions.remove()
        }
        val overflowed = quarantineOverflow.entries.iterator()
        while (overflowed.hasNext()) {
            val (instanceKey, generation) = overflowed.next()
            if (generation != generationOf(instanceKey)) overflowed.remove()
        }
    }

    private fun liveQuarantineCountLocked(instanceKey: String): Int {
        val generation = generationOf(instanceKey)
        return quarantinedSessions.count { (key, stored) ->
            key.first == instanceKey && stored == generation
        }
    }

    private fun isQuarantineOverflowedLocked(instanceKey: String): Boolean {
        val generation = quarantineOverflow[instanceKey] ?: return false
        if (generation == generationOf(instanceKey)) return true
        quarantineOverflow.remove(instanceKey)
        return false
    }

    companion object {
        private const val TAG = "RunLease"

        /**
         * Bound on the local UDS cancel POST. The engine admits or refuses a
         * cancel immediately; a request still unanswered after this long is an
         * unproven outcome, not a slow success.
         */
        const val DEFAULT_CANCEL_DEADLINE_MS = 15_000L

        /**
         * Budget for proving an accepted cancel actually finished (the engine's
         * session no longer busy). The run goroutine unwinds in ms after a
         * cancel; a session still busy after this long is reported UNKNOWN, not
         * "stopped".
         */
        const val DEFAULT_CONFIRM_DEADLINE_MS = 5_000L

        /** Interval between "is the session idle yet?" probes. */
        const val CONFIRM_POLL_INTERVAL_MS = 200L

        /**
         * User-facing refusal once an instance's quarantine overflowed. It must
         * stay truthful: nothing is claimed to have stopped, and the only
         * remedy is a new engine process.
         */
        const val QUARANTINE_OVERFLOW_REASON =
            "Too many stops on this agent were never confirmed. Restart the app " +
                "before using it again."

        /** Live unresolved cancellations tracked per engine instance. */
        private const val MAX_QUARANTINED_PER_INSTANCE = 32
    }
}
