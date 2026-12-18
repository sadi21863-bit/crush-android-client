# API 29 fixed-APK verification — 2026-12-18

Re-run of the failed F1 ASK-park/`job_output` row and the real 20-minute task
on the fixed gate APK. This closes the two device rows blocked by the
coordinator-replacement defect (`../2026-12-18-reattach-joboutput-defect/`).

| Fact | Value |
|---|---|
| Device / API | Redmi Note 7 Pro `bbf8ca69`, **API 29**, arm64-v8a |
| App | engine-inclusive debug APK from green full gate on `c9c6d13`: **104,119,160 bytes**, sha256 `a1e05fee0d023f6589c05a2d913777627c1819590c6c304b8251c378bfd2c2cd`; installed `-r` `13:29:12`, existing data retained, owner entered the rotated key. Device `base.apk` pulled and hash matched the gate artifact. |
| Engine | Crush **v0.100.0** (`2my2izixtou8`), project instance `p317750f6` |
| Provider / model / mode | `opencode-go` / `deepseek-v4.1-flash` / **ASK** (`permissionWire=normal`, `yolo=false`) |
| Gate / CI | **152 suites / 1,335 tests / 0 failures / 0 errors / 0 skipped** (`gate-reattachfix2-2026-12-18.log`, `BUILD SUCCESSFUL in 17m 38s`, 95 tasks); branch CI run **`50256837378` SUCCESS on exact SHA `c9c6d13`** (fetch/verify pinned engine, four-task gate, engine-inclusive APK verify, provenance) |

## Test 1 — ASK-park + background `job_output` wait — **PASS**

Prompt:
`Use the bash tool with auto_background_after set to 1 second to run this command: sleep 100 && echo FIXED_API29_JOBWAIT_DONE > api29-fixed-jobwait-proof.txt && cat api29-fixed-jobwait-proof.txt . Then wait for the background job to finish using job_output with wait=true, and after it finishes reply exactly FIXED_API29_JOBWAIT_DONE.`

- `bash` call observed `14:30:48.915`; permission dialog parked at
  `14:30:49.789` for **68 s**.
- Tapping **Allow once** at `14:31:57.514` ran `WorkspaceManager: open`
  (lease reattach) and closed the prompt at `14:31:57.576`; **no
  `ensureAgentReady` / `/agent/init`** followed — the live coordinator stayed
  in place.
- Bash backgrounded after `1001 ms` (`14:31:58.590`, `failed=false`); model
  called `job_output` at `14:32:00.337`.
- At `14:33:00.650` (60 s silent): `engine reports busy - Awaiting
  long-running shell (engine busy) (budget 30m)`. No false cancel.
- Background job finished `14:33:37.728`; assistant reply
  **`FIXED_API29_JOBWAIT_DONE`**; `RUN_COMPLETE attribution=CONFIRMED epoch=0`
  at `14:33:40.042`.
- Proof file `/storage/emulated/0/Download/crush-device-test/api29-fixed-jobwait-proof.txt`
  = `FIXED_API29_JOBWAIT_DONE`.
