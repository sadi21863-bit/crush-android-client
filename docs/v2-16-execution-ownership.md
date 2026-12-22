# V2.16 execution ownership & navigation interruption (2026-12-16)

**Baseline:** `v2-16-planning-baseline` @ `0bbafee`. **Scope:** Priority 2 —
diagnose the reported interruption when leaving Crush Code, then move run
ownership out of navigation entries without creating a second execution system.

## 1. Root cause (source-level)

1. **The run lived in a screen ViewModel.** `ChatScreen` used
   `viewModel(factory = ChatViewModel.Factory(...))` scoped to the `chat`
   NavBackStackEntry. `ChatViewModel.send()` started the preflight and stream
   coroutines in `viewModelScope`, and `ChatViewModel` held the only `activeRun`
   `RunHandle`. `onCleared()` then called
   `container.runLeases.abandonOnDetach(activeRun.lease)` and nulled `activeRun`.
2. **Navigation can destroy that entry even during a live run.** Opening a
   project row from the Projects surface uses
   `navigate(chat) { popUpTo(chat) { inclusive = true } }` (`NavGraph.kt:96-105`).
   That pops the previous `chat` entry and clears its `ViewModelStore`.
   `Crush Code` tab itself pushes Projects above chat; selecting a row then
   clears the old chat entry. Primary-destination detours to Settings/Chat use
   `popUpTo(chat) { inclusive = false; saveState = true }`, which preserves the
   entry, but a `Projects -> row` round trip does not.
3. **What the clear did.** Clearing the ViewModel cancelled `viewModelScope`
   (cancelling the live stream collection), ran `onCleared()` which recorded the
   still-RUNNING lease as `CANCELLATION_UNKNOWN` and quarantined its session,
   and discarded the only handle that could stop or observe the run. The
   engine process could keep executing, unobserved and unowned — the observed
   "active coding task interrupted" state (and an honesty defect: a live run
   marked unknown/abandoned without proof).
4. **Secondary UI loss on preserved detours.** Even when the entry was kept
   (Code -> Settings -> Code), `ChatScreen`'s
   `LaunchedEffect(activeInstanceKey) { showList = true }` reset the view to
   the session list on re-entry, hiding the active conversation; repeated
   re-entry also re-ran observer launches and could re-register the long-lived
   reader while its registration had been revoked by a switch-away.
5. **The chat switch veto was not a substitute.** `MainActivity.onSelectChat`
   originally refused the Chat tab while `engineRunInFlightFor == key`; that
   protected the old lifecycle but also blocked the required Code → Chat
   navigation. **Follow-up 2026-12-16:** with controller ownership now
   container-scoped and `applyBinding` keeping an in-flight engine alive plus
   deferring connection revocation, that veto was removed. Switching to Chat
   during a project run is allowed and leaves the project controller/run/lease
   untouched; only an unresolved cancellation still refuses the binding switch
   fail-closed. `ChatControllerNavigationTest` already exercises the allowed
   switch through the real shell.

## 2. Fix (application-scoped ownership)

Execution ownership moves to one **container-owned controller per engine
instance**, not per navigation entry:

- `AppContainer.chatControllers: ConcurrentHashMap<String, ViewModelStore>`
  and `chatControllerFor(instanceKey)` create/reuse one `ChatViewModel` per
  instance key (`""` legacy, `chat` pool, `p<uuid8>` project). `ViewModelStore`
  is cleared only by explicit `releaseChatController(key)` (when an idle project
  is forgotten) or `AppContainer.shutdown()`. `ChatScreen` now obtains the
  controller from the container keyed by `activeInstanceKey`; it no longer
  uses navigation-entry `viewModel()`.
- `ChatViewModel` captures its `boundInstanceKey` and `boundProject` at
  construction and refuses `bindProject()` calls naming a different binding.
  Per-instance controllers can therefore continue a project run while another
  project/binding is on screen, without `workspaceRoot()`, `workspacePathFor()`
  or `projectId` re-targeting to the newly visible project.
- `onCleared()` no longer abandons a lease. A controller is cleared only when
  its project instance is explicitly released (idle) or the process shuts down;
  the lease is settled by the registry (`cancel`, `run_complete`,
  `onEngineStopped`). Screen navigation never invokes `onCleared`.
- `ChatScreen` keeps `showList` keyed to the active instance and initialises
  it from whether the instance holds an active lease, so returning to/open a
  project with a live run lands on the running conversation, not the list.
  Observer Launches are keyed by the controller; the provider/reasoning
  collectors are one-shot per controller; `ensureEventStreamAttached()` re-arms
  the process-owned event reader if a previous switch-away revocation stopped
  it, without touching runs or leases.
- No second execution system was added: the existing container authorities
  remain `RunLeaseRegistry` (lease/cancel/quarantine), `ExecutionController`
  (state), `ExecutionEventAdapter` (transport/declarations/durable feed),
  `ExecutionStore` (Room), and `BackgroundRunKeeper` (FGS liveness host).
- `ExecutionStore`/`RunLeaseRegistry` also gained durable cancellation
  transitions (see `docs/evidence/2026-12-16-v216-audit/REPORT.md` §1 Gate B
  and §7).

## 3. Regression tests

