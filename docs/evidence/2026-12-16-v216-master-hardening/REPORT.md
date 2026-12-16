# V2.16 master hardening pass — report (2026-12-16)

**Scope:** foundation hardening only. This pass continues from the verified
`v2-16-planning-baseline` at `12dda09` / implementation `096a866` and closes
the remaining architecture decisions A3/D3-X1 and D4 plus the production Chat-tab
navigation veto. No product-roadmap work was started.

## A. Repository state

| Item | Verified value |
|---|---|
| Branch | `v2-16-planning-baseline` (tracks `origin/v2-16-planning-baseline`) |
| Audit-start HEAD | `12dda098906b7328c3691b332ee057c790b53d9f` (clean; matches remote) |
| Previous implementation commit | `096a866a40d2d28b7b7698166f7774c61a73e126` |
| `main` | unchanged `0290844ea5045ec2a232cd18a0f6468b0b675667` |
| Engine pin | Crush v0.100.0 (`tools/fetch-crush.ps1`; CI asserts pinned SHA-256) |
| Previous baseline evidence | local gate 143 suites / 1287 tests; branch CI run `49853546722` SUCCESS on `096a866` |
| Working tree at audit start | clean (nothing staged/unstaged/untracked) |
| Attached device | Redmi Note 7 Pro (`bbf8ca69`, API 29) connected; another user's devices not attached |

This pass's commits are listed in the hand-off response; documentation-only
follow-ups use `[skip ci]` and name the implementation commit they describe.

## B. Defects fixed / decisions implemented this pass

### 1. P0 — Production Code → Chat navigation no longer vetoed during a project run

- **Problem:** After D7 moved controllers into `AppContainer`, `MainActivity`
  still vetoed the Chat tab whenever a project run was in flight
  (`engineRunInFlightFor == key`) with a "Wait for the project turn to finish"
  toast. The required Code → Chat → Settings → Projects → reopen → Code
  continuity path could therefore not be taken in production.
- **Root cause:** the veto guarded the old view-model-scoped lifecycle; once
  the container owns the project controller and `applyBinding` keeps an
  in-flight engine alive and defers connection revocation, the veto is obsolete
  and blocks correct navigation.
- **Fix:** removed the in-flight Chat-tab veto in `MainActivity.onSelectChat`;
  switching to legacy Chat now calls `container.setActiveProject(null)` and
  only fails closed for an unresolved cancellation (with the existing reason
  toast). The project controller, lease, engine and pending output survive;
  returning through Projects reuses the same controller.
- **Files:** `app/src/main/java/com/crush/mobile/MainActivity.kt`.
- **Tests:** `ChatControllerNavigationTest` exercises the real shell/navigation
  path with a deferred live run and real lease; new
  `AppContainerChatControllerStoreTest.switching to chat and back during a
  running project lease keeps controller lease and hold` proves the exact
  production binding switch preserves the RUNNING lease, in-flight hold and
  same project controller, isolates the legacy controller, and reuses the
  controller on return.
- **Residual:** real-engine hardware row (authenticated owner unlock required)
  was not performed this pass — see Gate E.

### 2. P4 — A3/D3 prompt identity and durability decision implemented

Decision and full provenance table:
[`docs/v2-16-architecture-decisions-2026-12-16.md`](../../v2-16-architecture-decisions-2026-12-16.md).

- **Unresolved question:** how to identity a prompt frame, what to do with
  prompts that cannot be proven owned, and what policy applies across process
  death (D3 deferred through X1).
- **Chosen policy:** live republish is supported by X1; app-side prompt
  persistence for recovery is not used; prompts are owned only when the frame's
  `session_id` matches exactly one currently active execution on the current
  engine generation. Missing/foreign/multiple/stale-generation prompts are
  **ambiguous**: visible state, never attached to the answer dialog, never
  auto-answered/auto-denied, only explicit Stop/workspace cancel or engine
  ceiling. Process-death rows reconcile fail-closed, and orphan republished
  prompts remain ambiguous.
