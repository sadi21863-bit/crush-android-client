# di — composition root

Contains `AppContainer`, the single process-scoped composition root (APP layer).

## What it owns

- Engine runtimes/supervisors/generations and per-instance workspaces.
- Execution authorities: `RunLeaseRegistry`, `ExecutionController`,
  `ExecutionEventAdapter`, `ExecutionStore`, `ExecutionReconciler`,
  `ConfirmedEventBuffer`, `BackgroundRunKeeper`, `ProjectTrustService`,
  `ReviewHistory`, settings/key session/lock state.
- One `ChatViewModel` per engine instance (`chatControllers` map; D7
  container-owned controllers). Screens obtain controllers via
  `chatControllerFor(instanceKey)`; navigation never clears a controller.
- Keyed in-flight guards: `isRunInFlight(instanceKey)` over the authoritative
  `runInFlight: StateFlow<Set<String>>`, plus `holdsActiveRun` and
  `hasUnresolvedCancellation` for feature ports.

## Ports implemented here

`AppContainer` implements:

- `feature.chat.ChatRuntimePort` = `ChatHostPort` + `ChatEnginePort` +
  `ChatExecutionPort`
- `feature.code.CodeRuntimePort`

`MainActivity` passes the container as `chatPort`/`codePort` to `NavGraph`.
Features only see those interfaces; they never import this package.

## Rules

- Construct new execution authorities here (or in a CORE factory called from
  here), never in a feature.
- Do not move this class into CORE; APP owns composition and the shell.
- Never log raw workspace/config JSON or API keys (config endpoints return the
  raw key). Mask secrets.

See `docs/architecture/CORE-CHAT-CODE.md` §3 and
`docs/architecture/adr/0003-app-scoped-execution-ownership.md`.
