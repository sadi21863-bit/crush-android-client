# Real-engine navigation continuity — device PASS (2026-12-17)

This closes the P0 device row left UNVERIFIED in the 2026-12-16 master
hardening report.

## Environment

| Fact | Value |
|---|---|
| Device | Redmi Note 7 Pro (`violet`), **API 29**, serial `bbf8ca69` (physical device; personal phone, data/key preserved) |
| App | engine-inclusive debug APK built from implementation commit `21eda1b` (size 103,817,160 bytes; sha256 `EA4FAEE7B412F14FFE837041D0BC3E4F083A9E5E2E902CB3514A66ECBBC779C3`), installed with `adb install -r` over the existing app |
| Engine | Crush **v0.100.0**, build `2my2izixtou8`, go1.27.1, android/arm64 (Running, generation 1 for the project instance) |
| Project | `crush-device-test`, `/storage/emulated/0/Download/crush-device-test` (imported via internal-storage root SAF tree; `No approved configuration` / allow gate) |
| Instance / session | `p317750f6` / `02495cb5` |
| Permission mode | `AUTO_APPROVE` (existing user setting on this phone) |
| Model / provider | DeepSeek V4.1 Flash 1214 via `opencode-go` |

## Procedure (one connected UI automation script)

1. Opened the project session `chat` and sent:
   `Use the bash tool to run this command: sleep 12 && echo NAV_DONE > nav-proof.txt . Wait for the command to finish, then reply exactly NAV_DONE.`
2. Waited for the app log to show the run declaration before navigating:
   `16:22:07.313 ExecutionEventAdapter: declare key=p317750f6 run=25591b00-cb52-44d1-8f96-7824cfc1afab exec=a22a34df-00ea-412a-a4ec-46d36ebf1652 generation=1 ... session=02495cb5`
3. While the run was active, navigated **Code → Crush Chat → Settings → Crush Code
   (Projects) → crush-device-test (reopen) → Code**.
4. Captured screenshots at each step, then waited for the bash command's proof
   file and the final conversation state, and pulled the device `app.log`.

## Result — **PASS**

- **Same run, no duplicate, no cancel:** log window has exactly **1**
  `declare key=p317750f6`; **0** lines containing cancel-request/stop/requesting
  engine cancel; **0** `onCleared` and **0** `controller cleared`; **1** bash
  `tool_call observed`; **1** `feed key=p317750f6 type=RUN_COMPLETE` and **1**
  `ExecutionController: confirmed ... run=25591b00... type=RUN_COMPLETE`.
- **Execution continued across navigation:** the legacy Chat tab separately
  booted its own `""` instance at 16:22:07.883 (expected first-open bootstrap
  of the legacy chat controller; its own `onCleared` not logged for the
  project), while project instance `p317750f6` stayed on its original
  execution. Returning to `crush-device-test` showed the live conversation
  (`running bash sleep 12 && echo NAV_DONE > nav-proof.txt && cat nav-proof.txt`,
  `Thinking`, `Stop`) while the run was still in flight.
- **Final result correct:** bash completed with engine duration **12,084 ms**;
  proof file `/storage/emulated/0/Download/crush-device-test/nav-proof.txt`
  contains `NAV_DONE`; final UI shows the user prompt, completed `bash
  sleep 12 …` row (12.1s), and assistant reply `NAV_DONE` with Send re-enabled
  at 16:22:25.
- **No unintended stop notice:** final UI has no stop/quarantine notice.

## Evidence

- `screens/nav-1-chat.png` — Crush Chat destination during the project run
  (legacy controller starting on its own instance; project run untouched).
- `screens/nav-2-settings.png` — Settings destination.
- `screens/nav-3-projects.png` — Projects destination showing both imported
  projects.
- `screens/nav-4-reopened.png` — reopened `crush-device-test` chat showing the
  same active run (`bash sleep 12 …` running, `Stop` visible).
- `screens/nav-5-final.png` — completed run with `NAV_DONE`.
- `logs/applog-nav-continuity-2026-12-17.txt` — device `app.log` window
  `16:22:00–16:22:59` (61 lines), including declaration, activity, and terminal
  confirmation.

## Follow-up 130-second run (same day) found and fixed a defect

The 12-second row above passed on the initial build because the project's event
reader was still registered during that switch. A second, 130-second run on the
same build exposed a **deferred-revocation / transport-reclaim defect**: on a
later navigation return the connection registry had already dropped/stopped the
project reader at the previous run's end, so returning to the project during a
live run called `adapter.close`, bumped the invalidation epoch and turned the
real completion into durable `UNKNOWN / recovery:replay_stale`. Fixed in
`ConnectionRegistry.attach`, `ExecutionEventAdapter.attach` and
`ChatViewModel.attachEventStream`; post-fix rerun on the same API 29 device
**PASSED** with `phase=COMPLETED / terminal_reason=confirmed_completion`, no
invalidation/close, and the same 130 s proof. Full evidence:
[`../2026-12-17-device-nav-long-run/pre-fix/SUMMARY.md`](../2026-12-17-device-nav-long-run/pre-fix/SUMMARY.md)
and
[`../2026-12-17-device-nav-long-run/post-fix/SUMMARY.md`](../2026-12-17-device-nav-long-run/post-fix/SUMMARY.md).

## Not claimed / limits

- One 12-second bash run in AUTO_APPROVE; not a 20-minute task and not ASK-mode
  prompt parking (separate D4/X1 device rows).
- Device clock was 16:22 local; PC logs were pulled via
  `run-as com.crush.mobile tail`.
- The test project remains on the personal phone (no uninstall/wipe/cleanup
  performed); owner key/data preserved.