- Durable Room row `7d59dcd0-c98e-4ff4-8249-bb534700a60c` (run
  `bb3aacf0-5ab6-4b5f-8140-6e6276b4cee1`, session
  `1a550e49-23ea-412c-8b88-d79e97565d4a`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_02ebb3fa5b30429cae569b27`.
- Window counts: **0** `engine_idle_while_stream_silent`, **0** wait-policy
  cancellations, **0** `adapter.close` / invalidated / `replay_stale`; **no**
  `ensureAgentReady` after the `14:30:15` bootstrap.

## Test 2 — real 20-minute task with live navigation — **PASS**

Prompt:
`Use the bash tool with auto_background_after set to 1 second to run this command: sleep 1210 && echo API29_20MIN_DONE > api29-20min-proof.txt && cat api29-20min-proof.txt . Then wait for the background job to finish using job_output with wait=true, and after it finishes reply exactly API29_20MIN_DONE.`

- Sent `14:34:46`; permission requested `14:34:48.692`; parked **47 s**;
  Allow at `14:35:34.959` ran the lease reattach; prompt closed
  `14:35:35.016`; **no `ensureAgentReady`/`/agent/init` followed**.
- Bash backgrounded after `1001 ms` (`14:35:36.027`, `failed=false`);
  `job_output` call observed `14:35:37.255`.
- At ~3 min (`14:36:08–18`) navigated **conversation → Crush Chat → Settings →
  Crush Code → crush-device-test/reopen** while the 20-minute job was live;
  returned to the same conversation with the live `job_output` row.
- From `14:36:37` through `14:55:38`, **20 probe lines** (`stream silent 60s`
  through `stream silent 1201s`) all reported
  **`engine reports busy - Awaiting long-running shell (engine busy) (budget 30m)`**.
  This includes the old 10-minute generic-TOOL boundary (`stream silent 600s`
  at `14:45:37.843`): **no cancel**, no `wait_budget_exceeded:tool`. The header
  showed `crush-device-test · Awaiting long-running shell (engine busy)`.
- Job result `14:55:45.300` (tool elapsed `1210 s`); assistant reply
  **`API29_20MIN_DONE`**; `RUN_COMPLETE attribution=CONFIRMED epoch=0` at
  `14:55:46.930`.
- Proof file `/storage/emulated/0/Download/crush-device-test/api29-20min-proof.txt`
  = `API29_20MIN_DONE`.
- Durable Room row `5421c935-1218-494f-87a1-e7fa7c87a3ad` (run
  `98463c70-4f6a-43c1-97d7-28ac1043d642`, session
  `4e41f709-f158-43c8-aa05-ce740f565c0a`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_968e024ba54541ab9c7dfeb8`.
- Window counts: **0** `engine_idle_while_stream_silent`, **0** wait-policy
  cancellations, **0** `adapter.close` / invalidated / `replay_stale`;
  **0** `ensureAgentReady` in the run window.

## Evidence

- `screens/fixed-1-permission-parked-start.png` — F1 permission dialog open.
- `screens/fixed-2-permission-parked-65s.png` — F1 dialog still parked.
- `screens/fixed-3-jobwait-live.png` — F1 `job_output` running after 1.0 s bash.
- `screens/fixed-4-jobwait-final.png` — F1 completed reply `FIXED_API29_JOBWAIT_DONE`.
- `screens/twenty-1-jobwait-live.png` — 20-minute task job_output live.
- `screens/twenty-2-chat.png`, `twenty-3-settings.png`,
  `twenty-4-code-root.png`, `twenty-5-reopened.png` — navigation while live.
- `screens/twenty-6-midrun-9min.png`, `twenty-7-past10min.png` — live UI around
  the 10-minute boundary; `twenty-8-20min-final.png` — final reply.
- `logs/applog-fixed-1429-1457.txt` — full device `app.log` window (25,966 bytes).
- `logs/applog-fixed-selected.txt` — 51 key lines from the window.
- `logs/fixed-execution-rows.jsonl` — durable rows for both PASS runs.

## Limits / still deferred

- API 29 only; ASK-park + `job_output` + 20-minute completion and navigation.
  Stop/cancellation and question answer on the fixed coordinator are not
  repeated on this exact APK here (they passed on `e4040c8` in
  `../2026-12-18-api29-hostcode-recheck/` and on API 33), though the host tests
  cover reattach/init and the log confirms reattach no longer replaces the
  coordinator during both grants.
- Still deferred/not performed: API 35 recheck/instrumented logs, StrongBox /
  API 30+ Keystore, tablet/foldable, spoken TalkBack, RTL, real LMK, device
  lost-ack / pre-ACK / cancel-ack fault injection, new-guard manual mutation
  probes, Gate 7.
