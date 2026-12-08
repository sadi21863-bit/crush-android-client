package com.crush.mobile.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.crush.mobile.data.repository.SettingsRepository
import com.crush.mobile.domain.model.AppSettings
import com.crush.mobile.domain.model.PermissionMode
import com.crush.mobile.domain.model.ReasoningDisplay
import com.crush.mobile.domain.model.TuningPolicy
import com.crush.mobile.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    /** Non-fatal problem worth showing, e.g. a failed Keystore write. */
    val error: String? = null,
    /**
     * Provider ids holding ciphertext in the vault right now - the per-row
     * "key stored" badges. Deliberately a SNAPSHOT refreshed with settings,
     * not part of [settings]: the settings flow describes the ACTIVE provider's
     * key (hasApiKey/hint), while this describes every slot, per [SettingsRepository.providersWithKeys].
     */
    val vaultIds: Set<String> = emptySet()
)

class SettingsViewModel(
    /** Exposed so the tuning section can read the device profile. */
    val settingsRepository: SettingsRepository
) : ViewModel() {

    val repo: SettingsRepository get() = settingsRepository

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                _uiState.value = _uiState.value.copy(settings = settings)
                refreshVaultIds()
            }
        }
    }

    /**
     * Re-reads slot presence. Called on every settings emission: saving a key,
     * deleting one, or switching provider all rewrite settings, so all three
     * user-reachable vault mutations refresh the badges with no extra wiring.
     * The read is the store's metadata (which slots hold ciphertext) and never
     * decrypts, so running it here does not put plaintext anywhere near the UI.
     */
    private suspend fun refreshVaultIds() {
        val ids = withContext(Dispatchers.IO) {
            runCatching { settingsRepository.providersWithKeys() }.getOrDefault(emptySet())
        }
        _uiState.value = _uiState.value.copy(vaultIds = ids)
    }

