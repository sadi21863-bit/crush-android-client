# Cancel fault seam — research and design (`arm_cancel_hang` / `arm_cancel_fail`)

Research note, 2026-12-15. Companion to `docs/p2-cancel-contract.md` §5 and
`docs/FOUNDATION-GATE-MATRIX.md` §6 (P2 "still unverified (device)" column).
**Design only — not implemented; needs the owner's approval.**

## 1. The problem being solved

Three P2 rows are host-tested but not reproducible on a device:

| Row | Why the device cannot reach it today |
|---|---|
| A cancel POST that never answers (15 s `cancelDeadlineMs` → `cancel_timeout` → `CANCELLATION_UNKNOWN` + session quarantine + honest notice) | On a healthy engine the cancel POST is answered and the run unwinds in ~70–80 ms. |
| Project switch while the lease is `CANCELLING` (the container refuses, records `bindingBlockedReason`, and replays the deferred switch once the cancel settles — `AppContainerRunLeaseGuardTest`) | The switch guard is only visible while the lease is `CANCELLING`, which lasts <100 ms. |
| ViewModel/Activity recreation *inside* the `CANCELLING` window (the new VM must adopt `CANCELLING` and show "still stopping") | Same sub-100 ms window; the earlier API 29/35 runs recreated after the cancel had settled. |

The state machine for all three already exists and is pinned in JVM tests
(`RunLeaseRegistryTest`, `AppContainerRunLeaseGuardTest`). What is missing is a
way to **hold the lease in `CANCELLING`** long enough to poke the device.

## 2. Alternatives considered (why a seam is the practical route)

| Attempt | Outcome |
|---|---|
| Kill the engine during `CANCELLING` (`kill_engine`) | The engine death ends the turn locally (tool failure → unwind) and/or `onEngineStopped` settles the lease; it never produces a *hung* cancel POST. Measured 2026-12-15. |
| `SIGSTOP` the engine process | adb cannot signal app-owned processes on this ROM (SELinux), and it would freeze the whole engine, not just the cancel reply. |
| Point the cancel at a dead socket / restart the engine | That is `cancel_failed`/`engine_generation_changed`, which is a different (already host-tested) branch; the hang/timeout branch still needs an unanswered POST. |
| Network fault on the UDS cancel | The cancel is a local Unix-socket POST, not TCP; no device-side proxy sits in front of it. |
| Delay via `am`/Doze/force-stop | Those suspend the app, not one coroutine; they produce process-death/TTL paths, not `CANCELLING`. |
| Wait for a real engine stall | Non-deterministic, unbounded, not acceptable as evidence. |

So the only deterministic trigger is a **debug-only, opt-in seam** that makes
the next cancel POST hang or fail, exactly the way the existing R37 fault bridge
already injects crash points for recovery tests.

## 3. The existing R37 mechanism (what to reuse)

Already in the tree and used for recovery evidence:

- `app/src/main/java/com/crush/mobile/debug/FaultHooks.kt` — singleton in
  **main**; `enabled` defaults to **false**, so every call site is a no-op in
  release. Only `enableForDebugBridge()` flips it, and only the debug-source
  `FaultBridgeActivity` calls that. Armed hooks are one-shot `@Volatile`
  booleans; the process killer is injectable so `FaultHooksTest` can prove
  arming/one-shot/disabled without killing the JVM.
- `app/src/debug/java/com/crush/mobile/debug/FaultBridgeActivity.kt` +
  `app/src/debug/AndroidManifest.xml` — debug source set only; accepts exactly
  the allowlisted commands in `FaultHooks.ALLOWED_COMMANDS` via
  `am start -n com.crush.mobile/.debug.FaultBridgeActivity -a
  com.crush.mobile.FAULT --es fault <cmd>`. Exported (the ROM refuses shell
  `am start` on non-exported activities), no UI, finishes immediately.
  Release builds do not contain the class or the manifest entry.
- `tools/r37-fault.ps1` — PowerShell wrapper with a `ValidateSet` of commands,
  fails loudly if the bridge does not launch.
- `app/src/test/java/com/crush/mobile/debug/FaultHooksTest.kt` — allowlist
  parsing, disabled-never-fires, one-shot firing, independence.

