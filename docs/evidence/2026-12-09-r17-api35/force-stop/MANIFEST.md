# R17 background case - force-stop

- Device: EYA6CIDQORSSN7HQ (API 35)
- Case: force-stop
- Action: am force-stop com.crush.mobile
- Case start: 2026-12-09T15:55:05.1450337+05:30
- Action issued: 2026-12-09T15:55:40.0960556+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 15:55:05 | 0 | 13252 | 13462 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 15:56:10 | 30 | none | none | absent | no | none observed | present | yes | Awake | ACTIVE |
| T120 | 15:57:40 | 120 | none | none | absent | no | none observed | present | yes | Awake | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 13252 = 0
engine 13462 = 0
```

### T30

```
no app or engine pid
```

### T120

```
no app or engine pid
```

## Action output

```

```

## Restoration after the final snapshot

- Doze engaged (doze case only): no
- Doze release: n/a
- Screen restore: n/a

## Verdict

**CONTROL-DIED-AS-EXPECTED**

Reason: force-stop removed the app process; control only, not a survival pass

## Case semantics

force-stop is the control. The expected outcome is death of the package and its service; CONTROL-DIED-AS-EXPECTED is not a survival pass. A surviving package makes the control invalid (FAIL).

## Limits (applies to this case)

- Scope: API 35 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
