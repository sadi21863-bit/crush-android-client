# R17 background-survival run - API 35 (Android 15)

Device: **2508CPC2BI** (Xiaomi/HyperOS), serial `EYA6CIDQORSSN7HQ`, **API 35**,
`targetSdk` 36. This is the first device in the project that can exercise the
**API 34+ foreground-service type enforcement** and the **API 35** rules.

Status: **partial run.** Three survival cases and both API-35-specific results
are measured; two cases are unresolved/not performed and are recorded as such.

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
| `am kill` | **INCONCLUSIVE** | T0 had a live run and FGS; the turn **completed at 15:22:57** (22 s after the kill), so the FGS was absent at T+30 because the run ended. The app process (32595) and both engine pids survived the kill. This does not show the FGS being killed while a run was live, and it does not show survival either |
| force-stop | **NOT PERFORMED** | needs a live run at T0; the device locked before a fresh run could be started |
| LMK | **NOT PERFORMED** | no mechanism |

### Why the runs kept ending (device/model behaviour, not an app defect)

Two attempts ended earlier than planned. The bash tool caps a **foreground**
call at **60 s** (`tool_result ... duration=60001ms`) when the model omits
`auto_background_after`; this model omitted it even when asked. A re-run with
`auto_background_after=600` did hold a 10-minute turn (used for screen-off and
home). The first screen-off attempt therefore recorded FAIL for a reason that
was the run ending, not the service dying.

### Operating note that cost one case

Bringing the activity forward with `am start` while a run is in flight rebuilds
the event transport (`adapter.close epoch=2`) and invalidates the run. Each case
must have its run started AFTER the app is in the foreground.

## Open observation (not a claim): cold start routed to Onboarding

After `am kill`, the app cold-started to the **Onboarding** screen even though
`settings.preferences_pb` held `provider_id = opencode-go` and
`secure_api_keys.xml` held ciphertext for it. The route is decided once per
process:

```kotlin
container.launchRoute.startWithChat { store.hasStoredCiphertext(settings.providerId) }
```

`LaunchRouteState` memoises the first result. If the first composition sees the
**default seed** provider (`opencode-zen`, no key) before the persisted
`opencode-go` emits, the process is pinned to Onboarding - the same
mirror-vs-persisted family as the onboarding race fixed in `b50145f`.

This was NOT reproduced: the next cold start stopped at the lock gate
(`bootstrap refused: locked`), and `FLAG_SECURE` prevents seeing the route while
locked. It is recorded here as an observation to investigate, not as a defect.

## Device quirks

- `adb shell input` (tap, keyevent, text, monkey scripts) is refused with
  `SecurityException: INJECT_EVENTS` until Developer options →
  "USB debugging (Security settings)" is ON. With it on, `input` works.
- A secure keyguard cannot be dismissed from adb: `locksettings set-disabled
  true` silently reverts and `wm dismiss-keyguard` no-ops.
- Screen 720x1600 at density 320.
