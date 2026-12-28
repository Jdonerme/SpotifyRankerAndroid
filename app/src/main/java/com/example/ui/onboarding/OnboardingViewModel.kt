package com.example.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.store.AppSettings
import com.example.data.store.isValidSpotifyClientId
import com.example.domain.OnboardingCompletionReport
import com.example.domain.OnboardingExecutionProgress
import com.example.domain.OnboardingImportSource
import com.example.domain.OnboardingSetupEngine
import com.example.domain.OnboardingSetupRequest
import com.example.domain.OnboardingSlotMode
import com.example.domain.OnboardingTierSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class OnboardingPhase {
    WELCOME_SLIDES,
    SETUP_WIZARD,
}

enum class WizardStep(val index: Int, val shortTitle: String) {
    CONNECT_SPOTIFY(0, "Connect"),
    CHOOSE_TIERS(1, "Tiers"),
    CONFIGURE_PLAYLISTS(2, "Playlists"),
    IMPORT_AND_LAUNCH(3, "Import"),
}

data class OnboardingUiState(
    val phase: OnboardingPhase = OnboardingPhase.WELCOME_SLIDES,
    val wizardStep: WizardStep = WizardStep.CONNECT_SPOTIFY,
    val settings: AppSettings = AppSettings(),
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val customClientIdInput: String = "",
    val showAdvancedClientId: Boolean = false,
    val selectedTierCount: Int = 3,
    val tierSlots: List<OnboardingTierSlot> = OnboardingSetupEngine.defaultTierSlots(3),
    val createCumulativePlaylists: Boolean = true,
    val cumulative12Name: String = OnboardingSetupEngine.DEFAULT_CUMULATIVE_12_NAME,
    val cumulative13Name: String = OnboardingSetupEngine.DEFAULT_CUMULATIVE_13_NAME,
    val createdCumulative12Id: String = "",
    val createdCumulative13Id: String = "",
    val importSource: OnboardingImportSource = OnboardingImportSource.LIKED_SONGS,
    val sourcePlaylistInput: String = "",
    val targetImportTier: Int = OnboardingSetupEngine.defaultStartingImportTier(3),
    val singlePlaylistSeedStyle: String = AppSettings.SEED_STYLE_NEUTRAL_1500,
    val isRunning: Boolean = false,
    val executionProgress: OnboardingExecutionProgress? = null,
    val completionReport: OnboardingCompletionReport? = null,
    val errorMessage: String? = null,
) {
    val canProceedFromConnect: Boolean
        get() = authState.isConnected || settings.mockDevModeEnabled
}

class OnboardingViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    private var initializedDefaults = false

    init {
        viewModelScope.launch {
            container.settingsStore.settingsFlow.collect { settings ->
                _uiState.update { state ->
                    if (!initializedDefaults) {
                        initializedDefaults = true
                        val initialTiers = if (settings.hasAnyConfiguredPlaylist) {
                            settings.tierCount.coerceIn(1, 4)
                        } else {
                            3
                        }
                        state.copy(
                            settings = settings,
                            customClientIdInput = settings.clientId,
                            selectedTierCount = initialTiers,
                            tierSlots = OnboardingSetupEngine.defaultTierSlots(
                                tierCount = initialTiers,
                                existingConfig = settings.playlistConfig,
                                existingSingleId = settings.singlePlaylistId,
                            ),
                            targetImportTier = OnboardingSetupEngine.defaultStartingImportTier(initialTiers),
                            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
                            createdCumulative12Id = settings.playlistConfig.cumulative12Id,
                            createdCumulative13Id = settings.playlistConfig.cumulative13Id,
                        )
                    } else {
                        state.copy(settings = settings)
                    }
                }
            }
        }

        viewModelScope.launch {
            container.authManager.authState.collect { auth ->
                _uiState.update { state ->
                    state.copy(
                        authState = auth,
                        errorMessage = if (auth.isConnected) null else state.errorMessage,
                    )
                }
            }
        }
    }

    fun prepareSession(startAtWizard: Boolean) {
        val currentSettings = _uiState.value.settings
        val initialTiers = if (currentSettings.hasAnyConfiguredPlaylist) {
            currentSettings.tierCount.coerceIn(1, 4)
        } else {
            3
        }
        val startStep = if (startAtWizard && (_uiState.value.authState.isConnected || currentSettings.mockDevModeEnabled)) {
            WizardStep.CHOOSE_TIERS
        } else {
            WizardStep.CONNECT_SPOTIFY
        }
        _uiState.update {
            it.copy(
                phase = if (startAtWizard) OnboardingPhase.SETUP_WIZARD else OnboardingPhase.WELCOME_SLIDES,
                wizardStep = startStep,
                selectedTierCount = initialTiers,
                tierSlots = OnboardingSetupEngine.defaultTierSlots(
                    tierCount = initialTiers,
                    existingConfig = currentSettings.playlistConfig,
                    existingSingleId = currentSettings.singlePlaylistId,
                ),
                targetImportTier = OnboardingSetupEngine.defaultStartingImportTier(initialTiers),
                singlePlaylistSeedStyle = currentSettings.singlePlaylistSeedStyle,
                createdCumulative12Id = currentSettings.playlistConfig.cumulative12Id,
                createdCumulative13Id = currentSettings.playlistConfig.cumulative13Id,
                isRunning = false,
                executionProgress = null,
                completionReport = null,
                errorMessage = null,
            )
        }
    }

    fun enterSetupWizard() {
        val state = _uiState.value
        val startStep = if (state.canProceedFromConnect) {
            WizardStep.CHOOSE_TIERS
        } else {
            WizardStep.CONNECT_SPOTIFY
        }
        _uiState.update {
            it.copy(
                phase = OnboardingPhase.SETUP_WIZARD,
                wizardStep = startStep,
                errorMessage = null,
            )
        }
    }

    fun markOnboardingCompleted() {
        viewModelScope.launch {
            container.settingsStore.setOnboardingCompleted(true)
        }
    }

    fun setCustomClientIdInput(value: String) {
        _uiState.update { it.copy(customClientIdInput = value, errorMessage = null) }
    }

    fun toggleAdvancedClientId() {
        _uiState.update { it.copy(showAdvancedClientId = !it.showAdvancedClientId) }
    }

    fun connectSpotify(activityContext: Context) {
        viewModelScope.launch {
            val state = _uiState.value
            val override = state.customClientIdInput.trim()
            if (override.isNotEmpty()) {
                container.settingsStore.updateClientId(override)
            }
            val effectiveId = container.settingsStore.current().effectiveClientId
            if (!isValidSpotifyClientId(effectiveId)) {
                _uiState.update {
                    it.copy(
                        showAdvancedClientId = true,
                        errorMessage = "No built-in Spotify Client ID is bundled in this build. Expand Advanced below to paste your Spotify Client ID.",
                    )
                }
                return@launch
            }
            val result = container.authManager.launchSpotifyLogin(activityContext, effectiveId)
            result.onFailure { err ->
                _uiState.update {
                    it.copy(errorMessage = err.message ?: "Unable to start Spotify login.")
                }
            }
        }
    }

    fun goToStep(step: WizardStep) {
        _uiState.update { it.copy(wizardStep = step, errorMessage = null) }
    }

    fun goBackWizardStep(): Boolean {
        val current = _uiState.value.wizardStep
        val prev = WizardStep.entries.getOrNull(current.index - 1) ?: return false
        _uiState.update { it.copy(wizardStep = prev, errorMessage = null) }
        return true
    }

    fun goNextWizardStep() {
        val state = _uiState.value
        when (state.wizardStep) {
            WizardStep.CONNECT_SPOTIFY -> {
                if (!state.canProceedFromConnect) {
                    _uiState.update {
                        it.copy(errorMessage = "Connect Spotify first, or tap Skip to explore the app.")
                    }
                    return
                }
                _uiState.update { it.copy(wizardStep = WizardStep.CHOOSE_TIERS, errorMessage = null) }
            }
            WizardStep.CHOOSE_TIERS -> {
                _uiState.update { it.copy(wizardStep = WizardStep.CONFIGURE_PLAYLISTS, errorMessage = null) }
            }
            WizardStep.CONFIGURE_PLAYLISTS -> {
                if (!state.settings.mockDevModeEnabled) {
                    for (slot in state.tierSlots) {
                        if (slot.mode == OnboardingSlotMode.LINK_EXISTING &&
                            slot.existingPlaylistInput.trim().isBlank()
                        ) {
                            _uiState.update {
                                it.copy(
                                    errorMessage = "Enter a playlist link/ID for Tier ${slot.tierNumber}, or switch it to Create New.",
                                )
                            }
                            return
                        }
                        if (slot.mode == OnboardingSlotMode.CREATE_NEW &&
                            slot.newPlaylistName.trim().isBlank()
                        ) {
                            _uiState.update {
                                it.copy(errorMessage = "Enter a name for Tier ${slot.tierNumber}'s new playlist.")
                            }
                            return
                        }
                    }
                }
                _uiState.update { it.copy(wizardStep = WizardStep.IMPORT_AND_LAUNCH, errorMessage = null) }
            }
            WizardStep.IMPORT_AND_LAUNCH -> runSetup()
        }
    }

    fun selectTierCount(tierCount: Int) {
        val clamped = tierCount.coerceIn(1, 4)
        val settings = _uiState.value.settings
        val freshDefaults = OnboardingSetupEngine.defaultTierSlots(
            tierCount = clamped,
            existingConfig = settings.playlistConfig,
            existingSingleId = settings.singlePlaylistId,
        )
        // Preserve any already-typed names/inputs or created IDs for matching tier numbers
        val prevByTier = _uiState.value.tierSlots.associateBy { it.tierNumber }
        val merged = freshDefaults.map { def ->
            val prev = prevByTier[def.tierNumber]
            if (prev != null && clamped > 1 && _uiState.value.selectedTierCount > 1) {
                def.copy(
                    mode = prev.mode,
                    existingPlaylistInput = prev.existingPlaylistInput,
                    createdPlaylistId = prev.createdPlaylistId,
                )
            } else {
                def
            }
        }
        _uiState.update {
            it.copy(
                selectedTierCount = clamped,
                tierSlots = merged,
                targetImportTier = OnboardingSetupEngine.defaultStartingImportTier(clamped),
                errorMessage = null,
            )
        }
    }

    fun updateSlotMode(tierNumber: Int, mode: OnboardingSlotMode) {
        _uiState.update { state ->
            state.copy(
                tierSlots = state.tierSlots.map {
                    if (it.tierNumber == tierNumber) it.copy(mode = mode) else it
                },
                errorMessage = null,
            )
        }
    }

    fun updateSlotNewName(tierNumber: Int, name: String) {
        _uiState.update { state ->
            state.copy(
                tierSlots = state.tierSlots.map {
                    if (it.tierNumber == tierNumber) it.copy(newPlaylistName = name) else it
                },
                errorMessage = null,
            )
        }
    }

    fun updateSlotExistingInput(tierNumber: Int, input: String) {
        _uiState.update { state ->
            state.copy(
                tierSlots = state.tierSlots.map {
                    if (it.tierNumber == tierNumber) it.copy(existingPlaylistInput = input) else it
                },
                errorMessage = null,
            )
        }
    }

    fun setCreateCumulativePlaylists(enabled: Boolean) {
        _uiState.update { it.copy(createCumulativePlaylists = enabled, errorMessage = null) }
    }

    fun setCumulative12Name(name: String) {
        _uiState.update { it.copy(cumulative12Name = name, errorMessage = null) }
    }

    fun setCumulative13Name(name: String) {
        _uiState.update { it.copy(cumulative13Name = name, errorMessage = null) }
    }

    fun setImportSource(source: OnboardingImportSource) {
        _uiState.update { it.copy(importSource = source, errorMessage = null) }
    }

    fun setSourcePlaylistInput(input: String) {
        _uiState.update { it.copy(sourcePlaylistInput = input, errorMessage = null) }
    }

    fun setTargetImportTier(tier: Int) {
        val clamped = tier.coerceIn(1, _uiState.value.selectedTierCount)
        _uiState.update { it.copy(targetImportTier = clamped, errorMessage = null) }
    }

    fun setSinglePlaylistSeedStyle(style: String) {
        _uiState.update { it.copy(singlePlaylistSeedStyle = style, errorMessage = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun runSetup() {
        val state = _uiState.value
        if (state.isRunning) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRunning = true,
                    errorMessage = null,
                    completionReport = null,
                )
            }
            try {
                val request = OnboardingSetupRequest(
                    tierCount = state.selectedTierCount,
                    tierSlots = state.tierSlots,
                    createCumulativePlaylists = state.createCumulativePlaylists,
                    cumulative12Name = state.cumulative12Name,
                    cumulative13Name = state.cumulative13Name,
                    existingCumulative12Id = state.createdCumulative12Id,
                    existingCumulative13Id = state.createdCumulative13Id,
                    importSource = state.importSource,
                    sourcePlaylistInput = state.sourcePlaylistInput,
                    targetImportTier = state.targetImportTier,
                    singlePlaylistSeedStyle = state.singlePlaylistSeedStyle,
                )
                val report = container.onboardingSetupEngine.executeSetup(
                    request = request,
                    onPlaylistCreated = { tierNum, playlistId ->
                        _uiState.update { current ->
                            current.copy(
                                tierSlots = current.tierSlots.map {
                                    if (it.tierNumber == tierNum) it.copy(createdPlaylistId = playlistId) else it
                                },
                            )
                        }
                    },
                    onCumulativeCreated = { which, playlistId ->
                        _uiState.update { current ->
                            when (which) {
                                "cum12" -> current.copy(createdCumulative12Id = playlistId)
                                "cum13" -> current.copy(createdCumulative13Id = playlistId)
                                else -> current
                            }
                        }
                    },
                    onProgress = { progress ->
                        _uiState.update { it.copy(executionProgress = progress) }
                    },
                )
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        completionReport = report,
                        errorMessage = null,
                    )
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        errorMessage = err.message ?: "Setup failed. Check your connection and try again.",
                    )
                }
            }
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return OnboardingViewModel(container) as T
                }
            }
    }
}
