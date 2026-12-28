package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.auth.SpotifyAuthManager
import com.example.data.store.AppSettings
import com.example.data.store.AppSettingsStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.sanitizePlaylistId
import kotlinx.coroutines.delay

enum class OnboardingSlotMode {
    CREATE_NEW,
    LINK_EXISTING,
}

enum class OnboardingImportSource {
    LIKED_SONGS,
    EXISTING_PLAYLIST,
    NONE,
}

data class OnboardingTierSlot(
    val tierNumber: Int,
    val roleLabel: String,
    val subtitle: String,
    val mode: OnboardingSlotMode = OnboardingSlotMode.CREATE_NEW,
    val newPlaylistName: String,
    val existingPlaylistInput: String = "",
    val createdPlaylistId: String? = null,
)

data class OnboardingSetupRequest(
    val tierCount: Int,
    val tierSlots: List<OnboardingTierSlot>,
    val createCumulativePlaylists: Boolean,
    val cumulative12Name: String = OnboardingSetupEngine.DEFAULT_CUMULATIVE_12_NAME,
    val cumulative13Name: String = OnboardingSetupEngine.DEFAULT_CUMULATIVE_13_NAME,
    val existingCumulative12Id: String = "",
    val existingCumulative13Id: String = "",
    val importSource: OnboardingImportSource,
    val sourcePlaylistInput: String = "",
    val targetImportTier: Int,
    val singlePlaylistSeedStyle: String = AppSettings.SEED_STYLE_NEUTRAL_1500,
)

enum class OnboardingStepState {
    PENDING,
    RUNNING,
    DONE,
    SKIPPED,
    FAILED,
}

data class OnboardingProgressRow(
    val key: String,
    val label: String,
    val detail: String? = null,
    val state: OnboardingStepState = OnboardingStepState.PENDING,
)

data class OnboardingExecutionProgress(
    val headline: String,
    val rows: List<OnboardingProgressRow>,
    val rateLimitNote: String? = null,
)

data class OnboardingCompletionReport(
    val tierCount: Int,
    val createdPlaylists: List<Pair<String, String>>, // (Display name, Spotify playlist ID)
    val importedTrackCount: Int,
    val skippedLocalFilesCount: Int,
    val skippedDuplicateCount: Int,
    val targetImportTier: Int?,
    val seededTrackCount: Int,
    val usedMockData: Boolean = false,
)

data class ImportTrackFilterResult(
    val streamableUris: List<String>,
    val skippedLocalCount: Int,
    val duplicateCount: Int,
)

/**
 * Orchestrates the Guided Onboarding Setup Wizard:
 * 1. Validates user selections (1–4 tiers, Create New vs Link Existing, import source).
 * 2. Creates requested Spotify tier (and optional cumulative) playlists, saving each ID
 *    immediately so retries never create duplicates.
 * 3. Optionally imports Liked Songs or an existing playlist into the chosen starting tier
 *    in 100-track Spotify API batches while filtering local files.
 * 4. Persists settings and runs initial Elo seeding into Room.
 */
