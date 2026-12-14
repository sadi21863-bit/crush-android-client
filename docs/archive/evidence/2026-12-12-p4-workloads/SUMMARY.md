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
---

# P4 from-scratch project - blank folder authored entirely by the agent (2026-12-12)

Device: Redmi Note 7 Pro, API 29, serial `bbf8ca69`. Repo `650e4f1`+.
Provider/model: `opencode-go` / `deepseek-v4.1-flash`.
Project: `/storage/emulated/0/Download/fromscratch` - created empty by the
verifier (`mkdir` only), imported through the app's own folder picker, then
opened as a Code session. No file in the tree existed before the agent ran.

## Task

Build from scratch a POSIX `sh` CLI `wordfreq.sh`:

- `sh wordfreq.sh FILE [N]` prints the N most frequent words as `count word`
- case-insensitive, punctuation ignored, default N = 3
- `tests/run.sh` with a fixture and assertions
- `README.md`
- the project must pass `sh tests/run.sh`

## Timeline (device log)

| time | event |
|---|---|
| 13:19:58 | prompt sent |
| 13:20:40 | bash |
| 13:20:43-51 | write wordfreq.sh, fixture, more writes |
| 13:21:01 | write README.md requested |
| 13:21:06 | that write failed (permission answered by an outside tap) |
| 13:21:39 | retried write succeeded (user selected Always) |
| 13:21:40 | **RUN_COMPLETE** - but `tests/run.sh` did NOT exist |
| 13:22 | verifier found the suite missing; tool itself tested manually |
| 13:23:0x | **user sent "continue"** |
| 13:23:20 | edit tests/run.sh |
| 13:23:22 | bash: run the suite (1.9 s, failed=false) |
| 13:23:31 | **RUN_COMPLETE** (+90 -0 across 2 files) |

## Independent verification (device, not the agent's report)

```text
$ cd /sdcard/Download/fromscratch && sh tests/run.sh
ok   - default N is 3
ok   - explicit N=5
ok   - N beyond vocabulary prints every word
ok   - case and punctuation are folded together
ok   - ties break alphabetically
ok   - tied top words keep alphabetical order
ok   - punctuation-only file yields no words
ok   - empty file yields no words
ok   - N=0 prints nothing
ok   - short words sharing letters stay separate
ok   - no arguments exits 2
ok   - too many arguments exits 2
ok   - non-numeric N exits 2
ok   - negative N exits 2
ok   - missing file exits 1
ok   - directory argument exits 1

16 passed, 0 failed
```

The tool was also exercised against a verifier-authored fixture
(`tests/check.txt`, added after the run):

```text
$ sh wordfreq.sh tests/check.txt
3 apple
2 banana
1 cherry
$ sh wordfreq.sh tests/check.txt 2
3 apple
2 banana
$ sh wordfreq.sh nope.txt
wordfreq.sh: not a regular file: nope.txt
```

## What the verdict is, and is not

**It is**: an empty folder became a working, tested, documented CLI, written
entirely by the agent through the app's tools. Every file was created by the
agent; nothing was seeded. The final suite is real (16 assertions over default
N, explicit N, case/punctuation folding, tie ordering, empty input, argument
validation, missing file and directory).

**It is not** a clean one-turn success. On the FIRST turn the agent ended with
RUN_COMPLETE having created `wordfreq.sh`, the fixture and `README.md` but NOT
the requested `tests/run.sh` - a premature completion claim. The run only became
complete after the owner typed "continue", whereupon the agent wrote the suite
and ran it. One write was also denied by an accidental tap and had to be
retried. Both facts are recorded because "completed" from an agent is a claim,
not evidence: the verdict rests on the verifier's own run of the suite.
---

# P4 workload 3 - extended refactor in a real project (2026-12-12)

Project: `logscan` (POSIX sh + awk), in `crush-device-test/logscan`. Permissions
were temporarily set to AUTO-APPROVE for the refactor, then reverted to ASK
(the session list shows the setting description; the revert was verified).

Task: refactor so filter and count share one parser, add `--exclude LEVEL` in
both modes, keep all tests passing, add tests for the new flag alone and in
combination with `--level` and `--json`, update README.

## Result

| measurement | value |
|---|---|
| duration | **1 min 50 s** (send 13:51:28 -> RUN_COMPLETE 13:53:18) |
| files changed | **6** (`+150 -41`, engine-reported) |
| tool calls | not captured - the app log rotated when the app was later restarted; exact per-call count is therefore NOT MEASURED |
| permission prompts | 0 (AUTO-APPROVE) |
| final state | `RUN_COMPLETE / CONFIRMED` (`run=e535d237`) |

## Independent verification (device)

The agent's own suite grew from 14 to **30** assertions for this feature set
(the `--top` and date work below added more), all `PASS`:

```text
PASS exclude-line-count
PASS exclude-drops-level
PASS exclude-keeps-other-levels
PASS exclude-unknown-level-is-noop
...
PASS json-exclude-total
ALL PASS
```

The refactor is real, not a flag bolted on:

- `lib/filter.awk` and `lib/count.awk` were replaced by ONE `lib/scan.awk`
  (mode/level/exclude/json passed with `-v`);
- `logscan` dispatches both modes through it (`-f "$lib/scan.awk"`).

Behaviour checks against the fixture (verifier-run):

