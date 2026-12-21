# V2.16 host/code hardening pass — report (2026-12-17)

**Scope:** close the remaining **host/code** items from the 2026-12-16/17
V2.16 hardening follow-up at the owner's request. **Device verification is
deliberately deferred** and not claimed in this pass; existing device evidence
from 2026-12-17 (`docs/evidence/2026-12-17-device-nav-*`,
`2026-12-17-device-cancel-recheck`) remains the latest hardware record, on the
pre-follow-up code except where stated.

## A. Repository state

| Item | Value |
|---|---|
| Branch | `v2-16-planning-baseline` |
| Prior HEAD | `0a91e78` (docs follow-up on `b4c56ba`; clean, remote synced) |
| Implementation commit | **`e4040c8662debf411eb73c86d5c70d8db2242d6f`** (`feat(hardening): answer read-back, split send budgets, fake-clock and crash-point host harness`) |
| `main` | unchanged `0290844` |
| New host test suites | +7 suites (`QuestionReadbackTest`, `QuestionAnswerApiTest`, `SendBudgetTest`, `ChatViewModelAwaitLoopTest`, `SendCrashPointHarnessTest`, `QuestionLostAckHarnessTest`, `CancelCrashPointHarnessTest`) |
| Test count change | +29 tests → **152 suites / 1331 tests** (from 145/1302; baseline 143/1287) |

## B. Code work completed

### 1. A3 lost-ack / answer read-back follow-through

- **API contract parsed:** `CrushDtos.QuestionResolution` and
  `CrushApi.answerQuestions` now return the engine's `{"resolved":bool}`
  (X1 F3) instead of discarding the 200 body; non-2xx and malformed bodies
  still throw `IOException`.
- **Pure read-back (`ui/screens/chat/QuestionReadback.kt`):** confirms only the
  X1-proven shape — one `yes_no` prompt, matching `tool_call_id`, exact
  `User answered: yes|no` in a non-error `tool_result`. Mismatched value,
  absent/failed/cancelled result => `NotConfirmed`; multi-choice, free-text,
  multi-prompt, wrong prompt id or blank tool-call id => `Unsupported`.
- **ViewModel flow (`ChatViewModel.submitQuestion`):**
  - `resolved=true`: unchanged clear path; R37 answer-post hook preserved.
  - POST failure or `resolved=false`: bounded (5 s) session-history fetch
    (`readBackQuestionAnswer`, skipped entirely for unsupported shapes); if
    read-back confirms the exact answer the dialog clears and the confirmation
    is logged.
  - Otherwise the dialog stays open with the explicit
    `ANSWER_AMBIGUOUS_NOTICE` ("Could not confirm whether the answer was
    applied…"), logs the ambiguous outcome and never auto-retries. Local
    no-workspace/no-reattach failures still keep their "question is still open"
    proven-not-sent messages.
- **Tests:** `QuestionReadbackTest` 4, `QuestionAnswerApiTest` 3,
  `QuestionLostAckHarnessTest` 6 (real ViewModel + MockWebServer:
  `resolved=true` no read-back, lost-ack confirmed by history, lost-ack
  ambiguous with one POST, `resolved=false` mismatch vs confirmed, multi-choice
  unsupported with no history GET).

### 2. D4 fake-clock tests at the ChatViewModel loop boundary

- `ChatViewModel` gained test-only seams (production defaults unchanged):
  `nowMsForTest`, `busyProbeForTest`, `awaitStreamForTest`,
  `seedStreamingBubbleForTest`, `seedPendingQuestionForTest`. The busy-probe
  seam distinguishes an explicit `null` ("unprobeable") from no override.
- Replaced the `promptStartMs == 0L` sentinel in `receiveWhilePromptOpen` with
  a nullable start so a zero-based fake clock works (production behavior
  unchanged).
- `ChatViewModelAwaitLoopTest` 6 deterministic fake-time tests through the real
  `awaitStream` loop: healthy busy long shell survives the old 240 s boundary,
  shows `Awaiting long-running shell (engine busy)` and completes; 30-minute
  `wait_budget_exceeded:long_shell` bubble notice + log; idle 60 s
  `engine_idle_while_stream_silent`; unprobeable
  `engine_state_unavailable_while_stream_silent`; a frame resets silence and
  clears the awaiting note; parked prompt keeps its separate 10-minute ceiling.

### 3. A4 snapshot/send budget split

- `ui/screens/chat/SendBudget.kt`: snapshot gets its own bound
  (`SNAPSHOT_TIMEOUT_MS = 10_000`) and the prompt POST keeps the full dedicated
  `SEND_TIMEOUT_MS = 30_000`; both are `withTimeoutOrNull`-scoped separately.
- `ChatViewModel.streamSend`: snapshot capture runs on `Dispatchers.IO` inside
  `SendBudget.snapshot` BEFORE the send budget starts; timeout/failure leaves
  `workspaceSnapshot = null` (honest "not measured" later, never a fabricated
  empty before-image) and the POST still gets its full budget. The POST path
  uses `SendBudget.send`.
- `SendBudgetTest` 4: virtual-time proof that snapshot and send budgets are
  independent; snapshot timeout does not consume send budget; only a slow POST
  times out; a 400-file capped tree snapshots inside the bound and the send
  proceeds.

### 4. Host crash-point harness around the real send kernel

- **Send boundaries:** `ChatViewModel.streamSend` exposes a test-only
  `sendCrashPointHookForTest` invoked after the real durable steps:
  `AFTER_INTENT_PERSISTED`, `AFTER_SENT_MARKED`, `AFTER_POST_BEFORE_ACK`,
  `AFTER_ACK_PERSISTED` (production hook is null/no-op).
- `SendCrashPointHarnessTest` 4: armed to throw `CancellationException`
  (simulated process death) at the boundary, waits for real send unwind, then
  starts a fresh `ExecutionReconciler` over the same Room database:
  - after intent, before send marker → `UNSENT` (`recovery:send_not_attempted`),
    zero `/agent` POSTs;
  - after sent marker before POST → durable `SEND_ATTEMPTED / SENT_UNCONFIRMED`,
    reconcile `AMBIGUOUS`, zero POSTs;
  - after accepted POST before ACK → one POST, durable
    `SEND_ATTEMPTED / SENT_UNCONFIRMED`, reconcile `AMBIGUOUS`, still one POST
    (no auto-resend);
  - after durable ACK before stream → one POST, reconcile `UNKNOWN` with
    `recovery:evidence_*`, still one POST.
  The harness waits for `AppContainer`'s own startup reconcile in setup (avoid
  racing the injected row), uses a real `WorkspaceManager` seeded fresh and
  real `CrushApi` over MockWebServer via `apiFactoryForTest`/session seams.
