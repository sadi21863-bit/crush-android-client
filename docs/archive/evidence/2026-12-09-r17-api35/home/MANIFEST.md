# R17 background case - home

- Device: EYA6CIDQORSSN7HQ (API 35)
- Case: home
- Action: input keyevent KEYCODE_HOME
- Case start: 2026-12-09T15:09:13.5665686+05:30
- Action issued: 2026-12-09T15:09:48.3138501+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 15:09:13 | 0 | 32595 | 786, 5155 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 15:10:18 | 30 | 32595 | 786, 5155 | isForeground=true | no | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T120 | 15:11:49 | 121 | 32595 | 786, 5155 | isForeground=true | no | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |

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
app 32595 = 50
engine 786 = 0
engine 5155 = 0
```

### T120

```
app 32595 = 50
engine 786 = 0
engine 5155 = 0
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

Reason: app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=32595 engine_pids=786, 5155

## Case semantics

HOME backgrounding. PASS requires the app to be the resumed and focused activity at T0, then the same app pid, the FGS foreground and the same engine pid, with the app no longer in the foreground at the final snapshot.

## Limits (applies to this case)

- Scope: API 35 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
