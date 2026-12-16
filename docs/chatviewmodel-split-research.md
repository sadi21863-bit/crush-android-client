# ChatViewModel split research

**Research only - no Kotlin, test, Gradle or manifest changes were made.**
Measured 2026-12-13 on branch `v2-16-planning-baseline`, HEAD `5209188` plus the
uncommitted P2/P3 foundation-hardening work. The owner then asked for a comment
diet; the post-cleanup numbers (4,688 display / 1,942 comment / 2,564 code
lines) and the re-evaluation are in section 12.

Companion document: [`docs/chatviewmodel-risk.md`](chatviewmodel-risk.md)
(assessment and proposed five-step order). This report does not repeat the risk
inventory; it answers the split question and revises two of that document's
steps.

Throughout, `VM:` means
`app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewModel.kt`. Line
numbers are the **working-tree** numbers (4,725 lines). At HEAD `5209188` the
same file is 4,349 lines; the P2/P3 diff is +509/-133.

---

## Verdict

**Yes, it can be split - but only as one ViewModel plus plain collaborators and
pure modules. It should not become multiple ViewModels.**

- **Safe now, mechanical:** move the transcript projection, `ChatMessage`,
  `PendingQuestion` and `ChatUiState` into their own files (same package, no
  behaviour change), and extract a **stateless** `FileChangeProjector`. These
  remove roughly 490 display lines and make the pure seam reusable by Review.
- **Conditional:** a `ProviderCatalogue` loader (requires bootstrap to consume
  the same loader, otherwise the duplicate filter/probe logic stays), and a
  stateless `SessionGateway` (requires collapsing the `sessionId` /
  `activeSessionId` duplicate first).
- **The one real class extraction after prerequisites:** the `awaitStream`
  **frame interpreter** (281 code lines, of which ~200 move). Keep
  `send`/`streamSend` in the ViewModel. The P2/P3 work makes this seam *more*
  extractable than the prior assessment assumed, because the run identity and
  the cancellation authority now live outside the ViewModel.
- **Do not extract:** bootstrap as a class, `send`/`streamSend`, and the
  permission/question glue. The prior risk document's Step 4 should be
  downgraded to "extract bootstrap *steps*, keep the sequence in the
  ViewModel"; its Step 5 should be narrowed to "extract the frame interpreter,
  not the run path".

**Size outcome:** with every phase in this report, the file lands around
**3,600 display lines (~2,000 code lines)**, not under 2,000. The file is 41.9%
comments (1,979 of 4,725 lines), so display-line reduction overstates the code
win. The only design that reaches a genuinely small class is a
state-store/action redesign (Firefox's store + reducers, or Bitwarden's
action/state protocol - section 7.2), which is a rewrite, not a split.

**Confidence:** high on the code facts and coupling map; medium on how well the
external patterns transfer; low on behaviour preservation for `send`,
`streamSend` and `doBootstrap`, because no automated test drives them today
(section 6).

---

## 1. What was measured

| Metric | Working tree | HEAD `5209188` |
|---|---:|---:|
| Display lines | **4,725** | 4,349 |
| Non-blank lines | 4,543 | 4,174 |
| Code lines (not blank/comment) | **2,564** | - |
| Comment lines | **1,979 (41.9%)** | - |
| Functions in the file | **62** | - |
| Member functions | **54** | 53 |
| Top-level functions | **8** | 8 |
| Fields | **37** | - |
| `_state.update { }` sites | **73** | 65 |
| `_state.value` reads | **27** | - |
| `viewModelScope.launch` sites | **19** | 18 |
| `container.*` references | **119** | 89 |
| `AppLog` calls | **111** | 104 |

The three largest functions now hold **900 of the 2,564 code lines (35%)**:

| Function | Span | Display | Code | Comment |
|---|---|---:|---:|---:|
| `doBootstrap` | `VM:1322-1859` | 538 | 313 | 209 |
| `streamSend` | `VM:3135-3666` | 532 | 306 | 216 |
| `awaitStream` | `VM:3821-4243` | 423 | 281 | 138 |
| `send` | `VM:2928-3133` | 206 | 118 | 80 |

This is the most important quantitative fact in the report: **a "4,700-line god
class" is really about 2,500 lines of code plus a 2,000-line design rationale
kept inline.** Extraction moves both halves. The rationale is valuable and must
move with the code it explains, not be deleted.

### 1.1 What P2/P3 changed for this question

The foundation-hardening pass (now on `main` as `0290844`) moved run/cancel
*authority* into `AppContainer`, but it did not shrink the ViewModel:

- `container.runLeases` is now the most-referenced container member:
  **22 code references** plus its KDoc mention at 830 (`VM:883, 912, 2018,
  2044, 2226, 2937, 2983, 3128, 3269, 3555, 4183, 4265-4266, 4281, 4286, 4293,
  4470, 4492, 4496, 4571, 4577, 4594`).
- `container.executionController` (15), `executionStore` (8) and
  `executionEventAdapter` (6) add another 29 references.
- `streamSend` grew from 448 to **532** lines (+84) because it now freezes a
  `RunIdentity` (`VM:3251-3270`) and handles the lease (`VM:2983-3000`,
  `VM:3128`, `VM:3545-3555`); the durable intent/ack and adapter declaration
  existed before, but now carry the identity/generation
  (`VM:3307-3318`, `VM:3332-3340`).
- `doBootstrap` shrank slightly (547 -> 538) and `awaitStream` slightly
  (431 -> 423); `send` is essentially unchanged (207 -> 206).

**Consequence:** the ViewModel is now more of a *coordinator of container truth*
and less of a state machine. That is the correct ViewModel job, and it is an
argument **against** moving `send`/`streamSend` into another class: the
orchestration would not disappear, it would acquire a second owner. It is an
argument **for** extracting the frame loop, which now has an immutable
`RunIdentity` input (`VM:3825`) and no longer needs mutable `wsId`/`sessionId`/
`port` to interpret frames.

### 1.2 Callers

- `ChatScreen.kt:32` is the only construction site
  (`viewModel(factory = ChatViewModel.Factory(...))`).
- The screen consumes three flows: `hostState` (`ChatScreen.kt:36`), and the
  container's own `engineStateForActiveInstance`, `activeInstanceKey`,
  `keyAvailable` (`ChatScreen.kt:41-43`).
- It calls eight public methods: `onLockStateChanged` (48), `bindProject` (85),
  `startEngine` (92), `bindEngine` (98), `observeProviderChanges` (99),
  `observeReasoningDisplay` (100), `onKeyAvailable` (103), `dispatch` (114,
  131, 141), plus `Factory`.
- `MainActivity.kt` never references the ViewModel; it only passes
  `isLocked = gateState.value == PROMPT` into `NavGraph`
  (`MainActivity.kt:381`) and calls `container.notifyKeyAvailable()` after
  unlock (`MainActivity.kt:418`).

So the public contract is narrow and can stay byte-stable across any split:
`state`, `surfaceLabel`, `hostState`, 22 public actions plus the `onCleared`
override, and `Factory`.

---

## 2. Member inventory

### 2.1 Fields (37) and derived accessors

| Group | Field (line) |
|---|---|
| Construction | `context` (525), `container` (526), `gson` (529), `secureKeys` (530); derived `crushApi()` (541), `workspacePathFor()` (558), `engineStateDirFor()` (564), `engineSupervisorFor` (568) |
| Instance / binding | `instanceKey` (555), `engineVisibleIdsCache` (609), `engineVisibleProviderId` (610), `engineVisionIdsCache` (617), `engineVisionProviderId` (618), `port` (992), `bindGeneration` (1003), `locked` (1263) |
| State / projection | `_state` (620), `state` (621), `questionOps` (628), `surfaceLabel` (676), `hostState` (698) |
| Session | `wsId` (848), `sessionId` (849), `sessionViewEpoch` (866), `workspaces` (981), `pendingNewChatKey` (990), `existingSessionWorkspace` (1034) |
| Run / transport | `activeRun` (835), `pendingCancellation` (846), `pendingProviderId` (896), `workspaceSnapshot` (925), `collector` (927), `eventRouter` (943), `eventConnection` (945), `connectionIdentity` (949), `connectionOwnerEpoch` (959), `registeredConnectionKey` (971), `reclaimedBySupersession` (980), `keyBlocked` (1012), `modelSelection` (1042), `bootstrapping` (1055), `observedProvider` (1059), `runFileRoot` (3689), `turnStartedAtMs` (3697) |

**Context capture:** the only Android context is `context` (525), and the
factory passes `context.applicationContext` (4635-4641), so no Activity is
retained. It is used for `filesDir` (560, 1351), `EnginePaths` (3679),
`EngineSockets.socketPath` (542, 1904) and `SecureKeyStore` (530). Any extracted
collaborator must follow the same rule: application context only, or a value
already derived from it. No `Activity`, `View` or `Fragment` is stored.

One field and two functions are already dead and are free cleanup targets:
- `existingSessionWorkspace` (1034) is **write-only**: assigned at 2471, 2613,
  2708, 3111, 3516 and never read. Its own KDoc says "Delete this field and its
  assignments once nothing references it" (1031-1032).
- `updateAssistant` (4627-4631) has no caller, and `awaitingPermission` (2791)
  has no caller anywhere in `app/src`.

### 2.2 Top-level declarations (same file)

| Declaration | Line | Kind |
|---|---|---|
| `replayRow` | 103-134 | internal pure fun |
| `mergeReplay` | 150-156 | internal pure fun |
| `liveRowsForOpenSession` | 170-176 | internal pure fun |
| `lateReportRefreshDue` | 195-198 | internal pure fun |
| `DELEGATION_TOOLS` | 205 | private val |
| `turnDenialNote` | 254-259 | internal pure fun |
| `denialNoteText` | 262-267 | internal pure fun |
| `appendDenialNote` | 275-276 | internal pure fun |
| `ChatMessage` | 287-323 | `@Immutable` data class |
| `PendingQuestion` | 336-343 | `@Immutable` data class |
| `QUESTION_TEXT_KEYS` / `QUESTION_ID_KEYS` | 346-350 | private vals |
| `JsonObject.firstText` | 353-358 | private extension |
| `PendingQuestion.displayTitle` | 368-376 | internal extension |
| `ChatUiState` | 378-512 | data class + `fileChangesLabel` |
| `consumesPendingNewChat` | 4723-4724 | internal pure fun |

All of these are already package-level and have no ViewModel receiver. They can
move with a cut/paste and zero call-site edits inside the package.

### 2.3 Member functions and plumbing

Public surface (23, including the `onCleared` override):

| Function | Line | Notes |
|---|---|---|
| `startEngine` | 577-599 | reads budget + supervisor; 2 state writes |
| `dispatch` | 765-817 | exhaustive action mapping, no coroutine |
| `onKeyAvailable` | 1065-1068 | B2 retry trigger |
| `observeProviderChanges` | 1084-1101 | collector |
| `observeReasoningDisplay` | 1111-1120 | collector |
| `bindEngine` | 1122-1169 | reset on generation change |
| `bindProject` | 1182-1252 | instance switch + state clear |
| `onLockStateChanged` | 1276-1287 | auth gate |
| `loadModels` | 2086-2153 | catalogue fetch |
| `setProvider` | 2217-2275 | switch reducer |
| `setModel` | 2277-2372 | probe + both slots + persist |
| `loadSessions` | 2383-2424 | list + honest unavailable |
| `openSession` | 2433-2532 | history + epoch guard |
| `startChatSession` | 2544-2568 | new-chat intent |
| `newThread` | 2586-2639 | mint + epoch guard |
| `deleteSession` | 2649-2724 | confirm-before-clear |
| `resolvePermission` | 2744-2788 | 2xx clears dialog |
| `resolveQuestion` | 2801-2847 | claim + reattach + cancel |
| `submitQuestion` | 2858-2922 | claim + validate + POST |
| `setInput` | 2924-2926 | one write |
| `send` | 2928-3133 | lease + handle + LAZY preflight |
| `stopStreaming` | 4455-4527 | container cancel |
| `onCleared` | 2031-2047 | detach only |

Private helpers and plumbing:

