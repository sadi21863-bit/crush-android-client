# Crush Code UX & workflow gap analysis (2026-12-16)

**Baseline:** `v2-16-planning-baseline` @ `0bbafee`. Source-grounded audit of the
Crush Code experience and basic coding workflow; evidence paths are
`app/src/main/java/com/crush/mobile/...` unless noted.

## 1. Capability matrix

| Capability | Verdict | Evidence | Gaps |
|---|---|---|---|
| Task/run header | **PARTIAL** | Header shows binding/session label + `RunView.statusLabel` (`ui/screens/chat/ChatContent.kt:123-146`; `ChatViewState.kt:111-137`); Stop control appears while streaming; stop notices come from lease outcomes (`ChatViewModel.stopStreaming/finalizeStoppedRun`) | No single active-run strip with run/turn id, elapsed time, explicit running/cancelling/unknown state; no workspace path/session id; stop notice not on the list screen |
| Live agent activity timeline | **PARTIAL** | Real stream events render as text/reasoning/tool rows/report cards; completion/cancel reconciliation uses lease + durable execution state | Activity is embedded in chat bubbles, not a sectioned timeline; host-observed vs agent-authored is only implicit; no per-event timestamps; no step grouping |
| Tool execution details | **PARTIAL → improved this pass** | Compact expandable rows with name/status/duration/path/args (`ChatContent.kt:1259-1403`); tool output/error/duration from `tool_result` now wired live and on history replay | No full-output viewer/copy, no structured exit code (engine does not send one), no diff metadata rendering, partial output truncation at 4,000 chars |
| Workspace/code changes | **PARTIAL** | Pre-send snapshot → engine tracked files diff; modified/created/deleted labels, numbered hunks, unreadable/not-measured honesty; per-file guarded revert; Review history card + export (`FileChangeCollector.kt`, `FileReverter.kt`, `ReviewHistory.kt`, `ReviewContent.kt`) | Review history is process-memory only (max 8 cards, cleared on process death); no git status/diff; app does not run tests (copy states this honestly); only latest turn revertable |
| Conversation integration | **PARTIAL → improved this pass** | Request vs actions distinguishable (You/Crush labels, tool rows, file panel); sessions list/open/new/delete/resume; active runs now owned by container-scoped per-instance controllers so navigation no longer abandons them | Previous runs are only visible as sessions + recovered-outcome banner; no first-class run history/detail screen |
| Thinking/progress presentation | **EXISTING (bounded)** | Reasoning parts rendered collapsed (Code compact, Chat labelled) with Off/Collapsed setting; finish-error cards + retry-as-new-turn; honest Stop wording | Progress is coarse ("thinking…"/spinner); no engine-authored summary beyond reasoning/text; no explicit label distinguishing host status from model text |
| Basic workflow | **PARTIAL** | Import folder with trust gate + storage rationale; start task; continue session; stop; permission/question approvals; crash recovery/reconciliation; background FGS notification with Stop | Permission dialog copy previously claimed "only private storage" (fixed this pass); no run-history UI; no mid-run reattach resume (fail-closed quarantine by design); prompt provenance/ambiguous-prompt surface not implemented (A3/D3) |
| Settings/diagnostics | **EXISTING / PARTIAL** | Provider/key, permission mode, theme, enter-send, reasoning display, tuning, about/report; Diagnostics with masked copy/share, device/engine info, background service state, log tail, recovered runs | No active-run/lease/elapsed detail in Diagnostics; no engine-log viewer; no run index |

## 2. Already present (do not rebuild)

- Expandable tool rows with honest RUNNING-until-`tool_result` state, engine
  duration, failure flag and now real output/error text.
- Reasoning disclosure with display modes; failed-turn card and Retry;
  sub-agent report cards.
- Container-owned run leases, option-(c) idle confirmation, quarantine and
  fail-closed UNKNOWN recovery; background notification Stop.
- Snapshot-based file diffs, per-file byte-equality-guarded revert, Review
  history, file export.
- Import-only workspace model + crushrc trust gate; session resume/replay.

## 3. Prioritized improvements

Implemented this pass:

1. **Execution ownership independent of screens** — per-instance
   container-scoped `ChatViewModel` controllers; returning to Code keeps the
   live conversation and run (`docs/v2-16-execution-ownership.md`).
2. **Real tool execution details** — `tool_result` content/metadata output and
   failure text now surface live and on history replay; bounded/truncated with
   explicit marker; failed results keep error and output disjoint.
3. **Honest permission copy** — permission dialog and AUTO_APPROVE caution now
   say imported folders are edited in place instead of falsely claiming the
   private-storage sandbox.
4. **Durable cancellation transitions** — CANCELLING persisted before cancel
   POST; confirmed/UNKNOWN outcomes recorded with exact identity; expiry cancel
   uses the same option-(c) idle proof instead of treating 2xx as stopped
   (`docs/evidence/2026-12-16-v216-audit/REPORT.md` §1 Gate B and §7).

Next priorities (not implemented, recorded in the remaining-work register):

1. Compact active-run strip in conversation/list (state, elapsed time, Stop,
   quarantine notice) projected from `RunLeaseRegistry`/`ExecutionController`.
2. Step-grouped activity timeline with explicit host-observed vs agent-authored
   sections and timestamps.
3. First-class per-run history surface backed by `ExecutionStore` (state,
   session, reason code, recovered flag, inspect/retry affordance).
4. Persist Review history/diffs (metadata + before/after under size caps) and
   render engine tool-result diff metadata when no app snapshot exists.
5. Prompt provenance/ambiguous-prompt state (A3/D3) and long-run clock contract
   (D4) after explicit owner decisions; do not guess tool-class budgets.

## 4. Documentation claims corrected by this audit

- `docs/capabilities.md` previously claimed tool rows show output while
  `tool_result` content/output was discarded — now actually wired (live +
  replay).
- Permission dialog / AUTO_APPROVE copy claiming private-storage-only blast
  radius was false for imported folders — fixed in source.
- `docs/ui-spec.md` stale empty-state phase line; `capabilities.md` stale
  "Save as Markdown" and P6 handoff rows — historical text preserved; current
  behaviour is Copy+Share and no handoff subsystem.
