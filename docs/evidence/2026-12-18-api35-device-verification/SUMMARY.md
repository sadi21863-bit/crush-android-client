# API 35 device verification — Xiaomi 2508CPC2BI (`EYA6CIDQORSSN7HQ`) — 2026-12-18

Full API 35 run on the connected HyperOS/Android 15 phone: instrumented suite
plus real-engine F1 (`ASK-park` + `job_output`), Stop, question answer,
20-minute task, navigation, and cross-UID proxy refusal. Used the final green
gate APK (`c9c6d13`).

| Fact | Value |
|---|---|
| Device | Xiaomi **2508CPC2BI** (`tornado`, `mt6835`), serial `EYA6CIDQORSSN7HQ`, **API 35 / Android 15**, arm64-v8a |
| App | engine-inclusive debug APK from green full gate `c9c6d13`: **104,119,160 bytes**, sha256 `a1e05fee0d023f6589c05a2d913777627c1819590c6c304b8251c378bfd2c2cd`. Fresh install; device `base.apk` pulled and hash matched the gate artifact. AndroidTest APK 316,701 bytes installed alongside. |
| Install path | `adb install -r` refused with `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user` on HyperOS. APKs pushed to `/sdcard/Download/crush-mobile-debug-a1e05fee.apk` and `...androidTest-a1e05fee.apk`; owner installed **both manually**. `lastUpdateTime=2026-12-18 15:26:45`; `com.crush.mobile.test` installed afterwards (`Install` via Files). |
| App config | fresh install; owner completed onboarding with the rotated API key, provider `opencode-go`, model `deepseek-v4.1-flash`, permission mode **ASK**. Imported project `/storage/emulated/0/Crushtestfolder` (instance `p7d205014`); `POST_NOTIFICATIONS` and `MANAGE_EXTERNAL_STORAGE` granted for the run. |
| Engine | Crush **v0.100.0** (`2my2izixtou8`), project instance `p7d205014` |
| Gate/CI | **152 suites / 1,335 tests / 0 failures / 0 errors / 0 skipped** on `c9c6d13` (`gate-reattachfix2-2026-12-18.log`, `BUILD SUCCESSFUL in 17m 38s`); branch CI **`50256837378` SUCCESS on `c9c6d13`** |

## 1. Instrumented suite — **PASS 15/15**

Command:
`adb shell am instrument -w -r com.crush.mobile.test/androidx.test.runner.AndroidJUnitRunner`

- Result: **`OK (15 tests)`** in `128.927 s`, six classes:
  - `MainActivityLockFlowTest` 6
  - `MainActivitySmokeTest` 2
  - `ProjectStoreRoomPersistenceTest` 2
  - `SecureKeyStoreInstrumentedTest` 3
  - `TwoEngineInstancesPerProjectTest` 1
  - `TwoProjectAttachTest` 1
- **HyperOS quirk:** the first invocation hung at `ActivityScenario.launch` (test
  `freshProcessWithStoredCredentialHoldsNoDecryptedKey`) because the system
  blocked the instrumentation-started activity while the launcher stayed on
  top. No test failed. The documented MIUI/HyperOS foreground nudge
  (`am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER
  -n com.crush.mobile/.MainActivity`) unblocked the waiting test; a watcher
  nudged each ActivityScenario test and the full suite then completed 15/15.
- **Keystore result:** `SecureKeyStoreInstrumentedTest` 3/3 PASS on API 35,
  including real cipher round-trip/at-rest, tamper clear, and provider-scoped
  clear. App log: `SecureKeyStore: master key created strongbox=false api=35`.
  This device does **not** advertise `android.hardware.strongbox_keystore`
  (`pm list features` shows `hardware.keystore` and
  `keystore.app_attest_key` only), so this verifies API 30+ standard Android
  Keystore fallback, **not StrongBox-backed hardware**.
- Log: [`logs/instrumented-api35-run2.log`](logs/instrumented-api35-run2.log).

## 2. F1 — ASK-park + background `job_output` + navigation — **PASS**

Prompt:
`Use the bash tool with auto_background_after set to 1 second to run this command: sleep 100 && echo API35_JOBWAIT_DONE > api35-jobwait-proof.txt && cat api35-jobwait-proof.txt . Then wait for the background job to finish using job_output with wait=true, and after it finishes reply exactly API35_JOBWAIT_DONE.`

- Sent `15:52:28`; `bash` call observed; permission dialog requested
  `15:52:33.098` and parked **67 s**.
