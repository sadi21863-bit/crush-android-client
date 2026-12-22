# Evidence gate report

**Consolidated 2026-12-13 at HEAD `5209188`; updated 2026-12-14 at `main`
`0290844`; updated 2026-12-16 with the V2.16 audit pass (D7 execution
ownership, durable cancellation, destination policy; see
[`2026-12-16-v216-audit/REPORT.md`](2026-12-16-v216-audit/REPORT.md)); updated
2026-12-17 with the master hardening pass (A3/D3/D4 decisions, Chat-tab switch,
branch protection, gate 145/1297; see
[`2026-12-16-v216-master-hardening/REPORT.md`](2026-12-16-v216-master-hardening/REPORT.md))
and the API 29 device validation rows (real-engine navigation continuity +
current-build Stop/cancellation; see
[`2026-12-17-device-nav-continuity/`](2026-12-17-device-nav-continuity/) and
[`2026-12-17-device-cancel-recheck/`](2026-12-17-device-cancel-recheck/));
a 130 s navigation run then found and fixed a deferred-revocation/reattach
invalidation defect ([`2026-12-17-device-nav-long-run/`](2026-12-17-device-nav-long-run/); implementation
of the fix is commit `b4c56ba`, CI run `50065036187` SUCCESS); updated again
2026-12-17 with the **host-code hardening pass** (A3 read-back/ambiguous
answer, D4 fake-clock loop tests, A4 snapshot/send split, host crash-point
harness; see
[`2026-12-17-host-code-hardening/REPORT.md`](2026-12-17-host-code-hardening/REPORT.md)),
followed by **API 33 device verification** on the same APK (Samsung SM-G770F
`RF8N11X2BCH`; 75 s navigation + Stop/cancellation + question answer; see
[`2026-12-17-api33-device-verification/SUMMARY.md`](2026-12-17-api33-device-verification/SUMMARY.md)).**
Updated 2026-12-18 with API 29 host-code recheck 3/3
([`2026-12-18-api29-hostcode-recheck/`](2026-12-18-api29-hostcode-recheck/)),
the ASK-park/`job_output` coordinator defect + fix
([`2026-12-18-reattach-joboutput-defect/`](2026-12-18-reattach-joboutput-defect/))
and fixed-APK verification of that row plus the real **20-minute task**
([`2026-12-18-api29-fixed-device-verification/`](2026-12-18-api29-fixed-device-verification/)).
Also on 2026-12-18: **API 35 full verification** — instrumented 15/15 PASS (archived
log), F1 ASK-park/`job_output` + navigation, Stop, question answer, real
20-minute task, cross-UID 407, standard Keystore 3/3
([`2026-12-18-api35-device-verification/`](2026-12-18-api35-device-verification/)),
and **RTL PASS** under per-app Arabic locale (`ldrtl` mirrored layout,
restored; archived 2026-12-21 at
[`2026-12-18-api35-rtl-verification/`](2026-12-18-api35-rtl-verification/));
On 2026-12-21, **manual guard mutation probes** detected all six temporary
guard breaks (46 tests, 7 intentional failures; sources reverted;
[`2026-12-21-mutation-probes/`](2026-12-21-mutation-probes/));
updated 2026-12-21 with the **release-readiness audit and multi-instance ownership guard fix**
([`2026-12-21-release-hardening/`](2026-12-21-release-hardening/); report:
[`v2-16-release-readiness-2026-12-21.md`](../v2-16-release-readiness-2026-12-21.md));
**real LMK owner-cancelled permanently (NOT-PERFORMED; rationale below)**;
tablet/foldable and spoken TalkBack also owner-cancelled (unverified
exclusions, never PASS). **Updated 2026-12-22 for PR merge-readiness:** the
authoritative host count on main is reconciled to **152 suites / 1,337 tests**
(2026-12-18 count 1,335 + 2 regression tests added in `6ab7093`); the
mutation-probe full log (`2026-12-21-mutation-probes/logs/mutation-probes.log`)
is tracked. Updated 2026-12-22 with the **Core/Chat/Code boundary
refactor** on branch `chatviewmodel-split` (feature-owned Chat/Code ports,
`feature.code` Projects/Review, hoisted CORE binding/shared types,
`ArchitectureBoundaryTest`; full JVM **157 suites / 1,358 tests / 0 failures /
0 errors / 0 skipped**, lint 0 errors / 1 pre-existing warning, **no device
run**; see
[`2026-12-22-architecture-boundaries/SUMMARY.md`](2026-12-22-architecture-boundaries/SUMMARY.md)
and `docs/architecture/`). **Updated 2026-12-22 for baseline sync:** `main` @
`e2d7354` (V2.16 completion incl. `6ab7093`) merged into `chatviewmodel-split`
at `2bd7574` (only conflict: this file, both sides kept); the 28 pre-existing
branch commits are preserved; V2.16 keyed in-flight guards verified present;
post-sync full four-task CI gate (`testDebugUnitTest`, `assembleDebug`,
`assembleDebugAndroidTest`, `lintRelease`) **BUILD SUCCESSFUL in 1h 56m 54s**,
**157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**, lintRelease
0 errors / 1 pre-existing warning, engine-inclusive debug APK; **no device run
for the sync**; see
[`2026-12-22-baseline-sync/SUMMARY.md`](2026-12-22-baseline-sync/SUMMARY.md).
This is the one readable index for the dated evidence under
`docs/evidence/`. Raw captures stay intact; older sets were moved to
[`docs/archive/evidence/`](../archive/evidence/) so the live folder means
"current generation evidence", not "everything ever captured".

