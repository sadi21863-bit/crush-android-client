# Migration status

**Branch:** `chatviewmodel-split` (synchronized working baseline; this pass did
not merge the branch to `main`; no force-push, no history rewrite). **Date:**
2026-12-22. **Synced main:** `origin/main` @ `e2d7354` (PR #3 merging the V2.16
baseline, including `6ab7093` keyed in-flight guards and `8977a7e` gate-count
reconciliation) merged into the branch at `2bd7574`; the 28 pre-existing unique
commits on the branch are preserved. The original refactor baseline was
`v2-16-planning-baseline` @ `b5fa3a3`. **Main:** untouched
(`origin/main` @ `e2d7354`).

This pass implemented the Core/Chat/Code boundary refactor and the architecture
documentation. It adds no product features, does not rewrite execution, and
does not change the pinned Crush engine (v0.100.0).

---

## 1. Increments

### Earlier ChatViewModel split (pre-existing on the branch)

Commits `0490421` … `981fb12` (Phases 0–5): API factory seam and dead-state
removal, clock/stream-deadline injection, transcript/message/UI-state
extraction, stateless file-change projector (+ API 29 device pass 2026-12-14),
catalogue filter and session-continuity rule, session gateway, run-frame
interpreter, single-sourced session state. Research/plan:
[`docs/chatviewmodel-split-research.md`](../chatviewmodel-split-research.md).
Device evidence for Phase 2:
[`docs/evidence/2026-12-14-chatviewmodel-split/SUMMARY.md`](../evidence/2026-12-14-chatviewmodel-split/SUMMARY.md)
(API 29, real Code turn, file-change rail + Review card PASS — predates the
merges/ports below).

### Boundary-refactor increments (this pass)

