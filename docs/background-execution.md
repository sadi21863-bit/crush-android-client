# Background execution (R17)

Status: **decision recorded 2026-12-08; post-implementation API 29 measurement complete.**
The design and the measured API 29 matrix are recorded here. Device scope:
Redmi Note 7 Pro, **API 29** (Android 10), serial `bbf8ca69`. API 30+ is not
available and is **not verified** by this project.

## 1. Decision

**D1 = hybrid, option (c): a foreground service only while an execution is
active.** The owner directed this on **2026-12-08**.

- The prior feasibility study,
  `docs/archive/v2/V2-16-FGS-FEASIBILITY.md`, recommended foreground-only by
  default and treated a foreground service as an optional enhancement. That
  recommendation is superseded by the owner's direction, not by new device
  evidence. The API 29 post-implementation run is recorded in section 7.
- Play review for `specialUse` remains **open**. The type requires the Play
  Console declaration, a use-case justification and a demo video. **No approval
  is implied or recorded here.** If review fails, the hybrid cannot ship as
  designed and D1 must be revisited; the foreground-only fallback is unaffected.
- The API 29 background baseline,
  `docs/archive/v2/V2-16-BACKGROUND-MEASUREMENT.md` (2026-11-26), predates the
  service. It measured a plain app plus engine child, with no FGS.

Identifiers fixed by the design:

| Item | Value |
|---|---|
| Service | `com.crush.mobile.service.ExecutionForegroundService` |
| Type | `specialUse` |
| Notification | ID `4127`, channel `crush_background_runs` |
| Actions | `com.crush.mobile.action.BACKGROUND_RUN_START` / `..._STOP` |
| Wake lock | tag `crush:background-run` |

## 2. What it does

- Runs **only while a chat/code run is in flight**. Start and stop are bound to
  the existing run-in-flight marker; an idle app has no service and no
  notification.
- Keeps the app process at foreground-service importance for the duration of the
  run, instead of letting it fall to cached importance when backgrounded.
- Shows an ongoing notification with a real **Stop** action wired to the run's
  stop path; it is not a dismiss-only notification.
- **Protects the app from `am kill` while the run is active.** Measured
  2026-12-08: after HOME and `am kill`, the same app pid, the foreground service
  and the engine child all survived at T+60. This is FGS protection of the
  process, not recovery of an execution.
- Holds a partial wake lock tagged `crush:background-run` for the run window and
  releases it with the run. The FGS itself is not a wake lock.
- **Never owns execution and never starts or stops the engine.** The engine
  supervisor and the run path remain the owners of process and turn lifecycle.
  The service is an importance and perceptibility mechanism, not an execution
  engine.

## 3. What it does not do

- **Does not survive `am force-stop`.** Measured 2026-12-08: the app, engine
  child and foreground service were all gone. A stale notification record for
  id 4127 remained in the system dump, but no process or service existed. A
  force-stopped package cannot run code.
- **Is not immune to LMK.** Foreground-service importance lowers the chance of
  reclaim; it does not remove it. No LMK case has been reproduced on this
  project.
- **Does not resurrect a killed process.** There is no restart-and-resume path.
  `START_NOT_STICKY` is deliberate; recovery remains the interrupted-turn marker
  and Retry, not silent continuation.
- **Does not keep the engine alive across process death.** On the API 29 baseline
  the engine child died with the app in B4 (`am kill`), B6 (force-stop) and B7
  (OEM `GarbageClean`). A surviving orphan is an inferred risk (section 5), not
  a supported recovery path.
- **Does not override Doze.** Doze still suspends network access; an FGS and a
  wake lock do not exempt the app from that. Local tool work may continue, but a
  provider call that needs the network can stall until the device leaves Doze.
- **Does not cover API 30+.** Type/permission enforcement (API 34+), the API 35
  data-sync limits, API 33 notification denial and API 31+ background-start
  restrictions are unmeasured on this project's only device.
- **Stop is a request, not a cancellation primitive.** The notification routes
  the stop to the owning chat ViewModel, the only code that can cancel the
  server run. If no ViewModel owns the run, stopping the host removes the
  foreground service but cannot cancel work it does not own; the execution
  record reconciles through the existing recovery path.

## 4. Platform rules

