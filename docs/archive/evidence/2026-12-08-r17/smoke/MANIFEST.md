# R17 smoke (not a case verdict)

- captured: 2026-12-08T20:32:59.0656987+05:30
- app pid: 24536
- engine pid: 24680
- foreground service: see 01-fgs-active.txt (isForeground=true, notification id 4127, channel crush_background_runs)
- notification: category=progress, actions=1, icon ic_stat_crush
- engine oom_score_adj: 100; app oom_score_adj: 0
- The first harness attempt crashed before any action because adb could not read /proc/<pid>/oom_score_adj and PowerShell 5.1 promoted native stderr to a terminating error. The run continued; no screen-off action was performed. The harness was fixed (run-as fallback + localized Continue) before the next case.
- This file is a smoke observation, not a PASS/FAIL for any R17 case.