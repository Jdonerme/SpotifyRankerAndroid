package com.example.data.store

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class PlaylistConfig(
    val tier1Id: String = DEFAULT_TIER_1_ID,
    val tier2Id: String = DEFAULT_TIER_2_ID,
    val tier3Id: String = DEFAULT_TIER_3_ID,
    val tier4Id: String = DEFAULT_TIER_4_ID,
    val cumulative12Id: String = DEFAULT_CUMULATIVE_12_ID,
    val cumulative13Id: String = DEFAULT_CUMULATIVE_13_ID,
) {
    fun sanitized(): PlaylistConfig = copy(
        tier1Id = sanitizePlaylistId(tier1Id),
        tier2Id = sanitizePlaylistId(tier2Id),
        tier3Id = sanitizePlaylistId(tier3Id),
        tier4Id = sanitizePlaylistId(tier4Id),
        cumulative12Id = sanitizePlaylistId(cumulative12Id),
        cumulative13Id = sanitizePlaylistId(cumulative13Id),
    )

    companion object {
        const val DEFAULT_TIER_1_ID = "3OuY5SBIb6QQUTUPE38rVw"
        const val DEFAULT_TIER_2_ID = "3snlbMRwf8QgHFyAhypHFb"
        const val DEFAULT_TIER_3_ID = "0eFhsfXXkBEprT6I8wsN9Q"
        const val DEFAULT_TIER_4_ID = ""
        const val DEFAULT_CUMULATIVE_12_ID = "1Rz7T2I45c2BsWPtgwOgXU"
        const val DEFAULT_CUMULATIVE_13_ID = "26qkIrdsW11IJinhck996S"
    }
}

/**
 * Generalized, user-configurable Elo seeding modifier rule.
 * Any number of playlists can add or subtract initial Elo during seeding, with an optional
 * guard to skip Tier 1 songs.
 */
@JsonClass(generateAdapter = true)
data class EloModifierRule(
    val id: String,
    val name: String,
    val playlistId: String,
    val eloDelta: Double,
    val excludeTier1: Boolean = false,
) {
    fun sanitized(): EloModifierRule = copy(
        id = id.trim().ifEmpty { "mod_${System.nanoTime()}" },
        name = name.trim().ifEmpty { "Modifier Playlist" },
        playlistId = sanitizePlaylistId(playlistId),
        eloDelta = eloDelta.coerceIn(-500.0, 500.0),
    )

    companion object {
        fun sortByEloDelta(rules: List<EloModifierRule>): List<EloModifierRule> =
            rules.sortedWith(
                compareByDescending<EloModifierRule> { it.eloDelta }
                    .thenBy { it.name.lowercase(java.util.Locale.US) }
                    .thenBy { it.id },
            )

        fun defaultRules(legacy: ModifierPlaylistConfig = ModifierPlaylistConfig()): List<EloModifierRule> {
            val clean = legacy.sanitized()
            return sortByEloDelta(
                listOf(
                    EloModifierRule(
                        id = "promote",
                        name = "Promote?",
                        playlistId = clean.promoteId,
                        eloDelta = 75.0,
                        excludeTier1 = false,
                    ),
                    EloModifierRule(
                        id = "rank_todo",
                        name = "rank todo",
                        playlistId = clean.rankTodoId,
                        eloDelta = 50.0,
                        excludeTier1 = true,
                    ),
                    EloModifierRule(
                        id = "historic_favorites",
                        name = "Historic Favorites",
                        playlistId = clean.historicFavoritesId,
                        eloDelta = 40.0,
                        excludeTier1 = true,
                    ),
                    EloModifierRule(
                        id = "listen_more",
                        name = "Songs to Listen to More",
                        playlistId = clean.listenMoreId,
                        eloDelta = 40.0,
                        excludeTier1 = false,
                    ),
                    EloModifierRule(
                        id = "demote",
                        name = "Demote?",
                        playlistId = clean.demoteId,
                        eloDelta = -75.0,
                        excludeTier1 = false,
                    ),
                ),
            )
        }
    }
}

@JsonClass(generateAdapter = true)
data class ModifierPlaylistConfig(
    val promoteId: String = DEFAULT_PROMOTE_ID,
    val rankTodoId: String = DEFAULT_RANK_TODO_ID,
    val historicFavoritesId: String = DEFAULT_HISTORIC_FAVORITES_ID,
    val listenMoreId: String = DEFAULT_LISTEN_MORE_ID,
    val demoteId: String = DEFAULT_DEMOTE_ID,
) {
    fun sanitized(): ModifierPlaylistConfig = copy(
        promoteId = sanitizePlaylistId(promoteId),
        rankTodoId = sanitizePlaylistId(rankTodoId),
        historicFavoritesId = sanitizePlaylistId(historicFavoritesId),
        listenMoreId = sanitizePlaylistId(listenMoreId),
        demoteId = sanitizePlaylistId(demoteId),
    )

    companion object {
        const val DEFAULT_PROMOTE_ID = "5HtJMjWoRFFidKAV1Pae3v"
        const val DEFAULT_RANK_TODO_ID = "5eCVSJIrnIaH2IoaEHDf1w"
        const val DEFAULT_HISTORIC_FAVORITES_ID = "4hzcjVX5SKitewE9BFtVQ3"
        const val DEFAULT_LISTEN_MORE_ID = "4V7UtXvswVZ1MIrgZejAkk"
        const val DEFAULT_DEMOTE_ID = "3u4sAe45gV96WFOvZXPeSv"
    }
}