/**
     * Saves the key and REPORTS whether it worked.
     *
     * This must suspend and return a result rather than fire-and-forget:
     * an earlier version swallowed the failure inside its own launch{}, so the
     * caller's runCatching{}.isSuccess was always true and onboarding navigated
     * into chat with no key stored at all.
 *
     * An uncaught exception here also killed the process outright (no FATAL
     * EXCEPTION in logcat), so the failure must never escape.
     */
    suspend fun saveApiKeyAwait(key: String, providerId: String): Boolean =
        runCatching { settingsRepository.saveApiKey(key, providerId) }
            .onFailure {
                AppLog.e(TAG, "saveApiKey failed", it)
                _uiState.value = _uiState.value.copy(
                    error = "Could not save the API key. Unlock may have been cancelled."
                )
            }
            .onSuccess { _uiState.value = _uiState.value.copy(error = null) }
            .isSuccess

    fun saveApiKey(key: String, providerId: String) {
        viewModelScope.launch { saveApiKeyAwait(key, providerId) }
    }

    /**
     * Removes the stored credential for [providerId].
     *
     * Scoped, because the vault holds one key per provider: deleting the Hyper
     * key must not take the Zen key with it. Also clears the in-memory copy in
     * KeySession, otherwise the app would keep serving a deleted key from the
     * process heap until the next lock.
     */
    fun clearApiKey(providerId: String) {
        viewModelScope.launch {
            runCatching { settingsRepository.clearApiKey(providerId) }
                .onFailure {
                    AppLog.e(TAG, "clearApiKey failed", it)
                    _uiState.value = _uiState.value.copy(error = "Could not delete the key.")
                }
                .onSuccess { _uiState.value = _uiState.value.copy(error = null) }
        }
    }

    /**
     * Persists the provider the next agent start will use.
     *
     * Only writes the setting. The chat layer reads it when it opens a
     * workspace, so this changes the NEXT bootstrap - not a session in flight.
     * That is deliberate: swapping the provider mid-turn would leave the key,
     * both model slots and the agent init describing three different providers.
     */
    fun saveProviderId(id: String) {
        viewModelScope.launch { settingsRepository.saveProviderId(id) }
    }

    /**
     * Awaited variant for the onboarding hand-off (2026-12-08).
     *
     * The fire-and-forget [saveProviderId] is fine from Settings, where no
     * first bootstrap is racing it. Onboarding is different: it navigates to
     * Chat as soon as its callback fires, and Chat's first bootstrap reads the
     * PERSISTED provider to decide which key scope to unlock. A launched write
     * loses that race, so a first-run user who picked a non-default provider
     * landed in Chat with the default provider selected, the key stored under
     * the chosen one, and the header reading "no API key - add one in
     * Settings" while a perfectly good key sat in the vault. Measured on a
     * fresh API 33 install 2026-12-08: key under `opencode-go`, persisted
     * provider still `opencode-zen`.
     *
     * Returns false instead of throwing, same contract as [saveApiKeyAwait].
     */
    suspend fun saveProviderIdAwait(id: String): Boolean =
        runCatching { settingsRepository.saveProviderId(id) }
            .onFailure {
                AppLog.e(TAG, "saveProviderId failed", it)
                _uiState.value = _uiState.value.copy(
                    error = "Could not save the provider choice."
                )
            }
            .isSuccess

    fun saveThemeMode(mode: String) {
        viewModelScope.launch { settingsRepository.saveThemeMode(mode) }
    }

    fun saveEnterSendMode(mode: String) {
        viewModelScope.launch { settingsRepository.saveEnterSendMode(mode) }
    }

    /**
     * Persists the agent's permission mode.
     *
     * Mirrors [saveThemeMode] exactly, including the absence of error
     * reporting: the value flows back through the settings flow, so the switch
     * snaps back if the write does not land. Adding the failure plumbing here
     * alone would be a change to how every other setting behaves too.
     *
     * The value is read by ChatViewModel when it opens a workspace, so this
     * changes the NEXT agent start - not a session already in flight.
     */
    fun savePermissionMode(mode: PermissionMode) {
        viewModelScope.launch { settingsRepository.savePermissionMode(mode) }
    }

    /**
     * V2-7: persists the reasoning display mode.
     *
     * Like the other display settings, the value flows back through the
     * settings flow, so a failed write snaps the chips back rather than
     * leaving the UI claiming a state the store does not have.
     */
    fun saveReasoningDisplay(display: ReasoningDisplay) {
        viewModelScope.launch { settingsRepository.saveReasoningDisplay(display) }
    }

    /**
     * Persists one tuning override set. The content computes the new
     * [TuningPolicy.Overrides] from the current settings snapshot; the host owns
     * the write and the scope, so no repository crosses the content seam.
     */
    fun saveTuning(overrides: TuningPolicy.Overrides) {
        viewModelScope.launch { settingsRepository.saveTuningOverrides(overrides) }
    }

    /** Restores every tuning row to AUTO. */
    fun resetTuning() {
        viewModelScope.launch {
            settingsRepository.saveTuningOverrides(TuningPolicy.Overrides())
        }
    }

/**
     * Drops any previous failure so the next attempt starts from a clean slate.
     *
     * The UI calls this when a save begins, not when it ends. That ordering is
     * what stops a stale error surviving a later SUCCESSFUL save, and it also
     * guarantees the error transitions null -> message on every failed retry, so
     * the screen's LaunchedEffect fires again even when two failures in a row
     * produce the identical string (a StateFlow does not re-emit an equal value).
     */
    fun dismissError() {
        if (_uiState.value.error != null) {
            _uiState.value = _uiState.value.copy(error = null)
        }
    }

/** Coroutine scope for the tuning rows' fire-and-forget saves. */
    val scope: kotlinx.coroutines.CoroutineScope get() = viewModelScope

    private companion object {
        const val TAG = "SettingsVM"
    }

    class Factory(
        private val settingsRepository: SettingsRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(settingsRepository) as T
        }
    }
}

