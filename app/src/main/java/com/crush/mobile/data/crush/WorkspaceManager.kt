package com.crush.mobile.data.crush

import com.crush.mobile.engine.EngineInstanceId
import com.crush.mobile.engine.EnginePaths
import com.crush.mobile.engine.EngineRunGeneration
import com.crush.mobile.engine.EngineRunGenerations
import com.crush.mobile.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A7/A7b (2026-11-23): the engine accepted the workspace but rejected the
 * requested permission policy. This is a hard open failure: the app must not
 * run an agent under an unknown effective mode, so [WorkspaceManager.open]
 * throws this before `agent/init` and flushes the workspace id.
 */
class PermissionPolicyException(
    val requestedMode: String,
    cause: Throwable,
) : java.io.IOException(
    "engine rejected the permission policy ($requestedMode)",
    cause,
)

/**
 * Owns the workspace lifecycle.
 *
 * Crush assigns a workspace a random UUID id and resolves identity by canonical
 * path instead. That id therefore CHANGES ON EVERY ENGINE RESTART, so it must
 * never be persisted — only the path is durable, and the id is re-acquired by
 * re-POSTing /workspaces after each boot.
 *
 * MEASURED ON DEVICE: a workspace with no attached clients is REAPED after about
 * 30 seconds.
 *
 *     t=0s   ALIVE
 *     t=15s  ALIVE
 *     t=30s  GONE (404)
 *
 * This is the single most important fact about workspace lifecycle here. A cached
 * id is therefore only good for seconds, not minutes, and any code that treats it
 * as durable will 404. See WorkspaceLease for the freshness rule and
 * [reattachIfStale] for the only correct way to use a cached id.
 *
 * SECOND fact, same class of bug: the id is minted per ENGINE PROCESS, so even a
 * seconds-old id dies the moment THAT engine restarts. Generation trust is
 * scoped to one engine instance, not the process: this manager holds an
 * [EngineRunGeneration] owned by the engine it talks to, and every cached id
 * carries both that engine's identity and run number (see [WorkspaceLeaseToken]).
 * A restart of project A therefore flushes only A's id; project B's clock is a
 * different object and B's lease/workspace state stays valid. (Execution
 * evidence must read the same per-instance clock; see consumers.)
 *
 * Pass an [EngineRunGeneration] explicitly when the caller knows the runtime
 * (recommended: `supervisor.generation`). A default manager resolves the same
 * clock from the per-engine STATE DIRECTORY handed to [open] (`dataDir` is
 * `.../crush-<key>/state`, or `.../crush/state` for legacy), so existing
 * construction sites still get correct isolation without a DI change. A manager
 * whose state directory does not follow that layout gets an isolated clock and
 * cannot observe restarts; production always passes the real engine state dir.
 */