| # | Commit | Change | Verification |
|---|---|---|---|
| 1 | `3990585` | Merge latest `v2-16-planning-baseline` (first merge, conflicts resolved preserving both sides) | Full suite **156 suites / 1,351 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 13m 33s` (`merge-test-full-2.log`) |
| 2 | `a7afce3` | Merge latest `v2-16-planning-baseline` again (brings `6ab7093` keyed in-flight guards, `b5fa3a3` release-readiness evidence); no conflicts | Compile `BUILD SUCCESSFUL in 4m 20s` (`merge2-compile-2026-12-21.log`) |
| 3 | `80c8566` | Hoist shared types to CORE: `core.binding` (`EngineBinding`, `BindingSnapshot`, `EngineStateSample`, `EngineRuntime`, token helpers), `domain.model.ToolActivity`, `ui.components.FileDiffRow` + `CrushrcTrustDialog`, `execution.RecoveredOutcomeView` | Compile `BUILD SUCCESSFUL in 3m 33s` (`inc1-compile-2026-12-21.log`) |
| 4 | `4cdb860` | Feature ports and Code feature: add `feature.chat.ChatRuntimePort` (Host/Engine/Execution roles) and `feature.code.CodeRuntimePort`; move Projects/Review (7 main files + 2 tests) to `feature.code`; move `FaultHooks` to `core.debug`; refactor `ChatScreen`/`ChatViewModel`/`ProjectsViewModel`/`ProjectsScreen`/`ReviewRoute`/`NavGraph`/`MainActivity`; `AppContainer` implements both ports | Compile `BUILD SUCCESSFUL in 2m 24s` (`inc2b-compile-2026-12-21.log`); targeted 10 suites / 127 tests green (`targeted-ports-2026-12-22.log`, 6m 37s; run with the boundary test present in the working tree) |
| 5 | `069b254` | Add `ArchitectureBoundaryTest` (5 tests): layer import direction, no feature construction of execution authorities, Chat deny-all / Code separation | **5/5 PASS** (`arch-test-2026-12-22.log`, `BUILD SUCCESSFUL in 8m 1s`) |
| 6 | `3436041`, `202e578`, `1b7590b`, `403843f`, `d699fce` | Architecture docs, ADRs, package READMEs, evidence archive, docs index, wildcard/alias boundary-scan hardening and final status update | Documentation/test-scan only; architecture suite re-run 5/5 PASS (`arch-test-hardened-2026-12-22.log`) |
| 7 | _pre-sync gate_ | Full `:app:testDebugUnitTest :app:lintDebug` | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**; lint **0 errors / 1 pre-existing warning**; `BUILD SUCCESSFUL in 45m 37s` (`gate-arch-2026-12-22.log`) |
| 8 | `2bd7574` | **Sync merge**: `origin/main` @ `e2d7354` (PR #3: V2.16 baseline incl. `6ab7093` + `8977a7e` gate-count reconciliation) merged into `chatviewmodel-split`; only conflict `docs/evidence/GATE-REPORT.md` (2 hunks), resolved keeping main's 152/1,337 baseline row + mutation-log note and the branch's 157/1,358 row; no code/test changes from the merge; all 28 pre-existing unique branch commits preserved | Conflict resolution + boundary audit (0 forbidden imports, 0 feature-constructed authorities); evidence in `docs/evidence/2026-12-22-baseline-sync/` |
| 9 | _post-sync gate_ | Full four-task CI gate on the synchronized branch: `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease` | **BUILD SUCCESSFUL in 1h 56m 54s** (95 tasks); **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**; engine-inclusive debug APK 130,558,488 bytes sha256 `2ec5c0fc…77fcd` (libcrush.so sha256 `326206a5…97b78e`); `lintRelease` **0 errors / 1 pre-existing warning** (`gate-baseline-sync-2026-12-22.log`) |

No unresolved conflicts remained; the first merge's resolutions preserved both
sides, and the first merge's full suite was green before the refactor
increments. The synced `GATE-REPORT.md` resolution preserved both sides; one
pre-existing broken relative link in that file (`../../p2-cancel-contract.md`
→ `../p2-cancel-contract.md`) was corrected during the post-sync audit.

---

## 2. Build / test evidence (measured)

All logs were produced locally on Windows with JBR 25.0.3 (`JAVA_HOME` set to
Android Studio's JBR). Logs are gitignored at repo root; copies of the relevant
logs and censuses are archived under
`docs/evidence/2026-12-22-architecture-boundaries/` and
`docs/evidence/2026-12-22-baseline-sync/`.

| Check | Command | Result | Log |
|---|---|---|---|
| Post-merge compile | `:app:compileDebugKotlin` | `BUILD SUCCESSFUL in 4m 20s` | `merge2-compile-2026-12-21.log` |
| Inc 1 compile | `:app:compileDebugKotlin` | `BUILD SUCCESSFUL in 3m 33s` | `inc1-compile-2026-12-21.log` |
| Inc 3/ports compile | `:app:compileDebugKotlin` | `BUILD SUCCESSFUL in 2m 24s` | `inc2b-compile-2026-12-21.log` |
| Architecture boundary tests | `:app:testDebugUnitTest --tests com.crush.mobile.architecture.ArchitectureBoundaryTest` | **5 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 8m 1s` | `arch-test-2026-12-22.log` |
| Architecture boundary tests (hardened wildcard/alias scan) | same command | **5 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 6m 26s` | `arch-test-hardened-2026-12-22.log` |
| Targeted regression set | `:app:testDebugUnitTest --tests` (ArchitectureBoundaryTest, feature.code.*, ChatViewStateTest, AppContainerRunLeaseGuardTest, ChatControllerNavigationTest, FaultHooksTest, BootstrapOrderTest, EngineConfigInjectorChatPolicyTest, ReviewHistoryTest) | **10 suites / 127 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 6m 37s` | `targeted-ports-2026-12-22.log` |
| Full JVM suite | `:app:testDebugUnitTest` | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**; `BUILD SUCCESSFUL in 45m 37s` | `gate-arch-2026-12-22.log`, census `gate-arch-census-2026-12-22.txt` |
| Lint | `:app:lintDebug` | **0 errors / 1 pre-existing warning** (`NotShrinkingResources`) | `gate-arch-2026-12-22.log` |
| **Post-sync four-task CI gate** (after merging `origin/main` @ `e2d7354`) | `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease` | **BUILD SUCCESSFUL in 1h 56m 54s**, 95 tasks; **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**; engine-inclusive debug APK 130,558,488 bytes sha256 `2ec5c0fc…77fcd`; `app-debug-androidTest.apk` 377,009 bytes; `lintRelease` **0 errors / 1 pre-existing warning** | `gate-baseline-sync-2026-12-22.log`, census `gate-baseline-sync-census-2026-12-22.txt` |

Targeted suite breakdown (from JUnit XML):

