# UI evidence - compact Code transcript, distinct surfaces (2026-12-12)

Owner feedback rounds:

1. bash/tool cards consumed too much vertical space; the reasoning display
   looked like Crush Chat rather than opencode; opening a session started at the
   OLDEST message.
2. Crush Chat and Crush Code must look DIFFERENT; tapping a project must go
   straight to its sessions list (the "Open Code chat" sheet was confusing).
3. Correction: the compact reasoning style belongs to **Crush Code only** -
   Crush Chat keeps its own reasoning presentation.

Implemented in `ChatContent.kt`, `ToolActivity.kt`, `ChatListContent.kt`,
`ProjectsContent.kt`, `ProjectsScreen.kt`, `NavGraph.kt`.

## Crush Code transcript

1. **One-line compact tool rows** (`ToolRow`): status glyph, tool name, a JSON-free
   one-line detail (`detailLine`, prefers path, then the command, then the
   description, bounded with an ellipsis), duration, chevron. No Surface card,
   no 3 dp gaps.
2. **No auto-expand** while running; a running call no longer owns the screen
   with pretty-printed JSON. A hand-opened row collapses again when the call
   finishes (this was a real bug: the old `remember { tool.isRunning }` left
   finished calls permanently expanded).
3. **Bounded expansion**: args/output/error in a `heightIn(max = 240.dp)`
   scroll box.
4. **opencode-style `Thinking` row (Crush Code only)**: a plain single line with
   chevron instead of a tinted card. **Crush Chat keeps the labelled
   "Reasoning" card** - the two surfaces serve different purposes and are
   pinned separately by tests. Both keep Collapsed/Expanded semantics and a
   240 dp bound on the expanded body.
5. **Code sessions are denser**: message gap 4 dp (not 12), flat assistant prose
   (no bubble) in project sessions, tighter user bubble padding.
6. **Open at the newest message**: the first non-empty transcript of a session
   jumps to the last item (`scrollToItem(lastIndex)`), then the near-bottom
   follow rule takes over. Switching sessions re-arms the jump; the transcript is
   cleared on switch, so stale content cannot be jumped into.

## Distinct Chat vs Code surfaces

- **Chat list**: title "Crush Chat", subtitle "Conversations - no tool access",
  rows led by the conversation icon (Forum) in the muted tone.
- **Code sessions**: title is the project label, subtitle "Agent sessions -
  files and commands", rows led by the folder icon in the accent colour.
- Both lists remain driven by the same projection and action sink; only the
  presentation differs.

## Projects open their sessions directly

Tapping a project row now performs the trust-gated bind and opens that project's
Code sessions list. The intermediate project-home sheet ("Open Code chat" /
"Review changes") is deleted. Review remains reachable from the Code session
list's top bar, so no capability was lost.

## "Use this plan in Code" is Chat-only

The message actions row under a completed assistant reply offers Copy, Save as
Markdown and (Crush Chat only) "Use this plan in Code". A chat hands a plan INTO
Code; inside Crush Code the chip would hand a plan to the surface already in
use, so it is hidden there while Copy/Save stay. Pinned by two transcript tests
(chip present in Chat, absent in Code).

Pinned by tests:

- 5 JVM tests for `ToolActivity.detailLine`;
- transcript + accessibility tests now cover BOTH reasoning styles: ChatPool
  renders "Reasoning", Project renders "Thinking", each with collapsed/expanded
  semantics;
- `ProjectsContentTest`: a row tap calls `onOpen` directly and neither "Open
  Code chat" nor "Review changes" exists;
- `ChatListContentTest`: each mode asserts its own purpose subtitle.

## Screenshots (device, API 29)

- `before-bash-card-expanded.png` - the old transcript: a completed bash call
  still rendering its full pretty-printed JSON, because nothing collapsed it
  after the run finished.
- `after-compact-tool-rows.png` - one line per call (`write /path/...`), one
  line per reasoning block ("Thinking"), flat assistant prose (Code).
- `after-bounded-expansion.png` - a hand-expanded row scrolls inside a bounded
  240 dp box.
- `after-opens-at-latest.png` - a 59-message session opened directly at the
  newest reply instead of the oldest message.
