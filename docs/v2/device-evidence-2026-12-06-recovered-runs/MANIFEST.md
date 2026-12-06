# Recovered-run placement - device evidence (2026-12-06)

Device: Redmi Note 7 Pro, `bbf8ca69`, Android 10 (API 29), MIUI.
Build: debug APK from `ui-cleanup-fullgate.log` (`BUILD SUCCESSFUL in 39m 29s`,
135 suites / 1206 tests / 0 failures). Installed with `adb install -r` over the
existing data, so the five recovered rows from the C2-C6 recovery-matrix kills
remained.

## What was verified

| Observation | Evidence |
|---|---|
| Before this change (previous build): five full `Recovered run:` lines sat above the chat list | `before-five-lines.png` |
| Chat list shows ONE compact entry: "5 recovered runs need your decision. Details are in Diagnostics." with a `View` action | `chat-list-compact.png` |
| Tapping `View` opens Diagnostics | `diagnostics-grouped.png` |
| Diagnostics card groups the five identical outcomes as `5 × Recovered run: unknown - evidence incomplete - detached from current engine - your decision needed - not active work (recovery:evidence_unavailable)` | `diagnostics-grouped.png` |
| The full per-record lines are still in the copied report (not truncated) | JVM-tested: `DiagnosticsReportTest` recovered-runs case |

Not re-verified here: the copied report on-device (the screen's Copy action was
not exercised in this pass; the formatter is JVM-tested and all five lines are
present in `DiagnosticsReport.recoveredRuns`).

The five rows themselves are residue of the C2–C6 recovery-matrix kills recorded
in `../device-evidence-2026-12-05/MANIFEST.md`.
