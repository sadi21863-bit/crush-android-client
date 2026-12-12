# P1 cross-UID proxy experiment - 2026-12-12

Device: Redmi Note 7 Pro, **API 29**, serial `bbf8ca69`. App UID **10317**, shell
UID **2000** - genuinely different Android UIDs, not two processes of one UID.

Build: `assembleDebug` of `01a8d80`+ (EnginProxy hardened: per-generation token,
post-resolution public-destination policy, capped tunnels, bounded handshake,
relay pruning, generation-owned lifecycle).

## What was run

The app was launched so its engine started and `CrushEngine` brought the
egress bridge up. `app.log` recorded:

```text
D/EngineProxy: bridge up on 127.0.0.1:40025 (authenticated)
```

Note what is NOT in that line: the token. Only the port is logged.

Then, from `adb shell` (UID 2000 - the cross-application case):

```text
printf 'CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n' \
  | nc 127.0.0.1 40025 | head -1
```

## Result

```text
HTTP/1.1 407 Proxy Authentication Required
```

Why this is the right evidence:

- A TCP-level refusal would produce **no HTTP response at all** (`nc` would
  print nothing and exit). Receiving a well-formed 407 proves the socket
  accepted a DIFFERENT UID's connection - loopback is host-wide on Android, as
  the audit claimed - and that the bridge refused it *at the protocol layer*.
- The refusal happens **before the resolver**: the unit test
  `an unauthenticated CONNECT is refused before resolution` asserts the
  resolver is never called, so a cross-UID peer learns nothing about what the
  bridge can reach.

A `curl -x http://127.0.0.1:40025 https://example.com` probe returned `000`
(no status), i.e. curl could not complete a tunnel; that is consistent with the
407 and is not relied on as primary evidence because curl's exit path for a
proxy 407 is not a status line.

## Negative control (by inspection, not by running an old build)

Before this change the same CONNECT had no credential check and answered
`HTTP/1.1 200 Connection established`, after which the bridge relayed to any
destination - including loopback, RFC1918 and link-local. That is the state the
407 replaces.

## Limits

- The probe proves the refusal. The positive path (a correct token yields 200)
  is exercised by the real engine on every turn; the token is intentionally not
  printed anywhere, so it cannot be replayed from the shell.
- API 29 only for this run.
## End-to-end verification after the hardening (same session)

A real provider turn was run on the same build, and the log shows BOTH paths
side by side:

```text
12:18:16  D/EngineProxy: rejecting CONNECT: missing or wrong proxy credentials
12:18:16  D/EngineProxy: rejecting CONNECT: missing or wrong proxy credentials
12:22:23  D/EngineProxy: CONNECT opencode.ai:443 ok
12:22:23  D/EngineProxy: CONNECT opencode.ai:443 ok
12:22:27  ExecutionController: ... type=RUN_COMPLETE
```

- The two `rejecting` lines are the shell-UID probes above (no credential).
- `CONNECT ... ok` is the GO ENGINE, which means Go's `httpproxy` parsed the
  userinfo from `HTTPS_PROXY` and sent `Proxy-Authorization: Basic ...` - the
  assumption the whole design rests on, now measured rather than assumed.
- `RUN_COMPLETE` plus a rendered `OK` reply prove egress and the turn path are
  intact: the hardening did not break the product.

## Verdict

**P1 verified on hardware**: authenticated engine egress works, cross-UID use is
refused at the proxy (407) after the socket accepted the connection, and the
token never appears in the log.