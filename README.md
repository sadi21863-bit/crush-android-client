# Crush Android

A native Android chat client that runs a **hidden local [Crush](https://github.com/charmbracelet/crush) agent** on-device and streams replies over an **app-private Unix-domain socket** (one long-lived SSE stream; the engine's control API never listens on TCP — see [Security](#security)).

The Crush engine (a Go binary) ships inside the APK and is `exec()`d at app start. It talks to the provider the user configures in Settings — thirteen Catwalk-registered ids are offered (see [docs/providers.md](docs/providers.md)) — for inference. Everything — Compose UI, engine lifecycle, SSE client — lives in this repo.

```
Compose UI  →  app-private Unix-domain socket  →  libcrush.so (bundled Go binary)  →  OpenCode Zen / other provider
```

Crush ships for macOS, Linux, Windows and BSD. **Android is not one of those platforms** — this repository is an independent client for the bundled engine, not an official Charm project.

## Status

> **Last verified:** 2026-11-14 — the tool-call timeline now completes rows on
> the engine's `tool_result` frame with engine-supplied durations (#9,
> `b7b4ae5`; device-proven on `bbf8ca69`: a `sleep 8` row stayed spinning
> through the permission dialog, then showed `8.0s` only after
> `tool_result observed … duration=8031ms`). The repo-root plaintext test key
> is closed (`decisions-open.md` §3: rotated at the provider and removed
> 2026-11-14). The **Crush engine v0.100.0** remains the engine of record
> (merged as `6800c0e` after the T3 device-rail pass and rollback drill; owner
> decision V2-A20, 2026-11-25 — older `v0.98.1` references are historical
> bundle records, not a competing current version); the
> current capability ledger is [docs/capabilities.md](docs/capabilities.md);
> the commit chain and the acceptance kit live in
> [docs/CRUSH-MOBILE-STATUS-AND-DECISIONS.md](docs/CRUSH-MOBILE-STATUS-AND-DECISIONS.md)
> and [docs/engine-acceptance-kit.md](docs/engine-acceptance-kit.md). The Play
> release is **deferred by the owner**; the AFA-first submission package and
> the import-flow review hardening are prepared, not submitted.

> **Current gate status (2026-12-21):** code fix commit **`6ab7093`** (keyed
> overlapping-run in-flight guards; +2 tests; targeted 8/8 + 1/1 PASS). Branch
> CI run **`50849389449` SUCCESS on `6ab7093`** (gate 4m48s; four-task full
> suite, engine-inclusive APK 102,867,470 bytes sha256 `40b0367a...c343`; suite
> count 152 / 1,337 = prior 1,335 + 2 new tests; source `@Test` census confirms
> 1,337 methods / 152 test classes; CI does not export per-test XML on success).
> **Prior gate (2026-12-18):** host gate **152 suites / 1,335 tests /
> 0 failures / 0 errors / 0 skipped** (per-XML census; 2026-12-18 fixes added
> +4 tests over 1,331: `job_output` → `LONG_SHELL`, no `/agent/init` on
> open/reattach + `ensureAgentReady` busy guard, stale-reattach/busy regression
> pins; prior 2026-12-17 host-code pass +7 suites / +29 tests: A3 lost-ack
> read-back, D4/A4 fake-clock/budget/crash harness). Final commits **`d7c9142`**,
> **`8855785`**, **`c9c6d13`**; branch CI runs **`50256837378`** on `c9c6d13`,
> `50251876509` on `8855785`, `50207687030` on `d7c9142` SUCCESS (prior
> `50109612316` on `e4040c8`, `50065036187` on `b4c56ba`, `49874162011` on
> `21eda1b`). Full gate `gate-reattachfix2-2026-12-18.log`
> `BUILD SUCCESSFUL in 17m 38s`; debug APK 104,119,160 bytes engine-inclusive
> sha256 `a1e05fee…c2cd` (verified on device via pulled `base.apk`), androidTest
> 316,701 bytes, release lint 0 errors / 1 pre-existing warning.
> **API 29 device 2026-12-18:** host-code APK `e4040c8` recheck PASS 3/3
> (120 s navigation, Stop, question answer); ASK-park/`job_output` found a
> coordinator-replacement defect on `d7c9142` (reattach called `/agent/init`
> after a parked permission; false `engine_idle_while_stream_silent` cancel at
> 60 s) — fixed and verified on the final APK: F1 ASK-park/`job_output`
> completed and a real **20-minute task** (`sleep 1210`) survived 20 busy
> probes incl. the old 600 s boundary with live navigation, durable
> `COMPLETED/confirmed_completion`. **API 33 host-code follow-up PASS 3/3**
> (75 s navigation, Stop, question). Prior API 29 evidence (12 s/130 s
> navigation, Stop, instrumented 6 classes/15 tests) retained. **API 35 full
> rerun PASS 2026-12-18** (Xiaomi 2508CPC2BI, Android 15, same APK):
> instrumented **15/15** (`OK (15 tests)`, 128.927 s), F1 ASK-park/`job_output`
> + live navigation, Stop, question answer, real **20-minute task**, cross-UID
> proxy **407**, standard Keystore 3/3 (`strongbox=false`; no StrongBox
> feature); durable rows `COMPLETED/confirmed_completion` and
> `confirmed_cancelled`. **API 35 RTL PASS** under per-app Arabic locale
> (mirrored `ldrtl` layout, restored; evidence below). Open: StrongBox-backed
> hardware (absent), exact 10-min parked-prompt wait, device
> lost-ack/pre-ACK/cancel-ack fault injection, API 35 R17 current-code
> recheck; Gate 7 deferred. **Manual guard mutation probes PASS 6/6**
> (2026-12-21 host: 46 tests, 7 intentional failures detected).
> **Owner-cancelled exclusions
> (2026-12-18, never PASS): tablet/foldable, spoken TalkBack, and real LMK —
> cancelled permanently** (see
> [matrix LMK rationale](docs/FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18)). Evidence:
> [docs/evidence/2026-12-18-api35-device-verification/](docs/evidence/2026-12-18-api35-device-verification/),
> [docs/evidence/2026-12-18-api35-rtl-verification/](docs/evidence/2026-12-18-api35-rtl-verification/),
> [docs/evidence/2026-12-21-mutation-probes/](docs/evidence/2026-12-21-mutation-probes/),
> [docs/evidence/2026-12-21-release-hardening/](docs/evidence/2026-12-21-release-hardening/),
> [docs/v2-16-release-readiness-2026-12-21.md](docs/v2-16-release-readiness-2026-12-21.md),
> [docs/evidence/2026-12-18-api29-fixed-device-verification/](docs/evidence/2026-12-18-api29-fixed-device-verification/),
> [docs/evidence/2026-12-18-api29-hostcode-recheck/](docs/evidence/2026-12-18-api29-hostcode-recheck/),
> [docs/evidence/2026-12-18-reattach-joboutput-defect/](docs/evidence/2026-12-18-reattach-joboutput-defect/),
> [docs/evidence/2026-12-17-api33-device-verification/](docs/evidence/2026-12-17-api33-device-verification/);
> full disposition: [docs/FOUNDATION-GATE-MATRIX.md](docs/FOUNDATION-GATE-MATRIX.md);
> consolidated evidence: [docs/evidence/GATE-REPORT.md](docs/evidence/GATE-REPORT.md).

