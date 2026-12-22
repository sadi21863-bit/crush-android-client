# feature.code

CODE feature: project registry/import/trust/remove and the per-turn Review
surface (view diff, revert file, export). Part of the **CODE** layer: imports
only CORE. It never imports Chat, `di.AppContainer`, `CrushMobileApp`,
`ui.navigation` or `service`.

## Files

| File | Responsibility |
|---|---|
| `CodeRuntimePort.kt` | Narrow port implemented by `di.AppContainer`: `activeBinding`, `bindingBlockedReason`, `projectTrust`, `projectStore`, `reviewHistory`, `instanceKeyFor`, `isRunInFlight`, `hasUnresolvedCancellation`, `forgetProjectEngine`, `setActiveProject`, `clearPendingProjectTrust`. |
| `ProjectsScreen.kt` | `ProjectsScreen(port, ...)` host; obtains `ProjectsViewModel` via its Factory with the port. |
| `ProjectsViewModel.kt` | Project list/import/trust/remove/open state and actions; fails closed when the instance has a run in flight or unresolved cancellation. |
| `ProjectsContent.kt` / `ProjectsViewState.kt` | Compose content + immutable view state. |
| `ReviewScreen.kt` | `ReviewRoute(port, onBack)` host for review history. |
| `ReviewContent.kt` / `ReviewViewState.kt` | Review card/diff UI + state. |

## Boundary rules

- `CodeRuntimePort` deliberately does **not** expose `RunLeaseRegistry`; Code
  gets only the two narrow predicates it needs for fail-closed refusal.
- Code must **not** inherit Chat's conversation-only policy. There is no
  `EngineConfigInjector`/`disabled_tools`/`CHAT_INSTANCE_KEY` reference and no
  auto-deny in this package; project engines run with normal ASK permissions.
- Shared UI (`CrushrcTrustDialog`, `FileDiffRow`) lives in CORE
  `ui.components`; shared review/trust logic lives in CORE
  `domain.file.ReviewHistory` / `data.project.ProjectTrustService`.

See `docs/architecture/CORE-CHAT-CODE.md` and
`docs/architecture/adr/0003-app-scoped-execution-ownership.md`.
