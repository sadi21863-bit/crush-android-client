# Architecture boundaries — JVM evidence (2026-12-22)

**Branch:** `chatviewmodel-split` (based on merged `v2-16-planning-baseline`
@ `b5fa3a3`; `main` untouched at `0290844`).
**Scope:** Core/Chat/Code boundary refactor and feature ports. No product
features, no execution rewrite, no engine change (Crush v0.100.0 pinned).
**Device:** none. This set is **JVM/Robolectric + lint only**; see the honest
gap below.

## Results

| Check | Command | Result | Log |
|---|---|---|---|
| Full JVM suite | `:app:testDebugUnitTest` | **157 suites / 1,358 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 45m 37s` (test + lint invocation) | `gate-arch-2026-12-22.log`, `gate-arch-census-2026-12-22.txt` |
| Lint | `:app:lintDebug` | **0 errors / 1 warning** (pre-existing `NotShrinkingResources`) | `gate-arch-2026-12-22.log`; report at `app/build/reports/lint-results-debug.txt` |
| Architecture boundary tests | `:app:testDebugUnitTest --tests com.crush.mobile.architecture.ArchitectureBoundaryTest` | **5 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 8m 1s` | `arch-test-2026-12-22.log` |
| Architecture boundary tests (hardened scan: wildcard + aliased imports included) | same command | **5 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 6m 26s` | `arch-test-hardened-2026-12-22.log` |
| Targeted regression set | 10 suites listed in `docs/architecture/MIGRATION-STATUS.md` | **127 tests / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 6m 37s` | `targeted-ports-2026-12-22.log` |
| Ports/compile | `:app:compileDebugKotlin` | `BUILD SUCCESSFUL in 2m 24s` | `inc2b-compile-2026-12-21.log` |

Census basis: every XML under `app/build/test-results/testDebugUnitTest` parsed
for `tests`, `failures`, `errors`, `skipped`; the totals are in
`gate-arch-census-2026-12-22.txt`.

Count delta vs `main` 152 suites / 1,335 tests: +4 Chat split suites / +16 tests
(carried on this branch), +2 `6ab7093` keyed-guard tests from the merged
baseline, +1 `ArchitectureBoundaryTest` suite / +5 tests = **157 / 1,358**.

Note: the full suite + lint invocation ran before the boundary scan was
hardened to also capture wildcard/aliased `com.crush.mobile` imports (same 5
tests, no production or test-count change); the architecture test was re-run
alone after that test-only change and passed 5/5 (`arch-test-hardened-2026-12-22.log`).

## What the architecture tests pin

`ArchitectureBoundaryTest` (5 tests):

1. CORE imports only CORE.
2. CHAT imports only CORE + CHAT.
3. CODE imports only CORE + CODE.
4. CHAT/CODE construct no process execution authority.
5. Chat conversation-only policy remains deny-all (engine deny list + chat-keyed
   fail-closed spawn gate + app-side auto-deny), and Code neither inherits nor
   owns it.

See `docs/architecture/CORE-CHAT-CODE.md`,
`docs/architecture/DEPENDENCY-GRAPH.md` and the ADRs.

## Device evidence (honest gap)

- **No device validation for this refactor.** No APK from this branch was
  installed or exercised on hardware for the port/package moves.
- The earlier API 29 Phase 2 device pass (2026-12-14,
  `docs/evidence/2026-12-14-chatviewmodel-split/`) predates the baseline merges
  and this refactor; it is not evidence for the ports.
- API 35 device was cleaned/uninstalled 2026-12-18; unavailable. No API 33/35
  run was requested.
- Existing V2.16 device evidence (`docs/evidence/GATE-REPORT.md`) remains the
  runtime reference for the unchanged execution system.
- Recommended pre-merge smoke: API 29 Chat turn + Code/project navigation +
  Stop + question answer on a build from this branch.

## Reproduction

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:testDebugUnitTest --tests com.crush.mobile.architecture.ArchitectureBoundaryTest --console=plain
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug --console=plain
```

Do not run Gradle jobs concurrently; the full suite takes ~13–45 min on this
host depending on load (forkEvery = 50).
