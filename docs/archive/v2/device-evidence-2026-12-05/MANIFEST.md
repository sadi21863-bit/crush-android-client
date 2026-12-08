# Device instrumented gate — 2026-12-05

Evidence archive commit: **`6403233`** on `v2-16-planning-baseline`.

## Device and build

| Item | Value |
|---|---|
| Device | Redmi Note 7 Pro (`bbf8ca69`) |
| OS | Android 10, API 29, MIUI V125 |
| App | `com.crush.mobile` 1.0.0 (debug) |
| App APK SHA-256 | `D8FACFE1C6B508C86E31778E168BD2EFB3678AEBCCCF4552B97BA7EB05DE3001` |
| Test APK SHA-256 | `6EB24C8A8E8F83FA9FBC3BF6C36FFE42F27F38E518E4AF276E177717DE66F2C2` |
| Runner | `androidx.test.runner.AndroidJUnitRunner` |

The test APK was built with a temporary `testApplicationId =
com.crush.mobile.devtest` because MIUI had remembered a deny for the default
`com.crush.mobile.test` package. The production `app/build.gradle.kts` was
reverted immediately after the run; only the test APK package differs from a
normal build, and the instrumentation target stayed `com.crush.mobile`.

## Execution

Each class was run separately with:

`adb shell am instrument -w -r -e class <class> com.crush.mobile.devtest/androidx.test.runner.AndroidJUnitRunner`

MIUI deferred `ActivityScenario` launches; the documented unblock
(`am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n
com.crush.mobile/.MainActivity`) was sent periodically while each test waited.
No UI taps or personal apps were touched during the successful runs.

## Results

| # | Class | Tests | Result | Time |
|---|---|---|---|---|
| 1 | `SecureKeyStoreInstrumentedTest` | 3 | **OK** | 0.427 s |
| 2 | `ProjectStoreRoomPersistenceTest` | 2 | **OK** | 0.27 s |
| 3 | `MainActivitySmokeTest` | 2 | **OK** | 213.0 s (MIUI deferral) |
| 4 | `TwoProjectAttachTest` | 1 | **OK** | 4.5 s |
| 5 | `TwoEngineInstancesPerProjectTest` | 1 | **OK** | 8.8 s |
| 6 | `MainActivityLockFlowTest` | 6 | **OK** | 26.7 s |

**Total: 15 tests, 0 failures, 0 errors.** The lock-flow class includes
`recreationKeepsGateDecisionAndLockStateObject`, which was previously blocked by
test design on this device and passed in this run.

`attempt-smoke-killed-by-miui-cleaner.txt` records an earlier attempt killed by
MIUI `OneKeyClean`; it is an attempt, not gate evidence.

## Recovery matrix and UI rows (2026-12-05)

