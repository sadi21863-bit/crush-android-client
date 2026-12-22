# 130-second navigation run — post-fix device PASS (2026-12-17)

Re-run of the same row that found the deferred-revocation / transport-reclaim
defect in `pre-fix/`.

| Fact | Value |
|---|---|
| Device / API | Redmi Note 7 Pro `bbf8ca69`, **API 29**, physical device (data/key preserved) |
| App | debug APK built from the fix working tree: 103,818,116 bytes, sha256 `0DF5DA56AEAB6520C40BA94F5DDF74B3B85F6F8BB350AF1D4DDAE29124A2918D`, installed `-r` |
| Engine | Crush v0.100.0 (`2my2izixtou8`), generation 1 |
| Project / instance / session | `crush-device-test` / `p317750f6` / `02495cb5` |
| Permission mode | `AUTO_APPROVE` (existing device setting) |
| Model / provider | DeepSeek V4.1 Flash 1214 via `opencode-go` |

## What changed before this run

The reattach/reclaim fix (see `pre-fix/SUMMARY.md`):

- `ExecutionEventAdapter.attach` reuses a current same-socket reader and
  reclaims registry ownership; only a stale-epoch/identity replacement retires
  old declarations, and it does not fire a new invalidation probe.
- `ConnectionRegistry.attach` clears pending deferred revocations belonging
  to the same re-registered connection.
- `ChatViewModel.attachEventStream` reclaims a current same-socket reader
  instead of calling `adapter.close`.
- Regression tests: `ConnectionRegistryTest` 26→28, `ExecutionEventAdapterTest`
  12→15.

## Procedure and result — **PASS**

1. Opened the recovered project session and sent:
   `Use the bash tool to run this command: sleep 130 && echo LONG_NAV_DONE2 > long-nav-proof2.txt . Wait for the command to finish, then reply exactly LONG_NAV_DONE2.`
   (Send 17:21:42; declaration at 17:21:44.238; bash `tool_call observed` at
   17:22:03.608; bash backgrounded after 1.0 s; `job_output` call at 17:22:07.899.)
2. While the 130 s job was live, navigated **Code → Crush Chat → Settings →
   Crush Code (Projects) → crush-device-test (reopen) → Code** (17:22:02–17:22:10)
   and captured screenshots at each step.
3. Waiting in the reopened conversation: at 17:23:08 and 17:24:08 the app
   logged `stream silent 60s/120s ... engine reports busy - Awaiting tool
   execution (engine busy) (budget 10m)` and **did not cancel**.
4. The bash job wrote `/storage/emulated/0/Download/crush-device-test/long-nav-proof2.txt`
   = `LONG_NAV_DONE2` at 17:24:12. Engine `RUN_COMPLETE` arrived at 17:24:17.120
   and displayed `LONG_NAV_DONE2` with Send enabled / Stop gone (screenshot).
5. Device `app.log` window `17:21–17:24` (98 lines):
   - **1** `declare key=p317750f6 run=80de55e6-7a63-4fe4-9837-736e6e4147b0 ...`
   - **1** `tool_call observed instance=p317750f6 name=bash run=90339964`
   - **0** `invalidated key=p317750f6`, **0** `adapter.close`, **0**
     `recovery:replay_stale`
   - **1** `feed key=p317750f6 type=RUN_COMPLETE attribution=CONFIRMED epoch=0`
   - **1** `ExecutionController: confirmed key=p317750f6 id=f1206d28... run=80de55e6... type=RUN_COMPLETE`
   - **0** stop/cancel lines, **0** controller-cleared lines.
6. Device Room query after the run:
   - execution `f1206d28-1432-4634-9ccb-6780f9396a5e`,
     run `80de55e6-7a63-4fe4-9837-736e6e4147b0`
   - **`phase=COMPLETED`**, **`terminal_reason=confirmed_completion`**,
     `ack_state=ACKED`, generation 1.
   - (The pre-fix row `a64edb35-…` remains `UNKNOWN / recovery:replay_stale`
     and was shown in the recovery banner after reinstall as expected; it was
     not rewritten by this run.)

## Evidence

- `screens/postfix-nav-1-chat.png` — Crush Chat tab while the job runs.
- `screens/postfix-nav-2-settings.png` — Settings tab.
- `screens/postfix-nav-3-reopened-running.png` — reopened project showing the
  live 130 s bash row (`running | 001`).
- `screens/postfix-nav-4-final.png` — completed turn with `LONG_NAV_DONE2`.
- `logs/applog-1721-1724.txt` — device `app.log` window (98 lines).
- `logs/postfix-final-ui.xml` — final UI hierarchy after completion.

## Limits

- One API 29 device, AUTO_APPROVE, 130 s bash task; not the 20-minute task or
  ASK-mode prompt-park matrix. API 33/35 remain unverified for this fix.
- The full host gate rebuilt the same sources and produced the identical debug
  APK: **103,818,116 bytes, sha256
  `0DF5DA56AEAB6520C40BA94F5DDF74B3B85F6F8BB350AF1D4DDAE29124A2918D`**
  (`gate-reattach4-2026-12-17.log`, `BUILD SUCCESSFUL in 26m 16s`; census 145
  suites / 1302 tests / 0 failures; branch CI run **`50065036187` SUCCESS on
  `b4c56ba`**; log+census copied under
  `docs/evidence/2026-12-17-device-nav-long-run/`) and the device ran the exact APK artifact of this gate (see
  `../gate-reattach4-2026-12-17.log` and `../gate-reattach4-census-2026-12-17.txt`).