The extension is therefore a few strings + one suspend hook + two call sites in
the same pattern — no new mechanism class.

## 4. Where the seam attaches

The cancel path in production:

```
ChatViewModel.stopStreaming()
  -> RunLeaseRegistry.requestCancellation(ref)            // sets CANCELLING, launches coroutine
      -> runCancellation(ref, identity)                   // bounded by cancelDeadlineMs = 15 s
          -> withTimeoutOrNull(15s) {
                 runCatchingNonCancellation { cancelOnServer(identity) }
             }
          // 2026-12-15 option (c): only after a 2xx...
          -> confirmFinished(identity)                    // polls confirmRunFinished up to 5 s
```

`AppContainer` supplies the two lambdas:

```kotlin
cancelOnServer = { identity -> runCanceller?.invoke(identity) ?: cancelRunOnServer(identity) }
confirmRunFinished = { identity -> runFinishedProbe?.invoke(identity) ?: isRunFinishedOnEngine(identity) }

private suspend fun cancelRunOnServer(identity: RunIdentity) {
    CrushApi(identity.port, socketPath = EngineSockets.socketPath(appContext, identity.instanceKey))
        .cancel(identity.workspaceId, identity.sessionId)     // <-- the POST
}
```

The seam goes **inside `cancelRunOnServer`, immediately before the POST**:

- a hang suspends *before* the HTTP call, so the registry's `withTimeoutOrNull`
  cancels it at 15 s → `cancel_timeout` → `CANCELLATION_UNKNOWN` + quarantine
  (exactly the production timeout path);
- releasing the hang lets the real POST run → normal option-(c) flow;
- a fail throws `IOException` before the POST → `cancel_failed:IOException` →
  `CANCELLATION_UNKNOWN` + quarantine (no probe — the POST never succeeded).

The `runCanceller` / `runFinishedProbe` test seams bypass `cancelRunOnServer`, so
the JVM container tests are unaffected.

## 5. Proposed design

### Commands (added to `FaultHooks.ALLOWED_COMMANDS` and `r37-fault.ps1`)

| Command | Effect on the **next** cancel POST | Consumed |
|---|---|---|
| `arm_cancel_hang` | holds before the POST until `release_cancel_hang` opens the gate, or the registry's 15 s deadline cancels the wait (`cancel_timeout`) | at first cancel |
| `arm_cancel_fail` | throws `IOException("fault: cancel_fail")` before the POST | at first cancel |
| `release_cancel_hang` | completes the pending gate so the held POST proceeds | never (idempotent no-op when nothing is held) |
| *(optional)* `arm_confirm_busy` | **not a cancel fault**: makes `isRunFinishedOnEngine` report busy for the next ~10 s, so a successful cancel 2xx runs the full 5 s confirm budget → `cancel_accepted_but_busy` → UNKNOWN + quarantine. This is the only way to device-test the option-(c) busy branch. | time-bounded |

### `FaultHooks` API sketch

```kotlin
const val ARM_CANCEL_HANG = "arm_cancel_hang"
const val ARM_CANCEL_FAIL = "arm_cancel_fail"
const val RELEASE_CANCEL_HANG = "release_cancel_hang"
const val ARM_CONFIRM_BUSY = "arm_confirm_busy"          // optional

private enum class CancelFault { NONE, HANG, FAIL }
private val cancelLock = Any()
private var cancelFault: CancelFault = CancelFault.NONE
private var cancelGate: CompletableDeferred<Unit>? = null

fun armCancelHang() { if (enabled) synchronized(cancelLock) {
    cancelGate = CompletableDeferred(); cancelFault = CancelFault.HANG
} }
fun armCancelFail() { if (enabled) synchronized(cancelLock) { cancelFault = CancelFault.FAIL } }
fun releaseCancelHang() { if (enabled) synchronized(cancelLock) { cancelGate?.complete(Unit) } }

/** Suspend before the cancel POST. No-op unless enabled + armed; one-shot. */
suspend fun beforeCancelPost() {
    if (!enabled) return
    val gate: CompletableDeferred<Unit>
    synchronized(cancelLock) {
        when (cancelFault) {
            CancelFault.NONE -> return
            CancelFault.FAIL -> { cancelFault = CancelFault.NONE
                AppLog.w(TAG, "armed cancel FAIL firing"); throw IOException("fault: cancel_fail") }
            CancelFault.HANG -> { cancelFault = CancelFault.NONE; gate = cancelGate ?: CompletableDeferred() }
        }
    }
    AppLog.w(TAG, "armed cancel HANG holding the POST")
    gate.await()          // released by release_cancel_hang, or cancelled by the 15 s registry timeout
    AppLog.w(TAG, "cancel HANG released; POST proceeds")
}
```

