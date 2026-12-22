# ADR-0004: Chat conversation-only policy stays at the CORE engine boundary

- **Status:** Accepted (2026-12-22)
- **Context:** Chat must stay conversation-only. The policy has two halves:
  engine-side `options.disabled_tools` injection with readback/fail-closed spawn
  gate (`EngineConfigInjector` + `CrushEngine`), and an app-side auto-deny in
  `ChatViewModel` for any permission frame that still reaches the chat pool.
  Code runs on project engines and must not inherit or weaken this policy.

## Decision

- Keep the engine policy in CORE (`data.crush.EngineConfigInjector`,
  `engine.CrushEngine`), keyed to the chat pool (`EnginePaths.CHAT_INSTANCE_KEY`
  and legacy `""`). Project engine instances are deliberately not injected.
- Keep the app-side auto-deny in `ui.screens.chat.ChatViewModel`.
- Do not add any Code-side policy copy; Code receives normal permission prompts.
- Pin the policy structurally in `ArchitectureBoundaryTest` in addition to the
  behavioral `EngineConfigInjectorChatPolicyTest` and `ChatDenialNoteTest`:
  - deny list contains every coding tool;
  - spawn gate remains chat-keyed and fail-closed;
  - Chat auto-deny remains present;
  - no feature references the injector/deny list;
  - `feature.code` contains no auto-deny or chat-pool policy.

## Consequences

- Policy stays centralized and cannot drift into a feature; moving Code around
  cannot accidentally inherit it.
- If a future Chat feature port split moves the auto-deny out of
  `ChatViewModel`, the structural test must move with it (intentional
  tripwire).

## Rejected alternatives

- **Moving policy into `feature.chat`:** would make a safety-critical engine
  gate feature-owned and give Code a tempting import path; CORE is the right
  owner.
- **Applying the deny list to project engines:** would break Code's tool use.
