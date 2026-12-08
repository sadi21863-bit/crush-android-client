# Documentation map

Ten documents are current. Everything else was moved to
[`archive/`](archive/) on 2026-12-08: it is kept as evidence, not guidance.
Archived files keep their original relative links; some no longer resolve.

| Current document | What it covers |
|---|---|
| [CRUSH-MOBILE-STATUS-AND-DECISIONS.md](CRUSH-MOBILE-STATUS-AND-DECISIONS.md) | Project state: commit chain, gates, agreed decisions, risk register |
| [FOUNDATION-GATE-MATRIX.md](FOUNDATION-GATE-MATRIX.md) | A–G gate disposition and R-row status: device-verified vs not performed |
| [capabilities.md](capabilities.md) | Feature ledger: works, does not work, evidence |
| [background-execution.md](background-execution.md) | Background execution: D1 decision, foreground-service design, R17 measurement and limits |
| [project-analysis.md](project-analysis.md) | Architecture, defects, capability plan |
| [ui-spec.md](ui-spec.md) | UI/UX spec and roadmap |
| [toolchain.md](toolchain.md) | Versions, AGP 10 contingency |
| [engine-acceptance-kit.md](engine-acceptance-kit.md) | Per-engine-version acceptance (T0–T3) |
| [providers.md](providers.md) | Provider ids, adding one, why OAuth is absent |
| [decisions-open.md](decisions-open.md) | Human-gated decisions and their status |

## Evidence

| Path | Contents |
|---|---|
| [`evidence/2026-12-08-r17/`](evidence/2026-12-08-r17/) | Post-FGS R17 run on API 29: screen-off, HOME, Doze and `am kill` PASS; force-stop control; LMK and API 30+ not performed |
| [`evidence/2026-12-08-r17-api33/`](evidence/2026-12-08-r17-api33/) | The same matrix re-measured on **API 33** (Galaxy S10 Lite), plus the notification-denied case, the API 31 start-rule evidence and the three harness defects that run exposed |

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
