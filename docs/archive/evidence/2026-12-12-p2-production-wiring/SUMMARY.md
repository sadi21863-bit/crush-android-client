# P2 production wiring — engine-derived evidence for recovered runs (2026-12-12)

## What changed

`ExecutionReconciler` shipped with the fail-closed default
`UnavailableEngineEvidence`, so every ACKED/RUNNING row reconciled at startup
became `UNKNOWN` with the detail "engine history unavailable at startup". That
verdict is honest but permanent: no production code path could ever ask the
real engine what happened.

This change wires the production port:

```kotlin
executionReconciler = ExecutionReconciler(
    projectStore.executionDao(),
    EngineSessionEvidence(RuntimeEngineSessionQuery(...)),
)
```

`RuntimeEngineSessionQuery` is lambda-injected (no Android types), so its
admission logic is pinned by plain JVM tests. The container supplies:

- the binding token → instance key mapping (malformed project tokens throw —
  they must never silently read as legacy and query the wrong engine);
- a LOOKUP-ONLY runtime peek — the probe must never CONSTRUCT an engine (or
  the lazily-built legacy supervisor) just to ask a dead row a question;
- the current engine generation;
- the path-derived workspace id (the same `UUID.nameUUIDFromBytes(path)` that
  `WorkspaceManager.open` sends);
- `listSessions` / `messages` through the instance's UDS socket.

## The honesty rules (all fail-closed)

The engine exposes no run object; a session id only means something inside the
engine PROCESS that minted it, and workspace ids die with that process. So the
query throws — becoming `UNAVAILABLE` in `EngineSessionEvidence`, never a
session observation the reconciler could turn into `LOST` — when:

1. the binding token has no instance key;
2. the row's recorded engine generation is null or differs from the generation
   now running (at cold start there is no engine yet — nothing is provable);
3. the instance's engine child is not alive right now;
4. the engine errors because this process never opened that workspace.

Only with all four satisfied does a session listing/absence count as evidence.

## Bug the tests caught

The first implementation named the constructor lambdas `sessions`/`messages`.
Inside the override, `messages(key, workspaceId, sessionId)` resolved to the
MEMBER FUNCTION (inheriting the interface's default `generation = null`), not
the lambda — so every message load failed the generation gate. The new
`messages are bounded to the requested tail` test failed with exactly the
production error text. Fixed by renaming the lambdas (`loadSessions` /
`loadMessages`) and removing the `generation` default so omission cannot
silently mean "unknown process".

## Tests

- `RuntimeEngineSessionQueryTest` (7): generation mismatch throws; null
  generation throws; dead engine throws; live current engine answers with the
  snapshot; absent session → null (not invented); message tail bounded; the
  workspace id equals the manager's path derivation.
- `EngineSessionEvidenceTest` (10, updated signatures): unchanged semantics —
  the adapter still never returns CONFIRMED with a null terminal, so the
  reconciler can never claim LOST from this path.
