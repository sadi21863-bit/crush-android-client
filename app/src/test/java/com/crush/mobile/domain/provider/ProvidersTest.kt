package com.crush.mobile.domain.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provider resolution.
 *
 * These pin the rules the plumbing depends on. None of them are clever; each one
 * exists because the alternative is a provider change that half-applies, which
 * surfaces as a turn failing with a message about the wrong provider.
 */
class ProvidersTest {

    @Test
    fun `the default is the provider that has been verified`() {
        assertEquals("opencode-zen", Providers.DEFAULT.id)
        assertTrue(Providers.DEFAULT.isKnown)
    }

    @Test
    fun `an unknown id resolves to the default rather than failing`() {
        // A provider id persisted by an older build must not strand the user
        // behind a settings screen they cannot reach. Losing the preference is
        // recoverable; not booting is not.
        assertSame(Providers.DEFAULT, Providers.resolve("some-provider-from-the-future"))
    }

    @Test
    fun `a null id resolves to the default`() {
        assertSame(Providers.DEFAULT, Providers.resolve(null))
        assertSame(Providers.DEFAULT, Providers.resolve(""))
    }

    @Test
    fun `a known id resolves to itself`() {
        assertEquals("opencode-go", Providers.resolve("opencode-go").id)
    }

    @Test
    fun `the bare name opencode is not accepted`() {
        // Crush returns HTTP 500 "provider with ID opencode not found" for this.
        // If it ever appeared in ALL it would fail every turn, so the test below
        // plus this one together guard the id vocabulary.
        assertNull(Providers.byId("opencode"))
    }

    @Test
    fun `no id is a prefix of another, and opencode alone is not an id`() {
        // This test previously asserted no id is ever a bare provider name, and
        // failed the build the moment real Catwalk ids went in: `openai` and
        // `anthropic` ARE plain. The assumption was wrong, not the table.
        //
        // The invariant that actually matters is ambiguity. Plain `opencode` 500s
        // on the engine, and `opencode-zen` / `opencode-go` sit under that same
        // stem - which is precisely how someone ends up sending `opencode`.
        assertNull("plain opencode 500s on the engine", Providers.byId("opencode"))

        val ids = Providers.ALL.map { it.id }
        for (a in ids) {
            for (b in ids) {
                if (a != b) {
                    assertTrue(
                        "`$a` is a prefix of `$b` - ambiguous provider ids",
                        !b.startsWith("$a-")
                    )
                }
            }
        }
    }

    @Test
    fun `every provider carries a hint about where its key comes from`() {
        // A provider the user cannot obtain a key for is not usable, and an
        // empty hint is indistinguishable from one we forgot to fill in.
        assertTrue(Providers.ALL.all { it.keyHint.isNotBlank() })
    }

    @Test
    fun `every provider has a display name`() {
        assertTrue(Providers.ALL.all { it.displayName.isNotBlank() })
    }

    @Test
    fun `ids are unique`() {
        // A duplicate would make resolution ambiguous and BY-ID ambiguous with it.
        assertEquals(
            Providers.ALL.size,
            Providers.ALL.map { it.id }.distinct().size
        )
    }

    @Test
    fun `opencode-go is known after the device-proven promotion`() {
        // 2026-11-18: the owner's Go key runs against this build on device
        // (engine 0.99.0) - chat boots straight to the bound workspace and
        // turns stream. The old `false` described the pre-promotion build.
        assertTrue("device-proven on engine 0.99.0", Providers.byId("opencode-go")!!.isKnown)
    }

    @Test
    fun `the pickers offer only providers tested on this build`() {
        // 2026-11-18 directive: the UI must not advertise an integration that
        // has never completed a handshake - the user would pay the key-setup
        // cost before finding out. isKnown is the gate; hidden rows stay in ALL
        // so a persisted id still resolves and boots.
        assertEquals(
            listOf("opencode-zen", "openrouter", "opencode-go"),
            Providers.AVAILABLE.map { it.id }
        )
        assertTrue(Providers.AVAILABLE.all { it.isKnown })
        listOf(
            "hyper", "cerebras", "deepseek", "openai", "anthropic",
            "gemini", "vertexai", "xai", "copilot"
        ).forEach { id ->
            assertFalse(
                "$id is untested and must stay hidden from pickers",
                Providers.AVAILABLE.any { it.id == id }
            )
        }
    }

    @Test
    fun `an untested provider with a stored key stays offerable`() {
        // Hiding a row the user already configured would let one switch away
        // strand that credential with no way back. Settings passes the vault
        // ids (and the selected id); onboarding passes none.
        assertTrue(Providers.offerable(emptySet()).none { it.id == "hyper" })
        assertTrue(Providers.offerable(setOf("hyper")).any { it.id == "hyper" })
        assertEquals(
            "an unknown extra id must change nothing",
            Providers.AVAILABLE.map { it.id },
            Providers.offerable(setOf("nothing-stored")).map { it.id }
        )
    }

    @Test
    fun `openrouter is offered because it has a real free tier`() {
        // The route to testing while Zen's free tier is withdrawn: OpenRouter's
        // :free models are callable with a plain API key.
        val or = Providers.byId("openrouter")!!
        assertTrue(or.hasFreeTier)
        assertEquals("openrouter.ai/keys", or.keyHint)
    }

