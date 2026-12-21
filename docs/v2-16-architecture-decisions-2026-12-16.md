# V2.16 architecture decisions — A3 / D3-X1 / D4 (2026-12-16)

These decisions close the owner-decision items left open in the 2026-12-16
audit. They implement the simplest contract supported by the X1/P0-E1 and
P0-E3 evidence; no speculative protocol or new execution system was added.

## A3 / D3 — Prompt identity and parked-prompt durability

### Evidence base (X1 / P0-E1, `docs/archive/v2/V2-16-ENGINE-CONTRACT.md`)

| Field / behaviour | Source | Status per X1 |
|---|---|---|
| Question batch id, question ids | engine | observed on wire |
| `session_id` on `question_batch_request` | engine | verified; frame also carries `tool_call_id` |
| `permission_request` fields | engine | `id`, **`session_id`**, `tool_call_id`, `tool_name`, `description`, `action`, `params`, `path` |
| Republish to new client on live engine | engine | **Yes** — new SSE client + `POST /current-session` receives the same parked `question_batch_request` with identical batch/question ids |
| Engine survival after app process death | device/ROM | **No** — app kill kills both app and engine children on the archive device; prompt is lost with the engine |
| Answer replay | engine | same-request replay safe (`resolved:true` then `resolved:false`); true lost-ack not fault-injected |
| Read-back | history | textual only, proven for `yes_no` (`tool_call_id` + `User answered: ...`) |
| Cancel replay | engine | idempotent (`resolved:true` then `resolved:false`); `is_error:true` tool result on release |

### D3 decision (parked-prompt durability)

**Chosen:** *Live republish + strict correlation; no app-side prompt
persistence for recovery; ambiguous refusals only.*

1. A live engine may republish a parked prompt when a client re-reports the
   session (`POST /current-session` already retried by the chat controller).
2. Prompts are **never auto-answered**. An app process death drops the in-memory
   prompt; startup recovery reconciles the durable execution row fail-closed
   (`UNKNOWN`/`AMBIGUOUS`, never inferred stopped/answered). A prompt
   republished later has no active execution to own it and is treated as
   ambiguous (below).
3. Cancel is the only non-ownership release; it is workspace-scoped and
   idempotent.

Why not the alternatives: app-side persistence of raw prompts/answers would
add sensitive payload storage and a second recovery authority without being
needed for the observed live-republish case; relying on engine survival after
process death is false on the measured ROM.

### A3 decision (prompt identity + ambiguous handling)

Implemented in `execution/PromptIdentity.kt`:

- **Owned** iff the frame's `session_id` is non-blank, matches exactly one
  currently active execution on that session (`RUNNING` lease with the frozen
  run id), and the owner's engine generation equals the current engine
  generation.
- **Ambiguous** if session is missing, no active execution matches, multiple
  executions match, or the generation changed. Ambiguous prompts:
  - are never attached to `pendingPermission`/`pendingQuestion`;
  - cannot be answered or auto-denied by the app (including the Chat pool);
  - set a visible `ambiguousPrompt` state rendered as a snackbar;
  - can only be released by explicit Stop/workspace cancel or left to the
    engine ceiling.
- `PendingQuestion` carries `sessionId` + `toolCallId` provenance;
  `PermissionRequest` already has `sessionId` + `toolCallId`; for a correlated
  prompt the tool call id is persisted to `executions.prompt_ref` through a
  guarded exact-identity DAO write (`ExecutionStore.recordPromptRef`: live
  ACKED/CANCELLING row, exact run + generation; stale/terminal rows untouched).
- `ExecutionReconciler`: D3's old `DEFERRED recovery:prompt_ambiguous_deferred_to_D3_A3`
  branch is removed. An `AMBIGUOUS` row with a prompt reference stays visibly
  `AMBIGUOUS` across restarts (`recovery:send_ambiguous_prompt_unrecoverable`);
  no prompt is reconstructed or answered from persistence.
- Lost-ack follow-through implemented host-side 2026-12-17:
  `CrushApi.answerQuestions` returns the engine's `{"resolved":bool}`
  (`QuestionResolution`); a POST failure or `resolved=false` triggers
  `QuestionReadback` over session history for the X1-proven shape only (one
  `yes_no` prompt, exact matching `tool_call_id`, exact
  `User answered: yes|no`). Confirmed read-back clears the dialog; every
  unconfirmed/unsupported shape leaves the dialog open with
  `ANSWER_AMBIGUOUS_NOTICE`, logs the ambiguous outcome and never auto-retries.
  Tests: `QuestionReadbackTest` (4), `QuestionAnswerApiTest` (3),
  `QuestionLostAckHarnessTest` (6). The X1 real-device matrix for
  multi-choice/free-text remains device-deferred.

Tests: `PromptIdentityTest` (owned, missing session, zero/multiple owners,
stale generation, orphan after process death); `ExecutionTerminalPersistenceTest`
prompt-ref exact/live-only write; `ExecutionReconcilerTest` D3 restart policy.

## D4 — Long-run execution clock and tool-class wait policy

### Evidence base (P0-E3, `docs/archive/v2/V2-16-CLOCK-MEASUREMENT.md`)

- Crush v0.100.0 emits no per-tool progress frames for bash; only
  `tool_call` + final `tool_result`, and `agentInfo().isBusy` is the observable
  liveness signal.
- The old single global silence budget (60 s × 4 busy extensions = 240 s)
  cancelled a healthy `sleep 260` bash tool **19 s before it finished**.
- Any single global timeout has the same false-stall bug; increasing it alone
  is not a contract.

### Decision

**Chosen:** a named, bounded wait per tool class, with the engine busy probe
as liveness and immediate cancel if the engine says the run is not active.

