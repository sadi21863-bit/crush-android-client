# Baseline sync — main merged into `chatviewmodel-split` (2026-12-22)

**Purpose:** synchronize the architecture branch with the completed V2.16 work
now merged into `main`, preserve every unique branch commit, re-verify the
V2.16 multi-instance ownership fix, run the complete four-task gate, audit the
Core/Chat/Code boundaries, and establish this synchronized branch as the
working baseline. No merge to `main` was performed.

## 1. Refs and preservation

| Item | Value |
|---|---|
| Pre-merge branch HEAD | `d699fce` (`chatviewmodel-split`, synced with `origin/chatviewmodel-split`) |
| Merged main | `origin/main` @ `e2d7354` (PR #3 merging `v2-16-planning-baseline`; includes `8977a7e` gate-count reconciliation and `6ab7093` multi-instance ownership fix) |
| Sync merge commit | `2bd7574` (parents `d699fce` + `e2d7354`) |
| Pre-merge unique commits on branch | **28** (`unique-commits-pre-merge.txt`); all 28 verified ancestors of post-merge HEAD (`missing=0`) |
| Post-merge commits vs `origin/main` | 29 = the 28 preserved commits + sync merge `2bd7574` (`unique-commits-post-merge.txt`) |
| `origin/main` | untouched at `e2d7354` |

The working tree was clean apart from the pre-existing untracked
`v2-66-phaseF-stuck.png` (left untouched).

## 2. Merge and conflict resolution

`git merge origin/main` produced **one conflicted file**,
`docs/evidence/GATE-REPORT.md`, with two conflict hunks; no code files
conflicted.

Main's `8977a7e` changes that merged into the branch:

- `README.md` — reconciled host count text (152 suites / 1,337 tests).
- `docs/FOUNDATION-GATE-MATRIX.md` — reconciled JVM/APK rows.
- `docs/evidence/2026-12-21-mutation-probes/logs/mutation-probes.log` — full
  mutation-probe log now tracked (was gitignored).
- `docs/evidence/GATE-REPORT.md` — reconciled baseline count 152 / 1,337,
  archived API 35 instrumented 15/15 row, mutation-probe log note.

Resolution of the two `GATE-REPORT.md` hunks (both sides preserved):

1. **Intro paragraph** — kept main's PR merge-readiness reconciliation (main
   host count 152 suites / 1,337 tests, mutation-probe log tracked) **and** the
   branch's Core/Chat/Code boundary-refactor note (157 suites / 1,358 tests,
   lint 0 errors / 1 pre-existing warning, no device run).
2. **Authoritative host-count table** — kept main's reconciled baseline row
   (152 suites / 1,337 tests) **and** the branch row (157 suites / 1,358 tests).

Also fixed during the audit: the pre-existing broken relative link
`../../p2-cancel-contract.md` in `docs/evidence/GATE-REPORT.md` → corrected to
`../p2-cancel-contract.md` (the target is `docs/p2-cancel-contract.md`).

Merge diff vs first parent (`d699fce..2bd7574`): exactly the four files above
(164 insertions, 10 deletions); zero source/test files changed by the merge.

## 3. V2.16 multi-instance ownership fix verification

`6ab7093` (`fix(hardening): keep keyed in-flight guards for overlapping runs`)
is an ancestor of both `origin/main` and post-merge HEAD
(`git merge-base --is-ancestor 6ab7093 HEAD` → 0).

Code present in `app/src/main/java/com/crush/mobile/di/AppContainer.kt`:

- `_runInFlight: MutableStateFlow<Set<String>>` and
  `isRunInFlight(instanceKey)` keyed predicate; `setEngineHold` updates the set
  and the legacy single-key marker under one `runInFlightLock`, and clears are
  refused while `runLeases.isHeld(instanceKey)`.
- Keyed guards at the fix sites:
  - `applyBinding` outgoing engine stop: `oldKey.isNotBlank() && !isRunInFlight(oldKey)`.
  - connection revocation on switch: `connectionRegistry.revoke(oldKey, ...) { isRunInFlight(oldKey) }`.
  - `forgetProjectEngine`: refuses when `isRunInFlight(key) || runLeases.hasUnresolvedCancellation(key)`;
    background stop/revoke guarded by `isRunInFlight(key)`.
  - `releaseChatController`: refuses while `runLeases.isHeld(instanceKey) || isRunInFlight(instanceKey)`.
  - deferred revocation flush: `connectionRegistry.flushDeferredRevocation(instanceKey)`
    for the key whose hold ended.
- The legacy `engineRunInFlightFor` projection is retained for compatibility and
  test assertions only; no production guard reads it.
- Regression tests present in `AppContainerRunLeaseGuardTest` (8 tests),
  including the two `6ab7093` tests:
  `overlapping runs on two instances keep keyed in-flight guards` and
  `forgetting a project with an active run is refused while another instance runs`.
- The branch's port refactor preserves the fix: `CodeRuntimePort` exposes only
  `isRunInFlight` / `hasUnresolvedCancellation` (never `RunLeaseRegistry`);
  `AppContainer` remains the sole implementation of `ChatRuntimePort` and
  `CodeRuntimePort`.

