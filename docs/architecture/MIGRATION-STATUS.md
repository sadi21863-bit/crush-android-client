# Migration status

**Branch:** `chatviewmodel-split` (never merged to `main`; no force-push, no
history rewrite). **Date:** 2026-12-22. **Baseline:** latest
`v2-16-planning-baseline` @ `b5fa3a3` merged into the branch (including
`6ab7093` keyed in-flight guards and `b5fa3a3` release-readiness docs).
**Main:** untouched at `0290844`.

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
| 6 | _docs commit_ | Architecture docs, ADRs, package READMEs, evidence archive, docs index | Documentation only |
| 7 | _full gate_ | Full `:app:testDebugUnitTest :app:lintDebug` | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**; lint **0 errors / 1 pre-existing warning**; `BUILD SUCCESSFUL in 45m 37s` (`gate-arch-2026-12-22.log`) |

No unresolved conflicts remained; the first merge's resolutions preserved both
sides, and the first merge's full suite was green before the refactor
increments.

---

## 2. Build / test evidence (measured)

All logs were produced locally on Windows with JBR 25.0.3 (`JAVA_HOME` set to
Android Studio's JBR). Logs are gitignored at repo root; copies of the relevant
logs and a census are archived under
`docs/evidence/2026-12-22-architecture-boundaries/`.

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

Full-suite delta vs `main` 152 suites / 1,335 tests: +4 Chat split suites /
+16 tests (carried on this branch), +2 `6ab7093` keyed-guard tests from the
merged baseline, +1 `ArchitectureBoundaryTest` suite / +5 tests = **157 suites /
1,358 tests**.

No `^e: ` compile errors were present in any log.

Note: the full suite + lint run predates the test-only hardening of the boundary
scan to include wildcard/aliased imports; the 5-test architecture suite was
re-run after that change and passed (`arch-test-hardened-2026-12-22.log`).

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

- Branch: `chatviewmodel-split`; `main` remains `0290844` (untouched).
- Baseline merged: `v2-16-planning-baseline` @ `b5fa3a3` (via merges `3990585`
  and `a7afce3`); no conflicts remained.
- Boundary-refactor commits on top of baseline: `80c8566`, `4cdb860`,
  `069b254`, docs/evidence `3436041` + `202e578`, scan hardening `1b7590b`,
  docs `403843f`, plus this file's docs-only follow-up commit (see
  `git log b5fa3a3..HEAD`).
- Push state: fast-forward pushes to `origin/chatviewmodel-split` (latest
  recorded range `981fb12..403843f`, plus the docs-only commit containing this
  file; never force-push); `origin/main` untouched.
- Working tree: only the pre-existing untracked `v2-66-phaseF-stuck.png`
  remains untouched. Build logs at repo root are gitignored.

---

## 6. Readiness recommendation

**Architecture refactor: ready for owner review and merge to
`v2-16-planning-baseline` with one recommended pre-merge check.** The full JVM
suite, lint and the new architecture/policy boundary tests are green locally,
all V2.16 execution/lease/navigation regression pins pass, and the change is
structural (ports, package moves, hoisted shared types) with no execution or
engine rewrite. Before merging to the baseline/main line, run the short API 29
device smoke described in §3 because this refactor has no device evidence of its
own. Release readiness for the product is unchanged from the 2026-12-21 audit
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
- Evidence archive: `docs/evidence/2026-12-22-architecture-boundaries/`.
