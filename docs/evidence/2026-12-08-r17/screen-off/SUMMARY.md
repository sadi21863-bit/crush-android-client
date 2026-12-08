# R17 background-survival run

- device: bbf8ca69 (API 29)
- started: 2026-12-08T20:38:55.6588285+05:30
- finished: 2026-12-08T20:42:04.0997430+05:30
- wait target: T+30 s and T+120 s
- stay_on_while_plugged_in: original=0 changed=no
- scope: API 29 only; API 30+ and LMK are NOT-PERFORMED

| case | action | app T0 | app end | engine end | FGS end | notification end | verdict | reason |
|---|---|---|---|---|---|---|---|---|
| screen-off | input keyevent KEYCODE_POWER | yes | yes | yes | yes | yes | **PASS** | app_same_pid=True fgs_foreground=True engine_same_pid=True app_pids=24536 engine_pids=24680 |

## Not performed

- **LMK**: no mechanism was used to induce LMK. A memory trim is not an LMK test.
- **API 30+**: no API 30+ device is available. API 34 type/permission enforcement, API 35 dataSync limits and API 33 notification denial are not covered.

## Evidence

Each case directory contains MANIFEST.md, snapshot-T0/T30/T<final>.txt and one PNG per snapshot.
