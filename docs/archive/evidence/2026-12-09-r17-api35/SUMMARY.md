# R17 background-survival run - API 35 (Android 15)

Device: **2508CPC2BI** (Xiaomi/HyperOS), serial `EYA6CIDQORSSN7HQ`, **API 35**,
`targetSdk` 36. This is the first device in the project that can exercise the
**API 34+ foreground-service type enforcement** and the **API 35** rules.

Status: **complete for every case this device can run.** All four survival cases,
the force-stop control and both API-35-specific results are measured. LMK is not
performed (no mechanism), and the API 35 `dataSync` cap does not apply to
`specialUse`.

## API 34+ type enforcement: PASS

`startForeground` accepted the declared `specialUse` type on a targetSdk-36
build:

```text
isForeground=true foregroundId=4127 types=0x40000000
foregroundNoti=Notification(channel=crush_background_runs ...)
```

`0x40000000` is `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`. A missing type or missing
`FOREGROUND_SERVICE_SPECIAL_USE` permission throws and posts nothing; neither
happened. Statically the APK also declares `targetSdkVersion=36`,
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`,
`WAKE_LOCK` and `foregroundServiceType=0x40000000`.

## `POST_NOTIFICATIONS` (API 33+ path on 15): PASS

The runtime prompt appeared on the first run and was granted (`granted=true`);
notification 4127 then appeared on channel `crush_background_runs`.

## Survival cases

| Case | Verdict | Detail |
|---|---|---|
| screen-off | **PASS** | T+120: app pid 32595 and engine pids 786/5155 unchanged, FGS foreground throughout, notification 4127, `mWakefulness=Asleep` |
| home | **PASS** | T+120: same pids, FGS foreground, notification present |
| doze | **PASS** | `mState=IDLE` at T0 and T+120, same pids, FGS foreground |
| `am kill` | **PASS** | First attempt was inconclusive (the turn ended 22 s after the kill). Re-run with a verified live turn (`auto_background_after=600`, alive 95 s before T0): same app pid and FGS survived `am kill`, engine child survived. FGS protection, not process-death recovery |
| force-stop | **CONTROL-DIED-AS-EXPECTED** | app, engine and FGS all gone; control only, not a survival pass |
| LMK | **NOT PERFORMED** | no mechanism |

## Why two earlier attempts ended early (behaviour, not a defect)

The bash tool caps a **foreground** call at **60 s** (`tool_result ...
duration=60001ms`) when the model omits `auto_background_after`; this model
omitted it even when asked. Passing `auto_background_after=600` held a 10-minute
turn, which is what the PASS rows above use. The first screen-off attempt and the
first kill attempt therefore recorded results caused by the run ending, not by
the service dying; both were re-run and passed.

## Operating note that cost one case

Bringing the activity forward with `am start` while a run is in flight rebuilds
the event transport (`adapter.close epoch=2`) and invalidates the run. Each case
must have its run started AFTER the app is in the foreground.

## Route check: the Onboarding sighting was NOT a routing bug

After `am kill`, the app once cold-started to Onboarding while
`settings.preferences_pb` held `provider_id = opencode-go` and
`secure_api_keys.xml` held `ct.opencode-go`. A diagnostic line was added to the
route decision and the cold start re-run:

```text
I/Main: launch route probe: provider=opencode-go hasCt=true
I/Main: launch route: startWithChat=true
```

The route is correct. The suspected cause - deciding from the `AppSettings()`
seed before the persisted provider emits - is already prevented: MainActivity
collects settings with a NULL initial value and returns early until the first
persisted snapshot arrives. Onboarding is also popped on completion
(`popUpTo(Onboarding) { inclusive = true }`). The earlier screen was therefore a
transient of the kill/restart, not reproduced with the diagnostic build.

## Device quirks

- `adb shell input` (tap, keyevent, text, monkey scripts) is refused with
  `SecurityException: INJECT_EVENTS` until Developer options →
  "USB debugging (Security settings)" is ON. With it on, `input` works.
- A secure keyguard cannot be dismissed from adb: `locksettings set-disabled
  true` silently reverts and `wm dismiss-keyguard` no-ops.
- Screen 720x1600 at density 320.
