# R17 background case - force-stop

- Device: RF8N11X2BCH (API 33)
- Case: force-stop
- Action: am force-stop com.crush.mobile
- Case start: 2026-12-09T00:27:29.4419528+05:30
- Action issued: 2026-12-09T00:28:09.2834218+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 00:27:29 | 0 | 20502 | 21778, 23846 | isForeground=true | yes | present (lines=11, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 00:28:39 | 30 | none | none | absent | no | present (lines=3, id4127=no, channel=no) | present | yes | Awake | ACTIVE |
| T120 | 00:30:10 | 120 | none | none | absent | no | present (lines=3, id4127=no, channel=no) | present | yes | Awake | ACTIVE |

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

- Scope: API 33 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