> **2026-12-14 note.** The foundation-hardening corrective pass that was
> recorded here as uncommitted landed on `main` as `0290844` (CI run
> `49295170100`, all steps green), and a follow-up review of that commit found
> one defect in the P2 quarantine bound — fixed and re-gated on 2026-12-14, see
> [the correction section](#decision-addendum--quarantine-bound-2026-12-14).
> The 2026-12-13 rows below keep their original wording where they describe
> that date's state.
>
> **2026-12-15 device run.** The cancellation lifecycle was exercised on the
> API 29 device (`bbf8ca69`) and the **API 35** device (`EYA6CIDQORSSN7HQ`) for
> the first time. It found a real P2 ordering defect (Stop released the lease
> before the cancel was posted) — fixed, and the fixed build passed on both
> devices. One engine-contract question remains open (a cancel 2xx does not
> prove the run stopped). Evidence:
> [`2026-12-15-p2-cancel-device/`](2026-12-15-p2-cancel-device/).

Two sets stayed in place because current docs refer to them as the latest
evidence:

- [`2026-12-12-handoff-removal/`](2026-12-12-handoff-removal/) — the newest
  database migration proof, cited by `FOUNDATION-GATE-MATRIX.md`.
- [`2026-12-13-p4-failure-matrix/`](2026-12-13-p4-failure-matrix/) — the newest
  live-turn failure matrix, cited by the project state notes.

Everything else is archived, with its original internal layout unchanged.

## Authoritative current test counts

| Gate | Current count | Measured | Evidence |
|---|---|---|---|
| Host JVM/Robolectric | **152 suites / 1,337 tests / 0 failures / 0 errors / 0 skipped** | 2026-12-21 fix `6ab7093`: +2 regression tests in `AppContainerRunLeaseGuardTest` (6 → 8) over the 2026-12-18 gate (152 suites / 1,335 tests on `c9c6d13`: `job_output` → `LONG_SHELL` (`d7c9142`), coordinator fix (`8855785`), test-only await budget (`c9c6d13`)); source `@Test` census at `b5fa3a3` = 1,337 methods / 152 test classes | CI run `50849389449` SUCCESS on `6ab7093` (gate 4m48s; Gradle 4m16s; engine-inclusive APK 102,867,470 bytes sha256 `40b0367a...c343`; per-test XML not uploaded on success); prior per-XML census after `gate-reattachfix2-2026-12-18.log` (`BUILD SUCCESSFUL in 17m 38s`, 95 tasks) at [`2026-12-18-reattach-joboutput-defect/logs/gate-reattachfix2-census-2026-12-18.txt`](2026-12-18-reattach-joboutput-defect/logs/gate-reattachfix2-census-2026-12-18.txt) (1,335); new targeted XML [`2026-12-21-release-hardening/xml/TEST-com.crush.mobile.di.AppContainerRunLeaseGuardTest.xml`](2026-12-21-release-hardening/xml/TEST-com.crush.mobile.di.AppContainerRunLeaseGuardTest.xml) (8 tests); prior CI runs `50207687030` @ `d7c9142`, `50251876509` @ `8855785`, **`50256837378` @ `c9c6d13` SUCCESS**; API 29 device verification on fixed APK PASS (F1 ASK-park/`job_output` + 20-minute task) |
| Host JVM/Robolectric — branch `chatviewmodel-split` (boundary refactor, synced with `main` @ `e2d7354`) | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped** | 2026-12-22; +4 split suites / +16 tests carried on the branch, +2 `6ab7093` keyed-guard tests from merged main, +1 `ArchitectureBoundaryTest` suite / +5 tests; sync merge `2bd7574` changed docs/evidence only | Post-sync four-task gate `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`: `BUILD SUCCESSFUL in 1h 56m 54s` (95 tasks), lintRelease 0 errors / 1 pre-existing warning, engine-inclusive debug APK 130,558,488 bytes sha256 `2ec5c0fc…77fcd`; logs [`2026-12-22-baseline-sync/gate-baseline-sync-2026-12-22.log`](2026-12-22-baseline-sync/gate-baseline-sync-2026-12-22.log), census [`2026-12-22-baseline-sync/gate-baseline-sync-census-2026-12-22.txt`](2026-12-22-baseline-sync/gate-baseline-sync-census-2026-12-22.txt); prior pre-sync gate [`2026-12-22-architecture-boundaries/gate-arch-2026-12-22.log`](2026-12-22-architecture-boundaries/gate-arch-2026-12-22.log); **no device run for this branch refactor/sync** |
| Android device (cancel lifecycle) | **3 scenarios PASS on API 29 and API 35** (real Stop, post-mortem reconcile, VM recreation) | 2026-12-15, `bbf8ca69` + `EYA6CIDQORSSN7HQ` | [`2026-12-15-p2-cancel-device/SUMMARY.md`](2026-12-15-p2-cancel-device/SUMMARY.md) |
| Android device (real-engine nav + current-build Stop) | **API 29 PASS** on current-code APK from `21eda1b` (rerun on `bbf8ca69`, 2026-12-17) | 2026-12-17, `bbf8ca69` | [`2026-12-17-device-nav-continuity/SUMMARY.md`](2026-12-17-device-nav-continuity/SUMMARY.md), [`2026-12-17-device-cancel-recheck/SUMMARY.md`](2026-12-17-device-cancel-recheck/SUMMARY.md) |
| Android device (130 s nav — defect found + post-fix PASS) | **API 29: pre-fix `UNKNOWN/recovery:replay_stale`; post-fix `COMPLETED/confirmed_completion`** | 2026-12-17, `bbf8ca69`; fixed APK sha256 `0DF5DA56…2918D` | [`2026-12-17-device-nav-long-run/pre-fix/SUMMARY.md`](2026-12-17-device-nav-long-run/pre-fix/SUMMARY.md), [`post-fix/SUMMARY.md`](2026-12-17-device-nav-long-run/post-fix/SUMMARY.md) |
| Android device (API 33 — host-code APK) | **API 33 PASS 3/3** on Samsung SM-G770F `RF8N11X2BCH` (Android 13): 75 s run + navigation → `COMPLETED/confirmed_completion`; Stop → `CANCELLED (run_complete)` + `COMPLETED/confirmed_cancelled`, late file absent; yes/no question answer → `COMPLETED/confirmed_completion` with `prompt_ref` saved | 2026-12-17, APK 104,119,160 bytes sha256 `2B1962…323E8` from `e4040c8`, installed `-r` data/key preserved; ASK mode | [`2026-12-17-api33-device-verification/SUMMARY.md`](2026-12-17-api33-device-verification/SUMMARY.md) |
| Android instrumented | **6 classes / 15 tests / 0 failures** on API 29 (2026-12-05) and API 35 (2026-12-18; `OK (15 tests)`, 128.927 s) | 2026-12-05 and 2026-12-18; old 2026-12-09 API 35 claim remains UNVERIFIED (replaced by the archived 2026-12-18 run) | [`2026-12-18-api35-device-verification/logs/instrumented-api35-run2.log`](2026-12-18-api35-device-verification/logs/instrumented-api35-run2.log), [`archive/v2/device-evidence-2026-12-05/MANIFEST.md`](../archive/v2/device-evidence-2026-12-05/MANIFEST.md) |

How the host count was taken: `@Test` occurrences and `class …Test` declarations
under `app/src/test` were counted in the working tree; the count is identical
to the runner's per-XML `<testsuite tests=…>` sum. The previous recorded census
was 134 suites / 1195 tests at `5209188`; the foundation-hardening pass added
5 suites / 53 tests (P1 generation isolation, P2 run-lease lifecycle, P3
identity validation, P4 cancellation propagation, and the rewritten lease /
handle / keeper pins). The 2026-12-14 quarantine-bound correction added 1 suite /
10 tests: 7 in `RunLeaseRegistryTest` (24 total) and the new
`ProcessDeathRecoveryTest` (3). The 2026-12-15 device-fix correction added 2 more
`RunLeaseRegistryTest` pins (26 total) for the Stop/unwind ordering. The
2026-12-15 option-(c) cancel-confirmation change added 5 tests: 4 in
`RunLeaseRegistryTest` (30 total) and 1 in `AppContainerRunLeaseGuardTest`
(6 total). The 2026-12-15 cancel-fault-seam change added 9 tests: 8 in
`FaultHooksTest` (12 total) and 1 registry precedence pin (31 total). The
2026-12-16 V2.16 audit pass added 3 suites / 13 tests: `DestinationPolicyTest`
(3), `ChatControllerNavigationTest` (1), `AppContainerChatControllerStoreTest`
(1), `ExecutionTerminalPersistenceTest` +4 (15 total), `ChatHistoryReplayTest`
+2 (15 total), `RunHandleTest` +1 (17 total), `RunLeaseRegistryTest` +1 (32
total), plus async-settlement updates in `AppContainerRunLeaseGuardTest` (6).
The 2026-12-16/17 master hardening pass added 2 suites / 10 tests:
`RunWaitPolicyTest` (4), `PromptIdentityTest` (4),
`AppContainerChatControllerStoreTest` 1→2 (production binding switch while a
lease is held), `ExecutionTerminalPersistenceTest` 15→16 (guarded prompt_ref
write) → **145 suites / 1297 tests**; the 2026-12-17 reattach/reclaim fix
added +5 tests in existing suites (`ConnectionRegistryTest` 26→28,
`ExecutionEventAdapterTest` 12→15) → **145 suites / 1302 tests**; the
2026-12-17 host-code hardening pass added 7 suites / 29 tests
(`QuestionReadbackTest` 4, `QuestionAnswerApiTest` 3, `SendBudgetTest` 4,
`ChatViewModelAwaitLoopTest` 6, `SendCrashPointHarnessTest` 4,
`QuestionLostAckHarnessTest` 6, `CancelCrashPointHarnessTest` 2) →
**152 suites / 1331 tests**; the 2026-12-18 fixes added +4 tests
(`RunWaitPolicyTest` +1 `job_output` class, `ChatViewModelAwaitLoopTest` +1
`job_output` fake-clock boundary, `BootstrapOrderTest` +2 stale-reattach/busy
guard) → **152 suites / 1335 tests** (historical 2026-12-18 gate); the
2026-12-21 fix `6ab7093` added 2 regression tests
(`AppContainerRunLeaseGuardTest` 6 → 8) → **152 suites / 1,337 tests**; source
`@Test` census at `b5fa3a3` confirms 1,337 methods / 152 test classes. The full
gate/CI record above supersedes the earlier count. Device verification
2026-12-18: API 29 host-code
recheck 3/3 PASS; ASK-park/`job_output` defect found on `d7c9142` and fixed;
fixed APK PASS for F1 and the real 20-minute task.

Gate caveat for the 2026-12-14 run (kept as history): that fresh worktree had no
`app/src/main/jniLibs/arm64-v8a/libcrush.so`, so its APK was engine-less. The
2026-12-15 gate ran **with** the pinned v0.100.0 engine fetched by
`tools/fetch-crush.ps1` (tarball checksum verified), so its debug APK is
engine-inclusive; `lintRelease` stayed at **0 errors, 1 warning**
(`NotShrinkingResources`, pre-existing).

```powershell
# host tests in the working tree (Windows PowerShell)
Select-String -Path (Get-ChildItem -Recurse app/src/test -Filter *.kt).FullName -Pattern '^\s*@Test' |
  Measure-Object -Line                                                    # 1337
# runner truth: sum testsuite tests= in app/build/test-results/testDebugUnitTest/TEST-*.xml
# instrumented
git grep -h '@Test' HEAD -- app/src/androidTest | Measure-Object -Line   # 15
git grep -h -E '^(abstract |open )?class [A-Za-z0-9_]+Test\b' HEAD -- app/src/androidTest |
  Measure-Object -Line                                                   # 6
```

> Historical counts elsewhere in the docs (716, 850, 1194, …) are commit-dated
> records, not current claims. The two numbers above are the only "current"
> counts; update them here and in `README.md` together.

## Documentation weight vs code (measured at HEAD, before the archive move)

| Group | Files | Text files | Text lines |
|---|---:|---:|---:|
| `docs/` (all) | 1,420 | 934 | 152,185 |
| `docs/` Markdown | 180 | 180 | 35,735 |
| `docs/evidence/` (pre-move) | 156 | 88 | 34,009 |
| `docs/archive/` (pre-move) | 1,253 | 835 | 112,796 |
| Kotlin (all) | 280 | 280 | 58,542 |
| — `app/src/main` | 137 | 137 | 33,305 |
| — `app/src/test` | 130 | 130 | 23,221 |
| — `app/src/androidTest` | 6 | 6 | 909 |

The remainder is 483 PNGs, 2 MP4s and 1 checksum file. In other words:
**Markdown docs
alone are 61% of the Kotlin line count; all docs text is 2.6× the Kotlin line
count.** That is why the raw evidence is being indexed rather than allowed to
keep accumulating at the top level.

Commit shape in the last ~30 days (`git log --since=2026-11-13 --name-only`):

| Measure | Count |
|---|---:|
| All commits | 200 |
| Docs-only commits | 106 (53%) |
| Commits touching `docs/` at all | 183 (91.5%) |
| Commits touching `docs/evidence/` at all | 35 |
| Evidence-only commits | 24 |
| All commits on 2026-12-08 | 36 |
| Docs-only commits on 2026-12-08 | 31 |
| Commits touching evidence on 2026-12-08 | 11 |

The "36 commits on 8 Dec" figure is the total for that day; 31 of the 36 were
docs-only. The repository has 446 commits in total.

## Evidence index

| Set | Date | Key commits | Verdict | Raw evidence |
|---|---|---|---|---|
| R17 background survival, API 29 | 2026-12-08 | `8c5436e` … `aafe94b` (11) | **PASS** screen-off, HOME, Doze and `am kill` (same app/engine pids, FGS foreground); force-stop control died as expected; LMK and API 30+ **NOT PERFORMED** | [`archive/evidence/2026-12-08-r17/`](../archive/evidence/2026-12-08-r17/) |
| R17 background survival, API 33 | 2026-12-08/09 | `7638e8d` … `b7697ce` (7) | **PASS** the same four cases on a second OEM/API level, plus screen-off with `POST_NOTIFICATIONS` denied; force-stop control died; LMK and API 34/35 rules **NOT PERFORMED** | [`archive/evidence/2026-12-08-r17-api33/`](../archive/evidence/2026-12-08-r17-api33/) |
| R17 API 29 regression (fixed harness) | 2026-12-09 | `9caf1ab` | **PASS** screen-off with the corrected `dumpsys`/notification parsing; validates the harness, not a new device claim | [`archive/evidence/2026-12-09-r17-api29-regression/`](../archive/evidence/2026-12-09-r17-api29-regression/) |
| R17 API 35 / API 34 enforcement | 2026-12-09 | `7bc43fd`, `9dbff70`, `81ce9c3` | **PASS** all survival cases, API 34 `specialUse` type enforcement, `POST_NOTIFICATIONS`, and the re-run `am kill`; force-stop control died; LMK **NOT PERFORMED**; instrumented **15/15** | [`archive/evidence/2026-12-09-r17-api35/`](../archive/evidence/2026-12-09-r17-api35/) |
| P1 cross-UID egress bridge | 2026-12-12 | `b922450`, `650e4f1` | **VERIFIED** on hardware: shell UID 2000 gets `407` from the app's proxy; the engine's authenticated `CONNECT` and a real turn complete; token never logged. API 29 only | [`archive/evidence/2026-12-12-p1-crossuid/`](../archive/evidence/2026-12-12-p1-crossuid/) |
| P2 production engine evidence | 2026-12-12 | `bc58cf2` | **WIRED** and fail-closed: recovered rows query the live engine generation/workspace/session; four honesty conditions throw to `UNAVAILABLE` instead of inventing `LOST`; 7 query tests + 10 evidence tests | [`archive/evidence/2026-12-12-p2-production-wiring/`](../archive/evidence/2026-12-12-p2-production-wiring/) |
| P4 agent workloads 1–4 | 2026-12-12 | `c771794`, `f8951ba`, `2070d6a`, `7aca3f9`, `8e76bd5` | **PASS** on device: bug fix; multi-file feature (14/14 checks); from-scratch CLI (16 tests); extended refactor (suite 14→30); interrupted/resumed run reconciled and completed. One recovery defect (sentinel port 1) found and fixed | [`archive/evidence/2026-12-12-p4-workloads/`](../archive/evidence/2026-12-12-p4-workloads/) |
| Compact Code / distinct surfaces UI | 2026-12-12 | `dc3c668`, `e8f228e`, `8e76bd5` | **IMPLEMENTED + device screenshots**: one-line tool rows, bounded expansion, open at latest message, Chat vs Code reasoning styles, direct project open | [`archive/evidence/2026-12-12-ui-compact/`](../archive/evidence/2026-12-12-ui-compact/) |
| Chat→Code handoff removal | 2026-12-12 (evidence 2026-12-13) | `e29db81`, `c3e1c32` | **COMPLETE**: subsystem deleted end-to-end; `ProjectDatabase` v6 on real v5 data (3 projects / 32 executions preserved, `handoffs` absent); gate at that commit **134/1194** | [`2026-12-12-handoff-removal/`](2026-12-12-handoff-removal/) |
| P4 failure matrix (live turns) | 2026-12-13 | `8be0e0c`, `5209188` | **PASS (5/6) + fail-closed (1/6)**: network loss, FGS stop, memory trim, workspace detach and `am kill` all confirmed the same run durably; app death reconciled to `UNKNOWN / evidence_unavailable`. Epoch-starvation defect found and pinned | [`2026-12-13-p4-failure-matrix/`](2026-12-13-p4-failure-matrix/) |
| Foundation hardening P1–P4 (corrective) | 2026-12-13, committed 2026-12-14 | base `5209188`; landed as `0290844` | **GREEN (host)**: per-engine generation clocks (no global counter), run-lease state machine (IDLE/RUNNING/CANCELLING/CANCELLED/CANCELLATION_UNKNOWN), immutable `RunIdentity`, cancellation-aware recovery; **139 suites / 1248 tests / 0 failures**, debug + androidTest APKs, release lint 0 errors; CI run `49295170100` green. Device gate NOT run in this pass. **Quarantine-bound defect found post-commit and fixed 2026-12-14** (see the addendum below) | [`2026-12-13-foundation-hardening/`](2026-12-13-foundation-hardening/) |
| P2 cancellation lifecycle (device) | 2026-12-15 | `3e9e4f3` + the device-fix commit + the option-c commit (branch `v2-16-planning-baseline`) | **PASS on API 29 and API 35** (engines v0.100.0 in the APK): real Stop → one cancel POST → `CANCELLED` in **71 ms / 82 ms**, follow-up send granted; app death after an engine kill → `A2 reconcile … unknown=14 / unknown=2, lost=0 completed=0`; Stop + forced Activity/ViewModel recreation → exactly one POST, new VM resumed with no stale notice (API 35: new Activity 261 ms after Stop). **Found and fixed** a P2 ordering defect: the inline `Main.immediate` unwind released the RUNNING lease before the cancel POST, so the first build never cancelled the engine (fixed with `releaseOnUnwind`, 2 new pins). **Cancel contract resolved (option c):** a 2xx only means accepted; the registry polls the engine's per-session `is_busy` (≤5 s) → `CANCELLED (cancel_confirmed_idle)`, still busy → `UNKNOWN (cancel_accepted_but_busy)` + quarantine; device re-check showed both the idle-probe and `run_complete` proofs | [`2026-12-15-p2-cancel-device/`](2026-12-15-p2-cancel-device/) |
| P2 cancel fault seam (device) | 2026-12-15 | seam commit + stop-path fix commit (branch `v2-16-planning-baseline`) | **PASS on API 29** with the debug-only seam (`arm_cancel_hang`, `arm_cancel_fail`, `release_cancel_hang`, `arm_confirm_busy`): hung POST → 15.0 s → `cancel_timeout` → `CANCELLATION_UNKNOWN` + quarantine; cancel fail → `cancel_failed:IOException` → UNKNOWN in 19 ms; cross-project switch during CANCELLING deferred (`Projects error: Please wait - the previous turn is still being stopped on this agent.`, `Lifecycle: binding switch … deferred`) and replayed after release (`CANCELLED (run_complete)`, project B became Current); `CLEAR_TASK` recreation during CANCELLING → new Activity, `adopted container lease state CANCELLING`, one POST, release → `CANCELLED (cancel_confirmed_idle)`. **Found and fixed** two stop-path defects: the synchronous-outcome race in `stopStreaming` (notice overwritten) and a misleading "session quarantined" log after `RUN_COMPLETE` won. `arm_confirm_busy` row partial: `RUN_COMPLETE` settled CANCELLED at +1.1 s before the 5 s busy budget; `cancel_accepted_but_busy` as a final outcome stays host-pinned. Not run on API 35; **Post-fix row-2 re-check PASS (2026-12-16, API 29):** UI notice read "Stop requested. The agent may still be finishing." (`screens/row2-fail-notice-after-fix.png`, `logs/applog-row2-after-fix.txt`); the stale interim "Stopping the agent..." notice is gone. Not run on API 35 | [`2026-12-15-cancel-fault-seam/`](2026-12-15-cancel-fault-seam/) |
| V2.16 audit pass — execution ownership + Gates B/C | 2026-12-16 | audit commit `096a866` on `v2-16-planning-baseline` | **PASS host (143 suites / 1287 tests / 0 failures, 0 errors, 0 skipped; `BUILD SUCCESSFUL in 17m 53s`)** and **branch CI run `49853546722` SUCCESS (4m0s, engine-inclusive verify)**; see [`2026-12-16-v216-audit/REPORT.md`](2026-12-16-v216-audit/REPORT.md) | [`2026-12-16-v216-audit/`](2026-12-16-v216-audit/) |
| Master hardening pass — A3/D3/D4, production Chat switch, branch protection | 2026-12-16/17 | implementation `21eda1b` + reattach-fix `b4c56ba` on `v2-16-planning-baseline` | **PARTIAL overall**: decisions resolved/host-implemented + **145 suites / 1297 tests / 0 failures** (pre-fix) / **1302 tests** after the 2026-12-17 reattach-fix regression tests + branch CI run `49874162011` SUCCESS on `21eda1b` and **`50065036187` SUCCESS on `b4c56ba`** + required check `gate` configured/verified + **API 29 device rows PASS 2026-12-17** (12 s navigation, current-build Stop, 130 s navigation post-fix `COMPLETED/confirmed_completion`); API 35 instrumental/StrongBox/etc remain unverified | [`2026-12-16-v216-master-hardening/`](2026-12-16-v216-master-hardening/) |
| 2026-12-17 host-code hardening pass + API 33 device follow-up | 2026-12-17 | `e4040c8` on `v2-16-planning-baseline` | **HOST CODE DONE + API 33 PASS; other devices deferred**: A3 lost-ack read-back + explicit ambiguous answer, D4 fake-clock `awaitStream` loop tests, A4 split snapshot/send budgets, host send/cancel crash-point harness; full gate **152 suites / 1331 tests / 0 failures / 0 errors / 0 skipped** (`BUILD SUCCESSFUL in 41m 40s`); debug APK 104,119,160 bytes sha256 `2B1962…323E8`; branch CI run `50109612316` SUCCESS on exact SHA; **API 33 (same APK): 3/3 PASS** — 75 s navigation, Stop/cancel, question answer; other device rows remain deferred | [`2026-12-17-host-code-hardening/`](2026-12-17-host-code-hardening/), [`2026-12-17-api33-device-verification/`](2026-12-17-api33-device-verification/) |
| 2026-12-17 device validation + reattach/reclaim fix | 2026-12-17 | `b4c56ba` on `v2-16-planning-baseline` | **API 29 PASS**: 12 s engine navigation + current-build Stop; 130 s run found defect (`UNKNOWN/recovery:replay_stale`), fixed (+5 tests, gate 145/1302), post-fix device run `COMPLETED/confirmed_completion` with 0 invalidation/close; full gate `BUILD SUCCESSFUL in 26m 16s`; APK sha256 `0DF5DA56…2918D` matches device artifact; CI run `50065036187` SUCCESS | [`2026-12-17-device-nav-continuity/`](2026-12-17-device-nav-continuity/), [`2026-12-17-device-cancel-recheck/`](2026-12-17-device-cancel-recheck/), [`2026-12-17-device-nav-long-run/`](2026-12-17-device-nav-long-run/) |
| API 29 host-code APK recheck | 2026-12-18 | `e4040c8` APK `2B196269…323E8` | **PASS 3/3**: 120 s navigation + proof `COMPLETED/confirmed_completion`; Stop `COMPLETED/confirmed_cancelled` late file absent; yes/no question + `prompt_ref` `COMPLETED/confirmed_completion`. AUTO_APPROVE; API 29 only | [`2026-12-18-api29-hostcode-recheck/`](2026-12-18-api29-hostcode-recheck/) |
| ASK-park/`job_output` coordinator defect + fix | 2026-12-18 | `d7c9142`, `8855785`, `c9c6d13` | **FAIL found → FIXED**: after a 73 s parked permission, reattach called `/agent/init` which replaced the live coordinator; 60 s probe falsely cancelled (`engine_idle_while_stream_silent`) while the `sleep 100` job completed; `d7c9142` moved `job_output` to `LONG_SHELL`; `8855785` removed init from open/reattach + busy guard; `c9c6d13` full gate **152/1335** + CI `50256837378` | [`2026-12-18-reattach-joboutput-defect/`](2026-12-18-reattach-joboutput-defect/) |
| API 29 fixed-APK F1 + 20-minute device verification | 2026-12-18 | `c9c6d13` / APK sha256 `a1e05fee…c2cd` | **PASS**: ASK dialog parked 68 s → reattach without `/agent/init` → `job_output` busy at 60 s → `FIXED_API29_JOBWAIT_DONE` durable `COMPLETED/confirmed_completion`; real 20-minute `sleep 1210` with 20 busy probes (60–1201 s incl. 600 s old-TOOL boundary), live navigation, `API29_20MIN_DONE`, durable `COMPLETED/confirmed_completion`; device `base.apk` hash matched gate artifact; 0 idle-cancel/0 invalidation/0 ensureAgentReady during runs | [`2026-12-18-api29-fixed-device-verification/`](2026-12-18-api29-fixed-device-verification/) |
| API 35 full device verification | 2026-12-18 | `EYA6CIDQORSSN7HQ` (Xiaomi 2508CPC2BI, Android 15); `c9c6d13` APK sha256 `a1e05fee…c2cd`, manual install | **PASS**: instrumented **15/15** (`OK (15 tests)`, 128.927 s; HyperOS foreground nudge required for ActivityScenario tests); F1 ASK-park/`job_output` + Settings/Projects navigation → `API35_JOBWAIT_DONE` durable `COMPLETED/confirmed_completion`; Stop → `CANCELLED (run_complete)` + durable `COMPLETED/confirmed_cancelled`, late file absent; question dialog + answer → `COMPLETED/confirmed_completion` with `prompt_ref`; real **20-minute task** (20 busy probes 60–1200 s incl. 600 s boundary, live UI, `API35_20MIN_DONE`, durable `COMPLETED/confirmed_completion`); cross-UID shell CONNECT → `HTTP/1.1 407 Proxy Authentication Required`; standard Android Keystore 3/3 (`strongbox=false`, device has no StrongBox feature); zero idle-cancel/invalidation/ensureAgentReady during runs | [`2026-12-18-api35-device-verification/`](2026-12-18-api35-device-verification/) |
| API 35 RTL layout verification | 2026-12-18 (archived 2026-12-21) | `EYA6CIDQORSSN7HQ` (Xiaomi 2508CPC2BI, Android 15); `c9c6d13` APK sha256 `a1e05fee…c2cd` | **PASS**: per-app Arabic locale (`cmd locale set-app-locales com.crush.mobile --user 0 --locales ar`) switched config to `[ar,en_IN] ldrtl`; mirrored header, input, bottom navigation and Settings captured; clearing locale restored `[]` / `[en_IN] ldltr`; settings screenshot credential footer redacted; API 29 RTL still ROM-blocked/not claimed | [`2026-12-18-api35-rtl-verification/`](2026-12-18-api35-rtl-verification/) |
| Manual guard-mutation probes (new guards) | 2026-12-21 | `c9c6d13` sources on `v2-16-planning-baseline` (docs HEAD `b40191f`) | **6/6 detected (intentional test failures)**: six guards temporarily broken one at a time; 46 tests, 7 failures across 6 test classes; JBR 25.0.3, `--offline`; all mutations reverted, source clean | [`2026-12-21-mutation-probes/`](2026-12-21-mutation-probes/) |
| Release-readiness hardening - overlapping-run guard fix | 2026-12-21 | `6ab7093` on `v2-16-planning-baseline` | **A blocker found and fixed**: keyed `isRunInFlight` guards replace single-marker checks in switch/remove/release/connection-flush; 2 new tests in `AppContainerRunLeaseGuardTest`; targeted local 8/8 + 1/1 PASS (`BUILD SUCCESSFUL in 15m 4s`); CI run **`50849389449` SUCCESS** (gate 4m48s, Gradle 4m16s; engine-inclusive APK 102,867,470 bytes sha256 `40b0367a...c343`); report: **Ready with documented limitations** | [`2026-12-21-release-hardening/`](2026-12-21-release-hardening/), [`v2-16-release-readiness-2026-12-21.md`](../v2-16-release-readiness-2026-12-21.md) |
| Core/Chat/Code boundary refactor | 2026-12-22 | `chatviewmodel-split` (baseline `b5fa3a3` merged; commits `80c8566`, `4cdb860`, `069b254` + docs) | **JVM PASS, device NOT run**: feature-owned Chat/Code ports implemented by `AppContainer`; Projects/Review moved to `feature.code`; binding/shared types hoisted to CORE; 5 architecture boundary tests (direction, no feature-built authorities, Chat deny-all/Code separation; scan hardened to cover wildcard/aliased imports, re-run 5/5); full suite **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**, lint 0 errors / 1 pre-existing warning (`BUILD SUCCESSFUL in 45m 37s`); no APK installed/exercised for this refactor; execution system unchanged | [`2026-12-22-architecture-boundaries/`](2026-12-22-architecture-boundaries/), [`docs/architecture/`](../architecture/) |
| Baseline sync — `main` merged into `chatviewmodel-split` | 2026-12-22 | merge `2bd7574` (`d699fce` + `origin/main` `e2d7354`); 28 unique branch commits preserved | **JVM/build/lint PASS, device NOT run**: only `docs/evidence/GATE-REPORT.md` conflicted (2 hunks, both sides kept); V2.16 multi-instance ownership fix `6ab7093` verified present + ancestry; boundary audit 0 forbidden imports / 0 feature-built authorities / 0 APP refs from CHAT/CODE (`boundary-audit.json`); four-task gate **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**, `lintRelease` 0 errors / 1 pre-existing warning, engine-inclusive debug APK 130,558,488 bytes sha256 `2ec5c0fc…77fcd`, `BUILD SUCCESSFUL in 1h 56m 54s`; no device run for the sync; working baseline from `2bd7574` | [`2026-12-22-baseline-sync/`](2026-12-22-baseline-sync/) |

> **LMK decision (2026-12-18): owner-cancelled permanently.** Real Low Memory
> Killer is **NOT-PERFORMED by owner decision** (cancelled permanently), never
> recorded as PASS: no safe deterministic adb trigger exists without root/lab
> memory control; pressure injection can destabilise the device and kill System
> UI/adb/other apps with non-reproducible, unattributable results; and the
> measured `oom_score_adj` asymmetry (API 29 app 200/engine 100; API 33 app
> 200/50, engine 0) means LMK can kill the app while leaving the engine
> orphaned. Deterministic proxies (`am kill` with FGS, screen-off, HOME, forced
> Doze, force-stop control, debug `kill_engine`/`crash_app`, host crash-point
> harnesses) are used instead. Tablet/foldable and spoken TalkBack are also
> owner-cancelled exclusions (not PASS). Full rationale:
> [`FOUNDATION-GATE-MATRIX.md` § "Why real LMK will not be performed (decision 2026-12-18)"](../FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18).

## Archive move map (2026-12-13)

| Original | New home |
|---|---|
| `docs/evidence/2026-12-08-r17/` | `docs/archive/evidence/2026-12-08-r17/` |
| `docs/evidence/2026-12-08-r17-api33/` | `docs/archive/evidence/2026-12-08-r17-api33/` |
| `docs/evidence/2026-12-09-r17-api29-regression/` | `docs/archive/evidence/2026-12-09-r17-api29-regression/` |
| `docs/evidence/2026-12-09-r17-api35/` | `docs/archive/evidence/2026-12-09-r17-api35/` |
| `docs/evidence/2026-12-12-p1-crossuid/` | `docs/archive/evidence/2026-12-12-p1-crossuid/` |
| `docs/evidence/2026-12-12-p2-production-wiring/` | `docs/archive/evidence/2026-12-12-p2-production-wiring/` |
| `docs/evidence/2026-12-12-p4-workloads/` | `docs/archive/evidence/2026-12-12-p4-workloads/` |
| `docs/evidence/2026-12-12-ui-compact/` | `docs/archive/evidence/2026-12-12-ui-compact/` |

Moved with `git mv`, so file history follows the paths. No evidence file was
deleted or rewritten.

**Follow-up for the device harness:** `tools/r17-background.ps1` still defaults
`-OutDir` to the historical `docs/evidence/2026-12-08-r17`. That default was not
changed in this docs-only pass; new runs should pass an explicit
`-OutDir docs/evidence/<date>`.

## Decision addendum — B2 saved-key "locked / Unlock" surface

**Verdict: OBSOLETE, not "fixed".** Assessed 2026-12-13.

The bug report was: a saved key exists but is locked, chat says "no API key — add
one in Settings", and there is no way to unlock from the conversation. The
attempted fix (`3910271`, 2026-12-09) added `keyLocked`, a composer banner and an
Unlock action. It was reverted the same day (`14c7872`; docs revert `44cd1bf`).
The current code cannot enter the state that banner described:

- `SecureKeyStore` no longer auth-gates the master key. Its class KDoc is titled
  **"WHY THERE IS NO AUTH GATING HERE"**, and `app/src/main` contains no
  `setUserAuthenticationRequired(...)` or auth-validity call — only the KDoc's
  historical explanation. `read()` says "Cannot fail for want of authentication
  any more, so the result is unambiguous: null means absent or corrupt."
  GCM tag failure clears the slot; `KeyPermanentlyInvalidatedException` clears
  all; other failures retain the ciphertext and return null.
- The initial tracked commit `b1fed53` (2026-10-06) already carried the
  no-auth-gating KDoc, and `199619f` (2026-10-11) states the key is "NOT
  auth-gated after the API-30 crash fix". `git log -S` finds no code call in the
  tracked history.
- The original "no API key for an intact key" outcome also depended on the
  provider mirror-vs-persisted race, fixed separately in `9498a67` (2026-10-20):
  bootstrap now resolves the provider from the awaited settings emission and
  logs the blank-key branch instead of silently latching a banner.
- No chat "locked / Unlock" surface exists now: `keyLocked`, `KeyLockedBanner`
  and the Unlock action are absent. `ChatViewModel` keeps only the private
  `keyBlocked` retry flag and `onKeyAvailable()`.
- `FOUNDATION-GATE-MATRIX.md` records the B2 batch as "**REVERTED** the same day
  … after the device investigation showed the state it fixed is unreachable";
  the reverted tree is byte-identical to the gated one.

Residual observation, not a reopening: when `hasStoredCiphertext` is true but
`read()` returns null for an unexpected (non-tag, non-invalidation) decrypt
failure, `ChatViewModel` still sets the phase to "unlocking your saved key…".
For that residual state the correct action is replacing the key in Settings, not
unlocking. This is a copy/discoverability issue for a corrupt credential, not
the B2 lock state.

**Deciding commits:** root cause removal predates the tracked history (already
absent in `b1fed53`; asserted in `199619f`); the misleading surface was reverted
in `14c7872` and its documentation in `44cd1bf` (both 2026-12-09).

## Decision addendum — quarantine bound (2026-12-14)

**Verdict: DEFECT FOUND IN THE COMMITTED TREE, FIXED IN SOURCE, RE-GATED ON
HOST; DEVICE GATE NOT RUN.**

The P1–P4 corrective pass landed on `main` as `0290844` (CI run `49295170100`
green). A source review of `RunLeaseRegistry` then found that its
`MAX_QUARANTINED = 32` bound evicted the OLDEST quarantined session once
exceeded. That broke the P2 safety invariant: after 33 unresolved
cancellations, a session whose stop was never confirmed could be reused while
its old run might still be alive on the same engine generation. The bound also
counted entries across all instances and never checked whether an entry still
protected anything.

Fixed on 2026-12-14:

- Per-session entries retire ONLY on proof: engine-generation change, confirmed
  stop, or a `run_complete` naming that exact run. No age/size eviction.
- The bound is per instance, counts only entries live on the current
  generation, and retires superseded entries before counting.
- Exceeding it escalates the instance to a quarantine overflow: every session
  on it is untrusted, `RunLeaseRegistry.acquire` fails closed with
  `QUARANTINE_OVERFLOW_REASON`, and the gate clears on the next engine
  generation. `ChatViewModel.send()` reports the overflow before the
  per-session notice so the advice matches the actual remedy.
- A late `run_complete` after an `UNKNOWN` settle now releases the quarantine
  without rewriting the reported cancellation outcome.

Regression pins: 7 new `RunLeaseRegistryTest` cases (33-cancel overflow, no
eviction of the oldest live entry, instance isolation, generation retirement,
live-only counting, cancel racing an engine replacement, late-completion
release and its negative) and the new `ProcessDeathRecoveryTest` (3 cases:
post-mortem stop stays `UNKNOWN`; stable across a second death; engine evidence
decides `COMPLETED` vs `LOST`). Raw evidence: this repository's test XMLs for
the gate run recorded in
[`2026-12-13-foundation-hardening/IMPLEMENTATION-REPORT.md`](2026-12-13-foundation-hardening/IMPLEMENTATION-REPORT.md) §9.

**Not claimed:** the overflow path is a fail-closed backstop proven at the
registry boundary only; real Stop on a device, hardware process death, API 33/35
cancellation lifecycle and LMK remain open (see the index row and
`FOUNDATION-GATE-MATRIX.md`).

**Device follow-up (2026-12-15).** Real Stop on API 29 then found a **second P2
defect** in the same area: `RunHandle.stop()` cancels the stream job, whose
`Main.immediate` unwind (`abandonRun` / the stream's `invokeOnCompletion`) ran
inline and released the RUNNING lease *before* `requestCancellation`, so the
cancel was refused as "no lease", no POST was sent, and the engine ran the tool
to natural completion while the UI showed the unconfirmed-stop notice. Fixed by
`RunLeaseRegistry.releaseOnUnwind(ref, stopped)` (a stopped run's lease belongs
to the container; a natural end still releases it) plus refusal/finalisation
logging and 2 regression pins. The fixed build passed the device run — see
[`2026-12-15-p2-cancel-device/SUMMARY.md`](2026-12-15-p2-cancel-device/SUMMARY.md).
That run also recorded one **contract question**: Crush v0.100.0's cancel
interrupts the current tool call and the agent loop can resume the run, so the
app's `CANCELLED (cancel_confirmed)` (cancel endpoint 2xx) is faster than proof.
**Resolved on 2026-12-15 — option (c) approved and implemented:** a 2xx only
means the cancel was accepted; the registry then polls `confirmRunFinished`
(per-session `is_busy`, one immediate probe then every 200 ms up to 5 s) and
reports `CANCELLED ("cancel_confirmed_idle")` only when the engine says the
session is idle, otherwise `CANCELLATION_UNKNOWN ("cancel_accepted_but_busy")`
with the session quarantined. The API 29 device re-check showed both proofs in
action: the tool-run Stop settled `cancel_confirmed_idle` (probe path, 72 ms
after the request) and a Chat text-stream Stop settled `run_complete` (81 ms).
Research, options and the implementation record:
[`docs/p2-cancel-contract.md`](../p2-cancel-contract.md). **Correction
(2026-12-16):** the sentence that previously ended this addendum ("the debug-only
cancel fault seam for the host-only rows remains unapproved and unimplemented")
went stale on 2026-12-15 — the seam was approved, implemented and device-run on
API 29 (see the "P2 cancel fault seam (device)" row above and
`docs/evidence/2026-12-15-cancel-fault-seam/`). The seam has still not been run
on API 35.

## Adding a new evidence set

1. Put raw captures under `docs/evidence/<YYYY-MM-DD>-<topic>/` with a
   `SUMMARY.md` that states device, build/commit, each case's verdict, and what
   was **not** performed.
2. Add one row to the index above (date, key commits, verdict, pointer).
3. When a newer set supersedes it, move the old directory to
   `docs/archive/evidence/` with `git mv` and keep this table's pointer current.
