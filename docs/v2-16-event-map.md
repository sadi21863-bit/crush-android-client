# V2.16 event map — Crush engine v0.100.0 → app consumer → persistence → UI

**Audit date:** 2026-12-16. **Baseline:** `v2-16-planning-baseline` @ `0bbafee` (engine pin v0.100.0).
Source-level mapping; no fake or speculative events. File paths are relative to
`app/src/main/java/com/crush/mobile/` unless noted.

## 1. Upstream outer event types

Decoded by `data/crush/CrushConnection.kt` (live) and `CrushEventStream.kt`
(per-turn fallback); enum in `data/crush/CrushEvent.kt:20-41`.

| Wire type | Parsed/consumed | Transform | Persisted? | Replay/recovery | UI |
|---|---|---|---|---|---|
| `message` | `CrushEvent.kt:86-236`; `ChatViewModel.kt` message branch | `role=assistant`: text/thinking/tool-call rows replace the live bubble (`RunHandle.mergeTools`); `role=tool`: `tool_result` completes matching row; sub-agent reports become report cards | In-memory `ChatUiState.messages`; finish-error durably written via `ExecutionStore.applyConfirmedFailure` | Whole-message republish only; reconnect resync via REST `openSession` history + bounded late-report poll | Bubble/reasoning/tool rows/error/report cards (`ChatContent.kt:668-1015`) |
| `run_complete` | Matching `runId` only; foreign ids counted+ignored | Finalises bubble; `cancelled=true` paints "Cancelled", not success; settles tools without invented duration | Durable via `ExecutionEventAdapter` → `ExecutionStore.applyConfirmedEvent` (COMPLETED, reason `confirmed_cancelled`/`confirmed_completion`) | History has no run_complete; lease/execution row survives restart | Finalised bubble / status (no dedicated card) |
| `permission_request` | `ChatViewModel` permission branch | `pendingPermission`; Chat pool auto-denies with system note | In-memory only | Engine persists tool result; local prompt cleared at turn end/reopen; permission republish not evidenced | Permission dialog (`ChatContent.kt:343-404`) |
| `permission_notification` | Ignored | — | — | — | — |
| `question_batch_request` | `QuestionBatchParser.parse` | `PendingQuestion` raw+parsed batch; Cancel/Answer POSTs via `QuestionOperationController` | In-memory only | Engine republishes a parked question to a new client reporting `current-session` (X1, live engine); no app persistence | Question dialog (`QuestionDialog.kt`) |
| `question_batch_notification` | Ignored | — | — | — | — |
| `session` | Ignored | Session list from REST `listSessions` | — | — | — |
| `agent_event` | Ignored by UI; run-id-bearing frame can advance durable ACKED→RUNNING | Execution progress observation | Possible lifecycle advance only | — | — |
| `config_changed` | Ignored | — | — | — | — |
| `file` | Ignored | File rail uses REST `trackedFiles` + pre-send snapshot diff | — | — | — |
| `lsp_event`, `mcp_event`, `skills_event`, `update_available` | Ignored | — | — | — | — |
| unknown outer type / `client_session` | Live decoder logs once and drops unknown; `client_session` silently dropped; fallback preserves UNKNOWN frame and ignores it | — | — | — | Not rendered |

Message part types (`CrushEvent.kt:64-71`): `text`, `reasoning` → `thinking`,
`finish` (finish + error), `tool_call` → `ToolActivity`, `tool_result` →
completes tool row (now also carries real `output`/`error` + duration),
`sub_agent_report` → report card. Unknown parts become bounded plain-text
`unknownText`, rendered rather than dropped (`ChatContent.kt` unsupported block).

## 2. Discarded, generic, and unavailable

- **Discarded/ignored today:** `permission_notification`,
  `question_batch_notification`, `session`, `config_changed`, `file`,
  `lsp_event`, `mcp_event`, `skills_event`, `update_available`; `client_session`
  silently; unknown outer types after one diagnostic line. `agent_event` has no
  UI consumer. `tool_result` previously discarded `content` and
  `metadata.output`; audit fix now surfaces them (bounded 4,000 chars).
- **Preserved for forward compatibility:** unknown message parts become
  `unknownText` rather than being dropped/crashing; malformed frames are skipped
  with logs; the router fans anonymous frames to registered runs + broadcast.
- **Unavailable upstream (pinned v0.100.0):** per-token deltas (whole-message
  republish only), SSE `id:`/heartbeat/`Last-Event-ID` resume, streamed tool
  output while a tool runs (`tool_result` only arrives after execution), a
  run id on `message`/prompt frames, structured answer/cancel fields in history
  (textual only), and progress events for bash tools (only `is_busy` probe).

## 3. Reconnection / replay

- `CrushEventRouter` per-run channels (capacity 512, `DROP_OLDEST`) receive
  run-id frames; anonymous frames fan out to all registered runs + broadcast.
  Overflow can drop a prompt/completion silently (risk recorded in the audit).
- `ExecutionEventAdapter` owns the process-scoped reader per instance key;
  stale epochs, declaration generation mismatches and session mismatches reject
  frames. Declarations are exact run-id resolution only; a retired declaration's
  late frame may resolve to its own identity read-only.
- No SSE catch-up after reconnect. Gaps are recovered only by REST history reads
  (`openSession`, bounded late sub-agent report poll), plus startup
  reconciliation of durable execution rows. Confirmed frames arriving before
  durable ACK are buffered (16 events / 32 KB) and replayed after ACK; the
  buffer/declarations are in-memory and lost on process death (overflow records
  durable `UNKNOWN recovery:event_buffer_incomplete`).

## 4. Residual defects / limits found by the audit

1. Multi-step assistant prose: each engine step is a new assistant message, but
   the live bubble replaces text/thinking on each message instead of
   accumulating across steps (tools accumulate by call id).
2. Router `DROP_OLDEST` overflow has no dropped-frame counter; a dropped
   terminal/prompt frame can stall until idle/prompt timeout (fail-closed stop).
3. Durable terminal completion normally comes from the adapter's confirmed
   `run_complete`; if the adapter reader is stale/down while the per-turn
   fallback delivers completion, legality stays fail-closed rather than
   fabricating terminal state (recovery reconciles).
4. History replay now joins `role=tool` results by `tool_call_id` for output,
   duration and failure state; text/thinking from earlier assistant steps still
   follow the multi-step limitation above.
