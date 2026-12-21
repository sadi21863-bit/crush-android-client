# API 35 RTL verification — Xiaomi 2508CPC2BI (`EYA6CIDQORSSN7HQ`) — 2026-12-18

Real-device RTL check performed on the API 35 phone before it was cleaned for
return. This closes the **API 35 RTL layout row** only; the API 29 ROM remains
unable to test RTL (`debug.force_rtl` ignored; no `am start --locale`).

| Fact | Value |
|---|---|
| Device | Xiaomi **2508CPC2BI** (`tornado`), serial `EYA6CIDQORSSN7HQ`, **API 35 / Android 15**, arm64-v8a |
| Build | engine-inclusive gate APK from `c9c6d13`, sha256 `a1e05fee0d023f6589c05a2d913777627c1819590c6c304b8251c378bfd2c2cd` |
| Locale applied | per-app locale `ar` via `adb shell cmd locale set-app-locales com.crush.mobile --user 0 --locales ar` |
| Config observed | `cmd locale get-app-locales com.crush.mobile` → `[ar]`; `dumpsys activity top` `mCurrentConfig` contained `[ar,en_IN] ldrtl` |
| Restored | `--locales ''` → `[]`; `mCurrentConfig` returned to `[en_IN] ldltr` |
| Phone cleanup | app + test APK uninstalled and test files removed later on 2026-12-18 after the test window closed (owner request); raw captures preserved here |

## 1. Mirrored layout under RTL — PASS

With the app locale set to Arabic, the activity configuration switched to
`ldrtl` and the Compose layout mirrored. Selected nodes from the real UI
hierarchy (`rtl-ar.xml`) compared with the restored LTR hierarchy
(`rtl-restored.xml`):

| UI element | RTL `bounds` | Restored LTR `bounds` |
|---|---|---|
| `Open chats list` | `[640,114][688,162]` (right) | `[32,114][80,162]` (left) |
| `Choose model` | `[8,98][296,178]` (left) | `[424,98][712,178]` (right) |
| `Message` placeholder | `[542,1246][664,1287]` | `[56,1247][178,1286]` |
| `Send` button | `[48,1242][96,1290]` (left) | `[624,1242][672,1290]` (right) |
| Bottom nav `Settings` | `[70,1442][160,1475]` (left) | `[560,1442][650,1474]` (right) |
| Bottom nav `Crush Chat` | `[543,1442][668,1475]` (right) | `[52,1442][177,1474]` (left) |

The mirrored settings screen (`rtl-settings.xml`, `rtl-settings.png`) also
shows the title/Provider label/back control on the right and the Settings tab
on the left. The screenshot's masked API-key footer is redacted with a black
rectangle so no credential material is archived.

- `rtl-ar.png` — mirrored chat screen under Arabic locale
- `rtl-settings.png` — mirrored Settings screen (key footer redacted)
- `rtl-restored.png` — restored LTR chat after clearing the app locale
- `rtl-ar.xml`, `rtl-settings.xml`, `rtl-restored.xml` — raw accessibility
  hierarchy captures (UTF-16 XML from `uiautomator dump`)

## 2. Scope / limits

- This verifies **RTL layout/rendering** on API 35 (mirrored header, input,
  bottom navigation, and Settings), not a translation/localization review of
  all English strings.
- **API 29 RTL remains NOT-PERFORMED** (ROM ignores `debug.force_rtl`; its
  `am start` has no `--locale`). No tablet/foldable or TalkBack claim is made
  (those rows are owner-cancelled exclusions).
- No API key or credential value is included in this evidence set; the settings
  screenshot was redacted and the XML captures contain no key-like tokens.
