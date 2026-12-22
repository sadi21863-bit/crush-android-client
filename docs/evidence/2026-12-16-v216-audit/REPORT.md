# V2.16 Audit & hardening report — 2026-12-16

## 0. Baseline verified (do not assume)

| Fact | Verified value |
|---|---|
| Branch | `v2-16-planning-baseline` (tracking `origin/v2-16-planning-baseline`) |
| Local HEAD at audit start | `0bbafee991f85e9c65429c989e0de23729a290c2` |
| Remote branch HEAD | `0bbafee991f85e9c65429c989e0de23729a290c2` (matched) |
| Working tree | clean at audit start |
| `main` local / remote | `adc26c0` (local) / `0290844` (remote); branch is 133 commits ahead of merge-base, never merged |
| Engine pin | v0.100.0 (`tools/fetch-crush.ps1 -Version 0.100.0`; CI asserts sha256 `326206a5…97b78e`) |
| Exact gate command | `gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease` |

Existing work was preserved; nothing was reset or discarded. Historical
evidence was not rewritten; dated correction notes were added where prior
claims contradicted the archived files.

## 1. Gate closure (exact definitions from the gate matrix / plan)

Full table with owners and acceptance criteria:
[`docs/v2-16-remaining-work-register.md`](../../v2-16-remaining-work-register.md).

- **A (Architecture/ownership) — PARTIAL.** D7 execution ownership fix landed:
  per-instance `ChatViewModel` controllers are now container-owned
  (`AppContainer.chatControllerFor`), so navigation cannot clear the owner of a
  live run or abandon its lease. See
  [`docs/v2-16-execution-ownership.md`](../../v2-16-execution-ownership.md).
  **A3** (prompt identity/provenance + ambiguous-prompt policy) and **D3**
  (parked-prompt durability policy) remain open owner decisions (X1 evidence:
  live engine republishes questions; engine dies with app on the API 29 ROM;
  read-back proven only for `yes_no`). **D4** (long-run execution clock
  contract) remains an open owner decision: P0-E3 measured that the current
  60 s × 4 busy-extension budget cancels a healthy `sleep 260` bash tool 19 s
  early; no progress signal exists in v0.100.0 beyond `is_busy`, so choosing a
  per-tool-class wait/total-run policy requires the owner's call — no guessed
  timeout was shipped.
- **B (Persistence/crash consistency) — PARTIAL (improved).**
  - Durable cancellation lifecycle added: `CANCELLING` is written before the
    cancel POST; confirmed-idle writes `COMPLETED` with a `cancel_*` reason;
    unconfirmed outcomes write `UNKNOWN` with the exact detail; healthy progress
    on a CANCELLING row is `NotApplicable`, not a conflict; CANCELLING rows are
    recovered fail-closed and survive reopen.
  - Expiry-driven cancels now use the same option-(c) idle proof and durable
    writes instead of treating a 2xx as stopped.
  - Remaining gap: no device fault-injection cell for crash-before-ACK /
    crash-during-CANCELLING, no durable history-based probe for
    `SENT_UNCONFIRMED`, and no pre-ACK confirmed fault injection.
- **C (Security & Android compatibility) — PASS host egress + API 29 Keystore;
  PARTIAL overall.**
  - Tightened `EngineProxy.isPublicDestination`: full IPv4 special-use table
    (0/8, 10/8, 100.64/10, 127/8, 169.254/16, 172.16/12, 192.0.0.0/24,
    192.0.2.0/24, 192.88.99.0/24, 192.168/16, 198.18/15, 198.51.100/24,
    203.0.113/24, ≥224/4) plus IPv6 unique-local `fc00::/7`, `::/96`,
    documentation `2001:db8::/32`, Teredo, and 6to4/NAT64 with embedded
    private IPv4; pinned by `DestinationPolicyTest`.
  - P1 auth-before-DNS, token lifecycle, tunnel/headers limits remain covered
    by `EngineProxyConnectTest`; cross-UID device evidence API 29 (archived).
  - Compatibility gaps: no StrongBox/API 30+ Keystore archived evidence; the
    prior API 35 instrumented claim is **unverified** (logs absent from
    archive); tunnel semaphore is acquired before auth (unauthenticated peers
    can hold slots up to the 10 s handshake budget) — documented residual.