Implemented in `execution/RunWaitPolicy.kt` and wired into `ChatViewModel.awaitStream`:

| Class | Classification | Bounded wait |
|---|---|---|
| `MODEL_RESPONSE` | no active tool | 5 min |
| `NETWORK` | fetch/download/web tools | 5 min |
| `CODE_EDIT` | write/edit/patch tools | 10 min |
| `TOOL` | other tools | 10 min |
| `BUILD_TEST` | bash commands matching install/package/test/build/compile | 25 min |
| `LONG_SHELL` | bash/shell command not matching the build/test/install families (covers `sleep 260`), **and `job_output`** waits after the engine backgrounds a long shell | 30 min |

Contract distinctions:

- **Execution wait timeout:** only after the class budget is exceeded while the
  engine still reports busy; cancel is named
  `wait_budget_exceeded:<class>` and the bubble records a user-visible reason
  (`Cancelled: <label> exceeded its <N>-minute wait limit.`). No class is
  unbounded, and a 20-minute task fits the 25/30-minute classes. The engine
  backgrounds long bash commands and the model blocks on `job_output`; that
  active wait shares `LONG_SHELL` (30 m) instead of falling into generic
  `TOOL` (10 m) and cancelling a healthy 20-minute job.
- **Silent stream with engine not busy / unprobeable:** cancel immediately with
  `engine_idle_while_stream_silent` or
  `engine_state_unavailable_while_stream_silent` (distinct named reasons, no
  ambiguous guessing) **only while the probed coordinator is the one running
  the turn**. Device 2026-12-18: tapping Allow after a permission dialog parked
  longer than the workspace lease called `reattachIfStale()`; engine
  v0.100.0 `/agent/init` replaces the coordinator rather than refreshing it,
  orphaning the live run from `/agent.is_busy`, session `is_busy`, and Cancel.
  Fixed by removing `agent/init` from all open/reattach paths and making
  `CrushSession.ensureAgentReady` refuse init while `/agent` reports busy
  (`BootstrapOrderTest` stale-reattach + busy-guard pins).
- **Parked prompt:** retains the separate 10-minute `PROMPT_WAIT_MS` ceiling
  and is not governed by the tool wait budget.
- **User cancellation:** unchanged explicit Stop path through the container
  lease + option-(c) idle confirmation; never confused with wait expiry.
- **Transport/liveness:** SSE reconnect/keepalive logic is unchanged; the busy
  probe never resets the class budget by itself.
- **Host lifecycle interruption:** container-owned controllers survive
  navigation/activity recreation; process death follows durable reconciliation;
  the foreground liveness host is unchanged.
- **Visibility:** while a busy engine is silent past the probe interval the UI
  header status becomes `Awaiting <class> (engine busy)` (via
  `ChatUiState.waitingNote` → `RunView.waitingNote` → `statusLabel`), not a
  stall label; cleared on the next frame or run end.

Tests: `RunWaitPolicyTest` pins the healthy `sleep 260` survival at 240/260 s,
each class's named bounded budget and cancel reason, distinct not-busy /
unprobeable reasons, and the absence of any unbounded class. Existing
`RunHandleTest` idle-extension field contract remains compatible.

**Residual:** the new class policy is host-tested with pure decision tests and
fake-clock tests at the real `ChatViewModel.awaitStream` boundary
(`ChatViewModelAwaitLoopTest`: healthy busy long shell past 240 s, 30-minute
class budget notice, `job_output` wait past the old 10-minute TOOL budget and
cancel at 30 minutes, idle/unprobeable distinct reasons, frame reset, 10-minute
parked-prompt ceiling). **A4 send split implemented 2026-12-17:** `SendBudget`
gives the pre-turn capped snapshot its own 10 s bound on `Dispatchers.IO`
(timeout = honest unavailable snapshot) and keeps the full 30 s POST budget
(`SendBudgetTest` 4, including a 400-file capped tree). A real 130 s bash run on
the API 29 device on 2026-12-17 survived navigation, logged the 60 s/120 s
busy-probe `Awaiting tool execution (engine busy) (budget 10m)` messages
without cancelling, and completed
(`docs/evidence/2026-12-17-device-nav-long-run/post-fix/`). On 2026-12-18 the
API 29 host-code APK passed a 120 s navigation run, Stop, and question answer
(`docs/evidence/2026-12-18-api29-hostcode-recheck/`). A subsequent ASK-park +
`job_output` run on `d7c9142` exposed the stale-reattach coordinator replacement
above (false cancel at 60 s, job actually completed; evidence
`docs/evidence/2026-12-18-reattach-joboutput-defect/`). That defect is fixed in
`8855785`; the fixed-APK device verification then PASSED both the F1 ASK-park +
`job_output` row and the real 20-minute task with live navigation and durable
`COMPLETED/confirmed_completion` (`docs/evidence/2026-12-18-api29-fixed-device-verification/`).
**API 35 RTL PASS** 2026-12-18 under per-app Arabic locale (`ldrtl` mirrored,
restored; `docs/evidence/2026-12-18-api35-rtl-verification/`). **Manual guard
mutation probes PASS 6/6** (2026-12-21 host; 46 tests / 7 intentional failures,
all detected; `docs/evidence/2026-12-21-mutation-probes/`). Still open: exact
10-minute prompt-ceiling wait, StrongBox-backed hardware (absent), API 35 R17
current-code recheck. **Owner-cancelled
exclusions (2026-12-18, never PASS): tablet/foldable, spoken TalkBack, real
LMK.** API 35 full rerun completed 2026-12-18 (customary A/D4 rows +
instrumented 15/15 PASS, evidence
`docs/evidence/2026-12-18-api35-device-verification/`); policy is recorded in
`FOUNDATION-GATE-MATRIX.md` §4.