class WorkspaceManager(
    private val api: CrushApi,
    /**
     * Run clock of the engine instance this manager addresses.
     *
     * Null means "derive from [open]'s `dataDir`": that directory is the
     * supervisor's own `EnginePaths.dataDir`, so the manager joins the SAME
     * per-instance clock without needing the API surface or DI wiring.
     */
    engineClock: EngineRunGeneration? = null,
) {

    /**
     * Null until the manager has an instance identity: an explicit clock, or
     * the first [open]'s `dataDir` (see [resolveEngineClock]). Volatile because
     * open/reattach run on IO while readers may ask for the cached id from
     * another coroutine.
     */
    @Volatile
    private var engineGeneration: EngineRunGeneration? = engineClock

    /** Serializes the one-time identity resolution (concurrent first opens). */
    private val clockLock = Any()

    /**
     * Test seam: resolves (and caches) the clock this manager would use for
     * [dataDir]. Production reaches the same function from [openLocked].
     */
    internal fun engineClockForTest(dataDir: String): EngineRunGeneration =
        resolveEngineClock(dataDir)

    /**
     * Host-test seam: installs a fresh workspace lease on a provided clock
     * without performing HTTP. Production never calls this.
     */
    internal fun seedFreshWorkspaceForTest(
        workspaceId: String,
        path: String = "/tmp/ws-test",
        dataDir: String = "/tmp/ws-test-state",
        attachedAtMs: Long = System.currentTimeMillis(),
    ) {
        val clock = engineGeneration
            ?: EngineRunGeneration(EngineInstanceId("test-${UUID.randomUUID()}"))
                .also { engineGeneration = it }
        workspacePath = path
        workspaceDataDir = dataDir
        this.workspaceId = workspaceId
        workspaceLease = WorkspaceLeaseToken(
            engine = clock.current(),
            attachedAtMs = attachedAtMs,
        )
    }

    /**
     * The clock for an open: explicit if supplied, otherwise the one OWNED by
     * the engine whose state directory this is. The identity derivation is
     * deliberately from [EnginePaths.dataDir]'s layout, not from a process
     * default: an unrecognised path (a JVM fake, an ad-hoc transport) gets a
     * unique isolated clock, never a shared one.
     */
    private fun resolveEngineClock(dataDir: String): EngineRunGeneration {
        engineGeneration?.let { return it }
        synchronized(clockLock) {
            engineGeneration?.let { return it }
            val key = EnginePaths.instanceKeyOfDataDir(File(dataDir))
            val resolved = if (key != null) {
                EngineRunGenerations.forInstance(EngineInstanceId(key))
            } else {
                EngineRunGeneration(EngineInstanceId("unbound-${UUID.randomUUID()}"))
            }
            engineGeneration = resolved
            return resolved
        }
    }

    companion object {
        /**
         * One open/attach mutex per workspace path.
         *
         * WorkspaceManager instances are created per bootstrap
         * (`ChatViewModel.doBootstrap`), and the ViewModel's `bootstrapping`
         * guard is per instance. A cleared Activity's blocking OkHttp policy
         * request can therefore outlive its ViewModel while a new manager for
         * the same path applies a different mode. The engine keys a workspace
         * by PATH, so the path is the narrowest shared identity: serializing
         * here orders policy applies even across distinct managers and APIs.
         *
         * Bounded by the number of distinct workspace paths on the install
         * (legacy + projects); entries are deliberately never evicted because
         * a path can be reopened for the life of the process.
         */
        private val openLocks = ConcurrentHashMap<String, Mutex>()

        private fun openLock(path: String): Mutex =
            openLocks.computeIfAbsent(path) { Mutex() }

        /**
         * Per-engine read for consumers that know their instance key
         * (ChatViewModel's bound `instanceKey`, AppContainer's per-key evidence
         * query): it returns THAT engine's run number and is unaffected by
         * restarts of any other engine.
         *
         * The authority is the owning supervisor's
         * [EngineRunGeneration]; this lookup only joins the same clock by the
         * engine identity the caller already has.
         */
        internal fun currentEngineGeneration(instanceKey: String): Long =
            EngineRunGenerations.currentFor(EngineInstanceId(instanceKey)).run
    }

    /**
     * Stable per-install identifier. Crush requires a valid UUID and uses it
     * purely as a routing label to group subscribers to a workspace, not as a
     * credential.
     */
    val clientId: String = UUID.randomUUID().toString()

    @Volatile
    private var workspaceId: String? = null

    /**
     * The attached lease: `(minting instance, run)` + attach timestamp. A
     * cached id is only served while this token matches the engine's current
     * `(instance, run)`.
     */
    @Volatile
    private var workspaceLease: WorkspaceLeaseToken? = null

    val currentWorkspaceId: String? get() = liveIdOrNull()

    /**
     * Returns the cached workspace id ONLY when it was minted and attached
     * under the engine run now serving, flushing it otherwise.
     *
     * This flush is lazy-by-read rather than push: the supervisor advances its
     * own per-instance clock, and the next consumer that asks for the id
     * performs the forget. A push-based flush is impossible without a registry
     * of manager instances (there is none, and building one would fight
     * ChatViewModel's construct-per-bootstrap pattern).
     */
    private fun liveIdOrNull(): String? {
        val id = workspaceId ?: return null
        // No lease yet (an open is between createWorkspace and its policy
        // apply): the id is not usable, but it must not be cleared out from
        // under the open that is still building it.
        val lease = workspaceLease ?: return null
        val clock = engineGeneration ?: return null
        val current = clock.current()
        if (!WorkspaceLease.isCurrent(lease, current)) {
            // FLUSH (P1-11 isolation): the id predates the running engine.
            // Drop the id, its minting generation and the lease; keep
            // path/dataDir (durable) and yoloMode (needed to re-open safely),
            // which is everything reattachIfStale asks for.
            workspaceId = null
            workspaceLease = null
            AppLog.w(
                "WorkspaceManager",
                "engine ${lease.engine.instance.label} restarted " +
                    "(id run=${lease.engine.run}, now=${current.run}); dropped workspace id"
            )
            return null
        }
        return id
    }

    /**
     * When the workspace was last successfully attached under the CURRENT
     * engine run, or null when the cached lease belongs to an older run.
     *
     * Consulted by [reattachIfStale] and by the send path's durable intent.
     * A stale lease reads as null here instead of exposing a timestamp that
     * looks usable: the id it describes is dead-on-arrival.
     */
    val lastAttachedAtMs: Long?
        get() {
            val lease = workspaceLease ?: return null
            val clock = engineGeneration ?: return null
            return if (WorkspaceLease.isCurrent(lease, clock.current())) lease.attachedAtMs else null
        }

    /** The durable identity. Only this may be persisted across engine restarts. */
    @Volatile
    private var workspacePath: String? = null

    private var workspaceDataDir: String? = null

    /**
     * Creates (or re-attaches to) the workspace for [path] and starts its agent.
     *
     * Pass an explicit [id] derived from the path to get a deterministic one;
     * Crush accepts an arbitrary UUID here and returns it unchanged, which
     * survives engine restarts because [path] is what it actually keys on.
     *
     * Re-POSTing is idempotent: it re-attaches to the SAME logical workspace and
     * revives it if it was reaped, which is what makes the deterministic id safe.
     */
    /**
     * The permission mode this workspace was last opened with.
     *
     * CRITICAL, and this was a real regression: reattachIfStale() called
     * open(path, dir) which took the `yolo: Boolean = true` default, so it issued
     * skipPermissions(id, TRUE) on every re-attach. Since send(), openSession(),
     * newThread(), deleteSession(), loadSessions() and resolvePermission() all
     * re-attach first, and the workspace is reaped after ~30s against a 15s
     * freshness window, essentially EVERY send flipped the workspace back to
     * auto-approve. The permission dialog was unreachable in normal use while the
     * UI claimed the opposite.
     *
     * Null means never opened, which now fails SAFE to ASK rather than to
     * auto-approve.
     */
    @Volatile
    private var yoloMode: Boolean? = null

    /**
     * v0.100.0+ permission wire value this workspace was last opened with
     * (EngineProtocol.modeFor). NULL = the v0.99.0 family (create `yolo` bool
     * + /permissions/skip). Kept beside [yoloMode] so a re-attach re-applies
     * the SAME family the workspace was created under — a re-attach must
     * never flip an engine from one protocol family to the other.
     */
    @Volatile
    private var permissionModeWire: String? = null

    suspend fun open(
        path: String,
        dataDir: String,
        yolo: Boolean,
        permissionModeWire: String? = null,
    ): Workspace = openLock(path).withLock {
        openLocked(path, dataDir, yolo, permissionModeWire)
    }

    /**
     * Implementation of [open]; the caller holds the per-path open lock.
     */
    private suspend fun openLocked(
        path: String,
        dataDir: String,
        yolo: Boolean,
        permissionModeWire: String?,
    ): Workspace {
        // P2-22: createWorkspace can legitimately throw (engine cold-boot,
        // mid-restart socket churn). NOTHING below this line runs until it
        // succeeds, so a failed open leaves the PREVIOUS truthful state
        // untouched: the old yoloMode still describes what will be re-applied
        // on a later reattach, and no phantom path/claim lingers for
        // reattachIfStale to resurrect half-configured.
        AppLog.d(
            "WorkspaceManager",
            "open: permissionWire=$permissionModeWire (null = v0.99 skip family) yolo=$yolo"
        )
        val requestedId = UUID.nameUUIDFromBytes(path.toByteArray()).toString()
        // Capture BEFORE the POST: if a restart lands while createWorkspace is
        // in flight, the response may be from the process that is already
        // gone. Stamping that id with the NEW run would bless a dead id; the
        // old run stamp makes liveIdOrNull flush it instead.
        val mintedAt = resolveEngineClock(dataDir).current()
        val ws = api.createWorkspace(
            CreateWorkspaceRequest(
                id = requestedId,
                path = path,
                dataDir = dataDir,
                // The two families send DIFFERENT create bodies: v0.100.0
                // REPLACED the yolo bool with permission_mode (EngineProtocol
                // decided which family this engine speaks). Gson omits nulls,
                // so exactly one of the two fields rides each request.
                yolo = if (permissionModeWire == null) yolo else null,
                permissionMode = permissionModeWire,
                clientId = clientId
            )
        )
        // Success: ONLY NOW commit identity + permission mode (P2-22), then
        // the id with the run that minted it (P1-11). The id is NOT attached
        // until the policy below succeeds, so the lease is cleared here: a
        // cancelled re-open must not leave the old fresh timestamp covering
        // an unconfirmed policy.
        yoloMode = yolo
        this.permissionModeWire = permissionModeWire
        workspacePath = path
        workspaceDataDir = dataDir
        val id = ws.id.ifBlank { requestedId }
        // Clear the old lease BEFORE claiming the new id. The reverse order
        // leaves a window where a concurrent reader pairs the NEW id with the
        // OLD (still-current) lease and hands out an unconfirmed workspace.
        workspaceLease = null
        workspaceId = id

        // ALWAYS applied, in both directions.
        //
        // The create-time yolo flag is ignored when the workspace already exists
        // (first-wins), so sending skip=true only on auto-approve left every
        // previously-created workspace permanently in auto-approve: a user who
        // switched to ASK would still get silent approvals with no way to tell.
        // Explicitly sending false is what makes the setting reversible.
        //
        // A7/A7b (2026-11-23): this is a HARD PREREQUISITE, not a logged
        // best-effort. A rejected policy throws [PermissionPolicyException],
        // flushes the id, and skips `agent/init` below - the app never runs an
        // agent whose effective mode it cannot trust.
        try {
            applyPermissionPolicy(id, yolo, permissionModeWire)
        } catch (c: CancellationException) {
            // Cancellation is not a policy result: abort without leaving a
            // workspace claim that a later operation could mistake for an
            // attached, policy-confirmed workspace.
            workspaceId = null
            workspaceLease = null
            throw c
        }

        // The lease is the ready marker. Set it ONLY after the policy is in
        // force: a fresh lease recorded before the apply would let a later
        // non-forced reattach short-circuit and skip the retry. The token keeps
        // the PRE-POST run stamp, so a restart during the apply leaves a lease
        // that already reads as stale instead of blessing the new run.
        if (workspaceId == id) {
            workspaceLease = WorkspaceLeaseToken(
                engine = mintedAt,
                attachedAtMs = System.currentTimeMillis(),
            )
        }

        // The coordinator must exist before a prompt is accepted, otherwise
        // POST .../agent returns 400 "agent coordinator not initialized".
        // Idempotent, so calling it on every attach is safe.
        //
        // The failure is logged, not just swallowed into lastInitError: this
        // exact call failing on 2026-10-27 (stale opencode-zen model slots
        // left by an older provider config) produced no visible trace for the
        // whole session until a send surfaced "large model provider not
        // configured" minutes later.
        val ready = runCatchingNonCancellation { api.initAgent(id, interactive = true) }
            .onFailure {
                lastInitError = it.message
                AppLog.w("WorkspaceManager", "agent/init failed on open(): ${it.message?.take(160)}")
            }
            .isSuccess

        return ws.copy(id = id)
    }

    /**
     * Applies the requested policy and FAILS CLOSED (A7/A7b).
     *
     * The old code logged a failure and continued into `agent/init`, so the UI
     * could say ASK while the engine kept an earlier auto-approve policy. A
     * rejection now flushes the workspace id (so a later `newSession()`/send()
     * cannot use the half-configured workspace) and throws
     * [PermissionPolicyException]; the caller surfaces the named mode.
     *
     * `runCatchingNonCancellation`, not plain runCatching: a cancelled caller
     * must abort, not be converted into a policy failure.
     */
    private suspend fun applyPermissionPolicy(id: String, yolo: Boolean, wire: String?) {
        val modeLabel = wire ?: "skip=$yolo"
        val result = if (wire == null) {
            runCatchingNonCancellation { api.skipPermissions(id, yolo) }
        } else {
            runCatchingNonCancellation { api.setPermissionMode(id, wire) }
        }
        val failure = result.exceptionOrNull() ?: return
        workspaceId = null
        workspaceLease = null
        AppLog.w(
            "WorkspaceManager",
            "permission policy apply failed ($modeLabel): ${failure.message?.take(160)}"
        )
        throw PermissionPolicyException(modeLabel, failure)
    }

    /**
     * Re-attaches if the cached workspace may have been reaped.
     *
     * MUST be called immediately before any operation that addresses a workspace
     * by id. Returns true when the caller may proceed, false when the workspace
     * could not be re-acquired (in which case the caller must surface an error
     * rather than send into a dead id).
     *
     * The freshness fast path is evaluated under the SAME per-path mutex as
     * [open]. A concurrent open can therefore not be bypassed by an old lease:
     * while that open is still in `createWorkspace` (before it clears the
     * lease), this call waits at the mutex; afterwards it either accepts the
     * newly applied mode or re-opens. It calls [openLocked] rather than [open]
     * to avoid recursively acquiring the non-reentrant mutex.
     */
    suspend fun reattachIfStale(
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false
    ): Boolean {
        // P1-11 isolation: freshness AND the full `(instance, run)` token must
        // both hold. liveIdOrNull() also flushes a dead id on a token
        // mismatch, which forces the re-POST below even when the lease is
        // seconds old: an id attached right before a restart IS "fresh" and
        // IS dead.
        //
        // Both the fast path and the reopen are under the per-path lock: the
        // fast path must not observe a lease that a concurrent open is about
        // to replace (openLocked clears it only after createWorkspace returns).
        val path = workspacePath ?: return false
        val dir = workspaceDataDir ?: return false
        return openLock(path).withLock {
            val clock = engineGeneration ?: return@withLock false
            val current = clock.current()
            if (!force &&
                WorkspaceLease.isUsable(workspaceLease, current, nowMs) &&
                liveIdOrNull() != null
            ) {
                true
            } else {
                // Reuse the mode this workspace was opened with. `?: false` so
                // an unopened workspace fails SAFE to asking rather than to
                // auto-approve. runCatchingNonCancellation: a cancelled caller
                // must NOT be recorded as "reattach failed" and retried after
                // the coroutine was already told to stop.
                runCatchingNonCancellation {
                    openLocked(path, dir, yoloMode ?: false, permissionModeWire)
                }.isSuccess
            }
        }
    }

    @Volatile
    var lastInitError: String? = null
        private set

    /**
     * Creates a session. Surfaces the failure rather than swallowing it - a
     * silent null previously looked like "no reply from the model" when the
     * real cause was a stale workspace after an engine restart.
     */
    suspend fun newSession(title: String): Session {
        val id = "ses_" + UUID.randomUUID().toString().replace("-", "").take(20)
        // Live id (through the generation flush), not the raw field: a
        // session created against an id from a PREVIOUS engine run would
        // 404 the same way a send would.
        val wsId = liveIdOrNull()
            ?: throw IllegalStateException("no workspace attached - call open() first")
        return api.createSession(wsId, CreateSessionRequest(id = id, title = title))
    }

    fun forget() {
        workspaceId = null
        workspaceLease = null
    }
}