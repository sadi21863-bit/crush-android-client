# ChatViewModel maintenance risk

**Assessment only — no code changed.** Measured at HEAD `5209188`, 2026-12-13.

`app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewModel.kt` is the
largest Kotlin source file in the repository and the single owner of chat
behaviour that spans engine lifecycle, streaming, persistence and UI projection.

## Measurement

| Metric | Value |
|---|---:|
| File lines | **4,349** total (4,174 non-blank) |
| Member functions | **53** — 23 public (22 actions + the `onCleared` override), 30 private |
| Public state flows | 3 (`state`, `surfaceLabel`, `hostState`) |
| Top-level helpers in the same file | 10 functions + 3 data classes (`ChatMessage`, `PendingQuestion`, `ChatUiState`) |
| Imports | 75 |
| `container.` references | 89 |
| `_state.update { … }` calls | 65 |
| `viewModelScope.launch` calls | 18 |
| `AppLog` calls | 104 |
| `runCatching` uses | 56 |

Three functions hold a third of the file:

| Function | Lines | Share of file |
|---|---:|---:|
| `doBootstrap` | 547 | 12.6% |
| `streamSend` | 448 | 10.3% |
| `awaitStream` | 431 | 9.9% |
| **Subtotal** | **1,426** | **32.8%** |

For comparison, the next-largest file in the `chat` package is
`ChatContent.kt` at 1,844 lines; the whole `docs/` Markdown set is 35,735 lines,
so this one Kotlin file is 12% of all project Markdown.

## Current responsibilities, grouped

Line numbers are the declaration lines at HEAD.

### 1. Engine lifecycle and bootstrap (the critical path)

`startEngine` (573), `bindEngine` (1088), `bindProject` (1148),
`onLockStateChanged` (1234), `onKeyAvailable` (1031), `bootstrap` (1247),
`doBootstrap` (1280–1826), `applyPendingProviderIfIdle` (877),
plus `crushApi`, `workspacePathFor`, `engineStateDirFor` and
`engineSupervisorFor`.

`doBootstrap` runs a four-step order that is load-bearing:

1. claim the workspace before slow model discovery (the ~30 s reap),
2. discover a callable model from the selected provider's live catalogue,
3. re-verify/apply the workspace (it may have expired during probing),
4. resume the last real session or mint one.

It also injects the provider key, runs early `agent/init` when a model is
already selected, handles permission-wire families, engine generations,
liveness-budget refusal, lock state and the B2 key-retry coupling.

### 2. Run execution and SSE streaming

`send` (2852–3014), `streamSend` (3015–3462), `awaitStream` (3601–4031),
`attachEventStream` (1827), `updateStreaming` (4049), `updateAssistant` (4258),
`appendReportRow` (4068), `scheduleLateReportRefresh` (4112),
`stopStreaming` (4182), `finalizeStoppedRun` (4232), `awaitServerCancel` (4032),
`onCleared` (1973), and the `activeRun` / `RunHandle` ownership.

This block owns prompt POST, re-attach, the long SSE read, permission/question
parking, tool-row completion, finish/error interpretation, persistence of
terminal state, stop/cancel, timeouts and the late-report refresh.

### 3. Transcript projection

Top-level `replayRow` (99), `mergeReplay` (146), `liveRowsForOpenSession` (166),
`lateReportRefreshDue` (191), `turnDenialNote` (250), `denialNoteText` (258),
`appendDenialNote` (271); plus `ChatMessage` (283) and `updateAssistant`.

This is already partly extracted and unit-tested, but it lives in the same file
as the mutable ViewModel and cannot be reused without dragging the whole class
in as a dependency of the file.

### 4. Permissions and questions

`resolvePermission` (2668), `resolveQuestion` (2725), `submitQuestion` (2782),
`claimQuestionOperation` (660), `questionMatches` (655), `PendingQuestion` (332)
and `QuestionOperationController` (a separate 102-line class with a 287-line
test).

Most of the wire/parse logic is already out (`QuestionBatchParser`,
`QuestionAnswerBuilder`, `QuestionOperationController`); what remains in the
ViewModel is state glue and retry/cancel sequencing.

### 5. Sessions

`loadSessions` (2313), `openSession` (2363), `startChatSession` (2473),
`newThread` (2512), `deleteSession` (2574), `findSessionToResume` (1993),
`reportCurrentSession` (1924), `consumesPendingNewChat` (4347), plus
`sessionId`, `sessionViewEpoch`, `pendingNewChatKey`, `existingSessionWorkspace`.

Session identity is not local state: it must be reported to the engine before a
permission ask can find the client, it survives workspace re-attach, and it is
invalidated by project/binding switches.

### 6. Models and providers

`loadModels` (2020), `setProvider` (2151), `setModel` (2207),
`observeProviderChanges` (1050), `applyPendingProviderIfIdle` (877),
`currentPersistedProvider` (2101), `currentProviderId` (2120), `modelSelection`.

