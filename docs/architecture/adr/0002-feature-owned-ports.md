# ADR-0002: Feature-owned ports implemented by the APP composition root

- **Status:** Accepted (2026-12-22)
- **Context:** `ChatScreen`, `ChatViewModel`, `ProjectsViewModel`, `ReviewScreen`
  and `ReviewRoute` imported `di.AppContainer` / `CrushMobileApp` directly. That
  made the features depend on the shell (`CHAT/CODE → APP`), inverted from the
  target direction, and prevented testing features with a fake host.

## Decision

Each feature declares the port it needs and the APP shell supplies the
implementation:

- **CHAT:** `feature.chat.ChatRuntimePort`, split into cohesive roles
  `ChatHostPort`, `ChatEnginePort`, `ChatExecutionPort`, combined by
  `ChatRuntimePort`. `ChatScreen` receives `ChatHostPort`; `ChatViewModel` and
  its `Factory` receive `ChatRuntimePort`.
- **CODE:** `feature.code.CodeRuntimePort` for Projects and Review.
- **APP:** `AppContainer` implements both ports. `MainActivity` passes the
  container as `chatPort` / `codePort` to `NavGraph`, which forwards only the
  needed port to each feature screen.

Ports are implemented by the existing container — not a new service layer — and
tests that previously passed `AppContainer` keep compiling because the container
implements the port.

## Consequences

- Feature sources contain no imports of `di`, `service`, `ui.navigation`,
  `CrushMobileApp` or the other feature.
- Feature tests can inject a stub port without constructing the container.
- `ChatRuntimePort` is broad (10 execution collaborators + helpers) because the
  Chat controller already orchestrated them; splitting orchestration into a new
  service would be a behavior rewrite and was rejected.
- `ChatHostPort.chatControllerFor` returns `ChatViewModel`, creating a small
  intra-CHAT package cycle (`feature.chat` ↔ `ui.screens.chat`); it does not
  cross a layer boundary.

## Rejected alternatives

- **A single `CoreService` interface for both features:** would be a new god
  interface and would leak Code concerns into Chat and vice versa.
- **Moving `ChatViewModel` into `feature.chat` to avoid the intra-feature
  cycle:** high file/test churn for no boundary gain; deferred.
- **Passing lambdas instead of ports:** would scatter the contract across call
  sites and make the boundary untestable as a named type.