    @Test
    fun `openrouter carries the measured probe order and compat base`() {
        // Live measurement 2026-10-17: /api/v1/models?max_price=0 returned 18
        // free rows; exactly these listed "tools" in supported_parameters and
        // the ORDER here mirrors capability plus moderation (a moderated free
        // route can refuse agent content, so north-mini-code sorts last).
        val or = Providers.byId("openrouter")!!
        assertEquals("https://openrouter.ai/api/v1", or.modelsBase)
        assertEquals(
            listOf(
                "google/gemma-4-31b-it:free",
                "nvidia/nemotron-3-super-120b-a12b:free",
                "thinkingmachines/inkling-small:free",
                "dots-studio/dots-3-note-preview:free",
                "cohere/north-mini-code:free"
            ),
            or.preferredModelIds
        )
        // Every preferred id must today be a :free variant - the whole point
        // of the list is to keep the app off paid routes while testing.
        assertTrue(
            or.preferredModelIds.all { it.endsWith(":free") }
        )
    }

    @Test
    fun `the free tier list is not empty and excludes paid providers`() {
        assertTrue("testing needs somewhere to point at", Providers.FREE_TIER.isNotEmpty())
        assertTrue(
            "a paid provider must never be offered as free",
            Providers.FREE_TIER.none { it.id == "openai" || it.id == "anthropic" }
        )
    }

    @Test
    fun `opencode-zen is NOT advertised as having a free tier`() {
        // Measured 2026-10-11: every one of its 43 models is now 402 or 403. The
        // catalogue still lists ten `-free` ids, which is how it stayed advertised.
        assertFalse(Providers.byId("opencode-zen")!!.hasFreeTier)
    }

    @Test
    fun `hyper is no longer advertised as free after the allowance retirement`() {
        // 2026-10-17: Hyper's FAQ retires the monthly free Hypercredit allowance,
        // and a real waitlisted-then-approved account (first-hand, this project)
        // shows no free tier and no credits. Advertising it as free sent testers
        // into a waitlist for nothing. See docs/providers/hyper.md.
        assertFalse(Providers.byId("hyper")!!.hasFreeTier)
    }

    @Test
    fun `deepseek and cerebras are not free tiers either`() {
        // DeepSeek has no free tier or trial credit on any current official page
        // (docs/providers/deepseek.md, 2026-10-17). Cerebras grants $5 once,
        // only after adding a payment card, and it expires in 30 days - a trial,
        // not a free tier. None of the three flags may drift back to true
        // without new evidence.
        assertFalse(Providers.byId("deepseek")!!.hasFreeTier)
        assertFalse(Providers.byId("cerebras")!!.hasFreeTier)
    }

    @Test
    fun `groq was removed and resolves to the default`() {
        // 2026-12-08: Groq was removed as a provider (8K-TPM free tier cannot
        // host any agent shape). A stale persisted id must still boot: the
        // resolver falls back to the default rather than failing.
        assertNull(Providers.byId("groq"))
        assertFalse(Providers.AVAILABLE.any { it.id == "groq" })
        assertSame(Providers.DEFAULT, Providers.resolve("groq"))
    }

    @Test
    fun `Hyper is offered in Settings as unverified, never in onboarding`() {
        // 2026-12-08: the owner asked to add a funded Hyper key later. Settings
        // may offer an owner-authorized experimental row; first-run onboarding
        // stays tested-only and the row is labelled unverified there.
        val hyper = Providers.byId("hyper")!!
        assertFalse(hyper.isKnown)
        assertTrue(hyper.offeredUnverified)
        assertFalse(Providers.AVAILABLE.any { it.id == "hyper" })
        assertTrue(Providers.settingsOfferable(emptySet()).any { it.id == "hyper" })
        assertTrue(
            "a stored key also keeps an untested row in Settings",
            Providers.settingsOfferable(setOf("cerebras")).any { it.id == "cerebras" }
        )
    }

    @Test
    fun `zen's models base matches the catalogue client's default`() {
        assertEquals(
            "https://opencode.ai/zen/v1",
            Providers.byId("opencode-zen")!!.modelsBase
        )
    }

    @Test
    fun `every models base, when present, is a well formed https base`() {
        Providers.ALL.forEach { p ->
            if (p.modelsBase != null) {
                assertTrue(
                    "${p.id} modelsBase is not a plain https base: ${p.modelsBase}",
                    p.modelsBase!!.startsWith("https://") && !p.modelsBase!!.endsWith("/")
                )
            }
        }
    }

    @Test
    fun `copilot is listed but labelled as needing OAuth`() {
        // So its absence is a known gap rather than an oversight, and the user is
        // not sent to paste a key that does not exist.
        val cp = Providers.byId("copilot")!!
        assertFalse(cp.isKnown)
        assertTrue(
            "must not imply a pasteable key exists: ${cp.keyHint}",
            cp.keyHint.contains("OAuth", ignoreCase = true)
        )
    }

    @Test
    fun `isUnknownToApp recognises an id this build has never seen`() {
        assertTrue(Providers.isUnknownToApp("a-brand-new-provider"))
        assertFalse(Providers.isUnknownToApp("opencode-zen"))
    }

    @Test
    fun `resolution is stable across repeated calls`() {
        // setProvider compares against the resolved id to decide whether to
        // re-bootstrap, so an unstable resolver would either no-op a real change
        // or loop forever on a no-op change.
        val first = Providers.resolve("opencode-go").id
        val second = Providers.resolve("opencode-go").id
        assertEquals(first, second)
    }
}