- **D (Regression) — PASS (host gate); mutation evidence partial.** Targeted
  suites and full gate recorded below; the 3 historical mutation probes remain
  valid for the unchanged guards, while mutation probes for the new
  durable-cancel, destination-policy and controller-ownership guards are
  **NOT PERFORMED** (remaining register).
- **E (Device validation) — PARTIAL.** See §5.
- **F (CI/reproducibility) — PARTIAL.** `android-ci.yml` fetches/verifies the
  pinned engine. Before this audit the workflow triggered only on `main` push
  and pull requests; `gh run list --branch v2-16-planning-baseline` showed **no
  runs**, `gh pr list` showed no open PR for the branch, and branch protection
  API returned 404 (unprotected). The audit adds
  `v2-16-planning-baseline` to push triggers and adds `workflow_dispatch` so
  this branch can have a measured CI run; the actual run is recorded in §6.
  Gate 7 remains owner-deferred.
- **G (Docs integrity) — PASS after dated corrections.** Corrected claims:
  - `GATE-REPORT.md` still said the cancel fault seam was "unapproved and
    unimplemented" — corrected to point at the 2026-12-15 implementation and
    device evidence.
  - API 35 instrumented "6 classes / 15 tests" claim removed from current
    status and marked UNVERIFIED (only API 29 logs exist in archive).
  - Permission dialog/AUTO_APPROVE copy falsely said agent action is limited to
    app-private storage — fixed in source to say imported folders are edited in
    place and commands run without asking in auto-approve mode.

## 2. Navigation interruption root cause & fix

Full report: [`docs/v2-16-execution-ownership.md`](../../v2-16-execution-ownership.md).

Causal chain: `ChatScreen` obtained its `ChatViewModel` from the `chat`
NavBackStackEntry; `send()`/stream ran in `viewModelScope` and the only
`activeRun` handle lived on that VM; `onCleared()` abandoned the lease
(`CANCELLATION_UNKNOWN` + session quarantine). Projects → project row
(`popUpTo(chat){inclusive=true}`) clears that back-stack entry, destroying the
screen's VM and cancelling the run observer while the engine may still work.
Even on preserved detours (Settings), `LaunchedEffect(activeInstanceKey)`
forced `showList=true` on re-entry, hiding the live conversation.

Fix: `AppContainer` now owns one `ChatViewModel` per engine instance key;
`ChatScreen` retrieves it from the container; controllers keep the frozen
instance/project identity; `onCleared` no longer abandons leases (only
observation detaches); `showList` survives detours and opens on the active
conversation when the instance holds a lease; revisiting reattaches the
process-owned event reader if needed. Existing container authorities remain the
single execution system (no duplicate).

## 3. Automated continuity test

`app/src/test/java/com/crush/mobile/di/ChatControllerNavigationTest.kt`:
- `ChatControllerNavigationTest`: real `CrushShell` + `NavHost` navigation
  Code → Chat → Settings → Crush Code → project row → Code with a deferred
  long-running run coroutine in the controller's own scope and a real container
  `RunLeaseRegistry` lease. Proves: same controller instance, same run/lease id,
  no cancel request/duplicate run, progress emitted while hidden is retained,
  final result lands and the lease releases naturally with no stop notice.
- `AppContainerChatControllerStoreTest`: per-instance reuse, legacy/project
  isolation, explicit release.
Engine caveat: Robolectric/JVM cannot execute the arm64 engine; the run body is
a deterministic deferred task through the production ownership seam. The
real-engine navigation row remains a device validation item (§5).

## 4. Event map & UX gap analysis

- Event-to-UI mapping, discarded/preserved/unavailable events and replay limits:
  [`docs/v2-16-event-map.md`](../../v2-16-event-map.md).
