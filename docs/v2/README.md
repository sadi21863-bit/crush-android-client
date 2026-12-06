# V2 redesign package (planning and implementation)

Status: **V2 implementation is authorized.** V2-0 and V2-2 through V2-6 are
complete on the phone; V2-1 is complete for the phone scope (V2-A8 direction,
V2-A13 closure: tablet prototypes carried under O3). V2-9 is complete for its
hardening scope (V2-A15) and Gate 7 stays deferred. V2-7 is complete for its
foundation scope (V2-A18); V2-8 is closed as not adopted (V2-A19). See the
package table below for per-package evidence and limits.

Authority (owner, 2026-11-19): Revision 4.0 is the forward roadmap and
design direction. The November 14 Rev 3.1 brief remains authoritative for
the UI state contract (§5), test registry (§6), composer gates (§5.5.1) and
parity evidence standard (§8.5). See
`../CRUSH-MOBILE-STATUS-AND-DECISIONS.md` §5.10 for the review record and
the owner's trims.

## Files

| File | Purpose |
|---|---|
| `V2-0-baseline-lock-2026-11-19.md` | locked SHA/toolchain/source inventory, parity ledger re-read, device limits, research log |
| `V2-0-reconciliation.md` | line-by-line reconciliation of the Rev 3.1 brief against the locked tree (task 4) |
| `V2-0-signoff-2026-11-22.md` | **accepted (V2-A14)**: V2-0 complete; reconciles every old §9 gap against what shipped and names the carry-over rows (perf proof, Diagnostics/About pinned version, report test, screenshot/instrumentation suite, T6-01/T6-02, onboarding device row) |
| `ADR-REGISTER.md` | accepted, open and parked V2 decisions |
| `V2-1-design-foundation.md` | **approved** colour/type/spacing/shape/dimension/motion tokens (graphite accent, 15sp body, platform monospace), measured against the shipped theme; phone screen-state catalogue; navigation decision sheet; Q1-Q4 answered 2026-11-19 (V2-A8) |
| `V2-1-exit-reconciliation-2026-11-22.md` | **accepted (V2-A13)**: tasks 3/5/6 closed as superseded by the shipped V2-3/V2-4/V2-5 evidence (no prototype screens built); task 4 (tablet) carried under O3; §3 lists what the closure cannot claim |
| `V2-2-token-integration.md` | V2-2 evidence record: theme layer, semantic status roles, type reclassification counts, component pilot (Diagnostics), test list, gate status and honest limits |
| `V2-3-app-shell.md` | V2-3 adaptive shell record: three primary destinations, 600/840dp breakpoints, `navigatePrimary` back-stack rule, sheet de-duplication, test list, device evidence and honest limits |
| `V2-4-chat-redesign.md` | V2-4 chat record: scope/trims, F-B/F-C/F-E/F-J decisions, code map, test plan, evidence (complete) |
| `V2-5-code-projects-review.md` | V2-5 Code/Projects/Review record: V2-A9 Explore deferral, Review scoping, Projects current marker, provenance, evidence (complete on phone) |
| `V2-5-chat-code-ia-plan.md` | Corrected Chat/Code IA from the owner notebook: Crush Chat on legacy, Crush Code project sessions, list-first (V2-A11/A12) |
| `V2-5-chat-code-split-research.md` | Source-plan research for the Chat/Code split, drift list and legacy-history consequence |
| `V2-6-settings-onboarding.md` | Settings/Onboarding redesign record: V2-A4 trim, brief section order, Finding 13 copy, honest onboarding copy, evidence (complete on phone) |
| `V2-9-release-hardening.md` | **complete (hardening, V2-A15)**: ASK default recorded (already closed in code), real-Keystore instrumented coverage, key-rotation checklist + local scanner; Gate 7 stays deferred |
| `V2-7-intelligent-ui.md` | **complete (foundation, V2-A18)**: collapsed reasoning + on/off setting, unknown-part text fallback; host-owned closed `ui_block/v1` registry; no external UI framework |
| `V2-8-structured-ui-experiment.md` | **closed (not adopted, V2-A19)**: three real model runs, 1/3 schema-valid; no prompt-only renderer ships. Hard boundaries, exit criteria and the rejected run set are recorded in the file |
| `V2-COMPLETION-LEDGER.md` | **the authoritative completion ledger**: every package row split into shipped / JVM-tested / instrumented / device-verified / deferred, with evidence paths and the still-open carry-over rows |
| `V2-FINAL-INTEGRATION-REVIEW.md` | final integration pass over the Rev 3.1 state contract, composer gates, security boundaries and engine isolation; maps each claim to code and an existing test |
| `V2-GAP-AUDIT.md` | **external review verified against source (2026-11-23)**: per-claim verdicts with file:line evidence, the two findings that changed severity (permission fail-closed, reattach replay), and the owner decision list for the follow-up batches |
| `V2-AUDIT-FIXES.md` | 2026-11-23 audit-fix batch: nav veto, review/projects/onboarding copy, settings confirmations + draft retention, atomic engine reservation; gate 997/104/0; A7/A12/A2/A6/A13 were still open at that batch (A7/A7b closed by V2-13, A12 by V2-14) |
| `V2-A7-PERMISSION-FAIL-CLOSED.md` | **complete (2026-11-23)**: A7/A7b permission fail-closed — `PermissionPolicyException` before `agent/init`, the bootstrap phase, reattach rejection, 4 policy tests + 9 bootstrap tests, gate `v2-14-a7-gate-2026-11-23.log`; A12 was then closed by V2-14; A2/A6/A13 remain open |
| `V2-A12-QUESTION-ANSWERING.md` | **complete (2026-11-23)**: A12 question answering — `yes_no`/`single_choice`/`multi_choice`/`free_text` parsing, the answer dialog with Submit gating and dismiss-as-Cancel, the answer/cancel wire over the existing transport, gate `v2-16-a12-gate-2026-11-23.log`; A2/A6/A13 remain open |
| `V2-15-DEVICE-MATRIX-VERIFICATION.md` | **Phase F device matrix (2026-11-25)**: the deferred instrumented classes (14 passed, 1 blocked by test design), TalkBack focus traversal, 1.3x font scale, Diagnostics copy/share, a live A12 `yes_no` dialog, and the extended rail as a simulated 1066 dp window; RTL, API 30+ and tablet hardware stay NOT PERFORMED with reasons |
| `V2-15-FINAL-ACCEPTANCE-REVIEW.md` | **final acceptance review (2026-11-25)**: branch vs objectives, 11 production files audited to symbols/tests, gate re-read from XML (1087/117/0), three doc corrections, and the R1-R16 outstanding-risk register with the two pre-merge conditions (engine version of record, E3/E4 acceptance) |
| `FOUNDATION-HARDENING-FINAL-REPORT.md` | foundation-hardening audit report: in-scope defects, gate disposition and owner docket (2026-11-28) |
| `FOUNDATION-HARDENING-TRACEABILITY.md` | unified finding/traceability register with evidence classes and deferred rows |
| `FOUNDATION-HARDENING-DOC-ADDENDA.md` | dated corrections to historical docs without rewriting them |
| `FOUNDATION-CLOSURE-REPORT.md` | focused closure report: commit-gated invalidation, mutation probes, host gate, instrumented device suite and six-cell recovery matrix |
| `FOUNDATION-GATE-MATRIX.md` | **current A–G gate disposition** with evidence classes, blockers and device results |
| `DEVICE-VALIDATION-RUNBOOK.md` | repeatable procedure for the remaining device rows (API 30+, tablet, RTL, TalkBack, six-cell recovery) |
| `device-evidence-2026-12-05/MANIFEST.md` | API 29 device gate: build identity, 15/15 instrumented results, C1–C6 recovery matrix, font/landscape captures and limits |
| `ui-block-v1.md` | the closed `ui_block/v1` contract: six block types, limits, strict whole-document rejection, security posture, rendering map, producer status |
| `V2-7-8-codebase-inventory-2026-11-22.md` | read-only inventory of the assistant pipeline, renderers, metadata, security boundary and tests that V2-7/V2-8 must work with |
| `V2-7-8-web-research-2026-11-22.md` | external research: A2UI, json-render, AG-UI, MCP Apps, structured outputs, native Compose examples, security; verdicts and source table |
| `../parity/2026-11-19-v2-0-baseline/MANIFEST.md` | fresh task-6 phone capture set: device/build, 15 captures, findings F-A to F-G, corrections C1 to C3 |