- `app/src/test/java/com/crush/mobile/di/ChatControllerNavigationTest.kt`
  (`ChatControllerNavigationTest`): drives the real `CrushShell`/`NavHost` and
  real container lease with a deferred long-lived run coroutine owned by the
  controller's `viewModelScope`; asserts Code -> Chat -> Settings -> Projects ->
  open project -> Code keeps the same controller, same run/lease, no cancel or
  duplicate, progress emitted while hidden is present on return, and the final
  result lands with the lease released and no stop notice. (Engine binary cannot
  execute on Robolectric, so the run body is a deterministic deferred task; the
  real-engine navigation row is device-verified on API 29 — see below and
  `docs/evidence/2026-12-17-device-nav-continuity/`.)
- `AppContainerChatControllerStoreTest`: per-instance reuse, legacy/project
  isolation, explicit release only.
- `RoutingSheetsTest`/`ShellNavigationTest` unchanged pass.
- **2026-12-17 live reattach/reclaim regression (`ConnectionRegistryTest`
  +2, `ExecutionEventAdapterTest` +3):** a 130 s device navigation run found
  that returning to a project could treat a stale registry entry as an engine
  invalidation (`adapter.close`) and turn a real completion into durable
  `UNKNOWN / recovery:replay_stale`. `ConnectionRegistry.attach` now cancels
  its own pending deferred revocation when the same registration is reclaimed;
  `ExecutionEventAdapter.attach` reuses a current same-socket reader and
  reclaims registry ownership without firing `EngineInvalidationProbe`, while
  a stale-epoch replacement retires old declarations without a new probe;
  `ChatViewModel.attachEventStream` reclaims instead of closing. Device
  rerun (API 29, same 130 s navigation task) is **PASS**:
  `phase=COMPLETED / confirmed_completion`, zero `adapter.close`/invalidated
  lines, proof `LONG_NAV_DONE2` (evidence
  `docs/evidence/2026-12-17-device-nav-long-run/`).

## 4. 2026-12-21 hardening follow-up — overlapping instances

While auditing release readiness, a second ownership guard was found to rely on
the legacy **single-key** `engineRunInFlightFor` marker while the product allows
two engine instances to have runs in flight during a Code ↔ Chat switch:

- Start a project run A (`engineRunInFlightFor = pA`).
- Switch to Chat; send a Chat run (`engineRunInFlightFor = ""`).
- When the Chat run ends, the old single-key marker becomes null even though
  project run A is still RUNNING.
- Switching away from project A then sees `engineRunInFlightFor != pA` and
  stops A's engine, releasing its lease; `ProjectsViewModel.removeProject` had
  the same single-marker check and could then delete/release an active project.
  Deferred connection revocation also flushed only for the single marker, not
  for every key whose hold ended.

**Fix:** keyed guards now use `AppContainer.isRunInFlight(instanceKey)` over the
authoritative `runInFlight: StateFlow<Set<String>>`:

- `applyBinding` stops an outgoing project engine and revokes its connection
  only when **that key** has no run in flight.
- `setEngineHold` flushes the deferred connection revocation for the key whose
  hold actually ended, and keeps the legacy projection pointing at a remaining
  held key (or null).
- `releaseChatController` refuses to clear a controller while its lease is held
  or its key is in flight.
- `forgetProjectEngine` returns `Boolean` and refuses while the key has an
  active/unresolved run; `ProjectsViewModel.removeProject` aborts before
  removing the row or deleting engine state when that refusal occurs.
- `ChatViewModel.attachEventStream` passes the keyed predicate to the
  connection registry.
- Regression pins in `AppContainerRunLeaseGuardTest`: overlapping project +
  Chat runs survive a finish/switch sequence with lease, engine and controller
  intact; forgetting the project with an active run is refused even while the
  other instance's run has replaced the legacy marker. Existing single-key
  navigation tests continue to pass.

**Verification (2026-12-21):** targeted local test run
(`AppContainerRunLeaseGuardTest` + `ChatControllerNavigationTest`) passed
**8/8 and 1/1** (`BUILD SUCCESSFUL in 15m 4s`; raw log/XML in
`docs/evidence/2026-12-21-release-hardening/`). Full four-task gate in branch CI
run **`50849389449` SUCCESS on `6ab7093`** (4m48s; engine-inclusive APK
102,867,470 bytes sha256 `40b0367a...c343`). Production files touched only the
keyed guards; see `docs/v2-16-release-readiness-2026-12-21.md` for the release
verdict and risk register.

## 5. Residual limits / remaining validation

- **Rotation/activity recreation** is covered by controller staying in the
  container (host test under Robolectric; on API 29 device, a live
  CANCELLING-state recreation was exercised in the 2026-12-15 seam rows and
  the 2026-12-17 navigation rows return to a live task without losing it;
  rotation with a live run was not repeated this pass).
- **Background/foreground** continues through the existing FGS
  `BackgroundRunKeeper`; its lease-count path is unchanged.
- **Process death** is separate: controllers disappear with the process; durable
  run rows reconcile fail-closed to UNKNOWN (existing P4 evidence + new
  CANCELLING-row test).
- **Real-engine navigation on hardware** is now **device-verified on API 29**
  (`bbf8ca69`, 2026-12-17): the 12 s row (same-day, commit `21eda1b`) passed
  end-to-end; a 130 s row exposed and then re-verified the deferred-revocation
  / reattach-reclaim fix (`phase=COMPLETED / confirmed_completion`, no
  invalidation, `LONG_NAV_DONE2` written and displayed). The 20-minute task,
  ASK-mode prompt parking, and API 33/35 device rows remain separate
  unverified rows; see `docs/evidence/2026-12-17-device-nav-long-run/`.
- Multi-step assistant text accumulation (new engine assistant message per
  step replacing the single bubble's prose) remains a documented residual, not
  part of ownership.