- Crush Code capability audit and prioritized improvements:
  [`docs/v2-16-code-ux-gap-analysis.md`](../../v2-16-code-ux-gap-analysis.md).

Implemented product improvements this pass:
- Tool result output/error (bounded 4,000 chars) + duration now reach the
  expandable tool row both live and through history replay (joined by exact
  `tool_call_id`, never position); failed results keep error disjoint from
  output.
- Persistent active-run visibility across navigation via container ownership
  and the retained/open-on-running conversation rule.
- Honest permission/AUTO_APPROVE workspace wording.
- Durable cancellation outcome handling (B) and destination policy hardening (C).

## 5. Device validation status (API 29 Redmi `bbf8ca69`, personal phone — no wipe)

Available hardware: API 29 Redmi (installed app + key preserved; left at lock
prompt). API 33/API 35 phones were not connected this pass; no new device run
was performed. Prior evidence stands:
- API 29: instrumented 6 classes / 15 tests (2026-12-05); R17 survival matrix;
  P2 Stop/unwind + option-c device runs (2026-12-15); cancel-fault seam row 1/3/4
  PASS; post-fix row-2 notice PASS (2026-12-16).
- API 35: R17 background matrix (2026-12-09) archived; API 29+35 P2
  cancellation lifecycle (2026-12-15). **API 35 instrumented logs absent →
  unverified.**
- NOT PERFORMED: real-engine navigation continuity on hardware (new D7 fix),
  API 33 cancellation lifecycle, tablet/foldable hardware, spoken TalkBack, RTL
  locale, real LMK, pre-ACK/cancel-ack process-death fault injection, StrongBox
  compatibility.

## 6. Gate run / CI

- Targeted audit tests (2026-12-16, `verify-d7-2.log`): **8 suites / 99 tests /
  0 failures / 0 errors / 0 skipped** across `ChatControllerNavigationTest`,
  `AppContainerChatControllerStoreTest`, `DestinationPolicyTest`,
  `ExecutionTerminalPersistenceTest` (15), `RunLeaseRegistryTest` (31 at that
  point; the added durable-callback test runs in the full gate),
  `ChatHistoryReplayTest` (15), `RunHandleTest` (17), `ShellNavigationTest`
  (16). The targeted run covered 31 of the 32 lease tests because the new
  persistence-callback test was added while tests were executing; the full
  gate includes all 32.
- Full host gate after changes (`gate-audit-2026-12-16c.log`, 2026-12-16):
  **BUILD SUCCESSFUL in 17m 53s**; **143 suites / 1287 tests / 0 failures / 0
  errors / 0 skipped** per XML census; debug APK 103,794,000 bytes
  (engine-inclusive), androidTest APK 316,701 bytes, `lintRelease` 0 errors / 1
  pre-existing warning. First full attempt (`gate-audit-2026-12-16.log`) failed
  5 `AppContainerRunLeaseGuardTest` cases on the pre-fix inline-settle
  assumption; the next attempt was interrupted by a server restart during
  `lintAnalyzeRelease` after tests/APK tasks had passed; the third completed
  all four tasks.
- CI on branch (`android-ci`, run **`49853546722`**, event `push`, head
  `096a866`, 2026-12-16T17:01:13Z): **SUCCESS**. Steps: fetch pinned engine
  v0.100.0 success, Gate (JVM tests, debug APK, androidTest assembly, release
  lint) success, verify APK engine-inclusive success, provenance manifest
  success; job time 4m0s. URL:
  `https://github.com/sadi21863-bit/crush-android-client/actions/runs/49853546722`.
  Branch protection / required status checks remain absent (API 404 during the
  audit) — Gate F policy residual. This docs-only follow-up commit is marked
  `[skip ci]` so the validated code commit remains the CI-tested source.

## 7. Changed files (implementation)

- `app/src/main/java/com/crush/mobile/di/AppContainer.kt` — per-instance
  container-owned chat controllers, project binding helper, release/shutdown
  clearing, durable-cancel registry callbacks.
