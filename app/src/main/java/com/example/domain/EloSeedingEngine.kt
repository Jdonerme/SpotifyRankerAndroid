package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.sanitizePlaylistId
import kotlinx.coroutines.delay

enum class SeedStepStatus {
    PENDING,
    LOADING,
    DONE_LIVE,
    DONE_CACHED,
    SKIPPED,
    WARNING,
    FAILED,
}

data class SeedStepItem(
    val key: String,
    val label: String,
    val isModifier: Boolean,
    val status: SeedStepStatus = SeedStepStatus.PENDING,
    val detail: String? = null,
)

data class SeedProgress(
    val steps: List<SeedStepItem>,
    val activeStepIndex: Int,
    val rateLimitNote: String? = null,
)

data class SeedSummary(
    val totalSeededTracks: Int,
    val tier1Count: Int,
    val tier2Count: Int,
    val tier3Count: Int,
    val tier4Count: Int,
    val totalBoostsApplied: Int,
    val totalPenaltiesApplied: Int,
    val modifierMatches: Int,
    val modifierSkippedUnTiered: Int,
    val crossTierDuplicateCount: Int,
    val crossTierDuplicateSample: List<String>,
    val modifierWarnings: List<String>,
    val historyPreserved: Boolean,
    val cachedPlaylistCount: Int,
    val livePlaylistCount: Int,
    val usedMockData: Boolean = false,
    val isSinglePlaylistMode: Boolean = false,
)

/**
 * Phase 1 Elo Seeding Engine:
 * - Supports Phase 1A Offline / Mock Dev Mode (0 API calls) and Room `snapshot_id` caching
 * - Respects Freeze Local DB lock when enabled in Settings
 * - Tiers 1-4 sequentially (Tier 1 linear 1800 -> 1600, T2 = 1400, T3 = 1200, T4 = 1000)
 * - Initializes every seeded track with `ratingDeviation = 200.0` (high uncertainty) & `matchCount = 0`
 * - Highest tier (lowest tier number) wins on cross-tier duplicates, surfacing a non-blocking warning
 * - All 5 modifier playlists stack additively while respecting the "NOT in Tier 1" guard
 *   on `rank todo` (+50) and `Historic Favorites` (+40)
 * - Un-tiered modifier tracks are skipped and counted in the post-seed summary
 * - Preserves PlayEvent / RankingSession / ComparisonLog history by default when re-seeding
 */
class EloSeedingEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {
    private data class TierSeedSpec(
        val key: String,
        val tierNumber: Int,
        val label: String,
        val playlistId: String,
        val fixedBaseElo: Double?,
    )

    private data class ModifierSeedSpec(
        val key: String,
        val label: String,
        val playlistId: String,
        val delta: Double,
        val excludeTier1: Boolean,
    )

    private data class SeedTrackDraft(
        val track: NormalizedTrack,
        val currentTier: Int,
        val tier1Position: Int?,
        val baseElo: Double,
        var modifierDelta: Double = 0.0,
    )

    private data class FetchResult(
        val tracks: List<NormalizedTrack>,
        val fromCache: Boolean,
        val sourceNote: String?,
    )

