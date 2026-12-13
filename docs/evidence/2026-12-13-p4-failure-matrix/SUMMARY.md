# P4 failure matrix - live agent runs under injected failures (2026-12-13)

Device: Redmi Note 7 Pro, **API 29**, serial `bbf8ca69`.
App: `com.crush.mobile` (debug), AUTO-APPROVE temporarily enabled for the matrix.
Engine: **Crush v0.100.0**, bundled `libcrush.so`.
Project: `/storage/emulated/0/Download/crush-device-test` (imported folder),
with the real `logscan` suite (`sh logscan/tests/run.sh`) as the workload.
Provider/model: `opencode-go` / `deepseek-v4.1-flash` (no credentials recorded).

## Why this matrix exists

The P4 recovery claims were previously proven only for an idle or

uninterrupted engine. This matrix puts a **real running turn** through the six

host-level failures the app is expected to survive, and records for each cell:

- whether the app process and the project engine survived,
- whether the turn still confirmed `RUN_COMPLETE` durably,
- whether recovery invented a completion (it must not),
- whether tool work was duplicated.

Every cell used a fresh Code session and the same prompt shape:

```text
Run sleep 40. Then run sh logscan/tests/run.sh.
Then create logscan/cellN.txt containing CELLN-<NAME>.
Then reply DONE.
```

The `sleep 40` widened the injection window; the suite and the marker file made

the turn do observable work before and after the injected event.

## Results

| # | injected failure | app / engine pid | run outcome | marker | verdict |
|---|---|---|---|---|---|
| 1 | Wi-Fi + mobile data disabled mid-`sleep 40` | both unchanged | `RUN_COMPLETE` 07:22:10, no duplicate calls | `CELL1-NETWORK` | **PASS** |
| 2 | `ExecutionForegroundService` stopped from inside the app (`stop_fgs`) | both unchanged (2414 / 2544); service record gone | `RUN_COMPLETE` 08:02:30 | `CELL2-FGS-STOP` | **PASS** |
| 3 | `am send-trim-memory com.crush.mobile RUNNING_CRITICAL` during a 40 s bash call | both unchanged | `RUN_COMPLETE` 08:07:17, bash `EXIT=0` | `CELL3-TRIM` | **PASS (proxy)** |
| 4 | Bound workspace folder moved away for ~41 s mid-run | both unchanged | `ls` surfaced `failed=true`, run recovered, `RUN_COMPLETE` 08:10:06 | `CELL4-DETACH` | **PASS** |
| 5 | HOME then `am kill com.crush.mobile` mid-run | survived (2414 / 2544); FGS stayed `isForeground=true` | `RUN_COMPLETE` 08:12:38 | `CELL5-AMKILL` | **PASS** |
| 6 | `crash_app` fault mid-run (real uncaught crash) | **both died** (23980 / 24053 gone) | relaunch reconciled the row to `UNKNOWN`, never COMPLETED | none (no `cell6.txt`) | **PASS (fail-closed)** |

All five marker files were re-read from the device at the end of the matrix:

```text
-rw-rw---- 14 2026-12-13 07:21 cell1.txt   CELL1-NETWORK
-rw-rw---- 15 2026-12-13 08:02 cell2.txt   CELL2-FGS-STOP
-rw-rw---- 11 2026-12-13 08:07 cell3.txt   CELL3-TRIM
-rw-rw---- 13 2026-12-13 08:10 cell4.txt   CELL4-DETACH
-rw-rw---- 13 2026-12-13 08:12 cell5.txt   CELL5-AMKILL
```

`cell6.txt` **does not exist**, which is the expected result: the app crashed

before the marker was authored, and the restart did not silently re-run the turn.

## Cell notes

### 1 - network loss

Wi-Fi and mobile data were disabled while `sleep 40` was in flight, then

restored. The turn continued against the already-open provider stream, confirmed

`RUN_COMPLETE`, wrote `cell1.txt`, and produced no duplicate tool call.

### 2 - foreground-service termination

`am stop-service` from the shell is refused on API 29 (`Permission Denial`,

non-exported service) and `run-as` fails with `INTERACT_ACROSS_USERS`, so a

debug-only `stop_fgs` fault was added to `FaultBridgeActivity`. It logged

`stop_fgs requested stopped=true`; afterwards no `ExecutionForegroundService`