This overlaps `doBootstrap` STEP 2 and the provider-switch-deferred policy. A
model probe can start, be overtaken by a provider switch, and must not write
into the new binding.

### 7. File-change capture

`workspaceRoot` (3463), `collectFileChanges` (3494),
`recordUnmeasuredTurn` (3548), `runFileRoot`, `turnStartedAtMs`, `fileChanges`.

The root is frozen at `streamSend` entry so a project switch mid-turn cannot
make the capture measure a different folder. A failure must leave
`fileChanges = null`, never fabricate a one-sided diff.

### 8. Host state and action dispatch

`dispatch` (761), `hostState` (694), `surfaceLabel` (672), `state` (617), with
`ChatAction` / `ChatHostEffect` / `ChatHostInputs` in separate files.

This is the ViewModel's actual public contract and should stay where it is.

## Why this is risky now

1. **Ordering invariants are implicit.** Workspace-before-probe, report-session-
   before-ask, freeze-run-identity-before-POST, and generation-change-means-
   rebind are all comments and call order, not types. Splitting functions can
   reorder them silently.
2. **One mutable state machine, many writers.** 65 `_state.update` calls across
   53 functions; `wsId`, `sessionId`, `instanceKey`, `port`, `activeRun`,
   `runFileRoot` and `turnStartedAtMs` are mutable fields read from several
   coroutines. A collaborator with its own copy of any of these creates two
   truths.
3. **The file is under-tested at the integration level.** The pure helpers are
   pinned (`ChatStateMergeTest`, `NewChatBootstrapTest`, `ChatHostCallbackTest`,
   `SessionContinuityTest`, `ProviderSwitchPolicyTest`,
   `QuestionOperationControllerTest`), but `send`, `doBootstrap` and
   `awaitStream` have no automated end-to-end coverage; their real proof is the
   device matrix. Refactoring them without characterization tests is how the
   P4 epoch-starvation defect class returns.
4. **Cancellation is cross-cutting.** `RunHandle`, preflight lazy start,
   `sessionViewEpoch`, `awaitServerCancel`, `stopStreaming` and
   `finalizeStoppedRun` share one invariant: a Stop before POST must suppress
   the POST, not cancel the previous run. Moving any one piece without the
   others risks duplicate work or a phantom cancel.
5. **It is a merge-conflict magnet.** Any UI, execution, provider or project
   change tends to touch this file; 75 imports and 89 container references make
   it the gravity well of the app.

## Natural seams

| Seam | Current code | Cohesion | Extraction difficulty |
|---|---|---|---|
| Transcript projection | top-level helpers + `ChatMessage` | High — pure data in/out | Low |
| File-change projection | `collectFileChanges`, `recordUnmeasuredTurn`, `workspaceRoot` | High — one measurement pipeline | Low/medium |
| Session controller | load/open/new/delete/resume/report | Medium — shares binding identity | Medium |
| Model/provider coordinator | `loadModels`, `setModel`, `setProvider`, probe policy | Medium — overlaps bootstrap | Medium |
| Bootstrap coordinator | `doBootstrap` + binding/start/generation | Medium — order is the contract | High |
| Run streamer | `send`/`streamSend`/`awaitStream`/stop | Medium — one run, many side effects | High |

## Proposed extraction order

Do these one at a time, each behind its own gate and device pass. Do not combine
steps.

### Step 1 — Move transcript projection out (mechanical)

- **What:** move the 7 top-level projection helpers and `ChatMessage` /
  `PendingQuestion` into `ChatTranscript.kt` / `ChatMessage.kt`; keep the same
  package so imports do not churn.
- **Risk:** **low** — pure functions, already covered by
  `ChatStateMergeTest`, `ChatDenialNoteTest`, `LateReportRefreshTest`.
- **Benefit:** removes ~300 lines and the data classes from the ViewModel file;
  makes projection reusable by Review/other surfaces.
- **Gate:** byte-identical behavior; existing tests only.

### Step 2 — Extract file-change projection

- **What:** a per-run `FileChangeProjector` that takes the frozen root, the
  pre-turn snapshot, `RunIdentity` and a callback for `ChatUiState.fileChanges`.
  It must preserve "failure leaves null, never fabricates".
- **Risk:** **low/medium** — it writes one state field and reads container
  project state; no permission/stream ordering.
- **Benefit:** removes ~150 lines and the `runFileRoot` / `turnStartedAtMs`
  frozen-lifecycle from the ViewModel; directly testable on a temp filesystem.
- **Gate:** existing `FileChangeCollectorTest` + `FileReverterTest`; add a
  mid-turn project-switch test.

### Step 3 — Extract the session controller

- **What:** `ChatSessionController` owning list/open/new/delete/resume/report,
  constructed per ViewModel with the bound instance's `CrushSession` /
  `WorkspaceManager` supplier.
- **Risk:** **medium** — session reporting must still happen before a
  permission ask; the `pendingNewChatKey` one-shot and `sessionViewEpoch` stale
  drop must move together or stay in the ViewModel with a narrow interface.
