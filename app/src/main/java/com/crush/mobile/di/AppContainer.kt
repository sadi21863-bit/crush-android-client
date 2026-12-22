package com.crush.mobile.di

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.crush.mobile.ui.screens.chat.ChatViewModel
import java.util.concurrent.ConcurrentHashMap
import com.crush.mobile.data.crush.WorkspaceManager
import com.crush.mobile.data.local.KeySession
import com.crush.mobile.data.local.LockState
import com.crush.mobile.data.local.RecoveredAckStore
import com.crush.mobile.data.local.SettingsDataStore
import com.crush.mobile.debug.FaultHooks
import com.crush.mobile.domain.file.ReviewHistory
import com.crush.mobile.data.project.PendingProjectTrust
import com.crush.mobile.data.project.ProjectTrustService
import com.crush.mobile.data.project.RoomProjectStore
import com.crush.mobile.data.project.TrustVerdict
import com.crush.mobile.data.repository.SettingsRepository
import com.crush.mobile.domain.model.DeviceProfile
import com.crush.mobile.domain.model.TuningPolicy
import com.crush.mobile.engine.CrushEngine
import com.crush.mobile.engine.EngineInstanceRegistry
import com.crush.mobile.engine.EngineInvalidationProbe
import com.crush.mobile.execution.ConfirmedEventBuffer
import com.crush.mobile.execution.ConfirmedApply
import com.crush.mobile.execution.CrushConnectionPort
import com.crush.mobile.execution.EngineGenerationSource
import com.crush.mobile.execution.ExecutionController
import com.crush.mobile.execution.ExecutionEventAdapter
import com.crush.mobile.execution.ExecutionLifecycle
import com.crush.mobile.execution.ExecutionReconciler
import com.crush.mobile.execution.ExecutionStore
import com.crush.mobile.execution.ExecutionTarget
import com.crush.mobile.execution.RunIdentity
import com.crush.mobile.execution.RunLeaseRegistry
import com.crush.mobile.execution.RunLeaseState
import com.crush.mobile.service.AndroidKeepAliveGateway
import com.crush.mobile.service.BackgroundRunKeeper
import com.crush.mobile.data.crush.CrushConnection
import com.crush.mobile.data.crush.runCatchingNonCancellation
import com.crush.mobile.data.crush.CrushEventRouter
import com.crush.mobile.data.crush.CrushApi
import com.crush.mobile.data.crush.StreamMessage
import com.crush.mobile.data.crush.optString
import com.google.gson.Gson
import com.crush.mobile.engine.EnginePaths
import com.crush.mobile.engine.EngineSockets
import com.crush.mobile.engine.EngineState
import com.crush.mobile.engine.EngineSupervisor
import com.crush.mobile.engine.UDS_PORT_SENTINEL
import com.crush.mobile.data.crush.ConnectionRegistry
import com.crush.mobile.execution.EngineMessageView
import com.crush.mobile.execution.EngineSessionEvidence
import com.crush.mobile.execution.EngineSessionSnapshot
import com.crush.mobile.execution.ExecutionEvidencePort
import com.crush.mobile.execution.RuntimeEngineSessionQuery
import com.crush.mobile.ui.LaunchRouteState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Manual DI container.
 *
 * [EngineSupervisor] is a process-wide SINGLETON, not per-ViewModel. An earlier
 * version returned a new supervisor per call, and because each supervisor runs
 * its own polling loop, an Activity recreation produced two live loops. Chaos
 * testing showed the symptom plainly: every EngineSupervisor log line appeared
 * twice, and two loops racing to restart the same engine caused three
 * simultaneous "process is dead" restarts within one millisecond.
 *
 * The engine is genuinely process-scoped, so the supervisor that owns it must be
 * too. The scope is a container-owned one so it outlives any single Activity.
 */
/**
 * V2-15 L1: one-shot orchestration for explicit application termination.
 *
 * The container is the only shutdown owner. This plan snapshots the legacy
 * supervisor and every registered project supervisor at the FIRST call, stops
 * each in isolation (one failure cannot prevent the others), and is idempotent:
 * a second run is a no-op. It intentionally does not remove registry entries or
 * evict runtimes; shutdown is terminal for the process.
 */
internal class ShutdownPlan(
    private val legacy: (() -> Unit)?,
    private val projects: List<() -> Unit>,
    private val onFailure: (String, Throwable) -> Unit,
) {
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** @return how many stop actions completed successfully. */
    fun run(): Int {
        if (!started.compareAndSet(false, true)) return 0
        var stopped = 0
        projects.forEachIndexed { index, stop ->
            runCatchingNonCancellation { stop() }
                .onSuccess { stopped++ }
                .onFailure { onFailure("project[$index]", it) }
        }
        legacy?.let { stop ->
            runCatchingNonCancellation { stop() }
                .onSuccess { stopped++ }
                .onFailure { onFailure("legacy", it) }
        }
        return stopped
    }
}

