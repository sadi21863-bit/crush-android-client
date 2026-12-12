# UI evidence - compact Code transcript and open-at-latest (2026-12-12)

Owner feedback: bash/tool cards consumed too much vertical space; the reasoning
display looked like Crush Chat rather than opencode; opening a session started
at the OLDEST message.

Implemented in `ChatContent.kt` / `ToolActivity.kt`:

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
4. **opencode-style `Thinking` row**: a plain single line with chevron instead
   of a tinted rounded card; expanded reasoning is bounded and scrollable.
5. **Code sessions are denser**: message gap 4 dp (not 12), flat assistant prose
   (no bubble) in project sessions, tighter user bubble padding.
6. **Open at the newest message**: the first non-empty transcript of a session
   jumps to the last item (`scrollToItem(lastIndex)`), then the near-bottom
   follow rule takes over. Switching sessions re-arms the jump; the transcript is
   cleared on switch, so stale content cannot be jumped into.

Pinned by 5 new JVM tests (`ToolActivityParserTest`): bash detail is the
command, file tools show the path, multi-line commands collapse to one line,
output is bounded with an ellipsis, malformed args never crash or render JSON.
The pre-existing reasoning tests were updated from the old `Reasoning` label to
`Thinking` (the disclosure's Collapsed/Expanded semantics are unchanged).

## Screenshots (device, API 29)

- `before-bash-card-expanded.png` - the old transcript: a completed bash call
  still rendering its full pretty-printed JSON, because nothing collapsed it
  after the run finished.
- `after-compact-tool-rows.png` - one line per call (`write /path/...`), one
  line per reasoning block ("Thinking"), flat assistant prose.
- `after-bounded-expansion.png` - a hand-expanded row scrolls inside a bounded
  240 dp box.
- `after-opens-at-latest.png` - a 59-message session opened directly at the
  newest reply instead of the oldest message.
