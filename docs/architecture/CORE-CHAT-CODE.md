# Core / Chat / Code architecture

**Status:** implemented on branch `chatviewmodel-split` (2026-12-22). JVM-verified
only — see [MIGRATION-STATUS.md](MIGRATION-STATUS.md) for the evidence table and
the honest device-validation gap.

**Scope:** enforce the dependency direction **APP → CHAT / CODE → CORE** in code
and documentation, introduce a real Code feature, and keep execution ownership
application-scoped. This is a structural refactor; it adds no product features and
does not rewrite the V2.16 execution system.

---

## 1. Dependency direction

```text
                 ┌─────────────────────────────────────────────┐
                 │                    APP                      │
                 │ MainActivity · CrushMobileApp · di          │
                 │ ui.navigation · service (FGS host)          │
                 │ onboarding · settings · diagnostics · lock  │
                 └───────────────┬───────────────┬─────────────┘
                                 │               │
                    implements   │               │   implements
                    ports        ▼               ▼   ports
                 ┌───────────────────┐   ┌───────────────────┐
                 │       CHAT        │   │       CODE        │
                 │ feature.chat      │   │ feature.code      │
                 │ ui.screens.chat   │   │ Projects + Review │
                 └─────────┬─────────┘   └─────────┬─────────┘
                           │                       │
                           └───────────┬───────────┘
                                       ▼
                 ┌─────────────────────────────────────────────┐
                 │                    CORE                     │
                 │ core.binding · core.debug · data.*          │
                 │ domain.* · engine · execution · project     │
                 │ util · ui.components · ui.theme · ui.blocks │
                 └─────────────────────────────────────────────┘
```

Rules (enforced by `ArchitectureBoundaryTest`):

| Rule | Meaning |
|---|---|
| `APP → CHAT`, `APP → CODE`, `APP → CORE` | The composition root wires features; features never reach back into the shell. |
| `CHAT → CORE` | Chat may use engine/data/execution/shared UI types, never the composition root or the Code feature. |
| `CODE → CORE` | Code may use project/review/trust data and shared UI, never Chat or the composition root. |
| `CHAT ↛ CODE`, `CODE ↛ CHAT` | The two features are independent siblings. |
| `CORE ↛ APP / CHAT / CODE` | Core knows nothing about the application shell or any feature. |
| Features construct no execution authority | `RunLeaseRegistry`, `ExecutionController`, `ExecutionEventAdapter`, `ExecutionStore`, `ExecutionReconciler`, `BackgroundRunKeeper`, `ConfirmedEventBuffer`, engines, project store/trust/review history are created only by `AppContainer`. |

The full edge matrix, measured import graph and enforcement details are in
[DEPENDENCY-GRAPH.md](DEPENDENCY-GRAPH.md).

---

## 2. Layer responsibility map

| Layer | Packages | Owns | Must not own |
|---|---|---|---|
| **APP** | root (`MainActivity`, `CrushMobileApp`), `di`, `ui.navigation`, `service`, `ui` root (`AppLockPolicy`, `LaunchRouteState`, `StartRoute`), `ui.screens.onboarding`, `ui.screens.settings`, `ui.screens.diagnostics`, `ui.screens.lock`, debug source set | Process/activity lifecycle, composition root, port implementations, navigation graph, lock gate, background-service host, diagnostics, onboarding/settings, debug fault bridge | Feature UI state machines, engine tool policy, execution state transitions |
| **CHAT** | `feature.chat` (ports), `ui.screens.chat` (host, controller, collaborators) | Conversation host/controller, transcript projection, run-stream interpretation, file-change measurement, session continuity, catalogue filter, question/permission UI glue, chat conversation-only auto-deny | Engine spawn/config, run leases, durable execution state, process ownership, Code/Projects/Review |
| **CODE** | `feature.code` (`CodeRuntimePort`, Projects, Review) | Project registry/import/trust/remove UX, project home and open action, per-turn Review surface and revert action | Chat state, run leases, execution stores, engine config injection, conversation-only policy |
| **CORE** | `core.binding`, `core.debug`, `data.api`, `data.crush`, `data.local`, `data.project`, `data.repository`, `domain.file`, `domain.model`, `domain.provider`, `engine`, `execution`, `project`, `util`, `ui.components`, `ui.theme`, `ui.blocks` | Engine protocol/process/supervisor/proxy, engine config injection, execution model/lease/controller/adapter/store/reconciler/wait policy, project persistence/trust, review history, shared domain models, shared UI kit, logging | Anything feature-specific or shell-specific |

