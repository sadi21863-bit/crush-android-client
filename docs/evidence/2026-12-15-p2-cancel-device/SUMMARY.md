# P2 cancellation lifecycle — device verification (2026-12-15)

First device run of the P1–P4 corrective work's cancellation paths. It found and
fixed a real P2 ordering defect (section 7) before it could ship, and it recorded
one open contract question about the engine's cancel semantics (section 8).

## 1. Environment and build

| Fact | Value |
|---|---|
| Device | Redmi Note 7 Pro (`violet`), **API 29**, serial `bbf8ca69` |
| App | debug build, package `com.crush.mobile`, `versionName=1.0.0` |
| Source | `v2-16-planning-baseline` @ `3e9e4f3` + the device-fix commit that immediately follows it (this evidence's subject) |
| Engine | Crush **v0.100.0**, fetched by `tools/fetch-crush.ps1` (tarball SHA-256 verified against Charm's signed checksums; AArch64 PIE). Engine APK blob present: `lib/arm64-v8a/libcrush.so`, 99,418,406 bytes uncompressed |
| APK | `app-debug.apk`, 103,803,200 bytes, sha256 `001b0c63ba1be92333a424049a3b21e51ce33dd519092e8a11e24f2c4249d2f1` |
| Provider / model | `opencode-go`; model switched by the owner between `claude-haiku-5-5` and `deepseek-v4.1-flash` during the session |
| Workload | `bash` tool running `sleep 120` (a long enough run to press Stop), plus short streaming turns |
| Time base | app log = device local (IST, UTC+5:30); engine log = UTC (`Z`) |

Method: real UI on the device driven with `adb shell input tap`/`input text`
(`uiautomator dump` is unavailable on this ROM — "could not get idle state", as
documented). Screenshots and `files/app.log` were pulled after each step; the
engine's `crush.log` was consulted for server-side behaviour.

## 2. What was performed

| Case | Result |
|---|---|
| S1 — real Stop during a running tool | **PASS** — one cancel POST, `CANCELLED (cancel_confirmed)` in **71 ms** |
| S1b — send again on the same session after the stop | **PASS** — new run granted, declared and completed |
| S2 — engine kill, then application process death, then cold start | **PASS (durable)** — `A2 reconcile` reports the open rows as `UNKNOWN`, 0 lost / 0 completed |
| S3 — Stop followed by genuine ViewModel recreation | **PASS** — exactly one cancel POST, new Activity/VM resumed with no duplicate and no stale notice |
| Defect hunt during S1 | **DEFECT FOUND** — first build never posted the cancel (section 7) |
| API 33 / API 35 cancellation lifecycle | **NOT PERFORMED** — no such device attached |
| Quarantine overflow (33 unresolved stops) | **NOT PERFORMED on device** — not reachable through the UI; pinned on host (`RunLeaseRegistryTest`) |
| Tablet / spoken TalkBack / LMK | **NOT PERFORMED** — unchanged from earlier matrices |

## 3. S1 — real Stop, server confirmed

Pre-state: a `sleep 120` tool call was running under a granted `bash`
permission. App log (`files/app.log`, IST):

```
07:21:52.654 I/ChatViewModel: stop tapped run=35dcbefd lease=79e6a028
07:21:52.658 W/ChatViewModel: prompt-wait: frame received; loop resumes
07:21:52.660 I/RunLease: unwind kept lease 79e6a028: the container owns a stopped run
07:21:52.662 I/ChatViewModel: file changes: +0 -0 across 0 file(s), 0 unreadable
07:21:52.663 I/RunLease: unwind kept lease 79e6a028: the container owns a stopped run
07:21:52.665 I/RunLease: cancel requested key=p2f254b81 run=af6b6493
07:21:52.665 I/ChatViewModel: stop requested run=af6b6493 session=7078de5d
07:21:52.735 I/ChatViewModel: finalize stopped run=35dcbefd confirmed=true
07:21:52.736 I/RunLease: lease 79e6a028 key=p2f254b81 -> CANCELLED (cancel_confirmed)
```

UI after the stop: no unconfirmed-stop notice, the send control returned to Send,
the transcript shows the prompt with the tool row finalised
(`screens/15-s1-tool-running.png`, `screens/16-s1-after-stop.png`).

## 4. S1b — the instance is usable again

A follow-up `reply with OK` turn on the same session was granted and completed:

```
07:23:45.766 I/ExecutionEventAdapter: declare key=p2f254b81 run=6400b3dc-… generation=1
07:23:47.513 I/ExecutionEventAdapter: feed … type=RUN_COMPLETE attribution=CONFIRMED
07:23:47.578 I/ExecutionController: confirmed … type=RUN_COMPLETE
```

## 5. S2 — process death with an open run

The engine was killed by the debug fault bridge while the `sleep 120` tool was
running, which ended the turn locally (failed tool result, no `RUN_COMPLETE`),
leaving the durable execution row open. Then `crash_app` killed the app process
(app pid empty; engine child gone). On the next cold start, `AppContainer`'s
startup reconciliation logged:

```
07:26:05.694 I/App: create MainActivity@157447267
07:26:07.038 I/A2: reconcile rows=14 unsent=0 ambiguous=0 unknown=14 lost=0 completed=0 failed=0 deferred=0
```

Every open row was named **UNKNOWN**; nothing was claimed completed or lost.
The recovered-run surface was also visible in the UI
(`screens/21-s3-start.png`: "2 recovered runs need your decision").

Honest scope note: the **in-memory** `CANCELLATION_UNKNOWN` window (the registry
transition on an unanswered cancel POST) was not reproduced on hardware. With a
healthy engine the cancel POST is answered in ~70 ms, and the fault bridge can
only kill the engine (which ends the turn locally) — there is no seam that makes
the cancel hang or fail while the generation is unchanged. That transition remains
host-pinned (`RunLeaseRegistryTest`, `AppContainerRunLeaseGuardTest`); the durable
post-mortem property above is what the device proves.

## 6. S3 — Stop followed by genuine ViewModel recreation

`always_finish_activities` is ignored by this ROM (the same Activity instance
survived HOME), so recreation was forced with
`am start … -f 0x10008000` (NEW_TASK|CLEAR_TASK), which finishes the Activity and
its ViewModel while keeping the process (and the container) alive.

```
07:50:19.471 I/ChatViewModel: stop tapped run=4200efd3 lease=ea199970
07:50:19.479 I/RunLease: unwind kept lease ea199970: the container owns a stopped run
07:50:19.487 I/RunLease: unwind kept lease ea199970: the container owns a stopped run
07:50:19.492 I/RunLease: cancel requested key=p2f254b81 run=55101664
07:50:19.554 I/RunLease: lease ea199970 key=p2f254b81 -> CANCELLED (cancel_confirmed)
07:50:19.780 I/App: pause MainActivity@157447267
07:50:19.839 I/App: create MainActivity@96665307          ← new Activity/VM
07:50:20.704 I/ChatViewModel: A1 onCleared: detach only; process transport stays
07:50:20.706 I/App: destroy MainActivity@157447267
07:50:22.508 I/ChatViewModel: resuming session 7078de5d-… (15 msgs)
```

Exactly **one** `cancel requested` exists for that run (the recreated ViewModel
fired no second POST), the old ViewModel detached without touching the transport,
and the new Activity resumed the session with the settled outcome. Honest limit:
the recreation landed ~345 ms after the Stop, i.e. after the 62 ms confirmation;
a recreation *inside* the sub-100 ms CANCELLING window is not reproducible with
`adb`, so that ordering remains host-pinned.

## 7. Defect found and fixed: Stop released the lease before asking the server

The first build (commit `3e9e4f3`, before this evidence's fix) failed the real
Stop. Pressing Stop showed the honest "Stop requested. The agent may still be
finishing." notice, but **no cancel was ever posted** and the engine ran the tool
to natural completion (`app-archive-2026-12-15.log`):

```
01:05:02.458 W/ChatViewModel: prompt-wait: frame received; loop resumes
01:05:02.467 I/ChatViewModel: file changes: +0 -0 across 0 file(s), 0 unreadable
01:05:45.554 I/ExecutionEventAdapter: feed key=p2f254b81 type=MESSAGE …
01:05:47.320 I/ExecutionEventAdapter: feed key=p2f254b81 type=RUN_COMPLETE attribution=CONFIRMED
```

(no `RunLease`/`stop requested` line exists for that stop; the tool ran to its
60 s end.)

Cause: `stopStreaming()` calls `handle.stop()`, which cancels the stream job. On
`Main.immediate` the cancelled turn's unwind (`abandonRun` and the
`invokeOnCompletion` safety net) resumes **inline inside that `cancel()` call** —
before `requestCancellation()` runs. `abandonRun` released the still-RUNNING
lease, so `requestCancellation` found no lease, returned false, and the UI took
the "could not confirm" path without ever posting the cancel. The JVM registry
tests could not see this because the ordering lives in the ViewModel.

Fix (this evidence's commit):

- `RunLeaseRegistry.releaseOnUnwind(ref, stopped)`: a run whose Stop was pressed
  is owned by the container — the local unwind keeps the lease; a natural turn
  end still releases it.
- Both release paths in `ChatViewModel` (`abandonRun` and the stream's
  `invokeOnCompletion`) now use it.
- The registry logs WHY a cancel was refused (no lease / not the holder /
  already terminal), and the ViewModel logs the Stop tap and finalisation, so
  this class of ordering bug is visible in `app.log` next time.
- Two regression tests: `a stopped run's unwind keeps the lease so the cancel can
  still start` and `a natural turn's unwind still releases the lease`.

Re-run after the fix: section 3 (S1) and section 6 (S3) both show the cancel
posted and confirmed.

## 8. Open finding (not fixed): a cancel 200 does not prove the engine stopped

The engine log shows continued model calls in the stopped session after the
cancels, e.g. (UTC):

```
01:54:56.506 settleToolCalls: Settling a tool call that will never be answered … reason: Error: user cancelled assistant tool calling
02:19:45.420 settle.go: Injecting synthetic tool result for orphaned tool call
02:19:45.424 agent: ModelProvider called … session 7078de5d
02:20:52.900 agent: ModelProvider called … session 7078de5d
02:22:16.969 agent: ModelProvider called … session 7078de5d
```

So Crush v0.100.0's cancel interrupts the current tool call, and the agent loop
can then resume/retry the run (the app later receives those frames as
`attribution=UNATTRIBUTED` and ignores them, because the run's declaration was
retired). The app currently treats the cancel endpoint's 2xx as
`CANCELLED (cancel_confirmed)`; that is faster than proof.

This is recorded as an **open P2 contract question**, not silently accepted and
not changed here (it is a product decision: requiring `run_complete` would make
every Stop report UNKNOWN and quarantine the session). Candidate directions for
the reviewer: wait for the engine's `RUN_COMPLETE` for that run before clearing
the notice, or probe `is_busy` after the cancel and map a busy answer to UNKNOWN.

## 9. Not performed / limitations

- API 33 / API 35 cancellation lifecycle: no device attached in this pass.
- Quarantine overflow: not reachable through the UI (33 unresolved stops on one
  engine generation); host tests only.
- Recreation *inside* the CANCELLING window and a hung/failed cancel POST: no
  injection seam on this device; host tests cover the state machine.
- Tablet, spoken TalkBack, RTL and LMK: unchanged, still open.
- The app lock prompt requires the owner's fingerprint/PIN after every cold
  start; captures of that window are 0-byte (FLAG_SECURE), so screenshots start
  after unlock.

## 10. Files

- `screens/01-launch.png` … `26-s3b-session-after-recreate.png` — the sequence,
  including the pre-fix stop (`05`, `06`), the permission dialogs, the
  post-fix running/stopped states, the crash relaunch and the recovered-runs
  banner.
- `logs/applog-archive-2026-12-15.txt` — pre-fix run (no cancel posted).
- `logs/applog-prev.txt`, `logs/applog-current.txt` — post-fix runs (S1/S2/S3).
- `logs/applog-final.txt`, `logs/logcat-final.txt` — final capture.
