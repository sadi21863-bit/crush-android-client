# Foundation hardening — focused closure report (2026-11-28, final pass 2026-11-29)

Baseline reviewed: `31715d0aa84180be9f54b38ddd3743257eb96893`. Scope: the three
findings from the remote review plus deterministic regression coverage for the
hardening diff. The original bounded scope excluded A3/C4–C6/D3/X1/R37/device/CI;
later owner-authorized passes added the API 29 device gate and the R37 seam.

**Final bounded closure pass (2026-11-29):** one owner-identified defect was
closed — `invalidatePendingEvidence()` used to clear buffered evidence after a
failed `markUnknown()`, destroying the only surviving copy of a confirmed engine
event (§1 row 4, §3). Three new/extended regression test classes were added
(§4). This pass
is the last implementation work before the foundation is frozen for owner
review; nothing is committed or pushed.

## 1. Finding disposition

| Finding | Status | Fix | Test |
|---|---|---|---|
| Event buffer lifecycle race (add vs clear/remove) | FIXED-SOURCE + JVM-TESTED | `ConfirmedEventBuffer` now uses ONE per-buffer monitor for tombstone checks, insertion, head removal, peek, clear and pending enumeration; no detached-list lifecycle | `FoundationClosureTest.add racing clear cannot resurrect evidence after invalidation`; `removal is head only and preserves later evidence` |
| Explicit execution ID falls back to run ID | FIXED-SOURCE + JVM-TESTED | `ExecutionController.onConfirmedEvent` rejects an unresolvable explicit ID; run-ID fallback only when no ID is supplied AND the match is unambiguous | `explicit execution id that does not resolve is rejected not run-id fallback` |
| Deferred replay has no reliable retry trigger | FIXED-SOURCE + JVM-TESTED (store contract) | `AppContainer.scheduleReplay` bounded delayed retries (3 × 2 s), re-drive from startup reconciliation, explicit invalidation on exhaustion; evidence never drained before apply | `unavailable persistence keeps evidence pending and applies once on retry`; container scheduler itself remains source-verified only (no injection seam) |
| Retry-exhaustion evidence loss (final pass) | FIXED-SOURCE + JVM-TESTED (pure rules) | `invalidatePendingEvidence()` returns `true` **only** when `markUnknown()` reports exactly one updated row; on a failed/zero-row write the buffer is preserved and `scheduleDeferredReplay()` retries on a longer, bounded cadence (2 × 30 s), then leaves the event pending for startup reconciliation with an honest log line. Same guard applied to the Stale/Conflict/IntegrityFailure branch. `EvidenceInvalidation.reason/shouldClearEvidence` are pure, testable rules | `FinalClosureRegressionTest.evidence is cleared only when invalidation was durably committed`; full `markUnknown()` integration remains source-verified (no AppContainer injection seam) |

## 2. Implementation changes

- `execution/ConfirmedEventBuffer.kt` — single atomic lifecycle monitor, tombstone, head-only removal, `pendingKeys()`.
- `execution/ExecutionController.kt` — fail-closed identity resolution.
- `di/AppContainer.kt` — scheduled bounded replay, startup re-drive, explicit invalidation reasons (`replay_stale`, `replay_conflict`, `replay_integrity_failure`); commit-gated invalidation + deferred replay (final pass).
- `execution/EvidenceInvalidation.kt` **(new)** — pure `reason(outcome)` / `shouldClearEvidence(durableCommit)` rules.
- `engine/EngineProxy.kt` — pre-CONNECT socket registration; test-only `relayCountForTest()`.
- `data/crush/CrushApi.kt` — test-only `postClientForTest()` verification hook.
- `app/src/test/.../execution/FoundationClosureTest.kt` — in-memory `ExecutionDao` fake for the unavailable-then-success contract, latch-controlled buffer races, identity mismatch.
- `app/src/test/.../execution/FinalClosureRegressionTest.kt` **(new)** — commit-gated evidence rule, POST replay config, logcat redaction.
- `app/src/test/.../engine/EngineDirectStartupCleanupTest.kt` **(new)** — direct-start exec failure releases the bridge.
- `app/src/test/.../engine/EngineProxyConnectTest.kt` — added stop-during-CONNECT socket-leak regression.
- `app/src/test/.../data/crush/ConnectionRegistryTest.kt` — older-epoch attach rejection.
- `app/src/test/.../diagnostics/DiagnosticsRecorderRedactionTest.kt` — synthetic secret absent from crash archive.
- `docs/v2/FOUNDATION-HARDENING-FINAL-REPORT.md` — corrected repository-state claim (commits `b647108`, `31715d0`).
- `ui/screens/chat/ChatListContent.kt` — recovered runs collapse to one compact list entry ("N recovered runs…", View → Diagnostics); the per-run outcome lines moved to Diagnostics so interrupted records cannot bury the chats. Both views project the same controller map (`RecoveredOutcomeView.displayLine()`); Diagnostics groups identical outcomes as `N × …` while the copied report lists every undismissed record. A per-record **Dismiss** persists the execution id in a separate `recovered_acks` preferences file: both surfaces hide acknowledged rows (the Room row stays as evidence), the banner disappears when nothing remains, and the copied report adds a count-only "N dismissed by user - records remain in the local database" line.
- `tools/check-secrets.ps1` — pinned the SHA-256 of the two synthetic `oc_sk_…` redaction-test fixtures (one pre-existing at HEAD, one new). The tracked-file scan was **failing at HEAD** before this pass; it now passes (`PASS: no credential-shaped tokens in 1070 tracked files (5 allowlisted fixture(s))`). Patterns were not weakened; changing either literal still fails the scan.