---

## 3. Execution ownership (unchanged, app-scoped)

The refactor moves **dependencies**, not ownership. All execution authorities
remain constructed, owned and shut down by the single process-scoped
`AppContainer` (`app/src/main/java/com/crush/mobile/di/AppContainer.kt`):

- `RunLeaseRegistry` — the run/cancel/quarantine authority (IDLE/RUNNING/
  CANCELLING/CANCELLED/CANCELLATION_UNKNOWN, option-(c) confirm-by-idle probe,
  fail-closed quarantine overflow).
- `ExecutionController`, `ExecutionEventAdapter`, `ExecutionStore`,
  `ExecutionReconciler`, `ConfirmedEventBuffer` — live execution state,
  transport/declarations/durable feed, Room persistence, fail-closed recovery.
- `EngineSupervisor` / `EngineInstanceRegistry` / `EngineRunGeneration` /
  `CrushEngine` / `EngineProxy` — per-instance engine lifecycle, generation
  clock, egress policy and chat tool-policy spawn gate.
- `chatControllers: ConcurrentHashMap<String, ViewModelStore>` — one
  container-owned `ChatViewModel` per engine instance (D7).
- `BackgroundRunKeeper` / `ExecutionForegroundService` — foreground-service
  liveness host (never the execution owner).

The UI observes and controls execution through two feature-owned ports:

### Chat ports (`feature/chat/ChatRuntimePort.kt`)

Split into cohesive roles, combined by `ChatRuntimePort`:

| Role | Surface |
|---|---|
| `ChatHostPort` | `activeInstanceKey`, `engineStateForActiveInstance`, `keyAvailable`, `chatControllerFor(instanceKey)`, `holdsActiveRun(instanceKey)` |
| `ChatEnginePort` | `activeBinding`, `activeProjectRef`, `bindingBlockedReason`, `bindingSnapshot`, `engineStateForKey`, `projectRefForInstance`, `instanceKeyFor`, `runtimeFor`, `requestEngineStart`, `engineGenerationOf`, `restoreLastBinding`, `setActiveProject`, `isRunInFlight` |
| `ChatExecutionPort` | `settingsRepository`, `keySession`, `recoveredAckStore`, `reviewHistory`, `connectionRegistry`, `executionStore`, `executionEventAdapter`, `executionController`, `runLeases`, `backgroundRunStopRequests`, `debugSessionListStallMs`, `replayConfirmedAfterAck` |

`AppContainer` implements `ChatRuntimePort`; `ChatViewModel(app, runtime,
instanceKey)` and `ChatViewModel.Factory(app, runtime, instanceKey)` accept the
port. `ChatScreen` takes only `ChatHostPort`. Tests that passed the container
keep compiling because the container implements the port.

### Code port (`feature/code/CodeRuntimePort.kt`)

Deliberately narrow and **does not expose `RunLeaseRegistry`**:

- `activeBinding`, `bindingBlockedReason`, `projectTrust`, `projectStore`,
  `reviewHistory`, `instanceKeyFor`, `isRunInFlight`,
  `hasUnresolvedCancellation`, `forgetProjectEngine`, `setActiveProject`,
  `clearPendingProjectTrust`.

Code only needs to know *whether* an instance has a run in flight or an
unresolved cancellation so it can refuse destructive actions fail-closed; the
lease registry itself stays inside the container.

### Preserved V2.16 hardening

No execution code was rewritten. The following remain in force and their tests
stay green: P1 generation isolation (`EngineRunGeneration` per instance, lease
tokens carry `(instance, run)`), P2 `RunLeaseRegistry` quarantine and keyed
`isRunInFlight` guards for overlapping runs, P3 frozen `RunIdentity` validation,
P4 cancellation-rethrow and fail-closed reconciliation, D7 container-owned
`ChatViewModel` per instance, option-(c) cancel confirmation, durable
CANCELLING/UNKNOWN transitions, container-owned run controller navigation.