`resetForTest()` clears `cancelFault`/`cancelGate`; `FaultBridgeActivity` gains
the four `when` branches in the same shape as the existing arm commands.

### Why the hang is safe by construction

- It only exists in `FaultHooks`, and only runs when `enabled` is true — which
  only the debug-source `FaultBridgeActivity` sets. Release builds contain
  neither the bridge nor any caller of `arm*`; `beforeCancelPost` is a
  single volatile read returning immediately.
- It is **one-shot**: the first cancel consumes the arm; every later cancel goes
  straight to the real POST.
- It holds **no thread** — the coroutine suspends on a `CompletableDeferred`.
- It is **bounded**: the registry's existing `withTimeoutOrNull(15 s)` cancels
  the wait even if nobody issues `release_cancel_hang`.
- `release_cancel_hang` is idempotent and harmless when nothing is hung.
- A process restart forgets everything (`enabled` resets to false until the
  bridge is launched again).
- No secrets, no data access: the bridge still only accepts the allowlisted
  strings and logs "armed cancel HANG/FAIL".

## 6. Device scenarios the seam unlocks

Each row is deterministic and completes in seconds on the API 29 Redmi and the
API 35 phone. UI driving uses `tools/device_ui.py` (uiautomator2 +
`waitForIdleTimeout=0`), which now works on both.

| # | Scenario | Steps | Expected evidence |
|---|---|---|---|
| 1 | **Hung POST → timeout → UNKNOWN + quarantine** | `arm_cancel_hang`; start a run (Code `bash sleep 120` or Chat long text); Stop; screenshot during the hold; wait past 15 s | `stop tapped` → `cancel requested` (CANCELLING, UI "Stopping the agent…"), **no `lease ->` for ~15 s**, then `cancel NOT confirmed … (cancel_timeout)` → `lease … -> CANCELLATION_UNKNOWN (cancel_timeout)`; UI notice "Stop requested. The agent may still be finishing."; a second send is refused with the quarantine notice; `isSessionQuarantined` true until the engine restarts |
| 2 | **`arm_cancel_fail` → immediate UNKNOWN + quarantine** | `arm_cancel_fail`; run; Stop | `cancel_failed:IOException` within ms; UNKNOWN; same notice and quarantine; no idle probe was made |
| 3 | **Project switch during CANCELLING** | project A active; `arm_cancel_hang`; run in A; Stop; tap **Crush Chat** (calls `setActiveProject(null)`); screenshot; `release_cancel_hang` | during the hold: switch refused, `bindingBlockedReason` set, `Lifecycle: binding switch … deferred: a cancellation is unresolved` log; after release: the held POST runs → `CANCELLED (cancel_confirmed_idle)` → `maybeApplyDeferredBinding` applies → `activeProjectRef=null`, legacy instance on screen, notice cleared |
| 4 | **Recreation inside CANCELLING** | `arm_cancel_hang`; run; Stop; `am start -f CLEAR_TASK` (new Activity + new ViewModel while the lease is still CANCELLING); screenshot; `release_cancel_hang` | new `create MainActivity@…` while `lease ->` is still absent; the recreated VM shows "A previous turn on this agent is still stopping."; exactly one `cancel requested`; after release → CANCELLED, notice clears |
| 5 *(optional)* | **Accepted cancel, engine still busy** | `arm_confirm_busy`; run; Stop | POST succeeds; 5 s of probes; `cancel NOT confirmed … (cancel_accepted_but_busy)` → UNKNOWN + quarantine |

Rows 3 and 4 are the two rows the matrix currently lists as host-only; row 1 is
the "in-memory `CANCELLATION_UNKNOWN` window / hung cancel POST" row; row 5
would be the first device proof of the option-(c) busy branch.

