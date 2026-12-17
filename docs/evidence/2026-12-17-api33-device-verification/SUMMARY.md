# API 33 device verification — Samsung SM-G770F (`RF8N11X2BCH`) — 2026-12-17

This closes the API 33 device row deferred from the host-code hardening pass.
It used the **same host-code APK built by the green full gate** and installed
in place; the app's existing data and stored provider key were preserved.

| Fact | Value |
|---|---|
| Device | Samsung Galaxy S10 Lite `SM-G770F` (`r5q`), serial `RF8N11X2BCH`, **Android 13 / API 33**, arm64-v8a |
| App | engine-inclusive debug APK from implementation commit `e4040c8`; **104,119,160 bytes**, sha256 `2B19626951767CACC5AAFFB5F7BAE6FE3DE20E834A918600189B2632BB7323E8`; installed with `adb install -r` |
| Data / key | existing app data and `secure_api_keys.xml` preserved (no wipe/uninstall; owner unlocked app and entered a fresh key) |
| Provider / model / permission | `opencode-go`, `DeepSeek V4.1 Flash 1214` (`deepseek-v4.1-flash`), **ASK** mode |
| Engine | Crush **v0.100.0** (`2my2izixtou8`, go1.27.1, android/arm64), project instance `p5fed25fd`, workspace `/storage/emulated/0/crushtestproject` |
| Session | fresh session `e351d246-5bdb-41e2-9e70-3b99e05c8fc6` created for this run |

## Test 1 — 75 s real-engine run + navigation + completion — **PASS**

- Prompt: `Use the bash tool to run this command: sleep 75 && echo API33_NAV_DONE > api33-nav-proof.txt && cat api33-nav-proof.txt . Wait for the command to finish, then reply exactly API33_NAV_DONE.`
- Permission dialog (`Allow once`) was shown and granted (ASK mode).
- While the bash task was live, navigated **Crush Code chat → Crush Chat →
  Settings → Crush Code (Projects) → crushtestproject (reopen)**.
  - Crush Chat showed the legacy chat list / "Chat engine is not running"
    (expected: legacy Chat controller; project engine/run untouched).
  - Projects showed `crushtestproject`; reopening returned to the same
    conversation with the live `bash` row, `Thinking working...` and `Stop`.
- Bash was backgrounded at the engine's 60 s foreground cap (`tool_result`
  duration 60,001 ms, `job_output`); proof file
  `/storage/emulated/0/crushtestproject/api33-nav-proof.txt` contains
  `API33_NAV_DONE`; final UI showed the completed `bash` row (1m 00s),
  `job_output 001`, assistant reply **`API33_NAV_DONE`**, and Send re-enabled.
- Logs: single declaration `run=1931256c-209a-4991-b8a2-91489371cb25`,
  `RUN_COMPLETE attribution=CONFIRMED epoch=0`,
  `ExecutionController confirmed … type=RUN_COMPLETE`,
  **zero** `adapter.close` / `invalidated` / `replay Stale` / cancel lines.
  `file changes: +0 -0 across 0 file(s)` because the engine filetracker
  reported no tracked files for the bash redirection (not a snapshot error;
  no snapshot timeout logged).
- Durable Room row: `phase=COMPLETED`, `terminal_reason=confirmed_completion`,
  `ack_state=ACKED`, `engine_generation=1`, `prompt_ref=call_9904e6b42e424239990d5ac3`.

## Test 2 — API 33 Stop / cancellation — **PASS**

- Prompt: `Use the bash tool to run this command: sleep 40 && echo LATE_API33 > api33-late.txt && cat api33-late.txt . Wait for the command to finish, then reply API33_LATE.`
- `Allow once` granted; `tool_call observed instance=p5fed25fd name=bash` at
  23:18:18.758; Stop tapped at 23:18:19.
- Log sequence:
  - `stop tapped run=29893249 lease=3b9ff636`
  - `RunLease: unwind kept lease 3b9ff636: the container owns a stopped run` (×2)
  - `RunLease: cancel requested key=p5fed25fd run=0a211388`
  - `ChatViewModel: stop requested run=0a211388 session=e351d246`
  - `ExecutionEventAdapter: feed key=p5fed25fd type=RUN_COMPLETE attribution=CONFIRMED epoch=0`
  - `ChatViewModel: finalize stopped run=29893249 confirmed=true`
  - `RunLease: lease 3b9ff636 key=p5fed25fd -> CANCELLED (run_complete)`
  - `ExecutionController: confirmed … run=0a211388-7079-4685-b78b-15c7d289f8d5 type=RUN_COMPLETE`
- `api33-late.txt` **does not exist** after the Stop.
- Durable Room row: `phase=COMPLETED`, `terminal_reason=confirmed_cancelled`,
  `ack_state=ACKED`, `engine_generation=1`, `prompt_ref=call_42adac9db5914a3e9356e084`.
- Note: the engine's own `run_complete` settled the lease (`CANCELLED
  (run_complete)`) before the option-(c) idle-probe path needed to fire; this
  is the existing confirmed cancellation outcome, not a 2xx-only claim.

## Test 3 — API 33 question dialog + answer submission — **PASS**

- Prompt: `Use the question tool to ask me one yes_no question with id q_api33 and question text Proceed with API33 answer check? Wait for my answer. If I answer yes, reply exactly API33_QUESTION_YES.`
- App rendered the real question dialog (`Proceed with API33 answer check?`,
  Yes/No, Cancel/Submit); script selected **Yes** then **Submit**.
- Log: `question batch c7667285-a0d…` parsed and displayed; after Submit:
  `ChatViewModel: question batch c7667285-a0d answered (1 responses)`;
  `RUN_COMPLETE attribution=CONFIRMED epoch=0`;
  `ExecutionController confirmed … type=RUN_COMPLETE`; zero `AMBIGUOUS` /
  read-back error lines. Final UI showed **`API33_QUESTION_YES`** and Send.
- Durable Room row: `phase=COMPLETED`, `terminal_reason=confirmed_completion`,
  `ack_state=ACKED`, `engine_generation=1`, `prompt_ref=call_789de0eb1bb74fd7b8654c1d`
  (the question tool-call read-back key persisted by A3).
- Normal `resolved=true` path only; the host-tested lost-ack read-back /
  explicit ambiguous outcome path was not fault-injected on device.

## Evidence

- `screens/api33-nav-1-chat.png`, `api33-nav-2-settings.png`,
  `api33-nav-3-projects.png`, `api33-nav-4-reopened.png`,
  `api33-nav-5-final.png`, `api33-stop-final.png`,
  `api33-question-dialog.png`, `api33-question-final.png`.
- `logs/api33-all-tests-applog.txt` (147 lines, full window 23:16:41–23:18:35),
  `api33-nav-log.txt`, `api33-stop-log.txt`, `api33-question-log.txt`.
- `logs/execution-rows.jsonl` — the three durable execution rows pulled from
  the device's `projects.db` after the runs.

## Limits / still deferred

- Single API 33 device in ASK mode; normal question-answer success path only
  (no device lost-ack answer POST fault injection).
- Still not performed: API 35 device matrix / instrumented logs, StrongBox /
  API 30+ Keystore, tablet/foldable hardware, spoken TalkBack, RTL, real LMK,
  20-minute task, device pre-ACK/pre-cancel-ack process-death injection cells,
  Gate 7.
