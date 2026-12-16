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
  real-engine navigation matrix remains a device gate row.)
- `AppContainerChatControllerStoreTest`: per-instance reuse, legacy/project
  isolation, explicit release only.
- `RoutingSheetsTest`/`ShellNavigationTest` unchanged pass.

## 4. Residual limits / remaining validation

- **Rotation/activity recreation** is covered by controller staying in the
  container (host test under Robolectric; device rotation with a live run not
  repeated this pass).
- **Background/foreground** continues through the existing FGS
  `BackgroundRunKeeper`; its lease-count path is unchanged.
- **Process death** is separate: controllers disappear with the process; durable
  run rows reconcile fail-closed to UNKNOWN (existing P4 evidence + new
  CANCELLING-row test).
- **Real-engine navigation matrix on hardware** (Code -> Chat -> Settings ->
  Code with an actual 2+ minute tool) remains to run on the API 29 Redmi before
  claiming DEVICE-VERIFIED for this specific path.
- Multi-step assistant text accumulation (new engine assistant message per
  step replacing the single bubble's prose) remains a documented residual, not
  part of ownership.