## 3. Persistence guarantees

Event writes still require exact `(execution_id, run_id, engine_generation)` with `ACKED` and a live phase. No DAO guard was weakened. `>1` affected rows remains `IntegrityFailure`. A failed persistence attempt returns `Unavailable` (or propagates `CancellationException`) and leaves the buffered event pending. Replay removes only the head that was successfully classified.

Invalidation is now **commit-gated**: buffered evidence is cleared only when
`markUnknown()` reports one updated row. A failed or zero-row write leaves the
event in the buffer (its only surviving copy) and schedules a bounded deferred
retry; after the last deferred cycle the event stays pending and is logged as
awaiting startup reconciliation. No UNKNOWN is claimed that was not durably
written.

## 4. Race coverage

| Test | Interleaving proved |
|---|---|
| add racing clear | 4 threads add while one clears; no evidence survives, later adds tombstoned |
| head-only removal | removing a non-head event leaves the queue intact and ordered |
| explicit ID mismatch | an unknown explicit ID cannot mutate a matching run ID; ambiguous implicit run ID is rejected |
| unavailable then success | first attempt `Unavailable`, evidence retained, second attempt applies once |
| older-epoch attach | epoch-1 attach after epoch-2 is stopped and does not supersede |
| synthetic-key redaction | exception text never persisted unmasked in the crash archive |
| commit-gated invalidation | `shouldClearEvidence(false)` keeps the event; `reason(Unavailable)` = `recovery:replay_unavailable` |
| POST replay config | the REST client has `retryOnConnectionFailure=false`, so a lost POST response is not silently replayed |
| logcat redaction | a synthetic key in both message and throwable is masked before `Log.*` |
| direct-start exec failure | `CrushEngine.start()` without a supervisor stops the pre-started egress bridge on terminal failure |
| stop during CONNECT | stop() closes the pre-registered client socket even while the resolver call is in flight |

No sleeps are used as concurrency proof; latches and controlled fakes only.
The direct-start and stop-during-CONNECT rows are Robolectric/JVM tests against
the real classes (not a device run).

## 5. Test results