    suspend fun seedDatabase(
        accessToken: String?,
        playlistConfig: PlaylistConfig,
        modifierConfig: ModifierPlaylistConfig = ModifierPlaylistConfig(),
        tierCount: Int = 4,
        modifierRules: List<com.example.data.store.EloModifierRule> =
            com.example.data.store.EloModifierRule.defaultRules(modifierConfig),
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean = false,
        freezeLocalDb: Boolean = false,
        wipeHistory: Boolean,
        onProgress: suspend (SeedProgress) -> Unit,
    ): SeedSummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Turn off \"Freeze Local Room DB\" to re-seed.",
            )
        }

        val cleanPlaylists = playlistConfig.sanitized()
        val cleanModifiers = modifierConfig.sanitized()
        val activeTiers = tierCount.coerceIn(2, 4)

        val tierSpecs = buildList {
            add(TierSeedSpec("tier1", 1, "Tier 1 (1800 → 1600)", cleanPlaylists.tier1Id, null))
            add(TierSeedSpec("tier2", 2, "Tier 2 (1400)", cleanPlaylists.tier2Id, 1400.0))
            if (activeTiers >= 3) {
                add(TierSeedSpec("tier3", 3, "Tier 3 (1200)", cleanPlaylists.tier3Id, 1200.0))
            }
            if (activeTiers >= 4) {
                add(TierSeedSpec("tier4", 4, "Tier 4 (1000)", cleanPlaylists.tier4Id, 1000.0))
            }
        }

        val modifierSpecs = modifierRules.mapIndexed { index, rawRule ->
            val rule = rawRule.sanitized()
            val rounded = kotlin.math.round(rule.eloDelta).toInt()
            val sign = if (rounded >= 0) "+" else ""
            val suffix = if (rule.excludeTier1) ", non-T1" else ""
            ModifierSeedSpec(
                key = "${rule.id}_$index",
                label = "${rule.name} ($sign$rounded$suffix)",
                playlistId = rule.playlistId,
                delta = rule.eloDelta,
                excludeTier1 = rule.excludeTier1,
            )
        }

        val steps = (
            tierSpecs.map { SeedStepItem(it.key, it.label, isModifier = false) } +
                modifierSpecs.map { SeedStepItem(it.key, it.label, isModifier = true) }
            ).toMutableList()

        suspend fun emitProgress(activeIndex: Int, rateNote: String? = null) {
            onProgress(SeedProgress(steps = steps.toList(), activeStepIndex = activeIndex, rateLimitNote = rateNote))
        }

        val draftsById = linkedMapOf<String, SeedTrackDraft>()
        val linkedIdToCanonical = mutableMapOf<String, String>()
        val crossTierDuplicates = linkedMapOf<String, String>()
        var cachedCount = 0
        var liveCount = 0

        // Step A: Fetch Tier 1..4 sequentially
        for ((idx, spec) in tierSpecs.withIndex()) {
            if (spec.playlistId.isBlank()) {
                if (spec.tierNumber == 4) {
                    steps[idx] = steps[idx].copy(status = SeedStepStatus.SKIPPED, detail = "Optional · blank")
                    emitProgress(idx)
                    continue
                } else {
                    steps[idx] = steps[idx].copy(status = SeedStepStatus.FAILED, detail = "Missing ID")
                    emitProgress(idx)
                    throw IllegalStateException("Missing playlist ID for Tier ${spec.tierNumber}. Configure it in Settings.")
                }
            }

            steps[idx] = steps[idx].copy(status = SeedStepStatus.LOADING, detail = "Loading…")
            emitProgress(idx)

            val fetched = fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = spec.playlistId,
                playlistConfig = cleanPlaylists,
                modifierConfig = cleanModifiers,
                cacheModeEnabled = cacheModeEnabled,
                mockDevModeEnabled = mockDevModeEnabled,
                priorLiveCount = liveCount,
                onPage = { page, loaded ->
                    steps[idx] = steps[idx].copy(detail = "Page $page · $loaded tracks")
                    emitProgress(idx)
                },
                onRateLimit = { waitSec, attempt, max ->
                    emitProgress(idx, "Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
                },
            )

            if (fetched.fromCache) cachedCount += 1 else liveCount += 1

            val uniqueInTier = mutableListOf<NormalizedTrack>()
            val seenInTier = mutableSetOf<String>()
            for (track in fetched.tracks) {
                if (seenInTier.add(track.id)) {
                    uniqueInTier.add(track)
                }
            }

            val totalInTier = uniqueInTier.size
            for ((pos, track) in uniqueInTier.withIndex()) {
                val existingCanonical = draftsById[track.id]
                    ?: track.linkedFromId?.let { linkedIdToCanonical[it] }?.let { draftsById[it] }
                    ?: linkedIdToCanonical[track.id]?.let { draftsById[it] }

                if (existingCanonical != null) {
                    crossTierDuplicates.putIfAbsent(
                        existingCanonical.track.id,
                        "${track.name} (Tier ${existingCanonical.currentTier} & Tier ${spec.tierNumber})",
                    )
                    continue
                }

                val baseElo = if (spec.tierNumber == 1) {
                    if (totalInTier <= 1) {
                        1800.0
                    } else {
                        1800.0 - (pos.toDouble() / (totalInTier - 1).toDouble()) * 200.0
                    }
                } else {
                    spec.fixedBaseElo ?: 1000.0
                }

                draftsById[track.id] = SeedTrackDraft(
                    track = track,
                    currentTier = spec.tierNumber,
                    tier1Position = if (spec.tierNumber == 1) pos else null,
                    baseElo = baseElo,
                )
                track.linkedFromId?.let { linkedIdToCanonical[it] = track.id }
            }

            steps[idx] = steps[idx].copy(
                status = if (fetched.fromCache) SeedStepStatus.DONE_CACHED else SeedStepStatus.DONE_LIVE,
                detail = buildString {
                    append("${uniqueInTier.size} tracks")
                    if (!fetched.sourceNote.isNullOrBlank()) append(" · ${fetched.sourceNote}")
                },
            )
            emitProgress(idx)
        }

        if (draftsById.isEmpty()) {
            throw IllegalStateException("No tracks were found across your Tier 1–4 playlists.")
        }

        // Step B: Fetch the 5 Modifier Playlists sequentially
        val modifierWarnings = mutableListOf<String>()
        var totalBoosts = 0
        var totalPenalties = 0
        var totalModifierMatches = 0
        var totalModifierSkipped = 0

        for ((modOffset, spec) in modifierSpecs.withIndex()) {
            val stepIdx = tierSpecs.size + modOffset
            if (spec.playlistId.isBlank()) {
                steps[stepIdx] = steps[stepIdx].copy(status = SeedStepStatus.SKIPPED, detail = "Not configured")
                emitProgress(stepIdx)
                continue
            }

            steps[stepIdx] = steps[stepIdx].copy(status = SeedStepStatus.LOADING, detail = "Loading…")
            emitProgress(stepIdx)

            try {
                val fetched = fetchPlaylistTracks(
                    accessToken = accessToken,
                    playlistId = spec.playlistId,
                    playlistConfig = cleanPlaylists,
                    modifierConfig = cleanModifiers,
                    cacheModeEnabled = cacheModeEnabled,
                    mockDevModeEnabled = mockDevModeEnabled,
                    priorLiveCount = liveCount,
                    onPage = { page, loaded ->
                        steps[stepIdx] = steps[stepIdx].copy(detail = "Page $page · $loaded tracks")
                        emitProgress(stepIdx)
                    },
                    onRateLimit = { waitSec, attempt, max ->
                        emitProgress(stepIdx, "Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
                    },
                )

                if (fetched.fromCache) cachedCount += 1 else liveCount += 1

                val seenModifierIds = mutableSetOf<String>()
                var appliedHere = 0
                var skippedHere = 0

                for (track in fetched.tracks) {
                    if (!seenModifierIds.add(track.id)) continue
                    val target = draftsById[track.id]
                        ?: track.linkedFromId?.let { draftsById[it] }
                        ?: linkedIdToCanonical[track.id]?.let { draftsById[it] }

                    if (target == null) {
                        skippedHere += 1
                        continue
                    }

                    if (spec.excludeTier1 && target.currentTier == 1) {
                        continue
                    }

                    target.modifierDelta += spec.delta
                    appliedHere += 1
                    if (spec.delta > 0) totalBoosts += 1 else if (spec.delta < 0) totalPenalties += 1
                }

                totalModifierMatches += appliedHere
                totalModifierSkipped += skippedHere

                steps[stepIdx] = steps[stepIdx].copy(
                    status = if (fetched.fromCache) SeedStepStatus.DONE_CACHED else SeedStepStatus.DONE_LIVE,
                    detail = buildString {
                        append("$appliedHere applied")
                        if (skippedHere > 0) append(" · $skippedHere skipped")
                        if (!fetched.sourceNote.isNullOrBlank()) append(" · ${fetched.sourceNote}")
                    },
                )
                emitProgress(stepIdx)
            } catch (err: SpotifyRateLimitException) {
                steps[stepIdx] = steps[stepIdx].copy(status = SeedStepStatus.FAILED, detail = "Quota/Rate limit")
                emitProgress(stepIdx)
                throw err
            } catch (err: SpotifyApiException) {
                if (err.status == 403 || err.status == 404) {
                    val warning = "${spec.label}: unavailable (${err.status}) — skipped without aborting seed."
                    modifierWarnings.add(warning)
                    steps[stepIdx] = steps[stepIdx].copy(status = SeedStepStatus.WARNING, detail = "Skipped (${err.status})")
                    emitProgress(stepIdx)
                } else {
                    steps[stepIdx] = steps[stepIdx].copy(status = SeedStepStatus.FAILED, detail = "Error")
                    emitProgress(stepIdx)
                    throw err
                }
            }
        }

        val existingTracksById = if (!wipeHistory) {
            rankerDao.getAllTracksOnce().associateBy { it.trackId }
        } else {
            emptyMap()
        }

        val now = System.currentTimeMillis()
        val entities = draftsById.values.map { draft ->
            val prior = existingTracksById[draft.track.id]
            val finalElo = draft.baseElo + draft.modifierDelta
            TrackEloEntity(
                trackId = draft.track.id,
                uri = draft.track.uri,
                title = draft.track.name,
                artist = draft.track.artists,
                albumArtUrl = draft.track.albumImageUrl,
                albumName = draft.track.albumName.takeIf { it.isNotBlank() },
                albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(draft.track).takeIf { it.isNotBlank() },
                artistNamesSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(draft.track),
                ),
                currentTier = draft.currentTier,
                tier1Position = draft.tier1Position,
                elo = finalElo,
                ratingDeviation = TrackEloEntity.DEFAULT_RATING_DEVIATION,
                baseElo = draft.baseElo,
                modifierDelta = draft.modifierDelta,
                matchCount = 0,
                playCount = prior?.playCount ?: 0,
                lastPlayedAt = prior?.lastPlayedAt,
                updatedAt = now,
            )
        }

        rankerDao.replaceTracks(tracks = entities, wipeHistory = wipeHistory)

        return SeedSummary(
            totalSeededTracks = entities.size,
            tier1Count = entities.count { it.currentTier == 1 },
            tier2Count = entities.count { it.currentTier == 2 },
            tier3Count = entities.count { it.currentTier == 3 },
            tier4Count = entities.count { it.currentTier == 4 },
            totalBoostsApplied = totalBoosts,
            totalPenaltiesApplied = totalPenalties,
            modifierMatches = totalModifierMatches,
            modifierSkippedUnTiered = totalModifierSkipped,
            crossTierDuplicateCount = crossTierDuplicates.size,
            crossTierDuplicateSample = crossTierDuplicates.values.take(5),
            modifierWarnings = modifierWarnings,
            historyPreserved = !wipeHistory,
            cachedPlaylistCount = cachedCount,
            livePlaylistCount = liveCount,
            usedMockData = mockDevModeEnabled,
            isSinglePlaylistMode = false,
        )
    }

    /**
     * Phase 4 Friend-Sharing Single-Playlist Mode Seeder:
     * Seeds any single Spotify playlist with either a Neutral 1500.0 baseline or
     * linear 1800 -> 1600 playlist order so friends don't need a 4-tier hierarchy.
     */
    suspend fun seedSinglePlaylist(
        accessToken: String?,
        playlistId: String,
        seedStyle: String,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean = false,
        freezeLocalDb: Boolean = false,
        wipeHistory: Boolean,
        onProgress: suspend (SeedProgress) -> Unit,
    ): SeedSummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Turn off \"Freeze Local Room DB\" to re-seed.",
            )
        }

        val cleanId = sanitizePlaylistId(playlistId)
        if (!mockDevModeEnabled && cleanId.isBlank()) {
            throw IllegalStateException(
                "Enter a Spotify Playlist ID or link in Settings under Single-Playlist Mode before seeding.",
            )
        }

        val useNeutral = seedStyle != AppSettings.SEED_STYLE_PLAYLIST_ORDER
        val stepLabel = if (useNeutral) {
            "Single Playlist (Neutral 1500 Elo)"
        } else {
            "Single Playlist (Order 1800 → 1600)"
        }

        val steps = mutableListOf(
            SeedStepItem(
                key = "single_playlist",
                label = stepLabel,
                isModifier = false,
                status = SeedStepStatus.LOADING,
                detail = "Loading…",
            ),
        )

        suspend fun emit(rateNote: String? = null) {
            onProgress(SeedProgress(steps = steps.toList(), activeStepIndex = 0, rateLimitNote = rateNote))
        }

        emit()

        val fetched = if (mockDevModeEnabled) {
            delay(75L)
            val mock = mockDataProvider.getMockSinglePlaylist()
            FetchResult(tracks = mock.tracks, fromCache = true, sourceNote = "mock")
        } else {
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanId,
                playlistConfig = PlaylistConfig(),
                modifierConfig = ModifierPlaylistConfig(),
                cacheModeEnabled = cacheModeEnabled,
                mockDevModeEnabled = false,
                priorLiveCount = 0,
                onPage = { page, loaded ->
                    steps[0] = steps[0].copy(detail = "Page $page · $loaded tracks")
                    emit()
                },
                onRateLimit = { waitSec, attempt, max ->
                    emit("Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
                },
            )
        }

        val uniqueTracks = mutableListOf<NormalizedTrack>()
        val seenIds = mutableSetOf<String>()
        for (track in fetched.tracks) {
            if (seenIds.add(track.id)) {
                uniqueTracks.add(track)
            }
        }

        if (uniqueTracks.isEmpty()) {
            steps[0] = steps[0].copy(status = SeedStepStatus.FAILED, detail = "Empty playlist")
            emit()
            throw IllegalStateException("No tracks were found in the configured single playlist.")
        }

        val existingTracksById = if (!wipeHistory) {
            rankerDao.getAllTracksOnce().associateBy { it.trackId }
        } else {
            emptyMap()
        }

        val now = System.currentTimeMillis()
        val total = uniqueTracks.size
        val entities = uniqueTracks.mapIndexed { pos, track ->
            val prior = existingTracksById[track.id]
            val baseElo = computeSinglePlaylistBaseElo(pos, total, useNeutral)
            TrackEloEntity(
                trackId = track.id,
                uri = track.uri,
                title = track.name,
                artist = track.artists,
                albumArtUrl = track.albumImageUrl,
                albumName = track.albumName.takeIf { it.isNotBlank() },
                albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() },
                artistNamesSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(track),
                ),
                currentTier = 1,
                tier1Position = pos,
                elo = baseElo,
                ratingDeviation = TrackEloEntity.DEFAULT_RATING_DEVIATION,
                baseElo = baseElo,
                modifierDelta = 0.0,
                matchCount = 0,
                playCount = prior?.playCount ?: 0,
                lastPlayedAt = prior?.lastPlayedAt,
                updatedAt = now,
            )
        }

        rankerDao.replaceTracks(tracks = entities, wipeHistory = wipeHistory)

        steps[0] = steps[0].copy(
            status = if (fetched.fromCache) SeedStepStatus.DONE_CACHED else SeedStepStatus.DONE_LIVE,
            detail = buildString {
                append("${entities.size} tracks")
                if (!fetched.sourceNote.isNullOrBlank()) append(" · ${fetched.sourceNote}")
            },
        )
        emit()

        return SeedSummary(
            totalSeededTracks = entities.size,
            tier1Count = entities.size,
            tier2Count = 0,
            tier3Count = 0,
            tier4Count = 0,
            totalBoostsApplied = 0,
            totalPenaltiesApplied = 0,
            modifierMatches = 0,
            modifierSkippedUnTiered = 0,
            crossTierDuplicateCount = 0,
            crossTierDuplicateSample = emptyList(),
            modifierWarnings = emptyList(),
            historyPreserved = !wipeHistory,
            cachedPlaylistCount = if (fetched.fromCache) 1 else 0,
            livePlaylistCount = if (fetched.fromCache) 0 else 1,
            usedMockData = mockDevModeEnabled,
            isSinglePlaylistMode = true,
        )
    }

    private suspend fun fetchPlaylistTracks(
        accessToken: String?,
        playlistId: String,
        playlistConfig: PlaylistConfig,
        modifierConfig: ModifierPlaylistConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
        priorLiveCount: Int,
        onPage: suspend (page: Int, loaded: Int) -> Unit,
        onRateLimit: suspend (waitSec: Long, attempt: Int, max: Int) -> Unit,
    ): FetchResult {
        // 1. Phase 1A Offline / Mock Dev Mode (zero Spotify API calls)
        if (mockDevModeEnabled) {
            delay(75L)
            val mock = mockDataProvider.getPlaylistByConfiguredId(playlistId, playlistConfig, modifierConfig)
            return FetchResult(
                tracks = mock?.tracks.orEmpty(),
                fromCache = true,
                sourceNote = "mock",
            )
        }

        // 2. Developer File Cache Mode
        val cacheKey = cacheStore.playlistKey(playlistId)
        if (cacheModeEnabled) {
            val cached = cacheStore.get(cacheKey)
            if (cached != null) {
                return FetchResult(
                    tracks = cached.tracks,
                    fromCache = true,
                    sourceNote = "cached",
                )
            }
        }

        if (accessToken.isNullOrBlank()) {
            throw IllegalStateException("Spotify is not connected. Sign in under Settings (or enable Offline Mock Dev Mode).")
        }

        if (priorLiveCount > 0) {
            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
        }

        val rateListener = RateLimitWaitListener { waitSec, attempt, max ->
            onRateLimit(waitSec, attempt, max)
        }

        // 3. Phase 1A snapshot_id check (1 lightweight call skips pagination when unchanged)
        val meta = apiClient.fetchPlaylistMeta(
            accessToken = accessToken,
            playlistId = playlistId,
            onRateLimitWait = rateListener,
        )
        if (!meta.snapshotId.isNullOrBlank()) {
            val snapshotHit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (snapshotHit != null) {
                return FetchResult(
                    tracks = snapshotHit.tracks,
                    fromCache = true,
                    sourceNote = "snapshot cached",
                )
            }
        }

        val paginated = apiClient.fetchAllPlaylistTracks(
            accessToken = accessToken,
            playlistId = playlistId,
            onPageProgress = onPage,
            onRateLimitWait = rateListener,
        )

        if (!meta.snapshotId.isNullOrBlank()) {
            snapshotCache.save(
                playlistId = playlistId,
                snapshotId = meta.snapshotId,
                playlistName = meta.name,
                tracks = paginated.tracks,
            )
        }

        if (cacheModeEnabled) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = meta.name,
                    tracks = paginated.tracks,
                    pagesFetched = paginated.pagesFetched,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }

        return FetchResult(
            tracks = paginated.tracks,
            fromCache = false,
            sourceNote = null,
        )
    }

    companion object {
        const val NEUTRAL_SINGLE_PLAYLIST_ELO = 1500.0

        fun computeSinglePlaylistBaseElo(
            position: Int,
            totalCount: Int,
            useNeutral1500: Boolean,
        ): Double {
            if (useNeutral1500) return NEUTRAL_SINGLE_PLAYLIST_ELO
            if (totalCount <= 1) return 1800.0
            val clamped = position.coerceIn(0, totalCount - 1)
            return 1800.0 - (clamped.toDouble() / (totalCount - 1).toDouble()) * 200.0
        }
    }
}