- `app/src/main/java/com/crush/mobile/ui/screens/chat/ChatScreen.kt` —
  container controller lookup, keyed observers, lease-aware list state,
  reattach on re-entry.
- `app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewModel.kt` —
  fixed per-instance/project binding, no lease abandon on clear, observer
  one-shots, event reattach, tool-result output/error forwarding, history
  result join, option-(c) expiry cancel + durable transitions.
- `app/src/main/java/com/crush/mobile/ui/screens/chat/RunHandle.kt` — tool
  completion carries output/error.
- `app/src/main/java/com/crush/mobile/data/crush/CrushEvent.kt` — parse
  tool_result content/metadata output+error, bounded output helper.
- `app/src/main/java/com/crush/mobile/execution/ExecutionDao.kt`,
  `ExecutionStore.kt`, `ExecutionModels.kt`, `RunLeaseRegistry.kt` — durable
  cancellation transitions, CANCELLING handling, `isCancelled` reasons,
  persistence callbacks.
- `app/src/main/java/com/crush/mobile/engine/EngineProxy.kt` — destination
  policy hardening.
- `app/src/main/java/com/crush/mobile/data/crush/ConnectionRegistry.kt` —
  `isOwnedBy` for reader re-attach.
- `app/src/main/java/com/crush/mobile/ui/screens/chat/ChatContent.kt`,
  `ui/screens/settings/SettingsContent.kt` — honest permission copy.
- Tests: `ChatControllerNavigationTest.kt` (new),
  `DestinationPolicyTest.kt` (new), `ExecutionTerminalPersistenceTest.kt`,
  `ChatHistoryReplayTest.kt`, `RunHandleTest.kt`, `RunLeaseRegistryTest.kt`,
  `AppContainerRunLeaseGuardTest.kt`, `ExecutionTestDoubles.kt`,
  `FoundationClosureTest.kt`.
- `.github/workflows/android-ci.yml` — branch push trigger + workflow_dispatch.
- Docs: `docs/v2-16-execution-ownership.md`,
  `docs/v2-16-event-map.md`, `docs/v2-16-code-ux-gap-analysis.md`,
  `docs/v2-16-remaining-work-register.md`, corrections in
  `FOUNDATION-GATE-MATRIX.md`, `GATE-REPORT.md`.

## 8. Verification log

- Targeted audit suites (`verify-d7-2.log`, 2026-12-16): **8 suites / 99 tests
  / 0 failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 8m 12s`.
- Targeted fix confirmation (`verify-d7-3.log`, 2026-12-16):
  `AppContainerRunLeaseGuardTest` + `RunLeaseRegistryTest` (incl. new durable
  callback test), 0 failures, `BUILD SUCCESSFUL in 3m 46s`.
- First full gate attempt (`gate-audit-2026-12-16.log`): **1287 tests completed,
  5 failed** — all five in `AppContainerRunLeaseGuardTest`, which assumed the
  cancel coroutine settled inline; the new durable `CANCELLING` Room write
  suspends before the POST. The tests were updated to await async settlement
  (production semantics unchanged) and passed in `verify-d7-3.log`.
- Final full gate (`gate-audit-2026-12-16c.log`): **143 suites / 1287 tests / 0
  failures / 0 errors / 0 skipped**, `BUILD SUCCESSFUL in 17m 53s`, debug APK
  103,794,000 bytes engine-inclusive, androidTest APK 316,701 bytes,
  `lintRelease` 0 errors / 1 pre-existing warning (`lint-results-release.txt`
  mtime 22:31:03). A server restart during the preceding attempt interrupted
  only `lintAnalyzeRelease` after tests/APKs had passed; re-run completed.
- Branch CI (`android-ci` run `49853546722` @ code commit `096a866`):
  **completed/success** (4m0s), including fetch/verify of the pinned engine,
  the four-task gate, engine-inclusive APK verification and provenance manifest.
