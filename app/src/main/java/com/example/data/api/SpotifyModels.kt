package com.example.data.api

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class NormalizedTrack(
    val id: String,
    val linkedFromId: String? = null,
    val isrc: String? = null,
    val durationMs: Long? = null,
    val isLocal: Boolean = false,
    val name: String,
    val artists: String,
    val artistNames: List<String> = emptyList(),
    val albumName: String = "",
    val albumArtist: String = "",
    val albumId: String? = null,
    val albumTotalTracks: Int? = null,
    val albumType: String = "",
    val releaseYear: Int? = null,
    val albumImageUrl: String? = null,
    val spotifyUrl: String? = null,
    val uri: String,
)

@JsonClass(generateAdapter = true)
data class SpotifyArtistDto(
    val id: String? = null,
    val name: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyImageDto(
    val url: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyAlbumDto(
    val id: String? = null,
    val name: String? = null,
    @Json(name = "album_type") val albumType: String? = null,
    @Json(name = "total_tracks") val totalTracks: Int? = null,
    @Json(name = "release_date") val releaseDate: String? = null,
    val artists: List<SpotifyArtistDto>? = null,
    val images: List<SpotifyImageDto>? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyExternalIdsDto(
    val isrc: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyLinkedFromDto(
    val id: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyExternalUrlsDto(
    val spotify: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyTrackDto(
    val id: String? = null,
    val uri: String? = null,
    val name: String? = null,
    val type: String? = null,
    @Json(name = "is_local") val isLocal: Boolean? = null,
    @Json(name = "duration_ms") val durationMs: Long? = null,
    @Json(name = "external_ids") val externalIds: SpotifyExternalIdsDto? = null,
    @Json(name = "linked_from") val linkedFrom: SpotifyLinkedFromDto? = null,
    val artists: List<SpotifyArtistDto>? = null,
    val album: SpotifyAlbumDto? = null,
    @Json(name = "external_urls") val externalUrls: SpotifyExternalUrlsDto? = null,
)

/**
 * Spotify 2026 Web API playlist item wrapper:
 * Uses `item` with legacy `track` fallback for compatibility.
 */
@JsonClass(generateAdapter = true)
data class SpotifyPlaylistItemEntryDto(
    val item: SpotifyTrackDto? = null,
    val track: SpotifyTrackDto? = null,
    @Json(name = "is_local") val isLocal: Boolean? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyPaginatedResponseDto(
    val items: List<SpotifyPlaylistItemEntryDto>? = null,
    val next: String? = null,
    val total: Int? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyTracksBatchResponseDto(
    val tracks: List<SpotifyTrackDto?>? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyErrorDetailDto(
    val status: Int? = null,
    val message: String? = null,
    val reason: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyErrorBodyDto(
    val reason: String? = null,
    val message: String? = null,
    val error: SpotifyErrorDetailDto? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyPlaylistMetaDto(
    val name: String? = null,
    @Json(name = "snapshot_id") val snapshotId: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyUserProfileDto(
    val id: String? = null,
    @Json(name = "display_name") val displayName: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyTokenResponseDto(
    @Json(name = "access_token") val accessToken: String? = null,
    @Json(name = "token_type") val tokenType: String? = null,
    val scope: String? = null,
    @Json(name = "expires_in") val expiresIn: Long? = null,
    @Json(name = "refresh_token") val refreshToken: String? = null,
    val error: String? = null,
    @Json(name = "error_description") val errorDescription: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyUrisBodyDto(
    val uris: List<String>,
)

@JsonClass(generateAdapter = true)
data class SpotifyIdsBodyDto(
    val ids: List<String>,
)

@JsonClass(generateAdapter = true)
data class SpotifyUriItemDto(
    val uri: String,
)

@JsonClass(generateAdapter = true)
data class SpotifyDeleteItemsBodyDto(
    val items: List<SpotifyUriItemDto>,
)

@JsonClass(generateAdapter = true)
data class SpotifyDeleteTracksBodyDto(
    val tracks: List<SpotifyUriItemDto>,
)

@JsonClass(generateAdapter = true)
data class SpotifyCursorsDto(
    val after: String? = null,
    val before: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyPlayHistoryItemDto(
    val track: SpotifyTrackDto? = null,
    @Json(name = "played_at") val playedAt: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyRecentlyPlayedResponseDto(
    val items: List<SpotifyPlayHistoryItemDto>? = null,
    val cursors: SpotifyCursorsDto? = null,
    val next: String? = null,
)

data class RecentlyPlayedItem(
    val track: NormalizedTrack,
    val playedAtMs: Long,
)

data class RecentlyPlayedPage(
    val items: List<RecentlyPlayedItem>,
    val afterCursorMs: Long?,
)

@JsonClass(generateAdapter = true)
data class SpotifyReorderItemsBodyDto(
    @Json(name = "range_start") val rangeStart: Int,
    @Json(name = "insert_before") val insertBefore: Int,
    @Json(name = "range_length") val rangeLength: Int = 1,
    @Json(name = "snapshot_id") val snapshotId: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifySnapshotResponseDto(
    @Json(name = "snapshot_id") val snapshotId: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifySearchTracksPageDto(
    val items: List<SpotifyTrackDto>? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifySearchTracksResponseDto(
    val tracks: SpotifySearchTracksPageDto? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifySearchAlbumsPageDto(
    val items: List<SpotifyAlbumDto>? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifySearchAlbumsResponseDto(
    val albums: SpotifySearchAlbumsPageDto? = null,
)

data class NormalizedAlbum(
    val id: String,
    val name: String,
    val albumArtist: String,
    val albumType: String,
    val totalTracks: Int?,
    val releaseYear: Int? = null,
    val imageUrl: String? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyAlbumTracksPageDto(
    val items: List<SpotifyTrackDto>? = null,
    val total: Int? = null,
)

@JsonClass(generateAdapter = true)
data class SpotifyCreatePlaylistBodyDto(
    val name: String,
    val description: String = "",
    val public: Boolean = false,
)

@JsonClass(generateAdapter = true)
data class SpotifyCreatedPlaylistDto(
    val id: String? = null,
    val name: String? = null,
    @Json(name = "snapshot_id") val snapshotId: String? = null,
)

