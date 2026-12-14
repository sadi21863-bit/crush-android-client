# R17 background-survival run - 2026-12-08

Post-implementation foreground service (`specialUse`), API 29 device
(`bbf8ca69`, Redmi Note 7 Pro, Android 10). Each case used a fresh
`sleep 180` Code run; snapshots at T0, T+30 and T+60/100/120.

| Case | Verdict | Key observation |
|---|---|---|
| screen-off | **PASS** | T+120: same app pid 24536, same engine pid 24680, FGS `isForeground=true`, `mWakefulness=Asleep`, wake lock tag present; app `oom_score_adj` 200, engine 100 |
| home | **PASS** | T+120: same pids, FGS foreground, app no longer foreground; app adj 200, engine 100; notification and wake lock present |
| doze | **PASS** | T+100: `mState=IDLE`; same pids, FGS foreground; notification and wake lock present |
| kill | **PASS** | after `KEYCODE_HOME` + `am kill com.crush.mobile`: same app pid, FGS and engine survived at T+60. This is FGS protection, not process-death recovery |
| force-stop | **CONTROL-DIED-AS-EXPECTED** | app, engine child and FGS all gone; the system notification dump still shows a stale record for id 4127, but no service/process exists |
| LMK | **NOT-PERFORMED** | no mechanism used to induce LMK; a memory trim is not an LMK test |
| API 30+ | **NOT-PERFORMED** | no API 30+ device available |

## Smoke (not a case verdict)

The first harness attempt crashed before any action; its run continued. While it
was live, the foreground service was observed with notification id 4127, channel
`crush_background_runs`, category `progress`, one action, icon `ic_stat_crush`;
the engine child was alive and the host stopped on `RUN_COMPLETE`. See
`smoke/MANIFEST.md`.

## Limits

- API 29 only. API 31 background-start restrictions, API 33 notification denial,
  API 34 type/permission enforcement, API 35 `dataSync` limits and API 36
  behaviour are not verified.
- LMK was not reproduced. The measured `oom_score_adj` gap (app 200, engine 100)
  is evidence that the child is not re-adj'd with the parent; no orphan was
  produced.
- The kill PASS is FGS protection of the app process, not recovery of an
  execution. Turn completion is not asserted by the harness.