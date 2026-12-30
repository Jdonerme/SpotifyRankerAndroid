package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.PlaylistCacheCoordinator

/**
 * Target playlist removal computed by [AuditDuplicateRemovalPlanner].
 * [tracksToRemove] holds the exact track object(s) matched inside that playlist (preserving
 * any relinked / `linked_from` URI that differs from the primary track URI).
 */
data class PlannedPlaylistRemoval(
    val playlistId: String,
    val playlistLabel: String,
    val tracksToRemove: List<NormalizedTrack>,
)

/**
 * Plans complete, audit-consistent multi-playlist removals whenever the user resolves a
 * Duplicate Across Tiers, Version Duplicate, or tier removal/downgrade in the Audit tab.
 *
 * Prevents removed tracks from remaining stranded in Cumulative 1–2, Cumulative 1–3, or
 * secondary playlists (Modifiers, Discovery Gap, Effective Rotation, Favorite Albums/Artists)
 * and causing the very next Audit to fail with Extra Track discrepancies.
 */
object AuditDuplicateRemovalPlanner {

    private val CUMULATIVE_12_TIERS = setOf("tier1", "tier2")
    private val CUMULATIVE_13_TIERS = setOf("tier1", "tier2", "tier3")

    /**
     * Plans removal of an exact duplicate [track] from [removedTier] while keeping it in
     * [remainingTiers].
     *
     * - Always removes from [removedTier].
     * - Removes from Cumulative 1–2 if no remaining tier is Tier 1 or Tier 2.
     * - Removes from Cumulative 1–3 if no remaining tier is Tier 1, Tier 2, or Tier 3.
     * - If [remainingTiers] is empty (no tier copies left), removes from all other configured
     *   app playlists where the track is found.
     */
    fun planExactDuplicateRemoval(
        track: NormalizedTrack,
        removedTier: TierOption,
        remainingTiers: List<TierOption>,
        settings: AppSettings,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ): List<PlannedPlaylistRemoval> {
        return planTierRemovalWithCleanup(
            track = track,
            removedTiers = listOf(removedTier),
            remainingTierKeys = remainingTiers.map { it.key }.toSet(),
            settings = settings,
            tracksByPlaylistId = tracksByPlaylistId,
        )
    }

    /**
     * Plans removal of a [VersionDuplicateOccurrence] (e.g., an unwanted Single or Remaster
     * version while the preferred Album version remains in a tier).
     *
     * - If the removed track's identity still exists in another occurrence of [group], cleans
     *   up only the Cumulative playlists no longer required by those remaining same-track tiers.
     * - Otherwise (the standard case where this specific track version is leaving all tiers),
     *   removes it from its tier, both Cumulative playlists, AND every other configured app
     *   playlist (other tiers, Modifiers, Discovery Gap, Effective Rotation, Favorite Albums,
     *   Favorite Artists) where it is present.
     */
    fun planVersionDuplicateRemoval(
        group: VersionDuplicateGroup,
        removedOccurrence: VersionDuplicateOccurrence,
        settings: AppSettings,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ): List<PlannedPlaylistRemoval> {
        val targetKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(removedOccurrence.track))
        val remainingSameTrackTiers = group.occurrences
            .filter { occ ->
                occ.occurrenceId != removedOccurrence.occurrenceId &&
                    PlaylistCacheCoordinator.matchesAnyIdentityKey(occ.track, targetKeys)
            }
            .map { it.tier }

