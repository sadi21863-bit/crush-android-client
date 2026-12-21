# Defect found 2026-12-18 — stale reattach replaced live coordinator; job_output wait misread

This is the device failure that stopped the API 29 ASK-park / `job_output`
check, with the root cause proven from Crush v0.100.0 source and the fix in
the code/gate record. The fixed APK subsequently passed both that row and the
real 20-minute task — see
`../2026-12-18-api29-fixed-device-verification/SUMMARY.md`.

## Summary

| Fact | Value |
|---|---|
| Device / API | Redmi Note 7 Pro `bbf8ca69`, **API 29**, arm64-v8a |
| Failed on | classification-fix APK from commit `d7c9142`: 104,119,160 bytes, sha256 `469b5f3e103433b382fde34e175ebaf6a4206b0559f51078868e1b691ca6482c`, installed `-r` 07:46:36; data/key preserved; owner switched permission setting to ASK |
| Engine | Crush **v0.100.0** (`2my2izixtou8`), project instance `p317750f6`, workspace `/storage/emulated/0/Download/crush-device-test` |
| Model | `deepseek-v4.1-flash` via `opencode-go` |
| Outcome | **FAIL** — healthy `sleep 100` background job wait falsely cancelled at 60 s; job actually completed and engine emitted `RUN_COMPLETE CONFIRMED` 39 s later |

## What happened

Prompt:
`Use the bash tool with auto_background_after set to 1 second to run this command: sleep 100 && echo API29_JOBWAIT_DONE > api29-jobwait-proof.txt && cat api29-jobwait-proof.txt . Then wait for the background job to finish using job_output, and after it finishes reply exactly API29_JOBWAIT_DONE.`

1. Sent roughly `07:49:48`; permission dialog opened `07:49:57.682`
   (`prompt-wait: entering`). In ASK mode the run was parked on the user.
2. At `07:51:10.852` the dialog was still open 73 s later. Tapping **Allow once**
   made `resolvePermission` call `mgr.reattachIfStale()`; the workspace lease
   had aged past its freshness window so it re-ran `WorkspaceManager.openLocked`.
   The app log records `D/WorkspaceManager: open: permissionWire=normal`.
3. Grant succeeded (`prompt CLOSED … pendingPermission cleared`), bash returned
   a background job after `1001 ms` (`07:51:11.930`), and the model called
   `job_output` with `wait=true` at `07:51:14.191`.
4. Exactly 60 s later, `07:52:14.273`:
   - `W/ChatViewModel: wait policy ended run 21392d33-…: engine_idle_while_stream_silent after 60s`
   - `I/RunLease: lease f86dbb63 key=p317750f6 -> CANCELLED (cancel_confirmed_idle)`
   - UI bubble: **"Cancelled: the engine stopped reporting this run as active
     while the stream was silent."**
5. Meanwhile the engine job never stopped:
   - proof file `/storage/emulated/0/Download/crush-device-test/api29-jobwait-proof.txt` was created at `07:52:51` with `API29_JOBWAIT_DONE`;
   - frames resumed `07:52:51.047`; `RUN_COMPLETE attribution=CONFIRMED epoch=0` arrived `07:52:53.270`;
   - engine `crush.log` shows model calls at `02:19:53`, `02:21:11`, `02:22:51` UTC and **no** cancellation error.

## Root cause (two layers)

### 1. Reattach re-initialised the agent coordinator under a live run — **fixed**

Crush v0.100.0 `POST /workspaces/{id}/agent/init` is **not** an idempotent
readiness call for a live workspace:

- `internal/app/app.go:initCoderAgent` constructs a **new**
  `agent.NewCoordinator(...)` and assigns it to `app.AgentCoordinator`.
- `internal/backend/agent.go:GetAgentInfo`, session listing (`isSessionBusy`),
  and `CancelSession` all read `ws.AgentCoordinator`. After the replacement,
  the old coordinator's active run has empty `activeRequests` in the new one:
  `/agent.is_busy` and `/sessions.is_busy` report idle, Cancel is a no-op, and
  the old run still emits tool results and `RUN_COMPLETE`.