record remained. The in-flight run was unaffected. One write in this cell failed

transiently and the model retried it legitimately - agent behaviour, not a

duplicate execution by the app.

### 3 - memory trim

`am send-trim-memory ... RUNNING_CRITICAL` was delivered while the 40 s bash

call was running; the call returned `EXIT=0` and the run confirmed. A same-level

trim before the run had been refused ("Unable to set a higher trim level than

current level"), so the mid-run delivery was possible only after resetting the

level. **This is a trim-pressure proxy, not a low-memory-killer kill; a real LMK

kill remains NOT-PERFORMED** (by policy, to avoid an unrecoverable device state).

### 4 - workspace detach

The bound folder was renamed to `crush-device-test-away` for about 41 s. The

agent's `ls` observed `failed=true`; after the folder was restored the run

recovered and confirmed. No completion was inferred from the failed call.

### 5 - `am kill`

HOME was pressed, then `am kill com.crush.mobile` was issued. Android honours

the foreground service: both the app and the engine survived, the FGS record

stayed `isForeground=true`, and the turn confirmed. The app was brought back with

the documented LAUNCHER-intent nudge.

### 6 - app death (the only fail-closed cell)

`crash_app` killed the app process mid-run; the project engine died with it

(pid 24053 gone). There was therefore **no evidence source left**: the engine

socket and the run's terminal frame died with the process group.

After relaunch and fingerprint unlock:

```text
11:24:55 I/A2: reconcile rows=12 unsent=0 ambiguous=0 unknown=12 lost=0
         completed=0 failed=0 deferred=0
```

The crashed run's row:

```text
execution a55b29d3-618e-4eaa-8d5f-d4c22d7add49
phase=UNKNOWN reason=recovery:evidence_unavailable ack=ACKED generation=1
```

This is the required outcome: **not COMPLETED** (the turn never confirmed),

**not LOST** (the submission is known), and no fabricated terminal reason. A

fresh session on the restarted engine then completed normally

(`run=5a81dd81`, `RUN_COMPLETE` 11:29:53, reply `DONE`), proving the relaunch

was not a one-way trip.

## Defect found and fixed by cell 1

The first cell exposed a real starvation bug, not a test artifact.

After an engine restart bumped the adapter epoch (1 -> 3), the reused event

reader kept the old epoch. `feed` rejected every frame it delivered, silently,

while the UI stayed alive through per-run channels. The turn rendered "DONE"

but its execution row stayed `SUBMISSION_ACKNOWLEDGED`.

Fix:

- `ExecutionEventAdapter.attach()` now rebuilds a connection when the existing

  reader's epoch differs from the key's current epoch (same socket path is not

  enough).
- `isConnectionCurrent(key)` exposes the check; `ChatViewModel.attachEventStream`

  reuses a reader only when it is current.
- Pin: `staleReaderIsNotCurrentAndReattachRestoresDelivery` in

  `ExecutionEventAdapterTest`.

Device proof after reinstall: the poisoned row `7825db70` was reconciled on cold

start to `UNKNOWN / recovery:evidence_unavailable` (`rows=11 unknown=11`), and

every later cell confirmed durably. Without this fix the last three cells would

have looked green in the UI while confirming nothing.

## Limits (stated, not hidden)

- **API 29 only.** The API 33/35 host matrices already cover keep-alive and FGS
  type enforcement, but those runs did not carry this agent workload.
- **Cell 2 uses a debug fault**, not a system-initiated service kill; the shell
  cannot stop a non-exported service on this ROM.
- **Cell 3 is a trim proxy.** No LMK kill was induced.
- **Cell 6 required a human fingerprint** at the biometric gate after the crash;
  the relaunch itself was automated.
- Per-cell tool-call counts were not captured for every cell (the app log is
  rewritten across reinstalls). Duplicate work is asserted from the absence of a
  second marker and from the single confirmed run per cell, not from a retained
  call ledger.
- The engine dying with the app in cell 6 is a measured fact for this debug
  process group, not a guarantee across Android versions.

## Verdict

P4's live-turn failure rows are **MET on API 29**: five survival scenarios

confirmed the same turn durably, and the one unrecoverable scenario (app death)

reconciled to `UNKNOWN` with `recovery:evidence_unavailable` instead of

inventing a completion. The epoch-starvation defect found along the way is fixed

and pinned.
