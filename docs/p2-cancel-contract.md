# P2 cancel contract — what the engine actually promises, and the best we can do

Research note, 2026-12-15. Companion to
`docs/evidence/2026-12-15-p2-cancel-device/SUMMARY.md` (device evidence) and
`docs/FOUNDATION-GATE-MATRIX.md` §6 (P1–P4 acceptance). **No code changed by
this note**; it records the measured gap, the upstream contract, the options and
a recommendation.

## 1. What we measured

On both API 29 (`bbf8ca69`) and API 35 (`EYA6CIDQORSSN7HQ`), pressing Stop with a
`bash sleep 120` tool running produced:

```
stop tapped run=… lease=…
unwind kept lease … (container owns a stopped run)
cancel requested key=… run=…
lease … -> CANCELLED (cancel_confirmed)     ← 71 ms (API 29) / 82 ms (API 35)
```

The cancel POST returned 2xx quickly, the tool stopped, and the UI cleared the
notice. But the engine log then showed continued work in the same session:

```
01:54:56 settleToolCalls: Settling a tool call that will never be answered
          … reason: Error: user cancelled assistant tool calling
02:19:45 settle.go: Injecting synthetic tool result for orphaned tool call
02:19:45 agent: ModelProvider called … session 7078de5d
02:20:52 agent: ModelProvider called … session 7078de5d
02:22:16 agent: ModelProvider called … session 7078de5d
```

So a cancel 2xx is "accepted", not "the run is over". The app currently treats
it as the latter. P3 identity stops the late frames from contaminating a newer
run (they arrive `attribution=UNATTRIBUTED`), but the *claim* in the UI/lease is
ahead of the engine's own state.

## 2. What the engine actually does (Crush v0.100.0 source)

Pinned tag `v0.100.0`, read from `github.com/charmbracelet/crush`:

- Route: `POST /v1/workspaces/{id}/agent/sessions/{sid}/cancel` →
  `handlePostWorkspaceAgentSessionCancel` (`internal/server/endpoints.go`).
- `coordinator.Cancel(sessionID)` stops detached subagents for the session, then
  `sessionAgent.Cancel(sessionID)`.
- `sessionAgent.Cancel` (`internal/agent/agent.go`) cancels the **active run's
  context** (`ac.cancel()`), and deliberately **keeps the entry in
  `activeRequests`** — comment: "we need the entry to remain in activeRequests
  so `IsBusy()` returns true until the goroutine fully completes (including
  error handling that may access the DB)". It also records a "pending cancel"
  mark for accepted-but-not-yet-active runs (cancel-on-entry).
- `sessionAgent.IsBusy()` / `IsSessionBusy(id)` are defined as "an entry exists
  in `activeRequests`". The sessions list surfaces this as `is_busy`;
  `EngineSessionEvidence` already consumes it as "run active".
- A cancel-on-entry run returns `context.Canceled` and **explicitly emits
  `RunComplete`** (because it never reaches the streaming defer). The active-run
  path ends through the run's own unwind; in our device runs **no `RunComplete`
  frame arrived** after the cancel, so we cannot rely on it.

**Contract as implemented:** 2xx = the cancel was accepted and the run's context
was cancelled. The run is *finished* when the session is no longer busy (the
goroutine has cleaned up), or when a terminal assistant message/RunComplete is
observed. Nothing in the 2xx itself proves the run is done.

## 3. Options

| Option | What it claims | UX | Safety vs the measured gap | Cost |
|---|---|---|---|---|
| **(a) status quo** — 2xx ⇒ CANCELLED | "the run stopped" | fast (70–80 ms) | **Wrong**: the engine can keep working (observed) | zero |
| **(b) require `RUN_COMPLETE`** | "proven stopped" | every ordinary Stop likely becomes UNKNOWN + session quarantined until engine restart, because the active-cancel path did not publish RunComplete in our runs | safe but **unusable** | small |
| **(c) confirm idle via per-session `is_busy`** after the 2xx | "2xx accepted, engine says the session is no longer busy" | still fast: poll immediately, then every ~200 ms up to a short budget (e.g. 3–5 s); normally resolves in the first probe | **Matches the engine's own definition of finished**; still-busy or unanswerable ⇒ UNKNOWN + quarantine | small: one suspend callback + one API read + tests |
| **(d) hybrid** — (c) plus an optional short grace for a terminal frame | same as (c), with a cheaper path when the frame is observed | same | same | small+ |