- `WorkspaceManager.openLocked` called `api.initAgent(id, interactive = true)`
  on **every** open/reattach (comment wrongly said "Idempotent, so calling it
  on every attach is safe").
- `ChatViewModel.resolvePermission` (and question release/answer, session list,
  etc.) calls `mgr.reattachIfStale()`; a prompt parked longer than the lease
  freshness window triggers the reopen, so answering Allow replaced the live
  coordinator. In the same flow, the app's wait probe then read the new
  coordinator as idle and cancelled the UI turn; the POST cancel hit the new
  coordinator and did nothing to the old run.

The same latent path existed on the earlier API 29 question test: answer came
33 s after the question request, also triggering reattach; that run finished
before the 60 s probe so it did not surface.

### 2. `job_output` was classified as generic `TOOL` (10 m), not `LONG_SHELL` (30 m)

Independent defect fixed in `d7c9142`: the engine auto-backgrounds a long
`bash` and the model blocks on `job_output`; `RunWaitPolicy.classify` sent
`job_output` to the 10-minute `TOOL` class, so a healthy 20-minute job would
be cancelled at 10 minutes even with the coordinator intact. `job_output` now
classifies as `LONG_SHELL` (30 m); `RunWaitPolicyTest` and
`ChatViewModelAwaitLoopTest` pin the boundary.

## Fix in response to this evidence

- `WorkspaceManager.openLocked` no longer calls `agent/init` at all (matching
  `CrushSession.openWorkspace`'s documented contract). Attach/reattach only
  creates the workspace, applies permission policy, and records the lease.
- `CrushSession.ensureAgentReady` is the only init path; it first probes
  `GET /agent` and refuses to initialise while `is_busy=true`, so it can never
  replace a live coordinator (explicit "engine busy; agent initialization
  skipped…" result).
- Regression coverage:
  - `BootstrapOrderTest`: single semantic init after key/model; `reattachIfStale`
    after stale lease posts workspace/policy and **zero** `/agent/init`;
    `ensureAgentReady` on a busy engine performs no key/model/init writes.
  - `WorkspacePermissionPolicyTest` / `WorkspacePermissionPolicyScenariosTest`:
    accepted open/reattach never initialises; rejected policy still fails
    closed without credentials; explicit `ensureAgentReady` initialises after
    credentials.
- **Commits:** `d7c9142` (`job_output` → `LONG_SHELL`), **`8855785`**
  (remove reattach `agent/init`, add busy-guard + regression tests),
  `c9c6d13` (test-only: widen the load-flaky lease-settle wait 10 s→20 s after
  the class passed alone).
- **Gate / CI:** clean full gate on `c9c6d13`: **152 suites / 1,335 tests /
  0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 17m 38s`, 95 tasks;
  debug APK 104,119,160 bytes sha256
  `a1e05fee0d023f6589c05a2d913777627c1819590c6c304b8251c378bfd2c2cd`,
  androidTest APK 316,701 bytes, lint 0 errors / 1 pre-existing warning. Branch
  CI run **`50256837378` SUCCESS on `c9c6d13`** (fetch/verify pinned engine,
  four-task gate, engine-inclusive APK verify, provenance); run `50251876509`
  SUCCESS on `8855785`. Logs/census:
  `logs/gate-reattachfix2-2026-12-18.log`,
  `logs/gate-reattachfix2-census-2026-12-18.txt`.
- **Device verification after fix — PASS** (`../2026-12-18-api29-fixed-device-verification/`):
  fixed APK installed `-r`, device `base.apk` hash matched the gate artifact;
  F1 ASK permission dialog parked 68 s → reattach without `/agent/init` →
  `job_output` busy at 60 s → `COMPLETED/confirmed_completion` with
  `FIXED_API29_JOBWAIT_DONE`; real 20-minute task inherited a lease reattach
  and 20 busy probes (`60s…1201s`, including the 600 s old-TOOL boundary),
  survived live navigation, and completed `COMPLETED/confirmed_completion`
  with `API29_20MIN_DONE`.

## Evidence in this folder

- `screens/f1-1-permission-parked-start.png` — ASK permission dialog open.
- `screens/f1-2-permission-parked-65s.png` — dialog still parked after 65 s.
- `screens/f1-3-jobwait-live.png` — bash completed in 1.0 s, `job_output` running.
- `screens/f1-4-jobwait-past60s.png` — false-cancelled UI bubble while probe was
  evaluated at 60 s.
- `screens/f1-5-jobwait-final.png` — final failed UI after engine had actually
  finished the job.
- `logs/app-prev-pulled.txt` — full device `app.log` window including the
  reattach at `07:51:10.852`, policy end at `07:52:14.273`, and late
  `RUN_COMPLETE` at `07:52:53.270`.
- `logs/applog-f1-window.txt` — same window, lines 74–144.

## Remaining after this fix

- Fixed-APK F1 and 20-minute/ASK-park device rows are **PASS** (see
  `../2026-12-18-api29-fixed-device-verification/`).
- Still deferred/not performed: API 35 recheck/instrumented logs, StrongBox /
  API 30+ Keystore, tablet/foldable, spoken TalkBack, RTL, real LMK, device
  lost-ack / pre-ACK / cancel-ack fault injection, new-guard manual mutation
  probes, Gate 7.
- The API key was rotated by the owner on 2026-12-18 after a raw diagnostic
  dump; no key value is stored in this folder or in the app logs. Never dump
  raw `GET /v1/workspaces` config JSON again.