- **Benefit:** isolates the engine's session-not-found/re-attach rules; shrinks
  `openSession`, `deleteSession` and `findSessionToResume`.
- **Gate:** `SessionContinuityTest`, `NewChatBootstrapTest`,
  `ChatSessionTranscriptGuardTest`; a device turn after project switch.

### Step 4 — Extract the bootstrap/engine-binding coordinator

- **What:** a `ChatBootstrap` that takes ports for the workspace manager, model
  catalogue, key session, provider catalog and a `BootstrapSink` for state. It
  returns an outcome (`Ready`, `KeyBlocked`, `ProviderUnavailable`,
  `PolicyRejected`, `Refused`) instead of mutating seven fields directly.
- **Risk:** **high** — this is the ordering-critical path; a wrong split
  re-creates the workspace-reap, wrong-provider, or generation-rebind bugs.
- **Benefit:** highest structural win: `doBootstrap` is 547 lines and the
  hardest code to review. An outcome type makes every failure branch visible.
- **Gate:** `BootstrapOrderTest`, `WorkspacePermissionPolicyTest`,
  `OnboardingProviderPersistTest`, `EngineRebind` tests, plus a device pass for
  fresh install, provider switch and project open.

### Step 5 — Extract the run streamer (last)

- **What:** a `RunStreamer` owning `send` preflight → POST → `awaitStream` →
  terminal persistence, with the ViewModel supplying the state sink and the
  current permission/question handlers. `RunHandle` remains the single run
  identity.
- **Risk:** **highest** — cancellation, permission parking, question batches,
  tool completion, finish errors, duplicate suppression and late reports all
  meet here; the device matrix is the only current proof.
- **Benefit:** highest testability win: the 879-line stream pair becomes a
  class that can be driven with a fake SSE source and a fake clock.
- **Gate:** characterization tests first (record frame sequences from
  `StreamMessageTest` fixtures), then the six-cell P4 matrix and a normal turn
  on API 29.

### Leave alone

- **Model/provider probing** can move with Step 4 if it falls out naturally;
  do not do it as a standalone step first, because it shares the bootstrap
  order and the provider-switch-deferred policy.
- **Permissions/questions glue** is already mostly extracted; the remaining
  ViewModel code is sequencing, not parsing. Further extraction has low benefit
  and touches the security path.

## What must NOT be extracted

These are container-owned lifecycle facts or single-owner invariants. Moving
them into a helper creates a second source of truth.

1. **Binding and runtime ownership.** `AppContainer.activeProjectRef`,
   `activeInstanceKey`, `bindingSnapshot`, `engineStateForKey`, `runtimeFor`,
   the per-project `EngineSupervisor`, engine start/stop and the two-engine
   liveness budget. The ViewModel mirrors `instanceKey` only to survive process
   death; the container remains authoritative.
2. **Lock/auth state.** `LockState`, `KeySession`, `keyAvailable` and the
   `MainActivity` gate. `onLockStateChanged` is an input to chat, never a chat
   responsibility.
3. **The ViewModel lifecycle itself.** `viewModelScope`, `onCleared`, and the
   cancellation of in-flight bootstrap/stream jobs. Extracted collaborators
   must be per-ViewModel and cancelled with it; none may outlive the ViewModel
   or capture an Activity.
4. **`ChatUiState` as the single state truth.** No collaborator may keep its own
   mutable copy of `messages`, `fileChanges`, `pendingPermission`,
   `pendingQuestion` or `activeSessionId`. Pass immutable snapshots and return
   deltas; keep all `_state.update` calls in one owner.
5. **`activeRun` / `RunHandle` single ownership.** Stop/abandon/cancel
   serialization depends on one object knowing the current run. Do not split
   "the run" between the ViewModel and a streamer with two mutable references.
6. **Binding identity and generation checks.** `instanceKey`, `bindGeneration`,
   `sessionViewEpoch`, `bootstrapping` and the `pendingNewChatKey` one-shot are
   concurrency guards. They may be passed as values, but the decision to
   invalidate/re-bootstrap must stay in one place.
7. **The B2 key-retry coupling.** `keyBlocked` + `onKeyAvailable()` exists
   because bootstrap only re-runs on engine-state change. Moving it without
   preserving that retry trigger reintroduces the "unlock did not recover" bug.
8. **Security decisions.** Permission allow/deny mapping, question release and
   the fail-closed defaults belong to the ViewModel/controller layer, not to a
   generic streaming helper.

## Recommendation

The file is large but not uniformly risky. Extract in the order above, starting
with the pure projection and file-change seams, and stop before the streamer
unless there is a concrete reason to touch it. The bootstrap and streamer
extractions should be gated by characterization tests captured from the current
device-proven behaviour, not by a hope that "the tests will catch it" — the
current suite does not exercise `send`, `doBootstrap` or `awaitStream` end to
end.

A useful trigger rule: **do the extraction when you are already changing that
area for a product reason**, not as a standalone refactor. Each step should be
one commit, one gate, and one device pass; a big-bang split of this file would
be the highest-risk change in the repository.
