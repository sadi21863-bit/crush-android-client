# Foundation hardening — A–G gate matrix (2026-11-30; device updates 2026-12-13, 2026-12-15; P1–P4 reassessment 2026-12-14; master hardening 2026-12-16/17; device fixes 2026-12-18)

Evidence archive commit: **`6403233`** on `v2-16-planning-baseline`.
Corrective pass committed on `main` as **`0290844`** (2026-12-14); quarantine
bound corrected 2026-12-14; cancellation lifecycle device-run on API 29 and
API 35, a second P2 ordering defect fixed, and the cancel contract resolved with
option (c) on 2026-12-15; the debug-only cancel fault seam then verified the
hung-POST, project-switch and recreation rows on API 29 (2026-12-15, see §6).

This is the gate-by-gate disposition for the foundation-hardening programme. It
does not re-open accepted V2 contracts and does not promote any claim beyond the
evidence class named next to it. Device, CI, owner-decision and Gate 7 work are
recorded as open, not simulated.

Evidence classes: SOURCE-VERIFIED, JVM-TESTED, ROBOLECTRIC-TESTED,
INSTRUMENTED-TESTED, DEVICE-VERIFIED, CI-VERIFIED, NOT-PERFORMED, BLOCKED.

> **2026-12-16 audit note.** D7 execution ownership is fixed: chat controllers
> are container-owned per engine instance (`ChatControllerNavigationTest`
> proves Code→Chat→Settings→Code keeps the run/lease with no cancel). Durable
> cancellation transitions land before/after the cancel POST, expiry cancels use
> the option-(c) idle proof, and the CONNECT destination policy covers IPv6
> ULA/documentation/Teredo/6to4/NAT64 and the full IPv4 special-use table.
> The previously claimed API 35 instrumented logs are absent from the archive
> and are reclassified UNVERIFIED; A3/D3/D4 remain open owner decisions. Full
> record: `docs/evidence/2026-12-16-v216-audit/REPORT.md`.
>
> **2026-12-16/17 master hardening pass.** A3/D3/D4 decisions are closed and
> host-implemented (`docs/v2-16-architecture-decisions-2026-12-16.md`); the
> production Chat-tab veto is removed; branch protection now requires check
> `gate`; full gate **145 suites / 1297 tests / 0 failures** and branch CI run
> `49874162011` SUCCESS on implementation commit `21eda1b`. Full record:
> `docs/evidence/2026-12-16-v216-master-hardening/REPORT.md`. The follow-up
> reattach/reclaim fix is commit `b4c56ba`; CI run **`50065036187`** on that
> exact SHA is SUCCESS.
>
> **2026-12-17 device follow-up + reattach fix.** API 29 `bbf8ca69`: the 12 s
> navigation row and current-build Stop re-check passed on `21eda1b`; a 130 s
> navigation row then exposed a deferred-revocation/reattach defect (durable
> `UNKNOWN/recovery:replay_stale` caused by `adapter.close` on return).
> `ConnectionRegistry.attach`, `ExecutionEventAdapter.attach` and
> `ChatViewModel.attachEventStream` now reclaim the live reader without
> invalidating the engine; `ConnectionRegistryTest` +2 and
> `ExecutionEventAdapterTest` +3 (and `AppContainerRunLeaseGuardTest`'s async
> wait budget 5→10 s after a load-only full-suite timeout that passed alone).
> Post-fix 130 s device rerun **PASS**: `COMPLETED/confirmed_completion`, 0
> invalidation/close, `LONG_NAV_DONE2` proof. Full gate: **145 suites / 1302
> tests / 0 failures / 0 errors / 0 skipped**. Evidence:
> `docs/evidence/2026-12-17-device-nav-long-run/`.
>
> **2026-12-17 host-code hardening pass (device verification deferred).**
> Closed the remaining host/code items at owner request:
> A3 lost-ack read-back (`QuestionReadback` + explicit
> `ANSWER_AMBIGUOUS_NOTICE`; `QuestionReadbackTest` 4,
> `QuestionAnswerApiTest` 3, `QuestionLostAckHarnessTest` 6); A4 split snapshot
> (10 s own bound) / POST (30 s) budget (`SendBudgetTest` 4);
> fake-clock `ChatViewModel.awaitStream` loop tests
> (`ChatViewModelAwaitLoopTest` 6); deterministic host crash-point harness
> around the real send/cancel kernels (`SendCrashPointHarnessTest` 4,
> `CancelCrashPointHarnessTest` 2). Full gate **152 suites / 1331 tests /
> 0 failures / 0 errors / 0 skipped** (`gate-host-code2-2026-12-17.log`,
> `BUILD SUCCESSFUL in 41m 40s`; debug APK 104,119,160 bytes sha256
> `2B1962…323E8`). Implementation commit **`e4040c8`**; branch CI run
> **`50109612316`** SUCCESS on that exact SHA. **API 33 device follow-up
> 2026-12-17 (same APK `2B1962…323E8`):** Samsung SM-G770F `RF8N11X2BCH`
> (Android 13/API 33) installed in place with data/key preserved; 75 s
> real-engine navigation run → `COMPLETED/confirmed_completion`;
> Stop/cancellation → `CANCELLED (run_complete)` +
> `COMPLETED/confirmed_cancelled` with `api33-late.txt` absent; yes/no question
> dialog + answer → `COMPLETED/confirmed_completion` with `prompt_ref` saved
> (`docs/evidence/2026-12-17-api33-device-verification/`). Other device rows
> (API 35, StrongBox/API 30+, tablet/foldable, spoken TalkBack, RTL, real LMK,
> 20-minute/ASK-park, device pre-ACK/cancel-ack injection) remain deferred.
> Full record: `docs/evidence/2026-12-17-host-code-hardening/REPORT.md`.
>
> **2026-12-18 API 29 device verification + two fixes.** The host-code APK
> `e4040c8` passed API 29 recheck 3/3 (120 s navigation, Stop, question;
> `docs/evidence/2026-12-18-api29-hostcode-recheck/`). The next ASK-park +
> `job_output` run then found a real defect: tapping Allow after the permission
> dialog parked longer than the workspace lease called `reattachIfStale`;
> Crush v0.100.0 `/agent/init` replaces the coordinator, so the live run was
> orphaned from `/agent.is_busy`, session `is_busy`, and Cancel and the
> 60 s probe falsely cancelled it while its background job completed. Fixed in
> `8855785` (open/reattach never calls `agent/init`; `ensureAgentReady` refuses
> while busy), with `job_output` → `LONG_SHELL` in `d7c9142`; final full gate
> **152 suites / 1,335 tests / 0 failures** on `c9c6d13`, CI run
> **`50256837378` SUCCESS on that SHA**. Fixed APK (`a1e05fee…c2cd`) passed the
> F1 ASK-park/`job_output` row and a real **20-minute task** with 20 busy
> probes (including the 600 s old-TOOL boundary), live navigation and durable
> `COMPLETED/confirmed_completion` (`docs/evidence/2026-12-18-reattach-joboutput-defect/`,
> `docs/evidence/2026-12-18-api29-fixed-device-verification/`). The API key
> was rotated after a raw workspace diagnostic exposed it; never print/store
> it. **Later 2026-12-18 API 35 run** (Xiaomi 2508CPC2BI `EYA6CIDQORSSN7HQ`,
> HyperOS/Android 15): **instrumented suite PASS 15/15** with archived log
> (HyperOS required the MIUI foreground `am start` nudge for ActivityScenario
> tests); real-engine F1 ASK-park/`job_output` + live navigation PASS, Stop PASS,
> question answer PASS, **20-minute task PASS** (20 busy probes 60–1200 s incl.
> the 600 s old-TOOL boundary), cross-UID proxy **407** PASS, and API 35
> standard Android Keystore `3/3` PASS (`strongbox=false`; device advertises no
> StrongBox feature), and **RTL PASS** under per-app Arabic locale (`ldrtl`
> mirrored layout, restored to LTR; evidence
> `docs/evidence/2026-12-18-api35-rtl-verification/`). Evidence:
> `docs/evidence/2026-12-18-api35-device-verification/`. Open/not performed:
> StrongBox-backed hardware (absent), exact 10-min parked-prompt ceiling,
> device lost-ack/pre-ACK/cancel-ack fault injection, API 35 R17 current-code
> recheck, Gate 7. **Owner-cancelled exclusions
> (2026-12-18): tablet/foldable, spoken TalkBack, and real LMK — cancelled
> permanently, NOT PASS** (§4).
>
> **2026-12-21 release-readiness audit and ownership fix.** A real overlap
> defect was found: keyed guards read the legacy single-key
> `engineRunInFlightFor` marker while project and Chat runs could overlap, so a
> Chat run overwriting/clearing the marker could let a switch/remove stop a
> still-RUNNING project engine, release its controller or delete its state.
> Fixed in **`6ab7093`**: all keyed decisions use `isRunInFlight(instanceKey)`
> over the authoritative `runInFlight` set; `releaseChatController`,
> `forgetProjectEngine` and project removal fail closed while active; deferred
> connection revocation flushes by the key whose hold ended; event-stream attach
> uses the keyed predicate. Two regression tests added in
> `AppContainerRunLeaseGuardTest`. Targeted local tests: 8/8 + 1/1 PASS
> (`BUILD SUCCESSFUL in 15m 4s`). Full four-task gate: **CI run `50849389449`
> SUCCESS on `6ab7093`** (gate 4m48s, Gradle 4m16s; 152 suites / 1,337 tests =
> prior 1,335 + 2 new; engine-inclusive APK 102,867,470 bytes sha256
> `40b0367a...c343`). Evidence: `docs/evidence/2026-12-21-release-hardening/`;
> release report: `docs/v2-16-release-readiness-2026-12-21.md` (verdict **Ready
> with documented limitations**; Gate 7 remains owner-gated before distribution).

