# Providers

How this app chooses which model provider to talk to, and how to add another.

## The short version

The provider id is **Catwalk's**, not the provider's public name. It is sent
verbatim to Crush, which resolves it through its own catalogue and returns
`HTTP 500 {"provider with ID ... not found"}` for anything it does not recognise.

| What you might type | Whether it is a real id |
|---|---|
| `opencode` | **no** â€” this is what caused a 500 in this project |
| `opencode-zen` | yes |
| `opencode-go` | yes - a separate id from `opencode-zen` (not the bare `opencode`) |
| `openrouter` | yes â€” plain, no prefix |

Source of truth: `charmbracelet/catwalk`,
`internal/providers/configs/<id>.json`, whose `id` field is the canonical
identifier. Read on 2026-10-13.

One exception, verified in source on 2026-10-16: **`hyper` is not a Catwalk
config file.** Crush registers it inside `internal/config/load.go` as
`catwalk.InferenceProvider("hyper")`, reading `HYPER_API_KEY` from the
environment. Its id comes from that line, not from a JSON file.

## Version caveat

The engine embeds a Catwalk *snapshot*, not Catwalk `main`. This caveat was
written against **0.97.1** and still holds â€” the bundled build moved to
**v0.98.2+dirty** (bundled since `d50f26e`, 2026-10-29), then to the upstream
clean release **v0.99.0** (engine of record 2026-11-01), and now to
**v0.100.0** (engine of record since the 2026-11-12 merge), each with its own,
still-not-`main` snapshot. Ids
read from `main` may not resolve on this engine:

- a provider added to Catwalk after the pinned snapshot shipped may not exist on device
- one removed since may no longer be offered

`GET /v1/workspaces/{id}/providers` remains the authority at runtime. The table in
`domain/provider/Providers.kt` is what the settings screen *offers*, not a
guarantee that the engine will accept.

**That endpoint is also credential-dependent.** On device it listed only
`opencode-zen` and `opencode-go` â€” because only a Zen key was stored. A provider
you have never configured may simply not appear.

## What is offered

Twelve, curated from Catwalk's ~45. Listing all of them would bury the two that
matter to someone without a budget, and every extra row is another chance to
offer an id this engine's pinned Catwalk does not know.

| id | Free tier? | Notes |
|---|---|---|
| `opencode-zen` | **no** (as of 2026-10-11) | verified end to end; free tier withdrawn |
| `hyper` | **no** | approved accounts see no free tier or credits (first-hand 2026-10-17); prepaid from $5. Offered in **Settings only** as an unverified row at the owner's request (2026-12-08) so a funded key can be added; no chat turn has completed |
| `openrouter` | **yes** â€” `:free` models | **verified end to end (2026-10-17)** â€” probe â†’ turn streamed, finish `end_turn`. 50 req/day free below $10 of purchased credit, 1000/day at â‰¥$10; no card needed |
| `opencode-go` | no | subscription, $10/mo; **verified end to end 2026-11-02** on its paid lanes (`deepseek-v4.1-flash`, `glm-5.3-flash`, `deepseek-v4-pro`); `isKnown=true` since 2026-11-18 (device-proven); the catalogue/chat wiring stays plan-dependent |
| `cerebras` | **$5 once** | one-time credit after adding a payment card; 30-day expiry |
| `deepseek` | **no** | cheap, not free; no free tier confirmed (2026-10-17) |
| `openai` | no | |
| `anthropic` | no | |
| `gemini` | **yes** | free: 3.x flash models; free-tier content is reviewed/used for training |
| `vertexai` | no | service-account credentials |
| `xai` | no | |
| `copilot` | n/a | **OAuth, not supported yet** â€” see below |

Deep-dive research for every row: [`providers/`](archive/providers/) â€” one .md per
provider, sourced from official pages on 2026-10-17. The ranking and the
Cross-provider summary live in [provider-research-2026-10-17.md](archive/root/provider-research-2026-10-17.md).

