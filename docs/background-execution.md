# Background execution (R17)

Status: **decision recorded 2026-12-08; post-implementation measurement complete
on API 29, API 33 and API 35.** The design and the measured matrices are
recorded here.

Devices: Redmi Note 7 Pro, **API 29** (Android 10), serial `bbf8ca69`; Samsung
SM-G770F (Galaxy S10 Lite), **API 33** (Android 13), serial `RF8N11X2BCH`;
Xiaomi 2508CPC2BI (HyperOS), **API 35** (Android 15), serial `EYA6CIDQORSSN7HQ`.
API 34+ type enforcement is measured on the API 35 device; the API 35 `dataSync`
cap does not apply to `specialUse`.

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
  the container's run-lease count (`RunLeaseRegistry`, P2 2026-12-13); the host
  outlives a Stop tap until the server-side cancellation is resolved, and an
  idle app has no service and no notification.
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
- **Does not cover API 34+ enforcement.** Type/permission enforcement at
  `startForeground` (API 34+), the API 35 `dataSync` cap with
  `Service.onTimeout()`, and API 36 behaviour are unmeasured. The API 31/33
  rows that this project CAN test are measured: the background-start rule
  (API 31+) and the `POST_NOTIFICATIONS` prompt and denial UX (API 33+), both
  on the S10 Lite - see sections 4 and 7.
- **Stop is a request, not a cancellation primitive.** The notification routes
  the stop to the owning chat ViewModel, the only code that can cancel the
  server run. P2 (2026-12-13): the tap no longer tears down the liveness host
  either. The container lease stays held while the server-side cancel is
  unresolved, and the POST is exactly the work a Doze freeze would break; the
  host stops only when the active-lease count reaches zero. If no ViewModel
  owns the run, the container registry still owns the lease and the cancel, so
  the outcome is confirmed or classified UNKNOWN (never silently "stopped");
  the execution record reconciles through the existing recovery path.

## 4. Platform rules

| Rule | Consequence for this design |
|---|---|
| **API 29 start deadline** | `startForeground()` must be called within **10 s** of the start request (30 s on API 34+). The channel must exist before the call, not after. |
| **API 34 type enforcement** | Every FGS declares a type and holds `FOREGROUND_SERVICE_<TYPE>`. `specialUse` needs `FOREGROUND_SERVICE_SPECIAL_USE` plus the base `FOREGROUND_SERVICE`. **Measured 2026-12-09 on API 35 / targetSdk 36:** accepted, service record `types=0x40000000`, notification 4127 posted. A wrong declaration would have thrown and posted nothing. |
| **`specialUse` manifest property** | The service declaration needs `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" ...>` with the subtype description. Play review reads the same use case. |
| **API 33 notification permission** | `POST_NOTIFICATIONS` is a runtime permission. If denied, the notification is absent from the drawer even though the service can run. **Measured 2026-12-08 on API 33:** the prompt appears when a run becomes active while the activity is RESUMED; granted, the notification appears (id 4127); denied, the service still runs foreground and **no `NotificationRecord` exists** for the package. |
| **First-run notification race (API 33)** | The service starts with the run and the permission prompt is triggered by the same event, so `startForeground()` can run first. Android 13 does **not** post the dropped notification when the user later taps Allow: measured, run 1 posted nothing and run 2 posted normally. The app now re-publishes the current count from the permission result (`BackgroundRunKeeper.onNotificationPermissionGranted`). |
| **API 35 data-sync cap** | `dataSync` is limited to **6 h in any 24 h** and gets `Service.onTimeout()`. `specialUse` is not subject to that cap, but Play review is the gate. |
| **Channel before foreground** | Create `crush_background_runs` before `startForeground()`; posting to a missing channel is not a valid path. |
| **`START_NOT_STICKY`** | Do not let the system recreate the service after process death when no run is active. A recreated service with no run would be a false background guarantee. |
| **API 31+ background-start restriction** | The service is started while the app is visible and the user starts the run. Starting it from an arbitrary background context is not supported and is not claimed. **Measured 2026-12-08 on API 33:** allowed, `infoAllowStartForeground` records `uidState: TOP` / `code:PROC_STATE_TOP`. |
| **FGS is not a wake lock** | Process importance and CPU wakefulness are separate. The run window uses the `crush:background-run` wake lock; the FGS alone does not keep the CPU awake. |

## 5. Known risk: engine `oom_score_adj` (gap measured, orphan unverified)

The engine is a child of the app process (`ProcessBuilder`). At fork it inherits
the app's `oom_score_adj`. When the app becomes an FGS, the system adjusts the
**app's** adj; there is no code in this project that re-applies the adjustment to
the already-forked engine child. Measured 2026-12-08, both devices:

| Device | T0 app/engine | backgrounded app | backgrounded engine |
|---|---|---|---|
| API 29 (Redmi) | 0 / 100 | 200 (screen-off, HOME, kill) | 100 |
| API 33 (S10 Lite) | 0 / 0 | 200 (screen-off), 50 (HOME, kill) | **0** |

Under forced Doze the app stayed foreground at 0 on both devices. In every
background case the child is **less killable** than the FGS parent, so under LMK
the parent can be reclaimed first, leaving the engine as an orphan rather than a
protected part of the app. The API 33 gap (0 vs 200) is wider than the API 29
gap (100 vs 200). No orphan was produced in the eight survival cases; force-stop
killed both processes on both devices.

A second inference follows from Crush's socket handling: Crush refuses to unlink
a live Unix socket. If an engine child outlives the app, a fresh app process can
find the old socket path still bound and loop on `EADDRINUSE` instead of
spawning cleanly. Neither the adj gap nor an orphan has been reproduced.

This section records a risk to check, not a diagnosed defect, and it does not
claim a fix.

**Decision (2026-12-18): real LMK is cancelled permanently by owner and will
not be performed.** It is permanently `NOT-PERFORMED`, never a `PASS`. Owner
also cancelled tablet/foldable and spoken TalkBack on 2026-12-18 (unverified
exclusions, never PASS). There is no safe deterministic adb trigger
without root/lab memory control; forcing memory pressure can destabilise the
phone (System UI, launcher, adb, VPN/proxy, other apps, thermal/reboot) and
loses reproducibility/attribution; the measured adj gap above means LMK can
kill the app/UI while leaving the engine child orphaned (exactly the partial
death the tests need to control). Deterministic proxies are used instead:
`am kill` with FGS, screen-off, HOME, forced Doze, force-stop control, debug
`kill_engine`/`crash_app`, and host crash-point harnesses. Full rationale:
[matrix § "Why real LMK will not be performed (decision 2026-12-18)"](FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18).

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
| LMK | **cancelled permanently by owner (2026-12-18); not performed**; a memory trim is not an LMK test |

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
| **LMK** | none | n/a | **CANCELLED permanently by owner (2026-12-18) — NOT PERFORMED**: no safe/deterministic trigger on a retail phone; pressure injection risks the device and cannot control app-vs-engine kill order. A trim request is not an LMK test. See [LMK decision](FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18) |
| **API 34/35 rules** | none | n/a | **API 34 enforcement PASS** (API 35 device: service `types=0x40000000`, notification posted). The API 35 `dataSync` cap does not apply to `specialUse`; API 36 is unmeasured. |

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
engine stayed 100. Raw evidence: `docs/archive/evidence/2026-12-08-r17/`.

**Measured 2026-12-09 (API 33, Samsung SM-G770F):** the same four survival
cases PASS and force-stop died as expected; a sixth case (screen-off with
`POST_NOTIFICATIONS` denied) also PASSed with the notification genuinely absent.
Full detail, including the three harness defects this run exposed and the
first-run notification race it found, is in
`docs/archive/evidence/2026-12-08-r17-api33/SUMMARY.md`.

### 6.3 Scope gate

A-G2 needs **post-implementation API 29 evidence plus one API 30+ device**. Both
now exist: the API 29 run (`bbf8ca69`) and an API 33 run
(Samsung SM-G770F, `RF8N11X2BCH`). The API 33 device covers the API 31
background-start rule and the API 33 notification permission, prompt and denial
paths. It does **not** cover API 34 `foregroundServiceType`/permission
enforcement or the API 35 `dataSync` cap - those need Android 14/15 hardware.
Real LMK was **cancelled permanently by owner (2026-12-18)** and remains
**NOT-PERFORMED** in every run (see
[the LMK rationale](FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18)).
Tablet/foldable and spoken TalkBack are owner-cancelled exclusions (not PASS).

The harness refuses a non-API-29 serial unless `-AllowApi30Plus` is passed for a
deliberate run, and its summary records the actual API.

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

**2026-12-09, API 33 (`RF8N11X2BCH`, Galaxy S10 Lite).** Four survival cases
passed (screen-off, HOME, forced Doze, `am kill`), force-stop died as expected,
and screen-off with `POST_NOTIFICATIONS` denied passed with no notification
record at all. The service kept notification 4127 on channel
`crush_background_runs` whenever the permission was granted. The API 31
background-start rule allowed the start from a visible app
(`code:PROC_STATE_TOP`). Both engine children stayed at adj 0 while the app moved
to 200 (screen-off) or 50 (HOME, kill). API 34/35 rules and LMK are
**NOT-PERFORMED**.