- **Cancel boundaries:** `CancelCrashPointHarnessTest` 2 uses the real
  `RunLeaseRegistry` + Room store with the production persist callbacks:
  - crash while cancel POST in flight after durable `CANCELLING` → reconcile
    `UNKNOWN` (`recovery:evidence_unavailable`), not stopped/completed;
  - accepted cancel but crash before the confirmed outcome → durable
    `CANCELLING` → reconcile `UNKNOWN`, never `COMPLETED`.
  Both confirm exactly one cancel POST and no auto-resend.
- **Residual:** these are host harnesses only. Device fault injection at these
  cells (pre-ACK / pre-cancel-ack process death on API 29/33/35) remains
  device-deferred.

## C. Gate matrix after this pass

| Gate | Status | Evidence | Remaining |
|---|---|---|---|
| **A — Architecture** | **PARTIAL** | Host code items now closed: D7 ownership host + existing API 29 device rows; D3 policy; A3 read-back/ambiguous host (`QuestionReadback`, `QuestionLostAckHarnessTest`); D4 loop fake-clock tests (`ChatViewModelAwaitLoopTest`); A4 budget split (`SendBudgetTest`). | Device verification deferred: X1 post-impl prompt device matrix, API29/33/35 recheck of this code, 20-minute/ASK-park device rows. |
| **B — Persistence** | **PARTIAL** | Host crash-point harness PASS for send pre-ACK/ACK and cancel pre-outcome boundaries (`SendCrashPointHarnessTest`, `CancelCrashPointHarnessTest`); Room/guarded tests intact. | Device crash-point injection cells remain device-deferred; no durable history probe for `SENT_UNCONFIRMED` (fail-closed AMBIGUOUS retained). |
| **C — Security** | **PARTIAL** | Unchanged: host egress policy tests + archived API 29 Keystore; accepted 10 s pre-auth tunnel residual. | API 30+/StrongBox hardware, API 35 cross-UID — device-deferred. |
| **D — Regression** | **PASS** | Full host gate run below: **152 suites / 1331 tests / 0 failures / 0 errors / 0 skipped**; +29 new tests; historical 3 mutation probes retained. | New-guard manual mutation probes not rerun in this pass. |
| **E — Device validation** | **PARTIAL** | API 29 and API 33 rows PASS; API 29 prior rows on pre-follow-up builds; **API 33 follow-up 2026-12-17 PASS 3/3 on same host-code APK** (Samsung SM-G770F `RF8N11X2BCH`, Android 13, ASK mode): 75 s navigation → `COMPLETED/confirmed_completion`; Stop → `CANCELLED (run_complete)` / `COMPLETED/confirmed_cancelled`, late file absent; yes/no question answer → `COMPLETED/confirmed_completion` with `prompt_ref` (`docs/evidence/2026-12-17-api33-device-verification/`). | Still deferred: API 35 recheck/instrumented logs, StrongBox/API 30+, tablet/foldable, spoken TalkBack, RTL, real LMK, 20-minute/ASK-park, device lost-ack/pre-ACK/cancel-ack injection cells. |
| **F — CI / release** | **PARTIAL** | Host gate + branch CI **run `50109612316` SUCCESS on implementation commit `e4040c8`** (pinned engine fetch/verify, four-task gate, engine-inclusive APK verify, provenance); branch protection `gate` remains configured. | Gate 7 owner-deferred. |
| **G — Documentation** | **PASS** | This report + matrix/GATE-REPORT/register/README/CLAUDE/decision doc updated; device-deferred items explicitly marked. | Keep CI run/counts aligned with final commit. |