| Rule | Consequence for this design |
|---|---|
| **API 29 start deadline** | `startForeground()` must be called within **10 s** of the start request (30 s on API 34+). The channel must exist before the call, not after. |
| **API 34 type enforcement** | Every FGS declares a type and holds `FOREGROUND_SERVICE_<TYPE>`. `specialUse` needs `FOREGROUND_SERVICE_SPECIAL_USE` plus the base `FOREGROUND_SERVICE`. |
| **`specialUse` manifest property** | The service declaration needs `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" ...>` with the subtype description. Play review reads the same use case. |
| **API 33 notification permission** | `POST_NOTIFICATIONS` is a runtime permission. If denied, the notification is absent from the drawer even though the service can run. The denial UX is not defined or verified here. |
| **API 35 data-sync cap** | `dataSync` is limited to **6 h in any 24 h** and gets `Service.onTimeout()`. `specialUse` is not subject to that cap, but Play review is the gate. |
| **Channel before foreground** | Create `crush_background_runs` before `startForeground()`; posting to a missing channel is not a valid path. |
| **`START_NOT_STICKY`** | Do not let the system recreate the service after process death when no run is active. A recreated service with no run would be a false background guarantee. |
| **API 31+ background-start restriction** | The service is started while the app is visible and the user starts the run. Starting it from an arbitrary background context is not supported and is not claimed. |
| **FGS is not a wake lock** | Process importance and CPU wakefulness are separate. The run window uses the `crush:background-run` wake lock; the FGS alone does not keep the CPU awake. |

## 5. Known risk: engine `oom_score_adj` (gap measured, orphan unverified)

The engine is a child of the app process (`ProcessBuilder`). At fork it inherits
the app's `oom_score_adj`. When the app becomes an FGS, the system adjusts the
**app's** adj; there is no code in this project that re-applies the adjustment to
the already-forked engine child. Measured 2026-12-08: at T0 the app was adj 0 and
the engine 100; when the app was backgrounded (screen-off, HOME, kill) it moved
to 200 while the engine stayed 100. During forced Doze the app stayed foreground
at 0 and the engine stayed 100. The child is therefore **less killable** than
the FGS parent (100 < 200): under LMK the parent can be reclaimed first, leaving
the engine as an orphan rather than a protected part of the app. No orphan was
produced in the four survival cases; force-stop killed both.

A second inference follows from Crush's socket handling: Crush refuses to unlink
a live Unix socket. If an engine child outlives the app, a fresh app process can
find the old socket path still bound and loop on `EADDRINUSE` instead of
spawning cleanly. Neither the adj gap nor an orphan has been reproduced.

This section records a risk to check, not a diagnosed defect, and it does not
claim a fix.

Exact check, captured by the harness at every snapshot:

```text
adb shell cat /proc/<app-pid>/oom_score_adj
adb shell cat /proc/<engine-pid>/oom_score_adj
```

The harness records the post-FGS value at every snapshot. The "before" value
must be read before the run starts, while the app is still a plain process;
the harness cannot see it. A child value that differs from the app's is the
inheritance gap. An orphan check is `ps -A | grep libcrush.so` after app death
plus the app.log bind/`EADDRINUSE` lines; no run has produced one.

## 6. Measurement plan

### 6.1 Baseline

`V2-16-BACKGROUND-MEASUREMENT.md` (2026-11-26) is the pre-FGS baseline:

| Case | API 29 observation |
|---|---|
| screen off | app and engine alive; a 90 s local bash completed; the screen woke itself after 49 s |
| HOME | app and engine alive; the turn completed while backgrounded |
| forced Doze | app and engine alive; the turn completed after `unforce`; network was suspended |
| `am kill` | app and all engine children died; next attach showed the interrupted marker |
| force-stop | app and engine died; same interrupted marker |
| LMK | **not performed**; a memory trim is not an LMK test |

With the FGS (2026-12-08), the same `am kill` case preserved the app, service and
engine child; see section 7. The baseline rows above remain the no-FGS control.

### 6.2 Post-implementation cases

The harness is `tools/r17-background.ps1`. It waits for
`ExecutionForegroundService` with `isForeground=true`, then records a T0
snapshot, the action, T+30 and T+min(`WaitSeconds`, 180).