class AppContainer(
    context: Context,
    /**
     * P2 test seam: replaces the real UDS cancel POST. NULL in production
     * (every caller uses the one-argument constructor), where
     * [cancelRunOnServer] is the only implementation. Never read by the app.
     */
    private val runCanceller: (suspend (RunIdentity) -> Unit)? = null,
    /**
     * P2 test seam: replaces the real "is this run finished?" probe the lease
     * registry polls after a cancel was accepted (option (c), 2026-12-15). NULL
     * in production, where [isRunFinishedOnEngine] answers.
     */
    private val runFinishedProbe: (suspend (RunIdentity) -> Boolean)? = null,
) {

    private val appContext = context.applicationContext
    private val containerScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate
    )

    /**
     * Process-scoped, like the supervisor. A per-ViewModel or per-Activity key
     * holder would mean a new Cipher read after every rotation, which is exactly
     * the failure mode KeySession exists to remove.
     */
    val keySession: KeySession = KeySession()

    /**
     * Process-scoped temporal state of the app-lock gate. Activity-scoped lock
     * state did not survive activity recreation (Android recreates the activity
     * around credential-screen closure), which is how a fresh authentication
     * could be forgotten within seconds - see [LockState].
     */
    val lockState: LockState = LockState()

    /**
     * The launch destination decision (Finding 12, 2026-11-18).
     *
     * Process-scoped for the same reason as [lockState]: Android recreates the
     * Activity around credential-screen closure, and re-deciding the route would
     * rebuild the NavHost around a different start destination - discarding the
     * restored back stack. The DECISION is made once; everything after it is
     * explicit navigation.
     */
    val launchRoute: LaunchRouteState = LaunchRouteState()

    private val settingsDataStore = SettingsDataStore(appContext, keySession)

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(settingsDataStore)
    }

    /**
     * Recovered-run dismissals. Process-scoped like the store itself, so the
     * list and Diagnostics read ONE flow instead of one instance each.
     */
    val recoveredAckStore: RecoveredAckStore by lazy { RecoveredAckStore(appContext) }

    val deviceProfile: DeviceProfile by lazy { DeviceProfile.detect(appContext) }

    /**
     * The durable project registry (ADR-0001 P2, accepted 2026-11-03). The
     * Projects surface (P3, this slice) is its first in-app READER: the
     * screen lists/creates rows and triggers the idempotent legacy-workspace
     * migration on entry. Chat binding to per-project engine instances is
     * the ADR's slice-2 work and deliberately NOT here yet.
     */
    val projectStore: RoomProjectStore by lazy { RoomProjectStore(appContext) }

    /**
     * V2-16 A2 slice 1: the durable run record surface. Rides the SAME
     * projects.db builder and migration chain as the projects rows - no second
     * store. The controller stays in-memory; this is the send-path port.
     */
    val executionStore: ExecutionStore by lazy { ExecutionStore(projectStore.executionDao()) }

    /** Bounded deferral for confirmed frames that beat the durable ack. */
    val confirmedEventBuffer: ConfirmedEventBuffer = ConfirmedEventBuffer()

    /** Keys with a scheduled retry, so concurrent callbacks cannot pile up loops. */
    private val scheduledReplays = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val deferredReplayAttempts = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Int>()

    /**
     * Replay deferred confirmed frames once ACKED is durable. A 0-row result
     * still means "not proven" and is left for reconciliation; ACKED is never
     * manufactured here.
     */
    suspend fun replayConfirmedAfterAck(instanceKey: String, runId: String) {
        if (confirmedEventBuffer.isIncomplete(instanceKey, runId)) return
        // Re-peek after each pass: a frame arriving mid-replay must be applied
        // in wire order, not stranded behind the original snapshot.
        while (true) {
            val pending = confirmedEventBuffer.peek(instanceKey, runId)
            if (pending.isEmpty()) return
            var stop = false
            for (event in pending) {
                var attempts = 0
                var outcome: ConfirmedApply
                while (true) {
                    // CancellationException propagates from the store; it is
                    // never converted into Unavailable or a terminal write.
                    outcome = executionStore.applyConfirmedEvent(event)
                    if (outcome !is ConfirmedApply.Unavailable) break
                    if (++attempts >= REPLAY_MAX_ATTEMPTS) break
                }
                when (outcome) {
                    ConfirmedApply.Applied -> {
                        confirmedEventBuffer.remove(instanceKey, runId, event)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                            executionController.onConfirmedEvent(instanceKey, event)
                        }
                        if (event.type == com.crush.mobile.execution.ExecutionEvent.Type.RUN_COMPLETE) {
                            executionEventAdapter.retireRun(instanceKey, runId)
                        }
                    }
                    ConfirmedApply.AlreadyApplied -> {
                        confirmedEventBuffer.remove(instanceKey, runId, event)
                        reconcileTerminalView(event.executionId)
                    }
                    ConfirmedApply.NotApplicable ->
                        confirmedEventBuffer.remove(instanceKey, runId, event)
                    ConfirmedApply.Deferred -> { stop = true; break }
                    ConfirmedApply.Stale, ConfirmedApply.Conflict,
                    ConfirmedApply.IntegrityFailure -> {
                        val durablyInvalidated =
                            invalidatePendingEvidence(instanceKey, runId, event, outcome)
                        if (!durablyInvalidated) {
                            // Invalidation did not commit; the event may be the
                            // only surviving copy. Retry rather than strand it.
                            scheduleDeferredReplay(instanceKey, runId)
                        }
                        stop = true
                        break
                    }
                    is ConfirmedApply.Unavailable -> {
                        com.crush.mobile.util.AppLog.w(
                            "A2",
                            "replay unavailable for run=$runId; evidence kept pending: " +
                                "${outcome.cause.message}",
                        )
                        scheduleReplay(instanceKey, runId)
                        stop = true
                        break
                    }
                }
            }
            if (stop) return
        }
    }

    /**
     * A real retry trigger for evidence still pending after ACK: bounded,
     * delayed attempts, then explicit invalidation. The event is never
     * discarded while an attempt remains, and no durable UNKNOWN is claimed
     * when the database itself is unavailable.
     */
    private fun scheduleReplay(instanceKey: String, runId: String) {
        val key = instanceKey to runId
        if (!scheduledReplays.add(key)) return
        containerScope.launch {
            try {
                for (attempt in 0..REPLAY_MAX_SCHEDULED_RETRIES) {
                    if (attempt > 0) kotlinx.coroutines.delay(REPLAY_RETRY_DELAY_MS)
                    replayConfirmedAfterAck(instanceKey, runId)
                    if (confirmedEventBuffer.pendingCount(instanceKey, runId) == 0) {
                        return@launch
                    }
                }
                val pending = confirmedEventBuffer.peek(instanceKey, runId).firstOrNull()
                if (pending != null) {
                    val durablyInvalidated = invalidatePendingEvidence(
                        instanceKey,
                        runId,
                        pending,
                        ConfirmedApply.Unavailable(
                            IllegalStateException("replay retries exhausted"),
                        ),
                    )
                    if (!durablyInvalidated) {
                        // The database itself was unavailable: the buffer is the
                        // ONLY copy of the confirmed event. Keep it and arrange
                        // a later retry; never claim invalidation we could not
                        // commit.
                        scheduleDeferredReplay(instanceKey, runId)
                    }
                }
            } finally {
                scheduledReplays.remove(key)
            }
        }
    }

    /**
     * Longer-spaced retries for evidence whose invalidation write could not be
     * committed. Bounded: after the last cycle the evidence stays pending and
     * is picked up by startup reconciliation, with an honest log line.
     */
    private fun scheduleDeferredReplay(instanceKey: String, runId: String) {
        val key = instanceKey to runId
        val attempt = deferredReplayAttempts.getOrDefault(key, 0)
        if (attempt >= REPLAY_MAX_DEFERRED_CYCLES) {
            com.crush.mobile.util.AppLog.w(
                "A2",
                "evidence for run=$runId remains pending after deferred retries; " +
                    "awaiting startup reconciliation",
            )
            return
        }
        deferredReplayAttempts[key] = attempt + 1
        containerScope.launch {
            kotlinx.coroutines.delay(REPLAY_DEFERRED_DELAY_MS)
            scheduledReplays.remove(key)
            replayConfirmedAfterAck(instanceKey, runId)
            if (confirmedEventBuffer.pendingCount(instanceKey, runId) > 0) {
                scheduleReplay(instanceKey, runId)
            }
        }
    }

    /** A duplicate durable terminal fact must be reflected in the in-memory view. */
    private suspend fun reconcileTerminalView(executionId: String?) {
        if (executionId == null) return
        val row = runCatchingNonCancellation { executionStore.byId(executionId) }.getOrNull()
            ?: return
        val lifecycle = runCatching {
            ExecutionLifecycle.valueOf(row.phase)
        }.getOrNull() ?: return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            executionController.markTerminal(executionId, lifecycle, row.terminalReason)
        }
    }

    /**
     * Returns true ONLY when invalidation was durably committed. A failed or
     * zero-row write must leave the buffered evidence intact — it may be the
     * only surviving copy of a confirmed engine event.
     */
    private suspend fun invalidatePendingEvidence(
        instanceKey: String,
        runId: String,
        event: com.crush.mobile.execution.ExecutionEvent,
        outcome: ConfirmedApply,
    ): Boolean {
        val reason = com.crush.mobile.execution.EvidenceInvalidation.reason(outcome)
        val executionId = event.executionId
        val committed = if (executionId != null && executionId.isNotBlank()) {
            val written = runCatchingNonCancellation { executionStore.markUnknown(executionId, reason) }
            written.getOrNull() == 1
        } else {
            false
        }
        if (!com.crush.mobile.execution.EvidenceInvalidation.shouldClearEvidence(committed)) {
            com.crush.mobile.util.AppLog.w(
                "A2",
                "durable invalidation NOT committed for run=$runId; evidence preserved",
            )
            return false
        }
        confirmedEventBuffer.clear(instanceKey, runId)
        deferredReplayAttempts.remove(instanceKey to runId)
        com.crush.mobile.util.AppLog.w("A2", "replay $outcome for run=$runId; evidence invalidated")
        return true
    }

    /** Startup reconciler for C1–C3; intentionally fail-closed (§7/§17.1). */
    val executionReconciler: ExecutionReconciler by lazy {
        ExecutionReconciler(projectStore.executionDao(), productionEngineEvidence)
    }

    /**
     * P2 production wiring (2026-12-12): engine-derived evidence for recovered
     * runs, through the LIVE instance that owns the run.
     *
     * Fail-closed by construction - every unprovable condition (malformed
     * token, older generation, engine not running, workspace not opened in
     * this process) THROWS and becomes UNAVAILABLE upstream, never a session
     * observation the reconciler could turn into LOST. At cold start there is
     * no engine yet, so the truthful outcome is "engine can say nothing",
     * exactly as before - this seam is what lets a later reconcile (once the
     * instance runs) prove COMPLETED/FAILED from the real session history.
     */
    private val productionEngineEvidence: ExecutionEvidencePort by lazy {
        EngineSessionEvidence(
            RuntimeEngineSessionQuery(
                instanceKeyForToken = { token ->
                    val key = instanceKeyForToken(token)
                    if (key.isEmpty() && token.isNotEmpty() && token != TOKEN_LEGACY) {
                        // A project token that failed to parse must not read
                        // as legacy: that would query the wrong engine.
                        throw IllegalStateException("binding token has no engine instance")
                    }
                    key
                },
                engineAliveFor = { key -> existingRuntimeOrNull(key)?.engine?.isAlive() == true },
                currentGeneration = { key -> WorkspaceManager.currentEngineGeneration(key) },
                workspaceIdForPath = RuntimeEngineSessionQuery::workspaceIdForPath,
                loadSessions = { key, workspaceId ->
                    crushApiForInstance(key).listSessions(workspaceId).map { s ->
                        EngineSessionSnapshot(
                            id = s.id,
                            isBusy = s.isBusy,
                            messageCount = s.messageCount,
                        )
                    }
                },
                loadMessages = { key, workspaceId, sessionId ->
                    crushApiForInstance(key).messages(workspaceId, sessionId).map { m ->
                        EngineMessageView(role = m.role, finishReason = finishReasonOf(m))
                    }
                },
            )
        )
    }

    /**
     * Lookup-ONLY runtime peek for the evidence probe: unlike [runtimeFor],
     * this must never CONSTRUCT an engine (or the legacy supervisor) just to
     * ask a recovered row a question. An unbuilt instance simply has nothing
     * to say yet, so null is the honest answer.
     */
    private fun existingRuntimeOrNull(instanceKey: String): EngineRuntime? {
        if (instanceKey.isBlank()) {
            val supervisor = supervisorInstance ?: return null
            return EngineRuntime("", crushEngine, supervisor)
        }
        return engineRegistry.inspect().firstOrNull { it.key == instanceKey }?.runtime
    }

    private fun crushApiForInstance(instanceKey: String): CrushApi =
        CrushApi(
            UDS_PORT_SENTINEL,
            socketPath = EngineSockets.socketPath(appContext, instanceKey),
        )

    /**
     * The `finish` part's reason, read with the same null-safe rules as
     * [StreamMessage.finishError] (the `data` member may be JSON null).
     */
    private fun finishReasonOf(m: StreamMessage): String? =
        m.parts.firstOrNull { it.optString("type") == "finish" }
            ?.get("data")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.optString("reason")
            ?.takeIf { it.isNotBlank() }

    /**
     * S-02 (2026-11-05): THE pre-bind consent gate for project engine
     * bindings. Every path that may reach `applyBinding(Project(..))` runs
     * its gate first - today that is exactly the Projects row tap (via
     * ProjectsViewModel.requestOpenProject) and [restoreLastBinding]; there
     * are no deep links or external connectors (2026-11-05), and ANY future
     * "open a project" entry point (intent handler, connector, restored
     * documents) must route through [ProjectTrustService.gate] before it
     * binds - the central trust policy, not a per-screen habit.
     */
    val projectTrust: ProjectTrustService by lazy {
        ProjectTrustService(projectStore)
    }

    /**
     * The pending consent decision a BLOCKED restore published. Hosted by
     * the app root (MainActivity) the same way [LockState] is hosted: a
     * process-scoped StateFlow at container level, because the prompt must
     * outlive any screen it happens to appear over. Consumed by
     * [approvePendingProjectTrust] (record + bind, exactly what the restore
     * would have done had consent already stood) or
     * [clearPendingProjectTrust] (the restore stays on the legacy default;
     * the user can open the folder manually through the gate).
     */
    private val _pendingProjectTrust = MutableStateFlow<PendingProjectTrust?>(null)
    val pendingProjectTrust: StateFlow<PendingProjectTrust?> =
        _pendingProjectTrust.asStateFlow()

    /**
     * P4 "Review" runtime store (2026-11-07): per-turn measured changes with
     * per-file revert on the latest completed turn. Process-scoped like the
     * lock state, because the Review screen must outlive the chat's
     * back-stack entry it was reached from (every row open replaces that
     * stack); process memory is also its honest CAP, which the screen says
     * out loud. ChatViewModel is the only writer (beginTurn at send,
     * recordTurn in the turn's finally); the Review screen only reads and
     * reverts through [ReviewHistory]'s own gates.
     */
    val reviewHistory: ReviewHistory by lazy { ReviewHistory() }

    val crushEngine: CrushEngine by lazy {
        CrushEngine(
            appContext,
            TuningPolicy.resolve(deviceProfile, TuningPolicy.Overrides()).engineIdleTimeoutSec
        )
    }

    private var supervisorInstance: EngineSupervisor? = null

    val engineSupervisor: EngineSupervisor
        get() = supervisorInstance ?: synchronized(this) {
            supervisorInstance ?: EngineSupervisor(
                    crushEngine, containerScope,
                    tuning = com.crush.mobile.domain.model.TuningPolicy.resolve(
                        deviceProfile, com.crush.mobile.domain.model.TuningPolicy.Overrides()
                    ),
                    appContext = appContext
                ).also { s ->
                supervisorInstance = s
                // P1-11 isolation: the supervisor owns its per-instance run
                // clock and advances it before publishing Running, so workspace
                // ids minted by this engine's previous process are already
                // rejected by the manager's `(instance, run)` lease rule. No
                // process-global counter is bumped here (doing so invalidated
                // unrelated project engines).
                applyTuning(
                    TuningPolicy.resolve(deviceProfile, TuningPolicy.Overrides())
                )
                // Single source of truth. One collector updates BOTH the
                // supervisor and the engine's idle linger; they previously
                // drifted, so a manual idle-timeout override reached the
                // supervisor but never reached CRUSH_SERVER_IDLE_TIMEOUT.
                containerScope.launch {
                    settingsRepository.settings.collect { st ->
                        applyTuning(TuningPolicy.resolve(deviceProfile, st.tuning))
                    }
                }
            }
        }

    // ----------------------------------------------------------------
    // Per-instance engine runtimes (ADR-0001 accepted shape, P3 slice 2).
    // ----------------------------------------------------------------

    /**
     * One RUNTIME BUNDLE per bound engine instance: the engine child, its own
     * supervisor loop, and the instance key that isolates its socket file
     * (`filesDir/crush-<key>.sock`) and its whole engine state tree — the
     * measured isolation unit ("TwoEngineInstancesPerProjectTest": per-project
     * engine instances hold exactly their own sessions).
     *
     * The legacy instance ("") stays the process-single
     * [crushEngine]/[engineSupervisor] pair: today's behavior, byte-for-byte.
     *
     * The two-loops-for-one-engine hazard documented above does NOT apply
     * here: that guard exists because a supervisor per CALL would make two
     * loops race on the SAME engine. Distinct instances own distinct engine
     * processes and distinct loops - which is the design, the same way two
     * real crush desktops run two engines.
     *
     * Restart-pressure wiring is per instance: the P1-11 flush bumps
     * WorkspaceManager's generation counter, which deliberately
     * over-invalidates ACROSS instances - re-attach is path-derived and
     * idempotent, so an over-invalidated id costs one extra POST per bound
     * instance and never an isolation breach.
     */
    data class EngineRuntime(
        val instanceKey: String,
        val engine: CrushEngine,
        val supervisor: EngineSupervisor,
    )

    /**
     * §1 of the Gate-7 design memo (2026-11-05): the single
     * `projectRuntime: EngineRuntime?` slot it replaces was a silent
     * eviction hazard - a projects->chat round trip could leave
     * `runtimeFor(oldKey)` constructing a whole fresh engine pair just to
     * stop it. The registry holds ONE runtime object per non-legacy key,
     * forever: idempotent construction, never-evict, stop-only (registry
     * stop is lookup-or-noop), and the non-legacy liveness budget gate (at
     * most two keys with live children: two non-legacy projects; chat runs on
     * the legacy key, which is outside this budget).
     *
     * The generic here is deliberately [EngineRuntime]: the registry file
     * stays engine-layer-pure, and the wiring (liveness reads are
     * volatility-only; stop is the supervisor's synchronous, bounded stop)
     * is pinned by lambdas so no engine-package import of di exists.
     */
    private val engineRegistry = EngineInstanceRegistry<EngineRuntime>(
        legacyKey = "",
        livenessOf = { rt ->
            EngineInstanceRegistry.Liveness(rt.engine.isAlive(), rt.supervisor.state.value)
        },
        stopRuntime = { rt -> rt.supervisor.stop() },
    )

    /**
     * §3 of the Gate-7 design memo (2026-11-05): owner-of-record for the
     * long-lived workspace event connections, keyed by instanceKey. The chat
     * ViewModel registers every connection it builds (with a process-unique
     * observer epoch), the binding setters below revoke the OUTGOING key's
     * registration with the same guard the engine stop applies, and a stale
     * VM consults [ConnectionRegistry.isSuperseded] before its reader would
     * re-enter the reconnect ladder.
     */
    val connectionRegistry = ConnectionRegistry()

    // A1: process-scoped execution ownership. In-memory here by design; A2
    // slice 1 writes the durable record from the send path. The epoch map is
    // the D7 invalidation guard and is bumped by the production probe below.
    private val executionEpochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun executionEpochOf(key: String): Long = executionEpochs[key] ?: 0L

    /**
     * P3 (2026-12-13): engine generation as run identity sees it.
     *
     * The engine layer's authoritative per-instance run clock
     * (`EngineRunGeneration`), read through the WorkspaceManager companion so
     * this source, the workspace leases, the adapter declaration and the
     * durable execution rows all name the SAME engine process. Restarting one
     * project engine moves only that instance's clock, so another live
     * project's identity/evidence is untouched.
     *
     * The clock is monotonic per instance for the process lifetime and starts
     * at 0 before the first successful start, exactly like the previous source
     * (a cold process can never match a row minted by a previous process, so
     * recovery still fails closed to UNKNOWN rather than guessing).
     */
    private val engineGenerations = EngineGenerationSource { key ->
        WorkspaceManager.currentEngineGeneration(key)
    }

    fun engineGenerationOf(instanceKey: String): Long = engineGenerations.generationOf(instanceKey)

    /**
     * P2: the process-scoped run lease. THE authority on whether an engine
     * instance is running, cancelling, stopped or unknown - not a ViewModel
     * field, so a recreated screen cannot forget a pending cancellation and a
     * destroyed ViewModel cannot cancel the cancel POST by dying with it.
     */
    val runLeases: RunLeaseRegistry = RunLeaseRegistry(
        generationOf = { key -> engineGenerations.generationOf(key) },
        scope = containerScope,
        cancelOnServer = { identity ->
            runCanceller?.invoke(identity) ?: cancelRunOnServer(identity)
        },
        confirmRunFinished = { identity ->
            runFinishedProbe?.invoke(identity) ?: isRunFinishedOnEngine(identity)
        },
        onHoldChanged = { key, held -> setEngineHold(key, held) },
        persistCancelStarted = { identity ->
            executionStore.markCancelling(
                identity.executionId,
                identity.runId,
                identity.engineGeneration,
            )
        },
        persistCancelSettled = { identity, state, detail ->
            when (state) {
                RunLeaseState.CANCELLED -> executionStore.markCancelConfirmed(
                    identity.executionId,
                    identity.runId,
                    identity.engineGeneration,
                    detail,
                )
                RunLeaseState.CANCELLATION_UNKNOWN -> executionStore.markCancelUnknown(
                    identity.executionId,
                    identity.runId,
                    identity.engineGeneration,
                    detail,
                )
                else -> 0
            }
        },
    )

    private suspend fun cancelRunOnServer(identity: RunIdentity) {
        // Debug-only cancel fault seam (docs/cancel-fault-seam-research.md): a
        // no-op unless the debug FaultBridgeActivity armed a fault. A hang
        // suspends HERE, before the POST, so the registry's cancel deadline
        // cancels the wait (`cancel_timeout`); a fail throws before the POST.
        FaultHooks.beforeCancelPost()
        CrushApi(
            identity.port,
            socketPath = EngineSockets.socketPath(appContext, identity.instanceKey),
        ).cancel(identity.workspaceId, identity.sessionId)
    }

    /**
     * Option (c), 2026-12-15: a cancel 2xx only means the engine accepted it.
     * Crush keeps `IsSessionBusy` true until the run goroutine fully finishes,
     * so the per-session `is_busy` in the sessions list is the engine's own
     * "this run is over" proof. A missing session or a failed read is NOT proof
     * (returns false, which the registry reports as UNKNOWN).
     */
    private suspend fun isRunFinishedOnEngine(identity: RunIdentity): Boolean {
        // Debug-only probe fault: an armed busy window makes the option-(c)
        // confirm budget expire so `cancel_accepted_but_busy` is reachable on
        // hardware. No-op in production.
        if (FaultHooks.confirmBusyActive()) return false
        val sessions = CrushApi(
            identity.port,
            socketPath = EngineSockets.socketPath(appContext, identity.instanceKey),
        ).listSessions(identity.workspaceId)
        val session = sessions.firstOrNull { it.id == identity.sessionId } ?: return false
        return !session.isBusy
    }

    // P2 binding deferral state. Declared BEFORE the init block: the cold-start
    // restore is launched on a Main.immediate scope and may run inline, and
    // applyBinding reads all three.
    private val bindingRequestLock = Any()
    @Volatile
    private var deferredBinding: EngineBinding? = null

    private val _bindingBlockedReason = MutableStateFlow<String?>(null)

    /**
     * P2: non-null while a requested binding change is waiting for an
     * unresolved cancellation to settle. The chat surface surfaces it as a
     * notice so the wait is visible, never silent.
     */
    val bindingBlockedReason: StateFlow<String?> = _bindingBlockedReason.asStateFlow()

    private val executionGson: Gson by lazy { Gson() }

    val executionEventAdapter: ExecutionEventAdapter by lazy {
        ExecutionEventAdapter(
            epochOf = ::executionEpochOf,
            newRouter = { CrushEventRouter() },
            newConnection = { p, router, socketFile, clientSource ->
                CrushConnectionPort(
                    CrushConnection(p, router, executionGson, socketFile, clientSource)
                )
            },
            attachToRegistry = { key, port, epoch, runInFlight ->
                (port as? CrushConnectionPort)?.let {
                    connectionRegistry.attach(key, it.delegate, epoch, runInFlight)
                }
            },
            revokeFromRegistry = { key, epoch, reason ->
                connectionRegistry.revokeIfOwn(key, epoch, reason)
            },
            isSupersededInRegistry = { key, epoch -> connectionRegistry.isSuperseded(key, epoch) },
            // P3: declarations are keyed to the per-engine run clock, not the
            // connection epoch - a provider switch must not stale a live run.
            identityGenerationOf = { key -> engineGenerations.generationOf(key) },
            onConfirmedEvent = { key, event ->
                // P2: the engine's own terminal evidence settles a CANCELLING
                // lease immediately, without waiting for the cancel POST and
                // even when the ViewModel that pressed Stop is already gone.
                // Matched on the run id inside the registry, so a late frame
                // for an older run can never settle a newer lease.
                if (event.type == com.crush.mobile.execution.ExecutionEvent.Type.RUN_COMPLETE) {
                    event.runId?.let { runLeases.onRunComplete(key, it) }
                }
                event.runId?.let { runId ->
                    containerScope.launch {
                        // Durable first; the in-memory view never claims a
                        // phase the row cannot support. Every outcome is
                        // classified — no bare 0 is treated as success.
                        val outcome = executionStore.applyConfirmedEvent(event)
                        when (outcome) {
                            ConfirmedApply.Applied -> {
                                kotlinx.coroutines.withContext(
                                    kotlinx.coroutines.Dispatchers.Main.immediate,
                                ) { executionController.onConfirmedEvent(key, event) }
                                if (event.type == com.crush.mobile.execution.ExecutionEvent.Type.RUN_COMPLETE) {
                                    executionEventAdapter.retireRun(key, runId)
                                }
                            }
                            ConfirmedApply.AlreadyApplied, ConfirmedApply.NotApplicable -> Unit
                            ConfirmedApply.Deferred, is ConfirmedApply.Unavailable -> {
                                val kept = confirmedEventBuffer.add(key, runId, event)
                                if (outcome is ConfirmedApply.Unavailable && kept) {
                                    scheduleReplay(key, runId)
                                }
                                if (!kept) {
                                    val executionId = event.executionId
                                    if (executionId != null && executionId.isNotBlank()) {
                                        val written = runCatchingNonCancellation {
                                            executionStore.markUnknown(
                                                executionId,
                                                "recovery:event_buffer_incomplete",
                                            )
                                        }
                                        if (written.getOrNull() != 1) {
                                            com.crush.mobile.util.AppLog.w(
                                                "A2",
                                                "durable INCOMPLETE not recorded for exec=$executionId: " +
                                                    (written.exceptionOrNull()?.message ?: "0 rows"),
                                            )
                                        }
                                    }
                                    com.crush.mobile.util.AppLog.w(
                                        "A2",
                                        "confirmed event buffer overflow for run=$runId; evidence invalidated",
                                    )
                                }
                            }
                            ConfirmedApply.Stale, ConfirmedApply.Conflict,
                            ConfirmedApply.IntegrityFailure ->
                                invalidatePendingEvidence(key, runId, event, outcome)
                        }
                    }
                }
            },
            scope = containerScope,
        )
    }

    val executionController: ExecutionController by lazy {
        ExecutionController(epochOf = ::executionEpochOf)
    }

    /**
     * V2-16 liveness host: maps the in-flight run COUNT to the foreground
     * service. Lazily built because the gateway is only useful once an
     * Activity/service actually asks for it. Deliberately NOT started in
     * [init] - the Activity calls [BackgroundRunKeeper.start], which is
     * idempotent.
     */
    val backgroundRuns: BackgroundRunKeeper by lazy {
        BackgroundRunKeeper(
            containerScope,
            runInFlight,
            AndroidKeepAliveGateway(appContext),
        )
    }

    /** Keys the notification's Stop action asked to stop, one per active run. */
    val backgroundRunStopRequests: SharedFlow<String> get() = backgroundRuns.stopRequests

    /**
     * S3: WHICH surface the chat layer is bound to. The derived
     * [activeInstanceKey] stays the single engine selector ("" legacy /
     * [EnginePaths.CHAT_INSTANCE_KEY] chat pool / "p<uuid8>" project row);
     * the binding itself carries the SEMANTICS (a ChatPool session is
     * conversation-only and has no project identity), which the chat
     * ViewModel replays honestly in its phase text and routing.
     */
    sealed interface EngineBinding {
        data object Legacy : EngineBinding
        data object ChatPool : EngineBinding
        data class Project(val ref: com.crush.mobile.project.ProjectRef) : EngineBinding
    }

    private val _activeBinding =
        MutableStateFlow<EngineBinding>(EngineBinding.Legacy)

    /** The binding surface drives compose observers (S4 UI). */
    val activeBinding: StateFlow<EngineBinding> = _activeBinding.asStateFlow()

    /**
     * The engine instance the chat layer is bound to: "" = the legacy
     * workspace, [EnginePaths.CHAT_INSTANCE_KEY] = the chat pool,
     * "p<uuid8>" = a project row. Written ONLY through the binding setters,
     * never by the chat ViewModel.
     */
    private val _activeInstanceKey = MutableStateFlow("")
    val activeInstanceKey: StateFlow<String> = _activeInstanceKey.asStateFlow()

    /**
     * Phase 2a (V2 plan §5.2.1): the binding and its instance key as ONE
     * value. [activeBinding] and [activeInstanceKey] stay for compatibility,
     * but a projection that pairs them itself can observe the frame between
     * their two writes. This snapshot cannot.
     */
    private val _bindingSnapshot =
        MutableStateFlow(BindingSnapshot(EngineBinding.Legacy, ""))

    val bindingSnapshot: StateFlow<BindingSnapshot> = _bindingSnapshot.asStateFlow()

    @Volatile
    var activeProjectRef: com.crush.mobile.project.ProjectRef? = null
        private set

    /**
     * O11 harness: 0 in every normal launch. A debuggable build may arm a
     * session-list stall from its launch intent (see `DebugStall`); the
     * ViewModel only delays when this is positive.
     */
    @Volatile
    var debugSessionListStallMs: Long = 0L

    private fun keyFor(binding: EngineBinding): String = when (binding) {
        is EngineBinding.Legacy -> ""
        is EngineBinding.ChatPool -> EnginePaths.CHAT_INSTANCE_KEY
        is EngineBinding.Project -> instanceKeyFor(binding.ref.id)
    }

    /** Stable id -> instance-key derivation; "" stays reserved for legacy. */
    fun instanceKeyFor(id: java.util.UUID): String = "p" + id.toString().substring(0, 8)

    /**
     * The project bound to [instanceKey], or null for the legacy / chat-pool
     * instances. Used by the per-instance chat controller to freeze its own
     * workspace path so switching the visible project never retargets an
     * in-flight run that continues in its own controller.
     */
    fun projectRefForInstance(instanceKey: String): com.crush.mobile.project.ProjectRef? {
        val snap = _bindingSnapshot.value
        if (snap.instanceKey == instanceKey) {
            return (snap.binding as? EngineBinding.Project)?.ref
        }
        val ref = activeProjectRef ?: return null
        return if (instanceKeyFor(ref.id) == instanceKey) ref else null
    }

    /**
     * D7 (application-scoped execution ownership): one ChatViewModel per engine
     * instance, owned by the container rather than by a navigation back-stack
     * entry. Navigations (Code -> Chat, Code -> Settings, a Projects round
     * trip) only attach/detach Compose UI; the controller, its active RunHandle
     * and the fire-and-forget run coroutine survive until the process ends or
     * the idle instance is explicitly released. See [releaseChatController].
     */
    private val chatControllers = ConcurrentHashMap<String, ViewModelStore>()

    fun chatControllerFor(instanceKey: String): ChatViewModel {
        val store = chatControllers.computeIfAbsent(instanceKey) { ViewModelStore() }
        return ViewModelProvider(
            store,
            ChatViewModel.Factory(appContext, this, instanceKey),
        )[ChatViewModel::class.java]
    }

    /** Clears one instance's controller; refused while that instance still owns work. */
    fun releaseChatController(instanceKey: String): Boolean {
        if (runLeases.isHeld(instanceKey) || isRunInFlight(instanceKey)) {
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "controller release refused for instance '$instanceKey': a run is still held",
            )
            return false
        }
        chatControllers.remove(instanceKey)?.clear()
        return true
    }

    /**
     * Every engine instance with a run in flight, for the V2-16 foreground
     * liveness host and the keyed switch/removal/connection guards. Reported
     * when the container's run lease starts/ends; it can hold more than one
     * key when runs overlap during a binding switch.
     */
    private val _runInFlight = MutableStateFlow<Set<String>>(emptySet())
    val runInFlight: StateFlow<Set<String>> = _runInFlight.asStateFlow()

    /** True when THIS engine instance currently owns a reported in-flight run. */
    fun isRunInFlight(instanceKey: String): Boolean =
        _runInFlight.value.contains(instanceKey)

    /**
     * Legacy single-key projection of the last started in-flight run. Kept for
     * compatibility/tests; keyed guards MUST use [isRunInFlight], because runs
     * on different engine instances can overlap during a binding switch.
     */
    @Volatile
    var engineRunInFlightFor: String? = null
        private set

    /** Guards the in-flight set and the marker above as ONE transition. */
    private val runInFlightLock = Any()

    /** ViewModel seam for the in-flight marker; clear is key-guarded so a
     *  mid-run instance switch leaves the OLD key flagged (its run rides
     *  its own linger) instead of erasing a different key's signal.
     *
     *  §3 (2026-11-05): ending a key's hold is ALSO the flush point for a
     *  connection revocation deferred earlier by the stop-on-switch guard.
     *  The flush is keyed to the instance whose set entry was removed, so one
     *  instance ending its run never stops another instance's live connection.
     *
     *  The set update rides the same lock so the two signals cannot tear.
     *
     *  P2 (2026-12-13): a CLEAR is refused while the key has an unresolved
     *  cancellation. This is the fastener behind the old defect where
     *  `abandonRun` reported the engine idle before the server cancel was even
     *  sent. Only the lease registry may clear in that state - and it does so
     *  exactly once, when the outcome (confirmed, or explicitly UNKNOWN) is
     *  known. Callers can therefore not lie the engine idle by unwinding. */
    fun reportRunInFlight(instanceKey: String, inFlight: Boolean) {
        setEngineHold(instanceKey, inFlight)
    }

    /**
     * Single writer for the in-flight marker + set. A clear is REFUSED while
     * the container still holds a run lease on the instance (RUNNING or
     * CANCELLING): the engine is either working or still being stopped, and a
     * caller's local unwind is not evidence that it stopped.
     *
     * @return true when the requested state was applied.
     */
    private fun setEngineHold(instanceKey: String, held: Boolean): Boolean {
        if (!held && runLeases.isHeld(instanceKey)) {
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "in-flight clear refused for instance '$instanceKey': " +
                    "the container still holds the run lease",
            )
            return false
        }
        val removed = synchronized(runInFlightLock) {
            if (held) {
                _runInFlight.update { it + instanceKey }
                engineRunInFlightFor = instanceKey
                false
            } else {
                val wasPresent = _runInFlight.value.contains(instanceKey)
                _runInFlight.update { it - instanceKey }
                // Keep the legacy single-key projection pointing at a key that
                // is still in flight (or null when none are), never at a stale key.
                engineRunInFlightFor = _runInFlight.value.lastOrNull()
                wasPresent
            }
        }
        // Outside the lock: the registry has its own lock and this keeps the
        // container lock free of cross-object work. Flush for THIS key whenever
        // its hold ends, even if another instance's run is still in flight and
        // the single-key projection has moved on.
        if (!held) {
            if (removed) connectionRegistry.flushDeferredRevocation(instanceKey)
            // P2: the hang detector's busy flag is released by the CONTAINER when
            // the lease settles, not by a ViewModel unwind - a ViewModel that died
            // mid-cancel would otherwise leave the engine permanently unmonitored.
            existingRuntimeOrNull(instanceKey)?.supervisor?.setWorkActive(false)
            maybeApplyDeferredBinding()
        }
        return true
    }

    /**
     * Projects-surface entry point: null opens the legacy workspace.
     * S-02 CENTRAL TRUST NOTE (see [projectTrust]): reaching this with a
     * non-null ref carries an OBLIGATION upstream - the caller must have
     * run [projectTrust.gate] and either got an Allow verdict, or have
     * recorded fresh consent for exactly what is about to be bound. Today's
     * compliant callers: the Projects row tap
     * (ProjectsViewModel.requestOpenProject / grantTrustAndOpen) and the
     * restore prompt's approval. There are no deep links (2026-11-05); a
     * future one MUST gate first too.
     */
    fun setActiveProject(ref: com.crush.mobile.project.ProjectRef?): Boolean {
        return applyBinding(
            if (ref == null) EngineBinding.Legacy else EngineBinding.Project(ref)
        )
    }

    /**
     * S3 chat-pool entry (driven by the session surface, S4 UI): binds the
     * chat layer to the DEDICATED conversation engine instance - no project
     * cwd, and its spawn-time policy injection removes every Code tool
     * (see CrushEngine.start()).
     */
    fun setActiveChatPool(): Boolean = applyBinding(EngineBinding.ChatPool)

    /**
     * The restore prompt's consent button (S-02): records consent for
     * whatever bytes the folder carries RIGHT NOW and only then applies the
     * same binding the restore had wanted - the exact contract the Projects
     * row consent path follows ("Run it and open"). A record write that
     * fails is fail-closed: the request stays pending, NOTHING binds, and
     * the honest pair lands in both log sinks.
     */
    fun approvePendingProjectTrust() {
        val pending = _pendingProjectTrust.value ?: return
        containerScope.launch {
            runCatchingNonCancellation { projectTrust.recordConsent(pending.ref) }
                .onSuccess {
                    // The request is consumed so the dialog host stops
                    // showing it in the same breath as the bind.
                    _pendingProjectTrust.value = null
                    applyBinding(EngineBinding.Project(pending.ref))
                }
                .onFailure {
                    val why = it.message ?: it.javaClass.simpleName
                    Log.w("Lifecycle", "consent record failed: $why")
                    com.crush.mobile.util.AppLog.e(
                        "Lifecycle", "consent record failed: $why", it
                    )
                }
        }
    }

    /**
     * Cancel (or any takeover) for a pending restore trust request: the
     * restore stays on the legacy default and the user can open the folder
     * manually through the Projects gate. Also used by the Projects surface
     * when IT takes over a row's trust decision (supersedes the prompt) and
     * when it records consent (the decision is consumed). Never a security
     * boundary - it only removes a request; the gate still guards every
     * open.
     */
    fun clearPendingProjectTrust() {
        _pendingProjectTrust.value = null
    }

    /**
     * A11/A12 (2026-11-05) binding tokens, persisted once per binding change
     * and read once per process at cold start. SELF-DESCRIBING on purpose:
     * the derived instance key for a project is `p<first8-uuid>` - LOSSY - so
     * the stored token carries the FULL row uuid and the restore re-resolves
     * the row from the project store. A token naming a row that was removed
     * restores to the honest default (legacy stays bound) rather than
     * reconstructing an engine underneath a deleted directory.
     */
    companion object {
        private const val REPLAY_MAX_ATTEMPTS = 3
        private const val REPLAY_MAX_SCHEDULED_RETRIES = 3
        private const val REPLAY_RETRY_DELAY_MS = 2_000L
        private const val REPLAY_MAX_DEFERRED_CYCLES = 2
        private const val REPLAY_DEFERRED_DELAY_MS = 30_000L

        const val TOKEN_LEGACY = "legacy"
        const val TOKEN_CHAT = "chat"
        private const val TOKEN_PROJECT_PREFIX = "proj:"

        /**
         * P2: what the chat surface says when a binding change had to wait for
         * an unresolved cancellation. Same wording family as the send/stop
         * refusals so the user reads one story.
         */
        const val BINDING_BLOCKED_MESSAGE =
            "Please wait - the previous turn is still being stopped on this agent."

        /**
         * A2 remediation: convert a PERSISTED binding token back to the REAL
         * engine instance key. The two vocabularies are not interchangeable:
         * tokens are "legacy"/"chat"/"proj:<full uuid>"; instance keys are
         * ""/"chat"/"p<first8>". Never feed a token straight into
         * [ExecutionTarget.instanceKey].
         */
        fun instanceKeyForToken(token: String): String = when (token) {
            TOKEN_LEGACY, "" -> ""
            TOKEN_CHAT -> EnginePaths.CHAT_INSTANCE_KEY
            // Same derivation as the instance helper; the companion cannot
            // call it because that one is instance-scoped.
            else -> tokenToProjectId(token)?.let { "p" + it.toString().substring(0, 8) } ?: ""
        }

        /** The persisted form of a binding. Never null - legacy has a token. */
        fun bindingToToken(binding: EngineBinding): String = when (binding) {
            is EngineBinding.Legacy -> TOKEN_LEGACY
            is EngineBinding.ChatPool -> TOKEN_CHAT
            is EngineBinding.Project -> "$TOKEN_PROJECT_PREFIX${binding.ref.id}"
        }

        /**
         * The full project uuid inside a project token, or null for legacy /
         * chat / malformed tokens (nulls are the caller's signal that no row
         * lookup is needed - and illegal uuid bytes fail-safe to null via the
         * runCatching, never throwing).
         */
        fun tokenToProjectId(token: String): java.util.UUID? =
            if (token.startsWith(TOKEN_PROJECT_PREFIX))
                runCatchingNonCancellation {
                    java.util.UUID.fromString(token.removePrefix(TOKEN_PROJECT_PREFIX))
                }.getOrNull()
            else null
    }

    /**
     * One-shot-per-process restore of the last engine binding (A11/A12,
     * measured gap: an overnight cold boot landed the user back on the LEGACY
     * pool's session even though they had last used the chat pool). Called by
     * (1) the container's own cold-start launch, and (2) awaited again at the
     * top of the chat ViewModel's bootstrap so a boot that races the first
     * call still configures the RESTORED surface.
     *
     * Ordered decisions, each fail-safe:
     * - A user action during the restore window WINS: a binding that is
     *   already off the default is never overwritten by a restore.
     * - "" / "legacy" / unparseable tokens mean the legacy default - the
     *   state the process is already in, nothing to change.
     * - A project token whose row is gone (removed while the app was dead)
     *   logs honestly and stays on the legacy workspace.
     * - S-02 (2026-11-05): a project token resolves through the crushrc
     *   trust gate BEFORE any binding. Required → the restore is REFUSED
     *   (the legacy default stays bound), the honest pair is logged, and a
     *   [PendingProjectTrust] is published for the root-level F04 prompt;
     *   the engine provably does not attach the folder until consent. Allow
     *   → the gate-OBSERVED state is re-recorded via confirmAtGate (a
     *   no-crushrc folder gets the noConfig marker so a later-planted
     *   crushrc re-gates; a matched fingerprint refreshes its stamp) - but
     *   ONLY if the folder still shows exactly that state: a crushrc that
     *   appears, changes, or vanishes inside the gate->record window writes
     *   NOTHING, and the restore is wired exactly like the Required verdict
     *   below. A trust-state READ failure is fail-closed too: legacy
     *   stays bound and the pair is logged - never "trust check failed, bind
     *   anyway".
     */
    private var bindingRestored = false

    suspend fun restoreLastBinding() {
        if (bindingRestored) return
        bindingRestored = true
        if (_activeInstanceKey.value != "") return
        val token = runCatchingNonCancellation { settingsRepository.readLastBinding() }.getOrDefault("")
        if (token.isEmpty() || token == TOKEN_LEGACY) return
        if (token == TOKEN_CHAT) {
            com.crush.mobile.util.AppLog.i("Lifecycle", "restoring last binding: chat pool")
            applyBinding(EngineBinding.ChatPool)
            return
        }
        val ref = tokenToProjectId(token)?.let { pid ->
            runCatchingNonCancellation { projectStore.byId(pid) }.getOrNull()
        }
        if (ref == null) {
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "restoring last binding: saved row for '$token' is gone; legacy stays bound"
            )
            return
        }
        // S-02: gate BEFORE any bind decision. `return` inside the getOrElse
        // is the fail-closed corner (unreadable trust state = never bind).
        val verdict = runCatchingNonCancellation { projectTrust.gate(ref) }
            .getOrElse { failure ->
                val why = failure.message ?: failure.javaClass.simpleName
                Log.w("Lifecycle", "last-binding restore blocked: trust state unreadable ($why)")
                com.crush.mobile.util.AppLog.w(
                    "Lifecycle", "last-binding restore blocked: trust state unreadable ($why)",
                    failure
                )
                return
            }
        when (verdict) {
            is TrustVerdict.Allow -> {
                com.crush.mobile.util.AppLog.i(
                    "Lifecycle", "restoring last binding: project '${ref.label}'"
                )
                // Record BEFORE bind, so the persisted state always says YES
                // for exactly what is being bound - and only for what THIS
                // gate observed: the noConfig marker for a still-absent
                // crushrc, the matched fingerprint's refreshed stamp
                // otherwise. confirmAtGate re-reads ONCE and writes NOTHING
                // when the folder moved inside the gate->record window (a
                // crushrc planted or swapped while the restore ran), so the
                // recorded state can never be a gate-never-saw surprise.
                val outcome = runCatchingNonCancellation {
                    projectTrust.confirmAtGate(ref, verdict.observedFingerprint)
                }
                    .onFailure { failure ->
                        val why = failure.message ?: failure.javaClass.simpleName
                        Log.w("Lifecycle", "last-binding restore blocked: consent state unrecordable ($why)")
                        com.crush.mobile.util.AppLog.w(
                            "Lifecycle",
                            "last-binding restore blocked: consent state unrecordable ($why)",
                            failure
                        )
                    }
                    .getOrNull()
                val movedTo = outcome?.movedTo
                if (outcome != null && movedTo == null) {
                    // The observed state was persisted: proceed exactly as
                    // it would have pre-S-02.
                    applyBinding(EngineBinding.Project(ref))
                } else if (movedTo != null) {
                    // The folder moved inside the gate->record window and
                    // NOTHING was recorded: the open is wired EXACTLY like
                    // the Required verdict - nothing binds, the honest pair
                    // lands in both sinks, the F04 prompt takes over.
                    val msg =
                        "last-binding restore blocked: project consent required (${movedTo.text})"
                    Log.i("Lifecycle", msg)
                    com.crush.mobile.util.AppLog.i("Lifecycle", msg)
                    _pendingProjectTrust.value = PendingProjectTrust(ref, movedTo)
                }
            }
            is TrustVerdict.Required -> {
                // The honest pair (S5 instrumentation style): the same line
                // into logcat AND app.log, reason shaped per the verdict.
                val msg =
                    "last-binding restore blocked: project consent required (${verdict.reason})"
                Log.i("Lifecycle", msg)
                com.crush.mobile.util.AppLog.i("Lifecycle", msg)
                // Do NOT bind. The default legacy state stays exactly where
                // it is; the root-level F04 prompt takes over the decision.
                _pendingProjectTrust.value = PendingProjectTrust(ref, verdict.kind)
            }
        }
    }

    init {
        // A1: the production invalidation listener. Every registry/supervisor/
        // shutdown/fault path already fires this probe; bump the per-instance
        // epoch BEFORE telling the controller, so a provisional attachment
        // committing after the invalidation sees the new epoch and rejects.
        // No engine is started or stopped here.
        EngineInvalidationProbe.listener = { source, key ->
            // Atomic bump: two concurrent invalidations must not lose a step.
            executionEpochs.compute(key) { _, prev -> (prev ?: 0L) + 1L }
            executionController.onInvalidated(key, source)
        }

        // A11/A12: prime the restore ahead of composition. The chat layer's
        // LaunchedEffect(activeInstanceKey) re-drives bindProject on ANY later
        // emission, so a restore landing a frame or two late still rebinds -
        // but bootstraps that read the binding should not have to wait for
        // frame timing.
        containerScope.launch {
            runCatchingNonCancellation { restoreLastBinding() }
        }

        // A2 slice 1: one-shot startup reconciliation. Reads/writes Room only;
        // NO engine is started or stopped. §7/§17.1 forbid attaching a recovered
        // execution without an atomic validate+attach wrapper (absent), so the
        // outcomes are named and visible rather than claimed as live.
        containerScope.launch {
            runCatchingNonCancellation {
                val summary = executionReconciler.reconcile()
                summary.recovered.forEach { recovered ->
                    val row = recovered.entity
                    val lifecycle = when (recovered.outcome) {
                        ExecutionReconciler.Outcome.UNSENT -> ExecutionLifecycle.UNSENT
                        ExecutionReconciler.Outcome.AMBIGUOUS -> ExecutionLifecycle.SEND_AMBIGUOUS
                        ExecutionReconciler.Outcome.UNKNOWN -> ExecutionLifecycle.UNKNOWN
                        ExecutionReconciler.Outcome.LOST -> ExecutionLifecycle.LOST
                        ExecutionReconciler.Outcome.COMPLETED -> ExecutionLifecycle.COMPLETED
                        ExecutionReconciler.Outcome.FAILED -> ExecutionLifecycle.FAILED
                        ExecutionReconciler.Outcome.DEFERRED -> return@forEach
                    }
                    executionController.onRecovered(
                        executionId = row.executionId,
                        runId = row.runId,
                        // A binding token is NOT an instance key, and a
                        // filesystem path is NOT a workspace id. Map the token
                        // explicitly; leave workspaceId unknown (never used for
                        // an attach) rather than fabricating one from a path.
                        target = ExecutionTarget(
                            instanceKeyForToken(row.engineKeyToken),
                            "",
                            row.sessionId,
                        ),
                        lifecycle = lifecycle,
                        reasonCode = recovered.detail,
                    )
                }
                com.crush.mobile.util.AppLog.i(
                    "A2",
                    "reconcile rows=${summary.recovered.size} unsent=${summary.unsent} " +
                        "ambiguous=${summary.ambiguous} unknown=${summary.unknown} " +
                        "lost=${summary.lost} completed=${summary.completed} " +
                        "failed=${summary.failed} deferred=${summary.deferred}",
                )
                // Startup re-drive: anything still pending from a previous
                // process gets a bounded retry; nothing is silently dropped.
                confirmedEventBuffer.pendingKeys().forEach { k ->
                    scheduleReplay(k.instanceKey, k.runId)
                }
            }.onFailure { t ->
                com.crush.mobile.util.AppLog.w("A2", "reconcile failed: ${t.message}")
            }
        }
    }

    private fun applyBinding(binding: EngineBinding): Boolean {
        val oldKey = _activeInstanceKey.value
        // B1: "p"+first8 is lossy. Two different project ids that collide on
        // that prefix must be treated as a real switch, not an equal-key no-op
        // that would share a runtime, socket and state dir.
        val oldRefId = activeProjectRef?.id
        val newKey = keyFor(binding)
        val newRefId = (binding as? EngineBinding.Project)?.ref?.id
        // P2 FAIL-CLOSED SWITCH (2026-12-13): an instance whose cancellation is
        // unresolved must not be left behind by a switch. The outgoing engine
        // may be mid-run with nobody able to observe its stop, and the old code
        // could stop it (or defer the stop) while the cancel POST was pending.
        // ANY unresolved cancellation blocks the switch, not only the outgoing
        // key: the request may target an instance whose own stop is pending, and
        // applyBinding stops/revokes engines while the shell is changing what is
        // on screen. The request is DEFERRED and replayed by the lease settle
        // callback, which is the documented safe wait; the UI is told via
        // [bindingBlockedReason].
        if (newKey != oldKey && runLeases.unresolvedKeys().isNotEmpty()) {
            synchronized(bindingRequestLock) { deferredBinding = binding }
            _bindingBlockedReason.value = BINDING_BLOCKED_MESSAGE
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "binding switch to '$newKey' deferred: a cancellation is unresolved " +
                    "on ${runLeases.unresolvedKeys()}",
            )
            return false
        }
        activeProjectRef = (binding as? EngineBinding.Project)?.ref
        _activeBinding.value = binding
        // ONE write, after the key is resolved and BEFORE the same-key early
        // return: a same-key binding update must still move the label, and a
        // projection must never pair this binding with the previous key.
        _bindingSnapshot.value = BindingSnapshot(binding, newKey)
        if (newKey == oldKey && newRefId == oldRefId) return true
        _activeInstanceKey.value = newKey
        // A11/A12: make the binding change durable the same moment it lands.
        // Fire-and-forget: the launch queue on the container's main-immediate
        // scope serialises behind the user taps that caused it, and DataStore
        // serialises edits behind THAT - so the last persisted token is the
        // last binding, at every realistic tap rate.
        val lastBindingToken = bindingToToken(binding)
        containerScope.launch {
            runCatchingNonCancellation { settingsRepository.saveLastBinding(lastBindingToken) }
                .onFailure {
                    com.crush.mobile.util.AppLog.w(
                        "Lifecycle", "last-binding persist failed: ${it.message}"
                    )
                }
        }
        // Stop the OUTGOING non-legacy engine on the switch (ADR-0001
        // lifecycle polish, 2026-11-04). This lives HERE and NOT in the chat
        // ViewModel's bindProject: the ViewModel is scoped to the nav
        // back-stack entry, so a projects->chat round trip can recreate it
        // and the outgoing instance key dies with the old entry (measured
        // on device: the legacy-forward bootstrap ran, and the project
        // engine child was still alive because the fresh VM early-returned
        // on its default "" key). The container outlives every entry.
        //
        // Run-in-flight guard: a turn in flight is never killed mid-work -
        // that instance rides its own idle linger instead. The LEGACY engine
        // ("") is never stopped here: it hosts the app's own history,
        // survives every switch, and pre-dates per-instance engines. The
        // chat pool engine is stop-on-switch like every project child
        // (S3): its linger is governed by the same guard.
        if (oldKey.isNotBlank() && !isRunInFlight(oldKey)) {
            com.crush.mobile.util.AppLog.i(
                "Lifecycle",
                "stopping project engine for instance '$oldKey' (no run in flight)"
            )
            // §1 registry stop (2026-11-05): lookup-or-stop, never a fresh
            // construction of the outgoing pair (the memo's slot-eviction
            // kill). Same synchronous, bounded supervisor stop; the
            // serialization grain is now the registry's per-key lock.
            engineRegistry.stop(oldKey, "instance switched away")
            // P2: the process is gone, so any lease still on it is genuinely
            // over (a RUNNING one; a CANCELLING one could not get here).
            runLeases.onEngineStopped(oldKey)
        }
        // §3 connection reclaim (2026-11-05): the OUTGOING key's registered
        // event connection goes with the switch, guarded by the SAME rules
        // the engine stop applies - legacy never revokes, and a run in
        // flight defers the revocation to the lease-settle hold clear so a
        // turn's stream is not cut. Both guards read the same keyed
        // isRunInFlight(oldKey) check, so they always agree about an instance
        // being abandoned even when another instance has a run in flight.
        if (oldKey.isNotBlank()) {
            connectionRegistry.revoke(oldKey, "instance switched away") {
                isRunInFlight(oldKey)
            }
        }
        return true
    }

    // ---------------------------------------------------------------- P2 binding deferral

    /**
     * Replays the one deferred binding request once no instance has an
     * unresolved cancellation. Called from the lease settle path (hold clear)
     * and safe to call spuriously.
     */
    private fun maybeApplyDeferredBinding() {
        val pending = synchronized(bindingRequestLock) { deferredBinding } ?: return
        if (runLeases.unresolvedKeys().isNotEmpty()) return
        synchronized(bindingRequestLock) { deferredBinding = null }
        _bindingBlockedReason.value = null
        // On the container's main scope: a settle can arrive on the adapter's
        // feed thread, and applyBinding's writes/engine stop are serialized
        // with every other binding change there.
        containerScope.launch { applyBinding(pending) }
    }

    /**
     * Projects-surface removal support (2026-11-04 import-only decision,
     * user): the engine-side half of dropping a project row. What it means
     * for ENGINES only - row/filesystem deletion lives in the store/VM:
     *
     * - If the row IS the active project's row, this is exactly a switch to
     *   the legacy workspace and reuses [setActiveProject]'s switch contract
     *   unchanged (stop the outgoing engine unless a run is in flight on
     *   it; never stop legacy).
     * - For a background row, its engine instance (if ever booted) is
     *   stopped outright under the same no-run-in-flight rule; a run in
     *   flight simply skips the stop and the instance rides its linger -
     *   the VM refuses the whole removal while that flag is set anyway.
     */
    fun forgetProjectEngine(id: java.util.UUID): Boolean {
        val key = instanceKeyFor(id)
        // A run on this instance - whether reported via the keyed hold or an
        // unresolved cancellation - must survive any other instance's overlap:
        // never consult the single-key projection here.
        if (isRunInFlight(key) || runLeases.hasUnresolvedCancellation(key)) {
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "refusing to forget instance '$key': a run is active or its cancellation is unresolved",
            )
            return false
        }
        if (activeProjectRef?.id == id) {
            if (!setActiveProject(null)) return false
            containerScope.launch { releaseChatController(key) }
            return true
        }
        com.crush.mobile.util.AppLog.i(
            "Lifecycle",
            "stopping project engine for instance '$key' (project removed)"
        )
        // §1 lookup-or-NOOP (2026-11-05): a row that was never opened
        // has NO registered runtime, and today's runtimeFor(key) built a
        // throwaway engine pair just to stop it - the design memo's
        // flagged corner. The registry's stop is a lookup: unregistered
        // key, nothing to stop, nothing constructed.
        engineRegistry.stop(key, "project removed")
        containerScope.launch { releaseChatController(key) }
        // §3: the row's event connection reclaim carries the SAME keyed guard -
        // a run in flight defers it to the lease-settle hold clear.
        connectionRegistry.revoke(key, "project removed") {
            isRunInFlight(key)
        }
        return true
    }

    /**
     * The engine state of WHATEVER instance the chat layer is bound to, in one
     * flow. Lazily started so the legacy supervisor's construction (and its
     * tuning collector) keeps today's timing: on first chat render, not at
     * container construction.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val engineStateForActiveInstance: StateFlow<EngineState> =
        _activeInstanceKey.flatMapLatest { key ->
            runtimeFor(key).supervisor.state
        }.stateIn(
            containerScope,
            kotlinx.coroutines.flow.SharingStarted.Lazily,
            EngineState.Stopped
        )

    /**
     * Phase 2a (V2 plan §5.2.1): the engine state tagged with the key it
     * belongs to AT THE SOURCE. A consumer never has to infer the pairing, and
     * a stale sample from the previous key can only ever project as
     * `Switching`, never as the new key's readiness.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val engineStateForKey: StateFlow<EngineStateSample> =
        _activeInstanceKey.flatMapLatest { key ->
            runtimeFor(key).supervisor.state.map { state -> EngineStateSample(key, state) }
        }.stateIn(
            containerScope,
            kotlinx.coroutines.flow.SharingStarted.Lazily,
            EngineStateSample("", EngineState.Stopped)
        )

    /** Full runtime for an instance key; "" returns the legacy singleton. */
    fun runtimeFor(instanceKey: String): EngineRuntime {
        if (instanceKey.isBlank()) {
            return EngineRuntime("", crushEngine, engineSupervisor)
        }
        // §1 registry (2026-11-05): per-key idempotency + never-evict live
        // here; construction happens at most once per key per process, under
        // the registry's lock (the same serialization the old
        // `synchronized(runtimeLock)` gave the single slot).
        return engineRegistry.runtimeFor(instanceKey) { buildKeyedRuntime(instanceKey) }
    }

    /**
     * The keyed construction, exactly the old [runtimeFor] body. [build]
     * for the registry runs under its lock, so it must stay synchronous
     * and fast: tuning resolve, engine object, supervisor, flush hook.
     */
    private fun buildKeyedRuntime(instanceKey: String): EngineRuntime {
        val resolvedTuning = TuningPolicy.resolve(deviceProfile, TuningPolicy.Overrides())
        val engine = CrushEngine(appContext, instanceKey, resolvedTuning.engineIdleTimeoutSec)
        val supervisor = EngineSupervisor(
            engine,
            containerScope,
            tuning = resolvedTuning,
            appContext = appContext,
            instanceKey = instanceKey
        ).also { s ->
            // §1 (2026-11-05): the registry's RUNNING grain rides the engine
            // start hook - a successful new run marks the key, exactly once per
            // start, without a second observer loop anywhere. Workspace trust
            // needs no callback: the supervisor's per-instance generation clock
            // has already advanced before Running is published.
            s.onEngineStart {
                engineRegistry.recordRunning(instanceKey)
            }
        }
        return EngineRuntime(instanceKey, engine, supervisor)
    }

    /**
     * §1 liveness-budget gate (2026-11-05): returns the fail-closed refusal
     * reason, or null when the start may proceed. The chat layer consults
     * this BEFORE every supervisor.start() and surfaces a refusal to the
     * user the same shape an EngineState.Failed gets ("engine failed: ..."),
     * because the state flow itself is supervisor-owned and deliberately
     * not writable from container side.
     */
    fun requestEngineStart(instanceKey: String): String? {
        // Register BEFORE the gate: requestStart's STARTING reservation lives on
        // the runtime node, and a key that was never registered would pass the
        // budget without recording a slot (the exact race A8 closes). Building a
        // runtime constructs the supervisor objects only - no process starts.
        runtimeFor(instanceKey)
        return engineRegistry.requestStart(instanceKey)
    }

    private val _keyAvailable = MutableStateFlow(0)

    /** Bumped every time the app is successfully unlocked.
     *
     * ChatViewModel only re-runs bootstrap when the ENGINE state changes, so an
     * unlock could not reach it any other way. Without this signal a user who
     * unlocked correctly stayed on "no API key" until they killed the engine.
     * A counter rather than a boolean so two unlocks in the same frame cannot
     * be collapsed into one emission.
     */
    val keyAvailable: StateFlow<Int> = _keyAvailable.asStateFlow()

    fun notifyKeyAvailable() {
        _keyAvailable.value = _keyAvailable.value + 1
    }

    /**
     * Pushes resolved tuning to every consumer.
     *
     * Supervisor values are live (read each poll). The engine's idle linger is
     * baked into the process environment at launch, so that one applies on the
     * NEXT engine start - it cannot be changed on a running process.
     */
    private fun applyTuning(t: TuningPolicy.Resolved) {
        supervisorInstance?.tuning = t
        crushEngine.setIdleTimeoutSec(t.engineIdleTimeoutSec)
        // Per-instance runtimes - since §1 (2026-11-05) the fan-out is the
        // REGISTRY's every registered key, not a single slot: same rules,
        // same sources of truth, and a STOPPED-but-registered instance must
        // not lose settings (its next spawn bakes the idle linger, so a
        // missed fan-out there would resurrect an old timeout).
        engineRegistry.forEachRuntime { rt ->
            rt.supervisor.tuning = t
            rt.engine.setIdleTimeoutSec(t.engineIdleTimeoutSec)
        }
    }

    /**
     * Production teardown path (P1-10), completed for every runtime in L1.
     *
     * Stops the legacy supervisor AND every registered project supervisor.
     * The plan is built once (snapshot at first call), each stop is isolated,
     * and a second call is a no-op. Android does not guarantee
     * Application.onTerminate() will ever be called (the process is usually
     * killed outright with no callback), so this hook ENABLES clean teardown
     * for the termination paths that do call back - it cannot guarantee the OS
     * honours it. That limitation is documented at the call site in
     * CrushMobileApp.onTerminate().
     *
     * @return how many stop actions completed (legacy included); a second call
     * returns 0 because the plan is one-shot. The count is the container-level
     * proof that the registry's supervisors actually reached the plan.
     *
     * P2 (2026-12-13): an instance with an unresolved cancellation is NOT in
     * the plan - stopping its engine would destroy the only evidence that can
     * answer "did the run stop?". Those keys are logged and left running.
     */
    fun shutdown(): Int {
        val plan = shutdownPlan ?: synchronized(this) {
            shutdownPlan ?: buildShutdownPlan().also { shutdownPlan = it }
        }
        val stopped = plan.run()
        chatControllers.values.forEach { runCatching { it.clear() } }
        chatControllers.clear()
        return stopped
    }

    @Volatile
    private var shutdownPlan: ShutdownPlan? = null

    private fun buildShutdownPlan(): ShutdownPlan {
        val legacy = synchronized(this) { supervisorInstance }
        // P2 FAIL-CLOSED SHUTDOWN (2026-12-13): never tear an engine down
        // underneath an unresolved cancellation - the cancel POST is the only
        // thing that can still answer "did it stop?", and killing the engine
        // would destroy that answer (and turn a refusal into a silent guess).
        // The key is reported and left running; the lease stays held exactly as
        // it does for a switch.
        val unresolved = runLeases.unresolvedKeys()
        unresolved.forEach { key ->
            com.crush.mobile.util.AppLog.w(
                "Lifecycle",
                "shutdown refused for instance '$key': cancellation is unresolved",
            )
        }
        val snapshots = engineRegistry.inspect()
        val projectStops = snapshots.filterNot { it.key in unresolved }.map { snapshot ->
            val key = snapshot.key
            val supervisor = snapshot.runtime.supervisor
            {
                EngineInvalidationProbe.fire("shutdown", key)
                supervisor.stop()
                runLeases.onEngineStopped(key)
            }
        }
        val legacyStop = legacy?.takeIf { "" !in unresolved }?.let { supervisor ->
            {
                EngineInvalidationProbe.fire("shutdown", "")
                supervisor.stop()
                runLeases.onEngineStopped("")
            }
        }
        return ShutdownPlan(
            legacy = legacyStop,
            projects = projectStops,
            onFailure = { what, failure ->
                com.crush.mobile.util.AppLog.w(
                    "Lifecycle",
                    "shutdown $what failed: ${failure.message?.take(160)}"
                )
            },
        )
    }
}

/**
 * Phase 2a: a binding and the exact key it resolved to, published together.
 *
 * Top-level (not nested) so the pure projection tests can use it without
 * constructing the Android container.
 */
data class BindingSnapshot(
    val binding: AppContainer.EngineBinding,
    val instanceKey: String,
)

/** Phase 2a: an engine state carrying the instance key it belongs to. */
data class EngineStateSample(
    val instanceKey: String,
    val state: EngineState,
)
