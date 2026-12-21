# 2026-12-21 release-readiness hardening — multi-instance in-flight guards

## Defect (Release blocker before fix)

Overlapping live runs on two engine instances could lose their ownership
protection after the legacy single-key `engineRunInFlightFor` marker was
overwritten/cleared by the other instance.

Reproduction path in the fixed container contract:

1. Project run A starts (`engineRunInFlightFor = pA`; `runInFlight = {pA}`).
2. User switches to Chat while A is still RUNNING; A's engine is kept alive.
3. A Chat run starts (`engineRunInFlightFor = ""`; `runInFlight = {pA, ""}`).
4. The Chat run finishes: the old code set `engineRunInFlightFor = null` even
   though A was still RUNNING.
5. Switching away from A, calling `forgetProjectEngine`/`ProjectsViewModel.removeProject`,
   or flushing deferred connection revocation consulted the stale single marker
   and could stop A's engine, release its lease/controller, delete its engine
   state/row while work was still active.

`releaseChatController` also had no active-run refusal, and deferred connection
revocation flushed only when the single marker matched.

## Root cause

`runInFlight: StateFlow<Set<String>>` correctly tracked all active keys, but
keyed guards still read the single `engineRunInFlightFor` projection:

- `AppContainer.applyBinding` (engine stop + connection revoke)
- `AppContainer.forgetProjectEngine`
- `AppContainer.setEngineHold` deferred-revocation flush
- `ProjectsViewModel.removeProject`
- `ChatViewModel.attachEventStream` `runInFlightOnKey` callbacks

## Fix (commit `6ab7093`)

- Added `AppContainer.isRunInFlight(instanceKey)` over the authoritative
  `runInFlight` set; switched all keyed guards and event-stream callbacks to it.
- `setEngineHold` updates the set under the existing lock, keeps the legacy
  projection at a remaining held key (or null), and flushes deferred revocation
  for the key whose hold actually ended.
- `releaseChatController` refuses while the instance lease is held or in flight.
- `forgetProjectEngine` returns `Boolean` and refuses while the key has an
  active run or unresolved cancellation; active-project removal switches away
  only when allowed and otherwise returns false.
- `ProjectsViewModel.removeProject` checks keyed active/unresolved state and
  aborts before `store.remove` or directory deletion when `forgetProjectEngine`
  refuses.
- `ChatViewModel` passes the keyed predicate to its connection registry.
- Regression tests added to `AppContainerRunLeaseGuardTest`:
  - `overlapping runs on two instances keep keyed in-flight guards`
  - `forgetting a project with an active run is refused while another instance runs`
  - existing unresolved-cancellation refusal test now also asserts `false`.

Files:
- `app/src/main/java/com/crush/mobile/di/AppContainer.kt`
- `app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewModel.kt`
- `app/src/main/java/com/crush/mobile/ui/screens/projects/ProjectsViewModel.kt`
- `app/src/test/java/com/crush/mobile/di/AppContainerRunLeaseGuardTest.kt`

## Verification

### Local targeted tests (real execution)

Command (JBR 25.0.3, `--offline`):
```
gradlew.bat :app:testDebugUnitTest --tests "com.crush.mobile.di.AppContainerRunLeaseGuardTest" --tests "com.crush.mobile.di.ChatControllerNavigationTest" --console=plain --offline
```
Result: **BUILD SUCCESSFUL in 15m 4s**
- `AppContainerRunLeaseGuardTest`: **8 tests, 0 failures, 0 errors, 0 skipped**
  (both new tests pass; 134.362 s)
- `ChatControllerNavigationTest`: **1 test, 0 failures, 0 errors, 0 skipped**
  (136.836 s)
- Raw log: [`logs/targeted-tests.log`](logs/targeted-tests.log)
- Raw XML: [`xml/`](xml/)

### Full four-task gate in CI (exact fix SHA)

- Commit: **`6ab7093548fa019e0dbc2385ef0c8968d971a048`**
- Branch `v2-16-planning-baseline`, CI run **`50849389449`**, gate job
  `156942097425`, **SUCCESS** (job 4m48s; Gradle `BUILD SUCCESSFUL in 4m 16s`)
- Tasks: `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`
- Engine-inclusive APK: **102,867,470 bytes**, sha256
  `40b0367a6797adbd46a2b23fd12e9d15461c7a6eeec3eeef30bf1af99532c343`
- Engine blob: 99,418,406 bytes, sha256
  `326206a5d85dfcc2f6351b60776c92580e584d4411289e2506293ea22197b78e`
  (present in APK per CI verify step)
- Provenance: [`logs/provenance-manifest-50849389449.md`](logs/provenance-manifest-50849389449.md)
- CI log excerpt: [`logs/ci-run-50849389449-excerpt.txt`](logs/ci-run-50849389449-excerpt.txt)

Test-count note: the prior full gate was 152 suites / 1,335 tests; this change
adds two test methods in the existing `AppContainerRunLeaseGuardTest` class
(6 → 8 tests observed in the targeted XML), i.e. 152 suites / 1,337 tests.
The CI gate executed the complete suite on `6ab7093` and passed; per-test XML
for the CI run is not uploaded on success (only on failure), so the count is
derived from the prior archived census plus the two added test methods.

A local full-gate attempt on the heavily loaded 2-core host was interrupted by
environment/server restarts during the Robolectric suite; it is not counted as
a completed run. CI is the authoritative full-gate execution for `6ab7093`.

## Residual / scope

- The multi-instance guard fix is verified by targeted Robolectric tests and the
  full CI gate, not by a new physical two-run device session (API 35 phone was
  cleaned/returned 2026-12-18; API 29 was connected but no new owner-interactive
  two-instance run was performed).
- Existing device evidence remains valid for unchanged lease/cancel/stream
  paths; see the release-readiness report
  `docs/v2-16-release-readiness-2026-12-21.md` for the complete risk register
  and remaining test gaps.