Verified end-to-end on a physical arm64 device (Redmi Note 7 Pro, Android 10 / API 29):

| Capability | State |
|---|---|
| Chat with streamed replies | ✅ verified |
| Multi-message conversations | ✅ verified — 64 messages in one session |
| App lock (PIN / pattern / password) | ✅ verified — cancelling no longer bypasses it |
| Session history, resume, delete | ✅ verified — a failed delete no longer reports success |
| Markdown rendering | ✅ verified — code blocks, inline code, emphasis, lists |
| Live model discovery with probing | ✅ verified — never hardcoded |
| Background execution (FGS) | ✅ verified 2026-12-08: `specialUse` foreground service kept the app/engine alive through screen-off, HOME, forced Doze and `am kill`; force-stop still ends everything. API 33/35 background survival measured (API 35 R17 2026-12-09; current-code recheck open); **tablet/foldable, spoken TalkBack and real LMK are owner-cancelled exclusions (2026-12-18, not PASS); real LMK cancelled permanently** ([rationale](docs/FOUNDATION-GATE-MATRIX.md#why-real-lmk-will-not-be-performed-decision-2026-12-18)) — see [docs/background-execution.md](docs/background-execution.md) |
| Long-lived workspace SSE | ✅ verified — no ~30s reap between turns |
| Tool-call visibility | ✅ built — wire format CONFIRMED 2026-10-25 (D3): tool_call parts carry data {id, name, input (args as a JSON string), finished (bool)}; parser reads data first, pinned by unit tests. Completion is **not** `finished:true` (part-final): rows complete on the live `role=tool` result (or run/turn end) and show engine-supplied durations (`metadata.start_time` → `end_time`), device-proven 2026-11-14 (`b7b4ae5`) |
| File diffs | ✅ built and JVM-tested — a real edited-file turn rendered on device 2026-10-29 (z6/z7: `diff-created(+1/-0)`, diff-edit routes, `snapKeys=[4 files]`, `0 unreadable` after the `readNBytes` API-33 defect was fixed); the multi-file, real-code-edit prong is device-proven in the P4 Gate-2 drives (2026-11-07: two files edited in one turn, hunks on screen, byte-identical revert) |
| Permission prompts (ask / auto-approve) | ✅ both modes device-proven on v0.100.0 (2026-11-13): ASK renders the card and grants end-to-end; AUTO-APPROVE ran a read-only `ls` turn with zero asks (`permissionWire=yolo`), then the setting was restored to ASK (`permissionWire=normal`). There is no third "never" mode in the code — `PermissionMode` is ASK or AUTO_APPROVE |
| In-app diagnostics + crash reports | ✅ screen device-walked 2026-11-13: status block (app/API/device/ABIs, engine installed+running+responding via `GET /v1/version`), 95-line log tail, **Copy verified by pasting the report**, **Share opens the system chooser**. A real crash-archive entry was not manufactured (the screen correctly reported "No crash recorded") |
| Review screen (revert + export) | ✅ device-proven 2026-11-07 ([capabilities.md](docs/capabilities.md) Gate-2): reverting restores the workspace record, and the "Export a copy" no-op found live in the first drive was fixed same-day (`bf5019a`) |
| Chat save/copy surface | ✅ device-proven 2026-11-08 (`fe9e7e8`): code-block Copy/Save chips plus per-message "Copy message" / "Save as Markdown" through the SAF `CreateDocument` picker (`ChatExport.kt`) |
| Chat tool policy (deny all) | ✅ shipped 2026-11-05 (S-01): `EngineConfigInjector.injectChatToolPolicy` writes `options.disabled_tools` and readback-verifies; the `chatPolicyGate` fails closed (`CrushEngine.kt`, pinned by unit tests). The on-disk list is engine-version sized: 31 ids on v0.99.0, **35 ids on v0.100.0** (measured 2026-11-12) |
| Chat model-access copy | ✅ fixed 2026-12-06/08 (R38): a live engine with a failed model probe now shows "Model unavailable" plus the probe verdict in the chat, and "The agent has no model it can call" on the list, instead of "The Chat engine is not running" / "Starting the agent..." forever (`ChatViewModel`, `ChatViewState.emptyCopy`, `ChatListContent`; +2 pinned tests) |
| Engine v0.100.0 + version-aware permission adapter | ✅ device-proven 2026-11-12 (`6800c0e`): v0.100.0 boots and streams; the wire family follows the bound engine's own version (`SKIP_FLAG`/`yolo` on 0.99, `MODE_ENUM`/`permission_mode` on 0.100+); the rollback drill proved v0.99 opens v0.100 session data unchanged |
| Projects mode (import-only) | ✅ built — an imported folder becomes its own keyed engine instance (`crush-<key>.sock`); the runtime registry caps liveness at two live engines, chat + one project (`AppContainer.kt`, `EngineInstanceRegistry.kt`). Import asks for All Files Access **just in time** behind a rationale dialog (Android 11+; never at launch) and refuses the volume root, so the workspace is a chosen folder rather than all of shared storage. The dialog/root-refusal path (`af178f8`) is compile/unit-pinned only — the API 29 test device cannot exercise the API 30+ flow |

`minSdk 29` · `targetSdk 36` · `compileSdk 37` · arm64-v8a only

**Read the [Known issues](#known-issues) section before judging this.** Several things that look finished are not.

## Build from source

The engine binary is **not committed** (95 MB; see [Fetching the engine](#fetching-the-engine)).

```powershell
# 1. Fetch the engine binary (~95 MB once; defaults to the pinned v0.100.0)
./tools/fetch-crush.ps1

# 2. Build (JDK 21+ required: Robolectric 4.17 needs 21 for API 36; CI runs Temurin 21, the dev build uses JBR 25)
./gradlew :app:assembleDebug

# 3. Install on a physical arm64 device
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Emulators need qualification.** The app ships only `arm64-v8a`, and the
engine is an arm64 ELF binary. That gives two different x86_64 paths:

- **An arm64 AVD on an x86_64 host is still rejected** by AOSP for API 28+
  (the app's `minSdk` is 29), so this path is genuinely unavailable:

  ```
  FATAL | Avd's CPU Architecture 'arm64' is not supported by the QEMU2 emulator
   on x86_64 host. System image must match the host architecture.
  ```

- **An x86_64 guest image with the ARM native bridge does install and run the
  UI**, but the unmodified arm64 engine SIGSEGVs during startup inside Go's
  `runtime.vdsoFindVersion`: the bridge supplies a synthetic AArch64 vDSO with
  no `DT_VERDEF`, and Go dereferences the missing version table. The shipped
  APK still cannot run a turn on x86_64. Issue
  [#2](https://github.com/sadi21863-bit/crush-android-client/issues/2) has the
  full repro (tombstones, `pc 0x8e238`, fault addr `0x2`) and a 4-byte
  proof-of-concept engine patch that boots the engine to provider auth; the
  patch bypasses the release SHA-256 pin, so it is not shippable.

Verification is done on real arm64 hardware.

## Fetching the engine

`tools/fetch-crush.ps1` downloads the official `Android_arm64` release of Crush,
SHA-256-verifies the tarball against the recorded signed-release pin, and
ELF-verifies the extracted binary. With no arguments it fetches the **pinned
engine of record (v0.100.0)**; `-Version 0.99.0` still fetches the rollback-drill
release. Place the result at:

```
app/src/main/jniLibs/arm64-v8a/libcrush.so
```

The filename **must** be `lib*.so` or Android will not extract it and `exec()`
fails with `ENOENT`.

## Architecture

### The load-bearing constraints

These are not style preferences. Changing any of them breaks the app.

**1. Never copy the engine to `filesDir` and `setExecutable()`.**
Android 10+ blocks `execve()` from the app home directory (SELinux W^X). The
binary ships in `jniLibs`, is extracted to `nativeLibraryDir` (read-only
`/data/app`, still permitted), and is exec'd from there.

**2. `useLegacyPackaging = true` is required.**
```kotlin
packaging { jniLibs { useLegacyPackaging = true } }
```
With it `false`, the binary stays inside the APK and is never extracted, so
`exec()` fails. Do not "clean this up".

**3. Bind the engine to a Unix-domain socket only — never TCP.**
The engine has **no authentication** and the agent can execute shell commands.
It is launched with `-H unix://<app-private path>/crush.sock`; Android keeps a
filesystem socket owned 0700/0600 in a 0700 directory reachable only by the
app's UID. `tcp://127.0.0.1:$port` (the pre-2026-10 arrangement) was *not*
isolation: loopback is shared by every app on the device. See
[Security](#security) and [docs/archive/root/p1-attack-surface.md](docs/archive/root/p1-attack-surface.md).

**4. `/v1/health` returns an empty body.** Use `/v1/version` as the readiness probe.

**5. The engine binds one Unix-domain socket path per instance — never a TCP port.**
Since the 2026-10-18 `unix://` promotion there is no port: each engine
instance binds its own app-private socket (`crush.sock` for the legacy
pool, `crush-chat.sock` for the chat pool, `crush-<key>.sock` for keyed
projects). Never hardcode an absolute path — it is install- and
device-dependent and can differ across engine versions.

**6. Message updates are republished whole, not as deltas.** Replace text; never append.

### Why there is one long-lived SSE connection

Crush reaps a workspace that has **no attached client** after roughly 30 seconds.
Opening a stream per turn therefore guarantees the workspace dies between turns.

That single fact was the root of a long chain of defects in this project: sends
failing with `workspace not found`, delete addressing a dead workspace, a fresh
session minted on every re-attach (so conversations split every third message),
and a `WorkspaceLease` heuristic plus force-retry paths written purely to paper
over it.

The app now holds **one workspace-scoped connection** for the workspace's
lifetime. It also fixes an ordering bug for free: the collector is already
running, so "subscribe before prompting" is trivially true. With per-turn
`callbackFlow`, the reader only started on collection — i.e. *after* the POST —
so an event arriving quickly was silently dropped.

### Model selection is measured, never hardcoded

This is the part most likely to be broken by a future change, so the reasoning
is recorded here.

Zen's `GET /v1/models` is a **public** endpoint — it returns ~86 models with **no
API key at all** — and it still lists retired models. Measured with one real key:

| Model | Result |
|---|---|
| `space-bunny-free` | **HTTP 200** |
| `deepseek-v4-flash-free` | HTTP 400 `Model is unavailable` (retired) |
| 30 other models | HTTP 402 `Model access is disabled` (not in this plan) |
| 53 other models | HTTP 403 `Model access is disabled` |

So being *listed* proves nothing. Concretely, in this project's history:

- A hardcoded model id shipped as a build that failed every turn with
  `agent/init → 500 "large model not found in provider"`.
- Inferring "free" from a `-free` id suffix picked a **retired** model.
  There is no hardcoded default; `CrushSession.DEFAULT_MODEL` is `""` and
  bootstrap refuses to guess.

Instead the app **probes**: it loads real prices from Crush's own provider
catalogue (`cost_per_1m_in`, not a name convention), shortlists zero-cost models
first, then sends a 1-token request to each candidate until one answers 200.

`ModelPrice` models absence as **null, not 0.0**. A model that is free to send
but whose output price is undocumented is *not* known-free — the reply is itself
output, so an assumed zero could turn into a real bill.

The cost is one token per probe. The benefit is that a retired or inaccessible
model can never reach `agent/init`.

## Security

**The engine's HTTP API has no authentication** (no token, origin, or credential
check of any kind). Crush grants shell execution, its `crush.json` stores the
provider key in **plaintext** (Crush's own design), and
`spec/crush-openapi.json` declares **no security scheme of any kind**.

What makes that survivable is the transport. Since 2026-10-18 the engine is
launched with `-H unix://<filesDir>/crush.sock` — a filesystem socket inside the
app-private directory, `srwx------`, in a 0700 directory, both owned by the app
UID. Linux `connect()` on an AF_UNIX inode requires MAY_WRITE on that inode plus
traversal through the directory chain, which the kernel denies to every other
UID: sibling apps, `adb shell` (uid 2000), and adbd included. The previous
`tcp://127.0.0.1:$port` bind offered no such boundary — on-device,
`GET /v1/version` and `GET /v1/workspaces` returned `HTTP 200` to **a different
app UID** with no credentials, and `GET /v1/workspaces/{id}/config`
**returned the plaintext provider key** (both recorded in
[docs/archive/root/p1-attack-surface.md](docs/archive/root/p1-attack-surface.md) §4/§8).

The root-kit caveat is honest: root/adbd with `CAP_DAC_OVERRIDE` can still read
the socket. That is a root-equivalent threat, outside the sibling-app model.

**The one loopback listener is the app's own egress bridge, not the engine.**
Android has no `/etc/resolv.conf`, so the engine's pure-Go resolver falls back to
the compiled-in `127.0.0.1:53` / `[::1]:53` nameservers and fails whenever the
phone is not tethering. `EngineProxy` (added 2026-11-02) binds a CONNECT bridge
strictly on `127.0.0.1` and points the child's `HTTPS_PROXY`/`HTTP_PROXY` at it;
the bridge resolves the CONNECT authority with the JVM resolver and relays raw
bytes, so TLS stays end-to-end and the bridge sees only `CONNECT host:port`, never
plaintext. The engine's control API remains the app-private Unix socket.

Upstream has been asked for a documented `unix://` scheme plus optional token
auth for TCP: [charmbracelet/crush#4092](https://github.com/charmbracelet/crush/issues/4092).

App-side mitigations:

- API key encrypted with **AES-256/GCM**; master key in the **Android Keystore**.
  Each provider's key is encrypted into **its own slot** (`ct.<providerId>`), so
  holding a key for several providers is supported and one never overwrites
  another. This protects keys at rest in the app; the running engine still holds
  a plaintext copy by its own design.
- The key is **not** auth-gated at the Keystore layer, so `KeySession.require()`
  must never mark the session unlocked — doing so is a full authentication
  bypass, since `isUnlocked` is what the lock gate trusts. Only the
  post-authentication path may set it.
- App lock uses the platform credential screen (`KeyguardManager`) rather than
  `androidx.biometric`, which requires an AppCompat theme and crashed onboarding
  on an API 30+ device.
- Backups disabled: `allowBackup=false` plus `data_extraction_rules.xml`.
- The workspace is app-private (`filesDir/workspace`), so a local attacker cannot
  drop a file in it through another app's storage.
- **Debug builds are not shareable.** `debuggable=true` lets anyone with adb run
  `run-as` and read `crush.json`, which holds the plaintext key. Only sign and
  share release builds.

**If you received a shared build of this app, rotate the provider key(s) you loaded into it.**

## Known issues

- **ASK-mode ask cards: two defects, both fixed and re-verified live on device (D12 closed 2026-10-29).**
  Captured live 2026-10-25 on engine v0.98.1: the engine never published
  permission asks at all (that half needed the v0.98.2 engine). On
  2026-10-27 an instrumented v0.98.2 engine proved the ask WAS published,
  session-filtered, and written to the live SSE stream — yet the app showed
  no card and no "permission requested" log. The second defect was the
  app's `CrushEventRouter`: events with no run id (`permission_request`,
  `question_batch_request`, and every `message` frame) went only to
  catch-all channels, and nothing in the app subscribes to catch-alls, so
  the frames were silently dropped. The fix fans anonymous events to every
  registered run (i.e. the in-flight turn) and is pinned by unit tests.
  Side effect of the same bug now fixed: streaming text renders live
  instead of appearing only when the turn ends. The 2026-10-29 device pass
  closed the loop with a full ask-then-grant turn (z6/z7: ask card rendered,
  automated Allow-once granted, file written, turn resumed; evidence
  `build/d12-evidence/`), and the `question_batch_request` handler shipped
  in `3235f7e`. A parked prompt is bounded by `PROMPT_WAIT_MS` = 10 minutes
  (docs/decisions-open.md item 8). See docs/project-analysis.md D12.
- **Tool-call wire format — CONFIRMED (D3, 2026-10-25); completion semantics
  corrected 2026-11-14.** `tool_call` parts arrive as
  `{"type":"tool_call","data":{"id","name","input","finished"}}`, where
  `input` is the tool arguments as a JSON string and `finished` is a
  boolean. The parser reads `data` first and mines `file_path` from `input`.
  `finished:true` is **part-final, not execution-final** — it was measured
  ~274 ms into a turn, before the permission gate — so a live row stays
  RUNNING through it and completes on the engine's live `role=tool` result
  (or run/turn end); a turn-end fallback settles leftovers without inventing
  a duration. Unit tests pin the captured shapes. See docs/capabilities.md
  and `b7b4ae5`.
- **Engine API has no HTTP-level authentication.** See [Security](#security).
  Not fixable in the app layer: the engine offers no auth to enable. The
  transport, however, is now a kernel-enforced app-private Unix-domain socket,
  so cross-app reach — the actual exploit path — is closed.
- **The sibling-app attack surface is closed by architecture (2026-10-18).**
  The old loopback-TCP arrangement (any UID, any port) where the per-launch
  EngineGate was planned no longer exists; the engine binds only
  `unix://<app-private path>`. The gate itself was never built — superseded.
  Evidence: [docs/archive/root/p1-attack-surface.md](docs/archive/root/p1-attack-surface.md) §4/§8,
  decision record [docs/archive/root/p1-gate-design.md](docs/archive/root/p1-gate-design.md).
- **Delete's 404 is now disambiguated (2026-11-13).** A 404 on a workspace
  the ~30s reap has already taken used to be indistinguishable from a 404 on
  the session itself. The flow now re-lists the workspace's sessions: only a
  successful listing that omits the id counts as `AlreadyGone`; a failed
  listing stays `Failed`, and local state is untouched.
- **Tool activity is now a turn-long timeline; per-turn cost is still
  drawer-only.** Tool rows accumulate by call id across every LLM step of a
  turn (step 2 used to erase step 1), keep first-seen order, and show
  **engine-supplied** durations (`metadata.start_time`/`end_time`) once the
  live `tool_result` arrives — not an app-side guess from frame timing. There
  is no step-grouped view or per-turn cost in the transcript.
- **File diffs: the real-turn prong is now checked (2026-10-29).** The whole
  path is built and JVM-tested (snapshot → tracked files → diff → render),
  and the first measured device turn tracked zero files. The 10-29 pass then
  surfaced a worse miss: `WorkspaceSnapshotter.looksBinary()` used the
  Java-11 `readNBytes`, so on the API 29 device EVERY non-empty file captured
  as binary — no diff content ever stored, and the card reported
  `N file(s) not shown (unreadable…)` for healthy files (deep-analysis-2026-10-27.md
  §9 Defect B). After the portable 512-byte read fix, verification turn z7
  closed the loop: `diff-created(+1/-0)`, diff-edit routes on the earlier
  files, `snapKeys=[4 files]`, `0 unreadable`. The multi-file, real-code-edit
  prong is device-proven in the P4 Gate-2 drives (2026-11-07: two files edited
  in one turn, unified hunks on screen, byte-identical revert).
- **A slow turn can still strand a bubble, but the watchdog now asks first.**
  `streamSend`'s `finally` finalises the live bubble. On an idle expiry the
  frame loop now probes the engine's run state and extends a demonstrably
  busy run for up to three extra 60s windows before cancelling; a run that is
  not busy, or has spent the extension budget, still ends with a server-side
  cancel. A turn whose provider simply never replies leaves an empty bubble
  marked "no reply received" — honest, not fabricated. A FAILED turn
  (finish `reason:"error"`) shows the provider's own wording instead —
  including nested-object `details`, which previously crashed the stream
  update and masked the server's message.
- **First-launch app lock bypass.** On a *fresh* install the first session opens
  without a lock prompt, because there is no stored key at that moment. Later
  cold starts do prompt.
- **Diagnostics and both permission modes are now device-verified; the crash
  archive itself is not.** 2026-11-13: the diagnostics screen, Copy and Share
  were walked; ASK was already proven; AUTO-APPROVE ran a read-only turn with
  zero asks and the setting was restored. A real crash-archive entry has not
  been manufactured (the screen honestly reports "No crash recorded").
- **The `FALLBACK_PROBE_MODEL` literal was removed.** The early agent init now
  runs only when a model is actually chosen; with none selected, no retired
  hardcoded id is fed to the provider any more (that guess was the "large model
  not found in provider" a friend hit on a fresh install). Discovery-first
  bootstrap probes a live id before the app reports ready.
- **Multi-provider plumbing is in; Settings offers four ids, three with device evidence.** See [docs/providers.md](docs/providers.md). Twelve Catwalk ids are curated. `opencode-zen`, `openrouter` and `opencode-go` have completed real turns on a device. Groq was removed as a provider on 2026-12-08 (its 8K-TPM free tier cannot host the agent). Hyper is offered in **Settings only** as an explicitly unverified row so a funded key can be added; onboarding still hides unverified rows. `isKnown` marks a known-good default handshake, not every model or plan.
- **OAuth is not implemented.** Crush exposes /config/refresh-oauth and a Copilot import; the app calls neither. The endpoint that *initiates* an OAuth flow is not in the spec at all, so the redirect capture would have to be built from scratch.
- **`WorkspaceLease` and the force-retry paths are NOT dead scaffolding.** An
  earlier revision of this README called them redundant relics of the
  per-turn-connection era. Re-checked 2026-10: they are the path the send loop
  takes whenever the shared connection is **not** `CONNECTED`. Live at
  `WorkspaceManager.kt:132` and in the ChatViewModel send loop.
- **Instrumented suite — landed and verified ON DEVICE (2026-11-01).** The
  one-time gap ("no `androidTest` instrumentation suite"; the app-lock flow
  covered only by a JVM policy suite while the real credential + Keystore path
  ran on nothing) is closed: **8 `androidTest` tests OK on device** in 326 s
  via `am instrument` — `MainActivityLockFlowTest` (6: gate↔FLAG_SECURE
  contract, recreation-survival of the process-scoped lock state,
  fresh-process-holds-no-decrypted-key, and a **real AndroidKeyStore**
  roundtrip with per-provider isolation + tamper-clears, which the JVM suite's
  stand-in cannot reach) plus the rebuilt `MainActivitySmokeTest` (2). The suite
  has since grown to 6 classes / 15 tests (Status above; API 29 and API 35).
  Throwaway provider slots are cleaned afterwards (0 residue in
  `secure_api_keys.xml`). The CI gate now also compiles the test APK
  (`:app:assembleDebugAndroidTest`) so test-code breakage cannot ship. Honest
  scope, documented in-file: the tests do not answer real biometric prompts —
  those unlock paths carry standing hands-on evidence instead. Evidence:
  [docs/archive/root/external-review-triage.md](docs/archive/root/external-review-triage.md)
  ("App-lock flow verified only manually" row, closed),
  [docs/capabilities.md](docs/capabilities.md).
- **Store/R8/keystore decisions: largely landed; residue still parked.** The
  parking item's two "never shipped" clauses are now closed: lint is green
  since 2026-10-31 (`5325d68` — re-enabled with waivers, fresh release lint
  "No issues found."), and signed release-R8 ran on device 2026-11-02 — the
  `r8probe` signed minified buildType (release signing + R8) completed a
  real streaming turn with a 28.92 MB APK (triage row "R8 minified release:
  runtime unproven" — closed). The repo-root plaintext test key is also
  closed: the owner rotated it at the provider and removed the file on
  2026-11-14 (`decisions-open.md` §3). The remaining human-gated trades —
  the store-level no-lock fail-closed batch and the Play storage declaration
  — are catalogued with their evidence in
  [docs/decisions-open.md](docs/decisions-open.md); the Play release itself is
  deferred by the owner.

## Toolchain

| Component | Version |
|---|---|
| Gradle | 9.8.0 |
| AGP | 9.4.1 |
| Kotlin (KGP) | **2.4.10** — project-owned via `android.builtInKotlin=false` |
| Compose compiler plugin | 2.4.20 — versioned independently, tracks the 2.4 line |
| Compose BOM | 2026.09.00 |
| Build JDK | 25.0.3 (Android Studio's bundled JBR) |
| Bytecode target | 17 (deliberate) |

The KGP/Compose-compiler split is intentional and load-bearing, not an accident:
`android.builtInKotlin=false` in `gradle.properties` means the project owns the
Kotlin version. Both opt-outs exist only to allow that, and AGP 10 removes both.
See [`docs/toolchain.md`](docs/toolchain.md) for the contingency plan.

> An external audit flagged the 2.4.10 / 2.4.20 split as a compatibility
> hazard and suggested matching them. That is worth considering, but the build
> is green across the full JVM suite (152 suites / 1331 tests, 2026-12-17) and
> repeated release builds, so it is a real risk to weigh rather than a
> demonstrated fault. Aligning to 2.4.20 is the safer change if made
> deliberately.

AGP 9 migration notes that silently broke the `exec()` architecture are in
[`app/build.gradle.kts`](app/build.gradle.kts).

Upstream pins: the engine of record is **Crush v0.100.0** since the
2026-11-12 promotion (`PINNED_VERSION` = 0.100.0; `EngineApiContracts.IMPLEMENTED`
stays 0.99.0 because RAILS-PROVEN is the stricter claim). v0.100.0 is the
upstream clean release, published 2026-11-05; the T3 device rails, the
same-destination dispatch and the rollback drill all passed before the merge
(see [docs/engine-acceptance-kit.md](docs/engine-acceptance-kit.md)).
**`tools/fetch-crush.ps1` defaults to 0.100.0** with its SHA-256 pin from the
signed release's checksums.txt (`FetchScriptPinTest` pins the default to the
Kotlin pin AND requires the matching checksum branch, so a bump cannot leave
either half behind). The 0.99.0 pin stays for the rollback drill. The
permission adapter speaks BOTH wire families from the bound engine's own
version: v0.99.0 keeps `yolo` + `/permissions/skip`; v0.100.0+ sends
`permission_mode` (`normal|yolo`) + `/permissions/mode`; an absent or
unparseable version fails safe to the pinned family. Earlier pins for the
record: 0.99.0 was the 2026-11-01 promotion (OpenCode Go model access needs
the `x-opencode-session` header, which exists only from 0.99.0); 0.98.2 was
the 2026-10-27 instrumented upgrade (its z6/z7 D12 ask-delivery evidence
stands); 0.98.1 brought the `unix://` listen scheme; the older 0.97.1 binary
is backed up under `engine-backups/`. A `nightly` tag also exists and is not
used. **Bubble Tea is not used** — it is Crush's terminal UI framework,
compiled into the binary but unreachable from Compose.

## Testing

```powershell
./gradlew :app:testDebugUnitTest :app:assembleRelease   # 152 suites / 1331 tests (per-XML census 2026-12-17)
```

Coverage is broad for pure logic — protocol details, model probing and pricing,
session continuity, Markdown, permission modes, tuning policy, lock policy,
engine compatibility, line diffing, workspace snapshotting, and the real
bootstrap HTTP order against a path-keyed `MockWebServer`.

The suites worth naming, because each pins a defect a green build had hidden:

| Suite | What it pins |
|---|---|
| `DeleteOutcomeTest` | a dropped socket is **not** a successful delete |
| `CrushIoThreadingTest` | the request actually reaches the server |
| `KeySessionLockTest` | `require()` never unlocks the app |
| `SupervisorHysteresisTest` | the **caller's** calm-run contract, where the off-by-one lived |
| `LineDifferTest` | line numbers point at the line they describe |
| `FileChangeCollectorTest` | a real before-image, on a real temp filesystem |
| `RotateKeepingTailTest` | the newest log lines survive rotation |
| `AppLockPolicyTest` | cancel never becomes an unlock |
| `SecureKeyStoreProviderScopeTest` | one credential slot per provider — a second key never destroys the first |
| `RunHandleTest` | a stop during preflight suppresses the POST instead of cancelling the previous run |
| `ProviderSwitchPolicyTest` | a provider switch during a run defers to run exit instead of killing the reply |
| `LockStateTest` | the lock gate's timestamps survive the OS recreating the activity mid-unlock |

**Robolectric cannot test the things that actually break.** The real Keystore
cipher (Robolectric ships no AndroidKeyStore provider — the vault suite swaps in
a reversible stand-in to reach the slot layout), `WorkspaceManager.reattachIfStale`,
`ChatViewModel.send`, and the child-process engine have no automated coverage —
every real crash in this project lived in
exactly that gap. Two of them (`NetworkOnMainThreadException` in delete,
`newSession` on every re-attach) were invisible to unit tests and only surfaced
on a device.

Device scripts:

```powershell
./tools/chaos.ps1        # Layer 1: engine lifecycle via adb (S01–S10)
./tools/chaos-ui.ps1     # Layer 2: UI + Keystore (S16–S21)
```

## Continuous integration

`.github/workflows/android-ci.yml` runs the same gate on every push and
pull request:
`./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease`
(`:app:assembleDebugAndroidTest` was added 2026-11-01 with the instrumented
suite, so test-code breakage cannot ship).
The engine binary is gitignored, so a CI checkout builds a gate APK
**without the embedded engine** — CI proves the code compiles and all
JVM suites pass; runtime behavior still needs real arm64 hardware (see
[Build from source](#build-from-source)).

**Provenance manifest (MODE-25).** Every run — success or failure — attaches
a provenance manifest (also a downloadable workflow artifact) that reports
which certification profile the run represents, measured from the checkout
itself: `engine_blob PRESENT/ABSENT`, the debug APK's sha256 and size, and a
plain-language `certifies` row saying what a green run proves (compile + JVM
suites + lint) and what it does not (on-device engine behavior). The device
gate evidence — real arm64 hardware — is recorded in
[docs/capabilities.md](docs/capabilities.md) and the docs ledger.

**First green recorded 2026-11-02.** The bring-up day's pending item closed on
2026-11-02, and the gate has stayed green: monitor runs 12–20 completed on
2026-11-02, and the chain has been green since (latest at the v0.100.0 merge:
run **43227604396** on `6800c0e`, 2026-11-12). One
flake is on record, not on code: run 16 exited 1 in the unit-test step on code
that passed identically in runs 18–20 (re-trigger documented in the commit
message of `95b2ebf`). Locally, the same day produced three green full-gate
runs — 47m57s, 32m36s and 26m11s (machine-local tee logs `gate-zen-copy`,
`gate-egress2`, `gate-sync`; the first two also built the signed R8 probe
artifact via `:app:assembleR8probe`).

Bring-up facts (measured 2026-11-01, first green recorded 2026-11-02):

- **Runner SDK**: newer `ubuntu-latest` images no longer ship an Android
  SDK, and `android-actions/setup-android@v3` failed on the migrated
  image. The workflow provisions directly from Google's
  `commandlinetools` zip, accepts licenses, installs `platform-tools`,
  and writes `sdk.dir` into a generated `local.properties`.
- **Log access**: the job-log endpoint needs repo admin (measured HTTP
  403 with the push credential), so the failing gate step prints the
  head/tail of the gradle output as `::error::` check-run annotations —
  publicly readable without any log download.
- **Wrapper defect CI caught**: the committed unix `gradlew` invoked
  `java -jar gradle-wrapper.jar`, but the Gradle 9.x wrapper jar carries
  no `Main-Class` manifest attribute — instant
  `no main manifest attribute` exit 1 on Linux. The local lane never
  exercised it (Windows runs `gradlew.bat`, which uses the classpath
  form). Fix: regenerate the wrapper scripts from the tool itself.

## Docs

| Document | Contents |
| Document | Contents |
|---|---|
| [`docs/`](docs/) | Documentation map: the ten current documents plus the archive |
| [`docs/CRUSH-MOBILE-STATUS-AND-DECISIONS.md`](docs/CRUSH-MOBILE-STATUS-AND-DECISIONS.md) | Project state: commit chain, gates, decisions, risk register |
| [`docs/FOUNDATION-GATE-MATRIX.md`](docs/FOUNDATION-GATE-MATRIX.md) | A-G gate disposition and R-row status |
| [`docs/capabilities.md`](docs/capabilities.md) | What works vs. what does not, per feature |
| [`docs/background-execution.md`](docs/background-execution.md) | Background execution: D1 decision, foreground-service design, R17 measurement |
| [`docs/project-analysis.md`](docs/project-analysis.md) | Architecture, known defects, capability plan |
| [`docs/ui-spec.md`](docs/ui-spec.md) | UI/UX spec and roadmap |
| [`docs/toolchain.md`](docs/toolchain.md) | Versions, AGP 10 contingency, backup plan |
| [`docs/engine-acceptance-kit.md`](docs/engine-acceptance-kit.md) | Per-engine-version acceptance (T0-T3) |
| [`docs/providers.md`](docs/providers.md) | Provider ids, adding one, why OAuth is absent |
| [`docs/decisions-open.md`](docs/decisions-open.md) | Human-gated decisions and their status |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Attribution convention, build and test rules |
## Licence and attribution

**Crush is licensed under FSL-1.1-MIT, not MIT.** See
[charmbracelet/crush LICENSE.md](https://github.com/charmbracelet/crush/blob/main/LICENSE.md).
This app redistributes the Crush binary, so its terms apply directly.

FSL-1.1-MIT grants use and redistribution for permitted purposes, requires that
redistributions retain and link the licence and copyright notices, restricts
competing commercial use, and **≥ converts each version to MIT on the second
anniversary of its availability**. The bundled build is now **v0.100.0** (the
upstream clean release, published 2026-11-05; promoted to this repo's engine
of record 2026-11-12 — see the Upstream pins note in Toolchain), so its
future-MIT date computes to two years from publication; confirm it against
upstream before relying on MIT terms for that version. The backup of the
retired v0.97.1 binary under `engine-backups/` has its own future-MIT date.

> An earlier revision of this README stated "Crush is MIT-licensed". That was
> wrong. Verify licence claims against upstream before repeating them.

The licence gap that this section used to record is closed. The repo root now
carries both files (added 2026-11-02, commit `0741e77`):

- **[`LICENSE`](LICENSE) — MIT, © 2025-2026 sadi21863-bit (Crush Mobile).**
  It covers THIS REPOSITORY'S code: the Kotlin app, its UI, its tests and its
  build scripts.
- **[`NOTICE.md`](NOTICE.md) — the third-party attribution an APK build must
  ship alongside the app.** The embedded engine `libcrush.so` is
  **FSL-1.1-MIT** (Copyright 2025-2026 Charmbracelet, Inc., terms linked there),
  the OpenCode-derived segment inside the engine lineage carries its MIT text
  verbatim, and the runtime dependencies surfaced in the shipped APK are
  tabled (AndroidX/Compose, OkHttp + OkHttp-SSE, junixsocket, Gson,
  kotlinx-coroutines — all Apache-2.0; test-only deps ship nowhere).

One caveat survives the paperwork: legal review of FSL "Competing Use" is
still recommended before any commercial distribution of the bundled engine.

Bubble Tea is MIT-licensed. This repository is not affiliated with Charm or
OpenCode Zen. You supply your own provider API keys; they are never committed.

## Tree-verification pass 2026-10-31

Spot-checked against the current tree; items not listed above were found accurate:

- All 17 named test suites exist, including `RotateKeepingTailTest`,
  `RetentionPruneTest`, `SecretMaskingTest` (top-level classes inside
  `AppLogTest.kt`); `ChatStateMergeTest` added 2026-10-31 (`ce43c7a`).
  Instrumentation suite note: this October-31 pass said none existed; the
  suite since landed and runs on device - see the `androidTest` section
  above (8 tests on 2026-11-01; now 15 across 6 classes, 2026-12-09).
- `minSdk 29` / `targetSdk 36` / `compileSdk 37` (`app/build.gradle.kts:58/59/44`;
  anchors re-checked 2026-11-08 — they were 54/55/40 when this pass ran),
  `useLegacyPackaging = true`, `android.builtInKotlin=false`
  (`gradle.properties:42`), Kotlin 2.4.10 / Compose-compiler 2.4.20 / BOM
  2026.09.00, Gradle wrapper 9.8.0 all re-confirmed.
- `CrushSession.DEFAULT_MODEL` is still `""`; `Providers.ALL` offers exactly
  13 Catwalk ids; no `FALLBACK_PROBE_MODEL` literal anywhere in the tree.
- `WorkspaceManager.kt:132` (least-recent-attach field) and the D12 fan-out +
  `mergeReplay`/`modelSelection` fixes in `ChatViewModel.kt` (`ce43c7a`),
  the D13 error card ("This reply failed" + Retry, `0dca731`), and the
  a67aee5 UI batch ("Unlock Crush Mobile", "Open chats list", save spinner,
  StatusRow spoken merge) all verified present.
- D11 commit `9498a67`, baseline commit `4e67aae…` and tag
  `baseline/2026-10-17` verified. `WorkspaceLease`/force-retry still live.
- Not run this session: any gradle command (forbidden here), so 455 is a
  structural `@Test` count, not a runner count. (Re-checked 2026-11-08 the same
  way, still no gradle: the grep count is now **594** across 57 files.)

- Engine of record updated later in the day: the bundled build is now
  **v0.99.0** (promoted 2026-11-01, published 2026-10-29); see the Upstream
  pins note in Toolchain for the pin and the engine-of-record trail.

- Engine of record updated again 2026-11-12: **v0.100.0** (published
  2026-11-05) after the T3 device rails, the same-destination dispatch and
  the rollback drill all passed; the post-merge gate was runner-verified at
  **689 tests across 74 suites**, and the **2026-11-14 census was 716 tests
  across 76 suites**. Those are historical records; the current count is in
  the Status block above (**152 suites / 1331 tests**, 2026-12-17). See
  [docs/archive/root/v0100-ladder-plan-2026-11-12.md](docs/archive/root/v0100-ladder-plan-2026-11-12.md).