- Allow tapped: `WorkspaceManager: open` at `15:53:39.928` (lease reattach),
  prompt closed `15:53:40.057`; **no `/agent/init`/`ensureAgentReady` followed**
  (the only init lines in the log are the two bootstrap lines at `15:42:51`
  and `15:49:09`).
- Bash backgrounded after `1007 ms` (`15:53:41.087`); `job_output` started
  `15:53:42.775`; 60 s probe at `15:54:43.137` logged `engine reports busy -
  Awaiting long-running shell (engine busy) (budget 30m)`.
- At `15:54:06–08` navigated **Settings → Crush Code root → Crushtestfolder
  (reopen)** while the job was live; returned to the same running
  `job_output` row; no cancel/invalidation.
- Tool result `15:55:20.262`; final UI reply **`API35_JOBWAIT_DONE`**;
  `RUN_COMPLETE CONFIRMED` `15:55:22.266`; proof file
  `/storage/emulated/0/Crushtestfolder/api35-jobwait-proof.txt` = `API35_JOBWAIT_DONE`.
- Durable Room row `bd348cfa-f03a-4999-bc3e-314d2b9bf7a2` (run
  `543228b1-ef71-4ac6-ada6-4597cd7a038b`, session
  `e89334a5-4a3b-4cef-9acd-9998eb85d2e0`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_41b7d337905f41ec8bd42e2b`.

## 3. Stop / cancellation — **PASS**

Prompt:
`Use the bash tool to run this command: sleep 40 && echo API35_LATE > api35-late.txt && cat api35-late.txt . Wait for the command to finish, then reply exactly API35_LATE.`

- Sent `15:56:17`; permission requested `15:56:20.366`; Allow `15:56:21.204`;
  `bash` live; Stop tapped `15:56:24.379`.
- Log: `RunLease: unwind kept lease a0bc5be8 …`; `cancel requested … run=f84bcf8a`;
  `RUN_COMPLETE CONFIRMED` `15:56:24.500`; `finalize stopped … confirmed=true`;
  lease `CANCELLED (run_complete)`; `ExecutionController confirmed id=139e4504-364f-415f-9c6e-3ec71f729601`.
- Late file `/storage/emulated/0/Crushtestfolder/api35-late.txt` **does not exist**.
- Durable Room row `139e4504-364f-415f-9c6e-3ec71f729601` (run
  `f84bcf8a-9a51-4e5f-baa4-1a5a9679da32`, session
  `73c15ad2-4526-4387-974a-acf72f8a926f`) = **`COMPLETED / confirmed_cancelled`**,
  `ACKED`.

## 4. Yes/no question dialog + answer — **PASS**

Prompt:
`Use the question tool to ask me one yes_no question with id q_api35 and question text Proceed with API35 question check? Wait for my answer. If I answer yes, reply exactly API35_QUESTION_YES.`

- Question requested `15:56:54.635`; real dialog rendered (`Proceed with API35
  question check?`, Yes/No, Cancel/Submit); selected **Yes** then **Submit**;
  `question batch 92922bbf-8ed answered (1 responses)` at `15:56:57.334`;
  `RUN_COMPLETE CONFIRMED` `15:56:59.438`; final UI reply
  **`API35_QUESTION_YES`**.
- Durable Room row `83b8ffa7-cd7a-4e7c-859b-1d81df9f0093` (run
  `768117e2-e0a2-4890-b72d-c9e9eda910fc`, session
  `1aeccee2-263d-4151-8ff1-32b4cbf1fba9`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_1879969bae9545b19ad2263a`.
- Normal resolved path only (no lost-ack fault injection on device).

## 5. Real 20-minute task — **PASS**

Prompt:
`Use the bash tool with auto_background_after set to 1 second to run this command: sleep 1210 && echo API35_20MIN_DONE > api35-20min-proof.txt && cat api35-20min-proof.txt . Then wait for the background job to finish using job_output with wait=true, and after it finishes reply exactly API35_20MIN_DONE.`

- Sent `15:57:25`; permission requested `15:57:32.528`, parked ~2.5 s; Allow
  `15:57:35.113`; bash backgrounded after `1001 ms` (`15:57:36.116`);
  `job_output` observed `15:57:38.431`.
- **20 probe lines** (`stream silent 60s` through `stream silent 1200s`, last at
  `16:17:39.406`) all logged `engine reports busy - Awaiting long-running shell
  (engine busy) (budget 30m)`, including the old 10-minute generic-TOOL boundary
  (`600 s` at `16:07:39.051`). No cancel; UI header showed
  `Crushtestfolder · Awaiting long-running shell (engine busy)`.
- Tool result `16:17:45.414`; `RUN_COMPLETE CONFIRMED` `16:17:47.430`; final UI
  reply **`API35_20MIN_DONE`**; proof file
  `/storage/emulated/0/Crushtestfolder/api35-20min-proof.txt` = `API35_20MIN_DONE`.
- Durable Room row `b4853b96-7163-47e2-b1dd-b8f3910b2b95` (run
  `a1285bc1-a994-4181-8e52-0aad111b3afd`, session
  `366c2d12-2064-4764-a0d0-30c8f1862a4d`) = **`COMPLETED / confirmed_completion`**,
  `ACKED`, `prompt_ref=call_17dc642db24e4955bbe05bca`.

## 6. Cross-UID egress refusal — **PASS**

- Project engine bridge authenticated on `127.0.0.1:43969` (`EngineProxy: bridge
  up … (authenticated)`; no token logged).
- From `adb shell` (UID 2000, different from app UID):
  `printf 'CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n' | nc 127.0.0.1 43969 | head -1`
  → **`HTTP/1.1 407 Proxy Authentication Required`**.
- App log: `16:20:55.660 D/EngineProxy: rejecting CONNECT: missing or wrong
  proxy credentials`. Real model turns on the same bridge succeeded (`CONNECT
  opencode.ai:443 ok`), proving the authenticated path is intact.

## Window counts / evidence

- Full `files/app.log` window `15:33–16:21` (429 lines): **0**
  `engine_idle_while_stream_silent`, **0** `adapter.close`/invalidated/`replay_stale`,
  **21** `stream silent … Awaiting long-running shell (engine busy)` lines
  (1 F1 + 20 for the 20-minute run), **2** `ensureAgentReady` lines both before
  15:50 (bootstrap only).
- Screens: F1 `api35-f1-1-permission-start` … `-7-final`; Stop
  `api35-stop-1-live`, `-2-after`; question `api35-question-1-dialog`,
  `-2-yes`, `-3-final`; 20-minute `api35-20min-0-permission`, `-1-live`,
  `-2-5min`, `-3-past10min`, `-4-15min`, `-5-final`.
- Logs: [`logs/instrumented-api35-run2.log`](logs/instrumented-api35-run2.log),
  [`logs/applog-api35-final.txt`](logs/applog-api35-final.txt),
  [`logs/applog-api35-selected.txt`](logs/applog-api35-selected.txt),
  [`logs/api35-execution-rows.jsonl`](logs/api35-execution-rows.jsonl).
- Setup: HyperOS required manual APK installation; `adb shell input` was not
  used; `svc power stayon usb` was enabled for the runs and restored to `false`.

## Limits / still deferred

- **StrongBox-backed** key hardware is not present/advertised on this Xiaomi
  (`strongbox=false`); API 30+ standard Android Keystore is verified (3/3), but
  StrongBox-specific hardware remains unavailable and is not claimed.
- Prior API 35 R17 background-survival matrix (screen-off, HOME, forced Doze,
  `am kill`, force-stop control; API 34 `specialUse` type enforcement) was
  measured 2026-12-09 on the HyperOS device and remains recorded at
  `docs/archive/evidence/2026-12-09-r17-api35/SUMMARY.md`; it was not repeated in
  this pass (background-service code unchanged).
- **Real LMK is cancelled permanently by owner (2026-12-18) — NOT PERFORMED**
  — see `docs/FOUNDATION-GATE-MATRIX.md` § "Why real LMK will not be performed
  (decision 2026-12-18)".
- **RTL PASS** (later 2026-12-18): per-app Arabic locale gave a mirrored
  `ldrtl` layout and was restored to LTR; evidence archived at
  `docs/evidence/2026-12-18-api35-rtl-verification/`.
- **Owner-cancelled exclusions (2026-12-18, never PASS):** tablet/foldable,
  spoken TalkBack, real LMK. Still open/not performed: exact 10-minute
  parked-prompt ceiling wait, device lost-ack/pre-ACK/cancel-ack fault
  injection, API 35 R17 current-code recheck, Gate 7. **Manual guard
  mutation probes passed 6/6** (host, 2026-12-21;
  `docs/evidence/2026-12-21-mutation-probes/`).