class OnboardingSetupEngine(
    private val apiClient: SpotifyApiClient,
    private val authManager: SpotifyAuthManager,
    private val settingsStore: AppSettingsStore,
    private val eloSeedingEngine: EloSeedingEngine,
    private val leaderboardRefreshTracker: LeaderboardRefreshTracker,
) {
    suspend fun executeSetup(
        request: OnboardingSetupRequest,
        onPlaylistCreated: (tierNumber: Int, playlistId: String) -> Unit = { _, _ -> },
        onCumulativeCreated: (which: String, playlistId: String) -> Unit = { _, _ -> },
        onProgress: suspend (OnboardingExecutionProgress) -> Unit,
    ): OnboardingCompletionReport {
        val currentSettings = settingsStore.current()
        val tierCount = request.tierCount.coerceIn(1, 4)
        val activeSlots = request.tierSlots
            .filter { it.tierNumber in 1..tierCount }
            .sortedBy { it.tierNumber }

        require(activeSlots.size == tierCount) {
            "Expected $tierCount tier configurations, received ${activeSlots.size}."
        }

        // Validate user inputs upfront before touching Spotify
        if (!currentSettings.mockDevModeEnabled) {
            for (slot in activeSlots) {
                if (slot.mode == OnboardingSlotMode.LINK_EXISTING) {
                    val clean = sanitizePlaylistId(slot.existingPlaylistInput)
                    if (clean.isBlank()) {
                        throw IllegalArgumentException(
                            "Please paste a Spotify playlist link or ID for Tier ${slot.tierNumber}, or switch it to Create New.",
                        )
                    }
                } else if (slot.newPlaylistName.trim().isBlank()) {
                    throw IllegalArgumentException(
                        "Please enter a playlist name for Tier ${slot.tierNumber}.",
                    )
                }
            }
            if (request.importSource == OnboardingImportSource.EXISTING_PLAYLIST) {
                val cleanSource = sanitizePlaylistId(request.sourcePlaylistInput)
                if (cleanSource.isBlank()) {
                    throw IllegalArgumentException(
                        "Please paste a Spotify playlist link or ID to import songs from, or pick Liked Songs / Skip Import.",
                    )
                }
            }
        }

        val targetTier = request.targetImportTier.coerceIn(1, tierCount)
        val wantsImport = request.importSource != OnboardingImportSource.NONE
        val wantsCum12 = tierCount >= 3 && request.createCumulativePlaylists
        val wantsCum13 = tierCount >= 4 && request.createCumulativePlaylists

        val rows = mutableListOf(
            OnboardingProgressRow("playlists", "Prepare Spotify playlists"),
            OnboardingProgressRow(
                "import",
                when (request.importSource) {
                    OnboardingImportSource.LIKED_SONGS -> "Import Liked Songs into Tier $targetTier"
                    OnboardingImportSource.EXISTING_PLAYLIST -> "Import playlist into Tier $targetTier"
                    OnboardingImportSource.NONE -> "Import starting songs"
                },
                state = if (wantsImport) OnboardingStepState.PENDING else OnboardingStepState.SKIPPED,
                detail = if (wantsImport) null else "Skipped — using existing tracks",
            ),
            OnboardingProgressRow("save", "Save playlist setup"),
            OnboardingProgressRow("seed", "Seed Elo ratings into local database"),
        )

        suspend fun emit(headline: String, rateNote: String? = null) {
            onProgress(
                OnboardingExecutionProgress(
                    headline = headline,
                    rows = rows.toList(),
                    rateLimitNote = rateNote,
                ),
            )
        }

        fun updateRow(key: String, state: OnboardingStepState, detail: String? = null) {
            val idx = rows.indexOfFirst { it.key == key }
            if (idx >= 0) {
                rows[idx] = rows[idx].copy(state = state, detail = detail)
            }
        }

        // Mock Dev Mode shortcut
        if (currentSettings.mockDevModeEnabled) {
            updateRow("playlists", OnboardingStepState.DONE, "Mock Dev Mode · offline playlists")
            updateRow("import", OnboardingStepState.SKIPPED, "Mock Dev Mode · using bundled library")
            updateRow("save", OnboardingStepState.RUNNING, "Saving $tierCount-tier mode…")
            emit("Configuring Mock Dev Mode…")
            settingsStore.updateTierCount(tierCount)
            if (tierCount == 1) {
                settingsStore.updateSinglePlaylistSeedStyle(request.singlePlaylistSeedStyle)
            }
            updateRow("save", OnboardingStepState.DONE, "$tierCount-tier setup saved")
            updateRow("seed", OnboardingStepState.RUNNING, "Seeding offline catalog…")
            emit("Seeding offline Elo database…")
            val summary = if (tierCount == 1) {
                eloSeedingEngine.seedSinglePlaylist(
                    accessToken = null,
                    playlistId = "",
                    seedStyle = request.singlePlaylistSeedStyle,
                    cacheModeEnabled = true,
                    mockDevModeEnabled = true,
                    freezeLocalDb = false,
                    wipeHistory = false,
                    onProgress = {},
                )
            } else {
                eloSeedingEngine.seedDatabase(
                    accessToken = null,
                    playlistConfig = currentSettings.playlistConfig,
                    modifierConfig = currentSettings.modifierConfig,
                    tierCount = tierCount,
                    modifierRules = currentSettings.modifierRules,
                    cacheModeEnabled = true,
                    mockDevModeEnabled = true,
                    freezeLocalDb = false,
                    wipeHistory = false,
                    onProgress = {},
                )
            }
            updateRow("seed", OnboardingStepState.DONE, "${summary.totalSeededTracks} tracks seeded")
            settingsStore.setOnboardingCompleted(true)
            leaderboardRefreshTracker.requestResetToTop()
            emit("All set!")
            return OnboardingCompletionReport(
                tierCount = tierCount,
                createdPlaylists = emptyList(),
                importedTrackCount = 0,
                skippedLocalFilesCount = 0,
                skippedDuplicateCount = 0,
                targetImportTier = null,
                seededTrackCount = summary.totalSeededTracks,
                usedMockData = true,
            )
        }

        val accessToken = authManager.getValidAccessToken()
            ?: throw IllegalStateException(
                "Please connect your Spotify account first before running setup.",
            )

        val createdPlaylists = mutableListOf<Pair<String, String>>()
        val resolvedTierIds = mutableMapOf<Int, String>()
        var workingConfig = currentSettings.playlistConfig.sanitized()

        // Step 1: Create / link tier playlists
        updateRow("playlists", OnboardingStepState.RUNNING, "Setting up $tierCount playlist(s)…")
        emit("Preparing your Spotify playlists…")

        var createdAny = false
        for (slot in activeSlots) {
            val resolvedId = when (slot.mode) {
                OnboardingSlotMode.LINK_EXISTING -> {
                    sanitizePlaylistId(slot.existingPlaylistInput)
                }
                OnboardingSlotMode.CREATE_NEW -> {
                    val alreadyCreated = slot.createdPlaylistId?.takeIf { it.isNotBlank() }
                    if (alreadyCreated != null) {
                        alreadyCreated
                    } else {
                        if (createdAny) delay(PACE_DELAY_MS)
                        val name = slot.newPlaylistName.trim()
                        updateRow("playlists", OnboardingStepState.RUNNING, "Creating \"$name\"…")
                        emit("Creating playlist \"$name\"…")
                        val created = apiClient.createPlaylist(
                            accessToken = accessToken,
                            name = name,
                            description = "Created by Spotify Ranker (${slot.roleLabel})",
                            isPublic = false,
                            onRateLimitWait = { waitSec, _, _ ->
                                emit(
                                    "Spotify rate limit — waiting ${waitSec}s…",
                                    rateNote = "Paused ${waitSec}s to respect Spotify API limits.",
                                )
                            },
                        )
                        createdAny = true
                        createdPlaylists += created.name to created.id
                        onPlaylistCreated(slot.tierNumber, created.id)
                        workingConfig = workingConfig.withTierId(slot.tierNumber, created.id)
                        settingsStore.updatePlaylistConfig(workingConfig)
                        created.id
                    }
                }
            }
            resolvedTierIds[slot.tierNumber] = resolvedId
            workingConfig = workingConfig.withTierId(slot.tierNumber, resolvedId)
        }

        // Optional cumulative playlists (3–4 tiers)
        var resolvedCum12 = sanitizePlaylistId(request.existingCumulative12Id)
            .ifBlank { workingConfig.cumulative12Id }
        var resolvedCum13 = sanitizePlaylistId(request.existingCumulative13Id)
            .ifBlank { workingConfig.cumulative13Id }

        if (wantsCum12 && resolvedCum12.isBlank()) {
            if (createdAny) delay(PACE_DELAY_MS)
            val name = request.cumulative12Name.trim().ifBlank { DEFAULT_CUMULATIVE_12_NAME }
            updateRow("playlists", OnboardingStepState.RUNNING, "Creating \"$name\"…")
            emit("Creating cumulative playlist \"$name\"…")
            val created = apiClient.createPlaylist(
                accessToken = accessToken,
                name = name,
                description = "Cumulative Tiers 1–2 playlist managed by Spotify Ranker",
                isPublic = false,
            )
            createdAny = true
            resolvedCum12 = created.id
            createdPlaylists += created.name to created.id
            onCumulativeCreated("cum12", created.id)
            workingConfig = workingConfig.copy(cumulative12Id = created.id)
            settingsStore.updatePlaylistConfig(workingConfig)
        }
        if (wantsCum13 && resolvedCum13.isBlank()) {
            if (createdAny) delay(PACE_DELAY_MS)
            val name = request.cumulative13Name.trim().ifBlank { DEFAULT_CUMULATIVE_13_NAME }
            updateRow("playlists", OnboardingStepState.RUNNING, "Creating \"$name\"…")
            emit("Creating cumulative playlist \"$name\"…")
            val created = apiClient.createPlaylist(
                accessToken = accessToken,
                name = name,
                description = "Cumulative Tiers 1–3 playlist managed by Spotify Ranker",
                isPublic = false,
            )
            createdAny = true
            resolvedCum13 = created.id
            createdPlaylists += created.name to created.id
            onCumulativeCreated("cum13", created.id)
            workingConfig = workingConfig.copy(cumulative13Id = created.id)
            settingsStore.updatePlaylistConfig(workingConfig)
        }

        val playlistSummaryText = buildString {
            if (createdPlaylists.isNotEmpty()) {
                append("${createdPlaylists.size} created")
            }
            val linkedCount = activeSlots.count { it.mode == OnboardingSlotMode.LINK_EXISTING }
            if (linkedCount > 0) {
                if (isNotEmpty()) append(" · ")
                append("$linkedCount linked")
            }
        }.ifBlank { "Ready" }
        updateRow("playlists", OnboardingStepState.DONE, playlistSummaryText)

        // Persist finalized tier count & playlist IDs immediately
        updateRow("save", OnboardingStepState.RUNNING, "Saving $tierCount-tier configuration…")
        emit("Saving playlist settings…")
        val finalConfig = PlaylistConfig(
            tier1Id = resolvedTierIds[1].orEmpty(),
            tier2Id = if (tierCount >= 2) resolvedTierIds[2].orEmpty() else "",
            tier3Id = if (tierCount >= 3) resolvedTierIds[3].orEmpty() else "",
            tier4Id = if (tierCount >= 4) resolvedTierIds[4].orEmpty() else "",
            cumulative12Id = if (tierCount >= 3) resolvedCum12 else "",
            cumulative13Id = if (tierCount >= 4) resolvedCum13 else "",
        ).sanitized()
        settingsStore.updateTierCount(tierCount)
        settingsStore.updatePlaylistConfig(finalConfig)
        if (tierCount == 1) {
            settingsStore.updateSinglePlaylistConfig(
                playlistId = finalConfig.tier1Id,
                seedStyle = request.singlePlaylistSeedStyle,
            )
        }
        updateRow("save", OnboardingStepState.DONE, "$tierCount-tier setup saved")

        // Step 2: Optional import into chosen starting tier
        var importedCount = 0
        var skippedLocalCount = 0
        var skippedDuplicateCount = 0

        if (wantsImport) {
            val targetPlaylistId = resolvedTierIds[targetTier]
                ?: throw IllegalStateException("Missing target playlist for Tier $targetTier.")
            val sourcePlaylistId = sanitizePlaylistId(request.sourcePlaylistInput)

            if (request.importSource == OnboardingImportSource.EXISTING_PLAYLIST &&
                sourcePlaylistId == targetPlaylistId
            ) {
                updateRow("import", OnboardingStepState.SKIPPED, "Source is already Tier $targetTier")
            } else {
                updateRow("import", OnboardingStepState.RUNNING, "Reading source songs…")
                emit("Loading songs to import…")

                val fetched = when (request.importSource) {
                    OnboardingImportSource.LIKED_SONGS -> apiClient.fetchAllLikedSongs(
                        accessToken = accessToken,
                        onPageProgress = { page, loaded ->
                            updateRow("import", OnboardingStepState.RUNNING, "Read $loaded Liked Songs (page $page)…")
                            emit("Reading Liked Songs ($loaded)…")
                        },
                        onRateLimitWait = { waitSec, _, _ ->
                            emit(
                                "Spotify rate limit — waiting ${waitSec}s…",
                                rateNote = "Paused ${waitSec}s while fetching Liked Songs.",
                            )
                        },
                    )
                    OnboardingImportSource.EXISTING_PLAYLIST -> apiClient.fetchAllPlaylistTracks(
                        accessToken = accessToken,
                        playlistId = sourcePlaylistId,
                        onPageProgress = { page, loaded ->
                            updateRow("import", OnboardingStepState.RUNNING, "Read $loaded playlist tracks (page $page)…")
                            emit("Reading source playlist ($loaded tracks)…")
                        },
                        onRateLimitWait = { waitSec, _, _ ->
                            emit(
                                "Spotify rate limit — waiting ${waitSec}s…",
                                rateNote = "Paused ${waitSec}s while fetching source playlist.",
                            )
                        },
                    )
                    OnboardingImportSource.NONE -> error("Unreachable")
                }

                val filtered = filterAndDeduplicateImportTracks(fetched.tracks)
                skippedLocalCount = filtered.skippedLocalCount
                skippedDuplicateCount = filtered.duplicateCount

                // Avoid re-adding tracks already inside a linked existing target playlist
                val targetSlot = activeSlots.firstOrNull { it.tierNumber == targetTier }
                val existingTargetUris = if (targetSlot?.mode == OnboardingSlotMode.LINK_EXISTING) {
                    updateRow("import", OnboardingStepState.RUNNING, "Checking existing tracks in Tier $targetTier…")
                    emit("Checking for duplicates in Tier $targetTier…")
                    apiClient.fetchAllPlaylistTracks(
                        accessToken = accessToken,
                        playlistId = targetPlaylistId,
                    ).tracks.mapTo(mutableSetOf()) { it.uri }
                } else {
                    emptySet()
                }

                val urisToAdd = filtered.streamableUris.filter { it !in existingTargetUris }
                skippedDuplicateCount += (filtered.streamableUris.size - urisToAdd.size)

                if (urisToAdd.isEmpty()) {
                    val note = if (skippedLocalCount > 0) {
                        "0 streaming tracks to add ($skippedLocalCount local skipped)"
                    } else {
                        "All source songs are already in Tier $targetTier"
                    }
                    updateRow("import", OnboardingStepState.DONE, note)
                } else {
                    val chunks = urisToAdd.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
                    for ((chunkIdx, chunk) in chunks.withIndex()) {
                        if (chunkIdx > 0) delay(PACE_DELAY_MS)
                        updateRow(
                            "import",
                            OnboardingStepState.RUNNING,
                            "Adding ${importedCount + chunk.size} / ${urisToAdd.size} songs to Tier $targetTier…",
                        )
                        emit("Copying songs into Tier $targetTier (${importedCount + chunk.size}/${urisToAdd.size})…")
                        apiClient.addTracksToPlaylistBatch(
                            accessToken = accessToken,
                            playlistId = targetPlaylistId,
                            uris = chunk,
                        )
                        importedCount += chunk.size
                    }
                    val detail = buildString {
                        append("$importedCount songs added to Tier $targetTier")
                        if (skippedLocalCount > 0) append(" · $skippedLocalCount local skipped")
                    }
                    updateRow("import", OnboardingStepState.DONE, detail)
                }
            }
        }

        // Step 3: Seed local Room database live from the configured Spotify playlists
        updateRow("seed", OnboardingStepState.RUNNING, "Building initial Elo ratings…")
        emit("Seeding your Elo library…")

        val refreshedSettings = settingsStore.current()
        val seedSummary = if (tierCount == 1) {
            eloSeedingEngine.seedSinglePlaylist(
                accessToken = accessToken,
                playlistId = finalConfig.tier1Id,
                seedStyle = request.singlePlaylistSeedStyle,
                cacheModeEnabled = false,
                mockDevModeEnabled = false,
                freezeLocalDb = false,
                wipeHistory = false,
                onProgress = { seedProg ->
                    val active = seedProg.steps.getOrNull(seedProg.activeStepIndex)
                    if (active != null) {
                        updateRow(
                            "seed",
                            OnboardingStepState.RUNNING,
                            "${active.label}: ${active.detail ?: "Loading…"}",
                        )
                        emit("Seeding Elo ratings…", rateNote = seedProg.rateLimitNote)
                    }
                },
            )
        } else {
            eloSeedingEngine.seedDatabase(
                accessToken = accessToken,
                playlistConfig = finalConfig,
                modifierConfig = refreshedSettings.modifierConfig,
                tierCount = tierCount,
                modifierRules = refreshedSettings.modifierRules,
                cacheModeEnabled = false,
                mockDevModeEnabled = false,
                freezeLocalDb = false,
                wipeHistory = false,
                onProgress = { seedProg ->
                    val active = seedProg.steps.getOrNull(seedProg.activeStepIndex)
                    if (active != null) {
                        updateRow(
                            "seed",
                            OnboardingStepState.RUNNING,
                            "${active.label}: ${active.detail ?: "Loading…"}",
                        )
                        emit("Seeding Elo ratings…", rateNote = seedProg.rateLimitNote)
                    }
                },
            )
        }

        updateRow("seed", OnboardingStepState.DONE, "${seedSummary.totalSeededTracks} tracks ready to rank")
        settingsStore.setOnboardingCompleted(true)
        leaderboardRefreshTracker.requestResetToTop()
        emit("Setup complete!")

        return OnboardingCompletionReport(
            tierCount = tierCount,
            createdPlaylists = createdPlaylists,
            importedTrackCount = importedCount,
            skippedLocalFilesCount = skippedLocalCount,
            skippedDuplicateCount = skippedDuplicateCount,
            targetImportTier = if (wantsImport) targetTier else null,
            seededTrackCount = seedSummary.totalSeededTracks,
            usedMockData = false,
        )
    }

    private fun PlaylistConfig.withTierId(tierNumber: Int, id: String): PlaylistConfig = when (tierNumber) {
        1 -> copy(tier1Id = id)
        2 -> copy(tier2Id = id)
        3 -> copy(tier3Id = id)
        4 -> copy(tier4Id = id)
        else -> this
    }

    companion object {
        private const val PACE_DELAY_MS = 160L
        const val DEFAULT_CUMULATIVE_12_NAME = "Ranker · Tiers 1–2"
        const val DEFAULT_CUMULATIVE_13_NAME = "Ranker · Tiers 1–3"

        fun defaultStartingImportTier(tierCount: Int): Int = when (tierCount.coerceIn(1, 4)) {
            1 -> 1
            2 -> 2
            3 -> 2
            else -> 2
        }

        fun defaultTierSlots(
            tierCount: Int,
            existingConfig: PlaylistConfig = PlaylistConfig(),
            existingSingleId: String = "",
        ): List<OnboardingTierSlot> {
            val clean = existingConfig.sanitized()
            val clamped = tierCount.coerceIn(1, 4)

            fun slot(
                tier: Int,
                role: String,
                subtitle: String,
                defaultName: String,
                existingId: String,
            ): OnboardingTierSlot {
                val cleanExisting = sanitizePlaylistId(existingId)
                return OnboardingTierSlot(
                    tierNumber = tier,
                    roleLabel = role,
                    subtitle = subtitle,
                    mode = if (cleanExisting.isNotBlank()) {
                        OnboardingSlotMode.LINK_EXISTING
                    } else {
                        OnboardingSlotMode.CREATE_NEW
                    },
                    newPlaylistName = defaultName,
                    existingPlaylistInput = cleanExisting,
                )
            }

            return when (clamped) {
                1 -> listOf(
                    slot(
                        tier = 1,
                        role = "Single Ranked Playlist",
                        subtitle = "All tracks live in one list and rank head-to-head",
                        defaultName = "Ranker · My Ranked Playlist",
                        existingId = clean.tier1Id.ifBlank { existingSingleId },
                    ),
                )
                2 -> listOf(
                    slot(
                        tier = 1,
                        role = "Tier 1 · Favorites",
                        subtitle = "Your top shelf (seeded 2000 → 1600 Elo)",
                        defaultName = "Ranker · Tier 1 (Favorites)",
                        existingId = clean.tier1Id,
                    ),
                    slot(
                        tier = 2,
                        role = "Tier 2 · Library",
                        subtitle = "The rest of your songs waiting to climb (1400 Elo)",
                        defaultName = "Ranker · Tier 2 (Library)",
                        existingId = clean.tier2Id,
                    ),
                )
                3 -> listOf(
                    slot(
                        tier = 1,
                        role = "Tier 1 · Favorites",
                        subtitle = "Ordered all-time favorites (2000 → 1600 Elo)",
                        defaultName = "Ranker · Tier 1 (Favorites)",
                        existingId = clean.tier1Id,
                    ),
                    slot(
                        tier = 2,
                        role = "Tier 2 · Great",
                        subtitle = "Strong rotation & great starting home (1400 Elo)",
                        defaultName = "Ranker · Tier 2 (Great)",
                        existingId = clean.tier2Id,
                    ),
                    slot(
                        tier = 3,
                        role = "Tier 3 · Good",
                        subtitle = "Casual likes & backlog (1200 Elo)",
                        defaultName = "Ranker · Tier 3 (Good)",
                        existingId = clean.tier3Id,
                    ),
                )
                else -> listOf(
                    slot(
                        tier = 1,
                        role = "Tier 1 · Favorites",
                        subtitle = "Ordered all-time favorites (2000 → 1600 Elo)",
                        defaultName = "Ranker · Tier 1 (Favorites)",
                        existingId = clean.tier1Id,
                    ),
                    slot(
                        tier = 2,
                        role = "Tier 2 · Great",
                        subtitle = "High-rotation favorites (1400 Elo)",
                        defaultName = "Ranker · Tier 2 (Great)",
                        existingId = clean.tier2Id,
                    ),
                    slot(
                        tier = 3,
                        role = "Tier 3 · Good",
                        subtitle = "Solid tracks & discoveries (1200 Elo)",
                        defaultName = "Ranker · Tier 3 (Good)",
                        existingId = clean.tier3Id,
                    ),
                    slot(
                        tier = 4,
                        role = "Tier 4 · Archive",
                        subtitle = "Deep cuts, older saves & vault (1000 Elo)",
                        defaultName = "Ranker · Tier 4 (Archive)",
                        existingId = clean.tier4Id,
                    ),
                )
            }
        }

        fun filterAndDeduplicateImportTracks(tracks: List<NormalizedTrack>): ImportTrackFilterResult {
            val seen = linkedSetOf<String>()
            var skippedLocal = 0
            var duplicates = 0
            for (track in tracks) {
                val uri = track.uri.trim()
                if (track.isLocal || uri.isBlank() || uri.startsWith("spotify:local:")) {
                    skippedLocal += 1
                    continue
                }
                if (!seen.add(uri)) {
                    duplicates += 1
                }
            }
            return ImportTrackFilterResult(
                streamableUris = seen.toList(),
                skippedLocalCount = skippedLocal,
                duplicateCount = duplicates,
            )
        }
    }
}
