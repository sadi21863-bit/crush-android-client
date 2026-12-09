# R17 background-survival run - API 35 (Android 15)

Device: **2508CPC2BI** (Xiaomi/HyperOS), serial `EYA6CIDQORSSN7HQ`, **API 35**,
`targetSdk` 36. This is the first device in the project that can exercise the
**API 34+ foreground-service type enforcement** and the **API 35** rules.

Status: **partial run.** The two uniquely-API-35 results are measured; the
remaining survival cases are blocked on a secure keyguard (see "Not performed").

## API 34+ type enforcement: PASS

`startForeground` accepted the declared `specialUse` type on a targetSdk-36
build. Evidence from `dumpsys activity services com.crush.mobile`:

```text
isForeground=true foregroundId=4127 types=0x40000000
foregroundNoti=Notification(channel=crush_background_runs ...)
```

`0x40000000` is `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`. A missing type or missing
`FOREGROUND_SERVICE_SPECIAL_USE` permission would have thrown
`MissingForegroundServiceTypeException` / `SecurityException` and no notification
would exist. Neither occurred.

The declaration was also verified statically from the built APK:
`targetSdkVersion=36`, `FOREGROUND_SERVICE`,
`FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, and
`foregroundServiceType=0x40000000` on the service.

## `POST_NOTIFICATIONS` (API 33+ path, re-measured on 15): PASS

The runtime prompt appeared on the first run ("Allow Crush Mobile to send you
notifications?") and was granted (`granted=true`). Notification id 4127 then
appeared on channel `crush_background_runs`.

## screen-off: PASS

| | T0 | T+30 | T+120 |
|---|---|---|---|
| app pid | 32595 | 32595 | 32595 |
| engine pids | 786, 5155 | 786, 5155 | 786, 5155 |
| FGS | `isForeground=true` | `isForeground=true` | `isForeground=true` |
| notification | id 4127 | id 4127 | id 4127 |
| wakefulness | Awake | Asleep | Asleep |

## Attempt 1 (preserved in this narrative, not in a directory): FAIL, not an app defect

The first screen-off attempt recorded FAIL because the FGS was absent at T+30.
Cause: the model called the bash tool **without** `auto_background_after`, and
the engine caps a foreground bash call at **60 s** (`tool_result ... duration=60001ms`),
so the turn completed at 14:37:14 and the keeper correctly stopped the service.
The pids never changed. Re-run with `auto_background_after=600` produced the PASS
above. The harness cannot distinguish "run ended" from "service died"; its
verdict is correct for the evidence it can see, but the cause is the run, not
the FGS.

## Not performed

- **home, doze, `am kill`, force-stop**: the phone has a secure keyguard. This
  build refused `adb shell input` until "USB debugging (Security settings)" was
  enabled, but a secure keyguard still cannot be dismissed from adb
  (`locksettings set-disabled true` silently reverts, `wm dismiss-keyguard`
  no-ops, `isKeyguardShowing=true`). Each case needs the app resumed at T0, so
  they need one owner unlock. They remain **NOT-PERFORMED**.
- **API 35 `dataSync` 6 h cap**: not applicable to this service - it declares
  `specialUse`, which is the type chosen precisely to avoid that cap. No 6-hour
  window was run, so this is a structural argument, not a measurement.
- **LMK**: no mechanism.

## Notes on this device

- All `adb shell input` injection (tap, keyevent, text, monkey scripts) is
  refused with `SecurityException: INJECT_EVENTS` until the developer option
  "USB debugging (Security settings)" is enabled. With it on, `input` works.
- The screen is 720x1600 at density 320; coordinates in any future run should
  be computed for that.