- Targeted (closure pass, 2026-11-28): `gradlew.bat :app:testDebugUnitTest --tests 'com.crush.mobile.execution.*' --tests 'com.crush.mobile.data.crush.ConnectionRegistryTest' --tests 'com.crush.mobile.ui.screens.diagnostics.*'` — `BUILD SUCCESSFUL in 23m 43s`; 13 suites / 116 tests / 0 failures.
- Targeted (final pass, 2026-11-29): `gradlew.bat :app:testDebugUnitTest --tests 'com.crush.mobile.execution.*' --tests 'com.crush.mobile.engine.*'` under `--no-daemon --max-workers=2` — 174 tests, 1 failure. The failure was in the **new test's assertion**, not production code: it checked `client.isClosed` on the caller's socket, but `stop()` closes the server-side accepted socket (peer close is observed as EOF, not a local `isClosed` flag). The assertion was corrected to read EOF and to keep the resolver throwing before any upstream relay is registered. Single-class rerun `--tests 'com.crush.mobile.engine.EngineProxyConnectTest'`: `BUILD SUCCESSFUL in 5m 10s`, **5 tests / 0 failures**. `FinalClosureRegressionTest` (3) and `EngineDirectStartupCleanupTest` (1) passed in the 174-test run.
- Full gate (closure pass, 2026-11-28): `gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease` — `BUILD SUCCESSFUL in 40m 15s`; 95 tasks; **130 suites / 1187 tests / 0 failures / 0 errors / 0 skipped**; lint task successful. Baseline was 128/1181 (+2 suites, +6 tests). The earlier "lint 0 issues" wording was imprecise: the release lint report has **0 errors and 1 warning** (`NotShrinkingResources`, `build.gradle.kts:107`), pre-existing and untouched by either pass.
- Full gate (final pass, 2026-11-29): the same four tasks under `--no-daemon --max-workers=2` — `BUILD SUCCESSFUL in 24m 33s`; 95 tasks; **132 suites / 1192 tests / 0 failures / 0 errors / 0 skipped** (+2 suites / +5 tests over the closure pass: 3 new invalidation/redaction/POST tests, 1 new direct-start cleanup test, 1 added stop-during-CONNECT test). Both APKs produced (`app-debug.apk`, `app-debug-androidTest.apk`). Release lint: **0 errors, 1 pre-existing warning** (`NotShrinkingResources`), unchanged. Raw log and all XMLs archived (§8).
- Post-restoration full gate (2026-11-30, after the mutation probes): `BUILD SUCCESSFUL in 20m 41s`; 95 tasks; **132 suites / 1192 tests / 0 failures / 0 errors / 0 skipped**; both APKs and lint unchanged. This rerun is the proof that all three mutated files were restored correctly. A first post-restoration attempt was killed mid-test by a workspace server restart and produced no result; it is not counted. Raw log: `final-gate-run-postrestore.txt`.
- Post-R37 full gate (2026-12-06): `BUILD SUCCESSFUL in 28m 17s`; 95 tasks; **134 suites / 1200 tests / 0 failures / 0 errors / 0 skipped** (+2 suites / +8 tests: `FaultHooksTest` 4, I-01 prune 1, C18 cancelled projection 1, B1 collision 1, H-03 clock 1); both APKs; lint 0 errors + 1 pre-existing warning. Raw log: `r37-fullgate3.log`, archived as `r37-fullgate.txt`.
- Recovered-run placement gate (2026-12-06): `BUILD SUCCESSFUL in 39m 29s`; 95 tasks; **135 suites / 1206 tests / 0 failures / 0 errors / 0 skipped**; both APKs; lint 0 errors + the same pre-existing warning. Device-verified on API 29: the chat list shows one “5 recovered runs…” entry and View opens the Diagnostics card. Raw log: `ui-cleanup-fullgate.log`, archived as `recovered-runs-gate.txt`.
- Recovered-run dismissal gate (2026-12-06): `BUILD SUCCESSFUL in 21m 9s`; 95 tasks; **136 suites / 1211 tests / 0 failures / 0 errors / 0 skipped** (+1 suite / +5 tests: `RecoveredAckStoreTest` 2, dismissal projection 2, dismissed-report count 1); both APKs; lint 0 errors + the same pre-existing warning. Device-verified on API 29: `Dismiss 5` removes the Diagnostics card and the chat-list banner, and both stay gone after force-stop + relaunch. Raw log: `dismissal-fullgate.log`, archived as `recovered-runs-dismiss-gate.txt`.
- Several Gradle/KSP attempts stalled at daemon startup or `compileDebugKotlin` under ~1.4 GB free RAM; recovery was `Stop-Process -Name java -Force`, clearing `app/build/kspCaches` and `app/build/tmp`, and a fresh log filename. Logs were checked by mtime before being trusted. No source change was made during a compiling task without restarting it.
- Credential pre-flight: `tools/check-secrets.ps1` now passes on tracked files (1070 files, 5 exact synthetic fixtures allowlisted). The script scans tracked files only; the two new untracked Kotlin files are covered by the same pinned hashes once committed. The scan does not inspect history or binary files.
- Device instrumented gate (2026-12-05, API 29 `bbf8ca69`): six classes run separately — `SecureKeyStoreInstrumentedTest` 3/3, `ProjectStoreRoomPersistenceTest` 2/2, `MainActivitySmokeTest` 2/2, `TwoProjectAttachTest` 1/1, `TwoEngineInstancesPerProjectTest` 1/1, `MainActivityLockFlowTest` 6/6 — **15 tests / 0 failures**. The lock-flow recreation test that was previously blocked passed. `MainActivitySmokeTest` needed the documented MIUI launcher unblock; one earlier attempt was killed by MIUI `OneKeyClean` and is archived as an attempt, not evidence. Raw output and the device/build manifest are in `docs/v2/device-evidence-2026-12-05/`. The test APK used a temporary `testApplicationId=com.crush.mobile.devtest` to bypass a stale MIUI per-package deny; `app/build.gradle.kts` was reverted after the run.
- R37 fault seam (2026-12-06/08): debug-source-only `FaultBridgeActivity` with the allowlisted `kill_engine`, `crash_app`, `arm_question_answer_crash` and `arm_permission_answer_crash` commands; one-shot `FaultHooks` called after the permission/question POST resolves but before the ack is recorded; `tools/r37-fault.ps1` fails loudly on denial, and `tools/chaos.ps1` no longer swallows a rejected fault launch. `FaultHooksTest` 4/4 (allowlist, disabled path, one-shot, independent hooks). Device (API 29, 2026-12-08): `crash_app` killed pid 9553 and restarted clean; the C6 question answer-post cell moved `reconcile rows=5` → `rows=6, unknown=6` and the permission cell `rows=6` → `rows=7, unknown=7`, each with exactly one fail-closed `unknown` record, no duplicate run or session, and the five older records still dismissed. Evidence: `docs/v2/device-evidence-2026-12-08-r37-c6/` (including the decisive `FaultHooks ... firing (question=true/false)` lines).
- Test-only gap batch (2026-12-06): B1 colliding instance-key prefix is a real switch (`AppContainerBindingTest`, 5/5); C18 cancelled run projects as “Cancelled” (`ChatViewStateTest`, 27/27); I-01 terminal map is capped while an active run survives (`ExecutionControllerTest`, 16/16). A10 and H-03 remain source-verified with their stated test gaps.
- Six-cell recovery matrix (2026-12-06, API 29, imported `/storage/emulated/0/Download/crush-device-test`): **C1** idle pass (`reconcile rows=0`, no phantom session); **C2** mid-turn pass (`reconcile rows=1, unknown=1`, visible “Recovered run: unknown … your decision needed”); **C3** mid-tool pass (`reconcile rows=2, unknown=2`, no duplicate tool); **C4** parked permission pass (prompt open, killed, no auto-answer, `unknown=3`); **C5** parked question pass (question batch open, killed, no auto-answer, `unknown=4`); **C6** post-Submit pass (`prompt CLOSED (grant ok)` recorded, run visibly unknown, no duplicate answer, `unknown=5`). Every kill produced a visible unknown/lost outcome, never a silent disappearance. C6's narrower “POST sent but ack not observed” sub-case was then isolated on 2026-12-08 with the R37 answer-post hooks: the question cell moved `reconcile rows=5` → `rows=6, unknown=6` and the permission cell `rows=6` → `rows=7, unknown=7`, each with exactly one fail-closed `unknown` record and no duplicate session (`docs/v2/device-evidence-2026-12-08-r37-c6/`). Font 1.3×/2.0× and phone landscape pass (2.0× has a nav-label flush-left note); RTL is **NOT-PERFORMED — this ROM ignores `debug.force_rtl`**.
- Mutation evidence (Gate D, 2026-11-30): three manual probes mutated `EvidenceInvalidation.shouldClearEvidence`, `ConfirmedEventBuffer.remove` and the `ExecutionController` explicit-ID branch; each pinned test failed as designed (archived as `mutation-probe-{1,2,3}-FAILURE.xml`), each file was restored byte-for-byte by SHA-256, and no mutation marker remains in `app/src`. This is probe evidence for three guards, not a mutation-testing framework run.
- Model-access verdict copy (2026-12-06/08, R38): while re-running the R37 device cells, a live engine whose model probe failed (`probed=24 retired=12 denied=1`) was described as "The Chat engine is not running" on the list and "Starting the agent..." forever on the empty chat, with the composer disabled and the actual verdict never shown. The probe verdict is now recorded in `modelsError`; the empty chat renders "Model unavailable" plus the verdict, and the list shows "The agent has no model it can call" when a live instance is bound. Pins: `ChatViewStateTest` (+1), `ChatListContentTest` (+1). The failure reproduced twice pre-fix and did **not** reproduce after the APK reinstall (the provider recovered: `probed 2 candidate(s), using claude-haiku-5-5`, then `deepseek-v4.1-flash`), so the new failure copy is JVM/ROBOLECTRIC-tested and not device-observed; pre-fix screenshots are in `docs/v2/device-evidence-2026-12-06-model-error/`. The full A–G disposition is in `docs/v2/FOUNDATION-GATE-MATRIX.md`.

