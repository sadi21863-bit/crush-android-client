# Current-build Stop/cancellation device re-check (2026-12-17)

| Fact | Value |
|---|---|
| Device / API | Redmi Note 7 Pro `bbf8ca69`, API 29, physical device |
| App | engine-inclusive debug APK from implementation commit `21eda1b` (103,817,160 bytes; sha256 `EA4FAEE7B412F14FFE837041D0BC3E4F083A9E5E2E902CB3514A66ECBBC779C3`) |
| Engine / model | Crush v0.100.0 (`2my2izixtou8`), DeepSeek V4.1 Flash 1214 via `opencode-go` |
| Project / instance / session | `crush-device-test` / `p317750f6` / `02495cb5` |
| Permission mode | AUTO_APPROVE (existing setting) |

## Procedure

1. Sent a new bash request: `Use the bash tool to run: sleep 30 && echo LATE > late.txt . Then reply LATE.`
2. Waited for `tool_call observed instance=p317750f6 name=bash run=1c0cfc89` (16:26:24.638).
3. Tapped **Stop** while the bash tool was running.
4. Pulled `app.log`; checked proof file and final UI.

## Result — **PASS**

- Single Stop: `stop tapped run=1c0cfc89 lease=bb50f0a3` at 16:26:25.290.
- Unwind did **not** prematurely release the lease: two
  `RunLease: unwind kept lease bb50f0a3: the container owns a stopped run`.
- One cancel requested (`run=9e27ec35`); no duplicate cancel.
- Terminal lease outcome: `lease bb50f0a3 key=p317750f6 -> CANCELLED
  (cancel_confirmed_idle)` at 16:26:25.702 (~412 ms after Stop), and
  `finalize stopped run=1c0cfc89 confirmed=true` — accepted POST alone was not
  treated as stopped; the engine idle probe confirmed it.
- No `CANCELLATION_UNKNOWN` / quarantine / `cancel NOT confirmed` in the window.
- `late.txt` was **not created**, confirming the 30-second command did not
  complete after cancellation.
- Final UI (screenshot) stayed usable with the conversation and composer.

## Evidence

- `screens/cancel-current-final.png`
- `logs/applog-cancel-current-2026-12-17.txt` — device `app.log` window
  `16:26:00–16:26:59` (15 lines).

## Limits

- Single API 29 device and a live bash cancellation; fault-seam rows
  (`arm_cancel_hang`/`arm_cancel_fail`) remain evidenced from 2026-12-15 on the
  earlier build; API 33 cancellation and device crash-point cells remain
  unperformed/unverified.
