# ADR-0001: Package-first layers inside one Gradle module

- **Status:** Accepted (2026-12-22)
- **Context:** The app is a single `:app` Android module. The mission required
  strict `APP → CHAT / CODE → CORE` boundaries without excessive Gradle modules
  and without moving `AppContainer` into Core.

## Decision

Encode the layers as packages inside `:app`:

- CORE: `core.*`, `data.*`, `domain.*`, `engine`, `execution`, `project`,
  `util`, `ui.components`, `ui.theme`, `ui.blocks`.
- CHAT: `feature.chat` + `ui.screens.chat`.
- CODE: `feature.code`.
- APP: root (`MainActivity`, `CrushMobileApp`), `di`, `ui.navigation`, `service`,
  `ui` root helpers, `ui.screens.onboarding`, `ui.screens.settings`,
  `ui.screens.diagnostics`, `ui.screens.lock`, and the debug source set.

Direction and construction rules are enforced by `ArchitectureBoundaryTest`
(see [ADR-0005](0005-static-boundary-tests.md)) and documented in
[CORE-CHAT-CODE.md](../CORE-CHAT-CODE.md).

## Consequences

- No build-system restructuring; existing tests and Android packaging keep
  working unchanged.
- Boundaries are convention + tests rather than compiler module visibility; a
  future multi-module split can reuse the same package boundaries and ports.
- `ui.components` in CORE may reference CORE `data.project`/`domain.file` types
  (`CrushrcTrustDialog`, `FileDiffRow`); this stays inside CORE.

## Rejected alternatives

- **Gradle multi-module split** (`:core`, `:feature-chat`, `:feature-code`,
  `:app`): excessive module overhead, large build churn, and high risk to the
  hardening baseline for a refactor that must not change behavior.
- **Moving `AppContainer` into CORE:** would make Core own the application shell
  and feature wiring, violating `CORE ↛ APP`.
