# R17 background case - kill

- Device: EYA6CIDQORSSN7HQ (API 35)
- Case: kill
- Action: input keyevent KEYCODE_HOME; am kill com.crush.mobile
- Case start: 2026-12-09T15:50:29.0699267+05:30
- Action issued: 2026-12-09T15:50:59.4508316+05:30
- Action exit code: 0
- Wait target: T+30 s and T+120 s
- Precondition: foreground service isForeground=true
- Harness: tools/r17-background.ps1

## Snapshots

| snapshot | at | elapsed s | app pids | engine pids | FGS | app foreground | notification | wake lock (crush) | wake tag | wakefulness | deviceidle |
|---|---|---|---|---|---|---|---|---|---|---|---|
| T0 | 15:50:29 | 0 | 13252 | 13462 | isForeground=true | yes | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T30 | 15:51:33 | 30 | 13252 | 13462 | isForeground=true | no | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |
| T120 | 15:53:04 | 120 | 13252 | 13462 | isForeground=true | no | present (lines=10, id4127=yes, channel=yes) | present | yes | Awake | ACTIVE |

Elapsed is 0 at T0; later rows are seconds after the action completed.

## oom_score_adj

### T0

```
app 13252 = 0
engine 13462 = 0
```

### T30

```
app 13252 = 50
engine 13462 = 0
```

### T120

```
app 13252 = 50
engine 13462 = 0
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

- Scope: API 35 (deliberate API 30+ run). API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level. LMK is NOT-PERFORMED.
- LMK is NOT-PERFORMED: no mechanism was used to induce LMK; a trim request is not an LMK test.
- The harness asserts process/service survival, not turn completion. app.log is captured for review.
- Notification and process data are device output; tokens matching `[A-Za-z0-9_\-]{25,}` are masked as [redacted].
- No credential file (secure_api_keys.xml, crush.json) and no keystore material was read.
