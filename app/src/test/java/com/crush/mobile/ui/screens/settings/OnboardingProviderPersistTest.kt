package com.crush.mobile.ui.screens.settings

import android.content.Context
import com.crush.mobile.data.local.KeySession
import com.crush.mobile.data.local.SettingsDataStore
import com.crush.mobile.data.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The onboarding hand-off's provider persist (2026-12-08).
 *
 * Onboarding navigates to Chat as soon as its callback fires, and Chat's first
 * bootstrap resolves the provider from the PERSISTED settings to choose which
 * key scope to unlock. The original code used the fire-and-forget
 * [SettingsViewModel.saveProviderId], so the write could lose that race.
 *
 * Measured on a fresh API 33 install (Samsung SM-G770F): the key landed under
 * `opencode-go`, the persisted provider stayed the `opencode-zen` default, and
 * Chat reported "no API key - add one in Settings" while a valid key sat in
 * the vault. It was invisible until a non-default provider was chosen, because
 * the default masked the race.
 *
 * This pins the property the caller depends on: when the awaited write
 * returns true, the value is already observable through the same repository
 * flow Chat reads. It cannot pin the Composable's call site, so the device
 * observation above is the evidence that the call site matters.
 */
@RunWith(RobolectricTestRunner::class)
class OnboardingProviderPersistTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun viewModel(): SettingsViewModel =
        SettingsViewModel(SettingsRepository(SettingsDataStore(context, KeySession())))

    @Test
    fun `an awaited provider write is observable as soon as it returns`() = runBlocking {
        val viewModel = viewModel()

        val ok = viewModel.saveProviderIdAwait("openrouter")
        assertTrue("the awaited write must report success", ok)

        // The exact read Chat's bootstrap performs.
        val persisted = viewModel.settingsRepository.settings.first().providerId
        assertEquals(
            "chat would bootstrap the WRONG provider and read a missing key scope",
            "openrouter",
            persisted
        )
    }

    @Test
    fun `the default provider is written just as concretely`() = runBlocking {
        // Picking the default must behave identically: the bug was masked by
        // the default, never absent for it.
        val viewModel = viewModel()
        viewModel.saveProviderIdAwait("opencode-go")

        assertTrue(viewModel.saveProviderIdAwait("opencode-zen"))
        assertEquals(
            "opencode-zen",
            viewModel.settingsRepository.settings.first().providerId
        )
    }
}
