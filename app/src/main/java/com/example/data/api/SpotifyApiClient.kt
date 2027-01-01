package com.example.data.api

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.io.IOException
import java.net.ConnectException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

open class SpotifyApiException(
    message: String,
    val status: Int? = null,
    val partialTracks: List<NormalizedTrack>? = null,
    val pagesFetched: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

class SpotifyTransientNetworkException(
    message: String,
    cause: Throwable? = null,
    partialTracks: List<NormalizedTrack>? = null,
    pagesFetched: Int? = null,
) : SpotifyApiException(
    message = message,
    status = null,
    partialTracks = partialTracks,
    pagesFetched = pagesFetched,
    cause = cause,
)

class SpotifyRateLimitException(
    message: String,
    val isQuotaExceeded: Boolean,
    val retryAfterSeconds: Long? = null,
    partialTracks: List<NormalizedTrack>? = null,
    pagesFetched: Int? = null,
) : SpotifyApiException(
    message = message,
    status = 429,
    partialTracks = partialTracks,
    pagesFetched = pagesFetched,
)

data class PaginatedFetchResult(
    val tracks: List<NormalizedTrack>,
    val pagesFetched: Int,
)

fun interface RateLimitWaitListener {
    suspend fun onRateLimitWait(waitSeconds: Long, retryAttempt: Int, maxRetries: Int)
}

/**
 * Native Kotlin implementation of the paced 2026 Spotify Web API client:
 * - Sequential limit=50 pagination with 150ms pacing
 * - 2026 `/items` & `item` schema with `/tracks` & `track` fallback
 * - Transient 429 auto-retry (up to 3x) honoring Retry-After
 * - Fail-fast QUOTA_EXCEEDED with human-readable wait duration + exact local reset clock time
 * - Strict URL origin validation so bearer tokens are only ever sent to https://api.spotify.com/v1/
 */
class SpotifyApiClient(
    private val okHttpClient: OkHttpClient,
    private val moshi: Moshi,
    private val onWritePermissionDenied: (() -> Unit)? = null,
    private val waitForNetwork: (suspend (timeoutMs: Long) -> Boolean)? = null,
    private val statusTracker: SpotifyApiStatusTracker? = null,
) {
    private val paginatedAdapter = moshi.adapter(SpotifyPaginatedResponseDto::class.java)
    private val errorBodyAdapter = moshi.adapter(SpotifyErrorBodyDto::class.java)
    private val playlistMetaAdapter = moshi.adapter(SpotifyPlaylistMetaDto::class.java)
    private val userProfileAdapter = moshi.adapter(SpotifyUserProfileDto::class.java)
    private val urisBodyAdapter = moshi.adapter(SpotifyUrisBodyDto::class.java)
    private val deleteItemsAdapter = moshi.adapter(SpotifyDeleteItemsBodyDto::class.java)
    private val recentlyPlayedAdapter = moshi.adapter(SpotifyRecentlyPlayedResponseDto::class.java)
    private val reorderItemsAdapter = moshi.adapter(SpotifyReorderItemsBodyDto::class.java)
    private val snapshotResponseAdapter = moshi.adapter(SpotifySnapshotResponseDto::class.java)
    private val tracksBatchAdapter = moshi.adapter(SpotifyTracksBatchResponseDto::class.java)
    private val searchTracksAdapter = moshi.adapter(SpotifySearchTracksResponseDto::class.java)
    private val searchAlbumsAdapter = moshi.adapter(SpotifySearchAlbumsResponseDto::class.java)
    private val albumTracksAdapter = moshi.adapter(SpotifyAlbumTracksPageDto::class.java)
    private val createPlaylistBodyAdapter = moshi.adapter(SpotifyCreatePlaylistBodyDto::class.java)
    private val createdPlaylistAdapter = moshi.adapter(SpotifyCreatedPlaylistDto::class.java)
    private val booleanListAdapter = moshi.adapter<List<Boolean>>(
        Types.newParameterizedType(List::class.java, Boolean::class.javaObjectType),
    )

    internal fun buildDeletePlaylistItemsUrl(playlistId: String): String =
        "$SPOTIFY_API_BASE/playlists/${encodePathSegment(playlistId)}/items"

    internal fun buildDeletePlaylistItemsJson(uris: List<String>): String =
        deleteItemsAdapter.toJson(SpotifyDeleteItemsBodyDto(uris.map { SpotifyUriItemDto(it) }))

    internal fun buildLikedSongsLibraryUrl(uris: List<String>): String {
        val encodedUris = uris.joinToString(",") { URLEncoder.encode(it, Charsets.UTF_8.name()) }
        return "$SPOTIFY_API_BASE/me/library?uris=$encodedUris"
    }

    internal fun buildLikedSongsContainsUrl(uris: List<String>): String {
        val encodedUris = uris.joinToString(",") { URLEncoder.encode(it, Charsets.UTF_8.name()) }
        return "$SPOTIFY_API_BASE/me/library/contains?uris=$encodedUris"
    }

    suspend fun fetchCurrentUserDisplayName(accessToken: String): String? {
        return runCatching {
            val dto = fetchJson(
                url = "$SPOTIFY_API_BASE/me",
                accessToken = accessToken,
                reportNonBlockingError = false,
                parse = { userProfileAdapter.fromJson(it) },
            )
            dto.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: dto.id
        }.getOrNull()
    }

    suspend fun fetchCurrentUserId(
        accessToken: String,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): String {
        val dto = fetchJson(
            url = "$SPOTIFY_API_BASE/me",
            accessToken = accessToken,
            onRateLimitWait = onRateLimitWait,
            parse = { userProfileAdapter.fromJson(it) },
        )
        return dto.id?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw SpotifyApiException("Could not determine your Spotify user ID from /v1/me.")
    }

    data class CreatedPlaylistResult(
        val id: String,
        val name: String,
        val snapshotId: String?,
    )

    /**
     * Creates a new Spotify playlist for the current user.
     * Prefers the 2026 `POST /v1/me/playlists` endpoint with fallback to the legacy
     * `POST /v1/users/{user_id}/playlists` endpoint when `/me/playlists` returns 404/405.
     */
    suspend fun createPlaylist(
        accessToken: String,
        name: String,
        description: String = "",
        isPublic: Boolean = false,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): CreatedPlaylistResult {
        val cleanName = name.trim().ifEmpty { "Spotify Ranker Playlist" }
        val bodyJson = createPlaylistBodyAdapter.toJson(
            SpotifyCreatePlaylistBodyDto(
                name = cleanName,
                description = description.trim(),
                public = isPublic,
            ),
        )
        val responseBody = try {
            writeRequestForBody(
                url = "$SPOTIFY_API_BASE/me/playlists",
                method = "POST",
                accessToken = accessToken,
                jsonBody = bodyJson,
                reportNonBlockingError = false,
            )
        } catch (err: SpotifyApiException) {
            if (err.status == 404 || err.status == 405) {
                val userId = fetchCurrentUserId(accessToken, onRateLimitWait)
                delay(PAGE_PACE_DELAY_MS)
                writeRequestForBody(
                    url = "$SPOTIFY_API_BASE/users/${encodePathSegment(userId)}/playlists",
                    method = "POST",
                    accessToken = accessToken,
                    jsonBody = bodyJson,
                )
            } else {
                throw err
            }
        }

        val parsed = runCatching { createdPlaylistAdapter.fromJson(responseBody) }.getOrNull()
        val createdId = parsed?.id?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw SpotifyApiException("Spotify created the playlist but returned no playlist ID.")
        return CreatedPlaylistResult(
            id = createdId,
            name = parsed.name?.trim()?.takeIf { it.isNotEmpty() } ?: cleanName,
            snapshotId = parsed.snapshotId?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    data class PlaylistMeta(
        val name: String?,
        val snapshotId: String?,
    )

    /**
     * Lightweight single-call metadata fetch (`fields=name,snapshot_id`) used by Phase 1A
     * snapshot_id caching to skip item pagination when a playlist hasn't changed.
     * Re-throws rate-limit / quota / auth errors so auditing halts cleanly.
     */
    suspend fun fetchPlaylistMeta(
        accessToken: String,
        playlistId: String,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): PlaylistMeta {
        return try {
            val encodedId = encodePathSegment(playlistId)
            val meta = fetchJson(
                url = "$SPOTIFY_API_BASE/playlists/$encodedId?fields=name,snapshot_id",
                accessToken = accessToken,
                onRateLimitWait = onRateLimitWait,
                reportNonBlockingError = false,
                parse = { playlistMetaAdapter.fromJson(it) },
            )
            PlaylistMeta(
                name = meta.name?.trim()?.takeIf { it.isNotEmpty() },
                snapshotId = meta.snapshotId?.trim()?.takeIf { it.isNotEmpty() },
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: SpotifyRateLimitException) {
            throw err
        } catch (err: SpotifyTransientNetworkException) {
            throw err
        } catch (err: SpotifyApiException) {
            if (err.status == 401 || err.status == 403) throw err
            PlaylistMeta(name = null, snapshotId = null)
        } catch (_: Exception) {
            PlaylistMeta(name = null, snapshotId = null)
        }
    }

    /**
     * Fetches the display name of a Spotify playlist, returning null if unavailable.
     */
    suspend fun fetchPlaylistName(
        accessToken: String,
        playlistId: String,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): String? = fetchPlaylistMeta(accessToken, playlistId, onRateLimitWait).name

    /**
     * Batch-fetches full track metadata (including `album.id` and `album.total_tracks`) via
     * `GET /v1/tracks?ids=...` in paced batches of 50. Used for one-time metadata backfill on
     * pre-existing library tracks that were seeded before album track counts were stored.
     */
    suspend fun fetchTracksMetadataBatch(
        accessToken: String,
        trackIds: List<String>,
        onBatchProgress: (suspend (batchIndex: Int, totalBatches: Int, fetchedCount: Int) -> Unit)? = null,
        onRateLimitWait: RateLimitWaitListener? = null,
        reportNonBlockingError: Boolean = true,
    ): Map<String, NormalizedTrack> {
        val validIds = trackIds
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("spotify:local:") && it.all(Char::isLetterOrDigit) }
            .distinct()
            .toList()
        if (validIds.isEmpty()) return emptyMap()

        val batches = validIds.chunked(MAX_BATCH_TRACK_LOOKUP)
        val result = LinkedHashMap<String, NormalizedTrack>(validIds.size)
        for ((idx, chunk) in batches.withIndex()) {
            if (idx > 0) {
                delay(PAGE_PACE_DELAY_MS)
            }
            val idsParam = chunk.joinToString(",") { URLEncoder.encode(it, Charsets.UTF_8.name()) }
            val dto = fetchJson(
                url = "$SPOTIFY_API_BASE/tracks?ids=$idsParam",
                accessToken = accessToken,
                onRateLimitWait = onRateLimitWait,
                reportNonBlockingError = reportNonBlockingError,
                parse = { tracksBatchAdapter.fromJson(it) },
            )
            val rawTracks = dto.tracks.orEmpty()
            rawTracks.forEachIndexed { itemIdx, rawTrack ->
                val normalized = normalizeTrackDto(rawTrack) ?: return@forEachIndexed
                result[normalized.id] = normalized
                normalized.linkedFromId?.let { result.putIfAbsent(it, normalized) }
                chunk.getOrNull(itemIdx)?.let { requestedId ->
                    result.putIfAbsent(requestedId, normalized)
                }
            }
            onBatchProgress?.invoke(idx + 1, batches.size, result.size)
        }
        return result
    }

    /**
     * Searches Spotify tracks using `GET /v1/search?q=...&type=track&limit=10` (compatible with
     * 2026 Development Mode's 10-result cap). Used by Single-to-Album Upgrade scanning for both
     * `isrc:<CODE>` queries and normalized `track:"..." artist:"..."` fallback queries.
     */
    suspend fun searchTracks(
        accessToken: String,
        query: String,
        limit: Int = MAX_SEARCH_LIMIT,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): List<NormalizedTrack> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val safeLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val encodedQuery = URLEncoder.encode(cleanQuery, Charsets.UTF_8.name()).replace("+", "%20")
        val dto = fetchJson(
            url = "$SPOTIFY_API_BASE/search?q=$encodedQuery&type=track&limit=$safeLimit",
            accessToken = accessToken,
            onRateLimitWait = onRateLimitWait,
            parse = { searchTracksAdapter.fromJson(it) },
        )
        return dto.tracks?.items.orEmpty().mapNotNull { normalizeTrackDto(it) }
    }

    /**
     * Searches Spotify albums using `GET /v1/search?q=...&type=album&limit=10`. Used to resolve
     * canonical standard-edition LP track counts for deluxe-only albums (e.g. 12-track standard
     * LP behind a 29-track anniversary edition) and to locate live studio albums.
     */
    suspend fun searchAlbums(
        accessToken: String,
        query: String,
        limit: Int = MAX_SEARCH_LIMIT,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): List<NormalizedAlbum> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val safeLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val encodedQuery = URLEncoder.encode(cleanQuery, Charsets.UTF_8.name()).replace("+", "%20")
        val dto = fetchJson(
            url = "$SPOTIFY_API_BASE/search?q=$encodedQuery&type=album&limit=$safeLimit",
            accessToken = accessToken,
            onRateLimitWait = onRateLimitWait,
            parse = { searchAlbumsAdapter.fromJson(it) },
        )
        return dto.albums?.items.orEmpty().mapNotNull { alb ->
            val id = alb.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = alb.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val artist = alb.artists.orEmpty()
                .mapNotNull { it.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                .firstOrNull()
                .orEmpty()
            val year = alb.releaseDate?.trim()?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }
            NormalizedAlbum(
                id = id,
                name = name,
                albumArtist = artist,
                albumType = alb.albumType?.trim().orEmpty(),
                totalTracks = alb.totalTracks?.takeIf { it > 0 },
                releaseYear = year,
                imageUrl = alb.images?.firstOrNull()?.url?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Fetches up to 50 tracks from a single studio album via `GET /v1/albums/{id}/tracks?limit=50`
     * (1 API call), hydrating each simplified track with the parent album metadata from
     * [parentAlbumTrack] so sibling singles from the same album can be matched locally with 0 extra searches.
     */
    suspend fun fetchAlbumTracks(
        accessToken: String,
        albumId: String,
        parentAlbumTrack: NormalizedTrack,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): List<NormalizedTrack> {
        val cleanId = albumId.trim()
        if (cleanId.isEmpty()) return emptyList()
        val encodedId = encodePathSegment(cleanId)
        val dto = fetchJson(
            url = "$SPOTIFY_API_BASE/albums/$encodedId/tracks?limit=$SPOTIFY_PAGE_LIMIT",
            accessToken = accessToken,
            onRateLimitWait = onRateLimitWait,
            parse = { albumTracksAdapter.fromJson(it) },
        )
        val items = dto.items.orEmpty()
        val total = dto.total?.takeIf { it > 0 }
            ?: parentAlbumTrack.albumTotalTracks?.takeIf { it > 0 }
            ?: items.size.takeIf { it > 0 }
        return items.mapNotNull { raw ->
            val base = normalizeTrackDto(raw) ?: return@mapNotNull null
            base.copy(
                albumId = cleanId,
                albumName = parentAlbumTrack.albumName,
                albumArtist = parentAlbumTrack.albumArtist,
                albumType = parentAlbumTrack.albumType.ifBlank { "album" },
                albumTotalTracks = total,
                albumImageUrl = parentAlbumTrack.albumImageUrl,
            )
        }
    }

    /**
     * Fetches every track in a Spotify playlist using the 2026 `/items` endpoint
     * (`limit=50`, sequential pagination, `150ms` pacing between pages, `/tracks` page-1 fallback).
     */
    suspend fun fetchAllPlaylistTracks(
        accessToken: String,
        playlistId: String,
        onPageProgress: (suspend (page: Int, loadedTracks: Int) -> Unit)? = null,
        onPageTotal: (suspend (page: Int, loadedTracks: Int, totalTracks: Int?, totalPages: Int?) -> Unit)? = null,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): PaginatedFetchResult {
        val encodedId = encodePathSegment(playlistId)
        var nextUrl: String? = "$SPOTIFY_API_BASE/playlists/$encodedId/items?limit=$SPOTIFY_PAGE_LIMIT"
        val tracks = mutableListOf<NormalizedTrack>()
        var pagesFetched = 0
        var knownTotalTracks: Int? = null

        try {
            while (nextUrl != null) {
                if (pagesFetched > 0) {
                    delay(PAGE_PACE_DELAY_MS)
                }

                val currentUrl = nextUrl
                val pageData = try {
                    fetchJson(
                        url = currentUrl,
                        accessToken = accessToken,
                        onRateLimitWait = onRateLimitWait,
                        reportNonBlockingError = !(pagesFetched == 0 && currentUrl.contains("/items?")),
                        parse = { paginatedAdapter.fromJson(it) },
                    )
                } catch (err: SpotifyApiException) {
                    if (pagesFetched == 0 && err.status == 404 && currentUrl.contains("/items?")) {
                        val fallbackUrl =
                            "$SPOTIFY_API_BASE/playlists/$encodedId/tracks?limit=$SPOTIFY_PAGE_LIMIT"
                        fetchJson(
                            url = fallbackUrl,
                            accessToken = accessToken,
                            onRateLimitWait = onRateLimitWait,
                            parse = { paginatedAdapter.fromJson(it) },
                        )
                    } else {
                        throw err
                    }
                }

                pagesFetched += 1
                pageData.total?.takeIf { it > 0 }?.let { knownTotalTracks = it }
                pageData.items.orEmpty().forEach { entry ->
                    normalizeTrackDto(entry.item ?: entry.track, entry.isLocal)?.let { tracks.add(it) }
                }

                nextUrl = pageData.next?.takeIf { it.isNotBlank() }
                val totalTracks = knownTotalTracks
                val totalPages = totalTracks?.let { total ->
                    val computed = (total + SPOTIFY_PAGE_LIMIT - 1) / SPOTIFY_PAGE_LIMIT
                    computed.coerceAtLeast(if (nextUrl != null) pagesFetched + 1 else pagesFetched)
                } ?: if (nextUrl != null) pagesFetched + 1 else pagesFetched
                onPageProgress?.invoke(pagesFetched, tracks.size)
                onPageTotal?.invoke(pagesFetched, tracks.size, totalTracks, totalPages)
            }

            return PaginatedFetchResult(tracks = tracks, pagesFetched = pagesFetched)
        } catch (err: CancellationException) {
            throw err
        } catch (err: SpotifyRateLimitException) {
            throw SpotifyRateLimitException(
                message = err.message ?: "Spotify rate limit reached.",
                isQuotaExceeded = err.isQuotaExceeded,
                retryAfterSeconds = err.retryAfterSeconds,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: SpotifyTransientNetworkException) {
            throw SpotifyTransientNetworkException(
                message = err.message ?: "Network error while fetching playlist.",
                cause = err.cause ?: err,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: SpotifyApiException) {
            throw SpotifyApiException(
                message = err.message ?: "Spotify API error.",
                status = err.status,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: IOException) {
            throw SpotifyTransientNetworkException(
                message = formatNetworkErrorMessage(err),
                cause = err,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: Exception) {
            throw SpotifyApiException(
                message = err.message ?: "Network error while fetching playlist.",
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        }
    }

    /**
     * Fetches all saved tracks in the user's Liked Songs library (`/me/tracks`),
     * using `limit=50` and `150ms` pacing between pages.
     */
    suspend fun fetchAllLikedSongs(
        accessToken: String,
        onPageProgress: (suspend (page: Int, loadedTracks: Int) -> Unit)? = null,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): PaginatedFetchResult {
        var nextUrl: String? = "$SPOTIFY_API_BASE/me/tracks?limit=$SPOTIFY_PAGE_LIMIT"
        val tracks = mutableListOf<NormalizedTrack>()
        var pagesFetched = 0

        try {
            while (nextUrl != null) {
                if (pagesFetched > 0) {
                    delay(PAGE_PACE_DELAY_MS)
                }

                val pageData = fetchJson(
                    url = nextUrl,
                    accessToken = accessToken,
                    onRateLimitWait = onRateLimitWait,
                    parse = { paginatedAdapter.fromJson(it) },
                )

                pagesFetched += 1
                pageData.items.orEmpty().forEach { entry ->
                    normalizeTrackDto(entry.item ?: entry.track, entry.isLocal)?.let { tracks.add(it) }
                }

                onPageProgress?.invoke(pagesFetched, tracks.size)
                nextUrl = pageData.next?.takeIf { it.isNotBlank() }
            }

            return PaginatedFetchResult(tracks = tracks, pagesFetched = pagesFetched)
        } catch (err: CancellationException) {
            throw err
        } catch (err: SpotifyRateLimitException) {
            throw SpotifyRateLimitException(
                message = err.message ?: "Spotify rate limit reached.",
                isQuotaExceeded = err.isQuotaExceeded,
                retryAfterSeconds = err.retryAfterSeconds,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: SpotifyTransientNetworkException) {
            throw SpotifyTransientNetworkException(
                message = err.message ?: "Network error while fetching Liked Songs.",
                cause = err.cause ?: err,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: SpotifyApiException) {
            throw SpotifyApiException(
                message = err.message ?: "Spotify API error.",
                status = err.status,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: IOException) {
            throw SpotifyTransientNetworkException(
                message = formatNetworkErrorMessage(err),
                cause = err,
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        } catch (err: Exception) {
            throw SpotifyApiException(
                message = err.message ?: "Network error while fetching Liked Songs.",
                partialTracks = tracks.toList(),
                pagesFetched = pagesFetched,
            )
        }
    }

    /**
     * Phase 2: Fetches up to 50 recently played tracks using the optional `after` cursor
     * (Unix epoch ms). Spotify's rolling endpoint caps history at the last 50 plays.
     */
    suspend fun fetchRecentlyPlayed(
        accessToken: String,
        afterCursorMs: Long? = null,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): RecentlyPlayedPage {
        val url = buildString {
            append("$SPOTIFY_API_BASE/me/player/recently-played?limit=$SPOTIFY_PAGE_LIMIT")
            if (afterCursorMs != null && afterCursorMs > 0L) {
                append("&after=$afterCursorMs")
            }
        }
        val dto = fetchJson(
            url = url,
            accessToken = accessToken,
            onRateLimitWait = onRateLimitWait,
            parse = { recentlyPlayedAdapter.fromJson(it) },
        )
        val normalized = dto.items.orEmpty().mapNotNull { entry ->
            val track = normalizeTrackDto(entry.track, null) ?: return@mapNotNull null
            val playedAtMs = parseIso8601TimestampMs(entry.playedAt) ?: return@mapNotNull null
            RecentlyPlayedItem(track = track, playedAtMs = playedAtMs)
        }
        val nextCursor = dto.cursors?.after?.toLongOrNull()
            ?: normalized.maxOfOrNull { it.playedAtMs }
            ?: afterCursorMs
        return RecentlyPlayedPage(
            items = normalized,
            afterCursorMs = nextCursor,
        )
    }

    suspend fun addTrackToPlaylist(
        accessToken: String,
        playlistId: String,
        track: NormalizedTrack,
    ): String? {
        if (track.isLocal || track.uri.startsWith("spotify:local:")) {
            throw SpotifyApiException(
                "Spotify does not allow adding local files via the Web API. Add this track manually in Spotify.",
            )
        }

        val encodedId = encodePathSegment(playlistId)
        val bodyJson = urisBodyAdapter.toJson(SpotifyUrisBodyDto(listOf(track.uri)))
        val responseBody = try {
            writeRequestForBody(
                url = "$SPOTIFY_API_BASE/playlists/$encodedId/items",
                method = "POST",
                accessToken = accessToken,
                jsonBody = bodyJson,
                reportNonBlockingError = false,
            )
        } catch (err: SpotifyApiException) {
            if (err.status == 404 || err.status == 405) {
                writeRequestForBody(
                    url = "$SPOTIFY_API_BASE/playlists/$encodedId/tracks",
                    method = "POST",
                    accessToken = accessToken,
                    jsonBody = bodyJson,
                )
            } else {
                throw err
            }
        }
        return runCatching { snapshotResponseAdapter.fromJson(responseBody)?.snapshotId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    suspend fun addTrackToLikedSongs(
        accessToken: String,
        track: NormalizedTrack,
    ) {
        if (track.isLocal || track.uri.startsWith("spotify:local:")) {
            throw SpotifyApiException(
                "Local files cannot be saved to Liked Songs via the Spotify Web API.",
            )
        }

        writeRequest(
            url = buildLikedSongsLibraryUrl(listOf(track.uri)),
            method = "PUT",
            accessToken = accessToken,
            jsonBody = "",
        )
    }

    /**
     * Saves up to 40 non-local tracks to the user's Liked Songs using the 2026 `/me/library` endpoint.
     */
    suspend fun addTracksToLikedSongsBatch(
        accessToken: String,
        tracks: List<NormalizedTrack>,
    ) {
        val validTracks = tracks.filter { !it.isLocal && it.uri.isNotBlank() && !it.uri.startsWith("spotify:local:") }
        if (validTracks.isEmpty()) return
        require(validTracks.size <= MAX_BATCH_LIKED_URIS) {
            "Spotify allows at most $MAX_BATCH_LIKED_URIS tracks per Liked Songs batch save."
        }

        writeRequest(
            url = buildLikedSongsLibraryUrl(validTracks.map { it.uri }),
            method = "PUT",
            accessToken = accessToken,
            jsonBody = "",
        )
    }

    /**
     * Removes a track from the user's Liked Songs using the 2026 `DELETE /v1/me/library` endpoint.
     */
    suspend fun removeTrackFromLikedSongs(
        accessToken: String,
        track: NormalizedTrack,
    ) {
        if (track.isLocal || track.uri.startsWith("spotify:local:")) {
            throw SpotifyApiException(
                "Local files cannot be removed from Liked Songs via the Spotify Web API.",
            )
        }

        writeRequest(
            url = buildLikedSongsLibraryUrl(listOf(track.uri)),
            method = "DELETE",
            accessToken = accessToken,
            jsonBody = null,
        )
    }

    /**
     * Removes up to 40 non-local tracks from the user's Liked Songs using `DELETE /v1/me/library`.
     */
    suspend fun removeTracksFromLikedSongsBatch(
        accessToken: String,
        tracks: List<NormalizedTrack>,
    ) {
        val validTracks = tracks.filter { !it.isLocal && it.uri.isNotBlank() && !it.uri.startsWith("spotify:local:") }
        if (validTracks.isEmpty()) return
        require(validTracks.size <= MAX_BATCH_LIKED_URIS) {
            "Spotify allows at most $MAX_BATCH_LIKED_URIS tracks per Liked Songs batch remove."
        }

        writeRequest(
            url = buildLikedSongsLibraryUrl(validTracks.map { it.uri }),
            method = "DELETE",
            accessToken = accessToken,
            jsonBody = null,
        )
    }

    /**
     * Checks whether the given Spotify track URIs are saved in the user's Liked Songs using the
     * 2026 `GET /v1/me/library/contains?uris=...` endpoint (up to 40 URIs per request).
     * Returns a map of URI -> isSaved.
     */
    suspend fun checkTracksInLikedSongsBatch(
        accessToken: String,
        uris: List<String>,
        onRateLimitWait: RateLimitWaitListener? = null,
    ): Map<String, Boolean> {
        val validUris = uris
            .filter { it.isNotBlank() && !it.startsWith("spotify:local:") }
            .distinct()
        if (validUris.isEmpty()) return emptyMap()

        val result = LinkedHashMap<String, Boolean>(validUris.size)
        val chunks = validUris.chunked(MAX_BATCH_LIKED_URIS)
        chunks.forEachIndexed { idx, chunk ->
            if (idx > 0) {
                delay(PAGE_PACE_DELAY_MS)
            }
            val flags = fetchJson(
                url = buildLikedSongsContainsUrl(chunk),
                accessToken = accessToken,
                onRateLimitWait = onRateLimitWait,
                parse = { booleanListAdapter.fromJson(it) },
            )
            chunk.forEachIndexed { i, uri ->
                result[uri] = flags.getOrNull(i) == true
            }
        }
        return result
    }

    /**
     * Removes a single item from a playlist using the 2026 endpoint:
     * `DELETE /v1/playlists/{playlist_id}/items` with `{"items": [{"uri": "..."}]}`.
     */
    suspend fun removeTrackFromPlaylist(
        accessToken: String,
        playlistId: String,
        track: NormalizedTrack,
    ): String? {
        val itemsJson = buildDeletePlaylistItemsJson(listOf(track.uri))
        val responseBody = writeRequestForBody(
            url = buildDeletePlaylistItemsUrl(playlistId),
            method = "DELETE",
            accessToken = accessToken,
            jsonBody = itemsJson,
        )
        return runCatching { snapshotResponseAdapter.fromJson(responseBody)?.snapshotId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Adds up to 100 non-local track URIs to a playlist in a single Spotify API call and returns
     * the resulting `snapshot_id`.
     */
    suspend fun addTracksToPlaylistBatch(
        accessToken: String,
        playlistId: String,
        uris: List<String>,
    ): String? {
        val validUris = uris.filter { it.isNotBlank() && !it.startsWith("spotify:local:") }
        if (validUris.isEmpty()) return null
        require(validUris.size <= MAX_BATCH_TRACK_URIS) {
            "Spotify allows at most $MAX_BATCH_TRACK_URIS URIs per batch add."
        }

        val encodedId = encodePathSegment(playlistId)
        val bodyJson = urisBodyAdapter.toJson(SpotifyUrisBodyDto(validUris))
        val responseBody = try {
            writeRequestForBody(
                url = "$SPOTIFY_API_BASE/playlists/$encodedId/items",
                method = "POST",
                accessToken = accessToken,
                jsonBody = bodyJson,
                reportNonBlockingError = false,
            )
        } catch (err: SpotifyApiException) {
            if (err.status == 404 || err.status == 405) {
                writeRequestForBody(
                    url = "$SPOTIFY_API_BASE/playlists/$encodedId/tracks",
                    method = "POST",
                    accessToken = accessToken,
                    jsonBody = bodyJson,
                )
            } else {
                throw err
            }
        }
        return runCatching { snapshotResponseAdapter.fromJson(responseBody)?.snapshotId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Removes up to 100 track URIs from a playlist in a single Spotify 2026 API call:
     * `DELETE /v1/playlists/{playlist_id}/items` with `{"items": [{"uri": "..."}]}`.
     */
    suspend fun removeTracksFromPlaylistBatch(
        accessToken: String,
        playlistId: String,
        uris: List<String>,
    ): String? {
        val validUris = uris.filter { it.isNotBlank() && !it.startsWith("spotify:local:") }
        if (validUris.isEmpty()) return null
        require(validUris.size <= MAX_BATCH_TRACK_URIS) {
            "Spotify allows at most $MAX_BATCH_TRACK_URIS URIs per batch remove."
        }

        val itemsJson = buildDeletePlaylistItemsJson(validUris)
        val responseBody = writeRequestForBody(
            url = buildDeletePlaylistItemsUrl(playlistId),
            method = "DELETE",
            accessToken = accessToken,
            jsonBody = itemsJson,
        )
        return runCatching { snapshotResponseAdapter.fromJson(responseBody)?.snapshotId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Phase 3: Reorders a playlist range in place WITHOUT passing `uris` (preserving `added_at`
     * timestamps on every track) and returns the new chained `snapshot_id`.
     */
    suspend fun reorderPlaylistItems(
        accessToken: String,
        playlistId: String,
        rangeStart: Int,
        insertBefore: Int,
        rangeLength: Int = 1,
        snapshotId: String? = null,
    ): String? {
        val encodedId = encodePathSegment(playlistId)
        val bodyJson = reorderItemsAdapter.toJson(
            SpotifyReorderItemsBodyDto(
                rangeStart = rangeStart,
                insertBefore = insertBefore,
                rangeLength = rangeLength,
                snapshotId = snapshotId?.takeIf { it.isNotBlank() },
            ),
        )
        val responseBody = try {
            writeRequestForBody(
                url = "$SPOTIFY_API_BASE/playlists/$encodedId/items",
                method = "PUT",
                accessToken = accessToken,
                jsonBody = bodyJson,
                reportNonBlockingError = false,
            )
        } catch (err: SpotifyApiException) {
            if (err.status == 404 || err.status == 405) {
                writeRequestForBody(
                    url = "$SPOTIFY_API_BASE/playlists/$encodedId/tracks",
                    method = "PUT",
                    accessToken = accessToken,
                    jsonBody = bodyJson,
                )
            } else {
                throw err
            }
        }
        return runCatching { snapshotResponseAdapter.fromJson(responseBody)?.snapshotId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private suspend fun <T> fetchJson(
        url: String,
        accessToken: String,
        onRateLimitWait: RateLimitWaitListener? = null,
        reportNonBlockingError: Boolean = true,
        parse: (String) -> T?,
    ): T {
        validateSpotifyApiUrl(url)
        statusTracker?.checkGateBeforeRequest(url, isWrite = false)
        var rateAttempt = 0
        var networkAttempt = 0
        while (true) {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .build()

            val result = try {
                withContext(Dispatchers.IO) {
                    okHttpClient.newCall(request).execute().use { response ->
                        val bodyStr = response.body?.string().orEmpty()
                        ResponseCapture(
                            code = response.code,
                            message = response.message,
                            body = bodyStr,
                            retryAfterHeader = response.header("Retry-After")
                                ?: response.header("X-Spotify-Retry-After"),
                        )
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (io: IOException) {
                if (networkAttempt < MAX_NETWORK_RETRIES) {
                    val backoffMs = NETWORK_RETRY_BACKOFF_MS[networkAttempt.coerceAtMost(NETWORK_RETRY_BACKOFF_MS.lastIndex)]
                    networkAttempt += 1
                    waitForNetwork?.invoke(NETWORK_RECOVERY_WAIT_MS)
                    delay(backoffMs)
                    continue
                }
                val netEx = SpotifyTransientNetworkException(
                    message = formatNetworkErrorMessage(io),
                    cause = io,
                )
                if (reportNonBlockingError) {
                    statusTracker?.recordEndpointError(
                        url = url,
                        status = null,
                        isNetworkError = true,
                        detailMessage = netEx.message.orEmpty(),
                    )
                }
                throw netEx
            }

            if (result.code == 429) {
                val parsed429 = parse429Response(result.retryAfterHeader, result.body)
                val waitSec = parsed429.retryAfterSeconds?.takeIf { it > 0L }
                if (parsed429.isQuotaExceeded || (waitSec != null && waitSec > MAX_INLINE_RETRY_AFTER_SEC)) {
                    val rateEx = buildRateLimitException(
                        isQuotaExceeded = parsed429.isQuotaExceeded,
                        retryAfterSeconds = waitSec,
                        apiMessage = parsed429.apiMessage,
                    )
                    statusTracker?.recordRateLimit(
                        url = url,
                        isQuotaExceeded = parsed429.isQuotaExceeded,
                        retryAfterSeconds = waitSec,
                        detailMessage = rateEx.message.orEmpty(),
                    )
                    throw rateEx
                }
                if (rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                    val inlineWaitSec = waitSec ?: DEFAULT_RETRY_AFTER_SEC
                    onRateLimitWait?.onRateLimitWait(inlineWaitSec, rateAttempt + 1, MAX_RATE_LIMIT_RETRIES)
                    delay(inlineWaitSec * 1000L)
                    rateAttempt += 1
                    continue
                }
                val rateEx = buildRateLimitException(
                    isQuotaExceeded = false,
                    retryAfterSeconds = waitSec,
                    apiMessage = parsed429.apiMessage,
                )
                statusTracker?.recordRateLimit(
                    url = url,
                    isQuotaExceeded = false,
                    retryAfterSeconds = waitSec,
                    detailMessage = rateEx.message.orEmpty(),
                )
                throw rateEx
            }

            throwIfErrorStatus(url, result, isWrite = false, reportNonBlockingError = reportNonBlockingError)
            statusTracker?.recordSuccess(url = url, isWrite = false)

            return parse(result.body)
                ?: throw SpotifyApiException("Unexpected empty Spotify response.", status = result.code)
        }
    }

    private suspend fun writeRequest(
        url: String,
        method: String,
        accessToken: String,
        jsonBody: String?,
        reportNonBlockingError: Boolean = true,
    ) {
        writeRequestForBody(url, method, accessToken, jsonBody, reportNonBlockingError)
    }

    private suspend fun writeRequestForBody(
        url: String,
        method: String,
        accessToken: String,
        jsonBody: String?,
        reportNonBlockingError: Boolean = true,
    ): String {
        validateSpotifyApiUrl(url)
        statusTracker?.checkGateBeforeRequest(url, isWrite = true)
        var rateAttempt = 0
        var networkAttempt = 0
        while (true) {
            val requestBody = when {
                jsonBody != null && jsonBody.isNotEmpty() -> jsonBody.toRequestBody(JSON_MEDIA_TYPE)
                method == "PUT" || method == "POST" -> "".toRequestBody(null)
                else -> null
            }

            val builder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")

            when (method) {
                "POST" -> builder.post(requestBody ?: "".toRequestBody(null))
                "PUT" -> builder.put(requestBody ?: "".toRequestBody(null))
                "DELETE" -> if (requestBody != null) builder.delete(requestBody) else builder.delete()
                else -> throw IllegalArgumentException("Unsupported HTTP method: $method")
            }

            val result = try {
                withContext(Dispatchers.IO) {
                    okHttpClient.newCall(builder.build()).execute().use { response ->
                        ResponseCapture(
                            code = response.code,
                            message = response.message,
                            body = response.body?.string().orEmpty(),
                            retryAfterHeader = response.header("Retry-After")
                                ?: response.header("X-Spotify-Retry-After"),
                        )
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (io: IOException) {
                // Only auto-retry writes when DNS/TCP never connected (safe against duplicate mutations)
                val safePreConnectFailure = io is UnknownHostException || io is ConnectException
                if (safePreConnectFailure && networkAttempt < MAX_NETWORK_RETRIES) {
                    val backoffMs = NETWORK_RETRY_BACKOFF_MS[networkAttempt.coerceAtMost(NETWORK_RETRY_BACKOFF_MS.lastIndex)]
                    networkAttempt += 1
                    waitForNetwork?.invoke(NETWORK_RECOVERY_WAIT_MS)
                    delay(backoffMs)
                    continue
                }
                val netEx = SpotifyTransientNetworkException(
                    message = formatNetworkErrorMessage(io),
                    cause = io,
                )
                if (reportNonBlockingError) {
                    statusTracker?.recordEndpointError(
                        url = url,
                        status = null,
                        isNetworkError = true,
                        detailMessage = netEx.message.orEmpty(),
                    )
                }
                throw netEx
            }

            if (result.code == 429) {
                val parsed429 = parse429Response(result.retryAfterHeader, result.body)
                val waitSec = parsed429.retryAfterSeconds?.takeIf { it > 0L }
                if (parsed429.isQuotaExceeded || (waitSec != null && waitSec > MAX_INLINE_RETRY_AFTER_SEC)) {
                    val rateEx = buildRateLimitException(
                        isQuotaExceeded = parsed429.isQuotaExceeded,
                        retryAfterSeconds = waitSec,
                        apiMessage = parsed429.apiMessage,
                    )
                    statusTracker?.recordRateLimit(
                        url = url,
                        isQuotaExceeded = parsed429.isQuotaExceeded,
                        retryAfterSeconds = waitSec,
                        detailMessage = rateEx.message.orEmpty(),
                    )
                    throw rateEx
                }
                if (rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                    val inlineWaitSec = waitSec ?: DEFAULT_RETRY_AFTER_SEC
                    delay(inlineWaitSec * 1000L)
                    rateAttempt += 1
                    continue
                }
                val rateEx = buildRateLimitException(
                    isQuotaExceeded = false,
                    retryAfterSeconds = waitSec,
                    apiMessage = parsed429.apiMessage,
                )
                statusTracker?.recordRateLimit(
                    url = url,
                    isQuotaExceeded = false,
                    retryAfterSeconds = waitSec,
                    detailMessage = rateEx.message.orEmpty(),
                )
                throw rateEx
            }

            throwIfErrorStatus(url, result, isWrite = true, reportNonBlockingError = reportNonBlockingError)
            statusTracker?.recordSuccess(url = url, isWrite = true)
            return result.body
        }
    }

    private fun throwIfErrorStatus(
        url: String,
        result: ResponseCapture,
        isWrite: Boolean,
        reportNonBlockingError: Boolean,
    ) {
        if (result.code in 200..299) return
        when (result.code) {
            401 -> {
                val msg = "Spotify authorization expired (401). Please reconnect your account in Settings."
                statusTracker?.recordAuthExpired(url = url, detailMessage = msg)
                throw SpotifyApiException(msg, status = 401)
            }
            403 -> {
                if (isWrite) {
                    onWritePermissionDenied?.invoke()
                }
                val msg = if (isWrite) {
                    "Missing edit permission (403). Reconnect Spotify to update permissions for playlist & library edits."
                } else {
                    "Spotify denied access (403). Ensure your account is added in the Spotify Dashboard and scopes are granted."
                }
                statusTracker?.recordAccessDenied(
                    url = url,
                    isWriteOnly = isWrite,
                    detailMessage = msg,
                )
                throw SpotifyApiException(msg, status = 403)
            }
            else -> {
                val apiMsg = runCatching { errorBodyAdapter.fromJson(result.body) }.getOrNull()
                    ?.let { it.error?.message ?: it.message }
                val detail = if (!apiMsg.isNullOrBlank()) {
                    "${result.code}: $apiMsg"
                } else {
                    "${result.code} ${result.message}".trim()
                }
                val msg = "Spotify API error ($detail)"
                if (reportNonBlockingError) {
                    statusTracker?.recordEndpointError(
                        url = url,
                        status = result.code,
                        isNetworkError = false,
                        detailMessage = msg,
                    )
                }
                throw SpotifyApiException(msg, status = result.code)
            }
        }
    }

    private fun parse429Response(retryAfterHeader: String?, body: String): Parsed429 {
        val retryAfterSec = parseRetryAfterHeader(retryAfterHeader)
        var isQuotaExceeded = false
        var apiMessage: String? = null

        val errBody = runCatching { errorBodyAdapter.fromJson(body) }.getOrNull()
        if (errBody != null) {
            val reason = errBody.error?.reason ?: errBody.reason
            apiMessage = errBody.error?.message ?: errBody.message
            if (
                reason.equals("QUOTA_EXCEEDED", ignoreCase = true) ||
                (apiMessage?.uppercase(Locale.US)?.contains("QUOTA_EXCEEDED") == true)
            ) {
                isQuotaExceeded = true
            }
        }
        return Parsed429(isQuotaExceeded, retryAfterSec, apiMessage)
    }

    private fun validateSpotifyApiUrl(rawUrl: String) {
        val parsed = rawUrl.toHttpUrlOrNull()
            ?: throw SpotifyApiException("Invalid Spotify API URL.")
        if (parsed.scheme != "https" || parsed.host != "api.spotify.com" || !parsed.encodedPath.startsWith("/v1/")) {
            throw SpotifyApiException("Blocked unexpected Spotify API URL.")
        }
    }

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment.trim(), Charsets.UTF_8.name()).replace("+", "%20")

    private data class ResponseCapture(
        val code: Int,
        val message: String,
        val body: String,
        val retryAfterHeader: String?,
    )

    private data class Parsed429(
        val isQuotaExceeded: Boolean,
        val retryAfterSeconds: Long?,
        val apiMessage: String?,
    )

    companion object {
        const val SPOTIFY_API_BASE = "https://api.spotify.com/v1"
        const val SPOTIFY_PAGE_LIMIT = 50
        const val PAGE_PACE_DELAY_MS = 150L
        private const val MAX_RATE_LIMIT_RETRIES = 3
        private const val DEFAULT_RETRY_AFTER_SEC = 2L
        private const val MAX_INLINE_RETRY_AFTER_SEC = 30L
        private const val MAX_NETWORK_RETRIES = 4
        private const val NETWORK_RECOVERY_WAIT_MS = 15_000L
        private val NETWORK_RETRY_BACKOFF_MS = longArrayOf(1_500L, 3_000L, 6_000L, 10_000L)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun isTransientNetworkError(err: Throwable): Boolean {
            var cur: Throwable? = err
            while (cur != null) {
                if (cur is SpotifyTransientNetworkException || cur is IOException) return true
                cur = cur.cause
            }
            return false
        }

        internal fun formatNetworkErrorMessage(io: IOException): String {
            val detail = io.message?.takeIf { it.isNotBlank() } ?: io.javaClass.simpleName
            return if (io is UnknownHostException) {
                "Connection to Spotify interrupted ($detail). Retries exhausted — check your network and try again."
            } else {
                "Network error contacting Spotify ($detail). Please try again."
            }
        }

        fun normalizeTrackDto(
            raw: SpotifyTrackDto?,
            entryIsLocal: Boolean? = null,
        ): NormalizedTrack? {
            if (raw == null) return null
            if (raw.type != null && raw.type != "track") return null

            val canonicalId = raw.id?.takeIf { it.isNotBlank() } ?: raw.uri?.takeIf { it.isNotBlank() }
                ?: return null

            val parsedArtistList = raw.artists
                ?.mapNotNull { it.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                .orEmpty()
            val artistNames = parsedArtistList
                .joinToString(", ")
                .takeIf { it.isNotEmpty() }
                ?: "Unknown Artist"
            val albumArtist = raw.album?.artists
                ?.firstOrNull { !it.name.isNullOrBlank() }
                ?.name
                ?.trim()
                ?: parsedArtistList.firstOrNull().orEmpty()

            val uri = raw.uri?.takeIf { it.isNotBlank() } ?: "spotify:track:$canonicalId"
            val isLocal = entryIsLocal == true || raw.isLocal == true || uri.startsWith("spotify:local:")

            val images = raw.album?.images.orEmpty()
            val albumImgUrl = images.lastOrNull { !it.url.isNullOrBlank() }?.url
                ?: images.firstOrNull { !it.url.isNullOrBlank() }?.url

            return NormalizedTrack(
                id = canonicalId,
                linkedFromId = raw.linkedFrom?.id?.takeIf { it.isNotBlank() },
                isrc = raw.externalIds?.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() },
                durationMs = raw.durationMs?.takeIf { it > 0L },
                isLocal = isLocal,
                name = raw.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Untitled Track",
                artists = artistNames,
                artistNames = parsedArtistList,
                albumName = raw.album?.name?.trim().orEmpty(),
                albumArtist = albumArtist,
                albumId = raw.album?.id?.trim()?.takeIf { it.isNotEmpty() },
                albumTotalTracks = raw.album?.totalTracks?.takeIf { it > 0 },
                albumType = raw.album?.albumType?.trim().orEmpty(),
                releaseYear = com.example.data.db.TrackEloEntity.parseReleaseYear(raw.album?.releaseDate),
                albumImageUrl = albumImgUrl,
                spotifyUrl = raw.externalUrls?.spotify?.takeIf { it.isNotBlank() },
                uri = uri,
            )
        }

        fun parseRetryAfterHeader(rawHeader: String?): Long? {
            val trimmed = rawHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            trimmed.toLongOrNull()?.let { asLong ->
                if (asLong > 0L) return asLong
            }
            val dateFormats = listOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy",
            )
            for (pattern in dateFormats) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                    }.parse(trimmed)
                }.getOrNull()
                if (parsed != null) {
                    val diffSec = ceil((parsed.time - System.currentTimeMillis()) / 1000.0).toLong()
                    if (diffSec > 0L) return diffSec
                }
            }
            return null
        }

        fun parseIso8601TimestampMs(raw: String?): Long? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                "yyyy-MM-dd'T'HH:mm:ssZ",
            )
            for (pattern in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(trimmed)
                }.getOrNull()
                if (parsed != null) return parsed.time
            }
            return null
        }

        fun formatRetryAfterDuration(totalSeconds: Long): String {
            val clamped = totalSeconds.coerceAtLeast(1L)
            val hours = clamped / 3600L
            val minutes = (clamped % 3600L) / 60L
            val seconds = clamped % 60L

            if (hours > 0L) {
                val hLabel = "$hours ${if (hours == 1L) "hour" else "hours"}"
                return if (minutes > 0L) {
                    "$hLabel $minutes ${if (minutes == 1L) "minute" else "minutes"}"
                } else {
                    hLabel
                }
            }

            if (minutes > 0L) {
                val mLabel = "$minutes ${if (minutes == 1L) "minute" else "minutes"}"
                return if (seconds > 0L && minutes < 10L) {
                    "$mLabel $seconds ${if (seconds == 1L) "second" else "seconds"}"
                } else {
                    mLabel
                }
            }

            return "$seconds ${if (seconds == 1L) "second" else "seconds"}"
        }

        fun formatResetClockTime(retryAfterSeconds: Long, nowMs: Long = System.currentTimeMillis()): String {
            val clamped = retryAfterSeconds.coerceAtLeast(1L)
            val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
            val resetMs = nowMs + clamped * 1000L
            val resetCal = Calendar.getInstance().apply { timeInMillis = resetMs }

            val sameDay = nowCal.get(Calendar.YEAR) == resetCal.get(Calendar.YEAR) &&
                nowCal.get(Calendar.DAY_OF_YEAR) == resetCal.get(Calendar.DAY_OF_YEAR)

            val pattern = if (sameDay) "h:mm a" else "EEE, h:mm a"
            return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(resetMs))
        }

        fun buildRateLimitException(
            isQuotaExceeded: Boolean,
            retryAfterSeconds: Long? = null,
            apiMessage: String? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): SpotifyRateLimitException {
            if (isQuotaExceeded) {
                val waitClause = if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
                    "Try again in ${formatRetryAfterDuration(retryAfterSeconds)} — resets around " +
                        "${formatResetClockTime(retryAfterSeconds, nowMs)} (Retry-After: ${retryAfterSeconds}s)."
                } else {
                    "${if (!apiMessage.isNullOrBlank()) "$apiMessage. " else ""}Please try again later once Spotify resets your quota window."
                }
                return SpotifyRateLimitException(
                    message = "Spotify API quota exceeded (429 QUOTA_EXCEEDED). $waitClause",
                    isQuotaExceeded = true,
                    retryAfterSeconds = retryAfterSeconds,
                )
            }

            val waitClause = if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
                "Wait ${formatRetryAfterDuration(retryAfterSeconds)} — resets around ${formatResetClockTime(retryAfterSeconds, nowMs)}."
            } else {
                "Wait a moment before retrying."
            }
            val detail = if (!apiMessage.isNullOrBlank()) " $apiMessage." else ""
            return SpotifyRateLimitException(
                message = "Spotify rate limit reached (429 Too Many Requests).$detail $waitClause",
                isQuotaExceeded = false,
                retryAfterSeconds = retryAfterSeconds,
            )
        }

        const val MAX_BATCH_TRACK_URIS = 100
        const val MAX_BATCH_LIKED_URIS = 40
        const val MAX_BATCH_TRACK_LOOKUP = 50
        const val MAX_SEARCH_LIMIT = 10
    }
}
