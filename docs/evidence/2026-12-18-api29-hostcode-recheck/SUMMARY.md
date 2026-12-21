# API 29 host-code APK recheck — 2026-12-18

Device recheck of the host-code hardening APK on the Redmi Note 7 Pro,
after the 2026-12-17 API 33 follow-up. This was the **pre-fix** gate APK:
`e4040c8` (`2B196269…323E8`). The later ASK-park/`job_output` run on the next
APK (`d7c9142`) exposed a coordinator-replacement defect; see
`../2026-12-18-reattach-joboutput-defect/SUMMARY.md`.

| Fact | Value |
|---|---|
| Device / API | Redmi Note 7 Pro `bbf8ca69`, **API 29**, arm64-v8a |
| App | engine-inclusive debug APK from gate on implementation commit `e4040c8`: **104,119,160 bytes**, sha256 `2B19626951767CACC5AAFFB5F7BAE6FE3DE20E834A918600189B2632BB7323E8`; `adb install -r`, data and stored key preserved |
| Update time | `2026-12-18 07:15:59`; owner unlocked the app at `07:16:11` (credential ok) |
| Engine | Crush **v0.100.0** (`2my2izixtou8`), project instance `p317750f6`, workspace `/storage/emulated/0/Download/crush-device-test` |
| Provider / model | `opencode-go` / `DeepSeek V4.1 Flash 1214`; **AUTO_APPROVE** (`permissionWire=yolo`) for this recheck |

## Test 1 — 120 s real-engine navigation run + completion — **PASS**

- Prompt: `Use the bash tool to run this command: sleep 120 && echo API29_HOSTCODE_NAV_DONE > api29-hostcode-nav-proof.txt && cat api29-hostcode-nav-proof.txt . Wait for the command to finish, then reply exactly API29_HOSTCODE_NAV_DONE.`
- Sent `07:28:42`; `bash` tool call observed `07:28:51.789`; frames silent
  while the engine reported busy:
  - `07:29:52.509 stream silent 60s … engine reports busy - Awaiting long-running shell (engine busy) (budget 30m)`
  - `07:30:52.556 stream silent 120s … same class`
- While the task was live, navigated **conversation → Crush Chat → Settings →
  Crush Code → crush-device-test/reopen**; returned to the same live run
  (`running`, `bash`, `Thinking`, `Stop`) and captured screenshots.
- Tool result observed `07:30:52.673` (`duration=120134ms`, `failed=false`);
  assistant reply **`API29_HOSTCODE_NAV_DONE`**; `RUN_COMPLETE attribution=CONFIRMED epoch=0` at `07:30:55.338`.
- `/storage/emulated/0/Download/crush-device-test/api29-hostcode-nav-proof.txt`
  contains `API29_HOSTCODE_NAV_DONE`.
- Durable Room row `1bc27cda-9b1d-4405-a35f-2e5d1a0cef3b` (run
  `c599a39c-3c1e-4e80-9487-45b4a4021b12`) = **`COMPLETED / confirmed_completion`**, `ACKED`, generation 1.
- No `adapter.close`, invalidation, `replay_stale`, or cancel lines in the window.

## Test 2 — Stop / cancellation — **PASS**

- Prompt: `Use the bash tool to run this command: sleep 40 && echo LATE_API29_HOSTCODE > api29-hostcode-late.txt && cat api29-hostcode-late.txt . Wait for the command to finish, then reply exactly LATE_API29_HOSTCODE.`
- Live tool call observed `07:34:08.096`; Stop tapped `07:34:11.480`
  (`stop tapped run=c0abcfb7 lease=fad3569b`, two `unwind kept lease` lines).
- `RunLease: cancel requested … run=3866bd7d`; engine `RUN_COMPLETE attribution=CONFIRMED epoch=0` at `07:34:11.591`; `finalize stopped … confirmed=true`; lease `CANCELLED (run_complete)`.
- `/storage/emulated/0/Download/crush-device-test/api29-hostcode-late.txt` **does not exist**.
- Durable Room row `5bf08ce0-42cd-4552-a50a-0443dacb1606` (run
  `3866bd7d-205a-43d9-8c52-a08369d99c4b`) = **`COMPLETED / confirmed_cancelled`**, `ACKED`.
- Note: an earlier Stop in the same test window fired before any tool started
  (`stop tapped run=0e049b04` at `07:32:49.913`, no `bash` tool call in that
  turn). It also settled `completed / confirmed_cancelled` (durable row
  `1a7d1011-e152-440c-868a-64aa244cae5b`); it is not counted as the live-tool row.

## Test 3 — yes/no question dialog + answer — **PASS**

- Prompt: `Use the question tool to ask me one yes_no question with id q_api29_host and question text Proceed with API29 host-code question check? Wait for my answer. If I answer yes, reply exactly API29_HOSTCODE_QUESTION_YES.`
- `question` call observed `07:34:42.382`; `QUESTION_REQUEST` `07:34:42.983`;
  real yes/no dialog rendered with question text, description, Yes/No,
  Cancel/Submit. Selected **Yes** then **Submit** at `07:35:16`.
- `question batch eeb46caa-037 answered (1 responses)` at `07:35:16.150`;
  `tool_result … call=call_08d339a`; `RUN_COMPLETE CONFIRMED` at `07:35:17.971`;
  final UI reply **`API29_HOSTCODE_QUESTION_YES`**.
- Durable Room row `a5214c23-4dd9-47e7-8265-821ae94157be` (run
  `4d04ab78-712b-44e2-91a4-961540643698`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_08d339abbaa0495a99c78274`.
- Normal `resolved=true` path only; lost-ack / answer-POST fault injection was
  not device-tested here.

## Evidence

- `screens/h1-1-live.png` … `h1-6-final.png` — live 120 s run, navigation, reopened conversation, final reply.
- `screens/h2-1-live.png`, `h2-2-after-stop.png` — bash row live before Stop and final state after Stop.
- `screens/h3-1-question-dialog.png`, `h3-2-question-yes-selected.png`, `h3-3-question-final.png`.
- `logs/applog-0716-0735.txt` — device `app.log` window (29,123 bytes).
- `logs/execution-rows.jsonl` — the four durable rows from the device Room DB.

## Limits

- API 29 only, AUTO_APPROVE; no 20-minute run, no ASK-mode prompt park in this
  recheck, no lost-ack/device fault injection.
- On the later ASK-mode test, the workspace reattach triggered by `resolvePermission`
  after the lease aged caused a coordinator replacement defect; this APK predates
  the fix but the bug is not specific to this APK's job-output classification.
- Device permissions were later switched to ASK for the next build.
