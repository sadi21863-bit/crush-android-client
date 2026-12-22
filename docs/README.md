# Documentation map

The current documents are listed below. Everything else was moved to
[`archive/`](archive/) on 2026-12-08: it is kept as evidence, not guidance.
Archived files keep their original relative links; some no longer resolve. The
one entry point for dated evidence is
[`evidence/GATE-REPORT.md`](evidence/GATE-REPORT.md).

| Current document | What it covers |
|---|---|
| [CRUSH-MOBILE-STATUS-AND-DECISIONS.md](CRUSH-MOBILE-STATUS-AND-DECISIONS.md) | Project state: commit chain, gates, agreed decisions, risk register |
| [FOUNDATION-GATE-MATRIX.md](FOUNDATION-GATE-MATRIX.md) | A–G gate disposition and R-row status: device-verified vs not performed |
| [capabilities.md](capabilities.md) | Feature ledger: works, does not work, evidence |
| [background-execution.md](background-execution.md) | Background execution: D1 decision, foreground-service design, R17 measurement and limits |
| [project-analysis.md](project-analysis.md) | Architecture, defects, capability plan |
| [chatviewmodel-risk.md](chatviewmodel-risk.md) | ChatViewModel size, responsibilities, extraction order, invariants that must not move |
| [ui-spec.md](ui-spec.md) | UI/UX spec and roadmap |
| [toolchain.md](toolchain.md) | Versions, AGP 10 contingency |
| [engine-acceptance-kit.md](engine-acceptance-kit.md) | Per-engine-version acceptance (T0–T3) |
| [providers.md](providers.md) | Provider ids, adding one, why OAuth is absent |
| [decisions-open.md](decisions-open.md) | Human-gated decisions and their status |
| [v2-16-execution-ownership.md](v2-16-execution-ownership.md) | D7: screen-vs-container execution ownership, navigation interruption root cause, fix and tests (2026-12-16) |
| [v2-16-event-map.md](v2-16-event-map.md) | Engine v0.100.0 event → parser → consumer → persistence → UI map, discards and replay limits |
| [v2-16-code-ux-gap-analysis.md](v2-16-code-ux-gap-analysis.md) | Crush Code coding-agent UX and basic-workflow gap analysis + priorities |
| [v2-16-remaining-work-register.md](v2-16-remaining-work-register.md) | Gate dispositions, owners and acceptance criteria for remaining work |
| [v2-16-architecture-decisions-2026-12-16.md](v2-16-architecture-decisions-2026-12-16.md) | A3/D3-X1 prompt identity/durability and D4 long-run clock decisions with implementation/tests |
| [architecture/CORE-CHAT-CODE.md](architecture/CORE-CHAT-CODE.md) | Core/Chat/Code layer boundaries, ports, execution ownership, sharing rules, before/after structure |
| [architecture/DEPENDENCY-GRAPH.md](architecture/DEPENDENCY-GRAPH.md) | Allowed/forbidden edges, measured package imports, port/ownership diagrams, enforcement tests |
| [architecture/MIGRATION-STATUS.md](architecture/MIGRATION-STATUS.md) | Increment log, commits, build/test/lint evidence, device gap, remaining work, readiness |
| [architecture/adr/README.md](architecture/adr/README.md) | ADR index (package-first layers, feature ports, execution ownership, chat policy, boundary tests) |

## Evidence

The consolidated gate report is the index; the two newest sets stay beside it,
and older raw captures live under `archive/evidence/`.

| Path | Contents |
|---|---|
| [`evidence/GATE-REPORT.md`](evidence/GATE-REPORT.md) | **Start here.** Current test counts, docs-vs-code measurement, every evidence set with date/commits/verdict/pointer, the B2 decision, and the archive map |
| [`evidence/2026-12-12-handoff-removal/`](evidence/2026-12-12-handoff-removal/) | Chat→Code handoff removal; real v5→v6 device migration (3 projects / 32 executions preserved) |
| [`evidence/2026-12-13-p4-failure-matrix/`](evidence/2026-12-13-p4-failure-matrix/) | Six live-turn failure cells: network, FGS stop, trim, detach, `am kill`, app death (fail-closed) |
| [`evidence/2026-12-22-architecture-boundaries/`](evidence/2026-12-22-architecture-boundaries/) | Core/Chat/Code boundary refactor JVM evidence: full suite 157/1,358, lint, boundary tests, targeted regression (no device run) |
| [`evidence/2026-12-22-baseline-sync/`](evidence/2026-12-22-baseline-sync/) | `main` (`e2d7354`) merged into `chatviewmodel-split` (`2bd7574`): conflict resolution, V2.16 fix verification, boundary audit, four-task gate (JVM/build/lint; no device run) |
| [`archive/evidence/`](archive/evidence/) | Older raw evidence sets moved on 2026-12-13: R17 API 29/33/35 backgrounds, P1 cross-UID, P2 production wiring, P4 workloads, compact-UI screenshots |

## Archive

| Path | Contents |
|---|---|
| [`archive/root/`](archive/root/) | Dated research, plans, audits, outreach, baseline snapshots, dynamic autotuning |
| [`archive/v2/`](archive/v2/) | V2 programme plans, risk register, closure/hardening reports, device evidence |
| [`archive/parity/`](archive/parity/) | Per-slice parity captures and perf baselines |
| [`archive/providers/`](archive/providers/) | Per-provider deep dives (groq, hyper, opencode-zen, openrouter, …) |
| [`archive/baseline/`](archive/baseline/) | Early baseline snapshots |

High-value evidence in the archive:

- `archive/v2/device-evidence-2026-12-08-r37-c6/` — R37 C6 question/permission answer-post crash cells
- `archive/v2/device-evidence-2026-12-05/` — six-cell recovery matrix and UI matrix
- `archive/v2/closure-evidence/` — JUnit XML and gate logs for the foundation gate
- `archive/v2/V2-15-DEVICE-MATRIX-VERIFICATION.md` — API 29 instrumentation matrix
- `archive/root/dynamic-autotuning.md` — tuning design (documented, not built)