## D. Test/gate/CI results

- Targeted suites (`verify-codework2-2026-12-17.log`): 93 tests, 1 failed
  (`unprobeable` null override elvis fallback); fixed and
  `ChatViewModelAwaitLoopTest` rerun green (`verify-awaitloop-2026-12-17.log`).
- Full gate (`gate-host-code-2026-12-17.log`): 1331 tests, 1 failed
  (`SendCrashPointHarnessTest` startup reconcile race); fixed with startup
  reconcile wait + container shutdown, targeted `SendCrashPointHarnessTest`
  rerun recorded in `verify-sendcrash-2026-12-17.log`.
- **Final clean full gate (`gate-host-code2-2026-12-17.log`):**
  **152 suites / 1,331 tests / 0 failures / 0 errors / 0 skipped**
  (per-XML census saved at
  `docs/evidence/2026-12-17-host-code-hardening/gate-host-code2-census-2026-12-17.txt`;
  log copied beside it), `BUILD SUCCESSFUL in 41m 40s` (95 tasks, 12
  executed, 83 up-to-date); debug APK **104,119,160 bytes** engine-inclusive
  sha256 `2B19626951767CACC5AAFFB5F7BAE6FE3DE20E834A918600189B2632BB7323E8`;
  androidTest APK 316,701 bytes; `lintRelease` 0 errors / 1 pre-existing
  warning. Targeted logs copied under `logs/`.
- **Branch CI:** implementation commit
  **`e4040c8662debf411eb73c86d5c70d8db2242d6f`** pushed; branch CI run
  **`50109612316`** on that exact SHA **completed/success** (pinned engine
  v0.100.0 fetch/verify, four-task gate, engine-inclusive APK verify,
  provenance). Prior runs `50065036187` on `b4c56ba` and `49874162011` on
  `21eda1b` remain SUCCESS. The docs follow-up commit is `[skip ci]`.
- **No device verification performed in this pass** (device deferred by
  owner's request). The gate APK hash above is a host build artifact only; it
  was **not** installed or run on any device in this pass.
- **Gate D/F detail:** branch protection remains configured (`gate` required,
  strict, `enforce_admins=false`; read-back verified earlier); new-guard manual
  mutation probes are not rerun (historical 3-probe record retained).

## E. Device verification explicitly deferred (later)

**Update 2026-12-17 (after initial writing): API 33 follow-up DONE on the same
host-code APK — 3/3 PASS** (Samsung SM-G770F `RF8N11X2BCH`, Android 13, ASK
mode, data/key preserved): 75 s navigation run + proof + durable
`COMPLETED/confirmed_completion`; Stop/cancel → `CANCELLED (run_complete)` /
durable `COMPLETED/confirmed_cancelled`, late file absent; yes/no question
dialog + answer → durable `COMPLETED/confirmed_completion` with `prompt_ref`.
Evidence:
`docs/evidence/2026-12-17-api33-device-verification/SUMMARY.md`.
That **closes the API 33 device rows** (normal question success path; lost-ack
failure injection still not device-faulted). Remaining deferred rows:

1. API 29/35 real-engine recheck of this host-code APK (especially lost-ack
   prompt/answer fault injection, 20-minute task, ASK prompt-park timing).
2. Device pre-ACK / pre-cancel-ack process-death fault injection cells on
   API 29/33/35 (host harness now exists; device fault campaign later).
3. API 35 instrumented logs (re-run/archive); StrongBox/API 30+ Keystore;
   tablet/foldable; spoken TalkBack; RTL; real LMK.
4. Gate 7 release signing/listing/submission remains owner-deferred.
