# Cancel fault seam — device verification (2026-12-15)

Device run of the debug-only cancel fault seam designed in
`docs/cancel-fault-seam-research.md`. It made the previously host-only P2 rows
reachable on hardware, and — like the earlier device runs — it found two small
real defects in the stop path along the way.

## 1. Environment and build

| Fact | Value |
|---|---|
| Device | Redmi Note 7 Pro (`violet`), **API 29**, serial `bbf8ca69` |
| App | debug build with the seam (`tools/r37-fault.ps1` commands), installed in place over the existing install (key/data kept) |
| Source | `v2-16-planning-baseline` + the seam commit + the stop-path fix commit (this evidence's subject) |
| Engine | Crush v0.100.0 (bundled) |
| Projects | `crush-device-test` and `logscan` (a second project was imported only for Row 3's cross-project switch; both were removed afterwards via the Projects surface, 2026-12-16) |
| Model | deepseek-v4.1-flash via opencode-go |

Commands added to `FaultHooks` / `FaultBridgeActivity` / `tools/r37-fault.ps1`:
`arm_cancel_hang`, `arm_cancel_fail`, `release_cancel_hang`, `arm_confirm_busy`.
The seam is a no-op unless the debug bridge enabled it; every arm is one-shot
(the busy window is time-bounded). Design and code sketch:
`docs/cancel-fault-seam-research.md`. Host pins: `FaultHooksTest` 4 → 12.

## 2. Results

| Row | Scenario | Result |
|---|---|---|
| 1 | Armed hang → Stop → POST never sent → 15 s registry deadline | **PASS** — `cancel_timeout` → `CANCELLATION_UNKNOWN` + quarantine (15.0 s measured) |
| 2 | `arm_cancel_fail` → Stop | **PASS** — `cancel_failed:IOException` → `CANCELLATION_UNKNOWN` + quarantine in **19 ms**; no idle probe. Re-checked on the post-fix build on 2026-12-16: the notice now reads "Stop requested. The agent may still be finishing." (§3a, `screens/row2-fail-notice-after-fix.png`). |
| 3 | Project switch (A → B) while the lease is `CANCELLING` | **PASS** — switch deferred + `Projects error: Please wait - the previous turn is still being stopped on this agent.`; after `release_cancel_hang` the POST ran, settled `CANCELLED`, the old engine stopped and project B became Current |
| 4 | Activity/ViewModel recreated (`CLEAR_TASK`) while `CANCELLING` | **PASS** — new `MainActivity` created while the lease was still CANCELLING; the recreated VM logged `adopted container lease state CANCELLING` (twice); one `cancel requested`; after release → `CANCELLED (cancel_confirmed_idle)` (probe path) |
| 5 | `arm_confirm_busy` → accepted cancel + busy probes | **PARTIAL** — the busy window stayed active for the whole 5 s confirm budget, but the engine's `RUN_COMPLETE` settled `CANCELLED` at +1.1 s (proof outranks the busy expiry). At budget expiry the pre-fix build logged a misleading "cancel NOT confirmed … quarantined" although `settle` was refused — fixed (see §3). The `cancel_accepted_but_busy` *final outcome* stays host-pinned (`RunLeaseRegistryTest`, `AppContainerRunLeaseGuardTest`). |

## 3. Defects found and fixed

**(a) `stopStreaming` lost a synchronous outcome (row 2).** The debug cancel-fail
fault throws before any suspension point, so `runCancellation` ran inline inside
`requestCancellation` (container scope is `Main.immediate`) and emitted its
outcome while `pendingCancellation` was still unset. `onCancellationOutcome`
took the no-handle branch (correctly setting "Stop requested. The agent may still
be finishing."), and then `stopStreaming` overwrote it with the interim
"Stopping the agent…" notice and set `pendingCancellation` afterwards — leaving
the stale interim notice and skipping `finalizeStoppedRun`. Fix: register
`pendingCancellation = handle` and set the interim "Stopping the agent…" notice
**before** calling `requestCancellation`; in the `!started` branch clear the
handle if still ours and adopt the known outcome.

**Post-fix re-check — PASS (2026-12-16, API 29).** Reinstalled the gated
post-fix build (`app-debug.apk` from `gate-seam-2.log`) in place, reopened the
`logscan` session, sent "run the bash command sleep 120", armed `arm_cancel_fail`
before tapping Allow once, then tapped Stop (15:01:57.201). The log excerpt
(`logs/applog-row2-after-fix.txt`) shows the fail firing at 15:01:57.210,
`CANCELLATION_UNKNOWN (cancel_failed:IOException)` at 15:01:57.212, and
`finalize stopped run=31a0e7a8 confirmed=false` at 15:01:57.220. At +1.0 s the
UI shows exactly the final notice **"Stop requested. The agent may still be
finishing."** (`screens/row2-fail-notice-after-fix.png`) — the stale interim
"Stopping the agent..." notice is gone.

**(b) Misleading "session quarantined" log after `RUN_COMPLETE` won (rows 3, 5).**
When `RUN_COMPLETE` settled the lease `CANCELLED` during the 5 s confirm budget,
the confirm loop still expired and logged `cancel NOT confirmed … session
quarantined, outcome UNKNOWN` even though `settle()` refused (already terminal)
and no quarantine was applied. Fix: log that warning only when `settle()`
returned true. Pin: `RunLeaseRegistryTest` *a run_complete during the confirm
budget wins over a still-busy probe* (now 31 tests).

## 4. Log excerpts (device local time)

Row 1 — hung POST → 15 s timeout (the gap is the evidence):

```
20:17:37.213 I/ChatViewModel: stop tapped run=f76ab86a lease=1dd6a02e
20:17:37.245 W/FaultHooks: armed cancel HANG holding the POST
20:17:37.246 I/RunLease: cancel requested key=p3db513e7 run=dcccba08
20:17:52.254 W/RunLease: cancel NOT confirmed for run=dcccba08 (cancel_timeout); session quarantined, outcome UNKNOWN
20:17:52.261 I/RunLease: lease 1dd6a02e key=p3db513e7 -> CANCELLATION_UNKNOWN (cancel_timeout)
```

Bonus: the run then finished naturally at 20:19:28 (`RUN_COMPLETE CONFIRMED`),
and the log shows `late run_complete for run=dcccba08 released the quarantine on
session bc239995` — the late-completion retirement path on device. A send right
after that succeeded (the earlier "send refused while quarantined" check was
missed only because the natural completion had already retired it).

Row 2 — cancel fail (before the fix; the log path is unchanged after it):

```
20:38:35.277 I/ChatViewModel: stop tapped run=5b9c168b lease=8b896483
20:38:35.290 W/FaultHooks: armed cancel FAIL firing before the POST
20:38:35.292 W/RunLease: cancel NOT confirmed for run=8623f08e (cancel_failed:IOException); session quarantined, outcome UNKNOWN
20:38:35.296 I/RunLease: lease 8b896483 key=p3db513e7 -> CANCELLATION_UNKNOWN (cancel_failed:IOException)
```

Row 3 — cross-project switch deferred, then replayed:

```
22:00:11.085 I/ChatViewModel: stop tapped run=079693c9 lease=3dcec04a
22:00:11.090 W/FaultHooks: armed cancel HANG holding the POST
22:00:11.090 I/RunLease: cancel requested key=p3db513e7 run=2d12df4a
22:00:12.943 W/Lifecycle: binding switch to 'p07e732cf' deferred: a cancellation is unresolved on [p3db513e7]
22:00:15.610 W/FaultHooks: cancel HANG released; POST proceeds
22:00:15.636 I/ExecutionEventAdapter: feed key=p3db513e7 type=RUN_COMPLETE attribution=CONFIRMED epoch=7
22:00:15.641 I/Lifecycle: stopping project engine for instance 'p3db513e7' (no run in flight)
22:00:15.850 I/RunLease: lease 3dcec04a key=p3db513e7 -> CANCELLED (run_complete)
```

UI during the hold (`screens/row3-switch-deferred.png`): "Projects error: Please
wait - the previous turn is still being stopped on this agent."; `crush-device-test`
still Current. After release (`screens/row3-switch-after-release.png`): `logscan`
is Current.

Row 4 — recreation inside CANCELLING:

```
22:05:14.069 I/ChatViewModel: stop tapped run=53053c20 lease=f60773c7
22:05:14.078 W/FaultHooks: armed cancel HANG holding the POST
22:05:14.079 I/RunLease: cancel requested key=p07e732cf run=ded1e894
22:05:14.289 I/App: create MainActivity@206015985
22:05:14.452 I/ChatViewModel: adopted container lease state CANCELLING for instance 'p07e732cf'
22:05:14.489 I/ChatViewModel: adopted container lease state CANCELLING for instance 'p07e732cf'
22:05:17.874 W/FaultHooks: cancel HANG released; POST proceeds
22:05:17.925 I/RunLease: lease f60773c7 key=p07e732cf -> CANCELLED (cancel_confirmed_idle)
```

The recreated Activity lands on the session list first
(`screens/row4-recreated-cancelling.png`, "Loading sessions…"); the VM's
`adoptLeaseState` already ran (`adopted container lease state CANCELLING`), and
the "A previous turn on this agent is still stopping." notice belongs to the chat
surface once the session is opened. After release the held POST proceeded and
the option-(c) probe settled `CANCELLED (cancel_confirmed_idle)` 51 ms later.

Row 5 — confirm-busy attempt (pre-fix log):

```
21:02:21.521 I/ChatViewModel: stop tapped run=c5e9902f lease=d513deb6
21:02:21.525 I/RunLease: cancel requested key=p3db513e7 run=33a19085
21:02:22.673 I/RunLease: lease d513deb6 key=p3db513e7 -> CANCELLED (run_complete)
21:02:26.622 W/RunLease: cancel NOT confirmed for run=33a19085 (cancel_accepted_but_busy) …
```

## 5. Tooling findings from this run

- **`am start -W` on the fault bridge can wedge adb.** While the app was
  streaming, `am start -W -n …/.debug.FaultBridgeActivity …` blocked for 256 s
  and left the adb server unresponsive for plain `adb shell` too (a server
  restart fixed it). Plain `am start` (no `-W`) returns in ~1.7 s and the bridge
  runs. `tools/r37-fault.ps1` now omits `-W`.
- **`tools/device_ui.py` costs ~3.5–4.6 s per invocation** (fresh Python process +
  uiautomator2 connect). Timed rows (Stop → hold → switch/recreate) must run in a
  single connected script; the threshold sequences here were executed that way.
- The model ends a bash-tool turn ~2.5 s after the permission is granted when the
  tool backgrounds itself (`sleep 120` → `job_output` after 1 s), so the hang
  must be armed **before** granting. That is a test-sequence fact, not a product
  one.

## 6. Not performed

- The seam was not run on the API 35 phone this pass (it is uninstalled/clean;
  re-running there needs the manual install + key again).
- `cancel_accepted_but_busy` as a **final** outcome was not forced on device:
  the engine's `RUN_COMPLETE` settled first (row 5). The branch remains pinned by
  `RunLeaseRegistryTest` (accepted-but-busy, throw, busy-then-idle) and
  `AppContainerRunLeaseGuardTest` (container deadline test).
- Quarantine-overflow row stays host-only (33 unresolved stops is a backstop).
- Host gate on the finished source: **140 suites / 1274 tests / 0 failures / 0
  errors / 0 skipped**, engine-inclusive debug APK, lint 0 errors / 1
  pre-existing warning (log `gate-seam-2.log`, local).

## 7. Device cleanup (2026-12-16)

After the post-fix re-check: both test projects removed in the app's Projects
surface (`No Code projects yet`), `READ_EXTERNAL_STORAGE` and
`WRITE_EXTERNAL_STORAGE` revoked (`granted=false`), `/sdcard/seam3.png` and
`/sdcard/seam5.png` deleted. App relaunched at the lock prompt, left installed
with the stored key untouched (`shared_prefs/secure_api_keys.xml` present).

## 8. Files

- `screens/row2-fail-notice.png` (pre-fix, stale interim notice),
  `row2-fail-notice-after-fix.png` (post-fix 2026-12-16, "Stop requested. The
  agent may still be finishing."), `row3-switch-deferred.png`,
  `row3-switch-after-release.png`, `row4-recreated-cancelling.png`,
  `row4-after-release.png`, `row5-confirm-busy.png`.
- `logs/applog-seam-device-run.txt` — the full `files/app.log` from the device
  run (19:40–22:10 local).
- `logs/applog-row2-after-fix.txt` — 2026-12-16 post-fix row 2 excerpt
  (15:01:44–15:01:59 device local time).