| Case | Action | PASS | Not a pass |
|---|---|---|---|
| **screen-off** | `KEYCODE_POWER` | same app pid, FGS `isForeground=true`, same engine pid at the final snapshot, and the screen still off | FAIL otherwise; NOT-PERFORMED if the screen was not awake or the app was not in the foreground at T0, or if the device woke during the window |
| **home** | `KEYCODE_HOME` | same app pid, FGS foreground, same engine pid; app no longer in the foreground | FAIL otherwise; NOT-PERFORMED if HOME did not background the app |
| **doze** | `dumpsys deviceidle force-idle`, released after the final snapshot | Doze reported `mState=IDLE` at T0 and at the final snapshot, then the same survival conditions | FAIL on survival; NOT-PERFORMED if Doze never engaged or left IDLE before the final snapshot. Turn completion is **not** asserted: Doze suspends network |
| **kill** | `KEYCODE_HOME`, then `am kill` | same app pid and FGS survive while the app is backgrounded | FAIL if killed; NOT-PERFORMED if the app remained in the foreground. This is **FGS protection, not process-death recovery**; engine survival is reported separately |
| **force-stop** | `am force-stop` | n/a | `CONTROL-DIED-AS-EXPECTED` is the expected result and not a survival pass; a surviving package is FAIL |
| **LMK** | none | n/a | **NOT-PERFORMED**: no LMK mechanism; a trim request is not an LMK test |
| **API 30+** | none | n/a | **NOT-PERFORMED**: no API 30+ device is available |

HOME precedes `am kill` because `am kill` only targets background processes. A
visible app would survive regardless of the FGS, so a kill case without
backgrounding would be vacuous.

The harness treats the app as foreground only when it is both the resumed
activity and the current window focus. A lockscreen or another focused window
makes screen-off/home NOT-PERFORMED instead of a false pass.

**Measured 2026-12-08 (API 29):** screen-off PASS at T+120
(`mWakefulness=Asleep`); HOME PASS at T+120 (app backgrounded); Doze PASS at
T+100 (`mState=IDLE`); `am kill` PASS at T+60 (same app pid, FGS and engine);
force-stop `CONTROL-DIED-AS-EXPECTED`. The app moved from adj 0 to 200 while the
engine stayed 100. Raw evidence: `docs/evidence/2026-12-08-r17/`.

### 6.3 Scope gate

A-G2 needs **post-implementation API 29 evidence plus one API 30+ device**. The
API 29 run is recorded above; the API 30+ device (a Samsung M21) has not been
connected yet. The harness refuses a non-API-29 serial unless `-AllowApi30Plus`
is passed for a deliberate API 30+ run, and its summary records the actual API.
An API 30/31/32 device still does not cover API 34 type enforcement or API 35
dataSync limits. LMK remains **NOT-PERFORMED** in every run.

The harness asserts process, service and engine **survival**. It captures
`files/app.log` and notifications for review, but it does not assert that a turn
completed; that is a separate observation.

## 7. Measured results and evidence

**2026-12-08, API 29 (`bbf8ca69`).** Four survival cases passed (screen-off,
HOME, forced Doze, `am kill`) and the force-stop control died as expected. Every
case used a fresh `sleep 180` run; the service was foreground with notification
4127, channel `crush_background_runs`, category progress, one action, and the
wake-lock tag present. The app/engine pids were 24536/24680 for the whole run;
in the background cases the app moved from adj 0 to 200 while the engine stayed
100. LMK and API 30+ are **NOT-PERFORMED**.

See `docs/evidence/2026-12-08-r17/SUMMARY.md` and each case's `MANIFEST.md` for
snapshots and screenshots.

- Harness: `tools/r17-background.ps1`
- Post-implementation output: `docs/evidence/2026-12-08-r17/` (created by the
  run). Each case has `MANIFEST.md`, T0/T30/T-final snapshots and screenshots;
  the run writes `SUMMARY.md`.
- Pre-FGS baseline: `docs/archive/v2/V2-16-BACKGROUND-MEASUREMENT.md` and the
  raw files under `docs/archive/parity/v2-16-phase0/`.
- Feasibility and platform sources:
  `docs/archive/v2/V2-16-FGS-FEASIBILITY.md`.

The measured matrix is recorded above and in
`docs/evidence/2026-12-08-r17/`; the pre-FGS baseline remains
`docs/archive/v2/V2-16-BACKGROUND-MEASUREMENT.md`.
