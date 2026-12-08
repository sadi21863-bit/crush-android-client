# Foundation hardening — unified traceability register (2026-11-28)

Baseline: `edac95d0458c684884a7e55e805ea7e5e7017da8` on
`v2-16-planning-baseline`. Five parallel source audits covered engine lifecycle
and isolation (A/B), execution/recovery/clocks/concurrency (C/D), networking and
security (E/F), persistence/UI/performance (G/H/I), and binary/CI/release/docs
(J/K). This register is the single working inventory; the final report will
record the implemented status and evidence.

Status vocabulary: SOURCE-VERIFIED, JVM-TESTED, ROBOLECTRIC-TESTED,
INSTRUMENTED-TESTED, DEVICE-VERIFIED, CI-VERIFIED, NOT-PERFORMED, UNAVAILABLE,
OWNER-DECISION-REQUIRED.

| ID | Requirement / finding | Implementation target | Acceptance test | Status / decision |
|---|---|---|---|---|
| A10 | Run-in-flight marker cleared with mutable instanceKey after project switch (HIGH) | Freeze `instanceKey` in `RunHandle`; use it in `abandonRun` and `setWorkActive(false)` | JVM: mark pA, switch to pB, finish run → pA marker cleared, pB untouched | FIXED-SOURCE (`RunHandle.instanceKey` frozen; `ChatViewModel:910` uses `handle.instanceKey`); no dedicated switch-marker test |
| A9 | Older-epoch connection attach can evict newer reader | Guard `ConnectionRegistry.attach` against `previous.ownerEpoch > ownerEpoch` | JVM: attach epoch2 then epoch1 → epoch2 stays owner, late conn stopped | FIXED-SOURCE + JVM-TESTED (2026-12-06 audit: guard at `ConnectionRegistry.kt:105`; `ConnectionRegistryTest` 27 tests incl. `an older epoch attach cannot evict the newer live reader`) |
| A5 | Exec startup failure leaves egress bridge running | Stop bridge in exec catch before returning `Failed` | Robolectric fake processStarter throwing → no proxy | ROBOLECTRIC-TESTED (2026-11-29: `EngineTerminalStartupCleanupTest` supervisor path + `EngineDirectStartupCleanupTest` direct-start path) |
| A12 | Proxy socket leak if stop during CONNECT handshake | Register sockets immediately or close in `serve()` finally | JVM proxy test with blocked CONNECT + stop | JVM-TESTED (2026-11-29: `EngineProxyConnectTest` stop-during-CONNECT — EOF observed, relay map empty) |
| A7 | Stale socket file handling not proven | Document only (retry budget bounds it) | N/A | NOT-PERFORMED / low risk |
| A4 | `EngineSupervisor.restart()` sequencing latent; no production caller | No change; document | N/A | NOT APPLICABLE |
| B1 | Lossy `"p"+first8` instance key collisions | Guard same-key/different-ref.id as a real switch (no derivation change) | JVM: colliding prefix → distinct runtime or refused rebind | FIXED-SOURCE + JVM-TESTED (`AppContainerBindingTest.a colliding instance-key prefix is still a real project switch`) |
| B4 | Project deletion decision untested | Pure helper + JVM temp-dir test | JVM: imported folder survives, internal tree deleted | FIXED-SOURCE + PARTIAL JVM-TESTED (`RoomProjectStore` row-only removal vs internal repo deletion; `ProjectsContentTest` names the internal workspace folder it deletes); no temp-dir imported-survives test |
| C4/5 | Plain `runCatching` swallows `CancellationException` despite claim | Use `runCatchingNonCancellation` in store/container/VM writes | JVM: fake DAO throws CancellationException → escapes, no state write | DEFERRED — outside final pass |
| C8 | `AlreadyApplied` does not reconcile controller | Read exact row, mark controller terminal with stored reason | JVM: row COMPLETED, controller RUNNING → controller COMPLETED | FIXED-SOURCE + JVM-TESTED (`ExecutionTerminalPersistenceTest` AlreadyApplied; `ExecutionReconcilerTest` terminal reasons; in-memory reconcile at `AppContainer.reconcileTerminalView`) |
| C13 | Controller lookup ignores explicit executionId | Explicit ID authoritative and fail-closed; run-ID fallback only when absent and unambiguous | `FoundationClosureTest` identity mismatch pin | FIXED-SOURCE + JVM-TESTED (2026-11-28 closure) |
| C14 | Declaration replacement unsynchronised | Serialize declaration map operations per key | Latch test: one ACTIVE per key | FIXED-SOURCE + JVM-TESTED (`RunDeclarationLifecycleTest` 6: retain/resolve, superseded read-only, retire, evicted fails closed, explicit forget, no latest-run fallback) |
| C1/15 | Superseded/retired events reach controller | Guard controller on `event.superseded`; permit terminal durable write only to own execution | Adapter→container→controller test | FIXED-SOURCE + PARTIAL JVM-TESTED (`ExecutionController.onConfirmedEvent` superseded guard; `RunDeclarationLifecycleTest` read-only superseding run; full adapter→controller chain not isolated) |
| C3 | Stale/Conflict/IntegrityFailure collapse to one reason | Explicit reason map | Parameterized test: 3 outcomes → 3 reasons | FIXED-SOURCE + PARTIAL JVM-TESTED (`EvidenceInvalidation.reason`; Stale and Unavailable pinned by `FinalClosureRegressionTest`; Conflict/IntegrityFailure share the pure map but are not separately asserted) |
| C10/11/12 | Buffer head removal, clear sync, replay re-peek | Head-only removal, single atomic lifecycle monitor, tombstone, re-peek loop | `FoundationClosureTest` latch/order tests + 5 existing buffer pins | FIXED-SOURCE + JVM-TESTED (2026-11-28 closure) |
| C-replay | Deferred replay had no reliable retry trigger after ACK | `scheduleReplay` bounded delayed retries + startup re-drive + commit-gated invalidation + bounded deferred retries on failed invalidation | `FoundationClosureTest` unavailable-then-success; `EvidenceInvalidation` pure-rule pins | FIXED-SOURCE + STORE/PURE-RULE JVM-TESTED; container scheduler and `markUnknown()` integration NOT INTEGRATION-TESTED (no injection seam) |
| C6 | Per-turn finishError handles only Applied | Handle all typed outcomes | JVM store+controller per outcome | FIXED-SOURCE (all `ConfirmedApply` branches at `ChatViewModel:4651-4679`); store outcomes JVM-tested; VM branch source-verified; R37 answer-post seam implemented and device-run (2026-12-08): question and permission answers each produced exactly one `unknown` record |
| C18 | Live chat bubble shows cancelled run as plain completion | Use `rc.cancelled` in bubble | Compose/state test | FIXED-SOURCE + JVM-TESTED (`ChatViewStateTest.a cancelled completed run projects as Cancelled not completed`) |
| E-04 | Send loop has no `attempt++` (unbounded if policy flips) | For-loop bounded to 2 | State test: exactly 2 POSTs with policy true | FIXED-SOURCE + JVM-TESTED (`ChatViewModel` bounded `for (attempt in 0 until 2)`; `ExecutionSendPolicyTest` unacknowledged POST never retried, 404 exactly one POST) |
| E-05 | OkHttp `retryOnConnectionFailure(true)` can replay POST | Disable on REST POST client only | MockWebServer DISCONNECT_AT_START → 1 request | JVM-TESTED (config pin in `FinalClosureRegressionTest`: POST client `retryOnConnectionFailure=false`; SSE client unchanged) |
| F-02 | logcat branch passes original throwable (unmasked) | Mask throwable before `Log.*` | Synthetic key never unmasked on either sink | ROBOLECTRIC-TESTED (`FinalClosureRegressionTest`: synthetic `oc_sk_…` in both message and throwable absent from `ShadowLog`) |
| F-03 | Crash archive / on-screen diagnostics unmasked | Mask at recorder choke point | Synthetic key absent from archive and `crash.text` | ROBOLECTRIC-TESTED (`DiagnosticsRecorderRedactionTest`: provider-shaped secret in a throwable absent from the crash archive) |
| H-03 | Relative-time labels frozen at composition | Bounded ticking clock in list/content | Compose test with injected clock | FIXED-SOURCE + JVM-TESTED (`RelativeTimeClock.rememberTickingNowMs(nowMs=…)`; `RelativeTimeClockTest` advances the injected clock and observes two ticks) |
| I-01 | ExecutionController never prunes terminal records; O(n) publish | Bounded terminal-record policy | JVM: 1000 terminals → capped map, active intact | FIXED-SOURCE + JVM-TESTED (`ExecutionControllerTest.terminal records are pruned to the cap while active runs survive`, 250 terminals + active) |
| Epoch bump | `executionEpochs[key] = old+1` read-modify-write | `compute` atomic bump | JVM concurrent invalidation test | FIXED-SOURCE + JVM-TESTED (`AppContainer.kt:1064` uses `compute`; `AppContainerExecutionInvalidationTest.invalidationBumpsThePerInstanceEpoch`) |
| I-02 | Transcript unbounded (R26) | Owner decision: cap vs 10-hour profile | OWNER-DECISION-REQUIRED | DOCKET |
| H-05 | Accessibility 2.0 font / RTL / landscape / TalkBack speech | Hardware unavailable | NOT-PERFORMED | DOCKET |
| J1 | Extracted binary hash not locally re-derivable | Dated addendum with local hash + re-derivation command | Local `Get-FileHash` | DOC ADDENDUM PRESENT (`FOUNDATION-HARDENING-DOC-ADDENDA.md`, 2026-11-28) |
| J5/J10 | CI engine-less; no branch runs | Dated addendum; no CI claim | Workflow re-read | DOC ADDENDUM PRESENT (`FOUNDATION-HARDENING-DOC-ADDENDA.md`, 2026-11-28) |
| J6-J11 | Track B0-B6 acceptance not performed | Dated addendum, rows NOT-PERFORMED | Manual review | DOC ADDENDUM PRESENT (`FOUNDATION-HARDENING-DOC-ADDENDA.md`, 2026-11-28) |
| J16-J19, H-06, I-05, F-09, E-06, F-01 | Stale docs/evidence claims | Dated addenda, no history rewrite | Cross-reference re-read | DOC ADDENDUM PRESENT (`FOUNDATION-HARDENING-DOC-ADDENDA.md`, 2026-11-28) |
| J20 | LH-1 preparation only | No autonomous feature | Documentation check | PRESERVE |
| J21 | Gate 7 not authorized | Preserve boundary | N/A | NOT-PERFORMED |
| D3/X1/A3 | Prompt identity unresolved | No implementation; `prompt_ref` stays NULL | N/A | OWNER-DECISION-REQUIRED |
| D1/D2/D4/D5/D7 | Owner-controlled decisions open | Research + recommendation in docket | N/A | OWNER-DECISION-REQUIRED |
| R37 | Device fault bridge | Debug-only allowlisted bridge + one-shot answer-post hooks | JVM: allowlist/one-shot; device: kill_engine, crash_app, C6 answer-post crash | IMPLEMENTED + DEVICE-VERIFIED (2026-12-06/08): debug `FaultBridgeActivity` + `FaultHooks`, `tools/r37-fault.ps1`, chaos denial assertions; `FaultHooksTest` 4/4. Device: `kill_engine` recovery, `crash_app` clean restart, and both C6 answer-post cells (question and permission) each produced exactly +1 `unknown` record with no duplicate run/session; evidence `docs/v2/device-evidence-2026-12-08-r37-c6/` |
| R38 | Live engine + failed model probe rendered as "engine not running" and "Starting the agent..." forever (device 2026-12-06) | Put the probe verdict in `modelsError`; empty chat shows "Model unavailable" + verdict; list shows "The agent has no model it can call" when a live instance is bound | JVM `ChatViewStateTest`; Robolectric `ChatListContentTest` | FIXED-SOURCE + JVM/ROBOLECTRIC-TESTED: failure reproduced twice pre-fix (`probed=24 retired=12 denied=1`), did **not** reproduce post-fix (provider recovered), so the new copy is not device-observed; pre-fix screenshots in `docs/v2/device-evidence-2026-12-06-model-error/` |