## 4. Architecture boundary audit

Independent lexical scan of `app/src/main/java/com/crush/mobile`
(`boundary-audit.json`):

| Layer | Main Kotlin files | Allowed imports observed |
|---|---:|---|
| CORE (`core`, `data`, `domain`, `engine`, `execution`, `project`, `util`, `ui.components`, `ui.theme`, `ui.blocks`) | 92 | CORE only |
| CHAT (`feature.chat`, `ui.screens.chat`) | 30 | CORE + CHAT only |
| CODE (`feature.code`) | 8 | CORE only |
| APP (root, `di`, `service`, `ui.navigation`, onboarding/settings/diagnostics/lock, etc.) | 26 | CORE + CHAT + CODE + APP |

- Forbidden imports: **0**.
- Process execution authority constructors in CHAT/CODE: **0**
  (`RunLeaseRegistry(`, `ExecutionController(`, `ExecutionEventAdapter(`,
  `ExecutionStore(`, `ExecutionReconciler(`, `BackgroundRunKeeper(`,
  `ConfirmedEventBuffer(`, `CrushEngine(`, `RoomProjectStore(`,
  `ProjectTrustService(`, `ReviewHistory(`).
- APP references (`AppContainer`, `CrushMobileApp`, `MainActivity`,
  `ui.navigation`) inside CHAT/CODE: **0**.
- Port implementors: `AppContainer` only (production); `NavGraph` passes
  `chatPort = container`, `codePort = container`.
- Chat conversation-only policy separation intact: `CHAT_DISABLED_TOOLS` +
  `injectChatToolPolicy` live in CORE (`data.crush` / `engine`), Chat's
  app-side auto-deny remains in `ChatViewModel`, and `feature.code` references
  none of them.
- `ArchitectureBoundaryTest` (5 tests) is part of the full gate below.
- Known documented limitations remain as in `docs/architecture/MIGRATION-STATUS.md`
  §4: `ChatViewModel.kt` size, broad `ChatExecutionPort`, intra-CHAT
  `ChatHostPort → ui.screens.chat.ChatViewModel` seam, package-level (not Gradle
  module) enforcement, and `ui.components` CORE type coupling. These were not
  rewritten in this sync.

## 5. Complete build and test gate

Command (the exact four-task CI gate from `.github/workflows/android-ci.yml`):

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease --console=plain
```

Result: **BUILD SUCCESSFUL in 1h 56m 54s**, 95 actionable tasks (13 executed,
82 up-to-date), exit code 0 (`gate-baseline-sync-2026-12-22.log`).

| Task | Result |
|---|---|
| `:app:testDebugUnitTest` | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped** (per-XML census, `gate-baseline-sync-census-2026-12-22.txt`); no `^e: ` compile errors |
| `:app:assembleDebug` | `app-debug.apk` 130,558,488 bytes, sha256 `2ec5c0fc…77fcd`; contains `lib/arm64-v8a/libcrush.so` (99,418,406 bytes) from the pinned engine blob sha256 `326206a5…97b78e` (v0.100.0, unchanged) |
| `:app:assembleDebugAndroidTest` | `app-debug-androidTest.apk` 377,009 bytes, sha256 `5720c3b3…e416` (compileDebugAndroidTestKotlin executed; packaging up-to-date) |
| `:app:lintRelease` | **0 errors / 1 warning** (pre-existing `NotShrinkingResources`) |

Count note: 157 suites / 1,358 tests matches the branch count before the sync
(152 / 1,337 on main @ `e2d7354` + 4 Chat split suites / +16 tests + 1
`ArchitectureBoundaryTest` suite / +5 tests). The main merge brought no new
code or test changes beyond the four doc/log files, so the count is unchanged.

The build emitted pre-existing Kotlin compiler warnings only (`CrushApi.kt`
unnecessary safe calls, `AppContainer.kt:665` unused expression, deprecated
`Icons.Filled` icons, `ChatRunStream.kt` delicate API); no errors.

## 6. Device evidence (honest gap)

No device validation was performed for the architecture refactor or this sync
merge. All new evidence is JVM/Robolectric + build + lint. The prior API 29
Phase 2 device pass (`docs/evidence/2026-12-14-chatviewmodel-split/`) predates
the merges/ports; API 35 was cleaned/uninstalled 2026-12-18. Existing V2.16
device evidence in `docs/evidence/GATE-REPORT.md` remains the runtime reference
for the unchanged execution system. A short API 29 smoke on a build from this
branch (Chat turn + Code/project navigation + Stop + question answer) is still
recommended before promoting the branch to `main`/release.

## 7. Working baseline

`chatviewmodel-split` is the synchronized working baseline from `2bd7574`
onward: it contains all of `origin/main` @ `e2d7354` (including the V2.16
multi-instance ownership fix) plus the preserved 28 unique branch commits and
the Core/Chat/Code boundary refactor. `main` was not modified by this pass.
