# Dependency graph

**Measured:** 2026-12-22 on branch `chatviewmodel-split` from the main source set
(`app/src/main/java/com/crush/mobile`). Regenerate with the same scan described
in [§4](#4-enforcement).

---

## 1. Layer graph

```mermaid
flowchart TB
    subgraph APP["APP — shell / composition root"]
        MAIN["MainActivity · CrushMobileApp"]
        DI["di.AppContainer<br/>implements ChatRuntimePort + CodeRuntimePort"]
        NAV["ui.navigation<br/>NavGraph(chatPort, codePort)"]
        SVC["service<br/>BackgroundRunKeeper · ExecutionForegroundService"]
        AUX["ui root · onboarding · settings · diagnostics · lock"]
    end

    subgraph CHAT["CHAT — conversation feature"]
        FPORT["feature.chat<br/>ChatRuntimePort (Host/Engine/Execution)"]
        CUI["ui.screens.chat<br/>ChatScreen · ChatViewModel · collaborators"]
    end

    subgraph CODE["CODE — project + review feature"]
        CPORT["feature.code<br/>CodeRuntimePort"]
        CPROJ["ProjectsScreen/Content/ViewModel/ViewState"]
        CREV["ReviewScreen (ReviewRoute)/Content/ViewState"]
    end

    subgraph CORE["CORE — shared kernel"]
        BIND["core.binding"]
        DBG["core.debug"]
        DATA["data.*"]
        DOM["domain.*"]
        ENG["engine"]
        EXEC["execution"]
        PROJ["project"]
        UTIL["util"]
        UIKIT["ui.components · ui.theme · ui.blocks"]
    end

    APP --> CHAT
    APP --> CODE
    APP --> CORE
    CHAT --> CORE
    CODE --> CORE
```

Forbidden edges (must never appear):

```text
CORE  ✗→ APP / CHAT / CODE
CHAT  ✗→ CODE / APP (including AppContainer, CrushMobileApp, NavGraph, service)
CODE  ✗→ CHAT / APP (including AppContainer, CrushMobileApp, NavGraph, service)
CHAT  ✗→ constructs RunLeaseRegistry / ExecutionController / ExecutionEventAdapter /
             ExecutionStore / ExecutionReconciler / BackgroundRunKeeper /
             ConfirmedEventBuffer / CrushEngine / RoomProjectStore /
             ProjectTrustService / ReviewHistory
CODE  ✗→ same constructors
```

---

## 2. Port / ownership graph

```mermaid
flowchart LR
    subgraph APP["APP"]
        AC["AppContainer"]
        NAV["NavGraph"]
        MA["MainActivity"]
    end

    subgraph CHAT["CHAT"]
        CS["ChatScreen"]
        CVM["ChatViewModel"]
        CHP["ChatHostPort"]
        CRP["ChatRuntimePort"]
    end

    subgraph CODE["CODE"]
        PVM["ProjectsViewModel"]
        RR["ReviewRoute"]
        CDP["CodeRuntimePort"]
    end

    subgraph CORE["CORE — execution authorities"]
        RL["RunLeaseRegistry"]
        EC["ExecutionController"]
        EA["ExecutionEventAdapter"]
        ES["ExecutionStore"]
        ER["ExecutionReconciler"]
        BG["BackgroundRunKeeper"]
        ENG["EngineSupervisor / CrushEngine"]
    end

    MA --> NAV
    NAV -->|chatPort| CS
    NAV -->|codePort| CDP
    NAV --> PVM
    NAV --> RR
    CS --> CHP
    CVM --> CRP
    PVM --> CDP
    RR --> CDP
    AC -. implements .-> CRP
    AC -. implements .-> CDP
    AC -->|owns| RL
    AC -->|owns| EC
    AC -->|owns| EA
    AC -->|owns| ES
    AC -->|owns| ER
    AC -->|owns| BG
    AC -->|owns| ENG
```

`CodeRuntimePort` intentionally has no `RunLeaseRegistry` property. It exposes
only `isRunInFlight(instanceKey)` and `hasUnresolvedCancellation(instanceKey)` so
Code can fail closed without gaining lease authority. `ChatRuntimePort` exposes
the existing collaborators because the Chat controller already orchestrated
them; the container remains the sole constructor/owner.

### Port call graph

```mermaid
sequenceDiagram
    participant U as User
    participant CS as ChatScreen (CHAT)
    participant CVM as ChatViewModel (CHAT)
    participant AC as AppContainer (APP)
    participant RL as RunLeaseRegistry (CORE)
    participant ENG as Engine (CORE)

    U->>CS: tap Send
    CS->>CVM: action (via ChatHostPort controller)
    CVM->>AC: runtimeFor(instanceKey) / executionStore / runLeases
    CVM->>RL: acquire / register start callbacks
    CVM->>ENG: send turn (through CrushApi/WorkspaceManager)
    ENG-->>AC: SSE frames -> ExecutionEventAdapter
    AC-->>CVM: container-published flows
    CVM->>CS: immutable ChatViewState
```

---

## 3. Measured package imports (main source set)

Direct `com.crush.mobile.*` imports grouped by package. Self-edges omitted.

| Source group | Imports from |
|---|---|
| `MainActivity` / `CrushMobileApp` (root) | `di`, `ui.navigation`, `ui.screens.lock`, `core.binding`, `data.local`, `engine`, `ui.components`, `ui.theme`, `util` |
| `di` | `service`, `CHAT` (`ui.screens.chat`, `feature.chat`), `CODE` (`feature.code`), `core.binding`, `core.debug`, `data.crush`, `data.local`, `data.project`, `data.repository`, `domain.file`, `domain.model`, `engine`, `execution` |
| `ui.navigation` | `ui.screens.onboarding`, `ui.screens.settings`, `CHAT` (`feature.chat`, `ui.screens.chat`), `CODE` (`feature.code`), `ui.theme` |
| `service` | `util` (plus `CrushMobileApp` / `MainActivity` / `R` in the same APP layer) |
| `ui.screens.diagnostics` | `data.crush`, `engine`, `execution`, `ui.components`, `ui.theme`, `util` |
| `ui.screens.onboarding` | `ui.screens.settings`, `data.local`, `domain.provider`, `ui.components`, `ui.theme` |
| `ui.screens.settings` | `data.repository`, `domain.model`, `domain.provider`, `ui.components`, `ui.theme`, `util` |
| `ui.screens.lock` | `data.local`, `ui.theme`, `util` |
| **CHAT** (`feature.chat` + `ui.screens.chat`) | `core.binding`, `core.debug`, `data.api`, `data.crush`, `data.local`, `data.repository`, `domain.file`, `domain.model`, `domain.provider`, `engine`, `execution`, `project`, `ui.components`, `ui.theme`, `util` |
| **CODE** (`feature.code`) | `core.binding`, `data.project`, `domain.file`, `project`, `ui.components`, `ui.theme` |
| `core.binding` | `data.crush`, `engine`, `project` |
| `core.debug` | `util` |
| `data.crush` | `domain.model`, `engine`, `util` |
| `data.local` | `domain.model`, `domain.provider`, `util` |
| `data.project` | `execution`, `project` |
| `data.repository` | `data.local`, `domain.model` |
| `engine` | `data.crush`, `domain.model`, `util` |
| `execution` | `data.crush`, `engine`, `util` |
| `ui.blocks` | `ui.theme` |
| `ui.components` | `data.project`, `domain.file`, `ui.theme` |

Key observations:

- **CHAT imports zero APP packages and zero CODE packages.** Its only
  feature-package import is its own `feature.chat` port (and `ui.screens.chat`
  imports `feature.chat`; `feature.chat` imports `ui.screens.chat.ChatViewModel`
  for the host-port controller factory, an intra-CHAT seam).
- **CODE imports zero APP packages and zero CHAT packages.**
- **CORE imports zero APP, CHAT or CODE packages.** `core.binding` references
  only CORE data/engine/project types; `ui.components` only CORE data/domain
  types.
- `di` is the only package that imports both features and all execution
  authorities — expected for the composition root.

---

## 4. Enforcement

### Compiler + build

Kotlin compiles each layer against the same module, so the import graph is
proven by compilation; `:app:compileDebugKotlin` fails if a moved type is
missing. The refactor compiled cleanly on 2026-12-21/22
(`inc2b-compile-2026-12-21.log`, `BUILD SUCCESSFUL in 2m 24s`).

### `ArchitectureBoundaryTest`

`app/src/test/java/com/crush/mobile/architecture/ArchitectureBoundaryTest.kt`
reads the **main** source set and asserts:

| Test | Asserts |
|---|---|
| `core never imports app or feature layers` | Every `import com.crush.mobile.*` in `core`, `data`, `domain`, `engine`, `execution`, `project`, `util`, `ui.components`, `ui.theme`, `ui.blocks` is in the CORE allow-list (`com.crush.mobile.R` also allowed). |
| `chat depends only on core and chat` | Every import in `feature/chat` + `ui/screens/chat` is CORE, `feature.chat`, or `ui.screens.chat`. No `di`, `service`, `ui.navigation`, Code, or APP screens. |
| `code depends only on core and code` | Every import in `feature/code` is CORE or `feature.code`. No Chat, APP shell, `di`, `service`, or `ui.navigation`. |
| `chat and code never construct process execution authorities` | No feature source contains constructor calls for `RunLeaseRegistry(`, `ExecutionController(`, `ExecutionEventAdapter(`, `ExecutionStore(`, `ExecutionReconciler(`, `BackgroundRunKeeper(`, `ConfirmedEventBuffer(`, `CrushEngine(`, `RoomProjectStore(`, `ProjectTrustService(`, `ReviewHistory(`. |
| `chat conversation-only policy stays deny-all and code never inherits it` | `EngineConfigInjector.CHAT_DISABLED_TOOLS` still contains `bash`, `edit`, `multiedit`, `write`, `view`, `agent`, `agent_dispatch`, `question`, `todos`; `CrushEngine` keeps the chat-keyed spawn gate (`CHAT_INSTANCE_KEY` / legacy `""` / `injectChatToolPolicy`); `ChatViewModel` keeps the S4 auto-deny (`instanceKey == EnginePaths.CHAT_INSTANCE_KEY`, `resolvePermission(allow = false)`); no feature references `EngineConfigInjector`/`CHAT_DISABLED_TOOLS`/`disabled_tools`/`injectChatToolPolicy`; Code has no auto-deny/chat-pool copy. |

Run it alone:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:testDebugUnitTest --tests com.crush.mobile.architecture.ArchitectureBoundaryTest
```

Result 2026-12-22: **5 tests / 0 failures / 0 errors / 0 skipped**
(`arch-test-2026-12-22.log`, `BUILD SUCCESSFUL in 8m 1s`).

### Regression tests that protect the seams

- `AppContainerRunLeaseGuardTest` (8 tests) — keyed in-flight guards,
  overlapping runs, controller release/forget refusal.
- `ChatControllerNavigationTest` (1 test) — container-owned controller survives
  navigation through the real shell.
- `FaultHooksTest` (12 tests) — moved `core.debug.FaultHooks` behavior.
- `EngineConfigInjectorChatPolicyTest` (14 tests) — engine-side deny-all policy.
- `BootstrapOrderTest` (11 tests), `ChatViewStateTest` (30 tests),
  `ProjectsContentTest` (15 tests), `ReviewContentTest` (13 tests),
  `ReviewHistoryTest` (18 tests).

Targeted run 2026-12-22: **10 suites / 127 tests / 0 failures / 0 errors /
0 skipped** (`targeted-ports-2026-12-22.log`, `BUILD SUCCESSFUL in 6m 37s`).

---

## 5. How to add code without breaking the graph

1. Need shared logic in Chat and Code? Put the pure type/function in CORE first
   (`core.*`, `domain.*`, `execution.*`, `ui.components`), then import it from
   both features.
2. Need something from the shell/container? Add a method to the feature's own
   port (`ChatHostPort`/`ChatEnginePort`/`ChatExecutionPort` or
   `CodeRuntimePort`), implement it in `AppContainer`, and keep the feature
   importing only the port.
3. Need a new execution authority? Construct it in `AppContainer` (or a CORE
   factory it calls), expose a narrow read/request method through the port; never
   instantiate it in a feature.
4. Adding a new package under a layer? Add it to the allow-lists in
   `ArchitectureBoundaryTest` **only** if it belongs to that layer; add a new
   test if a new layer is introduced.