| Area | Functions |
|---|---|
| API / paths | `crushApi` 541, `workspacePathFor` 558, `engineStateDirFor` 564, `engineSupervisorFor` 568, `workspaceRoot` 3678 |
| State glue | `questionMatches` 659, `claimQuestionOperation` 664, `revertModelSelection` 1050, `engineReadyNow` 1104, `clearForNewThread` 2571, `updateStreaming` 4308, `appendReportRow` 4327, `finalizeStoppedRun` 4605, `updateAssistant` 4627 (dead) |
| Run / cancel | `abandonRun` 879, `applyPendingProviderIfIdle` 905, `onCancellationOutcome` 4538, `adoptLeaseState` 4570, `sessionChangeAllowed` 4593 |
| Bootstrap | `bootstrap` 1289, `doBootstrap` 1322, `attachEventStream` 1869, `freshWsOrCurrent` 1951, `reportCurrentSession` 1966 |
| Sessions | `findSessionToResume` 2059 |
| Models | `currentPersistedProvider` 2167, `currentProviderId` 2186 |
| Files | `collectFileChanges` 3709, `recordUnmeasuredTurn` 3768 |
| Stream | `streamSend` 3135, `awaitStream` 3821, `awaitServerCancel` 4260, `scheduleLateReportRefresh` 4371 |
| Class plumbing | `StopStream` 4633, `Factory` 4635, companion 4644 |

Suspend functions (8): `doBootstrap`, `findSessionToResume`,
`currentPersistedProvider`, `currentProviderId`, `streamSend`,
`collectFileChanges`, `awaitStream`, `awaitServerCancel`.

`viewModelScope.launch` sites (19): 1085, 1112, 1298 (bootstrap), 1970
(report session), 2006/2017/2022 (init collectors), 2087 (models), 2294
(model tap), 2399 (sessions), 2438 (open), 2595 (new thread), 2653 (delete),
2748 (permission), 2807/2874 (question, `UNDISPATCHED`), 3007 (send preflight,
`LAZY`), 3121 (stream, `LAZY`), 4375 (late report).

### 2.4 State-write map

73 `_state.update` sites. The concentration matters more than the total:

| Owner | Sites | Count |
|---|---|---:|
| `doBootstrap` | 1323, 1423, 1459, 1490, 1551, 1655, 1722, 1776, 1829, 1847 | 10 |
| `send` | 2944, 2965, 2966, 2968, 2987, 3018, 3026, 3105 | 8 |
| `deleteSession` | 2655, 2659, 2666, 2695, 2710 | 5 |
| `loadModels` | 2088, 2103, 2140, 2150 | 4 |
| `collectFileChanges` | 3712, 3721, 3725, 3739 | 4 |
| `loadSessions` | 2393, 2398, 2416 | 3 |
| `awaitStream` | 4121, 4142, 4166 | 3 |
| field initializers (`QuestionOperationController` callbacks) | 635, 640, 645 | 3 |
| `init` binding-blocked collector | 2025 | 1 |
| everything else | one or two each | 32 |

The most fragile cluster is `send`: it writes `isStreaming` six times
(2965/2966/2968/2987/3018/3026), and each write is a separate CAS. Moving the
preflight without moving all six creates a second streaming truth.

### 2.5 Container dependencies (119 references)

| Member | Refs | What it is |
|---|---:|---|
| `runLeases` | 22 (+1 KDoc) | P2 run-lease authority |
| `executionController` | 15 | process-scoped execution state |
| `EngineBinding` | 12 | binding type checks |
| `executionStore` | 8 | durable execution rows |
| `settingsRepository` | 8 | provider/model/permission settings |
| `runtimeFor` | 7 | per-instance supervisor/runtime |
| `executionEventAdapter` | 6 | SSE adapter/declarations |
| `activeProjectRef` | 5 | current project |
| `keySession` | 5 | decrypted key cache |
| `activeBinding` | 4 | Chat/Code binding |
| `reviewHistory` | 4 | turn cards |
| `connectionRegistry`, `engineGenerationOf`, `engineStateForKey`, `bindingSnapshot` | 2 each | identity/liveness |
| the rest | 1 each | ack store, stop requests, restore, start refusal, etc. |

The run-related quartet (`runLeases` + `executionController` +
`executionStore` + `executionEventAdapter`) is **51 references** (22+15+8+6). A
single `RunEvidencePort` / `RunLeasePort` pair would cover them for an extracted
interpreter without passing the whole container.

---

## 3. Seam analysis

Line numbers below are the working tree. "Writes" means direct ViewModel field
or `_state` writes, not engine/HTTP side effects.

### 3.1 Transcript projection - SAFE NOW

**Members:** `replayRow` (103), `mergeReplay` (150), `liveRowsForOpenSession`
(170), `lateReportRefreshDue` (195), `turnDenialNote` (254), `denialNoteText`
(262), `appendDenialNote` (275), `ChatMessage` (287), `PendingQuestion` (336),
`displayTitle` (368), and `ChatUiState` (378) as the adjacent pure data class.

**Reads/writes:** none. These are pure functions over parameters. The only
external type is `StreamMessage` and `ToolActivityParser` (105).

**Call-order invariants:** the functions encode them, not the caller:
replayed order first (150-156), live rows only for the same viewed session and
a run in flight (170-176), late refresh only when a report exists and the
replay changed (195-198), denial note once per turn (275-276).

**Interface needed:** none.

**State-sink verdict:** N/A.

**Testability:** already pinned by `ChatStateMergeTest`,
`ChatHistoryReplayTest`, `ChatSessionTranscriptGuardTest`,
`ChatDenialNoteTest`, `LateReportRefreshTest`. Moving the file does not change
one test import because the package stays the same.

**Expected reduction:** 174 display lines for the projection helpers + 37 for
`ChatMessage` + 40 for `PendingQuestion` and its question helpers + 135 for
`ChatUiState` = **~386 display lines** (about 120-140 code lines). This is the
single safest and largest mechanical win.

**Verdict: SAFE NOW.** One commit, existing tests only, no device pass needed.
Risk: none (pure declaration move).

### 3.2 File-change projection - SAFE NOW as a stateless helper; NEEDS
PREREQUISITE to move the fields

**Members:** `workspaceRoot` (3678), `collectFileChanges` (3709),
`recordUnmeasuredTurn` (3768); fields `workspaceSnapshot` (925), `collector`
(927), `runFileRoot` (3689), `turnStartedAtMs` (3697).

**Reads:** `workspaceSnapshot` (3710), `runFileRoot` (3733/3751/3769),
`turnStartedAtMs` (3754/3773), `wsId`/`sessionId`/`port` as fallbacks
(3720-3728), `container.activeProjectRef` (3679), `container.reviewHistory`
(3752/3770).

**Writes:** `_state.fileChanges` at 3400 (pre-POST clear), 3712, 3721, 3725,
3739; `workspaceSnapshot` at 3396-3399 (pre-POST capture) and cleared at 1846
(bootstrap), 2272 (provider switch), 2487 (open session), 2624 (new thread);
`runFileRoot` at 3149 and 3643; `turnStartedAtMs` at 3155.

**Invariants:** the root is frozen at `streamSend` entry (3144-3149) so a
project switch mid-turn cannot retarget the measurement; the before-image is
captured immediately before the POST (3385-3399); every failure leaves
`fileChanges = null`, never a one-sided diff (3703-3707, 3736-3741); the Review
card is recorded before the next capture replaces the snapshot (3746-3759).

**Interface needed:**

```kotlin
internal data class RunCapture(val root: File, val startedAtMs: Long)

internal sealed interface FileChangeOutcome {
    data class Measured(val set: FileChangeSet, val before: Map<String, String>,
                        val after: Map<String, String>) : FileChangeOutcome
    data object Unmeasured : FileChangeOutcome   // no before-image
    data object Unavailable : FileChangeOutcome  // lookup failed
}

internal class FileChangeProjector(
    private val collector: FileChangeCollector = FileChangeCollector(),
    private val reviewHistory: ReviewHistory,
) {
    fun captureBefore(root: File, previous: Snapshot?): Snapshot?
    suspend fun collect(capture: RunCapture, snapshot: Snapshot?,
                        identity: RunIdentity, api: CrushApi): FileChangeOutcome
}
```

**State-sink verdict:** return `FileChangeOutcome`; the ViewModel writes
`_state.fileChanges` and nothing else. This is safe: one writer, one truth.

**The trap:** do **not** move `workspaceSnapshot` into the projector as a
long-lived field unless every reset site (1846, 2272, 2487, 2624) calls
`projector.reset()`. A missed reset diffs the next turn against a stale
before-image, which is exactly the "agent rewrote a file" lie the comments warn
about. Keep the snapshot in the ViewModel, or make the projector own it and
update all four sites in the same commit.

**Second improvement:** replace `runFileRoot` + `turnStartedAtMs` with a local
`RunCapture` created in `streamSend` and passed to `collectFileChanges`. That
removes two `@Volatile` fields and the "cleared in the finally" lifecycle
entirely (3149/3155/3643).

**Expected reduction:** ~107 display lines for the functions plus the two
frozen fields and their annotations; net ~**-80** after the projector's own ~35
lines. The real benefit is testability on a temp filesystem and removing the
frozen-field lifecycle.

**Verdict: SAFE NOW** for the stateless projector + `RunCapture`; **NEEDS
PREREQUISITE** if the snapshot moves. Risk: low; medium if the snapshot's four
reset sites are missed.

### 3.3 Session controller - NEEDS PREREQUISITE

**Members:** `findSessionToResume` (2059), `reportCurrentSession` (1966),
`loadSessions` (2383), `openSession` (2433), `startChatSession` (2544),
`clearForNewThread` (2571), `newThread` (2586), `deleteSession` (2649).
Fields: `workspaces` (981), `port` (992), `wsId` (848), `sessionId` (849),
`sessionViewEpoch` (866), `pendingNewChatKey` (990),
`existingSessionWorkspace` (1034, dead), `activeRun` (835),
`workspaceSnapshot` (925).

**Reads:** all of the above, plus `container.activeBinding` (2549),
`container.setActiveProject` (2562), `container.runLeases` (4594),
`container.debugSessionListStallMs` (2402), `_state` (2505/2517).

**Writes:** `wsId` (2466/2611), `sessionId` (2470/2612/2707), `activeSessionId`
(2525/2631/2713), `sessionViewEpoch` (2437/2594), `pendingNewChatKey`
(2556/2566/2590/2597/2601), `workspaceSnapshot` (2487/2624), `_state` at 2069,
2393, 2398, 2416, 2505, 2572, 2627, 2710.

**Invariants:**
1. `reportCurrentSession` must land before a permission ask can reach this
   client (2472-2477 comment; 2614-2617).
2. `sessionViewEpoch` guards three writers - `openSession`, `newThread`, and
   the send preflight/stream insert (851-866; checks at 2450, 2607, 3102, 3172).
3. `pendingNewChatKey` is consumed only by a bootstrap that lands on the same
   instance (1797-1798; `consumesPendingNewChat` 4723-4724).
4. A delete is cleared only after the engine confirms it (2688-2722).
5. Opening a session clears the prompt and the diff of the session left behind
   (2505-2529).

**The pre-existing two truths.** `sessionId` (849) and
`_state.activeSessionId` (475) are the same fact stored twice and kept in sync
by call order at 2470/2525, 2612/2631, 2707/2713, 1812/1839. This is already a
split hazard; an extracted controller would create a *third* copy unless the
duplication is collapsed first. Recommend one private
`bindSession(ws, sid)` / `clearSession()` pair that writes both, or make
`activeSessionId` the only field and derive the send target from it **after**
checking the run-identity rule (a live run on A must keep using A even when the
view moved to B; P3 already freezes that in `RunIdentity`).

**Interface needed:** a `SessionGateway` over `list/messages/new/delete/
reattach/currentSession` (stateless), plus a `SessionSink` for the five state
clusters, or a `SessionBinder` that owns `wsId`/`sessionId` and exposes an
immutable `SessionBinding`. The controller must not start its own scope; the
ViewModel supplies `viewModelScope` per operation, exactly like
`QuestionOperationController` (`QuestionLifecycle.kt:37-111`).

**State-sink verdict:** a sink works only if it is the *only* writer of
`wsId`/`sessionId`/`activeSessionId`. If the ViewModel keeps writing `sessionId`
in `doBootstrap` (1812) and `send` (3110), the split creates two truths.

