# Manual guard-mutation probes — 2026-12-21 (host)

Targeted host mutation probes for six guards added in the 2026-12-16/18
hardening passes. Each guard was broken one at a time in a temporary,
uncommitted working tree; each mutation was expected to make its targeted
test fail. All six were detected.

| Fact | Value |
|---|---|
| Date | 2026-12-21 |
| Code baseline | `c9c6d13` sources on `v2-16-planning-baseline` (docs HEAD `b40191f`); no production change shipped |
| JVM / build | JBR **25.0.3** (`C:\Program Files\Android\Android Studio\jbr`), Gradle 9.8.0, `--offline` |
| Command | `gradlew :app:testDebugUnitTest --tests … six classes … --console=plain --offline` |
| Result | **`BUILD FAILED in 28m 8s` — intentional**: **46 tests completed, 7 failed, 0 errors, 0 skipped** |
| Cleanup | All six mutations were reverted; working tree clean at commit `docs(evidence): mutation probes ...`; no code/APK change |

## Mutations and failures

| # | Guard | Temporary mutation | Failing test (expected) |
|---|---|---|---|
| 1 | `RunWaitPolicy` — `job_output` waits on the 30-minute `LONG_SHELL` budget | `SHELL_JOB_WAIT_TOOLS = emptySet()` | `RunWaitPolicyTest > job_output waiting on a backgrounded shell uses the long shell budget` — expected `LONG_SHELL` but was `TOOL`; also `ChatViewModelAwaitLoopTest > job_output wait survives the old generic 10 minute tool budget and cancels at 30 minutes` |
| 2 | `CrushSession.ensureAgentReady` — refuse init while engine is busy | `if (current?.isBusy == true)` → `if (false && …)` | `BootstrapOrderTest > ensureAgentReady refuses to replace a busy coordinator` — busy engine falsely reported ready after skipped init |
| 3 | `QuestionReadback` — only a matching `User answered: yes/no` line confirms | `if (observed == expectedWord)` → `if (true)` | `QuestionReadbackTest > mismatched value or wrong tool call is not confirmed` — expected `NotConfirmed`, was `Confirmed` |
| 4 | `isPublicDestination` — IPv6 `fc00::/7` unique-local refusal | disabled the ULA test (`if (false)`) | `DestinationPolicyTest > ipv6 unique-local link-local mapped and embedded private ranges are refused` — `IPv6 fc00::1 must be refused` |
| 5 | `ExecutionStore.markCancelConfirmed` — persist the exact confirmed reason | wrote `"confirmed_cancelled"` instead of `detail` | `ExecutionTerminalPersistenceTest > cancel lifecycle persists CANCELLING before the POST and a confirmed idle outcome` — expected `cancel_confirmed_idle` but was `confirmed_cancelled` |
| 6 | `ChatViewModel.PROMPT_WAIT_MS` — separate 10-minute parked-prompt ceiling | `600_000L` → `300_000L` | `ChatViewModelAwaitLoopTest > parked prompt keeps its separate 10 minute ceiling` — `prompt ceiling is 10 minutes` |

## Scope

- This supplements, but does not replace, the repository gate
  (**152 suites / 1,335 tests / 0 failures** on unchanged `c9c6d13`) or the
  historical three manual probes. It is targeted manual mutation evidence for
  six guards, not an automated mutation-testing framework or exhaustive
  coverage of every test.
- Raw evidence:
  - [`logs/mutation-probes.log`](logs/mutation-probes.log) — full Gradle output
  - [`xml/`](xml/) — six JUnit XML files from this intentional failure run
  - [`mutation-probes.patch`](mutation-probes.patch) — the six temporary source
    mutations exactly as applied
