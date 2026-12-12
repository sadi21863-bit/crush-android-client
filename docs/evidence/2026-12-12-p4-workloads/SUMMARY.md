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
