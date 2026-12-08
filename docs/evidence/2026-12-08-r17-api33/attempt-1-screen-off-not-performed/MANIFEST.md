# R17 background case - screen-off

- Device: RF8N11X2BCH (API 33)
- Case: screen-off
- Action: input keyevent KEYCODE_POWER
- Case start: 2026-12-08T23:48:42.1256717+05:30
- Action issued: 2026-12-08T23:50:18.7993777+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 23:48:42 | 0 | 20502 | 21778, 23846 | isForeground=true | no | present (lines=2, id4127=no, channel=no) | present | yes | Awake | ACTIVE |
| T30 | 23:50:49 | 30 | 20502 | 21778, 23846 | isForeground=true | no | present (lines=2, id4127=no, channel=no) | present | yes | Dozing | ACTIVE |
| T120 | 23:52:26 | 127 | 20502 | 21778, 23846 | absent | no | present (lines=2, id4127=no, channel=no) | present | yes | Dozing | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 20502 = 0
engine 21778 = 0
engine 23846 = 0
```

### T30

```
app 20502 = 200
engine 21778 = 0
engine 23846 = 0
```

### T120

```
app 20502 = 0
engine 21778 = 0
engine 23846 = 0
```

## Action output

```

```

## Restoration after the final snapshot

- Doze engaged (doze case only): no
- Doze release: n/a
- Screen restore: n/a

## Verdict

**NOT-PERFORMED**

Reason: the app was not the resumed and focused activity at T0; unlock it and bring it to the foreground before this case

## Case semantics

The screen was put to sleep with KEYCODE_POWER. PASS requires the app to be the resumed and focused activity at T0, the same app pid, the FGS foreground and the same engine pid at the final snapshot. The harness sends KEYCODE_WAKEUP after the final snapshot so the operator can continue; that does not unlock the device.

## Limits (applies to this case)

- Scope: API 33 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
