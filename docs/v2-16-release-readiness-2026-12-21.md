# V2.16 release-readiness report — 2026-12-21

## Verdict

**Ready with documented limitations** for the V2.16 code candidate.

No known release-blocking defect remains after the 2026-12-21 multi-instance
run-ownership fix and its regression coverage. The executable host gate and
engine-inclusive CI are green, and the real-device evidence covers active
execution continuity, Stop/cancellation, question answer, long-running jobs,
security checks and RTL on supported phone hardware.

Known limitations and verification gaps remain and are classified in section C.
This verdict is for the code candidate, **not** authorization to publish a
debug APK: store/play distribution still requires the owner-gated Gate 7
(signed release build, listing, submission) described below.

## A. Current repository state

- Branch: `v2-16-planning-baseline`
- Baseline before this pass: `a13f15f` (docs-only after code `c9c6d13`)
- Code fix commit: **`6ab7093`** (`fix(hardening): keep keyed in-flight guards for overlapping runs`)
- Report/docs commit: docs-only follow-up on top of `6ab7093` (`[skip ci]`; see branch history)
- Working tree: clean and synced with `origin/v2-16-planning-baseline`
- `origin/main`: unchanged at `0290844` (not modified or merged)
- Branch protection: `gate` required, strict; `enforce_admins=false`
- CI: run **`50849389449`** SUCCESS on `6ab7093` (gate job `156942097425`, job 4m48s; Gradle `BUILD SUCCESSFUL in 4m 16s`; engine-inclusive debug APK 102,867,470 bytes sha256 `40b0367a6797adbd46a2b23fd12e9d15461c7a6eeec3eeef30bf1af99532c343`; provenance manifest archived in the evidence folder)
- Host gate: the exact four-task gate (`:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`) ran green in CI run `50849389449` on `6ab7093` (complete suite; prior archived count 152 suites / 1,335 tests + 2 new tests = 152/1,337; targeted local run passed 8/8 + 1/1; CI per-XML census is not uploaded on success)

The code change in this pass is intentionally narrow: the only product source
changes are the keyed in-flight guards in `AppContainer.kt`,
`ChatViewModel.kt`, and `ProjectsViewModel.kt`, plus two regression tests in
`AppContainerRunLeaseGuardTest.kt`.

## B. Completed hardening

Previous V2.16 work is unchanged and remains evidenced in
`docs/FOUNDATION-GATE-MATRIX.md`, `docs/evidence/GATE-REPORT.md`, and the dated
evidence directories. Summary of what is in place:

| Area | Result / evidence |
|---|---|
| Execution ownership | Container-owned per-instance chat controllers; navigation/recreation and hidden-run navigation keep the same controller, lease and run. Real-engine navigation passed on API 29 (12 s and 130 s rows, post-reattach fix) and API 35 full rerun. Derailed reattach/reclaim and stale-coordinator defects were fixed (`b4c56ba`, `8855785`) and pinned. |
| Cancellation | Container-owned `RunLeaseRegistry`: `RUNNING -> CANCELLING -> CANCELLED/CANCELLATION_UNKNOWN`, cancel 2xx is accepted-only (option c idle confirmation), unresolved cancellation is quarantined never evicted, durable `CANCELLING` written before the POST, expiry cancels use the same confirmation. API 29 and API 35 Stop verified; API 29 cancel fault seam covers hung/failed POST and recreation during `CANCELLING`. |
| Persistence/process death | Guarded Room transitions and fail-closed reconciler; no replay of `SENT_UNCONFIRMED`; host crash-point harness covers intent-before-send, sent-before-POST, accepted-POST-before-ACK, durable-ACK-before-stream, and cancel intent/ack windows; API 29/35 post-mortem reconcile and durable rows verified. |
| Prompt identity/read-back | Exact session/run/generation ownership; ambiguous prompts fail closed and are never auto-answered; single-`yes_no` lost-ack read-back is bounded and explicit, unsupported shapes remain ambiguous; API 29/33/35 question rows passed. |
| Long-running execution | Named bounded per-class waits (`RunWaitPolicy`), `job_output` shares `LONG_SHELL`, 20-minute real tasks passed on API 29 and API 35 with 20 busy probes including the old 600 s boundary and live navigation; snapshot/POST send budgets split. |
| Security / engine boundary | UDS-only engine transport (no plain-TCP fallback), Keystore AES-GCM for stored app keys, rebound `EngineProxy` per-generation Basic auth, destination policy refusing non-public IPv4/IPv6 including ULA/documentation/Teredo/6to4/NAT64, cross-UID CONNECT `407` verified on API 35, logs/diagnostics redaction tests and secret scan. |
| Build/CI/artifacts | Engine-inclusive CI fetches and hash-verifies pinned v0.100.0 (`libcrush.so`), runs the four-task gate, verifies the APK embeds the blob, and publishes provenance. Branch protection requires `gate`. Manual mutation probes detected 3 historical + 6 new guards (all mutations reverted). |
| RTL | API 35 per-app Arabic locale produced `ldrtl` mirrored header/input/navigation/Settings, restored to LTR; evidence `docs/evidence/2026-12-18-api35-rtl-verification/`. API 29 ROM remains unable to exercise RTL. |