| Suite | Tests |
|---|---:|
| `ArchitectureBoundaryTest` | 5 |
| `BootstrapOrderTest` | 11 |
| `EngineConfigInjectorChatPolicyTest` | 14 |
| `FaultHooksTest` | 12 |
| `AppContainerRunLeaseGuardTest` | 8 |
| `ChatControllerNavigationTest` | 1 |
| `ReviewHistoryTest` | 18 |
| `ProjectsContentTest` (moved to `feature.code`) | 15 |
| `ReviewContentTest` (moved to `feature.code`) | 13 |
| `ChatViewStateTest` | 30 |

Full-suite delta vs `origin/main` @ `e2d7354` (152 suites / 1,337 tests):
+4 Chat split suites / +16 tests (carried on this branch) +1
`ArchitectureBoundaryTest` suite / +5 tests = **157 suites / 1,358 tests**.
The sync merge (`2bd7574`) changed only docs/evidence files, so the count is
unchanged.

No `^e: ` compile errors were present in any log. The post-sync gate emitted
pre-existing Kotlin compiler warnings only (`CrushApi.kt` safe calls,
`AppContainer.kt` unused expression, deprecated `Icons.Filled` icons,
`ChatRunStream.kt` delicate API).

Note: the full suite + lint run predates the test-only hardening of the boundary
scan to include wildcard/aliased imports; the 5-test architecture suite was
re-run after that change and passed (`arch-test-hardened-2026-12-22.log`).

Sync verification (details in
`docs/evidence/2026-12-22-baseline-sync/SUMMARY.md`):

- **V2.16 multi-instance ownership fix present:** `6ab7093` is an ancestor of
  both `origin/main` and post-merge HEAD; `AppContainer` has the keyed
  `_runInFlight` set / `isRunInFlight(instanceKey)` guards at switch stop,
  connection revoke, `forgetProjectEngine`, `releaseChatController` and the
  keyed deferred-revocation flush; `AppContainerRunLeaseGuardTest` carries the
  two `6ab7093` regression tests (overlapping runs keep keyed guards; forgetting
  a project with an active run is refused while another instance runs).
- **Boundary audit (independent lexical scan):** 92 CORE / 30 CHAT / 8 CODE /
  26 APP main Kotlin files; **0 forbidden imports**, **0** execution-authority
  constructor calls in CHAT/CODE, **0** APP references from CHAT/CODE
  (`boundary-audit.json`).

The post-sync gate ran the same four tasks as CI (tests, debug APK,
androidTest assembly, release lint) and is green; it is still JVM/build/lint
evidence, not device evidence.

---

## 3. Device evidence (honest gap)

**No device validation was performed for this architecture refactor.** All
evidence in this pass is JVM/Robolectric unit tests and Android lint. Do not
treat any statement here as device validation.

- The prior API 29 device pass on this branch (`bbf8ca69`, 2026-12-14) validated
  the Phase 2 file-change projector/Review card on the then-current build
  (`docs/evidence/2026-12-14-chatviewmodel-split/SUMMARY.md`). It predates the
  baseline merges and the port/package moves.
- The API 35 device was cleaned/uninstalled on 2026-12-18 and is unavailable;
  no API 33/35 rerun was requested for this pass.
- Execution code, engine binary and Chat tool policy were not modified by the
  boundary increments; the existing V2.16 device evidence
  (`docs/evidence/GATE-REPORT.md`) remains the reference for runtime behavior.
- Recommended before merging this branch to the baseline or shipping: a short
  API 29 smoke on a build from this branch — Chat turn + Code/project
  navigation + Stop + question answer — to confirm the port wiring on hardware
  (the container-owned controller and run-lease paths are already pinned on JVM
  by `ChatControllerNavigationTest` and `AppContainerRunLeaseGuardTest`).
- The 2026-12-22 baseline sync merged main's V2.16 completion and ran the full
  four-task gate on JVM only; no device was connected or used for the sync.

---

## 4. Remaining work and limitations

1. **ChatViewModel size.** `ChatViewModel.kt` remains ~4,300 display lines.
   Collaborators/pure modules extracted earlier and the port inversion are in
   place, but bootstrap, `send`/`streamSend` and permission/question glue remain
   inline. A smaller class needs the state-store/action rewrite the research
   deemed out of scope; not a new god object.
2. **Port breadth.** `ChatExecutionPort` exposes the process-scoped
   collaborators Chat already used. Narrowing it would require moving
   orchestration out of the controller — a behavior rewrite, deliberately not
   done.