## 1. Executable repository gate

The repository gate is the same four-task command the CI workflow runs:

`gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`

| Item | Result | Evidence class |
|---|---|---|
| JVM/Robolectric suites | **Latest: 152 suites / 1,337 tests / 0 failures / 0 errors / 0 skipped** (2026-12-21 fix `6ab7093`: +2 overlapping-run guard tests in `AppContainerRunLeaseGuardTest`, targeted 8/8 + 1/1, CI run `50849389449` SUCCESS; prior 152/1,335 on 2026-12-18 `c9c6d13`: `job_output` → `LONG_SHELL` (`d7c9142`), coordinator fix (`8855785`, +2 tests in `BootstrapOrderTest`), full-suite await budget (`c9c6d13`); `BUILD SUCCESSFUL in 17m 38s`, 95 tasks; prior 152/1331 on 2026-12-17 host-code pass; 145/1302 after reattach fix; 145/1297 master hardening; 143/1287 audit/baseline); branch CI runs `49874162011` on `21eda1b`, `50065036187` on `b4c56ba`, `50109612316` on `e4040c8`, `50207687030` on `d7c9142`, `50251876509` on `8855785`, `50256837378` on `c9c6d13`, **`50849389449` on `6ab7093`** SUCCESS | JVM-TESTED / ROBOLECTRIC-TESTED |
| `assembleDebug` | APK produced (latest CI artifact `app-debug.apk`, 102,867,470 bytes engine-inclusive; sha256 `40B0367A…2C343` from `6ab7093`; prior `c9c6d13` 104,119,160 bytes sha256 `A1E05FEE…2C2CD` installed and pulled back with matching hash) | BUILD-VERIFIED / DEVICE-VERIFIED artifact |
| `assembleDebugAndroidTest` | APK produced (`app-debug-androidTest.apk`, 316,701 bytes) | BUILD-VERIFIED |
| `lintRelease` | 0 errors, 1 pre-existing warning (`NotShrinkingResources`, `build.gradle.kts:107`) | TOOL-VERIFIED |
| Secret scan | `PASS: no credential-shaped tokens in 1168 tracked files (6 allowlisted fixture(s))` (2026-12-08) | TOOL-VERIFIED |
| Runtime JDK | JBR 25.0.3 locally; CI pins Temurin 21. Bytecode target remains 17 | RECORDED |