**Expected reduction:** ~369 display lines gross, ~250 net after ports/state.
**Verdict: NEEDS PREREQUISITE** - collapse the session-id duplicate, then
extract the stateless gateway (`findSessionToResume`, `reportCurrentSession`,
`loadSessions`) as a first, smaller slice. Do not move `openSession`/
`newThread`/`deleteSession` until the binding owner is decided. Risk:
medium/high (stale history, wrong send target, prompt-report ordering).

### 3.4 Model/provider coordinator - NEEDS PREREQUISITE, partial

**Members:** `observeProviderChanges` (1084), `loadModels` (2086),
`currentPersistedProvider` (2167), `currentProviderId` (2186), `setProvider`
(2217), `setModel` (2277), `revertModelSelection` (1050),
`applyPendingProviderIfIdle` (905); fields `engineVisibleIdsCache` /
`engineVisibleProviderId` (609-610), `engineVisionIdsCache` /
`engineVisionProviderId` (617-618), `modelSelection` (1042), `observedProvider`
(1059), `pendingProviderId` (896).

**Reads:** `_state.providerId`/`selectedModel`, `container.settingsRepository`
(1086/1686/2178/2369), `container.keySession` (2113/2266/2300), `secureKeys`
(530), `wsId`/`port` (2291-2292).

**Writes:** four caches, `modelSelection`, `observedProvider`,
`pendingProviderId`, `_state` at 1051, 2088, 2103, 2140, 2150, 2251, 2289; a
provider switch also nulls `wsId`/`sessionId`/`workspaces`/
`workspaceSnapshot` (2269-2272), stops the adapter (2273) and calls
`bootstrap()` (2274).

**Invariants:**
- A provider change during a run or an unresolved cancellation is deferred
  (`ProviderSwitchPolicy`, constructed at 2219-2228); reverting clears the
  deferral; applying resets the provider-scoped caches (2244-2249) and drops
  the cached key (2266).
- A model tap is generation-stamped; only the latest tap may settle or revert
  (2288-2307, 2350-2356).
- A tapped id is probed before it is written to both slots; the verified choice
  is persisted (2358-2370).

**Duplication with bootstrap:** the engine-visible filter and vision mapping
appear twice - bootstrap at 1588-1646 and `loadModels` at 2122-2139. A
`ProviderCatalogue` loader used by both removes the duplicate and makes the
"engine no longer knows this id" rule one function.

**Interface needed:**

```kotlin
internal data class CatalogueResult(
    val models: List<LiveZenModel>,
    val prices: Map<String, ModelPrice>,
    val visibleIds: Set<String>,
    val visionIds: Set<String>,
    val error: String?,
)

internal class ProviderCatalogue(private val zen: (String, String) -> ZenModelsApi) {
    suspend fun load(providerId: String, key: String,
                     engineProviders: List<ProviderInfo>): CatalogueResult
    fun filter(result: CatalogueResult, providerId: String): List<LiveZenModel>
}
```

**State-sink verdict:** `setProvider` is deliberately a reducer over six state
fields plus four lifecycle handles. Leave it in the ViewModel. Extract the
*loader/probe*, not the switch.

**Expected reduction:** ~80 display lines (dedupe + loader), not the full 283.
**Verdict: NEEDS PREREQUISITE** - do it with bootstrap in one change, or not at
all. A standalone model extraction leaves the duplicate logic and adds a port.
Risk: medium (provider switch and catalogue drift are device-proven).

### 3.5 Bootstrap coordinator - NEEDS PREREQUISITE; extract steps, not the
sequence

**Members:** `startEngine` (577), `bindEngine` (1122), `bindProject` (1182),
`onLockStateChanged` (1276), `onKeyAvailable` (1065), `bootstrap` (1289),
`doBootstrap` (1322-1859), `attachEventStream` (1869), `engineReadyNow`
(1104), `freshWsOrCurrent` (1951).

**Reads:** `instanceKey`, `port`, `wsId`, `sessionId`, `workspaces`,
`bindGeneration`, `keyBlocked`, `bootstrapping`, `locked`, `pendingNewChatKey`,
the engine-visible caches, `_state.selectedModel`, and nine container members
(`restoreLastBinding` 1336, `activeInstanceKey` 1337, `settingsRepository`
1391, `keySession` 1470, `runtimeFor` 1436/565, `executionEventAdapter` 1925,
`connectionRegistry` 959/1879, `engineRunInFlightFor` 1940, `activeProjectRef`
559 via `workspacePathFor`).

**Writes:** 10 `_state` sites (1323, 1423, 1459, 1490, 1551, 1655, 1722, 1776,
1829, 1847) plus `instanceKey` (1340), `port` (1341/1163/1209), `wsId`
(1790/1164/1210), `sessionId` (1812/1165/1211), `workspaces` (1791/1166/1212),
`bindGeneration` (1162/1216), `keyBlocked` (1489/1502), `pendingNewChatKey`
(1798).

**The order is the contract** (documented at 1504-1515 and 1800-1802):
1. restore/await the container binding before any instance-derived path
   (1324-1346);
2. resolve provider/permission mode from the persisted settings emission, not
   the mirror (1357-1409);
3. `openWorkspace` (1443) before the slow catalogue/probe;
4. read the key for that provider (1470); fail closed on a blank key (1471-1501);
5. early `ensureAgentReady` only when a model is already selected (1526-1536);
6. fetch engine `/providers` (1585), the catalogue (1610), retry once (1618-1623),
   probe (1697);
7. re-apply the model and treat "workspace not found" as re-open (1737-1770);
8. resume or mint the session last (1793-1820);
9. publish ready, clear prompts/file changes, `loadModels`, attach the stream
   LAST (1843-1851), report the session (1856), then `loadSessions`/
   `openSession` (1857-1858).

**Why a single `ChatBootstrap` class is the wrong target:** it would need eight
ports (workspace manager, catalogue, key session, provider catalog, settings,
session, event transport, execution evidence), own eight mutable fields, and
call back into session and model collaborators. That is a screen-level state
holder depending on other screen-level state holders - the pattern the Android
docs explicitly caution against (section 7.1). It also moves the one thing that
must stay reviewable in one place: the order.

**What is extractable:** the *steps*, as suspend functions returning immutable
outcomes:
- `WorkspaceOpener.open(path, stateDir, mode, provider, engineVersion)` ->
  `OpenedWorkspace` / throws `PermissionPolicyException`;
- `ProviderCatalogue.load(...)` -> `CatalogueResult`;
- `AgentHandshake.ensure(key, provider, model, mainAgent)` ->
  `AgentReadiness` (already `CrushSession.ensureAgentReady`);
- `SessionResumer.pick(ws)` -> `Session?` (this is `findSessionToResume`);
- `EngineVersion` read + `EngineProtocol.permissionWireFor`.
`doBootstrap` then keeps the sequence, the `if` branches and the state writes,
and drops to roughly 300-350 display lines.

**State-sink verdict:** an outcome type (`Ready`, `KeyBlocked`,
`ProviderUnavailable`, `PolicyRejected`, `Refused`) is the right contract, but
the ViewModel must be the one that turns it into `ChatUiState`. A coordinator
that writes `_state` directly is a second writer.

**Expected reduction:** ~180-250 display lines (not 538), because most of
`doBootstrap` is already orchestration over `CrushSession`/`WorkspaceManager`.
**Verdict: NEEDS PREREQUISITE**, and only in slices tied to a product change.
Risk: high (the ordering contract is the product).

### 3.6 Run streamer - split it at the frame loop; NOT the run path

**Members:** `send` (2928-3133), `streamSend` (3135-3666), `awaitStream`
(3821-4243), `awaitServerCancel` (4260-4298), `updateStreaming` (4308-4317),
`appendReportRow` (4327-4351), `scheduleLateReportRefresh` (4371-4426),
`stopStreaming` (4455-4527), `onCancellationOutcome` (4538-4563),
`finalizeStoppedRun` (4605-4625).

**Reads:** `_state.pendingPermission`/`pendingQuestion` (3910-3912),
`_state.reasoningDisplay` (4044-4047), `activeRun` (2225, 4388, 4460),
`pendingCancellation` (4539), `instanceKey`, `port`, `wsId`, `sessionId`,
`eventConnection`/`eventRouter` (3354-3366), `workspaces` (3013/3088),
`handle.*`, `identity.*`, `container.runLeases` (14 sites), and the
execution/evidence trio (23 sites: 13 controller + 8 store + 2 adapter).

**Writes:** `activeRun` (3000, 880, 2045), `pendingCancellation` (4503, 4541),
`runFileRoot`/`turnStartedAtMs` (3149/3155/3643), `handle.bubbleId` (3163),
`handle.dispatchedSubAgent` (4033), `_state` at 2944, 2965, 2966, 2968, 2987,
3018, 3026, 3105, 3164, 3400, 3562, 3570, 4121, 4142, 4166, 4294; plus
`updateStreaming` (4041/4087/4197), `appendReportRow` (4095) and
`finalizeStoppedRun` (4607).

**Invariants:**
- Stop before POST suppresses the POST (`mayPost` 3224/3288/3409; `StopAction`
  `RunHandle.kt:249-258`), and a Stop after the identity is frozen cancels
  exactly that identity (4492).
- The lease is acquired before any work (2983) and released only when the run
  ends (3128); a CANCELLING lease is never released locally (3545-3555).
- Identity is frozen once, before the POST (3251-3270); every later consumer
  uses it (3929, 4183, 4272).
- A parked prompt suspends the idle race (3910-3915); an unanswered prompt has
  its own ceiling and an awaited server cancel (3860-3895, 4260-4298).
- `run_complete` is matched strictly by run id; a foreign id is counted and
  ignored (4177-4232).
- `finish(error)` is a confirmed failure and must be written durably before the
  UI claims a terminal state (3973-4014).
- The engine republishes whole messages; tools are merged per call id across
  LLM steps (`RunHandle.kt:150-192`).
- The turn's `finally` finalises the bubble, collects files, applies a deferred
  provider switch, and schedules the late report (3533-3665).

**The split line:** `send`/`streamSend` are *screen* orchestration: lease,
preflight, workspace/session selection, durable evidence, POST, ack, file
changes, provider switch, late report. `awaitStream` is a *frame interpreter*:
parse, project, park prompts, enforce timeouts, interpret terminal frames. Move
the second, keep the first.

**Interface needed (frame interpreter):**

```kotlin
internal interface RunStateSink {
    fun bubble(transform: (ChatMessage) -> ChatMessage)
    fun report(message: StreamMessage)
    fun permission(request: PermissionRequest, autoDeny: Boolean)
    fun question(question: PendingQuestion)
    fun stopNotice(text: String)
}

internal interface RunViewSource {
    fun promptOpen(): Boolean
    fun reasoningDisplay(): ReasoningDisplay
}

internal interface RunEvidencePort {
    suspend fun applyFinishError(executionId: String, runId: String,
                                 generation: Long, error: String): ConfirmedApply
    fun markTerminal(executionId: String, lifecycle: ExecutionLifecycle, reason: String)
    fun retire(runId: String)
}

internal sealed interface RunTermination {
    data object Completed : RunTermination
    data object Stopped : RunTermination
    data class Failed(val message: String) : RunTermination
}

internal class RunFrameInterpreter(
    private val sink: RunStateSink,
    private val view: RunViewSource,
    private val evidence: RunEvidencePort,
    private val cancelOnExpiry: suspend (RunHandle, RunIdentity) -> Unit,
    private val agentInfo: suspend (Int, String) -> AgentInfo?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleMs: Long = 60_000,
    private val idleExtensionsMax: Int = 3,
    private val promptWaitMs: Long = 600_000,
) {
    suspend fun interpret(events: Flow<CrushEvent>, runId: String, handle: RunHandle,
                          identity: RunIdentity, executionId: String?,
                          generation: Long?): RunTermination
}
```

`RunStateSink` has exactly the five shapes the current code needs; the
ViewModel implements it by calling `updateStreaming`, `appendReportRow`,
`_state.update`, and the existing `resolvePermission` for the auto-deny path.
That keeps **one** `_state` writer. `RunViewSource` covers the two reads that
are not on `handle`/`identity`. `RunEvidencePort` is a thin adapter over the
three container members; it is the only new indirection with a real test payoff.