## 6. Migration details

None. No schema or Room version change in this closure pass.

## 7. Remaining limitations

The container's scheduled replay and the `markUnknown()` commit path are
source-verified, not integration-tested (no AppContainer injection seam): the
commit-gating rule itself is JVM-tested, but the failed-write → deferred-retry
chain inside `AppContainer` has not been driven end-to-end. Device evidence
exists for the API 29 instrumented rows (15/15, §5), but API 30+/tablet/RTL and
spoken TalkBack were **not performed**. The six-cell recovery matrix C1–C6 was
run on API 29 (2026-12-06, §1); its narrower C6 answer-post sub-case was run on
2026-12-08 (question and permission, one `unknown` record each). No
engine-inclusive CI and
no branch workflow run. A3/C4–C6/D3/X1, D1/D2/D4/D5/D7, Track B and Gate 7
remain owner decisions or separate validation tracks. The full-gate count is fully
reconcilable: all **136** JUnit XML files are archived. The one lint warning is
pre-existing configuration (`isMinifyEnabled` without `isShrinkResources`) and
was deliberately not changed in this bounded pass.

**Device-state incident (2026-12-05):** the first `connectedDebugAndroidTest`
attempt uninstalled `com.crush.mobile` before MIUI rejected the test-APK install.
Reinstalling the app produced an empty data directory, so the device's stored
API key and project rows were lost. No key material was printed or copied. The
device needs the key re-entered and projects re-imported before manual chat
validation; this does not affect the source, build or archived evidence.

