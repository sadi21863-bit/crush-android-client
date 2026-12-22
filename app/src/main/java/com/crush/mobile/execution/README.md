# execution

Process-scoped execution state, leases, durable persistence and recovery.
This package is **CORE**: it imports only CORE packages, never features or the
APP shell.

## Authorities (constructed/owned by `di.AppContainer`)

| Class | Responsibility |
|---|---|
| `RunLeaseRegistry` | Run/cancel/quarantine authority (IDLE/RUNNING/CANCELLING/CANCELLED/CANCELLATION_UNKNOWN). Option-(c) cancel confirmation by probing `is_busy`; fail-closed quarantine overflow gate; per-instance lease tokens. |
| `RunIdentity` | Frozen `(project, instance, generation, ws, session, turn, execution, run, port)` validated by events, cancel, history and recovery. |
| `ExecutionController` | Live execution state transitions driven by validated events. |
| `ExecutionEventAdapter` | Engine event stream attachment/reclaim, declarations, durable feed, epoch/generation guards. |
| `ExecutionStore` + `ExecutionDao` / `ExecutionEntity` | Room-backed durable execution rows and guarded transitions (including CANCELLING / cancel-unknown). |
| `ExecutionReconciler` | Startup/post-mortem fail-closed reconciliation to UNKNOWN when proof is unavailable; cancellation rethrow at evidence boundaries. |
| `ConfirmedEventBuffer` | Buffers confirmed events for replay after ack. |
| `PromptIdentity` | Strict ownership check for permission/question prompt frames against the active run/generation. |
| `RunWaitPolicy` | Named bounded wait budgets (model/network/code-edit/tool/build-test/long-shell/parked prompts). |
| `RecoveredOutcomeView` | Presentation-neutral projection of recovered outcomes (`toRecoveredOutcomes`), hoisted from Chat. |
| `ExecutionModels` / `ExecutionEvidence` / `ExecutionPersistenceGuard` / `ExecutionSendPolicy` / `EvidenceInvalidation` / `RuntimeEngineSessionQuery` | Supporting models/guards/evidence/query helpers. |

## Rules

- Features receive these objects through `feature.chat.ChatRuntimePort` (Chat)
  or narrow predicates via `feature.code.CodeRuntimePort` (`isRunInFlight`,
  `hasUnresolvedCancellation`). `CodeRuntimePort` deliberately does **not**
  expose `RunLeaseRegistry`.
- No feature may construct any class in this package (pinned by
  `ArchitectureBoundaryTest`).
- UI never owns execution: a `ChatViewModel` is container-owned per engine
  instance and screen navigation does not clear it.

See `docs/architecture/CORE-CHAT-CODE.md`, `docs/v2-16-execution-ownership.md`
and `docs/background-execution.md`.
