# ChatViewModel split — Phase 2 device pass (2026-12-14)

Device: Redmi Note 7 Pro, **API 29**, serial `bbf8ca69`.
Branch: `chatviewmodel-split` (Phase 1 `0490421`, Phase 2 `5e6130c`,
docs `5172f8c`). Installed APK built at 20:06 local from that tree.
Engine: Crush v0.100.0 (unchanged). Provider: `opencode-go`.

## What was exercised

One real Code turn on the existing `crush-device-test` session:

```text
Use the write tool to create logscan/reviewcheck.txt with one line,
then reply DONE.
```

Permission mode was **ASK** (the log shows `permissionMode=ASK`,
`permissionWire=normal`); the write prompt was approved once with **Allow once**
from the permission dialog, not auto-approved.

## Result

| Measurement | Value |
|---|---|
| Run | `80003b26-a441-49ae-8936-b331060ae19a` |
| Tool | `write logscan/reviewcheck.txt` |
| Permission | ASK dialog, approved once |
| Terminal | `RUN_COMPLETE` at 20:26:28 |
| Projector log | `file changes: +1 -0 across 1 file(s), 8 unreadable` |
| Card | “This turn’s changes — 1 file changed +1 -0”, `logscan/reviewcheck.txt new` |
| Review | “Turn at 20:22:21”, same file, **Revert this file**, Export current file |
| Screenshots | `card-file-changes.png`, `review-card.png` |

The **8 unreadable** paths are the pre-existing `logscan/v1.txt`…`v8.txt` files
from an earlier session. They were named by the engine's file tracker but were
not part of this turn's before-image, so the projector reports them explicitly
instead of fabricating a diff. This is the intended fail-closed behaviour.

## Verdict

**PASS.** The Phase 2 `FileChangeProjector` wrote the rail state and recorded the
Review card from a real turn on the split build. The measured file, the
unreadable accounting, and the Review surface all match the unit pins
(`FileChangeProjectorTest`, 4/4).

## Limits

- API 29 only; one turn; one project.
- The 8 unreadable rows are a pre-existing tracker artefact, not a Phase 2
  regression (the same accounting is covered by `FileChangeCollectorTest`).
- No revert was executed; the Review card's Revert button was observed, not
  pressed (the split does not change reverting).
