# ui.screens.chat

CHAT feature UI and controller. Part of the **CHAT** layer: imports only CORE
plus `feature.chat`. No `di.AppContainer`, `CrushMobileApp`, `service`,
`ui.navigation` or `feature.code` imports (pinned by `ArchitectureBoundaryTest`).

## Structure

- **Host** — `ChatScreen(host: ChatHostPort, ...)` obtains the container-owned
  controller via `host.chatControllerFor(activeInstanceKey)`, owns navigation and
  lifecycle effects, and passes immutable `ChatViewState` + action sink to
  content.
- **Controller** — `ChatViewModel(app, runtime: ChatRuntimePort, instanceKey)`
  is one ViewModel plus plain collaborators/pure modules (never multiple
  ViewModels). The container owns one per engine instance; navigation never
  clears it.
- **Collaborators / pure modules** — `ChatCatalogue` (engine-aware model
  filter), `ChatFileChanges` (file-change projector + review card),
  `ChatRunStream` (run frame interpretation), `ChatSessions` (session
  continuity), `ChatTranscript` (history replay rows), `ChatMessage`,
  `ChatUiState`, `ChatViewState`, `RunHandle`, `QuestionBatch`,
  `QuestionDialog`, `QuestionLifecycle`, `QuestionReadback`, `SendBudget`,
  `ModelChoice`, `ProviderSwitchPolicy`, `ChatContent`, `ChatListContent`,
  `ChatExport`, `SessionList`, `ChatAction`, `ChatDispatch`, `ChatHostInputs`,
  `EngineRebind`, `MarkdownParser`, `MarkdownText`, `RelativeTimeClock`.

## Policy

- Chat is conversation-only. The engine-side deny-all (`options.disabled_tools`)
  is installed by CORE (`EngineConfigInjector`/`CrushEngine`) for the chat pool
  only; the app-side S4 auto-deny in `ChatViewModel` answers any permission
  frame on `EnginePaths.CHAT_INSTANCE_KEY` with `resolvePermission(allow = false)`
  and shows the one-per-turn transfer hint (`ChatDenialNoteTest`).
- Code does not inherit this policy; see `feature.code`.

## Remaining split

`ChatViewModel.kt` is still ~4,300 display lines (bootstrap, `send`/`streamSend`,
permission/question glue). Safe extractions (transcript, file-change projector,
frame interpreter, session gateway, catalogue filter) are already done; further
reduction needs a state-store/action rewrite (see
`docs/chatviewmodel-split-research.md`).

See `docs/architecture/CORE-CHAT-CODE.md` and `feature/chat/README.md`.