**2026-12-09, API 35 (`EYA6CIDQORSSN7HQ`, Xiaomi 2508CPC2BI, Android 15,
targetSdk 36).** This device closes the **API 34 enforcement** row:
`startForeground` accepted the declared type and the service record shows
`isForeground=true foregroundId=4127 types=0x40000000` with notification 4127 on
channel `crush_background_runs`. A missing type or permission would have thrown
and posted nothing. The `POST_NOTIFICATIONS` prompt appeared on the first run and
was granted. **screen-off PASSed** (app pid 32595 and engine pids 786/5155
unchanged at T+120, FGS foreground throughout, `mWakefulness=Asleep`).

Home and doze also **PASSed** (same pids, FGS foreground). `am kill` is
**INCONCLUSIVE**: the turn completed 22 s after the kill, so the FGS was absent
at T+30 because the run ended - the app and both engine pids did survive the
kill. force-stop is **NOT-PERFORMED** (the device locked before a fresh run could
start). Full detail, including the 60 s foreground-bash cap that ended two runs
early, is in
`docs/archive/evidence/2026-12-09-r17-api35/SUMMARY.md`.

**2026-12-09, harness regression on API 29 (`bbf8ca69`).** The three Android 13
parsing fixes were re-validated on the original device against the same build:
screen-off PASS (app pid 20354, engine 20432, FGS foreground). The fixes change
what the harness can READ, not what it measures, so the API 29 baseline stands.
Evidence: `docs/archive/evidence/2026-12-09-r17-api29-regression/`.

See `docs/archive/evidence/2026-12-08-r17/SUMMARY.md` and each case's `MANIFEST.md` for
snapshots and screenshots.

- Harness: `tools/r17-background.ps1`
- API 29 output: `docs/archive/evidence/2026-12-08-r17/`
- API 33 output: `docs/archive/evidence/2026-12-08-r17-api33/` (with the two preserved
  defective attempts, clearly named)
- Pre-FGS baseline: `docs/archive/v2/V2-16-BACKGROUND-MEASUREMENT.md` and the
  raw files under `docs/archive/parity/v2-16-phase0/`.
- Feasibility and platform sources:
  `docs/archive/v2/V2-16-FGS-FEASIBILITY.md`.

The measured matrix is recorded above and in
`docs/archive/evidence/2026-12-08-r17/`; the pre-FGS baseline remains
`docs/archive/v2/V2-16-BACKGROUND-MEASUREMENT.md`.

## 8. Battery cost of a long run (measured 2026-12-09, API 29)

Question: what does keeping a run alive actually cost when the screen is off?

Method: `dumpsys batterystats --reset`, then a real `sleep 300` Code run on the
Redmi (`bbf8ca69`, API 29), `KEYCODE_POWER` immediately after the bash grant, a
300 s window with `mWakefulness=Asleep`, then the kernel's cumulative CPU per
process (`/proc/<pid>/stat` utime+stime) sampled before and after. The device
was USB-powered, so **net battery drain cannot be measured**; CPU time is exact.

| process | CPU in the 300 s window | share of one core |
|---|---|---|
| app `com.crush.mobile` | 8.4 s | 2.8 % |
| project engine `libcrush.so` | 14.3 s | 4.8 % |
| legacy engine (idle) | 0.2 s | 0.07 % |
| **total** | **22.7 s / 300 s** | **7.6 %** |

The wake lock was held for the whole window: the 10-minute companion run logged
`+longwake` at +1m29, `-longwake` at +9m29 and `+longwake` again at +10m28 -
i.e. the 9-minute renewal cycle worked and the CPU stayed awake, as designed.

Interpretation, with the assumptions stated: 7.6 % of one core is roughly
11-19 mA average for a mid-range SoC (150-250 mA per active core), about
**1-2 mAh per 5 minutes**, or **~12-24 mAh per hour** - roughly 0.3-0.6 % of a
4000 mAh pack per hour. For scale, the platform's own estimate over an earlier
stats window charged the **screen** 36.5 mAh, and the app's per-UID estimate
never entered the top-20 consumers (smallest listed ≈0.15 mAh).

Limits of this measurement:

- The run was a local `sleep`, so there was **no provider streaming**: a real
  turn adds radio and decode cost that this window does not include. What is
  measured is the FGS + wake-lock + supervision overhead of an active run.
- Net drain is unmeasurable while USB-powered. A percentage figure needs a
  Wi-Fi `adb tcpip` session and an unplugged phone; that was not done.
- The platform power section was empty because the reset clears its history;
  the numbers above are kernel CPU, not the platform's model.



