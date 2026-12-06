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
| The full per-record lines are still in the copied report (not truncated) | JVM-tested: `DiagnosticsReportTest` recovered-runs case (this build; the dismissal build counts dismissed records instead - see below) |

Not re-verified here: the copied report on-device (the screen's Copy action was
not exercised in this pass; the formatter is JVM-tested and all five lines are
present in `DiagnosticsReport.recoveredRuns`).

The five rows themselves are residue of the C2–C6 recovery-matrix kills recorded
in `../device-evidence-2026-12-05/MANIFEST.md`.

## Dismissal (same day, later build)

Installed the debug build from `dismissal-apk.log` (`BUILD SUCCESSFUL in 4m 45s`;
focused tests green: `RecoveredAckStoreTest` 2, `DiagnosticsReportTest` 13)
over the existing data, so the same five records were present.

| Observation | Evidence |
|---|---|
| Fresh install of this build: the compact banner is still present | `chat-list-banner-before-dismiss.png` |
| Diagnostics shows `5 × Recovered run: unknown …` with a `Dismiss 5` action | `diagnostics-before-dismiss.png` |
| After tapping `Dismiss 5` the card is gone; the screen stays usable | `diagnostics-after-dismiss.png` |
| Back returns to the chat list with the banner gone | `chat-list-dismissed.png` |
| Force-stop + relaunch + unlock: the banner is still gone (dismissal persisted across process death) | `chat-list-dismissed-after-restart.png` |

The execution rows are not deleted by a dismissal; only their presentation is
suppressed. The copied report on this build lists undismissed records and
appends `N dismissed by user - records remain in the local database` (count
only). The Copy action itself was not exercised on-device; the formatter is
JVM-tested.
