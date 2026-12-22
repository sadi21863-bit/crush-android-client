# feature.chat

CHAT feature ports. This package is part of the **CHAT** layer and may depend
only on CORE (and, for the controller factory return type, `ui.screens.chat`).
It never imports the APP shell (`di`, `service`, `ui.navigation`,
`CrushMobileApp`, `MainActivity`) or the CODE feature.

## Files

- `ChatRuntimePort.kt`:
  - `ChatHostPort` — `activeInstanceKey`, `engineStateForActiveInstance`,
    `keyAvailable`, `chatControllerFor(instanceKey)`, `holdsActiveRun`.
  - `ChatEnginePort` — active binding/project/binding snapshot/engine state
    flows and binding/runtime/generation operations used by the controller.
  - `ChatExecutionPort` — process-scoped collaborators the Chat controller
    orchestrates through (settings/key/session/recovered ack/review history/
    connection registry/execution store/adapter/controller/run leases/background
    stop requests) plus `replayConfirmedAfterAck`.
  - `ChatRuntimePort` — combines the three roles. Implemented by
    `di.AppContainer`; passed to `ChatViewModel`/`Factory`.

## Ownership

The port exposes collaborators; it does not transfer ownership. `AppContainer`
constructs and owns every execution authority and the per-instance
`ChatViewModel` controllers. Chat UI observes and requests transitions.

Chat remains conversation-only: engine `options.disabled_tools` injection lives
in CORE (`EngineConfigInjector` + `CrushEngine`), and the app-side auto-deny
lives in `ui.screens.chat.ChatViewModel` (S4 defense layer). Neither belongs in
this port package.

See `app/src/main/java/com/crush/mobile/ui/screens/chat/README.md` and
`docs/architecture/CORE-CHAT-CODE.md`.
