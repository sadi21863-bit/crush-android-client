# Device validation runbook (2026-12-05)

This is the repeatable procedure for the remaining device rows. It does not
authorize new code, R37 or Gate 7. Every claim recorded from these steps must
name the device, API level, build SHA-256 and the exact command.

## 1. Prerequisites

- Device on API 29 or later, arm64-v8a, USB debugging enabled, **unlocked**.
- `app/build/outputs/apk/debug/app-debug.apk` installed
  (`adb install -r app-debug.apk`).
- A provider key already stored through the app UI. Never paste a key into a
  shell command, log or report.
- The instrumented APK built by `:app:assembleDebugAndroidTest`.
- For MIUI: the owner must approve the “Install via USB” prompt. Do **not**
  inject taps at the prompt; a wrong coordinate can open other apps.

## 2. Instrumented gate (API 29 — PASSED 2026-12-05)

Run each class separately so one activity test cannot poison another:

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$runner = "com.crush.mobile.test/androidx.test.runner.AndroidJUnitRunner"
$classes = @(
  "com.crush.mobile.SecureKeyStoreInstrumentedTest",
  "com.crush.mobile.ProjectStoreRoomPersistenceTest",
  "com.crush.mobile.MainActivitySmokeTest",
  "com.crush.mobile.TwoProjectAttachTest",
  "com.crush.mobile.TwoEngineInstancesPerProjectTest",
  "com.crush.mobile.MainActivityLockFlowTest"
)
foreach ($c in $classes) {
  & $adb shell am instrument -w -r -e class $c $runner
}
```

MIUI defers `ActivityScenario` launches. While a class is waiting, send the
launcher unblock (this is safe; it does not tap):

```powershell
& $adb shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.crush.mobile/.MainActivity
```

Record: class, test count, result, time. The 2026-12-05 run was 15/15 on the
Redmi Note 7 Pro (API 29); evidence is in `device-evidence-2026-12-05/`.

## 3. Six-cell recovery matrix (A-G1)

Requires a run in flight and controlled kills. R37 is implemented as a
debug-source-only bridge. Use `tools/r37-fault.ps1`; it fails loudly when the
component is unreachable, so a denied injection is never a pass.

| Cell | Kill point | Required observation |
|---|---|---|
| C1 idle | app process, no run | clean start; no phantom run, no empty session |
| C2 mid-turn silent | app while streaming, frames quiet | reattach + reconcile, reconstruct, or visibly lost — never silent disappearance |
| C3 mid-tool | app while a tool runs | no duplicated tool execution; transcript matches or is visibly incomplete |
| C4 parked permission | app with a permission prompt open | no automatic answer; prompt visible/bounded or lost visibly |
| C5 parked question | app with a question batch open | same as C4, batch identity preserved |
| C6 after Submit, before ack | app between answer POST and ack | finalize from history, or explicit ambiguous submission; never a silent retry |

Commands:

```powershell
# C6: crash exactly after the answer POST resolves, before the ack is recorded
powershell -File tools/r37-fault.ps1 -Fault arm_question_answer_crash
# or, for a permission grant:
powershell -File tools/r37-fault.ps1 -Fault arm_permission_answer_crash

# Engine death while the app stays alive (scenario 7)
powershell -File tools/r37-fault.ps1 -Fault kill_engine

# Immediate app-process crash (C2/A-G1)
powershell -File tools/r37-fault.ps1 -Fault crash_app

# Fallback process-level kills when a cell does not need the bridge
& $adb shell am kill com.crush.mobile          # background kill; ROM-dependent
& $adb shell am force-stop com.crush.mobile    # harder stop
& $adb logcat -c; & $adb logcat -d > cell-<n>.log
```

For each cell capture: five P0-E2 facts, whether the engine survived, the
visible outcome, and whether the pass criterion was observed. A cell that was
not run is `NOT-PERFORMED`, never “passed”.

Record placement (2026-12-06): after a recovery kill the chat list must show
ONE compact entry — “N recovered run(s) … Details are in Diagnostics” with a
View action — never one detail line per kill. The per-run outcomes live in
Diagnostics' “Recovered runs” card and in the copied report.

Dismissal (2026-12-06): acknowledging every record from the Diagnostics card
must remove the banner from the list and keep it gone after a force-stop and
relaunch. The execution rows stay in the database; only their presentation is
suppressed.

Answer-post cells (2026-12-08): both C6 hooks were run on the API 29 device.
Question: `reconcile rows=5` → `rows=6, unknown=6`; permission: `rows=6` →
`rows=7, unknown=7`. Each produced exactly one fail-closed `unknown` record and
no duplicate session, and the older records stayed dismissed. Evidence is in
`docs/v2/device-evidence-2026-12-08-r37-c6/`. When `tools/r37-fault.ps1` is
called while a permission/question dialog is visible, its `am start -W` can
wait on the modal activity even though the bridge has already run. If that
happens, use the raw start and verify arming before answering:

```powershell
& $adb shell am start -n com.crush.mobile/.debug.FaultBridgeActivity `
  -a com.crush.mobile.FAULT --es fault arm_permission_answer_crash
& $adb logcat -d | Select-String 'R37Fault.*armed'
```

Do not answer until the `armed ...` line is observed; the hook is one-shot.

## 4. API/accessibility rows

| Row | Procedure | Pass criterion |
|---|---|---|
| API 30+ | repeat §2 on an API 30+ device | same 15/15, no new crash |
| Tablet/foldable | launch on a large screen, rotate | no clipped controls; nav rail/window layout usable |
| RTL | set an RTL locale on a device that honors it | mirrored layout, no truncated text |
| Font 1.3× / 2.0× | `settings put system font_scale 1.3` then `2.0` | no overlap/clipping; controls reachable |
| TalkBack | enable TalkBack, traverse Settings, chat list, both nav layouts | spoken labels (not just focus), logical order |
| Touch targets | inspect primary actions | ≥48 dp, no overlap |

Reset after font/RTL runs: `settings put system font_scale 1.0`; restore locale.

## 5. Security rows (B5)

- `SecureKeyStoreInstrumentedTest` + lock-flow cipher round-trip (§2).
- `tools/check-secrets.ps1` → PASS.
- Confirm no plaintext key in app-private files without printing values:
  `adb shell run-as com.crush.mobile ls files` and inspect file **names** only;
  never `cat` credential files into the transcript.
- Backup: `allowBackup=false` and `data_extraction_rules.xml` present.
- Network: UDS only; no TCP listener.

## 6. Evidence convention

Store each session under `docs/v2/device-evidence-<date>/` with:

- `MANIFEST.md` — device, API, build SHA-256, commands, results, limitations.
- Raw per-class/per-cell logs.
- `NOT-PERFORMED` rows listed explicitly.

Never commit a key, a key fragment, or a screenshot containing one.