Post-restoration rerun (2026-11-30): `BUILD SUCCESSFUL in 20m 41s`; 95 tasks;
132/1192 tests, 0 failures/errors/skipped. Raw log:
`docs/archive/v2/closure-evidence/final-gate-run-postrestore.txt`; all 132 fresh JUnit
XMLs are archived alongside it. A first post-restoration attempt was killed
mid-test by a workspace server restart and produced no result; it is not counted.
R37/test-batch rerun (2026-12-06): `BUILD SUCCESSFUL in 39m 29s`; 95 tasks;
**135 suites / 1206 tests / 0 failures**; both APKs; lint 0 errors + 1
pre-existing warning. Earlier attempts were killed at `lintAnalyzeRelease` by
workspace server restarts and are not counted. The CI workflow was **not
executed remotely** for this branch (see Gate F).
Recovered-run dismissal rerun (2026-12-06): `BUILD SUCCESSFUL in 21m 9s`; 95
tasks; **136 suites / 1211 tests / 0 failures**; both APKs; lint 0 errors + the
same pre-existing warning. Raw log: `dismissal-fullgate.log`, archived as
`recovered-runs-dismiss-gate.txt`.
Model-verdict rerun (2026-12-08): `BUILD SUCCESSFUL in 17m 15s`; **136 suites /
1213 tests / 0 failures**; both APKs; lint 0 errors + the same pre-existing
warning. Raw log archived as `model-error-fullgate.txt`.
V2-16 background-run + Groq-removal rerun (2026-12-08): `BUILD SUCCESSFUL in
40m 03s`; **138 suites / 1223 tests / 0 failures / 0 errors / 0 skipped**; both
APKs; lint 0 errors + the same pre-existing warning. Raw log archived as
`background-run-groq-gate.txt`; all 138 fresh JUnit XMLs and the lint text are
under `background-run-2026-12-08/`.
API-33 device-fix rerun (2026-12-09): `BUILD SUCCESSFUL in 21m 08s`; **139
suites / 1228 tests / 0 failures / 0 errors / 0 skipped**; both APKs; lint 0
errors + the same pre-existing warning. Net +1 suite / +5 tests over the
previous gate (3 notification-race tests + 2 onboarding provider pins). Raw log:
`api33-device-fixes-gate.txt`; JUnit XMLs under `api33-device-fixes-2026-12-09/`.
B2 chat-Unlock batch (2026-12-09): committed with `BUILD SUCCESSFUL in 33m 39s`;
**139 suites / 1230 tests / 0 failures**, then **REVERTED** the same day
(`44cd1bf` + `14c7872`) after the device investigation showed the state it fixed is
unreachable - see `docs/evidence/GATE-REPORT.md`, "Decision addendum - B2
saved-key locked / Unlock surface". The reverted tree is byte-identical to the
gated one.
Route-diagnostic rerun (2026-12-09): `BUILD SUCCESSFUL in 43m 25s`; **139 suites /
1228 tests / 0 failures / 0 errors / 0 skipped**; both APKs; lint 0 errors + the
same pre-existing warning. Carries the launch-route diagnostic line (the
Onboarding sighting on API 35 was a kill/restart transient, not a route bug) and
all API 35 R17 + instrumented evidence. Raw log: `route-gate-2026-12-09/`.
Handoff-removal rerun (2026-12-13): `BUILD SUCCESSFUL in 25m 16s`; **134 suites /
1194 tests / 0 failures / 0 errors / 0 skipped**; both APKs; lint 0 errors + the
same pre-existing warning. The Chat-to-Code handoff subsystem was removed
(commit `e29db81`), `ProjectDatabase` v6 drops the populated `handoffs` table,
and the on-device migration (real v5 data, 3 projects / 32 executions preserved)
is recorded in `docs/evidence/2026-12-12-handoff-removal/SUMMARY.md`. CI runs
`49012805327` and `49013090338` on `main` SUCCEEDED.
Foundation-hardening corrective rerun (2026-12-13, **committed 2026-12-14 as
`0290844`** on `main`; CI run `49295170100` SUCCEEDED): `BUILD
SUCCESSFUL in 29m 30s`; **139 suites / 1248 tests / 0 failures / 0 errors / 0
skipped**; both APKs (debug 130,558,488 bytes; androidTest 377,009 bytes); lint 0
errors + the same pre-existing warning. Carries P1 per-engine generation clocks,
P2 the run-lease lifecycle, P3 immutable `RunIdentity`, and P4 cancellation
propagation in recovery. Report:
`docs/evidence/2026-12-13-foundation-hardening/IMPLEMENTATION-REPORT.md`.
Device validation was **NOT** run in this pass.
Quarantine-bound correction rerun (2026-12-14): `BUILD SUCCESSFUL in 50m 12s`;
**140 suites / 1258 tests / 0 failures / 0 errors / 0 skipped**; both APKs
(debug 73,350,127 bytes - this fresh worktree never fetched `libcrush.so`, so
that APK is **not** engine-inclusive; the CI job is the engine-inclusive gate;
androidTest 316,701 bytes); `lintRelease` 0 errors + the same pre-existing
warning. Carries the proof-based quarantine retirement, the per-instance
overflow gate, the late-`run_complete` release, and `ProcessDeathRecoveryTest`.
Raw log: `quarantine-gate-2.log` (local, untracked).
Device-found Stop/unwind fix gate (2026-12-15): `BUILD SUCCESSFUL in 50m 8s`;
**140 suites / 1260 tests / 0 failures / 0 errors / 0 skipped**; both APKs, this
time **engine-inclusive** (the pinned v0.100.0 engine was fetched by
`tools/fetch-crush.ps1` and its tarball checksum verified; debug APK 103,803,200
bytes, the exact artifact installed on the device; androidTest 316,701 bytes);
`lintRelease` 0 errors + the same pre-existing warning. Carries the
`releaseOnUnwind` correction (a stopped run's lease belongs to the container)
found by the API 29 device run, plus its 2 regression pins. Device evidence:
`docs/evidence/2026-12-15-p2-cancel-device/SUMMARY.md`.
Option-(c) cancel-confirmation gate (2026-12-15): `BUILD SUCCESSFUL in 32m 44s`;
**140 suites / 1265 tests / 0 failures / 0 errors / 0 skipped**; both APKs
(engine-inclusive debug APK 103,019,900 bytes; androidTest 316,701 bytes); lint 0
errors + the same pre-existing warning. Carries the `confirmRunFinished` polling
(a cancel 2xx only means accepted; per-session `is_busy` within 5 s → CANCELLED,
else UNKNOWN + quarantine), 4 new registry pins and 1 container pin; device
re-check on API 29 showed both `cancel_confirmed_idle` and `run_complete`
settlements. Design/record: `docs/p2-cancel-contract.md`.
Cancel-fault-seam gate (2026-12-15): `BUILD SUCCESSFUL in 19m 45s`; **140 suites
/ 1274 tests / 0 failures / 0 errors / 0 skipped**; both APKs (engine-inclusive
debug APK 103,786,028 bytes; androidTest 316,701 bytes); lint 0 errors + the same
pre-existing warning. Carries the debug-only cancel seam (`arm_cancel_hang`,
`arm_cancel_fail`, `release_cancel_hang`, `arm_confirm_busy`; `FaultHooksTest`
4 → 12), the `tools/r37-fault.ps1` `-W` fix, and two stop-path fixes found on
device (the synchronous-outcome race in `stopStreaming`; the confirm-expiry
warning after `RUN_COMPLETE` already settled CANCELLED, pinned in
`RunLeaseRegistryTest` 31). Device: `docs/evidence/2026-12-15-cancel-fault-seam/`.
V2.16 audit pass gate (2026-12-16): `BUILD SUCCESSFUL in 17m 53s`; **143 suites
/ 1287 tests / 0 failures / 0 errors / 0 skipped**; debug APK 103,794,000 bytes
(engine-inclusive), androidTest APK 316,701 bytes; lint 0 errors / 1 pre-existing
warning (log `gate-audit-2026-12-16c.log`, local). Carries D7 container-owned
per-instance chat controllers, durable cancellation transitions, expiry
option-(c) confirmation, hardened CONNECT destination policy, tool-result
output/error parsing + history join, honest permission copy and the CI branch
trigger/`workflow_dispatch`. Details:
`docs/evidence/2026-12-16-v216-audit/REPORT.md`.
Master hardening gate (2026-12-16/17): **145 suites / 1297 tests / 0 failures /
0 errors / 0 skipped**; branch CI run `49874162011` on `21eda1b` SUCCESS;
required check `gate` configured via branch protection. Carries A3/D3/D4
decisions (`docs/v2-16-architecture-decisions-2026-12-16.md`), production
Chat-tab switch allowed, prompt identity/provenance, per-class bounded wait
policy; report `docs/evidence/2026-12-16-v216-master-hardening/REPORT.md`.
**2026-12-17 device follow-up + reattach/reclaim fix:** latest gate **145 suites /
1302 tests / 0 failures / 0 errors / 0 skipped** (`gate-reattach4-2026-12-17.log`,
`BUILD SUCCESSFUL in 26m 16s`), implementation commit `b4c56ba`, branch CI run
`50065036187` SUCCESS, post-fix APK sha256 `0DF5DA56…2918D` identical to the
device-tested artifact; evidence `docs/evidence/2026-12-17-device-nav-long-run/`.

### Device instrumented gate (2026-12-05)

On the API 29 device, six instrumented classes ran separately with
`am instrument`: Keystore 3, Room 2, smoke 2, two-project 1, two-engine 1,
lock flow 6 — **15 tests, 0 failures**. Raw per-class output, device/build
identities and the MIUI workaround are in
`docs/archive/v2/device-evidence-2026-12-05/MANIFEST.md`. The test APK used a temporary
`testApplicationId` because MIUI had remembered a deny for the default test
package; `app/build.gradle.kts` was reverted after the run.

## 2. A–G gate disposition

| Gate | Requirement | Status | Evidence | Open item |
|---|---|---|---|---|
| **A** Architecture correctness | Execution ownership, isolation, recovery seams | **PARTIAL (host code + API 29/33/35 rows PASS; remaining prompt-fault/exact-10m/StrongBox rows open; tablet/TalkBack/LMK owner-cancelled)** | Process-scoped `ExecutionController`, fail-closed explicit identity, single supervisor; **D7:** container-owned per-engine chat controllers, no lease abandon on clear, MainActivity Chat-tab veto removed, `ChatControllerNavigationTest` + production binding-switch lease test + existing API 29 device PASS 2026-12-17 (12 s + 130 s post-fix navigation; `docs/evidence/2026-12-17-device-nav-continuity/`, `2026-12-17-device-nav-long-run/`); **A3/D3:** strict session+generation prompt ownership, visible ambiguous refusal, guarded `prompt_ref`, process-death fail-closed reconciler; **host lost-ack follow-through 2026-12-17:** `QuestionResolution` parse + `QuestionReadback` single-`yes_no` history confirmation + explicit `ANSWER_AMBIGUOUS_NOTICE`, no auto-retry (`QuestionReadbackTest`, `QuestionAnswerApiTest`, `QuestionLostAckHarnessTest`); **D4/A4:** named bounded per-tool-class waits (`RunWaitPolicyTest`) + fake-clock real `awaitStream` loop tests (`ChatViewModelAwaitLoopTest`) + split 10 s snapshot / 30 s POST budgets (`SendBudget`, `SendBudgetTest`); decisions `docs/v2-16-architecture-decisions-2026-12-16.md`; report `docs/evidence/2026-12-17-host-code-hardening/REPORT.md`; **2026-12-18:** `job_output` → `LONG_SHELL` (`d7c9142`), stale reattach no longer calls `/agent/init` and `ensureAgentReady` refuses busy (`8855785`, `BootstrapOrderTest` 11 incl. stale-reattach + busy-guard), full gate 152/1335 + CI `50256837378`; API 29 host-code recheck PASS 3/3, fixed-APK ASK-park/`job_output` + **20-minute** PASS, and API 35 instrumented 15/15 + F1/Stop/question/20-minute PASS (`docs/evidence/2026-12-18-api29-hostcode-recheck/`, `2026-12-18-api29-fixed-device-verification/`, `2026-12-18-api35-device-verification/`, defect `2026-12-18-reattach-joboutput-defect/`); **2026-12-21:** overlapping-run guard defect fixed (`6ab7093`, keyed `isRunInFlight`; `AppContainerRunLeaseGuardTest` +2, targeted 8/8 + 1/1, CI `50849389449` SUCCESS, evidence `2026-12-21-release-hardening/`) | Open: post-impl X1 prompt device matrix/fault injection; exact 10-min parked-prompt wait; StrongBox-backed hardware (absent on tested phones). Owner-cancelled exclusions (not PASS): tablet/foldable, spoken TalkBack, real LMK (§4) |
| **B** Persistence / crash consistency | No invented or lost durable facts at crash boundaries | **PARTIAL (improved 2026-12-16)** | Commit-gated invalidation, bounded deferred replay, head-only removal, atomic buffer lifecycle, exact guarded writes; `FinalClosureRegressionTest`, `FoundationClosureTest`; R37 answer-post seam device-run; **durable cancel lifecycle added:** `CANCELLING` written before cancel POST, confirmed-idle → `COMPLETED cancel_*`, unconfirmed → `UNKNOWN` detail, expiry cancel uses option-(c) probe + durable writes; `ExecutionTerminalPersistenceTest` 4 new Room-backed cases + CANCELLING progress/recovery pins; **2026-12-17 host crash-point harness added:** `SendCrashPointHarnessTest` 4 (intent→UNSENT/no POST, sent-mark→AMBIGUOUS, accepted-POST pre-ACK→AMBIGUOUS one POST, ACK pre-stream→UNKNOWN one POST) + `CancelCrashPointHarnessTest` 2 (unacked cancel/POST before confirmed outcome→CANCELLING→UNKNOWN, one POST); device injection deferred | Device crash-point cell for pre-ACK / pre-cancel-ack NOT PERFORMED (device deferred); no durable history probe for `SENT_UNCONFIRMED` (fail-closed AMBIGUOUS retained); `RecordingExecutionDao` tests still supplement Room |
| **C** Security | Secrets masked; no unsafe POST replay; key handling unchanged | **PARTIAL (host egress + API 29/35 Keystore + API 35 cross-UID 407 PASS; StrongBox-backed hardware absent)** | `FinalClosureRegressionTest` logcat redaction, POST `retryOnConnectionFailure=false`; `DiagnosticsRecorderRedactionTest`; secret scan PASS; `EngineProxyConnectTest` (auth before DNS, token lifecycle, limits); destination special-use table + IPv6 ULA/documentation/Teredo/6to4/NAT64 refusals pinned by `DestinationPolicyTest` (2026-12-16); device `SecureKeyStoreInstrumentedTest` 3/3 on API 29 (archived manifest) and **3/3 on API 35** (`2026-12-18-api35-device-verification/`, `master key created strongbox=false api=35`); **API 35 shell UID CONNECT → `407 Proxy Authentication Required`** with auth-path turns succeeding (`CONNECT opencode.ai:443 ok`) | **StrongBox-backed hardware still unverified**: API 35 device advertises no `android.hardware.strongbox_keystore`; the old 2026-12-09 API 35 instrumented logs remain absent/UNVERIFIED, replaced by the archived 2026-12-18 15/15 run on standard Keystore. Tunnel slots are acquired before auth (unauthenticated peers can occupy them up to the 10 s handshake budget; accepted residual) |
| **D** Regression | Full gate green; mutation evidence; V2-15 suites intact | **PASS (host gate); manual mutation evidence broadened (6 new guards, 2026-12-21)** | 132/1192 green twice (initial and post-restoration); latest **152/1337** (2026-12-21 fix `6ab7093`: +2 overlapping-run guard tests, targeted 8/8 + 1/1 PASS, full CI `50849389449` SUCCESS - gate 4m48s; prior 152/1335 on 2026-12-18: `job_output` → `LONG_SHELL` + stale-reattach coordinator fix, +4 tests over 1331/+48 over baseline 143/1287; full gate 17m38s, 95 tasks, `c9c6d13`, CI `50256837378`; prior 2026-12-17 host-code pass +7 suites/+29 tests; 145/1302 reattach fix +5 tests; 145/1297 master hardening; 143/1287 audit; 140/1274 before it; 140/1265 option-(c); 140/1260 device fix; 140/1258 quarantine correction; 139/1248 P1-P4 pass; 1194 handoff-removal rerun, 1195 epoch pin); 3 historical manual mutation probes + **6 new-guard manual probes 2026-12-21** (`docs/evidence/2026-12-21-mutation-probes/`, 46 tests / 7 intentional failures, all 6 guards detected); V2-15 suites included unchanged | Manual probes now cover 3 historical + 6 new guards (job_output policy, busy-coordinator guard, read-back confirmation, IPv6 ULA policy, cancel-confirmed reason, 10-min prompt ceiling); still manual and not exhaustive across every guard/test |
| **E** Android device validation | Matrix row by row on supported hardware | **PARTIAL - API 29 + API 33 + API 35 rows PASS; open: StrongBox-backed hardware, exact 10-min park, device fault injection, API 35 R17 current-code recheck; tablet/TalkBack/LMK owner-cancelled** | API 29 device (`bbf8ca69`), 2026-12-05: 6 instrumented classes / **15 tests / 0 failures** (`docs/archive/v2/device-evidence-2026-12-05/MANIFEST.md`); **2026-12-17 current build (`21eda1b`, APK 103,817,160 / sha256 `EA4FAEE7…C779C3`):** real-engine navigation continuity **PASS** (12s bash run, Code→Chat→Settings→Projects→reopen→Code, 1 declare, 0 cancel/clear, `nav-proof.txt=NAV_DONE`, `docs/evidence/2026-12-17-device-nav-continuity/`) and current-build Stop re-check **PASS** (`CANCELLED (cancel_confirmed_idle)` ~412 ms, `confirmed=true`, `late.txt` absent, `docs/evidence/2026-12-17-device-cancel-recheck/`); **130 s navigation run:** pre-fix **defect found** (`UNKNOWN/recovery:replay_stale` from `adapter.close` on return) → fixed APK (sha256 `0DF5DA56…2918D`) **PASS** (`COMPLETED/confirmed_completion`, 0 invalidation/close, `LONG_NAV_DONE2`, plus 60s/120s busy probes uncancelled; `docs/evidence/2026-12-17-device-nav-long-run/`); **correction 2026-12-16:** earlier text here claimed API 35 instrumented **6 classes / 15 tests** with logs under `docs/archive/evidence/2026-12-09-r17-api35/instrumented/`, but that directory is absent from the archive — that claim is **UNVERIFIED** until re-run/archived; API 35 R17 background matrix (2026-12-09) and API 29+35 P2 cancellation lifecycle (2026-12-15, `docs/evidence/2026-12-15-p2-cancel-device/`) remain evidenced; six-cell recovery matrix C1–C6 attempted, all kills produced visible unknown/lost outcomes with no duplicate tool or answer; font 1.3×/2.0× and phone landscape PASS; post-FGS R17 (2026-12-08): screen-off, HOME, Doze and `am kill` **PASS**, force-stop control died - `docs/archive/evidence/2026-12-08-r17/`; API 29 cancel-fault seam + post-fix row-2 re-check PASS (2026-12-15/16) | API 35 R17 background survival + API 34 `specialUse` enforcement measured 2026-12-09 (`docs/archive/evidence/2026-12-09-r17-api35/`, not repeated on this build); **owner-cancelled exclusions 2026-12-18 (not PASS): tablet/foldable, spoken TalkBack, real LMK (§4);** **API 35 RTL PASS** under per-app Arabic locale (`ldrtl` mirrored layout, restored; `docs/evidence/2026-12-18-api35-rtl-verification/`; API 29 ROM still blocks RTL); **2026-12-18 API 35 instrumented 15/15 archived** (old 2026-12-09 logs remain UNVERIFIED) | Remaining: API 35 R17 current-code recheck not repeated; StrongBox-backed hardware unavailable (`strongbox=false`, no feature); exact 10-min parked-prompt ceiling; device lost-ack/pre-ACK/cancel-ack fault injection |
| **F** CI / release readiness | Engine-inclusive CI or accepted equivalent; branch run; Gate 7 authorized | **PARTIAL (CI + required check PASS; Gate 7 owner-deferred)** | The workflow fetches the pinned engine (v0.100.0; tarball verified against Charm's SIGNED checksums.txt, AArch64-PIE checked) and asserts the APK contains `lib/arm64-v8a/libcrush.so` with sha256 `326206a5...97b78e`. Main runs `48368598266` and `49295170100` succeeded. Branch push `096a866` run `49853546722` succeeded (4m0s); implementation commit `21eda1b` run `49874162011` SUCCESS; **post-fix implementation commit `b4c56ba` run `50065036187` SUCCESS**, **host-code implementation commit `e4040c8` run `50109612316` SUCCESS**, **`job_output` classification commit `d7c9142` run `50207687030` SUCCESS**, **coordinator fix commit `8855785` run `50251876509` SUCCESS**, and **final `c9c6d13` run `50256837378` SUCCESS** with fetch, four-task gate, engine-inclusive APK verify and provenance. **2026-12-21 fix `6ab7093` run `50849389449` SUCCESS** (gate 4m48s; engine-inclusive APK 102,867,470 bytes sha256 `40b0367a...c343`; targeted local 8/8 + 1/1). **Branch protection configured + read-back verified:** `v2-16-planning-baseline` is `protected=true`, required status check context **`gate`**, strict, `enforce_admins=false`; actual check-run name is `gate` | Gate 7 (signing/listing/submission) remains owner-deferred; `main` protection left unchanged per do-not-modify-main; runtime behavior remains the device gate (x86_64 runners cannot exec arm64 engine) |
| **G** Documentation integrity | Claims match evidence; no history rewritten | **PASS** | Dated addenda, traceability register, closure report, this matrix; all 132 XMLs archived | Historical reports preserved as written |

## 3. Mutation probes (Gate D)

Each probe mutated one production guard, ran only its pinned test class, observed
the failure, restored the file byte-for-byte (SHA-256 match), and left the
restoration to be re-proven by the full gate.

| Probe | Guard | Mutation | Pinned test | Observed |
|---|---|---|---|---|
| 1 | `EvidenceInvalidation.shouldClearEvidence` | always return `true` | `FinalClosureRegressionTest.evidence is cleared only when invalidation was durably committed` | **FAILED** at `assertFalse(shouldClearEvidence(false))` (line 20) |
| 2 | `ConfirmedEventBuffer.remove` | remove any matching event, not only the head | `FoundationClosureTest.removal is head only and preserves later evidence` | **FAILED**: `expected:<2> but was:<1>` |
| 3 | `ExecutionController.onConfirmedEvent` | unresolvable explicit ID falls back to a unique run-ID match | `FoundationClosureTest.explicit execution id that does not resolve is rejected not run-id fallback` | **FAILED** as designed |

Failure XMLs are archived as `mutation-probe-1-FAILURE.xml`,
`mutation-probe-2-FAILURE.xml`, `mutation-probe-3-FAILURE.xml`. After probe 3 the
restored source was recompiled and the whole four-task gate rerun green
(`final-gate-run-postrestore.txt`), which is the restoration proof. The mutated
source was never committed, pushed or left in the worktree. The `AppContainer`
failed-write → deferred-retry chain still has **no injection seam**, so its
integration remains SOURCE-VERIFIED; probe 1 proves the pure decision rule, not
that integration.

## 4. Hard blockers

- **Gate E (device):** the API 29 instrumented rows are now PASS (2026-12-05),
  and the API 35 instrumented pass plus the R17 API 30+/33 matrix are measured
  (2026-12-09). The P2 cancellation lifecycle was device-run on API 29 **and**
  API 35 on 2026-12-15. The remaining device rows are blocked for environment
  reasons, not skipped for convenience — see the subsection below.
- **Gate F (CI/release):** engine-inclusive CI is implemented and green on
  `main` (run `48368598266` @ `638a25f8`; latest handoff-removal runs
  `49012805327` and `49013090338` SUCCEEDED). The workflow fetches the pinned
  v0.100.0 engine, verifies Charm's signed checksums and asserts the APK blob
  hash. Gate 7 (signing, packaging, store listing, submission, rollout) remains
  deferred by V2-A15; no other residue.
- **Gates A/B (owner decisions):** D1 was decided by the owner on 2026-12-08:
  hybrid (c), a `specialUse` foreground service only while a run is active
  (`docs/background-execution.md`). Play `specialUse` review remains open.
  D2 concurrency envelope, D3/X1 prompt identity, D4 long-run clock and D5
  storage policy remain owner decisions. The A3 provenance policy remains unimplemented by design
  (`prompt_ref` stays NULL).
- **R37:** the debug-only fault bridge is implemented (`FaultBridgeActivity` +
  `FaultHooks`, `tools/r37-fault.ps1`); allowlist/one-shot behavior is
  JVM-tested. The device answer-post run is complete (2026-12-08): question and
  permission answers each added exactly one `unknown` record, no duplicates.
- **R17 (background, measured 2026-12-08/09):** on **API 29** screen-off, HOME,
  forced Doze and `am kill` all preserved the app, FGS and engine; force-stop
  killed everything. Re-measured on **API 33** (Galaxy S10 Lite, `RF8N11X2BCH`):
  the same four cases PASS, force-stop dies as expected, the API 31
  background-start rule allows the start from a visible app
  (`code:PROC_STATE_TOP`), and a screen-off case with `POST_NOTIFICATIONS`
  **denied** also PASSes with no notification record at all. **A-G2's API 30+
  row is therefore measured.** Still NOT-PERFORMED: LMK, API 34 type/permission
  enforcement and the API 35 `dataSync` cap. Evidence:
  `docs/archive/evidence/2026-12-08-r17-api33/SUMMARY.md`. This run also found and fixed
  one product defect (first-run notification race on API 33) and three harness
  defects that had made every API 33 case read NOT-PERFORMED.

### Why the remaining/cancelled device rows are not performed (2026-12-15; owner cancellations 2026-12-18)

These are blocked by environment or by owner decision, not skipped for
convenience. **Owner-cancelled exclusions are NOT mitigated and NOT PASS; they
stay recorded as accepted unverified residuals and no longer count as open
partial rows.** Each reason is specific:

| Row | Why it is not performed |
|---|---|
| Tablet / foldable layout | **CANCELLED by owner (2026-12-18)** — **no tablet hardware**; the project does not accept emulator results for hardware rows. The extended rail was only simulated (`wm size 1600x1000` + `wm density 240`) and is recorded as simulated, never a hardware pass. |
| Spoken TalkBack | **CANCELLED by owner (2026-12-18)** — focus traversal, labels and both nav layouts were verified (2026-11-25); TalkBack's speech is **audio-only** and this harness has no audio-capture/transcript path. |
| RTL (API 29 note) | **CLOSED by API 35 PASS 2026-12-18** `docs/evidence/2026-12-18-api35-rtl-verification/`: per-app Arabic locale gave `ldrtl` mirrored layout (header, input, bottom navigation, Settings), then restored to `ldltr`. The API 29 ROM still ignores `debug.force_rtl` and has no `am start --locale`; no API 29 RTL claim is made. |
| Real LMK | **CANCELLED permanently by owner (2026-12-18) — NOT PERFORMED** — no safe/deterministic trigger on a retail device; see [Why real LMK is cancelled/not performed](#why-real-lmk-will-not-be-performed-decision-2026-12-18). `am kill`, Doze, screen-off and force-stop are different signals (all measured). The documented `oom_score_adj` gap remains the LMK-specific residual, explicitly not claimed as a pass. |
| API 33 cancellation lifecycle | **Closed 2026-12-17:** API 33 device cancellation/PASS recorded in `docs/evidence/2026-12-17-api33-device-verification/` (75 s nav, Stop, question). Kept here as history. |

**Owner-cancelled exclusions (2026-12-18):** tablet/foldable, spoken TalkBack,
and real LMK. They are excluded from the open partial list but remain documented
unverified residuals — never reported as PASS.

### Why real LMK will not be performed (decision 2026-12-18)

**Decision: real Low Memory Killer (LMK) is permanently `NOT-PERFORMED` and
owner-cancelled for this project on user-owned retail phones.** It is not
skipped for convenience and must never be recorded as `PASS`; the residual risk
is recorded and excluded from open partial counts.

1. **No safe, deterministic adb trigger.** Android's LMK is driven by
   kernel/`lmkd` memory-pressure heuristics and OEM policy (MIUI/HyperOS here),
   not by a controllable test command. `am kill` only kills background apps
   (and does not kill a foreground-service-protected process), while Doze,
   screen-off, `am force-stop` and the debug bridge's `kill_engine`/
   `crash_app` are different signals. Forcing real LMK would require exhausting
   most of the phone's RAM or root/cgroup tricks that do not exist on this
   user build.
2. **It endangers the whole device.** Driving memory pressure to LMK thresholds
   can kill System UI, the launcher, the test runner/adb, VPN/proxy services or
   other apps; trigger thermal throttling or a reboot; and lose unrelated user
   data or evidence. Thresholds and kill order are vendor-dependent, so the
   result is not reproducible.
3. **The measured `oom_score_adj` gap makes partial death likely.** On the
   devices measured so far the engine child is *less* killable than the app
   process:
   - API 29: app `200`, engine `100`
   - API 33: app `200` or `50`, engine `0`

   A real LMK event can therefore kill the app/UI while leaving the engine
   child alive as an orphan, or kill one side at a different pressure point,
   producing ambiguous lease/cancel/notification state — exactly the kind of
   silent partial death a test must control, not guess. `am kill` cannot
   reproduce this because the foreground service protects the process.
4. **The outcome cannot be attributed to app code.** Under random pressure a
   kill could land before the run, during the handshake, mid-tool or after
   completion. A failure would not distinguish our recovery logic from the
   kernel, HyperOS or the harness.

**What is performed instead:** deterministic proxies — `am kill` with an active
foreground service, screen-off, HOME, forced Doze, force-stop control, the
debug-only `kill_engine`/`crash_app` faults, and the host crash-point harnesses.
Closing the LMK residual cleanly requires dedicated lab/rooted hardware with
controlled cgroup memory limits or vendor-supported memory-pressure tooling,
not pressure abuse on the connected retail phone. Evidence and harness limits:
`docs/archive/evidence/2026-12-09-r17-api35/SUMMARY.md`,
`tools/r17-background.ps1`, and the R17/P4 rows above.

## 5. Verdict

The executable gate is green (latest **152 suites / 1337 tests**, 2026-12-21:
+2 tests for the overlapping-run in-flight guard fix `6ab7093`, targeted 8/8 +
1/1, CI run **`50849389449` SUCCESS on `6ab7093`**; prior **152 suites / 1335
tests / 0 failures / 0 errors / 0 skipped** on 2026-12-18: `job_output` →
`LONG_SHELL` (`d7c9142`) + stale-reattach coordinator fix (`8855785`) + test-only
await budget `c9c6d13`, full gate `BUILD SUCCESSFUL in 17m 38s`, CI run
**`50256837378` SUCCESS on `c9c6d13`**; previous 152/1331 on `e4040c8` CI `50109612316`; 145/1302
reattach fix CI `50065036187` @ `b4c56ba`; 145/1297 master pass CI
`49874162011`; 143/1287 audit; 140/1274, 140/1265, 140/1260, 140/1258,
139/1248 history retained), the security pre-flight passes, the regression
gate has manual mutation evidence for three historical central guards plus six new guards (2026-12-21: 46 tests / 7 intentional failures, all detected), the API 29 and API 35
instrumented suites are green (15/15 each; API 35 logs archived 2026-12-18),
and all six recovery cells were exercised with visible unknown/lost outcomes
and no duplicate tool or answer. Device verification on 2026-12-18 additionally
passed the API 29 host-code recheck 3/3; on the fixed coordinator APK, the API
29 ASK-park/`job_output` row and a real 20-minute task (20 busy probes incl.
the old 600 s boundary, live navigation, durable
`COMPLETED/confirmed_completion`); and on API 35 (same APK): instrumented
15/15, F1 ASK-park/`job_output` + navigation, Stop, question answer, the real
20-minute task, cross-UID 407, standard Android Keystore 3/3 and **RTL PASS**
(per-app Arabic locale, mirrored layout restored to LTR;
`docs/evidence/2026-12-18-api35-rtl-verification/`). The foundation programme
is **not accepted**: remaining open Gate E items are StrongBox-backed hardware (this API 35 phone advertises no StrongBox feature;
standard API 30+ Keystore passed), the exact 10-minute parked-prompt ceiling,
device lost-ack/pre-ACK/cancel-ack fault injection and the API 35 R17 current-code recheck (2026-12-09 measurement
retained); Gate 7 is deferred. Owner-cancelled exclusions (2026-12-18, not
PASS): **tablet/foldable, spoken TalkBack, real LMK**. Engine-inclusive CI is
implemented and green (runs on `main` and every branch code commit), and the
remaining device rows and exact commands are in
`docs/archive/v2/DEVICE-VALIDATION-RUNBOOK.md`.

**Release-readiness disposition (2026-12-21):** see
`docs/v2-16-release-readiness-2026-12-21.md` - no known A. Release blocker
remains after the `6ab7093` fix; remaining items are classified B/C/D and the
recommendation is **Ready with documented limitations**, with Gate 7 required
before signed distribution.

## 6. P1–P4 corrective acceptance (reassessed 2026-12-14)

Scope: the corrective pass landed on `main` as `0290844` (CI run `49295170100`
green) plus the 2026-12-14 quarantine-bound correction. "Accepted (host)" means
the code-level gate for that area is met on the host suite; it promotes nothing
to DEVICE-VERIFIED and does not close Gate E.

What changed on 2026-12-14: the committed P2 quarantine bound evicted the oldest
entry past 32 unresolved cancellations, so a session with an unconfirmed stop
could become reusable while its run might still be alive. The bound now retires
entries only on proof (generation change, confirmed stop, or a `run_complete`
for that exact run), counts only live entries per instance, and on exceeding 32
escalates that instance to a fail-closed overflow gate (`acquire` refuses,
every session on the instance is untrusted) that clears on the next engine
generation. A late `run_complete` after an `UNKNOWN` settle releases the
quarantine without rewriting the reported outcome. Details and evidence pointers:
`docs/evidence/2026-12-13-foundation-hardening/IMPLEMENTATION-REPORT.md` §9 and
`docs/evidence/GATE-REPORT.md` ("quarantine bound" addendum).

| Area | Requirement | Status | Host evidence | Still unverified (device) |
|---|---|---|---|---|
| P1 engine generation isolation | One clock per engine instance; restarting A invalidates only A's ids | **ACCEPTED (host)** | `EngineRunGeneration`; `WorkspaceGenerationIsolationTest` 6; no process-global generation counter remains | project switch during a live turn |
| P2 run-lease lifecycle | Container owns the lease and the server-side cancel; unknown outcomes fail closed and quarantine the session; no live entry ever evicted; a cancel 2xx is accepted, not proof | **ACCEPTED (host); device-verified on API 29 + API 35 (2026-12-15)** | `RunLeaseRegistryTest` 31 (incl. 33-cancel overflow, boundary at 32, race with engine replacement, late-completion release, stopped-unwind keeps the lease, accepted-but-busy → UNKNOWN, busy-then-idle → CANCELLED, throwing probe → not proof, failed POST never probes, `run_complete` during the confirm budget wins); `AppContainerRunLeaseGuardTest` 6; `FaultHooksTest` 12; device (both API levels): one cancel POST → `CANCELLED` in 71 ms / 82 ms, 0 duplicate POSTs across a ViewModel recreation; after option (c), API 29 tool-run Stop → `CANCELLED (cancel_confirmed_idle)` (probe path, 72 ms) and Chat Stop → `CANCELLED (run_complete)` (81 ms); **fault seam on API 29**: hung POST → 15.0 s → `CANCELLATION_UNKNOWN (cancel_timeout)`; `arm_cancel_fail` → UNKNOWN in 19 ms; cross-project switch during CANCELLING deferred then replayed after release; `CLEAR_TASK` recreation during CANCELLING adopted the lease state | API 33 cancellation lifecycle; seam rows not yet run on API 35; `cancel_accepted_but_busy` as a *final* outcome host-pinned (on device `RUN_COMPLETE` settled first); post-fix row-2 UI re-check PASS 2026-12-16 (notice "Stop requested. The agent may still be finishing.") |
| P3 immutable run identity | Identity frozen once before POST; events, cancel, history and recovery validate it | **ACCEPTED (host)** | `RunIdentityValidationTest` 11; `RunHandleTest` 16; `RunDeclarationLifecycleTest` | late/foreign frames against a live engine on hardware |
| P4 cancellation-aware recovery | A cancelled caller never persists an outcome; genuine gaps stay fail-closed `UNKNOWN` | **ACCEPTED (host); post-mortem path device-verified (API 29 + API 35)** | `ExecutionCancellationTest` 10; `ProcessDeathRecoveryTest` 3 (post-mortem stop stays `UNKNOWN`, stable across a second death; evidence decides `COMPLETED` vs `LOST`); device: `A2 reconcile … unknown=14` (API 29) and `rows=2 unknown=2` (API 35), `lost=0 completed=0 failed=0` | process death during an unresolved cancellation with a client-side cancel in flight (the in-memory UNKNOWN window is sub-100 ms on a healthy engine and has no device injection seam) |

Residual limits stated honestly: the overflow path is a backstop proven at the
registry boundary (it needs 33 unresolved stops on one engine generation);
instrumented tests were compiled, not executed, in this pass; CI is host-only
because the x86_64 runner cannot execute the arm64 engine. The 2026-12-14
quarantine-bound correction gated at **140 suites / 1258 tests / 0 failures**
(2026-12-14); the 2026-12-15 device run then found and fixed the Stop/unwind
ordering defect (it released the RUNNING lease before the cancel POST), gating at
**140 suites / 1260 tests / 0 failures** with an **engine-inclusive** debug APK
and passing real Stop, post-mortem reconcile and ViewModel-recreation on **API 29
and API 35**. The cancel-contract question was then resolved with option (c)
(approved 2026-12-15): a 2xx only means accepted, and the registry confirms the
per-session `is_busy == false` inside a 5 s budget before reporting CANCELLED,
otherwise UNKNOWN + quarantine — host gate **140 suites / 1265 tests / 0
failures**, device re-check on API 29 showed the probe path (`cancel_confirmed_idle`)
and the `run_complete` path. The debug-only cancel fault seam (same day) then
device-verified the hung-POST/timeout, cancel-fail, cross-project-switch and
recreation-inside-CANCELLING rows on API 29 and exposed two stop-path defects
(fixed; `FaultHooksTest` 12, `RunLeaseRegistryTest` 31) — gate **140 suites /
1274 tests / 0 failures**. Gate E therefore stays **PARTIAL** — API 33,
tablet/TalkBack and LMK remain open; the seam has not been run on API 35.
