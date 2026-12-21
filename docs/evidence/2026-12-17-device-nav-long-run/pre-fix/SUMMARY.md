# 130-second navigation run — defect found on device (pre-fix, 2026-12-17)

This run was performed on the API 29 Redmi `bbf8ca69` with the app built
from implementation commit `21eda1b` (APK sha256
`EA4FAEE7B412F14FFE837041D0BC3E4F083A9E5E2E902CB3514A66ECBBC779C3`).
It was intended as the 2+ minute companion to the 12-second navigation PASS
(`../2026-12-17-device-nav-continuity/`). Instead it exposed a live defect on
returning to the project while a long bash task was still running.

## Setup

- Project: `crush-device-test`, instance `p317750f6`, session `02495cb5`,
  engine Crush v0.100.0 (`2my2izixtou8`), model DeepSeek V4.1 Flash 1214 via
  `opencode-go`, AUTO_APPROVE.
- Prompt sent at 16:29:24 from the project chat:
  `Use the bash tool to run this command: sleep 130 && echo LONG_NAV_DONE > long-nav-proof.txt . Wait for the command to finish, then reply exactly LONG_NAV_DONE.`
- The engine started the bash tool in the background after 1.0 s
  (`tool_result` 16:29:32.221, `job_output` 16:29:34.875); the 130 s job
  completed later (proof written 16:31:39).

## Navigation while the run was active

At 16:30:17–16:30:23 the script navigated **Code → Crush Chat → Settings →
Crush Code (Projects) → crush-device-test (reopen) → Code** while the bash
job was still running. Screenshots: `screens/long-nav-{1,2,3,4}*.png`.

The navigation itself preserved the run (no duplicate send, no cancel/stop,
0 `onCleared`/`controller cleared`), and the job finished with
`long-nav-proof.txt = LONG_NAV_DONE` (16:31:39) and engine `RUN_COMPLETE` at
16:31:44.245. **But the durable completion was lost:**

- At 16:30:23.753, returning to the project logged:
  ```
  ChatViewModel: event transport identity change -> <datadir>/com.crush.mobile/files/crush-p317750f6.sock; rebuilding connection
  ExecutionController: invalidated key=p317750f6 source=adapter.close epoch=2
  ExecutionEventAdapter: feed key=p317750f6 type=RUN_COMPLETE attribution=CONFIRMED epoch=2
  A2: replay Stale for run=edf59c63-e4c1-484a-8879-e2f080ad64c4; evidence invalidated
  ```
  The feed saw `RUN_COMPLETE` but the declaration had been retired by the
  rebuild, so the durable write was rejected as stale.
- Device Room query after the run:
  - row `run_id=edf59c63-e4c1-484a-8879-e2f080ad64c4`,
    `execution_id=a64edb35-994e-4ed6-bbd8-ee9f14f0d683`,
    **`phase=UNKNOWN`**, **`terminal_reason=recovery:replay_stale`**,
    `ack_state=ACKED`.
  - Navigation consistency still let the engine complete (`RUN_COMPLETE`
    delivered, proof file created, final UI showed `LONG_NAV_DONE` and
    returned to ready), but the execution record was **not** `COMPLETED` —
    a false UNKNOWN caused solely by navigation.

## Root cause

1. **Deferred revocation not cancelled on return.** While a run was in flight
   on an earlier navigation (16:22), the binding switch to Chat deferred the
   project connection's revocation until the run ended. When that run ended
   at 16:22:25 the deferred flush stopped the project reader, even though the
   user was already back on the project. The connection stayed in
   `STOPPED` state afterwards; the next run used the per-turn fallback stream.
2. **Reattach treated as engine invalidation.** On the next navigation return
   during a live run (16:30:23), the connection registry had no entry for the
   project, so `ChatViewModel.attachEventStream` took its rebuild path,
   called `adapter.close(instanceKey)` (firing `EngineInvalidationProbe`
   `adapter.close`, bumping the epoch and retiring active declarations) and
   marked the live run UNKNOWN before recreating the reader.

## Fix (code commit follows)

- `ExecutionEventAdapter.attach`: a same-socket / current-epoch attach reuses
  the existing reader and reclaims registry ownership; stale-epoch/identity
  replacement retires old declarations without firing a new invalidation
  probe; fresh attach preserves live declarations.
- `ConnectionRegistry.attach`: reclaiming the same live registration cancels
  only that registration's pending deferred revocation; older pending stops
  still flush.
- `ChatViewModel.attachEventStream`: reattach/reclaim of a current same-socket
  reader calls adapter.attach (reclaim) instead of `adapter.close`; only a
  genuine transport identity change fires the invalidation probe.
- Tests added in `ConnectionRegistryTest` (+2) and `ExecutionEventAdapterTest`
  (+3).

A post-fix rerun on the same device is recorded under `post-fix/`.
Pre-fix evidence: `logs/applog-1629-1633.txt` (48 lines), screenshots above.