`isKnown` is true for exactly three entries: `opencode-zen` (the original),
`openrouter` (full agent turn streamed on device 2026-10-17 - note its first
probe id, `google/gemma-4-31b-it:free`, failed and the fallback order is
load-bearing), and `opencode-go` (paid lanes device-proven 2026-11-02; its
catalogue/chat wiring is plan-dependent but the id is the owner's working
provider). Hyper stays `isKnown = false` and is offered in **Settings only** as
an owner-authorized unverified row (2026-12-08) so a funded key can be added;
no chat turn has completed. Groq was removed as a provider on 2026-12-08 (its
8K-TPM free tier cannot host the agent). Everything else is labelled
unverified because no key has completed a handshake against it on a device. A
row labelled available that 500s on first use is worse than one labelled
unverified, because the user pays the key-setup cost first.

### Charm Hyper, specifically

Everything below is from Charm's official documentation and a live probe, read
on 2026-10-16 â€” not from inference:

- Docs: <https://hyper.charm.sh>. API base: `https://hyper.charm.land/v1`.
- Keys start `sk-hyper-`. Crush reads `HYPER_API_KEY` and an env assignment takes
  precedence over anything else, so pasting `HYPER_API_KEY=sk-hyper-...` into the
  key field works â€” `normalizeApiKey` strips the `NAME=` prefix.
- `GET /v1/models` returns HTTP 200 with 22 models **without auth**, so the model
  picker fills in before any key is stored.