Notes that matter:

- The app already has the primitive: `agentInfo(workspaceId).isBusy` is used by
  the stream idle watchdog, and the **per-session** `is_busy` is already parsed
  in `Session` and used by reconciliation. Option (c) adds no new endpoint.
- Per-session is the right scope. `AgentInfo.is_busy` is coordinator-wide ("any
  session busy") and would keep a Stop waiting on an unrelated background run.
  `IsSessionBusy` includes subagents, which is exactly the "still working on
  this session" question.
- The budget must be bounded and fail-closed: if the probe cannot answer, the
  outcome is UNKNOWN (never a claimed stop), which is already the registry's
  documented policy.
- This also gives the UI better wording: `cancel_accepted_but_still_busy`
  explains the "may still be finishing" notice instead of implying a failed
  request.

## 4. Recommendation

**Adopt (c)** — the smallest honest change:

1. `cancelOnServer` stays the POST; its success means "accepted".
2. After a successful POST, `RunLeaseRegistry` asks a new
   `confirmRunFinished(identity): Boolean` callback (deadline ~3–5 s, one
   immediate probe then ~200 ms interval).
3. `true` → `CANCELLED ("cancel_confirmed_idle")`.
   `false`/timeout/throw → `CANCELLATION_UNKNOWN ("cancel_accepted_but_busy")`,
   which already quarantines the session and shows the honest notice.
4. Tests: registry cases for confirmed-idle, still-busy, probe-throws; container
   test that the probe uses the frozen identity (P3) and the session, not the
   current VM fields.
5. Device re-run: the existing S1/S3 scripts on both phones; expected log is
   `cancel requested` → `lease … -> CANCELLED (cancel_confirmed_idle)` in the
   normal case, and UNKNOWN only when the engine really keeps working.

This closes the measured gap without turning Stop into an UNKNOWN-by-default
experience. It is strictly more informative than (a) and strictly more usable
than (b).

## 5. The host-only rows — what "best" looks like

The rows that could not be exercised on hardware are not fundamentally
unobservable; they are **not injectable today**:

- **In-memory `CANCELLATION_UNKNOWN` window / hung cancel POST.** On a healthy
  engine the POST is answered in ~70–80 ms, and the fault bridge can only kill
  the engine (which ends the turn locally). A deterministic device run needs a
  way to make the cancel hang or fail *without* changing the engine generation.
- **Project switch during a pending cancel.** Same prerequisite: the guard is
  only visible while the lease is CANCELLING, which lasts <100 ms today.

**Best available:** extend the **debug-only** fault bridge (`FaultHooks`, the
R37 mechanism that already lives in a debug source set) with
`arm_cancel_hang` / `arm_cancel_fail`. `cancelOnServer` consults the hook only in
debug builds. Then a single device run on each API level can deterministically
cover:

1. hang → CANCELLING → 15 s deadline → `CANCELLATION_UNKNOWN` + session
   quarantine + honest notice;
2. hang + switch project → `setActiveProject` refused/deferred with
   `bindingBlockedReason`, replayed once the cancel resolves (the
   `AppContainerRunLeaseGuardTest` behaviour, now on hardware);
3. hang + force ViewModel recreation → the new VM adopts CANCELLING (the
   sub-100 ms window is now minutes wide);
4. `arm_cancel_fail` → immediate UNKNOWN, same quarantine.

Cost: a small debug-only hook (no production path change), 2 device runs. If a
debug seam is not acceptable, these rows stay host-pinned and are documented as
such — they are the only rows where the device adds nothing today.

**Update (2026-12-15):** the debug seam was approved and implemented —
`arm_cancel_hang`, `arm_cancel_fail`, `release_cancel_hang` (+ `arm_confirm_busy`
for the option-(c) busy branch). Rows 1, 3 and 4 above were then exercised on
the API 29 Redmi and passed; full design, results and the two stop-path defects
the run exposed are in `docs/cancel-fault-seam-research.md` §10 and
`docs/evidence/2026-12-15-cancel-fault-seam/SUMMARY.md`.

## 6. Decision summary

| Question | Recommendation |
|---|---|
| Cancel 2xx semantics | Treat as **accepted**, not finished. Adopt (c). |
| Proof of finish | Per-session `is_busy == false` within a bounded budget; else UNKNOWN + quarantine. |
| Host-only rows | Add the debug-only cancel fault seam and run the four cases on API 29 + 35; otherwise keep them host-pinned with this note as the reason. |
| Overflow row | Stays host-only (33 unresolved stops is a backstop, not a user path). |
| What not to do | Do not require RUN_COMPLETE (b): the active-cancel path did not publish it, and Stop would become UNKNOWN by default. |

## 7. Implementation — option (c) adopted (2026-12-15)

Approved by the owner and implemented:

- **`RunLeaseRegistry`** now requires a `confirmRunFinished(identity): Boolean`
  probe. After a cancel POST succeeds it polls the probe once immediately and
  then every `CONFIRM_POLL_INTERVAL_MS` (200 ms) up to `confirmDeadlineMs`
  (default 5 s):
  - probe answers idle → `CANCELLED ("cancel_confirmed_idle")`;
  - still busy, throw, or budget expiry → `CANCELLATION_UNKNOWN
    ("cancel_accepted_but_busy")`, which quarantines the session and keeps the
    honest notice;
  - a failed or timed-out cancel POST never probes the engine; its outcomes
    (`cancel_timeout`, `cancel_failed:…`) are unchanged.
- **`AppContainer`** wires the real probe (`isRunFinishedOnEngine`): it reads
  `CrushApi.listSessions(workspaceId)` and returns `!session.isBusy` for the
  frozen `identity.sessionId`. A missing session or unreadable list is **not**
  proof of idle (returns false / throws, which the registry treats as not
  proven). Test seams: `runCanceller` (existing) and `runFinishedProbe` (new).
- **Tests:** `RunLeaseRegistryTest` 26 → **30** (accepted-but-busy is UNKNOWN +
  quarantined; busy-then-idle within budget is CANCELLED; a throwing probe is
  not proof; a failed POST never probes) and `AppContainerRunLeaseGuardTest`
  5 → **6** (the container's real callback with a still-busy engine settles
  UNKNOWN after the deadline). The test harness now runs the registry on a
  FOREGROUND test context for both eager and queued modes, because
  coroutines-test 1.11's `advanceUntilIdle()` skips background-marked work and
  would otherwise never advance the confirm polling.
- **Not implemented:** the debug-only cancel fault seam
  (`arm_cancel_hang` / `arm_cancel_fail`) proposed in section 5 was not part of
  this approval; the host-only rows stay host-pinned with the reason in §5.

### Device re-check on API 29 (2026-12-15, after the gate)

Same Redmi (`bbf8ca69`), updated in place (key and data preserved):

- **Code-surface tool run, `bash sleep 120`** — the case that previously showed
  no `RUN_COMPLETE`: `stop tapped 17:17:02.207` → `cancel requested
  17:17:02.217` → **`CANCELLED (cancel_confirmed_idle)` `17:17:02.289`**
  (72 ms after the request; the new `is_busy` probe path executed on device).
- **Chat-surface text stream** — `stop tapped 16:56:30.912` → `cancel requested
  16:56:30.919` → engine `RUN_COMPLETE` frame → **`CANCELLED (run_complete)`
  `16:56:31.000`** (81 ms). When the engine publishes terminal proof itself,
  that settles the lease first; the probe is the fallback that the tool-run case
  exercises.

Gate on the final source (after the cancel fault seam and its two stop-path fixes):
140 suites / 1274 tests / 0 failures / 0 errors / 0 skipped, engine-inclusive
debug APK, lint 0 errors / 1 pre-existing warning (`gate-seam-2.log`, local).


