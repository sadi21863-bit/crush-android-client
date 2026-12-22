# ADR-0003: Execution stays app-scoped; one Chat controller; narrow Code port

- **Status:** Accepted (2026-12-22)
- **Context:** V2.16 hardening made execution process-scoped: `AppContainer`
  owns `RunLeaseRegistry`, `ExecutionController`, `ExecutionEventAdapter`,
  `ExecutionStore`, `ExecutionReconciler`, `BackgroundRunKeeper`, engine
  supervisors/generations and one `ChatViewModel` per engine instance. The
  architecture mission required preserving all of that and avoiding a new god
  object or a wholesale `AppContainer` move into Core.

## Decision

- Keep all execution authorities constructed and owned by `AppContainer`.
- Keep **one** `ChatViewModel` plus plain collaborators/pure modules; never
  multiple ViewModels.
- UI observes and controls execution through feature ports; features never
  construct or replace authorities (`ArchitectureBoundaryTest` pins this).
- `CodeRuntimePort` does **not** expose `RunLeaseRegistry`. Code gets only
  `isRunInFlight(instanceKey)` and `hasUnresolvedCancellation(instanceKey)` so
  destructive actions (remove project, forget engine, binding switch) can fail
  closed.
- `ChatExecutionPort` exposes the collaborators the controller already used,
  since Chat is the orchestration surface for conversation runs.

## Consequences

- No execution code was rewritten; V2.16 tests and invariants are untouched.
- The container remains large (`AppContainer.kt` ~1,660 lines), but it is the
  documented composition root, not a Core service; features no longer depend on
  it directly.
- `ChatViewModel` is still ~4,300 display lines; bootstrap/send/streamSend and
  permission/question glue remain inline. Further extraction is deferred and
  tracked in [MIGRATION-STATUS.md](../MIGRATION-STATUS.md).

## Rejected alternatives

- **Extracting an execution service out of `AppContainer`:** a rewrite of the
  most safety-critical, device-verified code; explicitly out of scope.
- **Exposing `RunLeaseRegistry` to Code:** would give the feature lease/cancel
  authority and make the boundary harder to audit; the two narrow predicates are
  sufficient for Code's fail-closed checks.
- **Multiple ViewModels for Chat:** rejected by the split research (state
  fragmentation, duplicate leases/streams).
