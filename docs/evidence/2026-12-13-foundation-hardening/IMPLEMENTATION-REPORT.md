# Foundation hardening — P2/P3 corrective fixes (2026-12-13)

As built on branch `v2-16-planning-baseline`, base HEAD `5209188`, uncommitted
by instruction at the time. **Status update 2026-12-14:** this work was
committed to `main` as `0290844` (CI run `49295170100` green), and a source
review of the committed tree found one defect in the P2 quarantine bound; see
[§9](#9-post-commit-correction--the-quarantine-bound-2026-12-14). Sections 1–8
remain the 2026-12-13 as-built record.

Pinned Crush engine: **v0.100.0, unchanged** — no
`jniLibs`, fetch script, version constant, or engine artefact was touched.

Scope: the four corrective defects from the architecture review (P1 engine
generation isolation, P2 cancellation/run-lease lifecycle, P3 immutable run
identity, P4 coroutine-cancellation propagation in recovery), plus the
documentation corrections requested alongside them.

## 1. Root causes

### P1 — one process-global generation counter

`WorkspaceManager` validated every cached workspace id against a companion
`AtomicLong`. `AppContainer` registered `onEngineRestarted()` on every engine
supervisor, so starting/restarting project A bumped the single process-wide
value; every manager then flushed its live id and the evidence path
invalidated unrelated rows. A lease was only a timestamp, so it could not
distinguish A/run-1 from B/run-1, and the generation was stamped after
`createWorkspace` returned, so a restart during the POST could bless an id
minted by the dead process.

### P2 — cancellation released the engine before the server confirmed

`stopStreaming()` called `handle.stop()` → `abandonRun()` →
`reportRunInFlight(false)` before the cancel POST. The container therefore
considered the engine idle while the server run was live; a switch, session
reuse, engine stop, or new send could proceed. The cancel ran in
`viewModelScope`, so a cleared ViewModel cancelled the cancel itself, and a
recreated ViewModel had no memory of the pending stop. There was no state
distinguishing local job cancellation from server confirmation.

### P3 — mutable target fields, no generation in the identity

`RunHandle` had immutable `turnId`/`instanceKey` but mutable `ws`/`sid`/`port`
until `freezeTarget()`, and the frozen target carried no engine generation.
The controller matched events on execution/run id + instance key only, and the
adapter resolved declarations by run id only. A frame from a previous engine
process or a foreign session could be attributed to the live run. Turn-end file
change and late-report lookups read the ViewModel's current fields, so a
project switch mid-turn could measure a different workspace.

### P4 — cancellation swallowed as an evidence verdict

`ExecutionReconciler` used `runCatching` around `evidence.probe`, and
`EngineSessionEvidence` used `catch (t: Throwable)` around both engine lookups.
`CancellationException` is a `Throwable`, so a cancelled reconcile became
`UNAVAILABLE`/`INCOMPLETE` and could persist a durable
`UNKNOWN`/`recovery:evidence_*` for a question nobody asked. The query layer
could also answer a cancelled caller after a blocking loader returned.

## 2. Contracts introduced

### P1 — per-engine run clock

```kotlin
value class EngineInstanceId(val value: String)          // "" | "chat" | "p…"
data class EngineGeneration(val instance: EngineInstanceId, val run: Long)

class EngineRunGeneration {                              // one per instance
    fun current(): EngineGeneration
    internal fun beginRun(): EngineGeneration            // supervisor-owned
}

class EngineSupervisor { val generation: EngineRunGeneration }

data class WorkspaceLeaseToken(val engine: EngineGeneration, val attachedAtMs: Long)
WorkspaceLease.isCurrent(token, current)                 // full-token equality
WorkspaceLease.isUsable(token, current, nowMs, freshSec)
```

The supervisor advances its own clock **before** publishing `EngineState.Running`.
`WorkspaceManager` resolves the owning clock from the engine state directory
(`EnginePaths.instanceKeyOfDataDir`) or accepts one explicitly. The process-wide
counter and its hooks were deleted; `EngineRunGenerations` is a keyed lookup of
independent clocks (never a shared counter).

### P2 — run-lease state machine

```
IDLE ──acquire──► RUNNING ──requestCancellation──► CANCELLING ──┬──► CANCELLED
                    │                                          ├──► CANCELLATION_UNKNOWN
                    ├──release (natural end)──► IDLE            │
                    └──abandonOnDetach──► CANCELLATION_UNKNOWN ─┘
```

- `RUNNING`/`CANCELLING` hold the instance key and block switch/stop/new run.
- `CANCELLED`: cancel confirmed, `run_complete` for this run id, engine stopped,
  or nothing was posted.
- `CANCELLATION_UNKNOWN`: timeout (15 s), transport failure, generation change,
  or observer detach. Releases the key but quarantines the run's session until
  the engine generation changes; never reported as "stopped".
- Terminal transitions are write-once; a late cancel response cannot rewrite a
  newer outcome.
- The registry lives in `AppContainer` (`containerScope`), so ViewModel death
  cannot cancel the POST and a recreated ViewModel adopts the lease state.

### P3 — immutable run identity

```kotlin
data class RunIdentity(
    projectId: String?, instanceKey: String, engineGeneration: Long,
    workspaceId: String, sessionId: String, turnId: String,
    executionId: String, runId: String, port: Int,
)
```

Frozen once before the POST (`RunHandle.freezeIdentity` + registry
`bindIdentity` + controller `bindIdentity`); every event, cancel request,
history lookup, and recovery lookup validates against it. `ExecutionEvent`
carries `identityGeneration`; the controller rejects mismatched generation,
foreign session, and superseded declarations. Reconnection does not mint a new
identity.

### P4 — cancellation is not evidence

`runCatchingNonCancellation` is used at every suspending evidence boundary;
`currentCoroutineContext().ensureActive()` is checked on probe entry, after each
lookup, and immediately before any durable outcome. A cancelled reconcile leaves
the row untouched; genuine failures still produce the existing fail-closed
`UNKNOWN` (`recovery:evidence_unavailable` / `_incomplete`), and ambiguous
history still yields `recovery:evidence_plausible_but_unproven`.

## 3. Files changed (production)

- `engine/EngineRunGeneration.kt` (new) — instance identity, immutable
  generation, per-instance clock, keyed lookup.
- `engine/EngineSupervisor.kt` — owns the clock; `beginRun()` before `Running`.
- `engine/EnginePaths.kt` — inverse of the state-dir layout.
- `data/crush/WorkspaceLease.kt` — `WorkspaceLeaseToken`, full-token rules.
- `data/crush/WorkspaceManager.kt` — per-engine clock, pre-POST minting stamp,
  stale-lease flush; legacy global counter removed.
- `execution/RunIdentity.kt` (new) — immutable identity + `EngineGenerationSource`.
- `execution/RunLeaseRegistry.kt` (new) — the P2 state machine and quarantine.
- `execution/ExecutionController.kt` — identity binding and event acceptance.
- `execution/ExecutionEventAdapter.kt` — declaration generation/session,
  stale/foreign frame rejection.
- `execution/ExecutionModels.kt` — two defaulted fields (`identityGeneration`,
  `identity`); no Room schema change.
- `execution/ExecutionEvidence.kt`, `ExecutionReconciler.kt`,
  `RuntimeEngineSessionQuery.kt` — P4 cancellation propagation.
- `ui/screens/chat/RunHandle.kt` — frozen identity; stop returns the identity.
- `ui/screens/chat/ChatViewModel.kt` — lease acquire at send, identity freeze
  before POST, CANCELLING stop path, container outcome adoption, identity-based
  file-change/late-report lookups, expiry-cancel abort classified UNKNOWN.
- `di/AppContainer.kt` — `runLeases` authority, deferred binding while
  unresolved, shutdown/forget guards, real UDS cancel, per-engine generation
  source.
- `service/BackgroundRunKeeper.kt` — Stop no longer tears down the liveness host;
  the count-driven path stops it when the last lease settles.
- `ui/screens/projects/ProjectsViewModel.kt`, `ProjectsScreen.kt`,
  `MainActivity.kt` — deferred bind is not navigated past; reason surfaced.
- `ui/screens/chat/EngineRebind.kt` — comment corrected to the per-engine clock.

Documentation: `README.md`, `docs/README.md`, `docs/capabilities.md`,
`docs/FOUNDATION-GATE-MATRIX.md`, `docs/background-execution.md`,
`docs/decisions-open.md`, `docs/evidence/GATE-REPORT.md` (new),
`docs/chatviewmodel-risk.md` (new), and eight evidence sets moved to
`docs/archive/evidence/` with references updated.

## 4. Tests added (all mandatory rows covered)

| Area | Class | Tests |
|---|---|---|
| P1 | `WorkspaceGenerationIsolationTest` | 6 — two engines at the same numeric run; restart A rejects only A; B's id/lease/session untouched; identical numbers cannot cross-accept; derived clocks; previous run not current even when fresh |
| P2 | `RunLeaseRegistryTest` | 17 — confirmed cancel, unreachable engine, timeout, new run refused while CANCELLING, local release cannot free CANCELLING, duplicate stop = one POST, late RUN_COMPLETE settles, late cancel cannot rewrite, foreign run cannot settle, quarantine lift, stale identity, nothing-posted, detach, engine stop, natural end |
| P2 | `AppContainerRunLeaseGuardTest` | 5 — switch refused/deferred/replayed, shutdown refused, recreated screen reads CANCELLING, VM unwind cannot clear the marker, forget refused |
| P2/P3 | `RunHandleTest` | 16 — freeze-once, retarget refused, identity survives cancellation, late freeze, cancel names the identity |
| P3 | `RunIdentityValidationTest` | 11 — acceptance matrix, stale generation, missing generation, foreign session, superseded run, late terminal, rebind refused, adapter reattach keeps identity |
| P4 | `ExecutionCancellationTest` | 10 — cancel during session/history lookup, cancel before persistence, swallowed cancellation, genuine failure still UNKNOWN, ambiguous history still UNKNOWN, live caller still completes, query layer never answers a cancelled caller |
| P1 | `WorkspaceLeaseTest` | rewritten 4 legacy pins to the per-engine token rules (previous run, current run, same number other engine, null) |
| P2 | `BackgroundRunKeeperTest` | updated Stop contract (host stays alive until the count reaches zero) |

## 5. Commands executed and results

All Gradle runs used `JAVA_HOME=C:\Program Files\Android\Android Studio\jbr`,
detached, with a fresh log file per run.

1. `gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin :app:compileDebugAndroidTestKotlin`
   - First run: **FAILED** — 4 Kotlin errors (`awaitServerCancel(identity)`
     missing the `RunHandle` argument at ChatViewModel:3886/3951).
   - Fixed, second run: **FAILED** — 10 errors in
     `ExecutionCancellationTest` (`sessionFailure`/`messagesFailure` referenced
     but never declared).
   - Fixed (removed the dead references), third run: **BUILD SUCCESSFUL in 2m 6s**.
2. Targeted suite (11 classes): **FAILED** — 7 failures:
   - 6 × `RunLeaseRegistryTest`: the registry's cancel coroutine never ran
     because `backgroundScope.launch` stays queued until the test body suspends;
     `advanceUntilIdle()` did not start it (verified with a temporary probe test).
   - 1 × `AppContainerRunLeaseGuardTest`: the switch guard only checked the
     outgoing key, so a cancellation on another instance did not block a switch.
   - Fixes: the test harness now runs the registry on an eager test scope
     (`backgroundScope` context + `UnconfinedTestDispatcher(testScheduler)`),
     preserving virtual time; two tests gate the canceller explicitly so the
     CANCELLING window is real; the container guard now refuses a binding change
     while **any** instance has an unresolved cancellation.
3. Targeted suite re-run: **2 failures** — both tests asserted CANCELLING after
   an eager cancel had already completed, and one called `onRunComplete` after
   the cancel had settled. Fixed by gating the canceller; `RunLeaseRegistryTest`
   alone then passed (`BUILD SUCCESSFUL in 1m 13s`).
4. Full gate: `gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease --console=plain`
   - **BUILD SUCCESSFUL in 29m 30s** (95 actionable tasks).
   - Per-XML census: **139 suites / 1248 tests / 0 failures / 0 errors / 0 skipped**
     (up from 134/1195 at base HEAD; +5 suites, +53 tests).
   - `app-debug.apk` 130,558,488 bytes; `app-debug-androidTest.apk` 377,009 bytes.
   - `lintRelease`: **0 errors, 1 pre-existing warning** (`NotShrinkingResources`,
     `build.gradle.kts:107`).

## 6. Remaining limitations / unverified behaviour

- **No device validation was performed in this pass.** The cancellation ordering
  in `ChatViewModel.stopStreaming` is not covered by a JVM harness (the
  authoritative registry/container/controller/handle layers are); the VM wiring
  needs the device gate.
- The identity-freeze → POST window is microseconds; a Stop there may send a
  speculative cancel for a run that never landed. The engine rejects it and the
  outcome is UNKNOWN (fail-closed, never a false "stopped").
- A cancel addresses the workspace id captured at POST; a re-attach between POST
  and cancel yields 404 → UNKNOWN (pre-existing workspace-reap behaviour).
- `CANCELLATION_UNKNOWN` frees the instance but quarantines the session until the
  engine generation changes; this is the documented recovery policy. (§9
  corrects the bound and adds the late-`run_complete` release.)
- `shutdown()` may skip a blocked instance, leaving a child engine to the OS
  (the pre-existing orphan risk).
- Instrumented tests were compiled but not run (no device attached to this pass).

## 7. Confirmations

- Pinned Crush engine version **unchanged** (v0.100.0; no engine file touched).
- No unrelated product feature or architecture rewrite; changes are confined to
  the four corrective areas plus the requested documentation.
- No commit, push, reset, or stash was performed. Current branch:
  `v2-16-planning-baseline`, HEAD `5209188`, all changes uncommitted.
  **Superseded 2026-12-14:** committed as `0290844` on `main`; see §9.

## 8. Git status / diff summary (as built, pre-commit)

Tracked diff: **31 files changed, 1,536 insertions(+), 425 deletions(-)**, plus
new untracked sources and tests:

| New file | Lines |
|---|---:|
| `engine/EngineRunGeneration.kt` | 94 |
| `execution/RunIdentity.kt` | 106 |
| `execution/RunLeaseRegistry.kt` | 455 |
| `WorkspaceGenerationIsolationTest.kt` | 275 |
| `ExecutionCancellationTest.kt` | 282 |
| `ExecutionTestDoubles.kt` | 344 |
| `RunLeaseRegistryTest.kt` | 366 |
| `RunIdentityValidationTest.kt` | 292 |
| `AppContainerRunLeaseGuardTest.kt` | 191 |

Documentation additions: `docs/evidence/GATE-REPORT.md`,
`docs/chatviewmodel-risk.md`, this report. Eight historical evidence sets were
moved with `git mv` to `docs/archive/evidence/` (152 files, renames only), and
the docs that referenced them were updated.

`v2-66-phaseF-stuck.png` remains an intentionally untracked local screenshot
(pre-existing; not part of this pass).

## 9. Post-commit correction — the quarantine bound (2026-12-14)

**Where the work lives now:** committed to `main` as `0290844` ("baseline:
foundation hardening, docs consolidation, comment diet"), a direct child of
`5209188`. GitHub Actions run `49295170100` SUCCEEDED (pinned engine fetch, JVM
tests, debug APK, androidTest APK, release lint, engine-inclusive APK
verification, provenance). Sections 1–8 stay as the 2026-12-13 as-built record.

**Defect (found by source review of the committed tree).**
`RunLeaseRegistry` bounded `quarantinedSessions` with `MAX_QUARANTINED = 32`
and, above the bound, removed the OLDEST entry. That silently undid the one
invariant the registry exists for: an unresolved cancellation must keep its
session unreusable while the engine generation that issued it is current.
After 33 unresolved cancellations the first session became reusable while its
old run might still be alive on the same engine generation — exactly the state
P2 was built to prevent, reintroduced by a memory bound. The bound also counted
entries across every instance and never asked whether an entry still protected
anything.

**Fix.**

- Retirement is proof-based only. An entry is removed when its engine
  generation changed (a new process cannot host the old run), when the stop was
  confirmed, or when the engine reports `run_complete` for that exact run.
  Nothing is evicted for age or size, and a live entry is never dropped.
- The bound is per instance and counts only entries still live on the current
  generation (`MAX_QUARANTINED_PER_INSTANCE = 32`); superseded entries are
  retired before the count.
- If the live count would exceed the bound, the instance escalates to a
  quarantine overflow (`isQuarantineOverflowed`): every session on it is
  treated as quarantined and `acquire` fails closed with
  `QUARANTINE_OVERFLOW_REASON` ("Too many stops on this agent were never
  confirmed. Restart the app before using it again."). The gate clears itself
  on the next engine generation, because a new engine process cannot host any
  of the old runs.
- A late `run_complete` arriving after an UNKNOWN settle releases the
  session's quarantine (authoritative proof the run ended) **without**
  rewriting the reported cancellation outcome: the stop question really was
  unanswered, and the UI keeps saying so.
- `ChatViewModel.send()` checks the overflow before the per-session notice, so
  the user gets the instance-wide truth instead of "start another chat", which
  could not help.

**Tests added** (deterministic; virtual time only, no sleeps):

| Class | Added | Pins |
|---|---:|---|
| `RunLeaseRegistryTest` | 7 | 33 unresolved cancels never revive the oldest session; an overflowed instance refuses new runs with the documented reason while a second instance keeps working; overflow clears on generation change; only live entries count toward the bound; a cancel that races an engine replacement is UNKNOWN and never POSTed; a late `run_complete` retires the quarantine but keeps the outcome; a completion for another run cannot release a quarantine |
| `ProcessDeathRecoveryTest` (new) | 3 | process death during an unresolved stop reconciles to `UNKNOWN` — never a stop, a completion or `LOST`; a second process death keeps that `UNKNOWN` stable with no rewrite; the engine's answer decides a post-mortem stop (`COMPLETED` vs `LOST`) |

**Host gate for this correction (2026-12-14):** `BUILD SUCCESSFUL in 50m 12s`;
**140 suites / 1258 tests / 0 failures / 0 errors / 0 skipped**; both APKs
(the debug APK in this fresh worktree is **not** engine-inclusive — `libcrush.so`
was never fetched there, so it is 73,350,127 bytes; CI remains the
engine-inclusive gate); `lintRelease` 0 errors + the same pre-existing warning.
Local raw log: `quarantine-gate-2.log` (untracked).

**Deliberately not claimed:** the overflow path is a fail-closed backstop, not
a normal state (33 unresolved stops on one engine generation). It is proven at
the registry boundary only. The real Stop workflow, hardware process death,
API 33/35 cancellation lifecycle and LMK remain device-gate items, and no device
run is claimed in this section.

## 10. Device verification and the Stop/unwind defect (2026-12-15)

The cancellation lifecycle was run on the API 29 device (`bbf8ca69`) with an
**engine-inclusive** debug build (pinned Crush v0.100.0, tarball checksum
verified). Full evidence:
`docs/evidence/2026-12-15-p2-cancel-device/SUMMARY.md`.

| Case | Result |
|---|---|
| Real Stop during a running `bash` tool | **PASS** — one cancel POST; `CANCELLED (cancel_confirmed)` in 71 ms; no unconfirmed notice |
| Follow-up send on the same session | **PASS** — new run granted, declared and completed |
| Engine kill + application process death, then cold start | **PASS** — `A2 reconcile … unknown=14 lost=0 completed=0 failed=0`; recovered-runs banner visible |
| Stop + forced Activity/ViewModel recreation (`CLEAR_TASK`) | **PASS** — exactly one `cancel requested`; old VM `onCleared: detach only`; new Activity resumed the session |

**API 35 re-run (Xiaomi 2508CPC2BI, HyperOS 2.0, same APK).** The same three
cases passed on Android 15: real Stop confirmed in **82 ms**, ViewModel
recreation with exactly one POST (new Activity created 261 ms after the Stop at
59 ms confirmation), and post-mortem reconcile
`A2 reconcile rows=2 unknown=2 lost=0 completed=0 failed=0`. Installation note:
HyperOS refuses both `adb install` and `pm install` with
`INSTALL_FAILED_USER_RESTRICTED`, so the APK was pushed to
`/sdcard/Download/crush-debug.apk` and installed from Files by the owner, who
also completed onboarding with the key and imported the test folder. On this
ROM `uiautomator dump` works, so the permission dialog buttons were located from
the accessibility tree; its screenshots come out black for that dialog.

**Defect found and fixed.** The first device build never posted the cancel:
`RunHandle.stop()` cancels the stream job, and on `Main.immediate` the cancelled
turn's unwind (`abandonRun` and the stream's `invokeOnCompletion`) resumed inline
*before* `requestCancellation`, releasing the still-RUNNING lease. The cancel was
then refused as "no lease", the UI showed the unconfirmed-stop notice, and the
engine ran the tool to natural completion. Fixed with
`RunLeaseRegistry.releaseOnUnwind(ref, stopped)` — a stopped run's lease belongs
to the container, a natural turn end still releases it — plus refusal logging and
2 regression pins (`RunLeaseRegistryTest` now 26). The fixed build passes the
device cases above; the host gate is 140 suites / 1260 tests / 0 failures.

**Cancel contract — resolved 2026-12-15 (option c).** Crush v0.100.0's cancel
interrupts the current tool call, and the agent loop can then resume the run
(`settleToolCalls: Injecting synthetic tool result for orphaned tool call` →
`ModelProvider called` in the engine log after a stop); the engine source shows
`Cancel` only cancels the active run's context and keeps `IsSessionBusy` true
until the run goroutine finishes. The app therefore no longer treats the cancel
endpoint's 2xx as proof: `RunLeaseRegistry` polls `confirmRunFinished`
(per-session `is_busy`, one immediate probe then every 200 ms up to 5 s) and
reports `CANCELLED ("cancel_confirmed_idle")` only when the engine says the
session is idle, otherwise `CANCELLATION_UNKNOWN ("cancel_accepted_but_busy")`
with the session quarantined. `AppContainer.isRunFinishedOnEngine` reads
`CrushApi.listSessions` (missing session or failed read is not proof). Tests:
`RunLeaseRegistryTest` 26 → 30, `AppContainerRunLeaseGuardTest` 5 → 6; host gate
140 suites / 1265 tests / 0 failures. API 29 device re-check: tool-run Stop
settled `cancel_confirmed_idle` (72 ms, probe path), Chat text-stream Stop
settled `run_complete` (81 ms). Research/record: `docs/p2-cancel-contract.md`.

**Still not performed:** API 33 cancellation lifecycle, a recreation inside the
sub-100 ms CANCELLING window, a hung/failed cancel POST on hardware, tablet /
spoken TalkBack, LMK. The debug-only cancel fault seam (`arm_cancel_hang` /
`arm_cancel_fail`) proposed for the host-only rows is not implemented (not part
of the option-c approval).