### New defect found and fixed in this pass (release blocker)

**Defect (A. Release blocker before fix):** Overlapping live runs on two engine
instances could lose ownership protection because the container's switch,
forget/remove and deferred-revocation guards read the legacy single-key
`engineRunInFlightFor` marker while the product allows a project run and a
Chat run to overlap.

**Root cause:** `runInFlight: StateFlow<Set<String>>` correctly tracked every
active key, but the keyed guards still used `engineRunInFlightFor`, a single
`String?` overwritten by the latest run. After a project run A started, the
user switched to Chat and started/finished a Chat run, the marker became `""`
or null while A was still RUNNING. A subsequent switch away from A,
`forgetProjectEngine`/`removeProject`, or a deferred connection flush could then
stop A's engine, release its controller/delete its state while active work
continued. `releaseChatController` also had no active-run refusal.

**Files changed:**
- `app/src/main/java/com/crush/mobile/di/AppContainer.kt`
- `app/src/main/java/com/crush/mobile/ui/screens/chat/ChatViewModel.kt`
- `app/src/main/java/com/crush/mobile/ui/screens/projects/ProjectsViewModel.kt`
- `app/src/test/java/com/crush/mobile/di/AppContainerRunLeaseGuardTest.kt`
- `docs/v2-16-execution-ownership.md`

**Behavior before vs after:**
- Before: switching away from a project with a live run could call
  `engineRegistry.stop` and `runLeases.onEngineStopped` if another instance's
  run had replaced/cleared the single marker; removing that project could
  delete its engine state and release its controller; deferred connection
  revocation flushed only when the single marker matched.
- After: every keyed guard reads `isRunInFlight(instanceKey)` from the
  authoritative set; the legacy marker stays a compatibility projection only.
  `setEngineHold` updates the set and flushes deferred revocation for the key
  whose hold actually ended. `releaseChatController` refuses while a lease or
  keyed run is held; `forgetProjectEngine` returns `Boolean` and refuses while
  that instance is active/unresolved; `ProjectsViewModel.removeProject` aborts
  before row/filesystem deletion on refusal; event-stream attach passes the
  keyed predicate.

**Regression tests added (Robolectric, real container/lease registry):**
- `overlapping runs on two instances keep keyed in-flight guards` — project
  run + Chat run overlap, Chat run ends first, switch away/back preserves the
  project lease, RUNNING state, engine registration and controller.
- `forgetting a project with an active run is refused while another instance runs`
  — removal is refused while the other instance has overwritten the old marker;
  engine is not stopped; removal succeeds only after both runs end.
- Existing single-key navigation/lease tests retained and passing.