- **Implementation:**
  - `execution/PromptIdentity.kt` — pure correlation (`PromptOwner`,
    `PromptVerdict.Owned/Ambiguous`) with reason codes.
  - `ChatViewModel.awaitStream`: correlates both `permission_request` and
    `question_batch_request`; owned prompts carry provenance
    (`PendingQuestion.sessionId/toolCallId`, `PermissionRequest` fields) and
    persist `tool_call_id` to `executions.prompt_ref`; ambiguous prompts set
    `ChatUiState.ambiguousPrompt` (snackbar via `ChatViewState.NoticeView`) and
    are not answerable.
  - `ExecutionDao.recordPromptRef` / `ExecutionStore.recordPromptRef`: guarded
    live-row-only exact identity write.
  - `ExecutionReconciler`: removed the D3 deferral branch; ambiguous rows with a
    prompt reference stay visibly `AMBIGUOUS` across restarts
    (`recovery:send_ambiguous_prompt_unrecoverable`).
- **Tests:** `PromptIdentityTest` (owned, missing session, zero/multiple owners,
  stale generation, orphan); `ExecutionTerminalPersistenceTest` prompt-ref
  exact/live-only guard; `ExecutionReconcilerTest` updated restart policy test.
- **Residual:** X1 post-implementation real-device republish matrix not rerun;
  answer lost-ack read-back confirmation/multi-choice-free-text remains the
  existing manual-retry/error surface (not auto-retried).

### 3. P4 — D4 long-run clock contract resolved and implemented

- **Problem:** the single 60 s × 4 busy-extension budget cancelled a healthy
  `sleep 260` bash tool at 240 s because Crush v0.100.0 emits no bash progress
  frames; only `agentInfo().isBusy` is observable.
- **Chosen policy:** named bounded wait per tool class, engine busy as liveness,
  no unbounded class:
  `MODEL_RESPONSE` 5m, `NETWORK` 5m, `CODE_EDIT` 10m, `TOOL` 10m,
  `BUILD_TEST` (build/test/install/package bash commands) 25m, `LONG_SHELL`
  (other bash, includes `sleep 260`) 30m. Silent + engine not busy/unprobeable
  cancels immediately with distinct named reasons; exceeding a class budget
  cancels with `wait_budget_exceeded:<class>` and a user-visible bubble reason;
  parked prompts keep the separate 10m `PROMPT_WAIT_MS`; user Stop/transport/
  host-lifecycle/cancellation paths remain distinct and unchanged.
- **Implementation:** `execution/RunWaitPolicy.kt`; wired into
  `ChatViewModel.awaitStream`; awaiting state projected through
  `ChatUiState.waitingNote` → `RunView.waitingNote` → header status
  (`"Awaiting <class> (engine busy)"`), cleared on frame/run end.
- **Tests:** `RunWaitPolicyTest` pins healthy `sleep 260` survival at 240/260 s,
  per-class classification/budgets/cancel reasons, distinct not-busy and
  unprobeable reasons, and boundedness of every class.
- **Residual:** pure-policy host tests; integrated fake-clock ChatViewModel
  boundary test, real 20-minute device task, and A4 send-timeout snapshot split
  remain in the register.

### 4. Branch protection (Gate F) — configured and verified

- Repository permission verified: `viewerPermission: ADMIN`, public repo.
- Actual check-run name on `096a866`: **`gate`** (confirmed via commits/check-runs; also the CI job name).
- Branch protection applied to `v2-16-planning-baseline` via GitHub API:
  required status checks `contexts=["gate"]`, `strict=true`,
  `enforce_admins=false`, no required PR review (branch remains directly
  pushable by admins), force pushes/deletions disallowed.
- Read-back verification: branch endpoint returns `protected=true`; protection
  endpoint returns `required_status_checks.contexts=[gate]`, `strict=true`,
  `enforce_admins.enabled=false`.
- Scope note: `main` branch protection was left unchanged per "do not modify
  main"; Gate 7 (signing/listing/submission) remains owner-deferred.

## C. V2.16 gate matrix (recomputed this pass)

