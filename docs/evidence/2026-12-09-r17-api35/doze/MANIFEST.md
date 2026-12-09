# R17 background case - doze

- Device: EYA6CIDQORSSN7HQ (API 35)
- Case: doze
- Action: dumpsys deviceidle force-idle
- Case start: 2026-12-09T15:18:13.1815134+05:30
- Action issued: 2026-12-09T15:18:36.2937130+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 15:18:13 | 0 | 32595 | 786, 5155 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 15:19:08 | 30 | 32595 | 786, 5155 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | IDLE |
| T120 | 15:20:38 | 120 | 32595 | 786, 5155 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | IDLE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 32595 = 0
engine 786 = 0
engine 5155 = 0
```

### T30

```
app 32595 = 0
engine 786 = 0
engine 5155 = 0
```

### T120

```
app 32595 = 0
engine 786 = 0
engine 5155 = 0
```

## Action output

```
Now forced in to deep idle mode

```

## Restoration after the final snapshot

- Doze engaged (doze case only): yes
- Doze release: Light state: ACTIVE, deep state: ACTIVE
[redacted]: false
[redacted]: false
- Screen restore: n/a

## Verdict

**PASS**

Reason: app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=32595 engine_pids=786, 5155

## Case semantics

Forced Doze. PASS requires Doze to have engaged (mState=IDLE), the same app pid, the FGS foreground and the same engine pid. Doze suspends network; this case does not assert that a provider call completed while idle. The harness always runs dumpsys deviceidle unforce after the final snapshot.

## Limits (applies to this case)

- Scope: API 35 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
