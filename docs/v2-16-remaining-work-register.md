# V2.16 remaining work register (audit 2026-12-16)

**Baseline:** `v2-16-planning-baseline` @ `0bbafee` (plus this audit's commits on
the same branch). Every open item has a named reason and an acceptance step;
none is silently treated as complete.

## A. Gate dispositions after this audit

| Gate | Disposition | Evidence / reason | Next validation step |
|---|---|---|---|
| **A** Architecture | **PARTIAL** | D7 screen ownership fixed (container-scoped per-instance controllers; `ChatControllerNavigationTest`); P1–P4 host-pass; A3/D3 prompt identity/durability policy and D4 long-run clock contract are **open owner decisions**, not implemented | Owner decides D3/A3 policy and D4 clock contract; then implement prompt provenance/ambiguous handling and per-clock contract with tests; run device navigation row |
| **B** Persistence/crash consistency | **PARTIAL (improved)** | Pre-ACK ordering source-verified; durable CANCELLING/confirmed/UNKNOWN cancel transitions added (`ExecutionTerminalPersistenceTest` + `ExecutionCancellationTest` additions); fail-closed recovery pinned | Device crash-point injection for pre-ACK/pre-cancel-ack cells; pre-ACK confirmed fault injection; durable recovery of a real CANCELLING row after process death |
| **C** Security & compatibility | **PASS on host egress policy + API 29 Keystore evidence; PARTIAL overall** | Destination policy tightened (IPv6 ULA/documentation/Teredo/6to4/NAT64 + full IPv4 special-use table; `DestinationPolicyTest`); P1 auth-before-DNS/token/tunnel limits covered by `EngineProxyConnectTest`; host-side tunnel-slot acquisition still precedes auth (unauthenticated slot occupancy bounded 10 s — accepted DoS residual); StrongBox/API 30+ Keystore compatibility has **no archived instrumented evidence** (API 35 instrumented logs previously claimed are absent) | Add API 30+ / StrongBox compatibility test on real hardware (assert reported backing/fallback; archive logs); consider auth-before-slot handshake or lower unauthenticated handshake cap before release; archive API 35 cross-UID evidence |
| **D** Regression | **PASS (host gate); PARTIAL on mutation evidence for new guards** | Full JVM/Robolectric gate green after this pass; navigation ownership, tool output replay and cancel durability pins added; historical manual mutation evidence retained for 3 unchanged guards | Add mutation probes for the new durable-cancel / destination-policy / controller-ownership guards; re-run full gate |
| **E** Android device validation | **PARTIAL** | API 29: instrumented 6 classes/15 tests (2026-12-05, archived); R17 survival matrix; P2 cancel lifecycle + fault seam; real Stop/reconcile/recreation; post-fix row 2 notice. API 35 R17 + P2 cancellation lifecycle measured 2026-12-15; **API 35 instrumented logs previously claimed are not in the archive → reclassified UNVERIFIED** | Re-run/attach API 35 instrumented logs; API 33 cancellation lifecycle; tablet/foldable hardware; spoken TalkBack transcript; RTL locale; real LMK; real-engine navigation continuity on API 29 (deferred controller survives engine-backed 2+ min task) |
| **F** CI / release | **MET for `main` + branch CI; branch protection absent; PARTIAL policy** | Workflow fetches/verifies pinned v0.100.0 engine and main is green (`49295170100` @ `0290844`, 2026-12-14). At audit baseline, branch `v2-16-planning-baseline` had **no runs/no PR/no branch protection** (verified via `gh run list`/`gh pr list`/branch-protection API 404); workflow now triggers on branch pushes + `workflow_dispatch`; **run `49853546722` @ `096a866` SUCCESS (4m0s)** incl. engine fetch/tests/lint/APK-inclusive verify/provenance | Branch protection / required status check still absent; Gate 7 (signing/listing/submission) remains owner-deferred |
| **G** Docs integrity | **PASS (after corrections)** | Corrected stale seam "unimplemented" claim, unsupported API 35 instrumented row, API 30+ Keystore conflict, and false private-storage copy; historical records preserved with dated corrections | Keep counts/index in sync with each gate run |

## B. Open product/UX work (prioritized)

| # | Item | Acceptance |
|---|---|---|
| 1 | Compact active-run strip (state, elapsed, Stop, quarantine notice) in conversation and list | Host/Compose tests + device screenshot; state comes from `RunLeaseRegistry`/`ExecutionController`, no second cancel path |
| 2 | Step-grouped activity timeline with host-observed vs agent-authored attribution and timestamps | Event map gaps closed for available message parts; no fabricated events; Compose tests |
| 3 | First-class run history screen backed by `ExecutionStore` | Room-backed list/detail (state, session, reason code, recovered), stable across process death; tests |
| 4 | Persist Review history/diffs and use tool-result diff metadata | Durable cards survive restart; guarded revert still byte-equality checked; tests |
| 5 | Prompt provenance + ambiguous-prompt state (A3) after D3 decision | D3 owner decision recorded; provenance fields in `PendingQuestion`/`ExecutionEntity.promptRef`; ambiguous prompts cannot be answered; tests from X1 matrix |
| 6 | Long-run clock contract (D4/A4) | Owner decision on total run ceiling/per-tool-class waits; eliminate 240 s healthy-busy bash cancellation without masking wedges; fake-clock tests |
| 7 | Multi-step assistant prose accumulation | Each new assistant step appends/structures prose instead of replacing the bubble; replay test |
| 8 | Diagnostics active-run/lease detail + engine log viewer | Read-only masked diagnostics; device/host tests |

## C. Explicit non-goals unchanged

No engine replacement/fork, no AgentLabs, no Termux prerequisite, no
reintroduced Chat→Code handoff subsystem, no old minted project-repository
model, no fake thinking/progress, no speculative generic UI framework, no
weakening cancellation/security/recovery for convenience.