        return planTierRemovalWithCleanup(
            track = removedOccurrence.track,
            removedTiers = listOf(removedOccurrence.tier),
            remainingTierKeys = remainingSameTrackTiers.map { it.key }.toSet(),
            settings = settings,
            tracksByPlaylistId = tracksByPlaylistId,
        )
    }

    /**
     * Plans cleanup when removing [track] from one or more [removedTiers] (such as
     * "Remove from source tier" on a Missing discrepancy), checking remaining tier presence
     * in [tracksByPlaylistId].
     */
    fun planSourceTiersRemoval(
        track: NormalizedTrack,
        removedTiers: List<TierOption>,
        settings: AppSettings,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ): List<PlannedPlaylistRemoval> {
        val removedTierKeys = removedTiers.map { it.key }.toSet()
        val effectiveConfig = resolveEffectivePlaylistConfig(settings)
        val targetKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(track))

        val remainingTierKeys = buildSet {
            val tierPairs = listOf(
                "tier1" to effectiveConfig.tier1Id,
                "tier2" to if (settings.tierCount >= 2) effectiveConfig.tier2Id else "",
                "tier3" to if (settings.tierCount >= 3) effectiveConfig.tier3Id else "",
                "tier4" to if (settings.tierCount >= 4) effectiveConfig.tier4Id else "",
            )
            for ((key, pid) in tierPairs) {
                if (key in removedTierKeys || pid.isBlank()) continue
                val tracks = tracksByPlaylistId[pid] ?: continue
                if (tracks.any { PlaylistCacheCoordinator.matchesAnyIdentityKey(it, targetKeys) }) {
                    add(key)
                }
            }
        }

        return planTierRemovalWithCleanup(
            track = track,
            removedTiers = removedTiers,
            remainingTierKeys = remainingTierKeys,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylistId,
        )
    }

    /**
     * Plans Cumulative cleanup when moving [track] from [removedTiers] into [targetTier].
     * For example, moving a song from Tier 1 to Tier 3 should also remove it from Cumulative 1–2;
     * moving it to Tier 4 should remove it from both Cumulative 1–2 and Cumulative 1–3.
     */
    fun planCumulativeCleanupForTierMove(
        track: NormalizedTrack,
        removedTiers: List<TierOption>,
        targetTier: TierOption,
        settings: AppSettings,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ): List<PlannedPlaylistRemoval> {
        val clean = resolveEffectivePlaylistConfig(settings)
        val targetKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(track))
        val removedTierKeys = removedTiers.map { it.key }.toSet()
        val remainingTierKeys = setOf(targetTier.key)

        val result = mutableListOf<PlannedPlaylistRemoval>()
        val plannedIds = mutableSetOf<String>()
        maybeAddCumulativeRemoval(
            result = result,
            alreadyPlannedIds = plannedIds,
            cumulativeId = if (settings.tierCount >= 2) clean.cumulative12Id else "",
            cumulativeLabel = PlaylistRole.CUMULATIVE_12.displayRole,
            requiredTierKeys = CUMULATIVE_12_TIERS,
            removedTierKeys = removedTierKeys,
            remainingTierKeys = remainingTierKeys,
            fallbackTrack = track,
            targetKeys = targetKeys,
            tracksByPlaylistId = tracksByPlaylistId,
        )
        maybeAddCumulativeRemoval(
            result = result,
            alreadyPlannedIds = plannedIds,
            cumulativeId = if (settings.tierCount >= 3) clean.cumulative13Id else "",
            cumulativeLabel = PlaylistRole.CUMULATIVE_13.displayRole,
            requiredTierKeys = CUMULATIVE_13_TIERS,
            removedTierKeys = removedTierKeys,
            remainingTierKeys = remainingTierKeys,
            fallbackTrack = track,
            targetKeys = targetKeys,
            tracksByPlaylistId = tracksByPlaylistId,
        )
        return result
    }

    private fun planTierRemovalWithCleanup(
        track: NormalizedTrack,
        removedTiers: List<TierOption>,
        remainingTierKeys: Set<String>,
        settings: AppSettings,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ): List<PlannedPlaylistRemoval> {
        val clean = resolveEffectivePlaylistConfig(settings)
        val targetKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(track))
        val removedTierKeys = removedTiers.map { it.key }.toSet()

        val result = mutableListOf<PlannedPlaylistRemoval>()
        val plannedIds = mutableSetOf<String>()

        // 1. Always remove from the explicitly selected tier playlist(s)
        for (tier in removedTiers) {
            val pid = tier.playlistId.trim()
            if (pid.isBlank() || !plannedIds.add(pid)) continue
            val matched = findMatchedTracks(tracksByPlaylistId[pid], targetKeys)
            result.add(
                PlannedPlaylistRemoval(
                    playlistId = pid,
                    playlistLabel = tier.label,
                    tracksToRemove = matched.ifEmpty { listOf(track) },
                ),
            )
        }

        // 2. Clean up Cumulative 1–2 and Cumulative 1–3 when remaining tiers no longer qualify
        if (!settings.isSinglePlaylistMode) {
            maybeAddCumulativeRemoval(
                result = result,
                alreadyPlannedIds = plannedIds,
                cumulativeId = if (settings.tierCount >= 2) clean.cumulative12Id else "",
                cumulativeLabel = PlaylistRole.CUMULATIVE_12.displayRole,
                requiredTierKeys = CUMULATIVE_12_TIERS,
                removedTierKeys = removedTierKeys,
                remainingTierKeys = remainingTierKeys,
                fallbackTrack = track,
                targetKeys = targetKeys,
                tracksByPlaylistId = tracksByPlaylistId,
            )
            maybeAddCumulativeRemoval(
                result = result,
                alreadyPlannedIds = plannedIds,
                cumulativeId = if (settings.tierCount >= 3) clean.cumulative13Id else "",
                cumulativeLabel = PlaylistRole.CUMULATIVE_13.displayRole,
                requiredTierKeys = CUMULATIVE_13_TIERS,
                removedTierKeys = removedTierKeys,
                remainingTierKeys = remainingTierKeys,
                fallbackTrack = track,
                targetKeys = targetKeys,
                tracksByPlaylistId = tracksByPlaylistId,
            )
        }

        // 3. When this specific track ID is leaving ALL tiers, clean it from every other
        //    configured app playlist where it appears (other tiers, Modifiers, Discovery Gap,
        //    Effective Rotation, Favorite Albums, Favorite Artists).
        if (remainingTierKeys.isEmpty()) {
            val configuredPlaylists = collectConfiguredAppPlaylistsForCleanup(settings)
            for ((pid, label) in configuredPlaylists) {
                if (pid.isBlank() || pid in plannedIds) continue
                val cachedTracks = tracksByPlaylistId[pid] ?: continue
                val matched = findMatchedTracks(cachedTracks, targetKeys)
                if (matched.isNotEmpty() && plannedIds.add(pid)) {
                    result.add(
                        PlannedPlaylistRemoval(
                            playlistId = pid,
                            playlistLabel = label,
                            tracksToRemove = matched,
                        ),
                    )
                }
            }
        }

        return result
    }

    private fun maybeAddCumulativeRemoval(
        result: MutableList<PlannedPlaylistRemoval>,
        alreadyPlannedIds: MutableSet<String>,
        cumulativeId: String,
        cumulativeLabel: String,
        requiredTierKeys: Set<String>,
        removedTierKeys: Set<String>,
        remainingTierKeys: Set<String>,
        fallbackTrack: NormalizedTrack,
        targetKeys: Set<String>,
        tracksByPlaylistId: Map<String, List<NormalizedTrack>>,
    ) {
        val pid = cumulativeId.trim()
        if (pid.isBlank() || pid in alreadyPlannedIds) return
        val stillBelongsInCumulative = remainingTierKeys.any { it in requiredTierKeys }
        if (stillBelongsInCumulative) return

        val knownTracks = tracksByPlaylistId[pid]
        if (knownTracks != null) {
            val matched = findMatchedTracks(knownTracks, targetKeys)
            if (matched.isNotEmpty() && alreadyPlannedIds.add(pid)) {
                result.add(
                    PlannedPlaylistRemoval(
                        playlistId = pid,
                        playlistLabel = cumulativeLabel,
                        tracksToRemove = matched,
                    ),
                )
            }
        } else if (removedTierKeys.any { it in requiredTierKeys }) {
            // Cumulative wasn't cached locally (e.g., after a Tiers-Only audit), but the removed
            // tier fed into this cumulative — include it defensively so next Full Audit passes.
            if (alreadyPlannedIds.add(pid)) {
                result.add(
                    PlannedPlaylistRemoval(
                        playlistId = pid,
                        playlistLabel = cumulativeLabel,
                        tracksToRemove = listOf(fallbackTrack),
                    ),
                )
            }
        }
    }

    private fun findMatchedTracks(
        playlistTracks: List<NormalizedTrack>?,
        targetKeys: Set<String>,
    ): List<NormalizedTrack> {
        if (playlistTracks.isNullOrEmpty()) return emptyList()
        return playlistTracks
            .filter { PlaylistCacheCoordinator.matchesAnyIdentityKey(it, targetKeys) }
            .distinctBy { StagedAuditCommitEngine.trackIdentityKey(it) }
    }

    fun resolveEffectivePlaylistConfig(settings: AppSettings) =
        if (settings.mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(settings.playlistConfig.sanitized())
        } else {
            settings.playlistConfig.sanitized()
        }

    fun collectConfiguredAppPlaylistsForCleanup(settings: AppSettings): List<Pair<String, String>> {
        if (!settings.mockDevModeEnabled) {
            return AlbumSwapPlanner.collectConfiguredAppPlaylists(settings)
        }
        val mockResolved = OfflineMockDataProvider.resolveMockPlaylistConfig(settings.playlistConfig.sanitized())
        val effectiveSettings = settings.copy(playlistConfig = mockResolved)
        return AlbumSwapPlanner.collectConfiguredAppPlaylists(effectiveSettings)
    }
}