**Final bounded pass (2026-11-29):** the commit-gated invalidation defect was
closed (`EvidenceInvalidation` + `AppContainer` deferred replay), and A5/A12,
E-05, F-02 and C-replay were promoted to the evidence classes shown above. Full
gate after the pass: 132 suites / 1192 tests / 0 failures / 0 errors / 0 skipped;
release lint 0 errors + 1 pre-existing warning. "DEFERRED — outside final pass"
means implementation is frozen for owner review, not that the finding was
withdrawn. No device, instrumented, R37, engine-inclusive-CI or branch-workflow
evidence was added.

**Gate pass (2026-11-30):** the A–G gate disposition is recorded in
`FOUNDATION-GATE-MATRIX.md`. Three manual mutation probes proved the pinned
tests catch regressions in `EvidenceInvalidation.shouldClearEvidence`,
`ConfirmedEventBuffer.remove` and the `ExecutionController` explicit-ID branch;
all mutated files were restored byte-for-byte and the full gate was rerun on the
restored source. Gate E (device) remains NOT-PERFORMED (no device attached),
Gate F remains NOT MET (no branch CI run, no engine-inclusive CI, Gate 7
deferred), and Gates A/B retain owner-decided items D1–D5/X1.

**Register audit (2026-12-06):** A9, A10, B1, B4, C8, C14, C1/15, C3, C18,
E-04, F-03, H-03, I-01 and the epoch bump were re-checked against source and
named tests. A9, B1, C8, C14, C1/15, C3, C18, E-04, F-03, H-03, I-01 and the
epoch bump are now JVM/ROBOLECTRIC tested; B4 is partially tested; A10 remains
source-verified with the stated test gap. R37 is implemented, JVM-tested and
device-run (2026-12-08): both C6 answer-post cells produced exactly one
`unknown` record each. C6's source handles every typed
outcome and now has the R37 answer-post seam. Latest full gate (2026-12-08):
**136 suites / 1213 tests / 0 failures** (`model-error-fullgate.txt`; recovered-run
placement, dismissal and model-verdict batches included). Still open: D1-D5/X1 and
Gate 7.

**Device gate (2026-12-05/06):** on the API 29 device, six instrumented classes
ran green — **15 tests / 0 failures**, including Keystore, Room process-restart,
smoke, two-project, two-engine and all six lock-flow methods (the previously
blocked recreation case passed). The six-cell recovery matrix was then run:
C1 idle, C2 mid-turn, C3 mid-tool, C4 parked permission, C5 parked question and
C6 post-Submit all produced a visible unknown/lost outcome with no duplicate
tool or answer; every kill was visible, none silent. Font 1.3×/2.0× and phone
landscape passed. Evidence: `device-evidence-2026-12-05/`. Gate E remains
PARTIAL: API 30+/tablet/spoken TalkBack are NOT-PERFORMED, RTL is ROM-blocked.
C6's narrower POST-before-ack ambiguity was isolated on 2026-12-08 (R37
question and permission cells, one `unknown` record each).

Accepted V2-0…V2-9, V2-12…V2-15 and A1 contracts are preserved; no accepted test
or security control is weakened.