@JsonClass(generateAdapter = true)
data class Phase3TuningConfig(
    val momentumWeightW1: Double = 15.0,
    val overplayWeightW2: Double = 0.0,
    val rediscoveryBoostWeight: Double = 0.0,
    val overplayLossShieldPct: Double = 50.0,
    val overplayThresholdPlays: Int = 5,
    val earFatigueWindowDays: Int = DEFAULT_EAR_FATIGUE_WINDOW_DAYS,
    val recentBoostWindowDays: Int = DEFAULT_RECENT_BOOST_WINDOW_DAYS,
    val timeDecayRatio: Double = DEFAULT_TIME_DECAY_RATIO,
    val boostCurveType: String = BOOST_CURVE_LOGARITHMIC,
    val tier1Boundary: Double = 1600.0,
    val tier2Boundary: Double = 1400.0,
    val tier3Boundary: Double = 1200.0,
    val hysteresisBufferElo: Double = 30.0,
    val minMatchesForTierMove: Int = 5,
) {
    companion object {
        const val DEFAULT_EAR_FATIGUE_WINDOW_DAYS = 60
        const val DEFAULT_RECENT_BOOST_WINDOW_DAYS = 180
        const val DEFAULT_TIME_DECAY_RATIO = 5.0
        const val MIN_TIME_DECAY_RATIO = 1.0
        const val MAX_TIME_DECAY_RATIO = 50.0

        const val BOOST_CURVE_LOGARITHMIC = "LOG"
        const val BOOST_CURVE_SQRT = "SQRT"
        const val BOOST_CURVE_LINEAR = "LINEAR"

        fun normalizeBoostCurve(raw: String?): String = when (raw?.uppercase()) {
            BOOST_CURVE_SQRT -> BOOST_CURVE_SQRT
            BOOST_CURVE_LINEAR -> BOOST_CURVE_LINEAR
            else -> BOOST_CURVE_LOGARITHMIC
        }

        fun normalizeTimeDecayRatio(raw: Double?): Double {
            if (raw == null || raw.isNaN() || raw.isInfinite()) return DEFAULT_TIME_DECAY_RATIO
            return raw.coerceIn(MIN_TIME_DECAY_RATIO, MAX_TIME_DECAY_RATIO)
        }
    }
}

@JsonClass(generateAdapter = true)
data class ListenMoreConfig(
    val targetPlaylistId: String = DEFAULT_TARGET_PLAYLIST_ID,
    val targetQueueSize: Int = DEFAULT_TARGET_QUEUE_SIZE,
    val minEloThreshold: Double = 1400.0,
    val neglectedDays: Int = DEFAULT_LOOKBACK_DAYS,
    val graduateAfterPlays: Int = 5,
) {
    fun sanitized(): ListenMoreConfig = copy(
        targetPlaylistId = sanitizePlaylistId(targetPlaylistId),
        targetQueueSize = targetQueueSize.coerceIn(5, 500),
        minEloThreshold = minEloThreshold.coerceIn(800.0, 2200.0),
        neglectedDays = neglectedDays.coerceIn(7, 3650),
        graduateAfterPlays = graduateAfterPlays.coerceIn(1, 20),
    )

    companion object {
        const val DEFAULT_TARGET_PLAYLIST_ID = "0rYK5saq445vqLcCfUYL3i"
        const val DEFAULT_TARGET_QUEUE_SIZE = 100
        const val DEFAULT_LOOKBACK_DAYS = 730
    }
}

/**
 * Configuration for the auto-managed Effective Score Rotation playlist.
 * Tracks are chosen across all tiers by Effective Score descending (up to `topN`),
 * keeping canonical Tier 1 strictly Pure Elo sorted.
 */
@JsonClass(generateAdapter = true)
data class EffectiveRotationConfig(
    val targetPlaylistId: String = DEFAULT_TARGET_PLAYLIST_ID,
    val topN: Int = DEFAULT_TOP_N,
) {
    fun sanitized(): EffectiveRotationConfig = copy(
        targetPlaylistId = sanitizePlaylistId(targetPlaylistId),
        topN = topN.coerceIn(10, 10_000),
    )

    companion object {
        const val DEFAULT_TARGET_PLAYLIST_ID = "1mOPWtsgLUKYJiLUI866Ep"
        const val DEFAULT_TOP_N = 1000
    }
}

/**
 * Configuration and status for automatic Google Drive JSON cloud backups.
 * Backups live in a visible `Spotify Ranker Backups` folder via least-privilege `drive.file` scope.
 */