**State-sink verdict:** yes for the interpreter, with narrow callbacks - not a
generic `update { }` sink. A generic sink would let the interpreter write any
field and would make the ordering comments unenforceable.

**What must stay in `send`/`streamSend`:** the LAZY preflight and stream jobs,
lease acquire/release, identity freeze, durable intent/ack, the POST, the
`finally` that finalises files/provider/late report, and the bubble creation.
These are the single-owner run facts.

**Testability:** `awaitStream` already takes `Flow<CrushEvent>` (3822), which is
the hardest part of a fake source. What blocks tests today: hard-coded timeouts
(4679, 4712), direct `System.currentTimeMillis()` (3876, 4196), direct
`crushApi` (3929), and direct `_state`/`container` access.

**Expected reduction:** ~340 display lines / ~200 code lines. **Verdict: NEEDS
PREREQUISITE** (clock, sink, evidence port, event source, characterization
tests). **NOT WORTH IT** for `send`/`streamSend` as a whole. Risk: high (the
cancellation/frame-attribution defect class).

### 3.7 Permissions and questions - NOT WORTH IT

**Members:** `questionOps` (628-657), `questionMatches` (659), `claimQuestionOperation`
(664), `resolvePermission` (2744), `resolveQuestion` (2801), `submitQuestion`
(2858), `PendingQuestion` (336).

**Reads/writes:** five `_state` sites (635/640/645/2785/2865),
`workspaces`/`port`, `questionOps`.

**Invariants:** only a 2xx grant clears the dialog (2774-2786); a failed grant
leaves it open; a question claim is synchronous and identity-checked
(`QuestionLifecycle.kt:53-61`); stale identities are revalidated after
reattach (2810-2819, 2877-2886).

Most of the parsing/answering logic is already out
(`QuestionBatchParser`, `QuestionAnswerBuilder`, `QuestionOperationController`).
What remains is 170 lines of sequencing and security decisions. Extracting it
would add a port and touch the security path for no measurable size win.

**Expected reduction:** ~140 display lines if fully moved; the benefit does not
justify the security-path risk. **Verdict: NOT WORTH IT.** Risk: medium
(security path) for low size benefit.

### 3.8 Additional seam: event transport - NEEDS PREREQUISITE, low priority

`attachEventStream` (1869-1948, 80 lines) is already flagged by
`ExecutionEventAdapter.kt:38-40` as a future seam: "It does NOT own a socket
(that remains with ChatViewModel until the transport seam is moved in a later
A1 slice)." It has zero `_state` writes, but it owns five mutable fields
(`eventRouter`, `eventConnection`, `connectionIdentity`,
`registeredConnectionKey`, `reclaimedBySupersession`) that `streamSend` reads at
3354-3366. A `ChatEventTransport` owning those five is coherent, but it is a
state-cluster move, not a UI-logic extraction. Do it only if the transport is
being changed anyway (e.g. reconnection policy). **NEEDS PREREQUISITE / low
priority.** Expected: ~-80 display if the transport moves; zero if it does not.
Risk: medium (connection identity/reconnect ladder).

---

## 4. Blockers

Distinguish **"needs an interface"** (the coupling can be expressed) from
**"must stay"** (moving it creates a second owner/truth).

| # | Blocker | Evidence | Class | Consequence |
|---|---|---|---|---|
| B1 | `_state` is a private `MutableStateFlow` with 73 update sites | 620-621 | Must stay | Any collaborator writing it is a second writer. Allow only typed callbacks. |
| B2 | `sessionId` and `_state.activeSessionId` duplicate one fact | 849 vs 475; sync at 2470/2525, 2612/2631, 2707/2713 | Needs interface | A session controller would create a third copy. Collapse first. |
| B3 | `runFileRoot`/`turnStartedAtMs` frozen lifecycle | 3689/3697; set 3149/3155; cleared 3643 | Needs interface | Replace with a per-run `RunCapture` value; no field. |
| B4 | `pendingNewChatKey` one-shot bound to an instance | 990; set 2556/2566/2590/2597; consumed 1797-1798 | Must stay | The decision to mint is a bootstrap/binding fact. Pass the value, keep the consumption. |
| B5 | Four separate concurrency guards | `bindGeneration` 1003, `sessionViewEpoch` 866, `modelSelection` 1042, `bootstrapping` 1055 | Must stay (decision) | Each guards a different writer set. A collaborator may read them; only one place may advance them. |
| B6 | `activeRun` is the single Stop input | 835; set 3000; read 2225/4460; cleared 880/2045 | Must stay | A streamer owning its own `activeRun` is a second run truth. The handle may move with the frame loop; the "current run" pointer may not. |
| B7 | `onCleared` is deliberately detach-only | 2031-2047 ("detach only; process transport stays") | Must stay | A collaborator with its own scope can outlive or cancel the wrong work. |
| B8 | B2 key retry depends on engine-state changes only | `keyBlocked` 1012; `onKeyAvailable` 1065-1068; bootstrap 1289 | Must stay | Moving it without the retry trigger reintroduces "unlock did not recover". |
| B9 | `Context` + self-constructed `CrushApi` | 525, 530, 541-542 | Needs interface | Blocks any JVM/Robolectric VM test and violates the official "no Context in VM" guidance. |
| B10 | Timeouts/wall clock are private constants and direct calls | 4679, 4688, 4698-4700, 4712; `System.currentTimeMillis` 3876/4196 | Needs interface | No fast, deterministic stream test is possible until injected. |
| B11 | 73 `_state.update` calls encode field ownership in call order | section 2.4 | Needs interface | A generic sink loses the ownership rule; typed deltas are required. |
| B12 | No test constructs the ViewModel | section 6 | Needs prerequisite | Every extraction of `send`/`doBootstrap`/`awaitStream` is device-only today. |

### 4.1 Additional lifecycle couplings

- **Lock is an input, not a chat concern.** `locked` (1263) is set by
  `onLockStateChanged` (1276) and checked at the top of `bootstrap` (1293).
  Moving either the flag or the check into a collaborator would split the
  "no privileged work while locked" boundary.
- **Provider switch is deferred at run exit.** `pendingProviderId` (896),
  `applyPendingProviderIfIdle` (905), the run-exit call (3650) and the
  cancellation-outcome call (4548) form one policy. Keep together.
- **The outcome collector lives in `init`.** 2001-2029 starts three
  `viewModelScope` collectors in the constructor, including the cancellation
  outcome (2018). The Android docs warn against launching async work in a
  ViewModel `init` (section 7.1); this is a pre-existing deviation, not
  something a split should copy. If a collaborator needs the outcome stream,
  the ViewModel should own the collection and forward it.
- **`hostState` combines `_state` with four container flows** (698-752). It is
  the one place where chat state and binding/engine state are joined. Moving it
  would require re-establishing that "never combine a new binding with the old
  engine's state" guarantee (`ChatHostInputs.kt:83-98`).

---

## 5. What must NOT be split

