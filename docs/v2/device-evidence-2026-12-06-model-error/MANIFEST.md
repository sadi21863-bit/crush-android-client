# Model-probe failure copy — pre-fix device evidence (2026-12-06)

Device: Redmi Note 7 Pro, API 29, serial `bbf8ca69`, debug build before the
`R38` copy fix. Provider `opencode-go`; the live probe returned
`probed=24 retired=12 denied=1 badKey=false` twice in a row (21:52 and 22:10),
including once after a clean force-stop + relaunch.

| File | What it shows |
|---|---|
| `01-prefix-chat-list-claims-engine-not-running.png` | The engine process was alive (`engine Running after 4239ms`, pid 18008) but the chat list says "The Chat engine is not running". |
| `02-prefix-chat-screen-starting-forever.png` | A new chat after the same failure: "Starting the agent..." with the composer disabled; the actual model verdict is never shown. |

The raw log line observed for both:
`W/ChatViewModel: no usable model: probed=24 retired=12 denied=1 badKey=false`.

After the fix and an APK reinstall the provider recovered before the new copy
could be exercised: `I/ChatViewModel: probed 2 candidate(s), using
claude-haiku-5-5 (of 30 listed)` and then `deepseek-v4.1-flash`. The failure
state therefore **did not reproduce post-fix**, and the new copy is covered by
`ChatViewStateTest` (projection) and `ChatListContentTest` (Robolectric), not by
a post-fix device screenshot. Recorded here so the distinction is explicit.