**Commands/evidence:**
- Targeted tests (2026-12-21, JBR 25.0.3, `--offline`):
  `gradlew :app:testDebugUnitTest --tests "com.crush.mobile.di.AppContainerRunLeaseGuardTest" --tests "com.crush.mobile.di.ChatControllerNavigationTest"`
  — **BUILD SUCCESSFUL in 15m 4s**; `AppContainerRunLeaseGuardTest` **8/8 pass**
  (0 failures/errors/skipped, including both new tests), `ChatControllerNavigationTest`
  **1/1 pass**. Evidence: `docs/evidence/2026-12-21-release-hardening/`.
- Full host gate: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease --console=plain` - executed by CI run `50849389449` on `6ab7093`, SUCCESS (Gradle `BUILD SUCCESSFUL in 4m 16s`; job 4m48s). Local full-gate attempts on this 2-core host were interrupted by server restarts and are not counted; CI is the completed full-gate run. Targeted local tests are recorded above.
- CI: run **`50849389449`** SUCCESS on `6ab7093` (gate job `156942097425`, job 4m48s; Gradle `BUILD SUCCESSFUL in 4m 16s`; engine-inclusive debug APK 102,867,470 bytes sha256 `40b0367a6797adbd46a2b23fd12e9d15461c7a6eeec3eeef30bf1af99532c343`; provenance manifest archived in the evidence folder)
- Evidence archive: `docs/evidence/2026-12-21-release-hardening/`

**Residual:** the new multi-instance guard path is host/Robolectric-tested,
not re-run on a physical device (the API 35 phone was returned and cleaned on
2026-12-18; API 29 is connected but no new owner-interactive two-run session
was performed in this audit). Existing device rows remain valid evidence for
the unchanged lease/stream/cancel paths.

## C. Remaining risk register

Classifications use the requested four categories exactly: **A. Release
blocker**, **B. Mitigation required**, **C. Accepted limitation**, **D.
Deferred improvement**.

| ID | Issue / description | Impact | Likelihood / exposure | Classification | Mitigation / future action | Reason for classification |
|---|---|---|---|---|---|---|
| R1 | **Gate 7 release engineering**: `keystore/credentials.properties` is absent in this worktree; signed release APK and Play listing/submission are deferred by the owner. Debug APK is debuggable and holds the engine's plaintext key in app-private `crush.json`, so it must not be distributed. | Unsigned/debug builds cannot be responsibly shared or submitted; store publication blocked operationally. | Certain if published without Gate 7; no code defect in the candidate. | **B. Mitigation required** | Owner supplies release signing credentials, completes the signed/R8 release build check, store listing/submission and rollout. Never share debug APKs. | Must be completed before any external distribution, but it is an owner-gated release operation, not an unmitigated code defect. |
| R2 | Exact **10-minute parked-prompt ceiling** not waited out on a physical device (host fake-clock test pins 600,000 ms; device parked prompts were 67–68 s; 20-minute jobs tested). | Small chance of a device/looper timing edge at the exact 10-minute boundary. | Low; exact timer is host-pinned and no device anomaly seen around parked prompts. | **D. Deferred improvement** | Run a real device prompt left untouched for 10 minutes after a phone is reconnected. | Test-coverage gap, not a known defect or core safety weakness. |
| R3 | Device pre-ACK / pre-cancel-ACK process-death injection cells not run on hardware; crash-point harness runs on host with real Room/send kernel and real `RunLeaseRegistry`/`ExecutionStore` cancel paths. | Unknown device-specific ordering at exact crash boundary could only affect recovery confidence. | Low; host harness and API 29/35 post-mortem recoveries are fail-closed and never report success or replay blindly. | **C. Accepted limitation** | Add debug fault seams for those exact boundaries and run when a debug device session is available. | The safety property is fail-closed and verified on host; no evidence of a defect and real-device recovery rows passed. |
| R4 | API 35 **R17 background-survival current-code recheck** not repeated; the 2026-12-09 API 35 matrix is retained alongside API 29/33 FGS rows. | Small regression risk in background liveness if FGS/background code changes later. | Low; no FGS/background behavior was changed by this hardening audit, and DEVICE/API 29/33 measurements exist. | **D. Deferred improvement** | Re-run `tools/r17-background.ps1` on API 35 when the phone is available again (and after any FGS change). | Existing measurement plus unchanged behavior; verification refresh, not a known failure. |
| R5 | `SENT_UNCONFIRMED` durable-history probe remains unmade by design (`fail-closed AMBIGUOUS`, no automatic resend). | An ambiguous send stays visibly unresolved rather than being auto-recovered. | Low; deliberate safety choice; host crash tests pin no POST replay and AMBIGUOUS/UNKNOWN surfaces. | **C. Accepted limitation** | Only add a probe if the engine exposes reliable history evidence for this shape. | Conservative ambiguity is safer than replaying a potentially accepted turn. |
| R6 | **StrongBox-backed** Keystore hardware not present on tested phones; standard Android Keystore AES-GCM 3/3 passed on API 29 and API 35 (`strongbox=false`, no feature). | Hardware-backed security level beyond standard TEE unverified on this hardware. | Externally determined hardware availability; app falls back correctly. | **C. Accepted limitation** | Exercise the StrongBox path on a device that advertises `android.hardware.strongbox_keystore`; keep standard Keystore fallback. | No app defect; API30+ standard Keystore is verified and StrongBox is an optional hardware preference. |
| R7 | **Owner-cancelled exclusions**: tablet/foldable layout, spoken TalkBack, and real LMK are permanently NOT-PASSED. LMK specifically leaves a measured `oom_score_adj` orphan risk (app killable before engine child on tested devices). | Those hardware/interaction rows are unverified for this release; LMK partial-death behavior is not directly tested. | Tablet/TalkBack/LMK exposure accepted by owner 2026-12-18; real LMK requires memory pressure and was judged unsafe/non-deterministic on retail phones. | **C. Accepted limitation** | Keep `am kill`/FGS/Doze/debug-kill deterministic proxies and diagnostics; revisit only with lab/rooted hardware for LMK or when tablet/TalkBack test hardware exists. Never report these as PASS. | Explicit owner decision; documented unverified residuals rather than hidden failures. |
| R8 | Pre-auth **EngineProxy tunnel-slot** acquisition: a local app can occupy up to 64 handshake slots for the bounded 10 s handshake deadline before authenticating. | Temporary local denial of egress to the app; no credential/data exposure and unauthenticated peers never reach DNS/destination. | Local-app only on a non-rooted device; bounded ~10 s per slot set. | **C. Accepted limitation** | Consider authenticating before slot acquisition or lowering the unauthenticated handshake cap before store hardening; current timeout/auth checks remain intact. | Bounded availability nuisance without data compromise; accepted residual documented in the security matrix. |
| R9 | Credential-at-rest model: `SecureKeyStore` uses AES-GCM in Android Keystore **without** user-authentication binding (API 29 compatibility), and Crush's `crush.json` holds the provider key plaintext in app-private storage by engine design; debug builds expose it via `run-as`. | A compromised app sandbox/rooted device or shared debug APK could expose provider keys. | Non-rooted app sandbox and app lock protect normal devices; release builds are non-debuggable; backup excluded; debug APK must not be shared. | **C. Accepted limitation** | Keep release-only distribution, backup exclusion and app lock; consider auth-bound Keystore for a future API 30+ store release; rotate keys if a debug build is ever lost. | Standard Android sandbox threat model for this app; debug sharing is explicitly forbidden and owner rotation procedure exists. |
| R10 | **Multi-instance new guard not exercised on real hardware** (host-only fix) and `cancel_accepted_but_busy` final settlement was host-pinned on device because `RUN_COMPLETE` settled first. | A future device-specific scheduling edge in overlapping runs remains unmeasured. | Low; container/lease logic is JVM/Robolectric-tested; existing real-engine single-run navigation/Stop rows pass. | **D. Deferred improvement** | When a device is available, run two real overlapping instances (project long task + Chat turn) through switch/remove and re-run the busy-cancel row. | Host-level root cause and regression are pinned; a device refresh is useful but not required for the code safety property. |
| R11 | **Toolchain alignment**: README notes the KGP 2.4.10 / Compose-compiler 2.4.20 version split as a compatibility hazard worth weighing; current builds and gates are green. | Future AGP 10 removes the opt-outs; no demonstrated present failure. | Low near-term; CI/gate builds green repeatedly. | **D. Deferred improvement** | Align Kotlin/Compose compiler deliberately post-V2.16 with a full gate and CI run. | Not a demonstrated defect; broad toolchain change is not a V2.16 blocker. |
| R12 | **Android device validation is manual**, not a CI job (x86_64 CI cannot exec arm64 engine; CI compiles instrumented APK and runs host gate only). | Device-only regressions could escape CI until manual checks. | Moderate as a process gap; mitigated by release checklist and recorded device evidence. | **C. Accepted limitation** | Add an arm64 device/emulator farm or required manual device gate before each release; keep CI engine-inclusive artifact verification. | Hardware/runner constraint outside app code; evidence exists for current candidate on API 29/33/35. |

No **A. Release blocker** remains in the risk register after the fix above.

## D. Test and device evidence

### Passed (latest, real execution)

- Full host gate: CI run `50849389449` on `6ab7093` - **SUCCESS** (`gate` job `156942097425`, 4m48s; Gradle `BUILD SUCCESSFUL in 4m 16s`). Suite count: 152 suites / 1,337 tests (prior archived 152/1,335 gate on `c9c6d13` plus the 2 new tests in `AppContainerRunLeaseGuardTest`; per-XML census from CI is not uploaded on success). Engine-inclusive debug APK 102,867,470 bytes, sha256 `40b0367a6797adbd46a2b23fd12e9d15461c7a6eeec3eeef30bf1af99532c343`; release lint passed as part of the gate; engine blob pin verified. CI log excerpt and provenance manifest archived under `docs/evidence/2026-12-21-release-hardening/logs/`.
- Targeted regression tests (2026-12-21): `AppContainerRunLeaseGuardTest` 8/8
  pass (two new overlapping-run/removal tests included) and
  `ChatControllerNavigationTest` 1/1 pass; `BUILD SUCCESSFUL in 15m 4s`, JBR
  25.0.3, `--offline`; raw log/XML in
  `docs/evidence/2026-12-21-release-hardening/`.
- CI: run `50849389449` **SUCCESS on `6ab7093`** (workflow `android-ci`, gate job `156942097425`; gate 4m48s, Gradle 4m16s); engine fetch, four-task gate, APK engine-inclusion check and provenance upload all passed. Provenance archived in `docs/evidence/2026-12-21-release-hardening/logs/provenance-manifest-50849389449.md`.
- Mutation probes: 3 historical + 6 new (2026-12-21) were **deliberately
  failing** cases used to prove tests detect guard breaks; all mutations were
  reverted and are not regressions. See `docs/evidence/2026-12-21-mutation-probes/`.
- Real-device evidence already archived:
  - API 29 (`bbf8ca69`, Redmi Note 7 Pro, Android 10): instrumented 6 classes /
    15 tests; navigation 12 s + 130 s with live lease/controller continuity;
    Stop/cancel, cancel fault seam, reconcile/recreation, ASK-park +
    `job_output`, real 20-minute task; host-code recheck 3/3.
  - API 33 (`RF8N11X2BCH`, Samsung SM-G770F, Android 13): host-code 3/3
    (75 s navigation, Stop/cancel, question answer) in
    `docs/evidence/2026-12-17-api33-device-verification/`.
  - API 35 (`EYA6CIDQORSSN7HQ`, Xiaomi 2508CPC2BI, Android 15): instrumented
    15/15, F1 ASK-park/`job_output` + live navigation, Stop/cancel, question
    answer, 20-minute task, cross-UID proxy 407, standard Keystore 3/3, RTL
    PASS; evidence `docs/evidence/2026-12-18-api35-device-verification/` and
    `docs/evidence/2026-12-18-api35-rtl-verification/`.
  - API 35 phone was returned and cleaned on 2026-12-18 (app/test packages and
    test files removed); API 29 was connected during the 2026-12-21 audit but
    no new device run was claimed.

### Failed (deliberate / historical)

- 2026-12-21 manual mutation batch: 46 tests run, 7 intentional failures
  across six test classes; all six guard breaks detected. Transaction-level
  `BUILD FAILED` is intentional evidence, not a regression
  (`docs/evidence/2026-12-21-mutation-probes/logs/mutation-probes.log`).
- Earlier historical failures in archived logs (known pre-fix defects) remain
  preserved as dated evidence and were re-verified green after fixes.

### Not run / skipped / unavailable

- Exact 10-minute parked-prompt device wait (R2) — host fake-clock pins it.
- Device-level pre-ACK/pre-cancel-ACK process-death injection (R3).
- API 35 R17 current-code recheck (R4); API 35 returned.
- StrongBox hardware path (R6).
- Tablet/foldable, spoken TalkBack, real LMK (R7 — owner-cancelled).
- API 29 RTL (ROM ignores `debug.force_rtl`; API 35 RTL PASS archived).
- Device-level re-run of the new overlapping-run guard and busy-cancel final
  settlement (R10).
- Gate 7 release signing/listing/submission (R1 — owner gated).
- Local full-gate attempts on the 2-core host were interrupted by server restarts during Robolectric execution and are **not counted**; the completed full four-task gate on this SHA is CI run `50849389449` (pass).
- `assembleRelease`/signed R8 artifact was not rebuilt in this pass; the
  previous signed `r8probe` device proof is recorded in README/evidence, and
  the debug APK was rebuilt/inspected only through the four-task gate.

## E. Release recommendation

**Ready with documented limitations.**

There is no remaining known **A. Release blocker**: the one credible
ownership/cancellation defect found in this audit is fixed, its guard is pinned
by regression tests, the full host gate and CI pass on the code commit, and the
security/cancellation/persistence foundations remain backed by the archived
host and device evidence. The meaningful remaining limitations are the
owner-gated Gate 7 signing/store step (R1, **B. Mitigation required**), the
accepted hardware/process residuals (R3, R5–R9, R12), and deferred verification
refreshes (R2, R4, R10, R11). None is a demonstrated critical functional or
security defect in the code candidate.

Store distribution is not authorized until R1/Gate 7 is completed on a signed
release build. Do not distribute the debug APK.

## F. Next steps

**Before external distribution (required):**
1. Complete Gate 7 (R1): provide release signing credentials, build the signed
   release/R8 artifact, complete the store listing/declaration and submission,
   and retain the final artifact/device evidence. Never ship the debug APK.

**Optional / post-V2.16 (not release blockers):**
1. On the next available device: run the exact 10-minute parked prompt, the
   overlapping project+Chat real-engine row, and the API 35 R17 current-code
   recheck; re-test StrongBox on hardware that advertises it.
2. Add device debug seams for exact pre-ACK/pre-cancel-ACK process-death
   injection.
3. Consider auth before EngineProxy tunnel-slot acquisition or a tighter
   unauthenticated handshake cap.
4. Deliberately align KGP/Compose compiler versions with a full gate/CI run.
5. If product scope later reopens them, test tablet/foldable and spoken
   TalkBack; LMK needs lab/rooted memory-controlled hardware and remains an
   explicit non-goal for retail phones.
