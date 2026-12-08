# R17 background case - home

- Device: RF8N11X2BCH (API 33)
- Case: home
- Action: input keyevent KEYCODE_HOME
- Case start: 2026-12-09T00:07:36.0581122+05:30
- Action issued: 2026-12-09T00:08:55.9548054+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 00:07:36 | 0 | 20502 | 21778, 23846 | isForeground=true | yes | present (lines=11, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 00:09:26 | 30 | 20502 | 21778, 23846 | isForeground=true | no | present (lines=11, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T120 | 00:11:29 | 153 | 20502 | 21778, 23846 | isForeground=true | no | present (lines=11, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |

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
app 20502 = 50
engine 21778 = 0
engine 23846 = 0
```

### T120

```
app 20502 = 50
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

**PASS**

Reason: app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=20502 engine_pids=21778, 23846

## Case semantics

HOME backgrounding. PASS requires the app to be the resumed and focused activity at T0, then the same app pid, the FGS foreground and the same engine pid, with the app no longer in the foreground at the final snapshot.

## Limits (applies to this case)

- Scope: API 33 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
