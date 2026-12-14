# R17 background-survival run - API 33 (Android 13)

Post-implementation foreground service (`specialUse`) on a **second OEM and a
second API level**: Samsung SM-G770F (Galaxy S10 Lite), serial `RF8N11X2BCH`,
**API 33**. Started 2026-12-08 23:44 local and ran past midnight into
2026-12-09; times below are device-local.

Each case used a fresh `sleep 300` Code run in an imported project, so the run
outlived every measurement window (the API 29 protocol used `sleep 180`; the
longer sleep only removes a timing hazard, it changes no verdict).

| Case | Verdict | Key observation |
|---|---|---|
| screen-off | **PASS** | T+120: same app pid 20502, same engine pids 21778/23846, FGS `isForeground=true`, notification id 4127 on channel `crush_background_runs`; `mWakefulness=Asleep` during the window |
| home | **PASS** | T+120: same pids, FGS foreground, notification present, app no longer foreground |
| doze | **PASS** | T+100: `mState=IDLE`, same pids, FGS foreground |
| kill | **PASS** | after `KEYCODE_HOME` + `am kill com.crush.mobile`: same app pid, FGS and both engine pids survived at T+60. **FGS protection, not process-death recovery** |
| force-stop | **CONTROL-DIED-AS-EXPECTED** | app, both engine children and the FGS all gone; control only, not a survival pass |
| screen-off, notifications denied | **PASS** | `POST_NOTIFICATIONS` denied by the user through the app's own prompt; FGS still `isForeground=true`, same pids; **no NotificationRecord exists** for the package, so the notification was genuinely absent |
| LMK | **NOT-PERFORMED** | no mechanism used to induce LMK; a memory trim is not an LMK test |
| API 34 / API 35 rules | **NOT-PERFORMED** | this device is API 33; type enforcement (34+) and `dataSync` limits (35+) are not covered |

## API 31/33 platform behaviour, measured

- **Background-start restriction (API 31+): ALLOWED from a visible app.**
  The service record carried
  `infoAllowStartForeground=[callingPackage: com.crush.mobile; callingUid: 10315;
  uidState: TOP; ... code:PROC_STATE_TOP; targetSdkVersion:36; ...]`.
  The run was started by the user from the visible app, which is exactly the
  supportable case.
- **`POST_NOTIFICATIONS` (API 33+): runtime prompt observed and answered.**
  Granted on the first run (`granted=true, flags=[USER_SET|...]`), then denied
  for the denial case (`granted=false, flags=[USER_SET|USER_FIXED|...]`).
- **Denial UX:** with the permission denied the service still runs and stays
  foreground; the notification is absent from the drawer. This is the accepted
  F6 behaviour, now measured rather than assumed.
- **`oom_score_adj`:** at every T0 the app and both engine children read **0**.
  When backgrounded, the app moved to **200** (screen-off) or **50** (HOME,
  kill) while **both engine children stayed at 0**; under forced Doze the app
  stayed 0. The children are therefore more protected than the parent, the same
  direction as the API 29 measurement (app 200 / engine 100) but a wider gap.
  No orphan was produced. The orphan risk in `docs/background-execution.md`
  section 5 remains an inference, not a reproduction.

## Product defect found and fixed by this run

**The first run after a fresh install could be notification-less.** The service
starts with the run, and the notification prompt is triggered by that same
run-start event, so `startForeground()` can win the race. Android 13 does not
post the dropped notification when the user later taps Allow. Measured: run 1
posted nothing (`AppSettings:` record only), run 2 posted id 4127 normally.

Fix: `BackgroundRunKeeper.onNotificationPermissionGranted()` re-publishes the
CURRENT count through the ordinary update path when the permission result is
granted. It never starts, stops or cancels a run, and it is a no-op when
nothing is in flight or the host is down. Pinned by three tests in
`BackgroundRunKeeperTest`.

## Harness defects found and fixed by this run

All three would have produced confident, wrong evidence on Android 13.

1. **Resumed-activity syntax.** The harness required `topResumedActivity:` with
   a colon; API 33 prints `topResumedActivity=ActivityRecord{...}` with an
   equals sign. App-resumed was therefore always false. The first attempt
   recorded NOT-PERFORMED while the app was plainly in the foreground
   (`screen-off-T0.png` shows the live run). Fixed to accept `:` or `=`, plus
   the bare `ResumedActivity:` spelling.
2. **Focus source.** `mCurrentFocus` is absent from `dumpsys window windows` on
   API 33; it exists only in the full `dumpsys window`. The harness now tries
   the full dump first and falls back to the per-window dump.
3. **Notification presence.** `Present = any line mentioning the package` was
   true even with the permission denied, because `dumpsys notification` still
   prints `AppSettings: com.crush.mobile` and a `stop :` line. `Present` now
   requires a real `NotificationRecord` (or the id/channel).

## Preserved attempts

- `attempt-1-screen-off-not-performed/` - the first screen-off attempt, recorded
  NOT-PERFORMED because of harness defect 1. Kept as evidence of the defect, not
  as a verdict on the service.
- `notification-denied-attempt-1/` - the first denial run. Its survival verdict
  was correct and its pids are real, but its `notification` column said
  `present` because of harness defect 3; the captured dump shows no
  `NotificationRecord` and `id4127=no, channel=no`.

## Scope notes

- The Samsung M21 (SM-M215F, API 31) that was originally intended for this row
  is **not needed**: API 33 enforces the API 31 rule and adds the API 33
  permission path, so the M21 would duplicate coverage on the same OEM.
- The untested rules are API 34 `foregroundServiceType`/permission enforcement
  and the API 35 `dataSync` cap; both need an Android 14/15 device.
- API 29 evidence from the Redmi (`bbf8ca69`) is unchanged and lives in
  `docs/archive/evidence/2026-12-08-r17/`.
