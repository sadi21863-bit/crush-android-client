# R17 background case - screen-off

- Device: bbf8ca69 (API 29)
- Case: screen-off
- Action: input keyevent KEYCODE_POWER
- Case start: 2026-12-09T07:35:07.0671165+05:30
- Action issued: 2026-12-09T07:35:21.9849302+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 07:35:07 | 0 | 20354 | 20432 | isForeground=true | yes | present (lines=13, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 07:35:52 | 30 | 20354 | 20432 | isForeground=true | no | present (lines=13, id4127=yes, channel=yes) | present | yes | Asleep | ACTIVE |
| T120 | 07:37:23 | 121 | 20354 | 20432 | isForeground=true | no | present (lines=13, id4127=yes, channel=yes) | present | yes | Asleep | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 20354 = 0
engine 20432 = 199
```

### T30

```
app 20354 = 200
engine 20432 = 199
```

### T120

```
app 20354 = 200
engine 20432 = 199
```

## Action output

```

```

## Restoration after the final snapshot

- Doze engaged (doze case only): no
- Doze release: n/a
- Screen restore: n/a

## Verdict

**PASS**

Reason: app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=20354 engine_pids=20432

## Case semantics

The screen was put to sleep with KEYCODE_POWER. PASS requires the app to be the resumed and focused activity at T0, the same app pid, the FGS foreground and the same engine pid at the final snapshot. The harness sends KEYCODE_WAKEUP after the final snapshot so the operator can continue; that does not unlock the device.

## Limits (applies to this case)

- Scope: API 29 baseline. API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
