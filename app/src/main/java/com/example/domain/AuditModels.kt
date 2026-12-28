package com.example.domain

import com.example.data.api.NormalizedTrack
import com.squareup.moshi.JsonClass

enum class PlaylistRole(val key: String, val displayRole: String, val ruleSummary: String) {
    TIER_1("tier1", "Tier 1", "Source tier · highest priority"),
    TIER_2("tier2", "Tier 2", "Source tier"),
    TIER_3("tier3", "Tier 3", "Source tier"),
    TIER_4("tier4", "Tier 4", "Optional source tier"),
    CUMULATIVE_12("cumulative12", "Cumulative 1-2", "Must equal Tier 1 ∪ Tier 2"),
    CUMULATIVE_13("cumulative13", "Cumulative 1-3", "Must equal Tier 1 ∪ Tier 2 ∪ Tier 3"),
    LIKED_SONGS("likedSongs", "Liked Songs", "Must contain Tier 1–4 superset"),
}

enum class PlaylistFetchStatus {
    COMPLETED_LIVE,
    COMPLETED_CACHED,
    PARTIAL,
    SKIPPED_UNCONFIGURED,
    NOT_FETCHED,
}

@JsonClass(generateAdapter = true)
data class PlaylistManifestEntry(
    val roleKey: String,
    val roleName: String,
    val displayLabel: String,
    val ruleSummary: String,
    val playlistId: String?,
    val trackCount: Int,
    val pagesFetched: Int,
    val status: PlaylistFetchStatus,
    val statusNote: String? = null,
)

@JsonClass(generateAdapter = true)
data class TierOption(
    val key: String,
    val label: String,
    val playlistId: String,
)

@JsonClass(generateAdapter = true)
data class MissingTrackDiscrepancy(
    val id: String,
    val track: NormalizedTrack,
    val sourceTiers: List<String>,
    val targetRoleKey: String,
    val targetLabel: String,
    val targetPlaylistId: String?, // null means Liked Songs
    val sourceTierOptions: List<TierOption> = emptyList(),
    val demoteTargetTier: TierOption? = null,
)

@JsonClass(generateAdapter = true)
data class ExtraTrackDiscrepancy(
    val id: String,
    val track: NormalizedTrack,
    val cumulativeRoleKey: String,
    val cumulativeLabel: String,
    val cumulativePlaylistId: String,
    val eligibleTiers: List<TierOption>,
    val existingOtherTiers: List<TierOption> = emptyList(),
) {
    /** Lowest applicable source tier for this cumulative playlist (e.g. Tier 2 for Cum 1-2, Tier 3 for Cum 1-3). */
    val defaultTargetTier: TierOption?
        get() = eligibleTiers.lastOrNull()
}

@JsonClass(generateAdapter = true)
data class DuplicateTrackDiscrepancy(
    val id: String,
    val track: NormalizedTrack,
    val tiers: List<TierOption>,
)

enum class VersionMatchReason {
    ISRC,
    LOCAL_MATCH,
    TITLE_DURATION,
}

@JsonClass(generateAdapter = true)
data class VersionDuplicateOccurrence(
    val occurrenceId: String,
    val track: NormalizedTrack,
    val tier: TierOption,
)

@JsonClass(generateAdapter = true)
data class VersionDuplicateGroup(
    val id: String,
    val reason: VersionMatchReason,
    val reasonLabel: String,
    val primaryTitle: String,
    val primaryArtist: String,
    val occurrences: List<VersionDuplicateOccurrence>,
)

@JsonClass(generateAdapter = true)
data class AuditCompleteness(
    val activeTierCount: Int = 4,
    val tier1: Boolean = false,
    val tier2: Boolean = false,
    val tier3: Boolean = false,
    val tier4Configured: Boolean = false,
    val tier4: Boolean = false,
    val cumulative12Configured: Boolean = true,
    val cumulative12: Boolean = false,
    val cumulative13Configured: Boolean = true,
    val cumulative13: Boolean = false,
    val cumulativeSkipped: Boolean = false,
    val likedSongsSkipped: Boolean = false,
    val likedSongs: Boolean = false,
) {
    val allActiveTiersComplete: Boolean
        get() = tier1 &&
            (activeTierCount < 2 || tier2) &&
            (activeTierCount < 3 || tier3) &&
            (activeTierCount < 4 || !tier4Configured || tier4)

    val isTierOnlyAudit: Boolean
        get() = cumulativeSkipped && allActiveTiersComplete

    val isFullAudit: Boolean
        get() = allActiveTiersComplete &&
            !cumulativeSkipped &&
            (!cumulative12Configured || cumulative12) &&
            (!cumulative13Configured || cumulative13) &&
            (likedSongsSkipped || likedSongs)
}

@JsonClass(generateAdapter = true)
data class AuditResult(
    val auditedAtMs: Long,
    val isPartial: Boolean,
    val completeness: AuditCompleteness,
    val completedChecks: List<String>,
    val incompletePlaylists: List<String>,
    val cachedPlaylistCount: Int,
    val livePlaylistCount: Int,
    val manifest: List<PlaylistManifestEntry>,
    val missingFromCumulative: List<MissingTrackDiscrepancy>,
    val extraInCumulative: List<ExtraTrackDiscrepancy>,
    val duplicateAcrossTiers: List<DuplicateTrackDiscrepancy>,
    val versionDuplicates: List<VersionDuplicateGroup>,
) {
    val exactDiscrepancyCount: Int
        get() = missingFromCumulative.size + extraInCumulative.size + duplicateAcrossTiers.size
}

@JsonClass(generateAdapter = true)
data class AuditSnapshot(
    val result: AuditResult? = null,
    val lastError: String? = null,
    val updatedAtMs: Long? = null,
)

data class AuditProgress(
    val currentLabel: String = "",
    val currentPage: Int = 0,
    val currentTracks: Int = 0,
    val completedPlaylists: Int = 0,
    val totalPlaylists: Int = 6,
    val rateLimitNote: String? = null,
)
