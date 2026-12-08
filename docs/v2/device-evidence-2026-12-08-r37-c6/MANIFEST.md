# R37 C6 answer-post device evidence — 2026-12-08

Device: Redmi Note 7 Pro, API 29, serial `bbf8ca69`, debug build 1.0.0 (1).
Surface: Crush Code, project `crush-device-test`, engine instance `p2f254b81`,
session `6a560bf8` (question cell) and `6e5026f3` (permission cell).

Both cells used the one-shot debug fault hooks. Each hook fires **after the
answer POST resolves and before the ack is recorded**, then kills the app
process. A hook is armed by the debug-only `FaultBridgeActivity` and is
consumed once.

| Cell | Hook | Prompt | Decisive log | Reconciliation | Screenshots |
|---|---|---|---|---|---|
| C6 question answer-post | `arm_question_answer_crash` | `question` tool: "Which color do you prefer?" (red/blue) | `FaultHooks: armed answer-post crash firing (question=true)` at 07:12:56 | before `rows=5` → after `reconcile rows=6 unsent=0 ambiguous=0 unknown=6 lost=0 completed=0 failed=0 deferred=0` at 13:51:58 | `01-banner-one-new-recovered-run.png`, `02-diagnostics-unknown-record.png` |
| C6 permission answer-post | `arm_permission_answer_crash` | `write` tool: create `r37-permission-proof.txt` | `FaultHooks: armed answer-post crash firing (question=false)` at 14:09:02; `ActivityManager: Process com.crush.mobile (pid 29692) has died: fore TOP` | before `rows=6` → after `reconcile rows=7 unsent=0 ambiguous=0 unknown=7 lost=0 completed=0 failed=0 deferred=0` at 14:09:31 | `04-banner-two-recovered-runs.png`, `05-diagnostics-two-grouped-records.png` |

## Assertions actually observed

- Exactly **+1 execution row and +1 unknown outcome** per crash; no duplicates
  and no guessed completion.
- The new records render as `Recovered run: unknown - evidence incomplete -
  detached from current engine - your decision needed - not active work
  (recovery:evidence_unavailable)`.
- The five older recovered records stayed dismissed through both restarts; the
  list banner counted only the new undismissed records (1, then 2).
- Diagnostics grouped the two new records as `2 x ...` with `Dismiss 2`.
- Both sessions resumed by id after the crash (`6a560bf8`, 7 msgs;
  `6e5026f3`, 6 msgs); no duplicate session appeared.
- The app cold-started into the credential gate each time, unlocked, and
  reconciled before bootstrap.

## Limits / honesty

- The question hook was armed at ~22:59 the previous evening and fired at
  07:12 the next morning (the app stayed up); this proves one-shot and
  answer-post placement, not a particular arm-to-answer delay.
- C6 is "after Submit, before ack" by construction: an answer WAS submitted.
  The cell proves the interrupted run is recorded as unknown, not that an
  answer was preserved.
- Linux-level `logcat` lines are quoted from the live session; the ring buffer
  did not retain the `R37Fault: armed permission answer-post crash` line, but
  the `FaultHooks ... firing (question=false)` line in `06-...` is the
  decisive consumption record.
- The `[redacted-key]` text in `03-...` is the existing log masker masking the
  question `tool_call_id`, not an API key.

## Raw line extracts

- `03-c6-question-log-lines.txt`
- `06-c6-permission-log-lines.txt`
