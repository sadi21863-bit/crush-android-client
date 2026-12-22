# CORE

Shared kernel for Crush Mobile. CORE knows nothing about the APP shell or the
CHAT/CODE features: **CORE never imports `di`, `service`, `ui.navigation`,
`feature.chat`, `feature.code`, `ui.screens.*`, `MainActivity` or
`CrushMobileApp`** (enforced by `ArchitectureBoundaryTest`).

## Subpackages

| Package | Purpose |
|---|---|
| `core.binding` | `EngineBinding`, `BindingSnapshot`, `EngineStateSample`, `EngineRuntime` and binding-token helpers hoisted out of `AppContainer`. |
| `core.debug` | `FaultHooks` — debug-only one-shot fault seam (allowlisted commands, no UI). |
| `data.api` | Zen live model catalogue client. |
| `data.crush` | Engine protocol/API/SSE/session/workspace, `ConnectionRegistry`, `EngineConfigInjector` (chat deny-all tool policy). |
| `data.local` | Keystore-backed API-key storage, key session, lock state, settings DataStore, device auth, recovered-ack store. |
| `data.project` | Room project registry, project trust service, engine config consent. |
| `data.repository` | Settings repository. |
| `domain.file` | File-change collection/diff/revert, review history, turn changes, workspace snapshots. |
| `domain.model` | Shared domain models (`ToolActivity`, `ChatMessage`, settings, providers' models, permission mode, tuning). |
| `domain.provider` | Provider catalogue and probe order. |
| `engine` | Engine process/supervisor/sockets/proxy/generation/paths, compatibility, destination policy, chat spawn gate. |
| `execution` | Run identity/lease/controller/adapter/store/reconciler/wait policy and recovered-outcome projection. |
| `project` | `ProjectRef`, `ProjectStore`, folder URI decoding. |
| `util` | `AppLog`, `DebugStall`. |
| `ui.components` | Shared Compose kit: `CrushComponents`, `CrushrcTrustDialog`, `FileDiffRow`. |
| `ui.theme` | Colors, typography, tokens, theme. |
| `ui.blocks` | UI-block parsing/rendering lab. |

## Rules

- Shared types used by more than one feature belong here, not in a feature
  package.
- Execution authorities (`RunLeaseRegistry`, `ExecutionController`,
  `ExecutionEventAdapter`, `ExecutionStore`, `ExecutionReconciler`,
  `BackgroundRunKeeper`, `ConfirmedEventBuffer`) are **constructed only by
  `di.AppContainer`**. CORE defines their classes; it does not receive features
  or the shell.
- Chat's conversation-only tool policy lives at the engine boundary:
  `data.crush.EngineConfigInjector` + `engine.CrushEngine` (chat-pool keyed,
  fail-closed). Do not move it into a feature.
- `ui.components` may reference CORE `data.project`/`domain.file` types; that is
  CORE-internal.

See `docs/architecture/CORE-CHAT-CODE.md` and `DEPENDENCY-GRAPH.md`.
