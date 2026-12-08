# R17 background-survival run

- device: RF8N11X2BCH (API 33 (deliberate API 30+ run))
- started: 2026-12-09T01:33:38.7408599+05:30
- finished: 2026-12-09T01:37:10.7600646+05:30
- wait target: T+30 s and T+120 s
- stay_on_while_plugged_in: original=7 changed=yes
- scope: API 33 (deliberate API 30+ run); LMK is NOT-PERFORMED
- device API 33; API 34 type enforcement and API 35 dataSync limits are only covered if this device is at that level

| case | action | app T0 | app end | engine end | FGS end | notification end | verdict | reason |
|---|---|---|---|---|---|---|---|---|
| screen-off | input keyevent KEYCODE_POWER | yes | yes | yes | yes | yes | **PASS** | app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=13977 engine_pids=14148 |

## Not performed

- **LMK**: no mechanism was used to induce LMK. A memory trim is not an LMK test.
- **API 34/35-specific**: this run is API 33; type enforcement (34+) and dataSync limits (35+) are only covered if this device is at that level.

## Evidence

Each case directory contains MANIFEST.md, snapshot-T0/T30/T<final>.txt and one PNG per snapshot.