## 7. Host test plan (with the implementation)

- `FaultHooksTest` additions (plain JVM + `runTest`):
  - the new commands are allowlisted and parse;
  - disabled: `beforeCancelPost()` neither hangs nor throws, even after arming;
  - `arm_cancel_fail`: throws `IOException` once, a second call is a no-op;
  - `arm_cancel_hang`: a coroutine calling `beforeCancelPost()` stays suspended
    until `release_cancel_hang`, then returns; one-shot; re-arm replaces the
    gate;
  - `release_cancel_hang` with nothing armed is a no-op;
  - timed path: wrapping the call in `withTimeoutOrNull(short)` cancels the
    wait and returns null (the registry's real 15 s path is already pinned in
    `RunLeaseRegistryTest`).
- No production-logic tests change: the registry/container are untouched; the
  hook is a no-op at the seam.

## 8. Implementation plan (small, in order)

1. `FaultHooks.kt`: add the four commands, the locked cancel-fault state, the
   `suspend fun beforeCancelPost()`, `armCancelHang/armCancelFail/
   releaseCancelHang`, `resetForTest` cleanup, optional `arm_confirm_busy`
   window + `consumeConfirmBusy()`.
2. `AppContainer.cancelRunOnServer`: add `FaultHooks.beforeCancelPost()` as the
   first line. (Optional: `FaultHooks.confirmBusyActive()` guard in
   `isRunFinishedOnEngine`.)
3. `FaultBridgeActivity`: branch the new commands (`arm*` / `release*`), log,
   finish. (`enabled` is already set at entry.)
4. `tools/r37-fault.ps1`: extend the `ValidateSet`. (Or a tiny
   `tools/cancel-fault.ps1`; extending avoids a second script.)
5. `FaultHooksTest`: the tests from §7.
6. Full host gate (expect 140 suites / ~1271 tests: +6 hook tests).
7. Device runs on API 29 (Redmi has the app + key) and API 35 (needs the APK
   installed + the owner's key, as before; the fault bridge is debug-only, so
   it ships in the debug APK). Drive with `tools/device_ui.py`; capture
   `app.log` excerpts and screenshots into a new evidence set
   `docs/evidence/2026-12-16-cancel-fault-seam/` (or dated by the run).
8. Docs: move rows 1–4 (and 5) from "host-only" to device-verified in
   `FOUNDATION-GATE-MATRIX.md` §6, update `p2-cancel-contract.md` §5, the
   evidence index in `GATE-REPORT.md`, and the state memo.

Estimated effort: code + tests ~1–2 h; gate ~35–50 min; device rows ~30–45 min
for both phones; docs ~20 min.

## 9. Open choices for the owner

1. **Include `arm_confirm_busy`?** It is not a cancel fault (it targets the new
   option-c confirm probe) but it is the only way to device-verify
   `cancel_accepted_but_busy`. Small addition; recommended.
2. **`release_cancel_hang` vs. timeout-only?** Without release, every hang ends
   at the 15 s timeout; the switch-replay-after-CANCELLED flow (row 3) would
   then replay after UNKNOWN instead of after a confirmed cancel. The release
   command costs ~5 lines and makes rows 3–4 finish in ~1 s. Recommended.
3. **Keep `FaultBridgeActivity` exported (as today)?** It is debug-only and
   allowlisted; changing its exposure is out of scope for this seam.

## 10. Implemented and run on device (2026-12-15)

Built as designed in §5, plus the two fixes the run surfaced:

- `FaultHooks`: `ARM_CANCEL_HANG`, `ARM_CANCEL_FAIL`, `RELEASE_CANCEL_HANG`,
  `ARM_CONFIRM_BUSY` added to `ALLOWED_COMMANDS`; locked cancel-fault state;
  `beforeCancelPost()` (one-shot; hang awaits a `CompletableDeferred`, re-arm
  releases an old waiter; fail throws `IOException`); `armConfirmBusy()` +
  `confirmBusyActive()` (10 s window, injectable monotonic clock for tests);
  `resetForTest()` clears all of it.