## Scope

- Complete: V2-0 through V2-7 (7 as foundation scope), plus V2-9 hardening.
- 2026-11-23 audit-fix batch: A1/A3/A4/A5/A8/A10/A11/A14 + confirmations fixed; A7/A7b left for owner sign-off (closed by V2-13 below); A12 closed by V2-14; A2/A6/A13 remain open. Gate 7 stays separate.
- 2026-11-23 A7/A7b follow-up (V2-13): permission apply is fail-closed (A7/A7b closed); A12 closed by V2-14; A2/A6/A13 remain open. Gate 7 stays separate.
- 2026-11-23 A12 follow-up (V2-14): question answering is closed (parser, answer dialog, answer/cancel wire for all four question types); A2/A6/A13 remain open and no release-gating code item remains. Gate 7 stays separate.
- Closed as not adopted: V2-8 (V2-A19); its debug lab stays as evidence,
  nothing from it ships.
- 2026-11-25 V2-15 Phase F (device matrix, verification only): instrumented
  classes 14 passed / 1 blocked by test design, TalkBack focus traversal, 1.3x
  font scale, Diagnostics copy/share and a live A12 `yes_no` dialog verified on
  `bbf8ca69`; extended rail verified as a simulated 1066 dp window. RTL,
  API 30+ and tablet hardware stay NOT PERFORMED. Record:
  `V2-15-DEVICE-MATRIX-VERIFICATION.md`.