| Gate | Status | Evidence | Remaining work |
|---|---|---|---|
| **A — Architecture** | **PARTIAL** | D7 container-owned controllers + production Chat-tab switch allowed + tests; A3 strict correlation/ambiguous refusal/provenance + tests; D3 policy implemented in reconciler; D4 per-class bounded wait policy + tests (`docs/v2-16-architecture-decisions-2026-12-16.md`) | Real-engine device navigation; post-impl X1 device prompt matrix; A3 lost-ack/read-back residual; integrated/device long-run D4 row and A4 snapshot split |
| **B — Persistence** | **PARTIAL** | Durable cancellation lifecycle + CANCELLING recovery + prompt-ref guarded write from prior/current passes; Room-backed tests; fail-closed UNKNOWN | Device pre-ACK/pre-cancel-ack crash-point injection still not performed; no durable history probe for `SENT_UNCONFIRMED`; mutation probes for new guards not run |
| **C — Security** | **PARTIAL** | Host egress policy hardened + tests; P1 auth-before-DNS/token/tunnel limits; API 29 Keystore instrumented archived; secret scans | API 30+/StrongBox hardware compatibility evidence unavailable (no device; logs absent) — UNVERIFIED/BLOCKED hardware; tunnel slots still acquired before auth (10s bounded residual); API35 cross-UID evidence unavailable |
| **D — Regression** | **PASS** | Branch-protection-gated CI run on this pass's implementation commit + full JVM/Robolectric gate; prior 3 manual mutation probes retained; tests strengthened (navigation switch, prompt identity, wait policy, reconciler) | New guards have deterministic unit/fault tests but not separate manual mutation runs |
| **E — Device validation** | **PARTIAL** | API 29 prior instrumented/R17/P2/seam evidence; API 35 prior R17/P2 evidence; API 35 instrumented logs absent → UNVERIFIED | Real-engine navigation continuity on hardware (phone connected but Crush app lock gate requires owner biometric/PIN unlock) NOT PERFORMED; API33 cancellation; tablet/foldable; spoken TalkBack; RTL; real LMK; StrongBox/API30+ Keystore |
| **F — CI / release** | **PARTIAL (CI + required check PASS; Gate 7 owner-deferred)** | Branch CI run `49874162011` @ `21eda1b` SUCCESS incl. pinned engine fetch/verify, full gate, engine-inclusive APK verify/provenance; branch protection configured on `v2-16-planning-baseline` with required check `gate` (strict; read-back verified `protected=true`); prior main CI green | Gate 7 signing/listing/submission remains owner-deferred; `main` protection left unchanged per do-not-modify-main |
| **G — Documentation** | **PASS** | This report + decisions doc + ownership/event/UX/register + matrix/GATE-REPORT/README/CLAUDE updated; historical claims corrected not rewritten | Keep counts/CI run IDs aligned with final commit |

**Sub-gate detail:**

- **A3 Prompt identity/orphan policy:** host implementation done; X1 device matrix + lost-ack answer read-back residual → PARTIAL.
- **D3 Prompt durability:** decision resolved + implemented fail-closed; live republish path retained; device post-impl matrix not repeated → decision closed, verification partial.
- **D4 Long-run contract:** decision resolved + pure policy tests; integrated/device long-run verification pending → decision closed, verification partial.
- **D7 Execution ownership:** host PASS (container controllers, production Chat switch allowed, lease/controller tests); real-engine device row UNVERIFIED.
- **B reachability:** local CANCELLING/prompt-ref persistence verified with Room; pre-ACK crash-point injection device cells not performed.
- **C Keystore/StrongBox:** API 29 archived; API 30+/StrongBox UNVERIFIED; no weakening.
- **F CI:** branch run green on implementation commit `21eda1b`; required check `gate` enforced via branch protection (configured and read-back verified: `protected=true`, contexts `[gate]`); Gate 7 owner-deferred.

## D. Test results, gate and CI (final)

- Full host gate (`gate-master-2026-12-16.log`): **145 suites / 1,297 tests /
  0 failures / 0 errors / 0 skipped** (per-XML census), `BUILD SUCCESSFUL in
  36m 49s` including both APKs and `lintRelease` (0 errors / 1 pre-existing
  warning); branch CI run on `21eda1b` also passed the full four-task gate
  including engine-inclusive APK verification.
- Census change vs prior **143 suites / 1,287 tests**: +2 suites
  (`RunWaitPolicyTest` 4, `PromptIdentityTest` 4) and +2 tests in existing
  suites (`AppContainerChatControllerStoreTest` 1 → 2, production
  binding-switch lease test; `ExecutionTerminalPersistenceTest` 15 → 16,
  guarded `prompt_ref` write) → **145 suites / 1,297 tests**.