`ChatViewModel` remains **one** ViewModel plus plain collaborators/pure modules —
never multiple ViewModels. The remaining split (bootstrap, `send`/`streamSend`,
permission/question glue) is deferred; see [§8](#8-limitations-and-non-goals).

---

## 4. Chat conversation-only policy vs Code

The policy is a **CORE engine-boundary** policy keyed to the chat engine pool; it
is not a Chat-feature implementation detail and Code never inherits it.

| Layer | Mechanism | Location |
|---|---|---|
| Engine config | `options.disabled_tools` deny list written pre-spawn and read back; any failure is fail-closed (`PolicyFailure` → spawn gate refuses) | `data/crush/EngineConfigInjector.kt` (`CHAT_DISABLED_TOOLS`, `injectChatToolPolicy`, `verifyChatPolicyOnDisk`, `ChatPolicyResult`) |
| Spawn gate | Policy injection runs only for the legacy (`""`) and dedicated chat pool (`EnginePaths.CHAT_INSTANCE_KEY`); project engines are untouched; failure decision refuses exec | `engine/CrushEngine.kt` |
| App-side defense | Chat auto-denies any permission frame that still reaches the chat pool (`resolvePermission(allow = false)`) and appends the one-per-turn transfer hint | `ui/screens/chat/ChatViewModel.kt` (S4 defense layer) |

Guards:

- `EngineConfigInjectorChatPolicyTest` (14 tests) pins injection, readback and
  fail-closed spawn decisions.
- `ArchitectureBoundaryTest` pins the deny list contents, the chat-keyed spawn
  gate, the app-side auto-deny, that features never reference the injector/deny
  list, and that `feature.code` contains no auto-deny/chat-pool policy copy.
- `ChatDenialNoteTest` pins the one-hint-per-turn UI behavior.

Code runs on project engine instances, receives normal ASK permission prompts,
and has no path to the Chat deny list. No Code file mentions
`EngineConfigInjector`, `disabled_tools`, `CHAT_INSTANCE_KEY` or
`resolvePermission(allow = false)`.

---

## 5. Sharing rules

1. **Shared model/UI used by more than one feature belongs in CORE**, never in a
   feature package.
2. **Feature-owned ports live in the feature package**; implementations live in
   APP (`AppContainer`). The feature defines the narrow interface it needs.
3. **No feature-to-feature imports.** If Chat and Code ever need common
   behavior, hoist a pure CORE type/function first.
4. **No feature construction of process-scoped authorities.** Receive them
   through the port.
5. **Keep package churn low:** Chat UI stays in `ui.screens.chat`; only
   genuinely shared or Code-owned code moved.

Types hoisted to CORE in this pass:

| Type | Was | Now |
|---|---|---|
| `EngineBinding`, `BindingSnapshot`, `EngineStateSample`, `EngineRuntime`, `bindingToToken`/token helpers | nested in `di.AppContainer` | `core/binding/EngineBinding.kt` |
| `ToolActivity` (+ parser helpers) | `ui/screens/chat/ToolActivity.kt` | `domain/model/ToolActivity.kt` |
| `FileDiffRow` | extracted from `ui/screens/chat/ChatFileChanges.kt` / chat UI | `ui/components/FileDiffRow.kt` |
| `CrushrcTrustDialog` | `ui/CrushrcTrustDialog.kt` | `ui/components/CrushrcTrustDialog.kt` |
| `RecoveredOutcome` projection (`toRecoveredOutcomes`) | `ui/screens/chat/ChatViewState.kt` | `execution/RecoveredOutcomeView.kt` |
| `FaultHooks` | `debug/FaultHooks.kt` | `core/debug/FaultHooks.kt` |

`core.binding` references CORE types from `data.crush`, `engine` and `project`;
`ui.components` references CORE types from `data.project` and `domain.file`.
Both stay inside CORE.

---

## 6. Before / after structure

### Before (baseline `v2-16-planning-baseline` @ `b5fa3a3`)

- `ChatScreen`, `ChatViewModel`, `ProjectsScreen`, `ProjectsViewModel`,
  `ReviewScreen` imported `di.AppContainer` / `CrushMobileApp` directly.
- Projects and Review lived under `ui/screens/projects` and `ui/screens/review`
  next to Chat, with no `feature.code` package.
- `AppContainer.kt` declared the binding/runtime/token types itself (nested
  `EngineBinding`/`EngineRuntime`, top-level `BindingSnapshot`/`EngineStateSample`,
  companion token helpers) and passed itself around as the de-facto service
  locator.
- `ToolActivity` lived in the Chat package even though domain models used it.
- `FileDiffRow` and `CrushrcTrustDialog` lived in the `ui` root.
- `FaultHooks` lived in the top-level `debug` package, pulling the debug seam
  into Chat's dependency surface.
- `RecoveredOutcome` presentation projection lived in Chat's view state even
  though execution owns recovered outcomes.

### After

- `feature.chat` defines `ChatRuntimePort` (host/engine/execution roles);
  `feature.code` defines `CodeRuntimePort`. Both are implemented by
  `AppContainer` and injected through `NavGraph` (`chatPort`, `codePort`).
- `feature.code` is a real feature package: `ProjectsScreen/Content/ViewModel/
  ViewState`, `ReviewScreen/Content/ViewState` (including `ReviewRoute`), plus
  `CodeRuntimePort`.
- Shared types are top-level in CORE (`core.binding`, `core.debug`,
  `domain.model`, `ui.components`, `execution`).
- `ArchitectureBoundaryTest` prevents the direction from regressing.

### Moved / extracted / replaced / deleted

| Kind | Item | From | To / Result |
|---|---|---|---|
| Moved | `ProjectsContent`, `ProjectsScreen`, `ProjectsViewModel`, `ProjectsViewState` | `ui/screens/projects` | `feature/code` |
| Moved | `ReviewContent`, `ReviewScreen` (`ReviewRoute`), `ReviewViewState` | `ui/screens/review` | `feature/code` |
| Moved | `ProjectsContentTest`, `ReviewContentTest` | `ui/screens/{projects,review}` tests | `feature/code` tests |
| Moved | `FaultHooks` | `debug` | `core.debug` |
| Moved | `ToolActivity` | `ui/screens/chat` | `domain.model` |
| Moved | `CrushrcTrustDialog` | `ui/` root | `ui/components` |
| Extracted | `EngineBinding.kt` (binding, snapshot, runtime, state sample, token helpers) | nested in `di/AppContainer.kt` | `core/binding/EngineBinding.kt` |
| Extracted | `FileDiffRow` | Chat file-change UI | `ui/components/FileDiffRow.kt` |
| Extracted | `RecoveredOutcomeView.kt` (`toRecoveredOutcomes`) | `ui/screens/chat/ChatViewState.kt` | `execution/RecoveredOutcomeView.kt` |
| Extracted | `ChatRuntimePort.kt` / `CodeRuntimePort.kt` | new seams | `feature/chat`, `feature/code` |
| Extracted (earlier branch work, kept) | Chat collaborators: `ChatCatalogue`, `ChatFileChanges`, `ChatMessage`, `ChatRunStream`, `ChatSessions`, `ChatTranscript`, `ChatUiState`, `RunHandle`, `QuestionReadback`, `SendBudget` | monolithic `ChatViewModel.kt` | same `ui/screens/chat` package |
| Replaced | `AppContainer` constructor/parameter in `ChatScreen`, `ChatViewModel`, `ProjectsViewModel`, `ReviewScreen`/`ReviewRoute` | direct shell dependency | `ChatHostPort` / `ChatRuntimePort` / `CodeRuntimePort` |
| Replaced | `AppContainer.EngineBinding`-style nested references | nested type refs | `core.binding` top-level types |
| Replaced | `NavGraph` construction without ports | implicit container access | explicit `chatPort` / `codePort` parameters wired in `MainActivity` |
| Deleted | Old `ui/screens/projects`, `ui/screens/review` files; `debug/FaultHooks.kt`; nested binding declarations in `AppContainer`; old `ui/CrushrcTrustDialog.kt`; `ui/screens/chat/ToolActivity.kt`; `RecoveredOutcome` projection in `ChatViewState.kt` | — | Removed; no duplicate copies remain (grep-verified) |
| Not changed | Execution authorities, `RunLeaseRegistry`, durable cancel, reconciliation, engine binary (`libcrush.so` v0.100.0), Chat deny list, product behavior | — | Unchanged |

---

## 7. Class lists

### CORE (selected)

- **`core.binding`**: `EngineBinding.kt` — binding identity/snapshot/runtime state
  and token helpers.
- **`core.debug`**: `FaultHooks.kt` — debug-only one-shot fault seam.
- **`data.api`**: `ZenModelsApi.kt`.
- **`data.crush`**: `ConnectionRegistry`, `CrushApi`, `CrushConnection`,
  `CrushDtos`, `CrushEvent`, `CrushEventRouter`, `CrushEventStream`,
  `CrushSession`, `CrushStreamProbe`, `EngineApiContracts`, `EngineCatalogues`,
  `EngineConfigInjector`, `EngineProtocol`, `WorkspaceLease`,
  `WorkspaceManager`.
- **`data.local`**: `DeviceAuth`, `DeviceCredentialPrompt`, `KeyMask`,
  `KeySession`, `LockState`, `RecoveredAckStore`, `SecureKeyStore`,
  `SettingsDataStore`.
- **`data.project`**: `ProjectDao`, `ProjectDatabase`, `ProjectEntity`,
  `ProjectTrustService`, `RoomProjectStore`.
- **`data.repository`**: `SettingsRepository`.
- **`domain.file`**: `FileChangeCollector`, `FileChangeSet`, `FileDiff`,
  `FileReverter`, `ReviewHistory`, `TurnChanges`, `WorkspaceSnapshotter`.
- **`domain.model`**: `AppSettings`, `ChatMessage`, `DeviceProfile`,
  `DynamicPolicy`, `ModelInfo`, `PermissionMode`, `ReasoningDisplay`,
  `ToolActivity`, `TuningPolicy`.
- **`domain.provider`**: `Providers`.
- **`engine`**: `CrushEngine`, `EngineCompatibility`, `EngineInstanceRegistry`,
  `EngineInvalidationProbe`, `EnginePaths`, `EngineProxy`, `EngineRunGeneration`,
  `EngineSockets`, `EngineState`, `EngineSupervisor`.
- **`execution`**: `ConfirmedEventBuffer`, `EvidenceInvalidation`,
  `ExecutionController`, `ExecutionDao`, `ExecutionEntity`,
  `ExecutionEventAdapter`, `ExecutionEvidence`, `ExecutionModels`,
  `ExecutionPersistenceGuard`, `ExecutionReconciler`, `ExecutionSendPolicy`,
  `ExecutionStore`, `PromptIdentity`, `RecoveredOutcomeView`, `RunIdentity`,
  `RunLeaseRegistry`, `RunWaitPolicy`, `RuntimeEngineSessionQuery`.
- **`project`**: `FolderUriDecoder`, `ProjectRef`, `ProjectStore`.
- **`util`**: `AppLog`, `DebugStall`.
- **`ui.components`**: `CrushComponents`, `CrushrcTrustDialog`, `FileDiffRow`.
- **`ui.theme`**: `Color`, `Theme`, `Tokens`, `Type`.
- **`ui.blocks`**: `UiBlock`, `UiBlockLab`, `UiBlockView`.

### CHAT

- **`feature.chat`**: `ChatRuntimePort.kt` (`ChatHostPort`, `ChatEnginePort`,
  `ChatExecutionPort`, `ChatRuntimePort`).
- **`ui.screens.chat`** (29 files): host/controller — `ChatScreen`,
  `ChatViewModel`, `ChatUiState`, `ChatViewState`, `ChatAction`, `ChatDispatch`,
  `ChatHostInputs`, `ChatRunStream`, `RunHandle`, `ChatTranscript`,
  `ChatMessage`, `ChatContent`, `ChatListContent`, `ChatSessions`,
  `ChatCatalogue`, `ChatFileChanges`, `ChatExport`, `SessionList`,
  `ModelChoice`, `ProviderSwitchPolicy`, `QuestionBatch`, `QuestionDialog`,
  `QuestionLifecycle`, `QuestionReadback`, `SendBudget`, `EngineRebind`,
  `MarkdownParser`, `MarkdownText`, `RelativeTimeClock`.

### CODE

- **`feature.code`** (8 files): `CodeRuntimePort.kt`, `ProjectsScreen.kt`,
  `ProjectsContent.kt`, `ProjectsViewModel.kt`, `ProjectsViewState.kt`,
  `ReviewScreen.kt` (`ReviewRoute`), `ReviewContent.kt`, `ReviewViewState.kt`.

### APP

- Root: `MainActivity`, `CrushMobileApp`.
- `di`: `AppContainer` (composition root; implements `ChatRuntimePort`,
  `CodeRuntimePort`).
- `ui.navigation`: `NavGraph` (takes `chatPort: ChatHostPort`,
  `codePort: CodeRuntimePort`), `CrushShell`, `PrimaryDestinations`.
- `service`: `AndroidKeepAliveGateway`, `BackgroundRunKeeper`,
  `BackgroundRunPolicy`, `ExecutionForegroundService`,
  `RunNotificationFactory`.
- `ui` root: `AppLockPolicy`, `LaunchRouteState`, `StartRoute`.
- `ui.screens.onboarding`, `ui.screens.settings`, `ui.screens.diagnostics`,
  `ui.screens.lock`.
- Debug source set: `FaultBridgeActivity`, spike/lab activities, debug smoke
  tests (use `core.debug.FaultHooks`).

---

## 8. Limitations and non-goals

- **Single Gradle module by design.** The boundaries are package-level and
  enforced by `ArchitectureBoundaryTest`, not by Gradle module visibility. The
  mission explicitly rejected excessive Gradle modules; a future multi-module
  split can reuse the same port seams.
- **`ChatViewModel` is still large (~4,300 display lines).** It is one
  ViewModel with extracted collaborators and a port, not a new god object, but
  bootstrap, `send`/`streamSend` and permission/question glue remain inline.
  The split research (`docs/chatviewmodel-split-research.md`) estimated ~3,600
  lines with the safe phases and noted that a genuinely small class needs a
  state-store/action rewrite, which is out of scope here.
- **`ChatExecutionPort` is broad** because the Chat controller orchestrates the
  existing process-scoped execution collaborators. The roles are separated in
  the port file for readability; splitting execution orchestration into a new
  service would be a behavior rewrite and was deliberately avoided.
- **Intra-CHAT cycle:** `feature.chat.ChatHostPort.chatControllerFor` returns
  `ui.screens.chat.ChatViewModel`, while `ChatViewModel` depends on
  `ChatRuntimePort`. Both are inside the CHAT layer; the cycle does not cross a
  layer boundary. Moving `ChatViewModel` into `feature.chat` would remove it but
  would churn every Chat file/test, so it was deferred.
- **Static test scan is lexical.** It catches imports and constructor text, not
  reflection or fully-qualified references; the compiler plus this ratchet is
  the current guard.
- **`ui.components` in CORE depends on `data.project` / `domain.file`** for
  `CrushrcTrustDialog` and `FileDiffRow`. That is CORE-internal, not a feature
  dependency.
- **No device validation for this refactor.** All new evidence is JVM/Robolectric
  + lint. See [MIGRATION-STATUS.md](MIGRATION-STATUS.md#device-evidence-honest-gap).

---

## 9. Related documents

- [DEPENDENCY-GRAPH.md](DEPENDENCY-GRAPH.md) — edge matrix, measured imports,
  port/ownership diagrams, enforcement.
- [MIGRATION-STATUS.md](MIGRATION-STATUS.md) — increments, commits, test/lint
  evidence, git state, remaining work and readiness recommendation.
- [ADR index](adr/README.md) — decisions and trade-offs.
- Package READMEs: [`core`](../../app/src/main/java/com/crush/mobile/core/README.md),
  [`execution`](../../app/src/main/java/com/crush/mobile/execution/README.md),
  [`di`](../../app/src/main/java/com/crush/mobile/di/README.md),
  [`feature.chat`](../../app/src/main/java/com/crush/mobile/feature/chat/README.md),
  [`ui.screens.chat`](../../app/src/main/java/com/crush/mobile/ui/screens/chat/README.md),
  [`feature.code`](../../app/src/main/java/com/crush/mobile/feature/code/README.md).
- Execution ownership history: [v2-16-execution-ownership.md](../v2-16-execution-ownership.md).
- Split research: [chatviewmodel-split-research.md](../chatviewmodel-split-research.md).