data class DriveBackupConfig(
    val isConnected: Boolean = false,
    val connectedEmail: String? = null,
    val folderId: String? = null,
    val autoBackupEnabled: Boolean = true,
    val warnOnCellular: Boolean = true,
    val largeFilePromptMb: Int = DEFAULT_LARGE_FILE_PROMPT_MB,
    val lastBackupAtMs: Long? = null,
    val lastBackupSizeBytes: Long? = null,
    val lastBackupFileName: String? = null,
    val lastBackedUpDataVersionMs: Long? = null,
    val lastPromptedDayKey: String? = null,
    val lastAutoBackupNote: String? = null,
) {
    fun sanitized(): DriveBackupConfig = copy(
        connectedEmail = connectedEmail?.trim()?.takeIf { it.isNotEmpty() },
        folderId = folderId?.trim()?.takeIf { it.isNotEmpty() },
        largeFilePromptMb = largeFilePromptMb.coerceIn(1, 50),
    )

    companion object {
        const val DEFAULT_LARGE_FILE_PROMPT_MB = 5
        const val BACKUP_FOLDER_NAME = "Spotify Ranker Backups"
    }
}

/**
 * Configuration for Favorite Albums & Favorite Artists Elo ranking, library qualification
 * thresholds, and Add/Remove playlist suggestions.
 */
@JsonClass(generateAdapter = true)
data class FavoriteEntitiesConfig(
    val favoriteAlbumsPlaylistId: String = DEFAULT_FAVORITE_ALBUMS_PLAYLIST_ID,
    val favoriteArtistsPlaylistId: String = DEFAULT_FAVORITE_ARTISTS_PLAYLIST_ID,
    val minSongsForAlbum: Int = DEFAULT_MIN_SONGS_FOR_ALBUM,
    val minSongsForArtist: Int = DEFAULT_MIN_SONGS_FOR_ARTIST,
    val minMatchesForSuggestion: Int = DEFAULT_MIN_MATCHES_FOR_SUGGESTION,
    val suggestionHysteresisElo: Double = DEFAULT_SUGGESTION_HYSTERESIS_ELO,
) {
    fun sanitized(): FavoriteEntitiesConfig = copy(
        favoriteAlbumsPlaylistId = sanitizePlaylistId(favoriteAlbumsPlaylistId),
        favoriteArtistsPlaylistId = sanitizePlaylistId(favoriteArtistsPlaylistId),
        minSongsForAlbum = minSongsForAlbum.coerceIn(1, 20),
        minSongsForArtist = minSongsForArtist.coerceIn(1, 30),
        minMatchesForSuggestion = minMatchesForSuggestion.coerceIn(1, 25),
        suggestionHysteresisElo = suggestionHysteresisElo.coerceIn(0.0, 150.0),
    )

    companion object {
        const val DEFAULT_FAVORITE_ALBUMS_PLAYLIST_ID = "0luc1yQ7XTkkoXNarpB5dO"
        const val DEFAULT_FAVORITE_ARTISTS_PLAYLIST_ID = "4W0H3HWFBn1u8laMRENmVM"
        const val DEFAULT_MIN_SONGS_FOR_ALBUM = 3
        const val DEFAULT_MIN_SONGS_FOR_ARTIST = 5
        const val DEFAULT_MIN_MATCHES_FOR_SUGGESTION = 3
        const val DEFAULT_SUGGESTION_HYSTERESIS_ELO = 25.0
    }
}

private val SPOTIFY_PLAYLIST_URL_REGEX =
    Regex("""(?:open\.spotify\.com/(?:user/[^/]+/)?playlist/|spotify:playlist:)([A-Za-z0-9]+)""")
private val RAW_ID_REGEX = Regex("""^[A-Za-z0-9_-]{10,40}$""")

/**
 * Strips full Spotify share URLs, query parameters (?si=..., &pt=...), or spotify:playlist: URIs
 * down to a clean Spotify playlist ID.
 */
fun sanitizePlaylistId(rawInput: String): String {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return ""
    val match = SPOTIFY_PLAYLIST_URL_REGEX.find(trimmed)
    if (match != null) {
        return match.groupValues[1]
    }
    val beforeQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
    val candidate = beforeQuery.substringAfterLast('/').substringAfterLast(':').trim()
    return if (RAW_ID_REGEX.matches(candidate)) candidate else beforeQuery.trim()
}

private val WHITESPACE_REGEX = Regex("""\s+""")
private val SPOTIFY_CLIENT_ID_HEX_REGEX = Regex("""^[0-9a-f]{32}$""")

/**
 * Strips accidental spaces, newlines, or invisible control characters and normalizes
 * hex letters to lowercase so emulator soft-keyboard auto-capitalization never causes
 * Spotify's `client_id: Invalid` error.
 */
fun sanitizeClientId(rawInput: String): String {
    return WHITESPACE_REGEX.replace(rawInput, "")
        .filter { !it.isISOControl() }
        .lowercase(java.util.Locale.US)
}

fun isValidSpotifyClientId(clientId: String): Boolean {
    return SPOTIFY_CLIENT_ID_HEX_REGEX.matches(sanitizeClientId(clientId))
}
