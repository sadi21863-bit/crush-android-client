# R17 background case - doze

- Device: bbf8ca69 (API 29)
- Case: doze
- Action: dumpsys deviceidle force-idle
- Case start: 2026-12-08T20:50:12.2847924+05:30
- Action issued: 2026-12-08T20:50:21.2660337+05:30
- Action exit code: 0
- Wait target: T+30 s and T+100 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 20:50:12 | 0 | 24536 | 24680 | isForeground=true | yes | present (lines=15, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 20:50:53 | 30 | 24536 | 24680 | isForeground=true | yes | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | IDLE |
| T100 | 20:52:04 | 100 | 24536 | 24680 | isForeground=true | yes | present (lines=14, id4127=yes, channel=yes) | present | yes | Awake | IDLE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 24536 = 0
engine 24680 = 100
```

### T30

```
app 24536 = 0
engine 24680 = 100
```

### T100

```
app 24536 = 0
engine 24680 = 100
```

## Action output

```
Now forced in to deep idle mode

```

## Restoration after the final snapshot

- Doze engaged (doze case only): yes
- Doze release: Light state: ACTIVE, deep state: ACTIVE
- Screen restore: n/a

## Verdict

**PASS**

Reason: app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=24536 engine_pids=24680

## Case semantics

Forced Doze. PASS requires Doze to have engaged (mState=IDLE), the same app pid, the FGS foreground and the same engine pid. Doze suspends network; this case does not assert that a provider call completed while idle. The harness always runs dumpsys deviceidle unforce after the final snapshot.

## Limits (applies to this case)

- API 29 only. API 30+ behaviour is NOT-PERFORMED: no API 30+ device is available.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