- 2026-12-05/06 foundation device gate (verification only): **15/15**
  instrumented tests on `bbf8ca69` (Keystore, Room+restart, smoke, two-project,
  two-engine, lock flow including the previously blocked recreation case);
  six-cell recovery matrix C1–C6 attempted, every kill produced a visible
  unknown/lost outcome with no duplicate tool or answer; font 1.3×/2.0× and
  phone landscape pass; RTL is ROM-blocked; API 30+/tablet/spoken TalkBack are
  deferred. R37 debug fault injection is implemented and JVM-tested
  (`tools/r37-fault.ps1`); its device answer-post run is pending phone
  reconnection. Record: `device-evidence-2026-12-05/MANIFEST.md` and
  `FOUNDATION-GATE-MATRIX.md`.
- Deferred, separate milestone: Gate 7 (signing, packaging, store listing,
  submission, rollout). It is not part of V2 and needs its own authorization.
- Code stays project-bound; three primary destinations: Chat, Projects,
  Settings. Review and Diagnostics are pushed routes.
- Deferred (not reopened): pinned message/follow, cost/context display, new
  density/navigation/response-rendering preferences, release packaging.

## Package status

| Package | Status | Entry condition |
|---|---|---|
| V2-0 | **complete** | baseline ledger accepted by the owner 2026-11-22 (V2-A14): reconciliation gaps reconciled in `V2-0-signoff-2026-11-22.md`; carry-over rows (perf proof, Diagnostics/About pinned version + report test, screenshot/instrumentation suite, T6-01/T6-02, onboarding device row) stay open without being exit blockers |
| V2-1 | **complete (phone scope)** | token spec, state catalogue and a11y spec approved 2026-11-19 (V2-A8); closed 2026-11-22 (V2-A13) — tasks 3/5/6 superseded by the shipped, device-verified V2-3/V2-4/V2-5 screens (no prototypes built), task 4 (tablet) carried under O3. Limits: `V2-1-exit-reconciliation-2026-11-22.md` §3 |
| V2-2 | complete (exit criteria, 2026-11-20) | tokens in `ui/theme/`, component set piloted on Diagnostics, 871 tests green, lint 0 errors, full gate passed on attempts 2-4 (attempt 1 failed on a test-fixture typo), CI `44618219274` green; device evidence in `docs/parity/2026-11-20-v2-2-tokens/` (two defects found and fixed: card hairline, dark navigation bar). Partial task items: no screenshot-test harness; font-scale/reduced-motion/density NOT PERFORMED. F-J selection affordance is carried to V2-4 |
| V2-3 | complete (2026-11-20) | adaptive shell: bottom bar `<600dp`, rail `600-839dp`, extended rail `>=840dp` (extended rail not on hardware), single `navigatePrimary` rule, primary-only chrome; 885 tests green, lint 0 errors, CI run `44669754612` green; device pass in `docs/parity/2026-11-20-v2-3-shell/` (12 captures: bar, sheet, Back, IME, landscape rail, rotation). Limits: extended rail, API 30+, wide/tablet and instrumented tests NOT PERFORMED |
| V2-4 | complete (2026-11-20) | chat empty/transcript/composer/sheets/picker redesign plus F-B/F-C/F-E/F-J; tasks 4 and 7-cost/context trimmed by V2-A4; final gate 899 tests / 0 failures, lint 0 errors / 1 pre-existing warning; 30-capture device pass found and fixed F-L (user-prose contrast), F-M (empty tool-only bubble) and F-N (2.0x chip clipping); Retry verified after an owner-approved network cut; 2.0x font scale checked; CI `44734151566` green. Limits: frame timing, reduced motion, density, wide/tablet, provider switch and model loading/not-in-list device states NOT PERFORMED |
| V2-5 | complete (phone, 2026-11-21) | corrected IA V2-A11/A12: Crush Chat on legacy with deny-all policy, Crush Code project list → project home → project sessions, list-first tabs, Code-tab shell selection; Project-scoped Review, not-measured cards, IME bar; gate 9 green (917 tests, 0 failures; lint 0 errors / 1 pre-existing warning). Device pass completed 2026-11-21: IA + project-bound chat + IME (30-38, 40), populated Review (57), byte-exact export (58-60, 64), confirmed revert (66-67), two-project switching (80-94), changed-`crushrc` re-gate (72-74), legacy deny-all spawn line. Tablet/wide, 2.0x font, the accept branch, a not-measured card, the Chat-switch veto and a running session row are the listed limits |
| V2-6 | complete (phone, 2026-11-21) | Settings/Onboarding redesign on the V2-2 components; brief §4.7.4 section order; Finding 13 copy fixed; no new preferences (V2-A4/O5); provider round-trip and relaunch route verified on device (`17`-`21`), ASK restored; 2.0x font scale checked and the provider-badge squeeze fixed (`24`-`27`). Gate `v2-6-gate-1.log`: 919 tests / 96 classes / 0 failures, lint 0 errors / 1 pre-existing warning; the post-fix re-gate `v2-6-gate-4.log` is green. Limits: Onboarding device row, tablet/wide, Onboarding at 2.0x, and key save/delete on device NOT PERFORMED (see manifest); injected-tap harness quirk recorded |
| V2-7 | **complete (foundation)** | opened 2026-11-22 (V2-A16); closed same day (V2-A18): 7.1 reasoning Collapsed/Off, 7.2 unknown-part fallback, 7.3 `ui_block/v1` validator/renderer. No external UI framework. Evidence: `docs/parity/2026-11-22-v2-7-reasoning/`, `docs/parity/2026-11-22-v2-7-blocks/` |
| V2-8 | **closed (not adopted)** | opened 2026-11-22 (V2-A17); closed 2026-11-23 (V2-A19): 3 candidate-A runs, **1/3 schema-valid** (runs 1-2 drifted/rejected, run 3 with exact keys rendered). Exit criteria not met; no production renderer adopted. The V2-7 host-authored registry remains. Evidence: `docs/parity/2026-11-22-v2-8-lab/` |
| V2-9 | **complete (hardening, 2026-11-22)** | ASK default recorded (already closed in code); `SecureKeyStoreInstrumentedTest` OK (3 tests) on `bbf8ca69`; `tools/check-secrets.ps1` PASS over 674 tracked files; recorded 924-test census / 0 failures (test task UP-TO-DATE; ledger §4), lint 0 errors / 1 warning. Gate 7 submission/signing/listing remains deferred. Evidence: `docs/parity/2026-11-22-v2-9-hardening/` |
| V2-12 (audit fixes) | **complete (authorized subset, 2026-11-23)** | Fixed: A1 nav veto on all three layouts, A3 review "Export current file" + note, A4 projects footer, A5 provider-qualified onboarding heading, A8 atomic engine reservation + terminal-failure release + pre-registration, A10 key draft retention, A11 delete confirmation, auto-approve confirmation, A14 comment reconciliation. Remain open: A7/A7b (needs owner sign-off), A12, A2, A6, A13. Gate `v2-12-gate-2026-11-23.log`: 997 tests / 104 suites / 0 failures / 0 errors / 0 skipped, lint 0 errors / 1 pre-existing warning, 34m01s. Device, TalkBack and API 30+ NOT PERFORMED; Gate 7 untouched. Record: `V2-AUDIT-FIXES.md` |
| V2-13 (A7 fail-closed) | **complete (2026-11-23)** | Owner-authorized security follow-up (V2-AUDIT-0), not a scope reopening: `applyPermissionPolicy` logs, flushes the workspace id/generation and throws `PermissionPolicyException` on a rejected mode/skip; `open()` throws before `agent/init` and the lease is set only after the policy applies; `reattachIfStale` returns false and flushes the id; `ChatViewModel.bootstrap` shows a named phase with `engineReady=false`. New `WorkspacePermissionPolicyTest` 4, `BootstrapOrderTest` 9 green; no effective-mode read-back (2xx is the proof). Gate `v2-14-a7-gate-2026-11-23.log`: 1001 tests / 105 suites / 0 failures / 0 errors / 0 skipped, lint 0 errors / 1 pre-existing warning, 33m38s. Still open: A12, A2, A6, A13. Device, TalkBack and API 30+ NOT PERFORMED; Gate 7 untouched. Record: `V2-A7-PERMISSION-FAIL-CLOSED.md` |
| V2-14 (A12 question answering) | **complete (2026-11-23)** | Final audit-fix phase, not a scope reopening: `QuestionBatchParser` decodes the preserved payload into `yes_no`/`single_choice`/`multi_choice`/`free_text` prompts (`UNKNOWN` degrades to cancel-only), `AnswerQuestionDialog` gates Submit until every prompt is answered and treats dismiss/back as Cancel, and `ChatViewModel.submitQuestion` posts through the existing `answerQuestions` transport (Cancel uses `cancelQuestions`); a failed POST keeps the batch and dialog with a visible error. Tests: `QuestionBatchParserTest` 8, `QuestionDialogTest` 6, `QuestionAnswerBuilderTest` 4, `ChatViewStateTest` +1. Gate `v2-16-a12-gate-2026-11-23.log`: 1020 tests / 108 suites / 0 failures / 0 errors / 0 skipped, lint 0 errors / 1 pre-existing warning, 17m07s. Limits: free-text UI not Compose-tested (Robolectric cursor loop; wire mapping covered), no process-death persistence, no device run. Still open: A2, A6, A13; no release-gating code item remains. Device, TalkBack and API 30+ NOT PERFORMED; Gate 7 untouched. Record: `V2-A12-QUESTION-ANSWERING.md` |

## Rules that apply to every package

- Full gate: `:app:testDebugUnitTest :app:assembleDebug
  :app:assembleDebugAndroidTest :app:lintRelease` on JBR 25.
- Device claims need device/API/build/engine, steps, logs and screenshots.
- NOT PERFORMED stays NOT PERFORMED.
- No source change in V2-0. No preference, permission or persistence
  semantics change without an ADR.
