# R17 background case - force-stop

- Device: bbf8ca69 (API 29)
- Case: force-stop
- Action: am force-stop com.crush.mobile
- Case start: 2026-12-08T21:01:21.6993437+05:30
- Action issued: 2026-12-08T21:01:32.8240001+05:30
- Action exit code: 0
- Wait target: T+30 s and T+60 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 21:01:21 | 0 | 24536 | 24680 | isForeground=true | no | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 21:02:03 | 30 | none | none | absent | no | present (lines=7, id4127=yes, channel=yes) | none observed | no | Awake | ACTIVE |
| T60 | 21:02:33 | 61 | none | none | absent | no | present (lines=7, id4127=yes, channel=yes) | none observed | no | Awake | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 24536 = 200
engine 24680 = 100
```

### T30

```
no app or engine pid
```

### T60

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

- API 29 only. API 30+ behaviour is NOT-PERFORMED: no API 30+ device is available.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