## 8. Evidence artifacts

`docs/v2/closure-evidence/` contains all **136** fresh JUnit XML files plus
`fullgate-run.txt` (prior closure-pass raw output), `final-gate-run.txt` (final
full gate), `final-gate-run-postrestore.txt` (post-mutation gate),
`final-targeted-run.txt` (the 174-test targeted run),
`final-connect-rerun.txt` (the corrected CONNECT class rerun),
`final-lint-results.sarif` (release lint: 0 errors, 1 pre-existing warning), and
the three `mutation-probe-*-FAILURE.xml` artifacts, and `r37-fullgate.txt`
(post-R37 gate), and `recovered-runs-gate.txt` (recovered-run placement), and
`recovered-runs-dismiss-gate.txt` (recovered-run dismissal).
148 files total.
`docs/v2/device-evidence-2026-12-05/` holds the six per-class instrumentation
logs, the killed-attempt log and the device manifest.

## 9. Git diff summary

At final-pass report time: **7 tracked non-evidence files modified** (4 production/test Kotlin,
2 reports, 1 secret-scan allowlist), **3 new Kotlin files** (`EvidenceInvalidation.kt`,
`EngineDirectStartupCleanupTest.kt`, `FinalClosureRegressionTest.kt`), **130
archived XMLs refreshed** plus **2 new XMLs** and **5 new raw/lint artifacts**.
`git diff --stat` overall: 137 tracked non-evidence files changed before the
device pass, plus the device evidence; the bulk is refreshed XML/PNG evidence
(fresh timestamps and LF normalization), not source churn. **Committed and
pushed on 2026-12-06**; see the branch history for the exact commit.

## 10. Worktree and authorization

Branch `v2-16-planning-baseline`, pushed to
`origin/v2-16-planning-baseline` on 2026-12-06 as **`6403233`** (the archive
commit; this report update records it). The pre-existing
`v2-66-phaseF-stuck.png` remains untracked. **No PR or merge was performed.**
A2 slice 1 and the foundation programme remain unaccepted pending owner review.
The remaining rows in the traceability register are owner decisions or separate
validation tracks, not unfinished work in this pass.