# R17 background case - kill

- Device: bbf8ca69 (API 29)
- Case: kill
- Action: input keyevent KEYCODE_HOME; am kill com.crush.mobile
- Case start: 2026-12-08T20:59:35.8522986+05:30
- Action issued: 2026-12-08T20:59:45.6160795+05:30
- Action exit code: 0
- Wait target: T+30 s and T+60 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 20:59:35 | 0 | 24536 | 24680 | isForeground=true | no | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 21:00:18 | 30 | 24536 | 24680 | isForeground=true | no | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T60 | 21:00:49 | 60 | 24536 | 24680 | isForeground=true | no | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 24536 = 200
engine 24680 = 100
```

### T30

```
app 24536 = 200
engine 24680 = 100
```

### T60

```
app 24536 = 200
engine 24680 = 100
```

## Action output

```
HOME first: 
kill: 
```

## Restoration after the final snapshot

- Doze engaged (doze case only): no
- Doze release: n/a
- Screen restore: n/a

## Verdict

**PASS**

Reason: the same app pid and the foreground service survived am kill (engine child also survived); this is FGS protection, not process-death recovery

## Case semantics

HOME is sent first, then am kill. am kill only targets background processes: a visible app would survive regardless of the FGS, so the app must not be resumed for the test to mean anything. PASS means the same app pid and the FGS survived while backgrounded. That is FGS protection, not process-death recovery. Engine survival is reported separately: a dead engine with a live app is not a PASS for the execution, only for FGS protection.

## Limits (applies to this case)

- API 29 only. API 30+ behaviour is NOT-PERFORMED: no API 30+ device is available.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
