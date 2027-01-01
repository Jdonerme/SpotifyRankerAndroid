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

data class ModifierRuleApplySummary(
    val ruleName: String,
    val eloDelta: Double,
    val totalPlaylistTracks: Int,
    val updatedCount: Int,
    val skippedTier1Count: Int,
    val notInDatabaseCount: Int,
    val fromCache: Boolean,
    val sourceNote: String?,
)

data class ModifierRuleProgress(
    val ruleId: String,
    val ruleName: String,
    val message: String,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val loadedTracks: Int = 0,
    val totalTracks: Int = 0,
    val isMultiCall: Boolean = false,
    val isRateLimited: Boolean = false,
) {
    val fraction: Float?
        get() = when {
            isRateLimited -> null
            totalTracks > 0 -> (loadedTracks.toFloat() / totalTracks.toFloat()).coerceIn(0f, 1f)
            totalPages > 1 -> (currentPage.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
            else -> null
        }

    val percent: Int?
        get() = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
}

data class SingleModifierComputeResult(
    val updatedTracks: List<TrackEloEntity>,
    val totalUniquePlaylistTracks: Int,
    val skippedTier1Count: Int,
    val notInDatabaseCount: Int,
)

/**
 * Phase 1 Elo Seeding Engine:
 * - Supports Phase 1A Offline / Mock Dev Mode (0 API calls) and Room `snapshot_id` caching
 * - Respects Freeze Local DB lock when enabled in Settings
 * - Tiers 1-4 sequentially (Tier 1 linear 2000 -> 1600, T2 = 1400, T3 = 1200, T4 = 1000)
 * - Pre-calibrates seeded Tier 1 tracks with `ratingDeviation = 150.0` while keeping honest `matchCount = 0`;
 *   Tiers 2-4 initialize with `ratingDeviation = 200.0` (high uncertainty) & `matchCount = 0`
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

        val rawCleanPlaylists = playlistConfig.sanitized()
        val cleanPlaylists = if (mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(rawCleanPlaylists)
        } else {
            rawCleanPlaylists
        }
        val cleanModifiers = modifierConfig.sanitized()
        val activeTiers = tierCount.coerceIn(2, 4)

        val tierSpecs = buildList {
            add(TierSeedSpec("tier1", 1, "Tier 1 (2000 → 1600)", cleanPlaylists.tier1Id, null))
            add(TierSeedSpec("tier2", 2, "Tier 2 (1400)", cleanPlaylists.tier2Id, TIER_2_BASE_ELO))
            if (activeTiers >= 3) {
                add(TierSeedSpec("tier3", 3, "Tier 3 (1200)", cleanPlaylists.tier3Id, TIER_3_BASE_ELO))
            }
            if (activeTiers >= 4) {
                add(TierSeedSpec("tier4", 4, "Tier 4 (1000)", cleanPlaylists.tier4Id, TIER_4_BASE_ELO))
            }
        }

        val modifierSpecs = modifierRules.mapIndexed { index, rawRule ->
            val rule = rawRule.sanitized()
            val rounded = kotlin.math.round(rule.eloDelta).toInt()
            val sign = if (rounded >= 0) "+" else ""
            val suffix = if (rule.excludeTier1) ", non-T1" else ""
            val effectivePlaylistId = if (mockDevModeEnabled) {
                OfflineMockDataProvider.resolveMockModifierPlaylistId(rule.id, rule.playlistId)
            } else {
                rule.playlistId
            }
            ModifierSeedSpec(
                key = "${rule.id}_$index",
                label = "${rule.name} ($sign$rounded$suffix)",
                playlistId = effectivePlaylistId,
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
        val nonLocalDraftByMirrorKey = mutableMapOf<VersionDuplicateDetector.LocalMirrorKey, SeedTrackDraft>()
        val crossTierDuplicates = linkedMapOf<String, String>()
        var cachedCount = 0
        var liveCount = 0

        val fetchedTiers = mutableListOf<Triple<Int, TierSeedSpec, FetchResult>>()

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
            fetchedTiers.add(Triple(idx, spec, fetched))

            val uniqueCount = fetched.tracks.mapTo(mutableSetOf()) { it.id }.size
            steps[idx] = steps[idx].copy(
                status = if (fetched.fromCache) SeedStepStatus.DONE_CACHED else SeedStepStatus.DONE_LIVE,
                detail = buildString {
                    append("$uniqueCount tracks")
                    if (!fetched.sourceNote.isNullOrBlank()) append(" · ${fetched.sourceNote}")
                },
            )
            emitProgress(idx)
        }

        // Ignore local files that duplicate any non-local Spotify track across active tiers
        val nonLocalMirrorKeys = VersionDuplicateDetector.collectNonLocalMirrorKeys(
            fetchedTiers.flatMap { it.third.tracks },
        )

        for ((_, spec, fetched) in fetchedTiers) {
            val uniqueInTier = mutableListOf<NormalizedTrack>()
            val seenInTier = mutableSetOf<String>()
            for (track in fetched.tracks) {
                if (VersionDuplicateDetector.isIgnoredLocalMirror(track, nonLocalMirrorKeys)) {
                    continue
                }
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
                    computeTier1BaseElo(pos, totalInTier)
                } else {
                    spec.fixedBaseElo ?: TIER_4_BASE_ELO
                }

                val draft = SeedTrackDraft(
                    track = track,
                    currentTier = spec.tierNumber,
                    tier1Position = if (spec.tierNumber == 1) pos else null,
                    baseElo = baseElo,
                )
                draftsById[track.id] = draft
                track.linkedFromId?.let { linkedIdToCanonical[it] = track.id }
                if (!VersionDuplicateDetector.isLocalTrack(track)) {
                    for (key in VersionDuplicateDetector.buildLocalMirrorKeys(track)) {
                        nonLocalDraftByMirrorKey.putIfAbsent(key, draft)
                    }
                }
            }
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
                val appliedCanonicalIds = mutableSetOf<String>()
                var appliedHere = 0
                var skippedHere = 0

                for (track in fetched.tracks) {
                    if (!seenModifierIds.add(track.id)) continue
                    val target = draftsById[track.id]
                        ?: track.linkedFromId?.let { draftsById[it] }
                        ?: linkedIdToCanonical[track.id]?.let { draftsById[it] }
                        ?: if (VersionDuplicateDetector.isLocalTrack(track)) {
                            VersionDuplicateDetector.buildLocalMirrorKeys(track)
                                .firstNotNullOfOrNull { nonLocalDraftByMirrorKey[it] }
                        } else {
                            null
                        }

                    if (target == null) {
                        skippedHere += 1
                        continue
                    }
                    if (!appliedCanonicalIds.add(target.track.id)) continue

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
            val (initialRd, initialMatchCount) = initialMaturityForTier(draft.currentTier)
            TrackEloEntity(
                trackId = draft.track.id,
                uri = draft.track.uri,
                title = draft.track.name,
                artist = draft.track.artists,
                albumArtUrl = draft.track.albumImageUrl,
                albumName = draft.track.albumName.takeIf { it.isNotBlank() },
                albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(draft.track).takeIf { it.isNotBlank() },
                albumId = draft.track.albumId ?: prior?.albumId,
                albumTotalTracks = draft.track.albumTotalTracks ?: prior?.albumTotalTracks,
                isrc = draft.track.isrc?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: prior?.isrc,
                albumType = draft.track.albumType.trim().takeIf { it.isNotEmpty() } ?: prior?.albumType,
                durationMs = draft.track.durationMs?.takeIf { it > 0L } ?: prior?.durationMs,
                resolvedAlbumId = prior?.resolvedAlbumId,
                resolvedAlbumName = prior?.resolvedAlbumName,
                resolvedAlbumArtist = prior?.resolvedAlbumArtist,
                resolvedAlbumTotalTracks = prior?.resolvedAlbumTotalTracks,
                resolvedAlbumArtUrl = prior?.resolvedAlbumArtUrl,
                albumUpgradeCheckedAt = prior?.albumUpgradeCheckedAt,
                artistNamesSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(draft.track),
                ),
                currentTier = draft.currentTier,
                tier1Position = draft.tier1Position,
                elo = finalElo,
                ratingDeviation = initialRd,
                baseElo = draft.baseElo,
                modifierDelta = draft.modifierDelta,
                matchCount = initialMatchCount,
                playCount = prior?.playCount ?: 0,
                lastPlayedAt = prior?.lastPlayedAt,
                updatedAt = now,
                genresSerialized = prior?.genresSerialized,
                genresManualOverride = prior?.genresManualOverride ?: false,
                genreEnrichedAt = prior?.genreEnrichedAt,
                releaseYear = draft.track.releaseYear ?: prior?.releaseYear,
                peakElo = finalElo,
                peakEloAt = now,
                songwritersSerialized = prior?.songwritersSerialized,
                producersSerialized = prior?.producersSerialized,
                creditsEnrichedAt = prior?.creditsEnrichedAt,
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
            "Single Playlist (Order 2000 → 1600)"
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

        val nonLocalMirrorKeys = VersionDuplicateDetector.collectNonLocalMirrorKeys(fetched.tracks)
        val uniqueTracks = mutableListOf<NormalizedTrack>()
        val seenIds = mutableSetOf<String>()
        for (track in fetched.tracks) {
            if (VersionDuplicateDetector.isIgnoredLocalMirror(track, nonLocalMirrorKeys)) {
                continue
            }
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
            val initialRd = if (useNeutral) TrackEloEntity.DEFAULT_RATING_DEVIATION else TIER_1_SEEDED_RD
            val initialMatches = if (useNeutral) 0 else TIER_1_SEEDED_MATCH_COUNT
            TrackEloEntity(
                trackId = track.id,
                uri = track.uri,
                title = track.name,
                artist = track.artists,
                albumArtUrl = track.albumImageUrl,
                albumName = track.albumName.takeIf { it.isNotBlank() },
                albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() },
                albumId = track.albumId ?: prior?.albumId,
                albumTotalTracks = track.albumTotalTracks ?: prior?.albumTotalTracks,
                isrc = track.isrc?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: prior?.isrc,
                albumType = track.albumType.trim().takeIf { it.isNotEmpty() } ?: prior?.albumType,
                durationMs = track.durationMs?.takeIf { it > 0L } ?: prior?.durationMs,
                resolvedAlbumId = prior?.resolvedAlbumId,
                resolvedAlbumName = prior?.resolvedAlbumName,
                resolvedAlbumArtist = prior?.resolvedAlbumArtist,
                resolvedAlbumTotalTracks = prior?.resolvedAlbumTotalTracks,
                resolvedAlbumArtUrl = prior?.resolvedAlbumArtUrl,
                albumUpgradeCheckedAt = prior?.albumUpgradeCheckedAt,
                artistNamesSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(track),
                ),
                currentTier = 1,
                tier1Position = pos,
                elo = baseElo,
                ratingDeviation = initialRd,
                baseElo = baseElo,
                modifierDelta = 0.0,
                matchCount = initialMatches,
                playCount = prior?.playCount ?: 0,
                lastPlayedAt = prior?.lastPlayedAt,
                updatedAt = now,
                genresSerialized = prior?.genresSerialized,
                genresManualOverride = prior?.genresManualOverride ?: false,
                genreEnrichedAt = prior?.genreEnrichedAt,
                releaseYear = track.releaseYear ?: prior?.releaseYear,
                peakElo = baseElo,
                peakEloAt = now,
                songwritersSerialized = prior?.songwritersSerialized,
                producersSerialized = prior?.producersSerialized,
                creditsEnrichedAt = prior?.creditsEnrichedAt,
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
        onPageTotal: (suspend (page: Int, loaded: Int, totalTracks: Int?, totalPages: Int?) -> Unit)? = null,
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
        val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
        if (!meta.snapshotId.isNullOrBlank()) {
            val snapshotHit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (snapshotHit != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = playlistId,
                    snapshotHit = snapshotHit,
                    resolvedName = meta.name ?: snapshotHit.playlistName,
                    forcePopulateCacheStore = cacheModeEnabled,
                )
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
            onPageTotal = onPageTotal,
            onRateLimitWait = rateListener,
        )

        cacheCoordinator.recordRemotePlaylistFetched(
            playlistId = playlistId,
            snapshotId = meta.snapshotId,
            playlistName = meta.name,
            tracks = paginated.tracks,
            pagesFetched = paginated.pagesFetched,
            forcePopulateCacheStore = cacheModeEnabled,
        )

        return FetchResult(
            tracks = paginated.tracks,
            fromCache = false,
            sourceNote = null,
        )
    }

    /**
     * Fetches a single Elo modifier rule's playlist and applies its Elo adjustment directly to all
     * matching songs already in the local Room database — without re-seeding globally or resetting
     * match history, RD, or play counts.
     */
    suspend fun applySingleModifierRule(
        accessToken: String?,
        rule: com.example.data.store.EloModifierRule,
        playlistConfig: PlaylistConfig,
        modifierConfig: ModifierPlaylistConfig = ModifierPlaylistConfig(),
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean = false,
        freezeLocalDb: Boolean = false,
        onProgress: (suspend (ModifierRuleProgress) -> Unit)? = null,
    ): ModifierRuleApplySummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Turn off \"Freeze Local Room DB\" to apply modifier rules.",
            )
        }

        val cleanRule = rule.sanitized()
        val effectivePlaylistId = if (mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockModifierPlaylistId(cleanRule.id, cleanRule.playlistId)
        } else {
            cleanRule.playlistId
        }
        if (effectivePlaylistId.isBlank()) {
            throw IllegalStateException("This modifier rule has no Spotify playlist ID configured.")
        }

        val existingTracks = rankerDao.getAllTracksOnce()
        if (existingTracks.isEmpty()) {
            throw IllegalStateException("Your Elo database is empty. Seed your database before triggering a modifier rule.")
        }

        onProgress?.invoke(
            ModifierRuleProgress(
                ruleId = cleanRule.id,
                ruleName = cleanRule.name,
                message = "Checking playlist…",
                isMultiCall = false,
            ),
        )

        var sawMultiCall = false
        var lastPage = 0
        var lastTotalPages = 0
        var lastLoaded = 0
        var lastTotalTracks = 0

        val fetched = fetchPlaylistTracks(
            accessToken = accessToken,
            playlistId = effectivePlaylistId,
            playlistConfig = playlistConfig.sanitized(),
            modifierConfig = modifierConfig.sanitized(),
            cacheModeEnabled = cacheModeEnabled,
            mockDevModeEnabled = mockDevModeEnabled,
            priorLiveCount = 0,
            onPage = { _, _ -> },
            onPageTotal = { page, loaded, totalTracks, totalPages ->
                val resolvedTotalPages = (totalPages ?: page).coerceAtLeast(page)
                val resolvedTotalTracks = (totalTracks ?: 0).coerceAtLeast(0)
                val isMulti = resolvedTotalPages > 1 || page > 1
                if (isMulti) sawMultiCall = true
                lastPage = page
                lastTotalPages = resolvedTotalPages
                lastLoaded = loaded
                lastTotalTracks = resolvedTotalTracks

                val label = when {
                    resolvedTotalPages > 1 && resolvedTotalTracks > 0 ->
                        "Page $page/$resolvedTotalPages · $loaded/$resolvedTotalTracks tracks"
                    resolvedTotalPages > 1 ->
                        "Page $page/$resolvedTotalPages · $loaded tracks"
                    page > 1 ->
                        "Page $page · $loaded tracks"
                    else ->
                        "Loaded $loaded tracks"
                }
                onProgress?.invoke(
                    ModifierRuleProgress(
                        ruleId = cleanRule.id,
                        ruleName = cleanRule.name,
                        message = label,
                        currentPage = page,
                        totalPages = resolvedTotalPages,
                        loadedTracks = loaded,
                        totalTracks = resolvedTotalTracks,
                        isMultiCall = sawMultiCall,
                        isRateLimited = false,
                    ),
                )
            },
            onRateLimit = { waitSec, attempt, max ->
                sawMultiCall = true
                onProgress?.invoke(
                    ModifierRuleProgress(
                        ruleId = cleanRule.id,
                        ruleName = cleanRule.name,
                        message = "Rate limited · waiting ${waitSec}s (retry $attempt/$max)…",
                        currentPage = lastPage,
                        totalPages = lastTotalPages,
                        loadedTracks = lastLoaded,
                        totalTracks = lastTotalTracks,
                        isMultiCall = true,
                        isRateLimited = true,
                    ),
                )
            },
        )

        val now = System.currentTimeMillis()
        val computed = computeSingleModifierUpdates(
            rule = cleanRule,
            playlistTracks = fetched.tracks,
            existingTracks = existingTracks,
            nowMs = now,
        )

        if (computed.updatedTracks.isNotEmpty()) {
            if (sawMultiCall) {
                val songWord = if (computed.updatedTracks.size == 1) "song" else "songs"
                onProgress?.invoke(
                    ModifierRuleProgress(
                        ruleId = cleanRule.id,
                        ruleName = cleanRule.name,
                        message = "Saving ${computed.updatedTracks.size} $songWord…",
                        currentPage = lastTotalPages.coerceAtLeast(1),
                        totalPages = lastTotalPages.coerceAtLeast(1),
                        loadedTracks = lastTotalTracks.coerceAtLeast(lastLoaded),
                        totalTracks = lastTotalTracks.coerceAtLeast(lastLoaded),
                        isMultiCall = true,
                        isRateLimited = false,
                    ),
                )
            }
            for (chunk in computed.updatedTracks.chunked(500)) {
                rankerDao.upsertTracks(chunk)
            }
        }

        return ModifierRuleApplySummary(
            ruleName = cleanRule.name,
            eloDelta = cleanRule.eloDelta,
            totalPlaylistTracks = computed.totalUniquePlaylistTracks,
            updatedCount = computed.updatedTracks.size,
            skippedTier1Count = computed.skippedTier1Count,
            notInDatabaseCount = computed.notInDatabaseCount,
            fromCache = fetched.fromCache,
            sourceNote = fetched.sourceNote,
        )
    }

    companion object {
        const val TIER_1_TOP_ELO = 2000.0
        const val TIER_1_BOTTOM_ELO = 1600.0
        const val TIER_1_SPREAD_ELO = TIER_1_TOP_ELO - TIER_1_BOTTOM_ELO
        const val TIER_1_SEEDED_MATCH_COUNT = 0
        const val TIER_1_SEEDED_RD = 150.0

        const val TIER_2_BASE_ELO = 1400.0
        const val TIER_3_BASE_ELO = 1200.0
        const val TIER_4_BASE_ELO = 1000.0

        const val NEUTRAL_SINGLE_PLAYLIST_ELO = 1500.0

        fun computeTier1BaseElo(position: Int, totalCount: Int): Double {
            if (totalCount <= 1) return TIER_1_TOP_ELO
            val clamped = position.coerceIn(0, totalCount - 1)
            return TIER_1_TOP_ELO - (clamped.toDouble() / (totalCount - 1).toDouble()) * TIER_1_SPREAD_ELO
        }

        /**
         * Returns `(ratingDeviation, matchCount)` for a freshly seeded track in [tierNumber].
         * Seeded Tier 1 tracks start partially calibrated (`RD = 150`, `matchCount = 0`)
         * so they settle into `K = 18` faster than Tiers 2–4 (`RD = 200`) while still allowing
         * early streaks to climb briskly.
         */
        fun initialMaturityForTier(tierNumber: Int): Pair<Double, Int> =
            if (tierNumber == 1) {
                TIER_1_SEEDED_RD to TIER_1_SEEDED_MATCH_COUNT
            } else {
                TrackEloEntity.DEFAULT_RATING_DEVIATION to 0
            }

        fun computeSinglePlaylistBaseElo(
            position: Int,
            totalCount: Int,
            useNeutral1500: Boolean,
        ): Double {
            if (useNeutral1500) return NEUTRAL_SINGLE_PLAYLIST_ELO
            return computeTier1BaseElo(position, totalCount)
        }

        /**
         * Pure helper that computes updated [TrackEloEntity] rows when triggering a single
         * modifier rule on demand, preserving all match counts, RD, and play history.
         */
        fun computeSingleModifierUpdates(
            rule: com.example.data.store.EloModifierRule,
            playlistTracks: List<NormalizedTrack>,
            existingTracks: List<TrackEloEntity>,
            nowMs: Long = System.currentTimeMillis(),
        ): SingleModifierComputeResult {
            val cleanRule = rule.sanitized()
            val existingById = existingTracks.associateBy { it.trackId }
            val existingByUri = existingTracks.associateBy { it.uri }
            val nonLocalByMirrorKey = HashMap<VersionDuplicateDetector.LocalMirrorKey, TrackEloEntity>()
            for (entity in existingTracks) {
                if (!VersionDuplicateDetector.isLocalTrack(entity)) {
                    for (key in VersionDuplicateDetector.buildLocalMirrorKeys(entity)) {
                        nonLocalByMirrorKey.putIfAbsent(key, entity)
                    }
                }
            }

            val seenPlaylistIds = mutableSetOf<String>()
            val appliedTrackIds = mutableSetOf<String>()
            val updatedTracks = mutableListOf<TrackEloEntity>()
            var skippedTier1Count = 0
            var notInDatabaseCount = 0

            for (track in playlistTracks) {
                if (!seenPlaylistIds.add(track.id)) continue
                val existing = existingById[track.id]
                    ?: track.linkedFromId?.let { existingById[it] }
                    ?: existingByUri[track.uri]
                    ?: if (VersionDuplicateDetector.isLocalTrack(track)) {
                        VersionDuplicateDetector.buildLocalMirrorKeys(track)
                            .firstNotNullOfOrNull { nonLocalByMirrorKey[it] }
                    } else {
                        null
                    }

                if (existing == null) {
                    notInDatabaseCount += 1
                    continue
                }
                if (!appliedTrackIds.add(existing.trackId)) continue

                if (cleanRule.excludeTier1 && existing.currentTier == 1) {
                    skippedTier1Count += 1
                    continue
                }

                updatedTracks.add(
                    existing.copy(
                        elo = existing.elo + cleanRule.eloDelta,
                        modifierDelta = existing.modifierDelta + cleanRule.eloDelta,
                        updatedAt = nowMs,
                    ),
                )
            }

            return SingleModifierComputeResult(
                updatedTracks = updatedTracks,
                totalUniquePlaylistTracks = seenPlaylistIds.size,
                skippedTier1Count = skippedTier1Count,
                notInDatabaseCount = notInDatabaseCount,
            )
        }
    }
}
