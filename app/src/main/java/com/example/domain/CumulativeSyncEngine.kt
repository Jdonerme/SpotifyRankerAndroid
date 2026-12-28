package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.AppSettingsStore
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class CumulativeSyncProgress(
    val message: String = "",
    val completedSteps: Int = 0,
    val totalSteps: Int = 1,
    val rateLimitNote: String? = null,
)

enum class CumulativeLocalActionType {
    ADD_MANUALLY,
    REMOVE_MANUALLY,
}

data class CumulativeLocalFileAction(
    val playlistRole: PlaylistRole,
    val playlistLabel: String,
    val playlistId: String,
    val track: NormalizedTrack,
    val sourceTierLabel: String?,
    val actionType: CumulativeLocalActionType,
)

data class CumulativePlaylistSyncItem(
    val role: PlaylistRole,
    val displayName: String,
    val playlistId: String,
    val wasCreated: Boolean,
    val addedCount: Int,
    val removedCount: Int,
    val targetTrackCount: Int,
    val localFilesToAdd: List<CumulativeLocalFileAction>,
    val localFilesToRemove: List<CumulativeLocalFileAction>,
    val errorMessage: String? = null,
) {
    val isSuccess: Boolean
        get() = errorMessage == null

    val hasLocalActions: Boolean
        get() = localFilesToAdd.isNotEmpty() || localFilesToRemove.isNotEmpty()

    val alreadyInSync: Boolean
        get() = isSuccess && !wasCreated && addedCount == 0 && removedCount == 0 && !hasLocalActions
}

data class CumulativeAutoPopulateReport(
    val items: List<CumulativePlaylistSyncItem>,
    val updatedPlaylistConfig: PlaylistConfig,
    val usedMockData: Boolean,
    val generatedAtMs: Long = System.currentTimeMillis(),
) {
    val totalAdded: Int
        get() = items.sumOf { it.addedCount }

    val totalRemoved: Int
        get() = items.sumOf { it.removedCount }

    val createdCount: Int
        get() = items.count { it.wasCreated }

    val allLocalFileActions: List<CumulativeLocalFileAction>
        get() = items.flatMap { it.localFilesToAdd + it.localFilesToRemove }

    val localFilesToAddCount: Int
        get() = items.sumOf { it.localFilesToAdd.size }

    val localFilesToRemoveCount: Int
        get() = items.sumOf { it.localFilesToRemove.size }

    val hasErrors: Boolean
        get() = items.any { !it.isSuccess }

    fun buildPlainTextReport(): String = buildString {
        appendLine("# Cumulative Auto-Populate Report")
        appendLine()
        for (item in items) {
            val status = when {
                !item.isSuccess -> "Error: ${item.errorMessage}"
                item.wasCreated -> "Created (${item.playlistId}) · +${item.addedCount} tracks added"
                item.alreadyInSync -> "Already in sync (${item.targetTrackCount} tracks)"
                else -> "+${item.addedCount} added, -${item.removedCount} removed"
            }
            appendLine("- **${item.displayName}**: $status")
        }
        val localActions = allLocalFileActions
        if (localActions.isNotEmpty()) {
            appendLine()
            appendLine("## Local Files Requiring Manual Action (${localActions.size})")
            appendLine("Spotify's API cannot add or remove local files. Update these manually in Spotify:")
            for (action in localActions) {
                val verb = if (action.actionType == CumulativeLocalActionType.ADD_MANUALLY) "ADD" else "REMOVE"
                val fromSuffix = action.sourceTierLabel?.let { " (from $it)" }.orEmpty()
                appendLine("- [$verb] ${action.track.name} — ${action.track.artists} → ${action.playlistLabel}$fromSuffix")
            }
        }
    }.trim()
}

internal data class CumulativeReconcileDiff(
    val tracksToAdd: List<NormalizedTrack>,
    val tracksToRemove: List<NormalizedTrack>,
    val localFilesToAdd: List<CumulativeLocalFileAction>,
    val localFilesToRemove: List<CumulativeLocalFileAction>,
)

