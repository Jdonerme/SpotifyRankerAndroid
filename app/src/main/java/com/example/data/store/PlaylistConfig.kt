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
    val rediscoveryBoostWeight: Double = 10.0,
    val overplayLossShieldPct: Double = 50.0,
    val overplayThresholdPlays: Int = 5,
    val recencyWindowDays: Int = 30,
    val tier1Boundary: Double = 1600.0,
    val tier2Boundary: Double = 1400.0,
    val tier3Boundary: Double = 1200.0,
    val hysteresisBufferElo: Double = 30.0,
    val minMatchesForTierMove: Int = 5,
)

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
