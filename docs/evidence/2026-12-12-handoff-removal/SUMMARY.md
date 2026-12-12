# Chat→Code handoff removal — evidence (2026-12-12)

Owner decision: remove the retired Chat→Code handoff subsystem completely —
sheet, dispatch, DAO/table, resume bar, cold-boot resume, tests and dead
helpers. Not a hidden chip; the code paths are gone.

## What was removed

- UI: `HandoffConsentSheet`, `HandoffConsent` (entry gate, contract helpers,
  `HandoffResumeBar`), the "Use this plan in Code" chip, the resume
  `stickyHeader`, the handoff trust dialog wiring, `HandoffView` /
  `HandoffSheetState` / `HandoffResumeHint` projections.
- Domain/data: `HandoffDao`, `HandoffEntity`, `HandoffPackage`,
  `HandoffPackageDraft`, `FirstTurn`, `ProjectTreeFingerprint`.
- ViewModel/container: `openHandoffSheet`, `confirmHandoff`,
  `dispatchHandoff`, `openHandoffInCode`, `grantHandoffTrust`,
  `discardHandoff`, `refreshHandoffResumeHint`, `bindCodeForHandoff`,
  `handoffPreferredModel`, `recordConsentThen`, `pendingOpenSession`,
  `openLastDispatchedHandoff`, `handoffResumeTried`, and the handoff-only
  `ChatAction`/`ChatHostEffect` values.
- Tests: the nine handoff-only test classes were deleted; handoff cases were
  removed from the chat UI/dispatch/view-state tests.

## Database

`ProjectDatabase` is **v6**. Removing the entity changed Room's identity hash,
so the version was bumped and `MIGRATION_5_6` runs
`DROP TABLE IF EXISTS handoffs`. Every historical migration
(`MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4`, `MIGRATION_4_5`) stays
registered so already-shipped databases still have a valid chain.

## Gate (local, 2026-12-13)

Command: `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`

- `BUILD SUCCESSFUL in 25m 16s`, `GATE_EXIT=0`
- 134 suites / **1194 tests / 0 failures / 0 errors**
- `assembleDebug` and `assembleDebugAndroidTest` green; `lintRelease` green
- `ExecutionRoomRoundtripTest` now seeds a **populated v3 `handoffs` table**,
  opens through the real chain to v6, asserts `handoffs` is gone from
  `sqlite_master`, and asserts the project row plus the executions table and
  all three indexes survive.

## On-device proof (Redmi Note 7 Pro, API 29, `bbf8ca69`)

Debug APK installed over the existing v5 data (`adb install -r`), then launched.
The app started, the engine reached `Running`, and A2 reconciliation kept its
fail-closed posture (`reconcile rows=10 ... unknown=10 lost=0`). No FATAL or
SQLite exception in logcat; the lock gate behaved normally.

Pulled `databases/projects.db` after launch:

```
user_version 6
tables ['android_metadata', 'executions', 'projects', 'room_master_table']
handoffs_present False
projects 3
executions 32
exec_cols [... 'lease_epoch_ms', 'lease_at_ms' ...]
```

So the populated v5 table was dropped on the real device while the project and
execution rows survived, matching the Robolectric migration test.

## Notes

- Active capability/status docs now mark the subsystem retired; historical P6
  evidence records stay in the archive.
- `ChatHostEffect`/`HostDestination` stay defined for Review/Diagnostics; they
  are no longer handoff carriers.
- `MainActivity`'s Projects trust flow (`container.pendingProjectTrust`) is
  S-02 folder consent and is intentionally untouched.