- `AppContainer.cancelRunOnServer`: `FaultHooks.beforeCancelPost()` before the
  POST. `AppContainer.isRunFinishedOnEngine`: returns false while
  `confirmBusyActive()`.
- `FaultBridgeActivity` branches + `tools/r37-fault.ps1` ValidateSet.
- `FaultHooksTest` 4 → 12; `RunLeaseRegistryTest` 30 → 31 (run_complete during
  the confirm budget wins, below); full gate recorded in `GATE-REPORT.md`.

Device run (Redmi, API 29, debug build with the seam) — full evidence in
`docs/evidence/2026-12-15-cancel-fault-seam/SUMMARY.md`:

| Row | Result |
|---|---|
| 1 — `arm_cancel_hang` → Stop → 15 s deadline | **PASS**: `cancel_timeout` → `CANCELLATION_UNKNOWN` (15.0 s) |
| 2 — `arm_cancel_fail` → Stop | **PASS**: `cancel_failed:IOException` → UNKNOWN in 19 ms |
| 3 — project A → project B switch during CANCELLING | **PASS**: deferred + `Projects error: Please wait - the previous turn is still being stopped on this agent.`; after `release_cancel_hang` → `CANCELLED (run_complete)` → B became Current |
| 4 — `CLEAR_TASK` recreation during CANCELLING | **PASS**: new Activity created while CANCELLING; recreated VM logged `adopted container lease state CANCELLING`; one POST; release → `CANCELLED (cancel_confirmed_idle)` |
| 5 — `arm_confirm_busy` | **PARTIAL**: the busy window stayed active for the whole 5 s confirm budget, but the engine's `RUN_COMPLETE` settled CANCELLED at +1.1 s (proof outranks the busy expiry); `cancel_accepted_but_busy` as a final outcome stays host-pinned; the pre-fix build's misleading "quarantined" log at budget expiry was fixed (below) |

**Defects the seam exposed (fixed):**

- `ChatViewModel.stopStreaming`: the pending handle and the interim
  "Stopping the agent…" notice were registered *after* `requestCancellation`.
  A cancel that fails synchronously (no suspension point) emits its outcome
  inline inside that call, so `onCancellationOutcome` took the no-handle branch
  and the real notice was then overwritten by the stale interim one. Now both
  are set before the call; the `!started` branch clears the handle and adopts
  the known outcome.
- `RunLeaseRegistry.runCancellation`: logged `cancel NOT confirmed … session
  quarantined, outcome UNKNOWN` even when `settle()` refused because
  `RUN_COMPLETE` had already settled the lease CANCELLED. The warning is now
  emitted only when `settle()` returned true; pinned by
  `a run_complete during the confirm budget wins over a still-busy probe`.

**Post-fix re-check (2026-12-16, API 29):** the gated post-fix build
(`gate-seam-2.log`, 140 suites / 1274 tests) was reinstalled in place and row 2
repeated (`arm_cancel_fail` before Allow once, then Stop at 15:01:57.201). Log
(`screens`/`logs` in the evidence folder): FAIL firing 15:01:57.210 →
`CANCELLATION_UNKNOWN (cancel_failed:IOException)` 15:01:57.212 → `finalize
stopped … confirmed=false` 15:01:57.220. UI at +1.0 s shows **"Stop requested.
The agent may still be finishing."** — the stale interim "Stopping the agent..."
notice is gone. Evidence:
`docs/evidence/2026-12-15-cancel-fault-seam/screens/row2-fail-notice-after-fix.png`
and `.../logs/applog-row2-after-fix.txt`.

**Tooling findings:**

- `am start -W` on the instantly-finishing fault bridge wedged adb for 256 s
  while the app was streaming (and left the adb server unresponsive until
  restarted). `tools/r37-fault.ps1` no longer passes `-W`; plain `am start`
  returns in ~1.7 s.
- `tools/device_ui.py` costs ~3.5–4.6 s per call (fresh process + connect); a
  timed row needs one connected script (used for rows 3–4).
- The model ends a bash-tool turn ~2.5 s after the grant when the tool
  backgrounds itself, so the hang is armed **before** tapping Allow once.

Not run on API 35 this pass (the phone is clean/uninstalled); the seam is
debug-only and ships in the debug APK, so a future API 35 run is the same
script once the APK is installed.

