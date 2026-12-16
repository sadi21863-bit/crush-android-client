# V2.16 remaining work register (audit 2026-12-16)

**Baseline:** `v2-16-planning-baseline` @ `0bbafee` plus the 2026-12-16 audit
(`096a866`/`12dda09`) and the 2026-12-16/17 master hardening pass (`21eda1b`).
Every open item has a named reason and an acceptance step; none is silently
treated as complete.

## A. Gate dispositions after this audit

| Gate | Disposition | Evidence / reason | Next validation step |
|---|---|---|---|
| **A** Architecture | **PARTIAL (A3/D3/D4 decisions closed + host implemented 2026-12-16)** | D7 screen ownership fixed (container-scoped per-instance controllers; `ChatControllerNavigationTest`, including production Chat-switch binding change while a lease is held); **A3/D3 resolved** per `docs/v2-16-architecture-decisions-2026-12-16.md`: strict session+generation prompt ownership, visible ambiguous refusal without answer/auto-deny, guarded `prompt_ref` persistence, process-death fail-closed reconciliation (`PromptIdentityTest`, `ExecutionTerminalPersistenceTest`, updated D3 reconciler test); **D4 resolved:** named bounded per-tool-class waits replace the 240s global budget, healthy `sleep 260` survives, awaiting status projected to header (`RunWaitPolicyTest`); MainActivity no longer vetoes Chat tab during a running project | Real-engine navigation on device (app lock requires owner unlock; not run this pass); post-implementation X1 prompt re-publish device matrix; A3 lost-ack/read-back multi-choice residual; integrated fake-clock/device long-run task + send-timeout snapshot split (A4 remainder) |
| **B** Persistence/crash consistency | **PARTIAL (improved)** | Pre-ACK ordering source-verified; durable CANCELLING/confirmed/UNKNOWN cancel transitions added (`ExecutionTerminalPersistenceTest` + `ExecutionCancellationTest` additions); fail-closed recovery pinned | Device crash-point injection for pre-ACK/pre-cancel-ack cells; pre-ACK confirmed fault injection; durable recovery of a real CANCELLING row after process death |
| **C** Security & compatibility | **PASS on host egress policy + API 29 Keystore evidence; PARTIAL overall** | Destination policy tightened (IPv6 ULA/documentation/Teredo/6to4/NAT64 + full IPv4 special-use table; `DestinationPolicyTest`); P1 auth-before-DNS/token/tunnel limits covered by `EngineProxyConnectTest`; host-side tunnel-slot acquisition still precedes auth (unauthenticated slot occupancy bounded 10 s — accepted DoS residual); StrongBox/API 30+ Keystore compatibility has **no archived instrumented evidence** (API 35 instrumented logs previously claimed are absent) | Add API 30+ / StrongBox compatibility test on real hardware (assert reported backing/fallback; archive logs); consider auth-before-slot handshake or lower unauthenticated handshake cap before release; archive API 35 cross-UID evidence |
| **D** Regression | **PASS (host gate); PARTIAL on mutation evidence for new guards** | Full JVM/Robolectric gate green after this pass; navigation ownership, tool output replay and cancel durability pins added; historical manual mutation evidence retained for 3 unchanged guards | Add mutation probes for the new durable-cancel / destination-policy / controller-ownership guards; re-run full gate |
| **E** Android device validation | **PARTIAL** | API 29: instrumented 6 classes/15 tests (2026-12-05, archived); R17 survival matrix; P2 cancel lifecycle + fault seam; real Stop/reconcile/recreation; post-fix row 2 notice. API 35 R17 + P2 cancellation lifecycle measured 2026-12-15; **API 35 instrumented logs previously claimed are not in the archive → reclassified UNVERIFIED** | Re-run/attach API 35 instrumented logs; API 33 cancellation lifecycle; tablet/foldable hardware; spoken TalkBack transcript; RTL locale; real LMK; real-engine navigation continuity on API 29 (deferred controller survives engine-backed 2+ min task) |
| **F** CI / release | **PARTIAL (CI + branch protection PASS; Gate 7 deferred)** | Workflow fetches/verifies pinned v0.100.0 engine; main green (`49295170100` @ `0290844`). Branch CI **run `49874162011` @ `21eda1b` SUCCESS (2026-12-16)** incl. engine fetch/tests/lint/APK-inclusive verify/provenance. Branch protection configured on `v2-16-planning-baseline`: `protected=true`, required check **`gate`**, strict, `enforce_admins=false` (actual check-run name `gate` verified) | Gate 7 (signing/listing/submission) remains owner-deferred; `main` protection unchanged per do-not-modify-main |
| **G** Docs integrity | **PASS (after corrections)** | Corrected stale seam "unimplemented" claim, unsupported API 35 instrumented row, API 30+ Keystore conflict, and false private-storage copy; historical records preserved with dated corrections | Keep counts/index in sync with each gate run |

## B. Open product/UX work (prioritized)

| # | Item | Acceptance |
|---|---|---|
| 1 | Compact active-run strip (state, elapsed, Stop, quarantine notice) in conversation and list | Host/Compose tests + device screenshot; state comes from `RunLeaseRegistry`/`ExecutionController`, no second cancel path |
| 2 | Step-grouped activity timeline with host-observed vs agent-authored attribution and timestamps | Event map gaps closed for available message parts; no fabricated events; Compose tests |
| 3 | First-class run history screen backed by `ExecutionStore` | Room-backed list/detail (state, session, reason code, recovered), stable across process death; tests |
| 4 | Persist Review history/diffs and use tool-result diff metadata | Durable cards survive restart; guarded revert still byte-equality checked; tests |
| 5 | Prompt lost-ack / read-back follow-through after A3 implementation | Add read-back confirmation or explicit ambiguous-submission outcome for answer POST failure; X1 matrix repeated post-implementation. (D3 policy itself is decided and implemented 2026-12-16; see architecture-decisions doc.) |
| 6 | Integrated D4 long-run verification and A4 remainder | Fake-clock tests at the ChatViewModel loop boundary + real 20-minute device task; split workspace snapshot out of send budget (A4); verify awaiting/cancel reasons. (D4 per-class policy is decided and pure-tested 2026-12-16; see architecture-decisions doc.) |
| 7 | Multi-step assistant prose accumulation | Each new assistant step appends/structures prose instead of replacing the bubble; replay test |
| 8 | Diagnostics active-run/lease detail + engine log viewer | Read-only masked diagnostics; device/host tests |

## C. Explicit non-goals unchanged

No engine replacement/fork, no AgentLabs, no Termux prerequisite, no
reintroduced Chat→Code handoff subsystem, no old minted project-repository
model, no fake thinking/progress, no speculative generic UI framework, no
weakening cancellation/security/recovery for convenience.