1. **`ChatUiState` and `_state`.** One state object, one writer. This is also
   the official guidance ("use a single UI state object to handle states that
   are related to each other").
2. **`dispatch` and the public contract.** It is exhaustive by construction
   (765-817) and is the only action entry point. A second dispatcher would
   break the "no silent no-op" property.
3. **`activeRun` / `pendingCancellation` / `RunHandle`.** The handle may move
   with the frame loop; the current-run pointer may not (B6).
4. **`onCleared`.** Detach-only semantics are load-bearing for the
   "run survives screen death" contract (2031-2047).
5. **Binding identity and generation decisions.** `instanceKey`,
   `bindGeneration`, `EngineRebind` (1160-1167), `bindProject` (1182-1252).
   The container is the authority (`AppContainer.kt:791-818`); the ViewModel
   mirror exists to survive process death (555-556).
6. **`pendingNewChatKey` + `consumesPendingNewChat`.** The one-shot is the fix
   for "a project transcript under a chat-pool binding" (`NewChatBootstrapTest`
   KDoc). Pass the value; keep the consumption decision in bootstrap.
7. **`keyBlocked` + `onKeyAvailable`.** B2's retry trigger.
8. **`sessionViewEpoch`.** One epoch guarding three writers. Per-collaborator
   epochs reintroduce the "other session's chats transferred" bug class.
9. **The bootstrap sequence.** Extract steps; keep the order in one function.
10. **The `send` preflight and lease/identity freeze.** Stop-before-POST and
    freeze-before-POST are the two invariants the P1-05/P3 work exists for.

---

## 6. Testability

### 6.1 What is covered today

There is **no test that constructs `ChatViewModel`**. The chat suite tests pure
functions, the content layer, and the container separately:

| Test | Pins |
|---|---|
| `ChatStateMergeTest` | `mergeReplay` id dedupe/order |
| `ChatHistoryReplayTest` | `replayRow` role/finish-error/report rules |
| `ChatSessionTranscriptGuardTest` | `liveRowsForOpenSession` scoping |
| `ChatDenialNoteTest` | `turnDenialNote`/`appendDenialNote` |
| `LateReportRefreshTest` | `lateReportRefreshDue` |
| `NewChatBootstrapTest` | `consumesPendingNewChat` key matching |
| `ProviderSwitchPolicyTest` | the switch reducer decisions |
| `QuestionOperationControllerTest` | claim/identity/execute lifecycle |
| `RunHandleTest` | freeze/stop/mayPost/tool merge |
| `EngineRebindTest` | port/generation reset decision |
| `SessionContinuityTest` | **a mirror** of the send decision, not the real code |
| `ChatDispatchTest`, `ChatHostCallbackTest`, `ChatHostInputsTest` | dispatch + host wiring |
| `ChatViewStateTest`, `ChatContent*Test` | pure projection and content |
| `AppContainerRunLeaseGuardTest`, `Execution*Test`, `RunLeaseRegistryTest` | container/lease/evidence |

`SessionContinuityTest` is the clearest test-debt example: it re-implements
`chooseSessionId` (37-40) instead of calling the ViewModel's real decision, so
it can pass while the ViewModel regresses.

### 6.2 What is not covered

`send`, `streamSend`, `awaitStream`, `doBootstrap`, `openSession`,
`setProvider`, `setModel`, `deleteSession`, `stopStreaming` have **zero**
automated end-to-end coverage. Their proof is the device matrix
(`docs/evidence/GATE-REPORT.md`; the P4 six-cell matrix). A green suite cannot
catch a reordering in these functions.

### 6.3 Can the existing tests host a fake streamer?

No, for five concrete reasons:

1. `awaitStream` is private (3821) and has no seam.
2. It writes `_state` directly at 4121/4142/4166 and through
   `updateStreaming`/`appendReportRow`.
3. It calls `resolvePermission` for the chat-pool auto-deny (4136), which
   launches its own coroutine.
4. It calls `crushApi(identity.port).agentInfo(...)` (3929) and the
   `ExecutionStore`/`Controller`/`Adapter` directly.
5. The timeouts are private constants (4679/4712) and the prompt clock reads
   `System.currentTimeMillis()` (3876), so `runTest` virtual time cannot drive
   them.

The positive half: `awaitStream` already accepts `Flow<CrushEvent>` (3822), and
`RunHandle`/`RunIdentity` are immutable inputs. After the `RunStateSink`/
`RunViewSource`/`RunEvidencePort`/`Clock` seams, a `MutableSharedFlow<CrushEvent>`
in a plain JVM test can drive the interpreter with no Android at all.

### 6.4 Characterization tests required before touching the run/bootstrap path

These should be written against the **current** behaviour, ideally after the
`CrushApiFactory` seam (6.5), so they run on the JVM:

1. **Stop before POST:** send, stop during preflight, assert no POST, lease
   `CANCELLED(nothing_posted)`, `isStreaming=false`, no bubble.
2. **Stop after freeze:** assert one `requestCancellation`, a second Stop is a
   no-op, and only the owned bubble is finalised.
3. **Preflight re-attach failure:** no POST, `isStreaming=false`, bootstrap or
   deferred-provider applied (3013-3028).
4. **Epoch moved during preflight:** no POST, lease released, no rows inserted
   (3102-3106).
5. **Foreign `run_complete`:** ignored with bounded logging; the real id
   finalises tools and ends the turn (4177-4232).
6. **`finish(error)` durable write:** applied/duplicate/conflict map to the
   right terminal states (3973-4014).
7. **Idle expiry:** busy engine extends up to 3 times; not busy cancels; the
   cancel POST is awaited (3916-3953).
8. **Parked prompt:** no idle cancel while a prompt stands; the prompt ceiling
   cancels and ends the turn (3860-3895).
9. **Permission:** chat pool auto-denies and appends one denial note per turn;
   a project parks; a blank id is dropped (4102-4147).
10. **Question batch:** set, clear previous operation, reject a stale answer
    (4149-4173).
11. **Tool merge:** step 2's frame does not erase step 1's rows; `finished`
    alone does not complete; `tool_result` does (4024-4090).
12. **Sub-agent report:** inserted above the bubble, deduped by message id
    (4327-4351); late refresh stops on session/stream/generation/transcript
    change (4380-4423).
13. **Bootstrap order:** workspace before catalogue; key before init; re-open on
    "workspace not found"; pending new chat only on the matching instance
    (1504-1858).
14. **B2 retry:** `keyBlocked` only when ciphertext exists; `onKeyAvailable`
    retries only then (1483-1502, 1065-1068).
15. **Provider switch during a run:** deferred, applied at run exit, reverted
    when switching back (2217-2275, 3650, 4548).

This is a substantial harness (15 scenarios). It is the reason the run/bootstrap
extractions must be gated, not the reason to avoid the safe file moves.

### 6.5 The missing injection point

`crushApi(port, key)` constructs `CrushApi(port, socketPath = EngineSockets.socketPath(context, key))`
(541-542). `CrushApi` already accepts `baseUrlOverride` for MockWebServer
(`CrushApi.kt:90-133`; `CrushApiRestTransportTest.kt:155-167`), but the
ViewModel cannot receive it. Adding a constructor parameter

```kotlin
private val apiFactory: (Int, String) -> CrushApi = { port, key -> crushApi(port, key) }
```

is a one-line, behaviour-preserving seam that unlocks JVM/Robolectric
ViewModel tests for every scenario in 6.4. It is the highest-value prerequisite
in this report and should be Phase 0, before any extraction.

---

## 7. External sources

### 7.1 Official Android guidance

**ViewModel is a screen-level state holder, not a general-purpose class.**

> "The `ViewModel` class is a business logic or screen level state holder. It
> exposes state to the UI and encapsulates related business logic."
>
> - <https://developer.android.com/topic/libraries/architecture/viewmodel>

> "use ViewModels as implementation details of a screen level state holder.
> Don't use them as state holders of reusable UI components such as chip groups
> or forms."
>
> - same page, "Best practices"

> "Don't pass ViewModels to other classes, functions or other UI components."
>
> - same page, "Best practices"

This supports the report's core shape: one ViewModel, extracted **plain
classes**, never extracted ViewModels.

**State holders can be smaller than a screen, but a screen-level holder must not
depend on another screen-level holder.**

> "State holders come in various sizes depending on the scope of the
> corresponding UI elements that they manage, ranging from a single widget like
> a bottom app bar to a whole screen or a navigation destination."
>
> - <https://developer.android.com/topic/architecture/ui-layer>

> "Regardless of its size or scope, every UI element has a 1:1 relationship with
> its corresponding state holder."
>
> - <https://developer.android.com/topic/architecture/ui-layer/stateholders>

> "State holders are compoundable ... a screen level state holder can depend on
> a UI logic state holder."
>
> **Caution:** "it wouldn't make sense a screen level state holder depends on
> another screen level state holder. If you're in this scenario, reconsider your
> screens and state holders."
>
> - same page, "State holders are compoundable"

This is the strongest official constraint against a `ChatBootstrap` that depends
on a `SessionController` that depends on a `RunStreamer`. It also permits the
frame interpreter: it is a **per-run** UI-logic holder with a shorter lifetime.

**One UI state object for related facts.**

> "Use a single UI state object to handle states that are related to each other.
> This leads to fewer inconsistencies and it makes the code easier to
> understand. If you expose the list of news items and the number of bookmarks
> in two different streams, you might end up in a situation where one was
> updated and the other was not."
>
> - <https://developer.android.com/topic/architecture/ui-layer>, "Additional
> considerations"

This rules out per-seam `StateFlow`s and a generic state sink that lets several
owners write unrelated fields.

**Use cases exist to split a large ViewModel.**

> "Use a domain layer. Recommended in big apps ... Use a domain layer with use
> cases if you need to reuse business logic that interacts with the data layer
> across multiple ViewModels, or you want to simplify the business logic
> complexity of a particular ViewModel."
>
> - <https://developer.android.com/topic/architecture/recommendations>

> "It avoids large classes by allowing you to split responsibilities."
>
> - <https://developer.android.com/topic/architecture/domain-layer>

> "each use case should only have responsibility over a single functionality,
> and they should not contain mutable data. You should instead handle mutable
> data in your UI or data layers."
>
> - same page

This is first-party support for extracting the **stateless** loaders (catalogue,
session gateway), and a first-party warning against extracting a stateful
"session controller" as if it were a use case.

**ViewModel hygiene this codebase already violates.**

> "Keep ViewModels independent of the Android lifecycle. ... Don't pass
> `Activity`, `Context`, or `Resources` as a dependency."
>
> - <https://developer.android.com/topic/architecture/recommendations>

`ChatViewModel` holds `Context` (525) and constructs `SecureKeyStore`/`CrushApi`
from it (530, 541). This is a real defect the split can fix *for free* with the
API factory / environment seam, without touching behaviour.

> "Don't use the `viewModelScope` to run requests that last for 5 seconds or
> more. Instead, enqueue them as deferred or long-running work with
> WorkManager."
>
> - <https://developer.android.com/topic/architecture/ui-layer/state-production>

The chat SSE read routinely runs minutes. P2 already moved the *cancel* to the
container; a future direction is a container-owned run executor. That is a
larger architectural change than a split and is **not** recommended here. It is,
however, a reason not to pretend the current `viewModelScope` streamer is
textbook architecture.

> "Don't launch asynchronous operations in the `init` block or constructor of a
> `ViewModel`."
>
> - same page

`ChatViewModel` does exactly this at 2001-2029. A split should not repeat it.

**Compose: the ViewModel is the lowest common ancestor here.**

> "You should hoist UI state to the lowest common ancestor between all the
> composables that read and write it. You should keep state closest to where it
> is consumed."
>
> - <https://developer.android.com/develop/ui/compose/state-hoisting>

> "the `ViewModel` is the source of truth and **lowest common ancestor** for UI
> state."
>
> - <https://developer.android.com/develop/ui/compose/architecture>

For the chat screen, the lowest common ancestor of transcript, composer,
permission dialog, model sheet and session list is the `ChatViewModel`. That is
the structural argument for keeping one state object there.

### 7.2 GitHub precedents

These are real, current paths verified against the repositories on 2026-12-13.

**1. `android/nowinandroid` - plain state holder for UI logic.**

- `app/src/main/kotlin/com/google/samples/apps/nowinandroid/ui/NiaAppState.kt`
  (<https://github.com/android/nowinandroid/blob/main/app/src/main/kotlin/com/google/samples/apps/nowinandroid/ui/NiaAppState.kt>)
  is a `@Stable` plain class holding navigation, offline state and unread
  counts. It is created by `rememberNiaAppState` and tested by
  `app/src/testDemo/kotlin/.../ui/NiaAppStateTest.kt`.
- `feature/topic/impl/src/main/kotlin/com/google/samples/apps/nowinandroid/feature/topic/impl/TopicViewModel.kt`
  (<https://github.com/android/nowinandroid/blob/main/feature/topic/impl/src/main/kotlin/com/google/samples/apps/nowinandroid/feature/topic/impl/TopicViewModel.kt>)
  is a small screen VM with its own test.

The official state-holder doc uses this exact `NiaAppState` as its example of
extracting UI logic out of a composable. It proves the *plain class* shape, not
a multi-ViewModel split.

**2. `android/architecture-samples` - one ViewModel per destination, shared
repository.**

- `app/src/main/java/com/example/android/architecture/blueprints/todoapp/tasks/TasksViewModel.kt`
  (<https://github.com/android/architecture-samples/blob/main/app/src/main/java/com/example/android/architecture/blueprints/todoapp/tasks/TasksViewModel.kt>)
- `.../taskdetail/TaskDetailViewModel.kt`,
  `.../addedittask/AddEditTaskViewModel.kt`,
  `.../statistics/StatisticsViewModel.kt`

Each destination has one VM and one `UiState`; the shared truth is the
repository, injected into every VM (the `TasksViewModel` constructor injects
`TaskRepository` and `SavedStateHandle`).
The split axis is **navigation destination**, not concern-within-a-screen.

**3. `android/compose-samples` (JetNews) - one `uiState` per screen, repository
injected.**

- `JetNews/app/src/main/java/com/example/jetnews/ui/interests/InterestsViewModel.kt`
  (<https://github.com/android/compose-samples/blob/main/JetNews/app/src/main/java/com/example/jetnews/ui/interests/InterestsViewModel.kt>)

`InterestsViewModel` exposes one `StateFlow<InterestsUiState>` and delegates
every mutation to `InterestsRepository` (one `InterestsUiState`, one
`StateFlow`). It is the sample the
official state-production doc cites for `combine` + `stateIn`.

**4. Production: Firefox - a process-scoped store plus per-concern reducers.**

- `android-components/components/browser/state/src/main/java/mozilla/components/browser/state/store/BrowserStore.kt`
  (<https://github.com/mozilla-mobile/firefox-android/blob/main/android-components/components/browser/state/src/main/java/mozilla/components/browser/state/store/BrowserStore.kt>)
- `.../reducer/BrowserStateReducer.kt` and the sibling reducers
  (`TabListReducer.kt`, `ContentStateReducer.kt`, `SearchReducer.kt`, ...)
  (<https://github.com/mozilla-mobile/firefox-android/tree/main/android-components/components/browser/state/src/main/java/mozilla/components/browser/state/reducer>)

`BrowserStore` is 1.7 KB because it delegates to `Store` with
`BrowserStateReducer::reduce`:

> "The only way to change the [BrowserState] inside [BrowserStore] is to
> dispatch an [Action] on it."

This is the strongest precedent for "one state tree + many pure reducers". It is
also a **caution**: the store is app-global, not screen-scoped, and it replaces
ViewModels rather than sitting beside them. Copying it would be a rewrite of the
chat layer's state model, not a split.

**5. Production: Signal-Android - giant screen files still exist, but logic is
pushed into repositories/controllers.**

- `app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationViewModel.kt`
  (~35 KB)
  (<https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationViewModel.kt>)
- `.../ConversationRepository.kt` (~43 KB)
  (<https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationRepository.kt>)
- `.../ChatInputController.kt` (~4 KB) and `.../ChatReactionOverlayController.kt`
  (~11 KB)
  (<https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ChatInputController.kt>)
- `.../ConversationFragment.kt` is **235,924 bytes** - a reminder that even a
  mature production app tolerates a huge screen file.

The pattern: the ViewModel is ~900 lines, the business logic is in a 43 KB
repository, and UI concerns are in small controllers. It is *repository/use-case
extraction*, not "many ViewModels".

**6. Production: Bitwarden - a 3,167-line screen ViewModel with an explicit
action/state protocol and extracted handlers.**

- `app/src/main/kotlin/com/x8bit/bitwarden/ui/vault/feature/vault/VaultViewModel.kt`
  is 3,167 lines and 119,391 bytes
  (<https://github.com/bitwarden/android/blob/main/app/src/main/kotlin/com/x8bit/bitwarden/ui/vault/feature/vault/VaultViewModel.kt>).
  It extends `BaseViewModel<VaultState, VaultEvent, VaultAction>`, routes every
  event through `handleAction`, and is annotated
  `@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")`.
- `.../handlers/VaultHandlers.kt`
  (<https://github.com/bitwarden/android/blob/main/app/src/main/kotlin/com/x8bit/bitwarden/ui/vault/feature/vault/handlers/VaultHandlers.kt>)
  and `.../model/` + `.../util/VaultDataExtensions.kt` hold the extracted
  projection logic.

This is the closest production analogue to `ChatViewModel`: one screen, one
state, one action handler, extracted helpers, and a team that knowingly accepts
a 3,000-line VM. It argues for **protocol + helpers**, not for splitting into
multiple VMs.

### 7.3 What this guidance says about extracting reducers/use cases

- **First-party:** use cases for reusable/stateless business logic; plain state
  holders for UI logic; one screen VM; one UI state; compoundable holders with
  shorter lifetimes.
- **Not first-party:** Redux-style reducers and process-scoped stores (Firefox's
  `Store`/`BrowserStateReducer`) are a library/app pattern, not Android
  architecture guidance. Label them **precedent**, not prescription.
- **Not first-party:** Bitwarden's `BaseViewModel` action/event protocol is an
  app-level convention. Label it **precedent**.

### 7.4 What contradicts the proposed split

1. **The samples split by destination, not by concern.** NIA,
   architecture-samples and JetNews all have one VM per navigation destination.
   `ChatViewModel` is already that VM. The proposed split is *inside* one
   destination, for which the official docs allow plain state holders but offer
   few large-scale examples.
2. **Official caution against screen-level -> screen-level dependencies.** A
   `SessionController` + `BootstrapCoordinator` + `RunStreamer` hierarchy is
   exactly that. It is the main reason this report rejects the prior Step 4/5
   shapes.
3. **Single UI state.** Per-seam `StateFlow`s or a generic sink conflict with
   "use a single UI state object" and risk the exact inconsistency the doc
   warns about.
4. **Large production files survive.** Signal's `ConversationFragment` is
   235 KB; Bitwarden's `VaultViewModel` is 3,167 lines. File size alone is not a
   correctness bug, and a split is not free.
5. **Compose lowest-common-ancestor.** For this screen the LCA is the
   ViewModel. Moving state into lower, per-seam holders without a clear owner
   can create two sources of truth.

---

## 8. Target architecture

### 8.1 Principles

1. **One ViewModel, one `ChatUiState`, one writer.**
2. **Collaborators are plain classes, constructed per ViewModel, never owning a
   `CoroutineScope`.** This is the existing `QuestionOperationController` shape
   (`QuestionLifecycle.kt:37-111`).
3. **The container keeps lease/cancel/identity/evidence authority**
   (`AppContainer.kt:636-643`; `RunLeaseRegistry.kt:37-47`; `RunIdentity.kt:8-14`).
4. **A collaborator may own a mutable field only if the ViewModel no longer
   reads or writes it.** Otherwise it receives a value.
5. **Collaborators return immutable outcomes; the ViewModel applies state.**
   The one exception is the frame loop, which uses narrow per-field callbacks
   for latency, not a generic sink.

### 8.2 File layout (same package, so no import churn)

```
ui/screens/chat/
  ChatViewModel.kt          # class, dispatch, hosts, send/stream/stop, bootstrap sequence
  ChatUiState.kt            # ChatUiState (+ fileChangesLabel)          [Phase 1]
  ChatMessage.kt            # ChatMessage, PendingQuestion              [Phase 1]
  ChatTranscript.kt         # 7 pure projection helpers                 [Phase 1]
  ChatFileChanges.kt        # RunCapture, FileChangeOutcome, projector  [Phase 2]
  ChatCatalogue.kt          # CatalogueResult, ProviderCatalogue        [Phase 3]
  ChatSessions.kt           # SessionBinding, SessionGateway            [Phase 4]
  ChatRunStream.kt          # RunStateSink/View/Evidence, interpreter   [Phase 5]
```

The package stays `com.crush.mobile.ui.screens.chat`. `ChatContent.kt` and the
tests import the same names.

### 8.3 Interfaces (concrete shapes)

```kotlin
// ChatSessions.kt (stateless gateway; the VM keeps the ids)
internal class SessionGateway(
    private val api: (Int, String) -> CrushApi,
    private val manager: () -> WorkspaceManager?,
    private val port: () -> Int?,
) {
    suspend fun list(): List<Session>
    suspend fun resumeCandidate(ws: String): String?
    suspend fun report(clientId: String, ws: String, sid: String?)
}

// ChatCatalogue.kt (used by bootstrap AND loadModels)
internal class ProviderCatalogue(
    private val zen: (String, String) -> ZenModelsApi,
) {
    suspend fun load(providerId: String, key: String,
                     engineProviders: List<ProviderInfo>): CatalogueResult
    fun visible(result: CatalogueResult, providerId: String): List<LiveZenModel>
}

// ChatRunStream.kt (per-run; created inside streamSend)
internal class RunFrameInterpreter(
    private val sink: RunStateSink,
    private val view: RunViewSource,
    private val evidence: RunEvidencePort,
    private val cancelOnExpiry: suspend (RunHandle, RunIdentity) -> Unit,
    private val agentInfo: suspend (Int, String) -> AgentInfo?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleMs: Long = 60_000,
    private val idleExtensionsMax: Int = 3,
    private val promptWaitMs: Long = 600_000,
) {
    suspend fun interpret(
        events: Flow<CrushEvent>, runId: String, handle: RunHandle,
        identity: RunIdentity, executionId: String?, generation: Long?,
    ): RunTermination
}
```

`RunStateSink` / `RunViewSource` / `RunEvidencePort` are defined in the same
file (section 3.6). `RunEvidencePort.applyFinishError` returns the real
`ConfirmedApply` so the interpreter keeps the existing stale/conflict branching.
The ViewModel creates one sink per run inside `streamSend`, after the handle
exists:

```kotlin
// inside streamSend, after `handle` and `identity` are known
val runSink = object : RunStateSink {
    override fun bubble(transform: (ChatMessage) -> ChatMessage) =
        updateStreaming(handle, transform)
    override fun report(message: StreamMessage) = appendReportRow(handle, message)
    override fun permission(request: PermissionRequest, autoDeny: Boolean) {
        if (autoDeny) {
            _state.update { it.copy(pendingPermission = request,
                messages = appendDenialNote(it.messages,
                    turnDenialNote(handle.turnId, request.toolName))) }
            resolvePermission(allow = false)
        } else {
            _state.update { it.copy(pendingPermission = request) }
        }
    }
    override fun question(question: PendingQuestion) = _state.update {
        it.copy(pendingQuestion = question, questionError = null,
                questionOperation = null)
    }
    override fun stopNotice(text: String) = _state.update { it.copy(stopNotice = text) }
}
```

A per-run adapter object avoids passing the whole ViewModel and keeps the
`handle` binding explicit. This is the same shape as
`QuestionOperationController`'s callbacks, so the codebase already accepts it.

### 8.4 State ownership after the split

| Fact | Owner after split | Everyone else |
|---|---|---|
| `ChatUiState`/`_state` | ViewModel | callbacks/outcomes only |
| `activeRun`, `pendingCancellation` | ViewModel | `RunHandle` passed as a value |
| `RunIdentity`, lease, cancel outcome | `AppContainer.runLeases` | read-only queries / ports |
| execution evidence | `ExecutionController`/`ExecutionStore` | `RunEvidencePort` |
| `instanceKey`, `bindGeneration`, `port` | ViewModel (mirror of container) | values passed to helpers |
| `sessionId` / `activeSessionId` | **one of them**, plus a single binder | `SessionBinding` value |
| `runFileRoot`, `turnStartedAtMs` | per-run `RunCapture` local | passed to the projector |
| `workspaceSnapshot` | ViewModel (or projector with all reset sites) | snapshot value |
| event connection identity | `ChatEventTransport` (if ever) or VM | router/connection queried |
| provider/model caches | ViewModel | `CatalogueResult` |
| pending new chat intent | ViewModel | value into bootstrap |
| lock state | `MainActivity`/`AppContainer` | `onLockStateChanged` input |

### 8.5 Communication model: why not a generic state sink

A `ChatStateSink { fun update(transform: (ChatUiState) -> ChatUiState) }` is
technically one truth (`MutableStateFlow` CAS), but it is the wrong abstraction:

- It lets every collaborator write every field, destroying the ownership
  comments that are the only current guard.
- It cannot express "the streamer may update its own bubble, but not
  `pendingPermission`" or "the projector may set `fileChanges`, but not
  `isStreaming`".
- It conflicts with the official "only sources or owners of data should update
  the data they expose".

Use typed deltas instead:

| Collaborator | Contract |
|---|---|
| `FileChangeProjector` | returns `FileChangeOutcome`; VM sets `fileChanges` |
| `SessionGateway` | returns lists/sessions; VM sets `sessions`/`activeSessionId` |
| `ProviderCatalogue` | returns `CatalogueResult`; VM sets `models`/caches |
| `RunFrameInterpreter` | five narrow callbacks; VM applies them |
| `RunEvidencePort` | fire-and-forget evidence; no UI state |

This keeps one writer and still removes the logic.

### 8.6 What the file looks like afterward

| Phase | File lines | Main remaining content |
|---|---:|---|
| Today | 4,725 | everything |
| 1 (pure moves) | ~4,340 | class + bootstrap + run + sessions + models |
| 2 (file changes) | ~4,235 | + stateless projector |
| 3 (catalogue) | ~4,155 | + deduped catalogue |
| 4 (session gateway) | ~4,065 | + stateless gateway |
| 5 (frame interpreter) | ~3,725 | + per-run interpreter |
| bootstrap steps | ~3,525 | sequence + state writes + dispatch |

That is a **~24% display-line reduction** and a **~20-25% reduction in code
inside the ViewModel** (roughly 2,560 -> 2,000 code lines), concentrated in the
frame loop, projection and bootstrap sub-steps. It is worth doing for
testability; it is not a transformation into a small class.

---

## 9. Phased plan

Each phase is one commit, one gate. Do not combine phases. The order is chosen
so every behaviour-changing step is preceded by a test/observability step.

### Phase 0 - prerequisites (no extraction)

**0.1 `CrushApiFactory` seam.** Add a constructor parameter with the current
behaviour as default (section 6.5). This unlocks MockWebServer/Robolectric VM
tests. Risk: low. No device pass (default path unchanged).

**0.2 Collapse the session-id duplicate.** Introduce one private
`bindSession(ws, sid)` / `clearSession()` pair that writes `wsId`, `sessionId`
and `activeSessionId` together, and route 2470/2525, 2612/2631, 2707/2713,
1812/1839 through it. At the same time, extract the "reuse the held session"
decision (3087-3088) into a pure function and make `SessionContinuityTest` call
it instead of its mirror. Risk: medium; gate on the session tests plus a device
switch/new/delete pass. This is a prerequisite for Phase 4.

**0.3 Remove dead state.** Delete `existingSessionWorkspace` (1034 and its five
writes), `updateAssistant` (4627), `awaitingPermission` (2791). Risk: low;
`updateAssistant`/`awaitingPermission` have no callers. This is a free ~20-line
reduction and removes a stale "second truth".

**0.4 (only if Phase 5 is planned) Clock/timeout injection.** Replace the
private constants at 4679/4688/4698-4700/4712 and the two
`System.currentTimeMillis()` reads inside `awaitStream` (3876/4196) with
constructor parameters/clock. Default values preserve production behaviour.
Risk: low.

**Gate for Phase 0:** existing 139 suites / 1,248 tests green; no device pass
for 0.1/0.3; one device pass for 0.2.

### Phase 1 - pure declarations out (SAFE NOW)

- Move `replayRow`, `mergeReplay`, `liveRowsForOpenSession`,
  `lateReportRefreshDue`, `turnDenialNote`, `denialNoteText`,
  `appendDenialNote` to `ChatTranscript.kt`.
- Move `ChatMessage` and `PendingQuestion` to `ChatMessage.kt`.
- Move `ChatUiState` to `ChatUiState.kt`.
- Keep the package.

**Expected:** 4,725 -> ~4,340 (-385 display, ~-120-140 code).
**Risk:** low (pure move).
**Gate:** existing tests only (`ChatStateMergeTest`, `ChatHistoryReplayTest`,
`ChatSessionTranscriptGuardTest`, `ChatDenialNoteTest`,
`LateReportRefreshTest`, `ChatViewStateTest`). No device pass.
**Stop point if:** the build has unrelated changes; do not bundle.

### Phase 2 - file-change projector (SAFE NOW as stateless)

- Add `RunCapture`, `FileChangeOutcome`, `FileChangeProjector`.
- Replace `runFileRoot`/`turnStartedAtMs` with a local `RunCapture` created at
  `streamSend` entry and passed to `collectFileChanges`.
- Keep `workspaceSnapshot` in the ViewModel for this phase.
- Move `recordUnmeasuredTurn` into the projector (it already owns the Review
  card data).

**Expected:** 4,340 -> ~4,235 (-105 display, ~-55 code).
**Risk:** low/medium (pre-POST snapshot and Review card ordering).
**Gate:** `FileChangeCollectorTest`, `FileReverterTest`, a new mid-turn
project-switch unit test, and one device turn that edits a file (Review card
must still show the right diff). This is the first phase that needs a device
check.

### Phase 3 - catalogue loader (NEEDS PREREQUISITE, pair with a product change)

- Add `ProviderCatalogue` and `CatalogueResult`.
- Make `doBootstrap` STEP 2 and `loadModels` call it; delete the duplicated
  filter/vision mapping (1588-1646 vs 2122-2139).
- Keep `setProvider`/`setModel` in the ViewModel.

**Expected:** ~-80 display, ~-50 code.
**Risk:** medium (provider switch and catalogue drift are device-proven
behaviours).
**Gate:** `ModelChoiceTest`, `ProviderSwitchPolicyTest`, a new fake-API
catalogue test, and a device pass for fresh boot + provider switch + one model
tap.

### Phase 4 - session gateway (NEEDS PREREQUISITE)

- Add the stateless `SessionGateway` (`list`, `resumeCandidate`, `report`).
- Move `findSessionToResume` and `reportCurrentSession` first; keep
  `openSession`/`newThread`/`deleteSession` in the ViewModel until the binding
  owner is decided.
- Only after 0.2, consider a `SessionBinder` that owns `wsId`/`sessionId`.

**Expected:** ~-90 display for the gateway slice; ~-250 if the binder follows.
**Risk:** medium/high (session-not-found, re-attach, permission-report order).
**Gate:** `SessionContinuityTest` **rewritten to call the real function**,
`ChatSessionTranscriptGuardTest`, `NewChatBootstrapTest`, and a device pass for
new chat, switch, delete, and project switch.

### Phase 5 - frame interpreter (NEEDS PREREQUISITE; the one real class win)

- Add `RunStateSink`, `RunViewSource`, `RunEvidencePort`, `RunTermination`,
  `RunFrameInterpreter`.
- Move the `awaitStream` body (3821-4243) into `interpret`; `awaitServerCancel`
  becomes the `cancelOnExpiry` callback (or moves too, with a lease port).
- Keep `send`/`streamSend`/`stopStreaming` and the `finally` in the ViewModel.
- Do not move `updateStreaming`/`appendReportRow`; the sink calls them.

**Expected:** 4,065 -> ~3,725 (-340 display, ~-200 code).
**Risk:** high (the P4/epoch and cancellation defect class lives here).
**Gate:** all 15 characterization tests from 6.4, plus the six-cell P4 matrix
(`docs/evidence/2026-12-13-p4-failure-matrix/SUMMARY.md`) and a normal turn on
API 29. This is the only phase where the device matrix is mandatory before
merge.

### Phase 6 - bootstrap steps (optional, only with a product reason)

- Extract `WorkspaceOpener`, `AgentHandshake`, `SessionResumer` as suspend
  functions returning outcomes.
- Keep the sequence and all state writes in `doBootstrap`.
- Do not create a `ChatBootstrap` class.

**Expected:** ~-200 display, ~-100 code.
**Risk:** high (the ordering contract is the product).
**Gate:** `BootstrapOrderTest`, `WorkspacePermissionPolicyTest`,
`OnboardingProviderPersistTest`, plus fresh install / provider switch / project
open device passes.

### Stop point

**Stop after Phase 2 unless a product change already touches the next area.**
Phase 1 is free. Phase 2 is the last change that is both safe and clearly worth
it. Phases 3-4 pay off only when the area is already being changed. Phase 5 is
justified only by a streaming defect or a deliberate testability investment with
a device window. Phase 6 is the highest-risk and lowest-size win; it should wait
for a concrete bootstrap bug.

A useful trigger rule: **extract when the extraction is the smaller half of a
change you already have to make.** A standalone refactor of `doBootstrap` or
`streamSend` is the highest-risk change in this repository (the prior risk doc's
conclusion still holds).

---

## 10. Risks and mitigations

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Two truths for `sessionId`/`wsId` | High if Phase 4 is rushed | Stale history under the wrong chat; wrong send target | Phase 0.2 first; one binder; no collaborator copy |
| Stale before-image | Medium | Fake file diff ("agent rewrote a file") | Keep `workspaceSnapshot` in VM, or update all four reset sites |
| Lost ordering invariant in bootstrap | High if Phase 6 is a class | Workspace reap, wrong provider, wrong session | Extract steps only; keep the sequence; device pass |
| Cancellation regression | High if Phase 5 moves preflight | Duplicate run / phantom stop / orphan engine | Keep lease/identity in `streamSend`; 15 characterization tests; P4 matrix |
| State emission regression | Medium | Compose recomposes the whole transcript per frame | Keep `ChatMessage` `@Immutable`; one `_state`; do not split streams |
| `onCleared` scope leak | Medium | Work outlives VM or cancels the wrong work | No collaborator scopes; pass `viewModelScope` per call |
| Test-only behavior drift | Medium | Green suite, broken device | Characterization on the *real* code, not mirrors |
| Merge-conflict magnet | High | Rebase pain during a long split | One phase per commit; short-lived branch |
| Device cost | High | Each phase needs a manual pass | Bundle phases 1+2 into one device pass; gate 5 separately |

### 10.1 Why not a big-bang split

A big-bang split would move `ChatUiState`, `wsId`, `sessionId`, `port`,
`activeRun`, `runFileRoot` and the bootstrap sequence at once. Every one of
those has a reader in another seam; the first missed reader is a two-truth bug.
The phase order is deliberately "pure first, stateful last".

### 10.2 Why not multiple ViewModels

- The screen is one navigation destination; official guidance says one
  screen-level VM.
- `ChatScreen` would need a second `viewModel()` call and a way to join two
  `ChatUiState`s; `hostState`'s coherent binding+engine snapshot (698-752)
  would have to span both.
- `activeRun`/`onCleared`/the lease are per-screen lifecycle facts; two VMs
  would need a shared owner, which is the container again.
- No sample in section 7.2 does this for a single screen.

---

## 11. Confidence and unresolved questions

**Confidence:**
- **High:** member inventory, counts, call graph, P2/P3 delta, the coupling map,
  and the "safe now" verdicts for Phases 1-2. These are direct code reads.
- **Medium:** the external-pattern fit. The official docs support plain state
  holders and use cases, but none of the cited samples splits a single screen
  this deeply. Firefox/Bitwarden are analogies, not templates.
- **Low:** behaviour preservation for `send`/`streamSend`/`doBootstrap` without
  a device pass. There is no VM-level integration test today, and the P4 matrix
  is the only proof of the run path.

**Unresolved questions:**
1. **Can a Robolectric VM harness actually drive `send`?** The `CrushApiFactory`
   seam makes it theoretically possible, but `AppContainer` constructs
   supervisors, Room, DataStore and Keystore. `AppContainerBindingTest` and
   `AppContainerRunLeaseGuardTest` already use Robolectric, so it is plausible;
   it has not been attempted. Budget 1-2 days before committing to Phase 5.
2. **Should `sessionId` or `activeSessionId` be the single truth?** The engine
   target and the viewed session can diverge during a run; P3's `RunIdentity`
   protects the in-flight turn, but the next send must follow the view. Phase
   0.2 must decide, and the decision needs a device test (switch during a run).
3. **Does `ChatUiState` need to stay in the VM file for Compose stability?**
   No indication; it is a plain data class and `ChatViewState.toViewState`
   already projects it. Moving it is source-compatible.
4. **Is `ChatMessage` reused outside chat?** Only `Review` writes turn cards
   (`ReviewHistory`), not `ChatMessage`. The transcript move is chat-local.
5. **Will the `RunEvidencePort` adapter be testable without a fake Room?**
   `ExecutionController`/`ExecutionStore` already have JVM tests
   (`ExecutionControllerTest`, `ExecutionRoomRoundtripTest`), so a fake port is
   feasible; the adapter is three calls.
6. **Does the engine's 60s foreground bash cap interact with the interpreter's
   60s idle window?** The P4 notes record a 60s cap unless the model sets
   `auto_background_after`. The interpreter's `STREAM_IDLE_MS` is also 60s;
   this is a product-level interaction, not a split question, but it must be
   in the Phase 5 device script.

---

## 12. Post-cleanup addendum (comment diet)

The owner asked to remove the worthless comments and then reevaluate. The
cleanup was applied to `ChatViewModel.kt` only (no code lines changed):

- removed **30** empty `//` separator lines;
- removed **3** pure restatements of the next statement
  (`A new attempt invalidates any previous refusal reason`,
  `Clear any previous failure banner...`, `expected: normal end of turn`);
- removed **1** duplicate one-line KDoc above `stopStreaming` (the full KDoc
  immediately below it is authoritative);
- rewrote **1** stale comment that still described the pre-P2
  `reportRunInFlight` stop path as the authority.

| Metric | Before | After |
|---|---:|---:|
| Display lines | 4,725 | **4,688** |
| Comment lines | 1,979 (41.9%) | **1,942 (41.4%)** |
| Code lines | 2,564 | **2,564** |

**What did not qualify as worthless:** 1,942 of the original 1,979 comment
lines (98.1%) state an invariant, a measured defect history, an ordering
constraint, a fail-closed rule, or a public API contract. Removing them would
delete the project's only in-code record of why several guards exist (for
example the 60 s idle deadline's three measured specimens, the workspace-reap
ordering, and the P2 cancellation ordering). That conflicts with the repository
rule that comments carry hard-won facts, so they were kept.

**Reevaluation:** the split verdict is unchanged. Comment stripping removed
1.7% of the file and **zero code**; every phase estimate is ~37 display lines
lower than section 8.6, and the ViewModel is still ~2,564 code lines. The
constraint is code, not prose.

If the goal is a visually smaller file rather than a safer one, the next
available lever is **moving** the long historical narratives (43 blocks longer
than 10 lines) into a `docs/chatviewmodel-invariants.md` and leaving one-line
invariants plus doc pointers in code. That is an editorial move, not a
deletion, and is not part of the phased code plan below. The phased extraction
(Phase 0/1/2 first) remains the only change that reduces code.

Verification for the cleanup: full `:app:testDebugUnitTest` after the edits —
**BUILD SUCCESSFUL**, 139 suites / 1,248 tests / 0 failures (comment-only
change).

### 12.1 Phase 1 result (landed on `chatviewmodel-split`)

Phase 1 was applied on a separate branch (`chatviewmodel-split`, commit
`0490421`); the hardening baseline it builds on was fast-forwarded to `main` as
`0290844` and CI passed.

| Metric | Before Phase 1 | After Phase 1 |
|---|---:|---:|
| `ChatViewModel.kt` display lines | 4,688 | **4,257** |
| `ChatViewModel.kt` comment lines | 1,942 | **1,660** |
| `ChatViewModel.kt` code lines (approx.) | 2,564 | **~2,431** |
| New `ChatTranscript.kt` | - | 198 |
| New `ChatMessage.kt` | - | 107 |
| New `ChatUiState.kt` | - | 144 |

The moved declarations stay in the same package, so no call site, test import
or Compose stability annotation changed. Verification:
`:app:testDebugUnitTest --tests "com.crush.mobile.ui.screens.chat.*"` —
**33 classes / 340 tests / 0 failures**. Only two wire helpers
(`JsonObject.firstText`, `QUESTION_ID_KEYS`) became `internal` because the
remaining stream loop still reads a question batch id.

Phase 2 (the stateless file-change projector) is the next step and is the last
one classified SAFE NOW; it needs a device turn that edits a file before it can
be merged.

### 12.2 Phase 2 result (landed on `chatviewmodel-split`)

Commit `5e6130c` extracts the file-change pipeline:

- `ChatFileChanges.kt` (125 lines): `RunCapture(root, startedAtMs)`,
  `FileChangeOutcome` (`Measured` / `Unmeasured` / `Unavailable`) and
  `FileChangeProjector`, which owns the diff, the Review card and the
  fail-closed rules.
- `ChatViewModel.kt`: **4,257 → 4,187 display lines**; the `runFileRoot` and
  `turnStartedAtMs` `@Volatile` fields are gone, replaced by one per-run
  `RunCapture` value created at `streamSend` entry.
- The ViewModel keeps the pre-turn `workspaceSnapshot` slot and the single
  `_state.fileChanges` write. A failed lookup records no card; no before-image
  records the "not measured" card; cancellation propagates.

Verification: `:app:testDebugUnitTest --tests
"com.crush.mobile.ui.screens.chat.*" --tests "com.crush.mobile.domain.file.*"`
— **38 classes / 420 tests / 0 failures**, including four new projector tests
(no snapshot, measured identity, lookup failure, cancellation).

This is the plan's **stop point**: Phase 1 + Phase 2 remove ~500 display lines
and the per-run file-capture lifecycle; Phase 3+ need a product reason or the
Phase 0 characterization harness.

The Phase 2 device pass is **PASS** (2026-12-14, API 29 `bbf8ca69`): a real
`write logscan/reviewcheck.txt` turn confirmed `RUN_COMPLETE`, the rail showed
“1 file changed +1 -0” with that file as `new`, and Review recorded the same
turn with Revert/Export. Evidence:
[`docs/evidence/2026-12-14-chatviewmodel-split/SUMMARY.md`](../evidence/2026-12-14-chatviewmodel-split/SUMMARY.md).
The branch is still intentionally unmerged; merging is a separate decision.


### 12.3 Phase 0 result and latest-baseline merge

Commit `f01e8c4` lands the safe Phase 0 prerequisites:

- **0.1 `apiFactory` seam:** `ChatViewModel` takes a `(port, instanceKey) ->
  CrushApi` factory whose default is the real UDS client. Production behaviour
  is unchanged; a JVM/Robolectric test can inject a MockWebServer-backed client.
- **0.3 dead state removed:** write-only `existingSessionWorkspace` (and its
  assignments), the uncalled `awaitingPermission` getter and `updateAssistant`
  helper, plus the imports they kept alive.

`ChatViewModel.kt`: **4,187 → 4,154 display lines**; chat suite **34 classes /
344 tests / 0 failures**.

The branch was then merged with `v2-16-planning-baseline` at `81ca7ce`
(quarantine-bound fix `3e9e4f3`, Stop/unwind fix `1f3c001`, device evidence
`81ca7ce`) in merge commit `ccab13a` — clean, no conflicts. Merged-tree
verification (`chat.*` + `RunLeaseRegistryTest` + `ProcessDeathRecoveryTest`):
**36 classes / 373 tests / 0 failures**.

Still open before Phase 4/5: **0.2** collapse `sessionId` vs
`_state.activeSessionId` (one binder, rewrite `SessionContinuityTest` to call
the real function), and **0.4** inject the clock/timeouts into the stream loop.
Both are behaviour-gated by a device pass, so they are not started here.

### 12.4 Phase 0.4 result and latest-baseline merge (2026-12-16)

Commit `441bd49` injects the clock and the stream deadlines into
`ChatViewModel`:

- constructor seams `clock`, `sendTimeoutMs`, `streamIdleMs`,
  `idleExtensionsMax`, `promptWaitMs`, defaulting to the existing constants and
  `System::currentTimeMillis`;
- `System.currentTimeMillis()` and the timeout constants inside `streamSend` /
  `awaitStream` now read those seams, so a deterministic test can drive the
  frame loop with virtual time.

The branch was then merged with `v2-16-planning-baseline` at `0bbafee` (option-c
cancel contract, cancel fault seam, two stop-path fixes) in merge commit
`49904cf` — clean, no conflicts. Merged-tree verification (`chat.*` +
`RunLeaseRegistryTest` + `ProcessDeathRecoveryTest` + `FaultHooksTest` +
`AppContainerRunLeaseGuardTest`): **38 classes / 396 tests / 0 failures**.
`ChatViewModel.kt` is 4,211 display lines after the merge.

Remaining before Phase 4/5: **0.2** collapse `sessionId` vs
`_state.activeSessionId` into one binder (the field collapse is device-gated;
only the pure-decision extraction lands without a device pass). 0.2 and the
already-landed 0.4 unlock the session gateway and frame interpreter.

### 12.5 Phase 3 (partial) + Phase 0.2 safe slice

Commit `aa879c5`:

- **Phase 3, shared catalogue filter:** `ChatCatalogue.kt` adds
  `filterEngineCatalogue(models, visibleIds, visionIds, label)`, used by both
  `doBootstrap` and `loadModels`. It replaces the duplicated hide-retired-ids +
  vision-mapping blocks; an empty/absent visible set keeps the raw list and
  catalogue order is preserved. `ChatCatalogueTest` pins drop/order, vision
  mapping, empty and absent visible sets (4 tests).
- **Phase 0.2, safe slice:** `ChatSessions.kt` adds inline
  `heldSessionId(existing, mint)`; the send preflight calls it, and
  `SessionContinuityTest`'s reuse half now calls the production function rather
  than a private mirror.

`ChatViewModel.kt`: 4,211 → **4,197 display lines**. Verification:
`:app:testDebugUnitTest --tests "com.crush.mobile.ui.screens.chat.*"` —
**35 classes / 348 tests / 0 failures**.

Deliberately NOT done without a device pass: the full `sessionId` vs
`_state.activeSessionId` field collapse (remaining 0.2), a `ProviderCatalogue`
loader class, the `SessionGateway` (Phase 4), and the `RunFrameInterpreter`
(Phase 5). Those change runtime ordering/identity behaviour and the owner asked
to postpone device verification.

### 12.6 Phase 4 stateless slice (session gateway)

Commit `858b0f5` (Phase 4, stateless slice) adds `SessionGateway` to
`ChatSessions.kt`:

- `list(port, ws)` — the engine listing; a failed read degrades to empty
  (the caller's honest-unavailable state is unchanged);
- `report(port, ws, clientId, sid)` — the current-session POST with the proven
  4-quick + 8-slower retry cadence, retrying ONLY the client-not-attached race;
- `pickResumeSession(list)` — newest session with content, else newest, else
  null.

`findSessionToResume`, `reportCurrentSession` and `loadSessions` call the
gateway; the ViewModel still owns session ids, `sessionViewEpoch` and every
`_state` write. `SessionGatewayTest` pins the resume picker (4 tests).
`ChatViewModel.kt`: 4,197 → **4,167 display lines**; chat suite **36 classes /
352 tests / 0 failures**.

Still deliberately not implemented without the device pass / characterization
harness: the stateful `SessionBinder` and the full `sessionId` vs
`activeSessionId` collapse (0.2), and the `RunFrameInterpreter` (Phase 5, the
highest-risk change — it needs the 15 characterization scenarios and the
six-cell P4 matrix before merge).

### 12.7 Phase 0.2 full + Phase 5 (run frame interpreter)

Commit `f38afda` completes the remaining code phases:

- **0.2 full:** `sessionId` is a read-only getter over
  `ChatUiState.activeSessionId`. Every former private-field write became a
  state write: engine/binding resets, provider switch and workspace-gone clear
  `activeSessionId`; bootstrap now publishes the minted or resumed session as
  `activeSessionId` (previously the resumed branch kept the old state value);
  `openSession`/`newThread`/send publish through their existing state updates;
  `deleteSession` compares against the single truth. The duplicate private copy
  is gone.
- **Phase 5:** `ChatRunStream.kt` (284 lines) holds `RunFrameInterpreter`,
  `RunStreamSink` and `StopStream`. `awaitStream` in the ViewModel is a thin
  per-run sink wrapper (auto-deny/project permission handling, question state,
  finish-error evidence, expiry cancel, lease `onRunComplete`). The frame loop,
  tool accumulation, prompt parking, idle/prompt deadlines and terminal frame
  interpretation moved out. `RunFrameInterpreterTest` adds 4 characterization
  pins (assistant+complete, foreign complete ignored, finish-error routing,
  idle-expiry cancel).

`ChatViewModel.kt`: 4,167 → **3,855 display lines** (4,725 before the split).
Chat suite: **37 classes / 356 tests / 0 failures**.

Device verification is deliberately pending owner approval: 0.2 changes when
`activeSessionId` is cleared/published in reset/bootstrap paths, and Phase 5
moves the run loop, so the project-switch/new/delete pass and the six-cell P4
matrix are required before merge. Phase 6 (bootstrap step extraction) remains
optional and is not started.

## 13. Sources

### Official Android documentation

1. ViewModel overview - <https://developer.android.com/topic/libraries/architecture/viewmodel>
2. UI layer - <https://developer.android.com/topic/architecture/ui-layer>
3. State holders and UI state - <https://developer.android.com/topic/architecture/ui-layer/stateholders>
4. State production - <https://developer.android.com/topic/architecture/ui-layer/state-production>
5. Architecture recommendations - <https://developer.android.com/topic/architecture/recommendations>
6. Domain layer - <https://developer.android.com/topic/architecture/domain-layer>
7. Compose state hoisting - <https://developer.android.com/develop/ui/compose/state-hoisting>
8. Architecting Compose UI - <https://developer.android.com/develop/ui/compose/architecture>

### GitHub (verified paths, 2026-12-13)

9. Now in Android architecture journey -
   <https://github.com/android/nowinandroid/blob/main/docs/ArchitectureLearningJourney.md>
10. `NiaAppState.kt` -
    <https://github.com/android/nowinandroid/blob/main/app/src/main/kotlin/com/google/samples/apps/nowinandroid/ui/NiaAppState.kt>
11. `TopicViewModel.kt` -
    <https://github.com/android/nowinandroid/blob/main/feature/topic/impl/src/main/kotlin/com/google/samples/apps/nowinandroid/feature/topic/impl/TopicViewModel.kt>
12. Architecture samples, todoapp -
    <https://github.com/android/architecture-samples/tree/main/app/src/main/java/com/example/android/architecture/blueprints/todoapp>
13. `TasksViewModel.kt` -
    <https://github.com/android/architecture-samples/blob/main/app/src/main/java/com/example/android/architecture/blueprints/todoapp/tasks/TasksViewModel.kt>
14. JetNews `InterestsViewModel.kt` -
    <https://github.com/android/compose-samples/blob/main/JetNews/app/src/main/java/com/example/jetnews/ui/interests/InterestsViewModel.kt>
15. Firefox `BrowserStore.kt` -
    <https://github.com/mozilla-mobile/firefox-android/blob/main/android-components/components/browser/state/src/main/java/mozilla/components/browser/state/store/BrowserStore.kt>
16. Firefox `BrowserStateReducer.kt` -
    <https://github.com/mozilla-mobile/firefox-android/blob/main/android-components/components/browser/state/src/main/java/mozilla/components/browser/state/reducer/BrowserStateReducer.kt>
17. Signal `ConversationViewModel.kt` -
    <https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationViewModel.kt>
18. Signal `ConversationRepository.kt` -
    <https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ConversationRepository.kt>
19. Signal `ChatInputController.kt` -
    <https://github.com/signalapp/Signal-Android/blob/main/app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ChatInputController.kt>
20. Bitwarden `VaultViewModel.kt` -
    <https://github.com/bitwarden/android/blob/main/app/src/main/kotlin/com/x8bit/bitwarden/ui/vault/feature/vault/VaultViewModel.kt>
21. Bitwarden `VaultHandlers.kt` -
    <https://github.com/bitwarden/android/blob/main/app/src/main/kotlin/com/x8bit/bitwarden/ui/vault/feature/vault/handlers/VaultHandlers.kt>

### Repository files

22. `docs/chatviewmodel-risk.md`
23. `docs/evidence/GATE-REPORT.md`
24. `docs/evidence/2026-12-13-p4-failure-matrix/SUMMARY.md`
25. `docs/evidence/2026-12-13-foundation-hardening/IMPLEMENTATION-REPORT.md`