/**
 * Reconciles Cumulative 1-2 (Tier 1 ∪ Tier 2) and Cumulative 1-3 (Tier 1 ∪ Tier 2 ∪ Tier 3)
 * using the active Tier playlists as the single source of truth:
 * - Automatically creates any missing Cumulative playlist(s) on Spotify (or in Offline Mock Dev Mode)
 *   and persists the generated playlist ID(s) into [AppSettingsStore] for future runs.
 * - Ignores local replacement files that mirror a non-local Spotify track (consistent with
 *   [VersionDuplicateDetector.isIgnoredLocalMirror]).
 * - Surfaces any standalone local files that cannot be added/removed via Spotify Web API in
 *   [CumulativeAutoPopulateReport.allLocalFileActions] for manual handling.
 */
class CumulativeSyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val settingsStore: AppSettingsStore,
) {
    suspend fun autoPopulate(
        accessToken: String?,
        settings: AppSettings,
        protectedPlaylistIds: Set<String> = emptySet(),
        onProgress: suspend (CumulativeSyncProgress) -> Unit = {},
    ): CumulativeAutoPopulateReport {
        if (settings.isSinglePlaylistMode || settings.tierCount < 2) {
            throw IllegalStateException("Cumulative playlists require at least 2 tiers (disabled in Single-Playlist Mode).")
        }

        val mockMode = settings.mockDevModeEnabled
        if (!mockMode && accessToken.isNullOrBlank()) {
            throw IllegalStateException("Connect Spotify in Settings before auto-populating cumulative playlists.")
        }

        val activeTiers = settings.tierCount.coerceIn(2, 4)
        val needsCum13 = activeTiers >= 3
        val rawConfig = settings.playlistConfig.sanitized()
        val effectiveTierConfig = if (mockMode) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(rawConfig)
        } else {
            rawConfig
        }

        if (!mockMode) {
            if (rawConfig.tier1Id.isBlank()) {
                throw IllegalStateException("Configure your Tier 1 playlist ID in Settings first.")
            }
            if (rawConfig.tier2Id.isBlank()) {
                throw IllegalStateException("Configure your Tier 2 playlist ID in Settings first.")
            }
            if (needsCum13 && rawConfig.tier3Id.isBlank()) {
                throw IllegalStateException("Configure your Tier 3 playlist ID in Settings first.")
            }
        }

        val sourceTierSpecs = buildList {
            add(Triple(PlaylistRole.TIER_1, "Tier 1", effectiveTierConfig.tier1Id))
            add(Triple(PlaylistRole.TIER_2, "Tier 2", effectiveTierConfig.tier2Id))
            if (needsCum13) {
                add(Triple(PlaylistRole.TIER_3, "Tier 3", effectiveTierConfig.tier3Id))
            }
        }

        val targetCumulativeRoles = buildList {
            add(PlaylistRole.CUMULATIVE_12)
            if (needsCum13) add(PlaylistRole.CUMULATIVE_13)
        }

        val totalSteps = sourceTierSpecs.size + targetCumulativeRoles.size
        var completedSteps = 0
        var liveCalls = 0

        // 1. Fetch active source Tiers (Tiers 1-2 or 1-3)
        val tierTracksByRole = linkedMapOf<PlaylistRole, List<NormalizedTrack>>()
        val tierDisplayLabels = linkedMapOf<PlaylistRole, String>()

        for ((role, defaultLabel, playlistId) in sourceTierSpecs) {
            onProgress(
                CumulativeSyncProgress(
                    message = "Loading $defaultLabel…",
                    completedSteps = completedSteps,
                    totalSteps = totalSteps,
                ),
            )
            val fetched = fetchPlaylistTracks(
                role = role,
                playlistId = playlistId,
                accessToken = accessToken,
                settings = settings,
                protectedPlaylistIds = protectedPlaylistIds,
                priorLiveCalls = liveCalls,
                onRateLimit = { note ->
                    onProgress(
                        CumulativeSyncProgress(
                            message = "Loading $defaultLabel…",
                            completedSteps = completedSteps,
                            totalSteps = totalSteps,
                            rateLimitNote = note,
                        ),
                    )
                },
            )
            if (fetched.usedLiveApi) liveCalls += 1
            tierTracksByRole[role] = fetched.tracks
            tierDisplayLabels[role] = fetched.displayName?.takeIf { it.isNotBlank() }?.let {
                "$defaultLabel ($it)"
            } ?: defaultLabel
            completedSteps += 1
        }

        val tier1Tracks = tierTracksByRole[PlaylistRole.TIER_1].orEmpty()
        val tier2Tracks = tierTracksByRole[PlaylistRole.TIER_2].orEmpty()
        val tier3Tracks = tierTracksByRole[PlaylistRole.TIER_3].orEmpty()

        val allSourceTracks = tier1Tracks + tier2Tracks + tier3Tracks
        val sourceNonLocalMirrorKeys = VersionDuplicateDetector.collectNonLocalMirrorKeys(allSourceTracks)

        // Build ordered, deduplicated source-of-truth target lists (Tier 1 -> Tier 2 [-> Tier 3])
        val target12Entries = buildOrderedSourceTruth(
            sources = listOf(
                (tierDisplayLabels[PlaylistRole.TIER_1] ?: "Tier 1") to tier1Tracks,
                (tierDisplayLabels[PlaylistRole.TIER_2] ?: "Tier 2") to tier2Tracks,
            ),
            nonLocalMirrorKeys = sourceNonLocalMirrorKeys,
        )
        val target13Entries = if (needsCum13) {
            buildOrderedSourceTruth(
                sources = listOf(
                    (tierDisplayLabels[PlaylistRole.TIER_1] ?: "Tier 1") to tier1Tracks,
                    (tierDisplayLabels[PlaylistRole.TIER_2] ?: "Tier 2") to tier2Tracks,
                    (tierDisplayLabels[PlaylistRole.TIER_3] ?: "Tier 3") to tier3Tracks,
                ),
                nonLocalMirrorKeys = sourceNonLocalMirrorKeys,
            )
        } else {
            emptyList()
        }

        // 2. Auto-create missing cumulative playlists & reconcile against Tier source of truth
        var workingConfig = rawConfig
        val reportItems = mutableListOf<CumulativePlaylistSyncItem>()

        for (role in targetCumulativeRoles) {
            val isCum12 = role == PlaylistRole.CUMULATIVE_12
            val defaultName = if (isCum12) DEFAULT_CUM_12_NAME else DEFAULT_CUM_13_NAME
            val description = if (isCum12) DEFAULT_CUM_12_DESC else DEFAULT_CUM_13_DESC
            val targetEntries = if (isCum12) target12Entries else target13Entries
            val existingConfiguredId = if (isCum12) workingConfig.cumulative12Id else workingConfig.cumulative13Id

            var activePlaylistId = existingConfiguredId
            var activeDisplayName = defaultName
            var wasCreated = false

            try {
                val currentTracks: List<NormalizedTrack> = if (existingConfiguredId.isBlank()) {
                    // Auto-create the missing cumulative playlist and persist immediately
                    onProgress(
                        CumulativeSyncProgress(
                            message = "Creating $defaultName playlist…",
                            completedSteps = completedSteps,
                            totalSteps = totalSteps,
                        ),
                    )
                    if (mockMode) {
                        activePlaylistId = mockDataProvider.createMockCumulativePlaylist(role, defaultName)
                        activeDisplayName = defaultName
                    } else {
                        if (liveCalls > 0) delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                        val created = apiClient.createPlaylist(
                            accessToken = accessToken!!,
                            name = defaultName,
                            description = description,
                            isPublic = false,
                        )
                        liveCalls += 1
                        activePlaylistId = created.id
                        activeDisplayName = created.name
                    }
                    wasCreated = true
                    workingConfig = if (isCum12) {
                        workingConfig.copy(cumulative12Id = activePlaylistId)
                    } else {
                        workingConfig.copy(cumulative13Id = activePlaylistId)
                    }
                    settingsStore.updatePlaylistConfig(workingConfig)
                    emptyList()
                } else {
                    onProgress(
                        CumulativeSyncProgress(
                            message = "Reading $defaultName…",
                            completedSteps = completedSteps,
                            totalSteps = totalSteps,
                        ),
                    )
                    val fetched = fetchPlaylistTracks(
                        role = role,
                        playlistId = existingConfiguredId,
                        accessToken = accessToken,
                        settings = settings,
                        protectedPlaylistIds = emptySet(),
                        priorLiveCalls = liveCalls,
                        onRateLimit = { note ->
                            onProgress(
                                CumulativeSyncProgress(
                                    message = "Reading $defaultName…",
                                    completedSteps = completedSteps,
                                    totalSteps = totalSteps,
                                    rateLimitNote = note,
                                ),
                            )
                        },
                    )
                    if (fetched.usedLiveApi) liveCalls += 1
                    activeDisplayName = fetched.displayName?.takeIf { it.isNotBlank() } ?: defaultName
                    fetched.tracks
                }

                val diff = computeReconcileDiff(
                    role = role,
                    playlistLabel = activeDisplayName,
                    playlistId = activePlaylistId,
                    targetEntries = targetEntries,
                    currentTracks = currentTracks,
                    sourceNonLocalMirrorKeys = sourceNonLocalMirrorKeys,
                )

                var latestSnapshotId: String? = null

                // Remove extra tracks first (chunks of 100)
                if (diff.tracksToRemove.isNotEmpty()) {
                    val urisToRemove = diff.tracksToRemove.map { it.uri }.distinct()
                    if (mockMode) {
                        mockDataProvider.removeTracksFromCumulativeMock(role, urisToRemove.toSet())
                    } else {
                        val chunks = urisToRemove.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
                        chunks.forEachIndexed { idx, chunk ->
                            onProgress(
                                CumulativeSyncProgress(
                                    message = "Removing extra tracks from $activeDisplayName (${idx + 1}/${chunks.size})…",
                                    completedSteps = completedSteps,
                                    totalSteps = totalSteps,
                                ),
                            )
                            if (liveCalls > 0 || idx > 0) delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                            latestSnapshotId = apiClient.removeTracksFromPlaylistBatch(
                                accessToken = accessToken!!,
                                playlistId = activePlaylistId,
                                uris = chunk,
                            ) ?: latestSnapshotId
                            liveCalls += 1
                        }
                    }
                }

                // Add missing tracks in Tier order (chunks of 100)
                if (diff.tracksToAdd.isNotEmpty()) {
                    if (mockMode) {
                        mockDataProvider.addTracksToCumulativeMock(role, diff.tracksToAdd)
                    } else {
                        val urisToAdd = diff.tracksToAdd.map { it.uri }.distinct()
                        val chunks = urisToAdd.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
                        chunks.forEachIndexed { idx, chunk ->
                            onProgress(
                                CumulativeSyncProgress(
                                    message = "Adding tracks to $activeDisplayName (${idx + 1}/${chunks.size})…",
                                    completedSteps = completedSteps,
                                    totalSteps = totalSteps,
                                ),
                            )
                            if (liveCalls > 0 || idx > 0) delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                            latestSnapshotId = apiClient.addTracksToPlaylistBatch(
                                accessToken = accessToken!!,
                                playlistId = activePlaylistId,
                                uris = chunk,
                            ) ?: latestSnapshotId
                            liveCalls += 1
                        }
                    }
                }

                // Write-through local cache & snapshot cache so next Audit is instant
                if (!mockMode && activePlaylistId.isNotBlank()) {
                    val removedUris = diff.tracksToRemove.map { it.uri }.toSet()
                    val resultingTracks = currentTracks.filterNot { it.uri in removedUris } + diff.tracksToAdd
                    val cacheKey = cacheStore.playlistKey(activePlaylistId)
                    cacheStore.put(
                        CachedPlaylistEntry(
                            cacheKey = cacheKey,
                            playlistName = activeDisplayName,
                            tracks = resultingTracks,
                            pagesFetched = 1,
                            cachedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    if (!latestSnapshotId.isNullOrBlank()) {
                        snapshotCache.save(
                            playlistId = activePlaylistId,
                            snapshotId = latestSnapshotId,
                            playlistName = activeDisplayName,
                            tracks = resultingTracks,
                        )
                    } else if (diff.tracksToAdd.isNotEmpty() || diff.tracksToRemove.isNotEmpty() || wasCreated) {
                        snapshotCache.invalidate(activePlaylistId)
                    }
                }

                reportItems.add(
                    CumulativePlaylistSyncItem(
                        role = role,
                        displayName = activeDisplayName,
                        playlistId = activePlaylistId,
                        wasCreated = wasCreated,
                        addedCount = diff.tracksToAdd.size,
                        removedCount = diff.tracksToRemove.size,
                        targetTrackCount = targetEntries.size,
                        localFilesToAdd = diff.localFilesToAdd,
                        localFilesToRemove = diff.localFilesToRemove,
                    ),
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: SpotifyRateLimitException) {
                reportItems.add(
                    CumulativePlaylistSyncItem(
                        role = role,
                        displayName = activeDisplayName,
                        playlistId = activePlaylistId,
                        wasCreated = wasCreated,
                        addedCount = 0,
                        removedCount = 0,
                        targetTrackCount = targetEntries.size,
                        localFilesToAdd = emptyList(),
                        localFilesToRemove = emptyList(),
                        errorMessage = err.message ?: "Spotify rate limit reached.",
                    ),
                )
                break
            } catch (err: SpotifyApiException) {
                if (err.status == 401 || err.status == 403) {
                    throw err
                }
                reportItems.add(
                    CumulativePlaylistSyncItem(
                        role = role,
                        displayName = activeDisplayName,
                        playlistId = activePlaylistId,
                        wasCreated = wasCreated,
                        addedCount = 0,
                        removedCount = 0,
                        targetTrackCount = targetEntries.size,
                        localFilesToAdd = emptyList(),
                        localFilesToRemove = emptyList(),
                        errorMessage = err.message ?: "Spotify API error.",
                    ),
                )
            } catch (err: Exception) {
                reportItems.add(
                    CumulativePlaylistSyncItem(
                        role = role,
                        displayName = activeDisplayName,
                        playlistId = activePlaylistId,
                        wasCreated = wasCreated,
                        addedCount = 0,
                        removedCount = 0,
                        targetTrackCount = targetEntries.size,
                        localFilesToAdd = emptyList(),
                        localFilesToRemove = emptyList(),
                        errorMessage = err.message ?: "Failed to populate $defaultName.",
                    ),
                )
            }

            completedSteps += 1
        }

        onProgress(
            CumulativeSyncProgress(
                message = "Finished",
                completedSteps = totalSteps,
                totalSteps = totalSteps,
            ),
        )

        return CumulativeAutoPopulateReport(
            items = reportItems,
            updatedPlaylistConfig = workingConfig,
            usedMockData = mockMode,
        )
    }

    private data class FetchedTracks(
        val tracks: List<NormalizedTrack>,
        val displayName: String?,
        val usedLiveApi: Boolean,
    )

    private suspend fun fetchPlaylistTracks(
        role: PlaylistRole,
        playlistId: String,
        accessToken: String?,
        settings: AppSettings,
        protectedPlaylistIds: Set<String>,
        priorLiveCalls: Int,
        onRateLimit: suspend (String) -> Unit,
    ): FetchedTracks {
        if (settings.mockDevModeEnabled) {
            delay(40L)
            val mock = mockDataProvider.getAuditPlaylist(role)
            return FetchedTracks(
                tracks = mock.tracks,
                displayName = mock.displayName,
                usedLiveApi = false,
            )
        }

        val cacheKey = cacheStore.playlistKey(playlistId)
        if (playlistId in protectedPlaylistIds) {
            cacheStore.get(cacheKey)?.let { cached ->
                return FetchedTracks(
                    tracks = cached.tracks,
                    displayName = cached.playlistName,
                    usedLiveApi = false,
                )
            }
        }

        val token = accessToken?.takeIf { it.isNotBlank() }
            ?: throw SpotifyApiException("Spotify is not connected. Sign in under Settings first.")

        if (priorLiveCalls > 0) {
            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
        }

        val rateListener = RateLimitWaitListener { waitSec, attempt, max ->
            onRateLimit("Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
        }

        val meta = apiClient.fetchPlaylistMeta(
            accessToken = token,
            playlistId = playlistId,
            onRateLimitWait = rateListener,
        )
        if (!meta.snapshotId.isNullOrBlank()) {
            val snapHit = snapshotCache.getIfSnapshotMatches(
                playlistId = playlistId,
                remoteSnapshotId = meta.snapshotId,
            )
            if (snapHit != null) {
                val resolvedName = meta.name ?: snapHit.playlistName
                if (settings.cacheModeEnabled && cacheStore.get(cacheKey) == null) {
                    cacheStore.put(
                        CachedPlaylistEntry(
                            cacheKey = cacheKey,
                            playlistName = resolvedName,
                            tracks = snapHit.tracks,
                            pagesFetched = 0,
                            cachedAtMs = snapHit.cachedAt,
                        ),
                    )
                }
                return FetchedTracks(
                    tracks = snapHit.tracks,
                    displayName = resolvedName,
                    usedLiveApi = true,
                )
            }
        }

        val paginated = apiClient.fetchAllPlaylistTracks(
            accessToken = token,
            playlistId = playlistId,
            onRateLimitWait = rateListener,
        )
        val resolvedName = meta.name
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheKey,
                playlistName = resolvedName,
                tracks = paginated.tracks,
                pagesFetched = paginated.pagesFetched,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )
        if (!meta.snapshotId.isNullOrBlank()) {
            snapshotCache.save(
                playlistId = playlistId,
                snapshotId = meta.snapshotId,
                playlistName = resolvedName,
                tracks = paginated.tracks,
            )
        }
        return FetchedTracks(
            tracks = paginated.tracks,
            displayName = resolvedName,
            usedLiveApi = true,
        )
    }

    companion object {
        const val DEFAULT_CUM_12_NAME = "Cumulative 1-2"
        const val DEFAULT_CUM_13_NAME = "Cumulative 1-3"
        const val DEFAULT_CUM_12_DESC = "Auto-generated by Spotify Ranker from Tier 1 and Tier 2 playlists."
        const val DEFAULT_CUM_13_DESC = "Auto-generated by Spotify Ranker from Tier 1, Tier 2, and Tier 3 playlists."

        internal data class SourceTruthEntry(
            val track: NormalizedTrack,
            val sourceTierLabel: String,
        )

        internal fun buildOrderedSourceTruth(
            sources: List<Pair<String, List<NormalizedTrack>>>,
            nonLocalMirrorKeys: Set<VersionDuplicateDetector.LocalMirrorKey>,
        ): List<SourceTruthEntry> {
            val result = mutableListOf<SourceTruthEntry>()
            val seenIds = mutableSetOf<String>()
            val seenLocalKeys = mutableSetOf<VersionDuplicateDetector.LocalMirrorKey>()

            for ((tierLabel, tracks) in sources) {
                for (track in tracks) {
                    if (VersionDuplicateDetector.isIgnoredLocalMirror(track, nonLocalMirrorKeys)) {
                        continue
                    }
                    if (VersionDuplicateDetector.isLocalTrack(track)) {
                        val keys = VersionDuplicateDetector.buildLocalMirrorKeys(track)
                        val alreadySeen = track.id in seenIds ||
                            track.uri in seenIds ||
                            keys.any { it in seenLocalKeys }
                        if (!alreadySeen) {
                            seenIds.add(track.id)
                            seenIds.add(track.uri)
                            seenLocalKeys.addAll(keys)
                            result.add(SourceTruthEntry(track = track, sourceTierLabel = tierLabel))
                        }
                    } else {
                        val alreadySeen = track.id in seenIds ||
                            (track.linkedFromId != null && track.linkedFromId in seenIds)
                        if (!alreadySeen) {
                            seenIds.add(track.id)
                            track.linkedFromId?.let { seenIds.add(it) }
                            result.add(SourceTruthEntry(track = track, sourceTierLabel = tierLabel))
                        }
                    }
                }
            }
            return result
        }

        internal fun computeReconcileDiff(
            role: PlaylistRole,
            playlistLabel: String,
            playlistId: String,
            targetEntries: List<SourceTruthEntry>,
            currentTracks: List<NormalizedTrack>,
            sourceNonLocalMirrorKeys: Set<VersionDuplicateDetector.LocalMirrorKey>,
        ): CumulativeReconcileDiff {
            val combinedNonLocalMirrorKeys = sourceNonLocalMirrorKeys +
                VersionDuplicateDetector.collectNonLocalMirrorKeys(currentTracks)

            // Current non-local identity set
            val currentNonLocalIds = mutableSetOf<String>()
            val currentLocalIds = mutableSetOf<String>()
            val currentLocalMirrorKeys = mutableSetOf<VersionDuplicateDetector.LocalMirrorKey>()
            for (track in currentTracks) {
                if (VersionDuplicateDetector.isIgnoredLocalMirror(track, combinedNonLocalMirrorKeys)) {
                    continue
                }
                if (VersionDuplicateDetector.isLocalTrack(track)) {
                    currentLocalIds.add(track.id)
                    currentLocalIds.add(track.uri)
                    currentLocalMirrorKeys.addAll(VersionDuplicateDetector.buildLocalMirrorKeys(track))
                } else {
                    currentNonLocalIds.add(track.id)
                    track.linkedFromId?.let { currentNonLocalIds.add(it) }
                }
            }

            // Target identity sets
            val targetNonLocalIds = mutableSetOf<String>()
            val targetLocalIds = mutableSetOf<String>()
            val targetLocalMirrorKeys = mutableSetOf<VersionDuplicateDetector.LocalMirrorKey>()
            val tracksToAdd = mutableListOf<NormalizedTrack>()
            val localFilesToAdd = mutableListOf<CumulativeLocalFileAction>()
            val seenAddUris = mutableSetOf<String>()

            for (entry in targetEntries) {
                val track = entry.track
                if (VersionDuplicateDetector.isIgnoredLocalMirror(track, combinedNonLocalMirrorKeys)) {
                    continue
                }
                if (VersionDuplicateDetector.isLocalTrack(track)) {
                    val keys = VersionDuplicateDetector.buildLocalMirrorKeys(track)
                    targetLocalIds.add(track.id)
                    targetLocalIds.add(track.uri)
                    targetLocalMirrorKeys.addAll(keys)
                    val inCurrent = track.id in currentLocalIds ||
                        track.uri in currentLocalIds ||
                        keys.any { it in currentLocalMirrorKeys }
                    if (!inCurrent) {
                        localFilesToAdd.add(
                            CumulativeLocalFileAction(
                                playlistRole = role,
                                playlistLabel = playlistLabel,
                                playlistId = playlistId,
                                track = track,
                                sourceTierLabel = entry.sourceTierLabel,
                                actionType = CumulativeLocalActionType.ADD_MANUALLY,
                            ),
                        )
                    }
                } else {
                    targetNonLocalIds.add(track.id)
                    track.linkedFromId?.let { targetNonLocalIds.add(it) }
                    val inCurrent = track.id in currentNonLocalIds ||
                        (track.linkedFromId != null && track.linkedFromId in currentNonLocalIds)
                    if (!inCurrent && track.uri.isNotBlank() && !track.uri.startsWith("spotify:local:") && seenAddUris.add(track.uri)) {
                        tracksToAdd.add(track)
                    }
                }
            }

            // Extra tracks currently in cumulative playlist that are not in source tiers
            val tracksToRemove = mutableListOf<NormalizedTrack>()
            val localFilesToRemove = mutableListOf<CumulativeLocalFileAction>()
            val seenRemoveUris = mutableSetOf<String>()
            val seenLocalRemoveKeys = mutableSetOf<String>()

            for (track in currentTracks) {
                if (VersionDuplicateDetector.isIgnoredLocalMirror(track, combinedNonLocalMirrorKeys)) {
                    continue
                }
                if (VersionDuplicateDetector.isLocalTrack(track)) {
                    val keys = VersionDuplicateDetector.buildLocalMirrorKeys(track)
                    val inTarget = track.id in targetLocalIds ||
                        track.uri in targetLocalIds ||
                        keys.any { it in targetLocalMirrorKeys }
                    if (!inTarget && seenLocalRemoveKeys.add(track.uri.ifBlank { track.id })) {
                        localFilesToRemove.add(
                            CumulativeLocalFileAction(
                                playlistRole = role,
                                playlistLabel = playlistLabel,
                                playlistId = playlistId,
                                track = track,
                                sourceTierLabel = null,
                                actionType = CumulativeLocalActionType.REMOVE_MANUALLY,
                            ),
                        )
                    }
                } else {
                    val inTarget = track.id in targetNonLocalIds ||
                        (track.linkedFromId != null && track.linkedFromId in targetNonLocalIds)
                    if (!inTarget && track.uri.isNotBlank() && !track.uri.startsWith("spotify:local:") && seenRemoveUris.add(track.uri)) {
                        tracksToRemove.add(track)
                    }
                }
            }

            return CumulativeReconcileDiff(
                tracksToAdd = tracksToAdd,
                tracksToRemove = tracksToRemove,
                localFilesToAdd = localFilesToAdd,
                localFilesToRemove = localFilesToRemove,
            )
        }
    }
}
