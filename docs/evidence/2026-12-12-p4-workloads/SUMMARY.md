# P4 workload 1 - small bug fix (2026-12-12)

Device: Redmi Note 7 Pro, **API 29**, serial `bbf8ca69`.
App: `com.crush.mobile` (debug), app pid **31306**, project engine pid **31450**.
Repo: `650e4f1`. Engine: **Crush v0.100.0**, binary sha256
`326206a5d85dfcc2f6351b60776c92580e584d4411289e2506293ea22197b78e`.
Provider/model: `opencode-go` / `deepseek-v4.1-flash` (no credentials recorded).
Project: `/storage/emulated/0/Download/crush-device-test` (imported folder).

## Workload

A genuine failing test with a real bug, prepared outside the app and verified
before the agent ran:

```text
$ sh test_calc.sh
FAIL: expected 15 got 10        (baseline, exit 1)
```

`calc.sh` computed `1..N` with `while [ $i -lt $n ]` (off-by-one). The prompt was
to run the test, fix the script so the test passes, and reply with the exact
output.

## Result

| measurement | value |
|---|---|
| duration (send -> RUN_COMPLETE) | **90 s** (12:28:24 -> 12:29:54) |
| tool calls | **4** bash (test, inspect, edit, re-test) |
| tool results | 4, all `failed=false` |
| permission prompts | **4** (one per bash call; `Always` did not persist across calls) |
| user interventions | **3** approvals (one at 12:28:59, two in the poll loop) + 1 prompt send |
| files modified | **1** (`calc.sh`, engine-reported `+1 -1`) |
| duplicate tool executions | **0** |
| workspace interruptions | **0** |
| reconnects | **0** observed |
| final execution state | **RUN_COMPLETE / CONFIRMED** (`run=54acf720`) |
| event-buffer high-water / overflow | **NOT MEASURED** (no instrumentation in this build) |
| recovery time | n/a (no interruption) |
| CPU / battery | **NOT MEASURED** for this 90 s window |

## Independent verification (the acceptance criterion)

The device itself re-ran the test after the agent finished, so the claim does not
rest on the agent's own report:

```text
$ sh test_calc.sh
PASS                            (exit 0)
```

The fix is exactly the off-by-one:

```diff
-  while [ $i -lt $n ]; do
+  while [ $i -le $n ]; do
```

Side observation: the edit rewrote the file without its original indentation.
Cosmetic, recorded for completeness rather than scored.

## Limits of this row

- **One** of the four required workloads. Multi-file change, extended refactor
  and interrupted-and-resumed are **NOT PERFORMED**.
- No lifecycle scenario was exercised in this workload (screen on, app
  foreground); the API 29/33/35 R17 matrices already cover the host-level
  scenarios separately.
- Event-buffer high-water and CPU/battery were not instrumented, so they are
  listed as NOT MEASURED rather than estimated.
---

# P4 workload 2 - multi-file feature in a real project (2026-12-12)

Project: `logscan` (POSIX sh + awk log-analysis CLI), created inside the app's
bound workspace at `crush-device-test/logscan`. Baseline was prepared outside
the app and verified green (3 tests) before the agent ran, so every change below
is the agent's.

Task: add a `--json` flag that prints the `--count` tally as one JSON line per
level (fields `level`, `count`), add tests, write `README.md`, keep the existing
tests passing.

## Result

| measurement | value |
|---|---|
| duration | **7 min 7 s** (12:50:04 -> 12:57:11) |
| tool calls | `ls` 1, `bash` 12 |
| permission prompts | 11 (one per tool call; `Always` does not persist) |
| user interventions | 10 approvals + 1 prompt |
| files changed | **4** (`+163 -3`, engine-reported) |
| duplicate tool executions | 0 |
| final state | `RUN_COMPLETE / CONFIRMED` (`run=8d0479f8`) |

## Independent verification (device, not the agent's report)

```text
$ sh tests/run.sh
PASS level-filter
PASS count-error
PASS count-warn
PASS level-filter-all
PASS json-error
PASS json-warn
PASS json-info
PASS json-one-line-per-level
PASS json-shape
PASS json-sorted-set
PASS json-escapes-quote
PASS json-escapes-backslash
PASS json-with-level-ignores-level
PASS json-unknown-file
ALL PASS
```

```text
$ sh ./logscan --count --json tests/fixture.log
{"level":"INFO","count":2}
{"level":"WARN","count":1}
{"level":"ERROR","count":2}
```

The agent expanded the suite from 3 to **14** tests, including JSON escaping
(quote and backslash), a sorted-set assertion, and the `--json` + `--level`
interaction. `README.md` documents the log format and usage.

## Note on the approval loop (honesty)

The first approval loop reported 22 "approvals" that were **phantom**: it
matched a stale `pendingPermission SET` line in the log tail and tapped
coordinates that belonged to an earlier, shorter dialog. The run had in fact
been blocked on its FIRST prompt for five minutes. Corrected by (a) finding the
real button position for the taller dialog, and (b) tracking the permission
**id** so each new prompt is approved exactly once. This is recorded because it
is the same failure class the project warns about - a harness that reports
activity while measuring nothing.