- `GET /v1/credits` returned `{"balance":100}` on the 2026-10-16 probe â€” but the
  Hyper **FAQ (read 2026-10-17) says the monthly free Hypercredit allowance has
  been retired**, and new signups land on a **waitlist** ("You're on the
  waitlist" after email verification). First-hand confirmation the same day:
  this project's waitlisted account came back **approved**, and the approved
  account shows **no free tier and no free credits** â€” prepaid from $5 is the
  smallest entry. Details in `providers/hyper.md`.
- The documented error set is 401/5xx. There is **no 402/403 plan gate** the way
  OpenCode Zen has â€” worth stating because the Zen failure mode ("key works,
  every model refused") has already cost this project real debugging time.
- Crush's own sign-in for Hyper is a **device-code flow** (Crush prints a URL and
  a code, the user opens it in a browser and pastes the code back). That matters
  here: it is the one auth path that does not need an app link or a claimed
  loopback scheme, which is exactly what blocked OAuth for every other provider.

Not verified for Hyper specifically: a key has not yet completed a chat turn
on-device. Its approved real key authenticated and listed 23 live models, but
every call returned `402 authentic-but-unfunded` (the account sits at $0), so
`Providers.kt` keeps the row `isKnown = false`. That is a funding ceiling, not
a handshake defect; see the provider verification matrix in
[capabilities.md](capabilities.md) for what each id has actually proven.

## Testing without a paid plan

OpenCode Zen's free tier is **withdrawn** â€” measured, see
[project-analysis.md](project-analysis.md) Â§1a. The key authenticates and lists
43 models but can call none: 33 Ã— HTTP 402, and the ten `*-free` ids Ã— HTTP 403.

So for end-to-end testing, the realistic free routes (ranked by
[provider-research-2026-10-17.md](archive/root/provider-research-2026-10-17.md)):

1. Settings â†’ Provider â†’ **OpenRouter â€” the project's test provider.** 16
   `:free` models live today; the caps are per-REQUEST (20/min, 50/day below
   $10 of purchased credit), NO per-token cap, and free models carry 256Kâ€“1M
   contexts, so the agent's ~11.4K-token request fits.
   Key: <https://openrouter.ai/keys> (`sk-or-...`).
2. **Gemini API** â€” free tier for 3.x flash models, but free-tier content is
   reviewed/used for training. Key via <https://aistudio.google.com>.
3. **Hyper is offered in Settings as an unverified row** at the owner's
   request (2026-12-08) so a funded key can be added; approved accounts see no
   free tier or credits (first-hand 2026-10-17); prepaid starts at $5. Cerebras needs a card for its $5
   credit, and Zen's free tier is intentionally restricted to OpenCode
   clients.

Paste the key whole, env assignment included if that is what you copied, then
pick a model. On OpenRouter choose one whose id ends `:free`.

Crush's bundled Catwalk snapshot decides which provider models are visible.
Since engine v0.98.1 (the bundled build is now **v0.100.0**, engine of record
since 2026-11-12) the OpenRouter snapshot is fresh (15 `:free` models with
shapes â€” `dots-studio/dots-3-note-preview:free` among them).

## OAuth is not implemented

Crush exposes `POST /v1/workspaces/{id}/config/refresh-oauth` and a Copilot
import. **The app calls neither** â€” there are zero OAuth references in the
source.

That is a deliberate gap rather than an oversight. `refresh-oauth` takes a
`provider_id` and `scope` and expects a token that *already exists*; the endpoint
that **initiates** an OAuth flow is not in the 68-endpoint spec at all. Wiring it
properly needs:

1. start the provider's auth flow
2. capture the redirect â€” Android app links (`android:autoVerify`) or a claimed
   loopback `intent://` scheme; a device-code flow needs neither
3. store the resulting token where Crush's credential store reads it
4. call `refresh-oauth` to keep it alive

Today step 2 needs a domain you control or a claimed loopback scheme, and neither
is configured. **Hyper is the exception**: its device-code flow (see above)
removes step 2 entirely, so if OAuth is ever wired up, that is the one to start
with. Until then, Hyper keys are pasted like any other.

It is worth doing: a Copilot or ChatGPT subscription is the cheapest route to a
*working* paid provider, and it is the one route that does not need this app to
hold a provider's raw API key.

> **2026-10-31: user asked whether OpenCode offers OAuth â€” verified no.**
> The Console/Go family authenticates third-party clients with a **pasted
> Console API key only** (`oc_sk_...`, one-time-shown; Harnesses doc
> "Get an API key"). Its ONLY OAuth is the Console **MCP server**
> (`opencode.ai/console/mcp`, browser sign-in with dynamic client
> registration) for *workspace management*, not model inference. The engine
> binaries back this: `github.com/login/device` + `refresh-oauth` exist in
> both 0.98.2 and 0.99.0 (Copilot-class device flows), but no
> `opencode.ai/console` OAuth surface exists in either. **Decision recorded
> the same day: no OAuth batch** â€” keeping the deliberate gap documented
> above rather than wiring a flow the only candidate provider (this
> family) does not offer, per the user's pick. The Copilot device-flow
> remains the one real OAuth feature the engine backs, if it is ever
> wanted. Related registry findings recorded the same day: Go requires
> `x-opencode-session` on every request AND only engines from 0.99.0 onward
> carry it (0.98.2 has none) â€” see `docs/providers/opencode-go.md`.

## Adding a provider

1. Confirm the id. Either Catwalk's `internal/providers/configs/`, or â€” for
   providers Crush registers in `internal/config/load.go` rather than Catwalk â€”
   that registration line. Do not derive the id from the provider's name.
2. Add a `Provider` entry in `domain/provider/Providers.kt` with an honest
   `isKnown`.
3. Add a `ProvidersTest` case. Its invariant today: plain `opencode` is never
   an id, no id is a `-`-prefix of another (ambiguity, not bare names, is the
   hazard â€” `openai`/`anthropic` taught the suite that bare names are
   legitimate Catwalk ids), and ids stay unique with non-blank key hints.
4. Never add it to a default path or a hardcoded model list. The app is
   dynamic-model-only by design; a hardcoded id is what produced
   `large model not found in provider`.

## Deep-dive research files

One file per provider in [`providers/`](archive/providers/), researched from official
sources on 2026-10-17: `gemini.md`, `hyper.md`, `groq.md`, `openrouter.md`,
`opencode-zen.md`, `opencode-go.md`, `deepseek.md`, `openai.md`,
`anthropic.md`, `cerebras.md`, `vertexai.md`, `xai.md`, `copilot.md`. The
cross-provider ranking lives in
[provider-research-2026-10-17.md](archive/root/provider-research-2026-10-17.md).
