package com.example.ui.rankings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.domain.SeedProgress
import com.example.domain.SeedSummary
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class TierFilter(val label: String, val tierNumber: Int?) {
    ALL("All", null),
    TIER_1("Tier 1", 1),
    TIER_2("Tier 2", 2),
    TIER_3("Tier 3", 3),
    TIER_4("Tier 4", 4),
}

data class RankedTrackRow(
    val globalRank: Int,
    val entity: TrackEloEntity,
)

data class RankingsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val allTrackCount: Int = 0,
    val tierCounts: Map<Int, Int> = emptyMap(),
    val displayedTracks: List<RankedTrackRow> = emptyList(),
    val selectedTier: TierFilter = TierFilter.ALL,
    val searchQuery: String = "",
    val isSeeding: Boolean = false,
    val seedProgress: SeedProgress? = null,
    val lastSeedSummary: SeedSummary? = null,
    val seedError: String? = null,
)

class RankingsViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val selectedTier = MutableStateFlow(TierFilter.ALL)
    private val searchQuery = MutableStateFlow("")
    private val isSeeding = MutableStateFlow(false)
    private val seedProgress = MutableStateFlow<SeedProgress?>(null)
    private val lastSeedSummary = MutableStateFlow<SeedSummary?>(null)
    private val seedError = MutableStateFlow<String?>(null)

    private data class BaseData(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val tracks: List<TrackEloEntity>,
    )

    private data class SeedingData(
        val tier: TierFilter,
        val query: String,
        val seeding: Boolean,
        val progress: SeedProgress?,
        val summary: SeedSummary?,
        val error: String?,
    )

    private val baseFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.rankerDao.observeAllTracks(),
    ) { auth, settings, cache, tracks ->
        BaseData(auth, settings, cache, tracks)
    }

    private val seedingFlow = combine(
        selectedTier,
        searchQuery,
        isSeeding,
        seedProgress,
        lastSeedSummary,
        seedError,
    ) { values ->
        SeedingData(
            tier = values[0] as TierFilter,
            query = values[1] as String,
            seeding = values[2] as Boolean,
            progress = values[3] as SeedProgress?,
            summary = values[4] as SeedSummary?,
            error = values[5] as String?,
        )
    }

    val uiState: StateFlow<RankingsUiState> = combine(baseFlow, seedingFlow) { base, seed ->
        val indexed = base.tracks.mapIndexed { idx, entity ->
            RankedTrackRow(globalRank = idx + 1, entity = entity)
        }
        val query = seed.query.trim().lowercase(Locale.US)
        val tierNum = seed.tier.tierNumber

        val filtered = indexed.filter { row ->
            val tierOk = tierNum == null || row.entity.currentTier == tierNum
            val queryOk = query.isEmpty() ||
                row.entity.title.lowercase(Locale.US).contains(query) ||
                row.entity.artist.lowercase(Locale.US).contains(query)
            tierOk && queryOk
        }

        val tierCounts = mapOf(
            1 to base.tracks.count { it.currentTier == 1 },
            2 to base.tracks.count { it.currentTier == 2 },
            3 to base.tracks.count { it.currentTier == 3 },
            4 to base.tracks.count { it.currentTier == 4 },
        )

        RankingsUiState(
            authState = base.auth,
            settings = base.settings,
            cacheSummary = base.cache,
            allTrackCount = base.tracks.size,
            tierCounts = tierCounts,
            displayedTracks = filtered,
            selectedTier = seed.tier,
            searchQuery = seed.query,
            isSeeding = seed.seeding,
            seedProgress = seed.progress,
            lastSeedSummary = seed.summary,
            seedError = seed.error,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = RankingsUiState(),
    )

    fun selectTier(filter: TierFilter) {
        selectedTier.value = filter
    }

    fun updateSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun dismissSeedSummary() {
        lastSeedSummary.value = null
    }

    fun dismissSeedError() {
        seedError.value = null
    }

    fun seedEloDatabase(wipeHistory: Boolean = false) {
        if (isSeeding.value) return
        viewModelScope.launch {
            isSeeding.value = true
            seedError.value = null
            lastSeedSummary.value = null
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = container.eloSeedingEngine.seedDatabase(
                    accessToken = token,
                    playlistConfig = settings.playlistConfig,
                    modifierConfig = settings.modifierConfig,
                    cacheModeEnabled = settings.cacheModeEnabled,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                    freezeLocalDb = settings.freezeLocalDb,
                    wipeHistory = wipeHistory,
                    onProgress = { progress ->
                        seedProgress.value = progress
                    },
                )
                lastSeedSummary.value = summary
            } catch (err: Exception) {
                seedError.value = err.message ?: "Elo seeding failed."
            } finally {
                isSeeding.value = false
            }
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            RankingsViewModel(container) as T
    }
}