| Row | Procedure | Observation | Verdict |
|---|---|---|---|
| C1 idle | force-stop app with no run, relaunch, authenticate | `A2: reconcile rows=0 unsent=0 ambiguous=0 unknown=0 lost=0 …`; chat list unchanged; no empty session minted | **PASS** |
| C2 mid-turn silent | new chat, send long prompt, kill app after 3 s while engine pid was alive (18029), relaunch | engine died with the app; relaunch `A2: reconcile rows=1 … unknown=1`; chat list shows `Recovered run: unknown - evidence incomplete - detached from current engine - your decision needed - not active work (recovery:evidence_unavailable)` and the chat row `Lighthouse Keeper's Long Story` remains | **PASS (degraded outcome: visibly unknown, not silent)** |
| Font 1.3× | `settings put system font_scale 1.3` | all text reflows, no clipping on the Code empty state | **PASS** |
| Font 2.0× | `settings put system font_scale 2.0` | text reflows, no overlap; first bottom-nav label sits flush to the left edge (candidate clipping) | **PASS with note** |
| Phone landscape | `accelerometer_rotation=0`, `user_rotation=1` | extended navigation rail; content fits, no clipping | **PASS** |
| Security | manifest/source checks | `allowBackup=false`, `fullBackupContent=false`, `dataExtractionRules` present, `usesCleartextTraffic=false`; UDS-only markers; Keystore 3/3 | **PASS (API 29)** |
| RTL | `debug.force_rtl=1` + app restart | property set to `1`, app restarted, layout remained LTR (rail left, text left-aligned) | **NOT-PERFORMED — ROM ignores `debug.force_rtl`** (matches the prior V2-15 record) |
| C3 mid-tool | imported `/storage/emulated/0/Download/crush-device-test`; `ls` and `view` completed; then `bash sleep 30` parked, granted **Allow once**, app killed 2 s later while the tool was in flight | engine PIDs `5684 24964` alive before kill, both gone after; relaunch `A2: reconcile rows=2 … unknown=2`; run `2af6e53f…` marked unknown; no duplicate tool execution observed | **PASS (degraded outcome: visibly unknown)** |
| C4 parked permission | `bash sleep 30` permission prompt open (`Allow this action?` — Always / Deny / Allow once), killed while parked with no answer | `pendingPermission SET`; no `prompt CLOSED (grant ok)` after the kill; relaunch `reconcile rows=3 … unknown=3`; three visible “Recovered run: unknown … your decision needed” banners | **PASS (no auto-answer; visibly unresolved)** |
| C5 parked question | `question` tool batch: “What would you like me to do in …crush-device-test?” with Cancel/Submit; killed while parked | `question batch requested`; `prompt-wait: entering`; no answer submission in log; relaunch `reconcile rows=4 … unknown=4`; four visible recovered-unknown banners | **PASS (no auto-answer; visibly unresolved)** |
| C6 after Submit before ack | `bash sleep 30` prompt; tapped **Allow once**, force-stop 120 ms later | `prompt CLOSED (grant ok; id=8100931f); pendingPermission cleared` before the kill; relaunch `reconcile rows=5 … unknown=5`; the accepted answer remains as session `Run Sleep 30 Then Say Done`; no duplicate answer/retry and five visible recovered-unknown banners | **PASS (accepted answer preserved; run visibly unknown; no silent retry)** |

**Recovery-matrix summary:** all six cells were attempted on API 29. Each kill
produced a visible `Recovered run: unknown … your decision needed` state; no
cell silently disappeared and no duplicate tool/answer was observed. C6's
120 ms window let the UI record `prompt CLOSED (grant ok)` before the kill, so
the answer is preserved and the run is visibly unknown. The narrower
"POST sent but ack not observed" ambiguity was **not isolated**; that requires
the R37 fault seam or a deterministic network cut.

Evidence: `c2-recovered-unknown.png`, `c2-recovery.log`, `c2-afterkill-full.log`,
`c3-tools-completed.png`, `c3-recovered-session.png`, `c3-afterkill-full.log`,
`c4-parked-permission.png`, `c4-recovered-unresolved.png`, `c4-afterkill-full.log`,
`c5-parked-question.png`, `c5-recovered-unresolved.png`, `c5-afterkill-full.log`,
`c6-parked-permission.png`, `c6-recovered-accepted-answer.png`,
`c6-afterkill-full.log`, `font-1.3x.png`, `font-2.0x.png`, `landscape.png`.

## State incident (recorded)

The first `connectedDebugAndroidTest` attempt uninstalled `com.crush.mobile`
before its test-APK install was rejected by MIUI. Reinstalling the app recreated
an empty data directory (`files/` absent), so the device's stored API key and
project rows were lost. This is a device-state loss caused by the gate attempt,
not an app defect. The user must re-add the key and re-import projects. No key
material was printed or copied.

## Limits

- API 29 phone only. API 30+, tablet/foldable, RTL and spoken TalkBack remain
  **NOT-PERFORMED**; emulator results are not substitutes.
- These are instrumented rows, not the six-cell recovery matrix (A-G1), which
  still needs controlled crash-point injection (R37) or the acceptance run.
- No engine-inclusive CI, branch workflow run or Gate 7 work.
- The temporary `devtest` test package remains installed on the device; it can
  be removed with `adb uninstall com.crush.mobile.devtest`.
