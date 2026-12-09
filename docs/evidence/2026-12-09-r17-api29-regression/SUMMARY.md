# R17 background-survival run

- device: bbf8ca69 (API 29 baseline)
- started: 2026-12-09T07:35:05.8243166+05:30
- finished: 2026-12-09T07:37:32.6882516+05:30
- wait target: T+30 s and T+120 s
- stay_on_while_plugged_in: original=0 changed=no
- scope: API 29 baseline; LMK is NOT-PERFORMED
- API 30+ not performed on this run

| case | action | app T0 | app end | engine end | FGS end | notification end | verdict | reason |
|---|---|---|---|---|---|---|---|---|
| screen-off | input keyevent KEYCODE_POWER | yes | yes | yes | yes | yes | **PASS** | app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=20354 engine_pids=20432 |

## Not performed

- **LMK**: no mechanism was used to induce LMK. A memory trim is not an LMK test.
- **API 30+**: not performed on this run; pass -AllowApi30Plus on a newer device for a deliberate API 30+ run.

## Evidence

Each case directory contains MANIFEST.md, snapshot-T0/T30/T<final>.txt and one PNG per snapshot.