```text
$ sh ./logscan --count --exclude WARN tests/fixture.log
INFO 2
ERROR 2
$ sh ./logscan --level ERROR --exclude ERROR tests/fixture.log | wc -l
0
$ sh ./logscan --count --json --exclude WARN tests/fixture.log
{"level":"INFO","count":2}
{"level":"ERROR","count":2}
```

---

# P4 workload 4 - interrupted and resumed (2026-12-12)

This workload used the same project and a bigger feature (`--since` / `--until`
date filters, validation, tests, README). The engine was killed **mid-run** via
the debug fault bridge, then the app and the agent were resumed.

## Interruption (measured)

| time | event |
|---|---|
| 14:30:14 | prompt sent |
| 14:30:36 .. 14:31:39 | **7 tool calls**: write, write, bash, edit, bash, view, multiedit |
| 14:31:40 | `kill_engine` fired (debug bridge) |
| 14:31:42 | `ExecutionController: invalidated key=p2f254b81 source=debug.kill_engine epoch=2` |
| 14:31:47 | `EngineSupervisor: engine unhealthy; restarting` |
| 14:31:48 | `starting attempt 1` |
| 14:31:51 | `engine Running after 2886ms` |
| (never) | **no RUN_COMPLETE for run 399720bd** |

The interrupted turn was **not** reported as completed. The session list then
showed "4 recovered runs need your decision", i.e. the interrupted run was
recorded for review rather than silently discarded or claimed done.

## Recovery defect found and FIXED (2026-12-12)

After the kill, **every** new session on the restarted engine wedged on
"Starting the agent..." with:

```text
ChatViewModel: current-session report failed after 4 attempts: HTTP 409
on /v1/workspaces/<id>/current-session?client_id=...: {"message":"client not attached"}
```

Reproduced **2/2** after engine kills (14:12 and 14:34); a cold restart
recovered. Root cause (measured, not guessed): every Crush run reports the
SENTINEL port 1, so a supervisor restart produced
`Running(port = 1)` indistinguishable from the dead instance and
`bindEngine`'s `p != port` rebind check never fired. The workspace id is minted
per engine PROCESS (the path is the durable identity), so the app kept
addressing a workspace the new process had not created; the client attach that
`current-session` needs never existed. The events-stream retry window (4 x
500 ms = 2 s) was also shorter than the SSE reconnect ladder (cap 10 s).

Fix:

- `EngineRebind.needsReset(boundPort, reportedPort, boundGeneration,
  currentGeneration)` - a pure decision (4 JVM pins) that treats a GENERATION
  change (bumped on every successful engine start) as a rebind even when the
  port is the same sentinel `1`.
- `ChatViewModel.bindEngine` uses it: generation change -> drop the dead
  workspace/session/port handles and re-bootstrap on the new process.
- `reportCurrentSession` keeps the attach race retry but widens it to
  4 quick + 8 slower attempts (~12 s), still fire-and-forget.

Measured after the fix (same process, no cold restart, idle engine kill at
18:25:34):

```text
18:25:42 W/EngineSupervisor: engine unhealthy; restarting
18:25:46 I/EngineSupervisor: engine Running after 2400ms
18:25:46 D/ChatViewModel: bindEngine state=Running(pid=-1, port=1, ...)
18:25:46 D/WorkspaceManager: open: permissionWire=normal ... yolo=false
18:25:46 I/CrushSession: ensureAgentReady: ... agent/init ok; is_ready=true
18:25:48 I/ChatViewModel: current-session reported: 31e01b28
```

The UI returned to `fromscratch - ready` on its own, and a real turn sent
afterwards completed with the reply `OK` (screenshot m4). This closes the
workload-4 recovery gap; the earlier cold-restart resume below is kept as the
historic record.

The resume section below was performed BEFORE the fix, via a cold restart.

## Resume (measured)

After a cold restart (fingerprint unlock) the same session reopened and the
agent was asked to run the suite and finish anything missing:

| time | event |
|---|---|
| 14:46:21 | resume prompt sent |
| 14:46:26 .. 14:46:53 | view, multiedit, bash x3 (one 6.8 s) |
| 14:46:58 | **RUN_COMPLETE / CONFIRMED** (`run=673837f1`) |
| 14:46:59 | file changes `+59 -11` across 1 file (2 unreadable) |

The resumed run also added the full validation suite. Independent verification:

```text
$ sh tests/run.sh
...
PASS since-after-every-line
PASS until-before-every-line
PASS count-with-since
PASS count-with-until-drops
PASS json-with-since
PASS top-with-since
PASS bad-since-feb-29-non-leap
PASS good-since-feb-29-leap
ALL PASS
```

```text
$ sh ./logscan --since 2026-12-12 tests/fixture.log | wc -l     -> 5
$ sh ./logscan --since 2026-12-13 tests/fixture.log | wc -l     -> 0
$ sh ./logscan --until 2026-12-11 tests/fixture.log | wc -l     -> 0
$ sh ./logscan --count --since 2026-12-12 tests/fixture.log
INFO 2 / WARN 1 / ERROR 2
$ sh ./logscan --since 2026-13-99 tests/fixture.log
logscan: bad date: 2026-13-99 (want YYYY-MM-DD)   (exit 2, pinned by the suite)
```

Note: the interrupted `multiedit` had already landed the feature and the suite
passed even before the resume; the resume's work was verification plus a real
`+59 -11` addition (README/tests/robustness). A resumed turn is a NEW turn, and
its completion claim was checked independently - not inferred from the process
having restarted.