3. **Intra-CHAT cycle.** `ChatHostPort.chatControllerFor` returns
   `ui.screens.chat.ChatViewModel`; both sides are in CHAT. Moving
   `ChatViewModel` into `feature.chat` would remove the cycle but churn every
   Chat file/test; deferred.
4. **Package boundaries, not Gradle modules.** One `:app` module by design;
   `ArchitectureBoundaryTest` is a lexical import/constructor ratchet, not
   compiler-enforced visibility.
5. **`ui.components` CORE coupling.** `CrushrcTrustDialog`/`FileDiffRow` depend
   on CORE `data.project`/`domain.file` types.
6. **Deferred validation rows (unchanged by this pass):** API 35 recheck on
   this build (device unavailable), API 33 recheck of the boundary build,
   device fault injection rows, Gate 7 owner-gated before distribution. See
   `docs/v2-16-remaining-work-register.md` and `docs/FOUNDATION-GATE-MATRIX.md`.
   Owner-cancelled exclusions (tablet/foldable, spoken TalkBack, real LMK)
   remain never-PASS.
7. **No product features added** (explicitly out of scope).

---

## 5. Git information

- Branch: `chatviewmodel-split` (synchronized working baseline); `origin/main`
  @ `e2d7354` is untouched by this pass.
- Baseline merged: `origin/main` @ `e2d7354` via merge `2bd7574` (brings
  `8977a7e` gate-count reconciliation + mutation-probe log and PR #3 with
  `6ab7093`); original refactor baseline `v2-16-planning-baseline` @ `b5fa3a3`
  was merged earlier via `3990585` and `a7afce3`. The only conflict was
  `docs/evidence/GATE-REPORT.md` (2 hunks), resolved by keeping main's
  reconciled 152/1,337 baseline row + mutation-log note and the branch's
  157/1,358 boundary row.
- The 28 pre-existing unique commits on the branch are preserved (all 28
  verified ancestors of post-merge HEAD; `docs/evidence/2026-12-22-baseline-sync/`).
- Boundary-refactor commits on top of baseline: `80c8566`, `4cdb860`,
  `069b254`, docs/evidence `3436041` + `202e578`, scan hardening `1b7590b`,
  docs `403843f`, `d699fce`, sync merge `2bd7574`, plus the baseline-sync
  docs/evidence commit containing this file (see `git log origin/main..HEAD`).
- Push state: fast-forward pushes to `origin/chatviewmodel-split` (range
  `981fb12..d699fce`, then `2bd7574`, then the baseline-sync docs-only commit
  containing this file; never force-push); `origin/main` untouched at
  `e2d7354`.
- Working tree: only the pre-existing untracked `v2-66-phaseF-stuck.png`
  remains untouched. Build logs at repo root are gitignored.

---

## 6. Readiness recommendation

**Architecture refactor: synchronized working baseline on
`chatviewmodel-split`; ready for owner review and promotion to `main` after one
recommended API 29 smoke.** The branch now contains all of `origin/main` @
`e2d7354` (V2.16 completion including the `6ab7093` multi-instance ownership
fix), all 28 preserved unique branch commits and the boundary refactor. The full
four-task CI gate (tests, debug APK, androidTest assembly, release lint), the
new architecture/policy boundary tests and all V2.16
execution/lease/navigation regression pins are green locally, and the change is
structural (ports, package moves, hoisted shared types) with no execution or
engine rewrite. Before promoting to `main`/release, run the short API 29 device
smoke described in §3 because this refactor has no device evidence of its own.
Release readiness for the product is unchanged from the 2026-12-21 audit
(`Ready with documented limitations`; Gate 7 owner-gated before distribution) —
this pass does not certify a release build or clear any deferred device row.

---

## 7. Deliverables index

- [CORE-CHAT-CODE.md](CORE-CHAT-CODE.md) — architecture, responsibility map,
  execution ownership, policy separation, before/after structure, class lists,
  moved/extracted/replaced/deleted list, limitations.
- [DEPENDENCY-GRAPH.md](DEPENDENCY-GRAPH.md) — diagrams, allowed/forbidden edge
  matrix, measured import graph, port/ownership diagrams, enforcement.
- [adr/README.md](adr/README.md) — five ADRs.
- Package READMEs: `core`, `execution`, `di`, `feature.chat`,
  `ui.screens.chat`, `feature.code`.
- Evidence archive: `docs/evidence/2026-12-22-architecture-boundaries/`,
  `docs/evidence/2026-12-22-baseline-sync/`.