- Targeted verification (`verify-p4.log`): 8 selected suites, 0 failures
  (`RunWaitPolicyTest` 4, `PromptIdentityTest` 4, `ExecutionReconcilerTest` 13,
  `ExecutionTerminalPersistenceTest` 16, `ChatControllerNavigationTest` 1,
  `ChatViewStateTest` 30, `RunHandleTest` 17, `ChatContentGateTest` 8);
  `AppContainerChatControllerStoreTest` new case ran in the full gate/CI.
- Local full gate: **145 suites / 1,297 tests / 0 failures / 0 errors / 0
  skipped**; `BUILD SUCCESSFUL in 36m 49s`; debug APK 103,817,160 bytes,
  androidTest 316,701 bytes, lint 0 errors / 1 pre-existing warning.
- Branch CI on implementation commit `21eda1b` (`android-ci`, run
  **`49874162011`**, event push, 2026-12-16T18:37:47Z): **completed/success**;
  steps: pinned engine v0.100.0 fetch success, four-task gate success,
  engine-inclusive APK verify success, provenance manifest success.
  URL: `https://github.com/sadi21863-bit/crush-android-client/actions/runs/49874162011`.
  Local full gate `gate-master-2026-12-16.log`: **BUILD SUCCESSFUL in 36m 49s**
  (95 tasks; 145 suites / 1,297 tests / 0 failures / 0 errors / 0 skipped;
  debug APK 103,817,160 bytes engine-inclusive, androidTest APK 316,701 bytes,
  `lintRelease` 0 errors / 1 pre-existing warning). This
  docs-only follow-up commit is marked `[skip ci]`; CI evidence applies to
  implementation commit `21eda1b`.

## E. Unresolved issues / blockers (summary; full list in register)

1. **Real-engine navigation continuity on hardware — UNVERIFIED.** Device
   `bbf8ca69` (API 29, v0.100.0 engine available) is connected on the launcher,
   but Crush's app-lock overlay requires owner biometric/PIN unlock; no
   unattended unlock path exists. Host evidence: `ChatControllerNavigationTest`
   + new production binding-switch lease test. Next: owner unlocks the app,
   import/select the test folder, run a long task and traverse Code → Chat →
   Settings → Projects → reopen → Code; capture app.log/screens.
2. **API 35 instrumented + StrongBox/API 30+ Keystore — BLOCKED hardware/logs.**
   The prior claim has no archived logs; no API 30+ device is attached this
   pass. API 29 Keystore remains evidenced.
3. **Device validation rows — BLOCKED/UNPERFORMED:** API 33 cancellation
   lifecycle (no device), real LMK (no root/deterministic trigger), tablet/
   foldable hardware, spoken TalkBack transcript, RTL locale.
4. **Pre-ACK/cancel-ack process-death crash-point device injection — NOT
   PERFORMED.** Host Room/guarded-transition tests cover reachable rows;
   deterministic host crash-point harness around the real send kernel remains
   a next step (no claim that DB return alone proves persistence).
5. **A3 lost-ack read-back semantics** — existing manual-retry/error surface;
   X1 proven only for `yes_no` textual read-back; add explicit read-back/
   ambiguous-submission handling.
6. **D4 integrated/device long-run task + A4 snapshot budget split** — pure
   policy tested; real 20-minute task and split send budget not run.
7. **New-guard mutation probes** — not performed (historical 3 probes retained).
8. **Gate 7 release signing/listing** — owner-deferred.

## F. Final verdict

**V2.16 HARDENING PARTIALLY COMPLETE.**

Architecture decisions A3/D3/D4 and the production Chat-tab navigation veto
are resolved and host-implemented/tested; the full host gate and gated branch
CI are green on the implementation commit. V2.16 is not declared complete
because required hardware/device evidence (real-engine navigation row,
API 33/35 matrix, StrongBox/API 30+, tablet/TalkBack/RTL/LMK), the device
crash-point campaign, and the remaining A3/A4 verification items are still
outside the verified evidence set. Nothing above is waived or hidden behind
the green unit-test/CI result.
