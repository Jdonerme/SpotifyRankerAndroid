package com.example.domain

import com.example.data.db.TrackEloEntity

data class PlaybackMetadata(
    val rawId: String? = null,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long = 0L,
) {
    val spotifyTrackId: String?
        get() = OfflinePlayMatcher.extractSpotifyTrackId(rawId)

    val stableKey: String
        get() = spotifyTrackId?.let { "id:$it" }
            ?: "meta:${FavoriteEntityNormalizer.normalizeTrackTitleKey(title)}|${FavoriteEntityNormalizer.normalizeToken(artist)}"

    val displayLabel: String
        get() = if (artist.isNotBlank()) "$title — $artist" else title
}

data class QualifiedPlay(
    val metadata: PlaybackMetadata,
    val playedAtMs: Long,
)

data class FinalizedPlayTimestamp(
    val metadata: PlaybackMetadata,
    val originalPlayedAtMs: Long,
    val finishedAtMs: Long,
)

data class TrackerStepResult(
    val qualifiedPlay: QualifiedPlay? = null,
    val finalizedTimestamp: FinalizedPlayTimestamp? = null,
)

/**
 * Pure matching & play-threshold state machine shared by local offline play loggers.
 *
 * Uses Unicode-safe normalization from [FavoriteEntityNormalizer] so CJK titles/artists and
 * edition suffixes (e.g., "Remastered", "Deluxe") match cleanly against the Room library.
 *
 * Timestamp alignment strategy:
 * - When a spin crosses [minPlayThresholdMs] (≥30s, or 50% for short tracks), [QualifiedPlay]
 *   emits immediately so mid-song stops/crashes never lose a play.
 * - When that spin actually finishes, transitions to another track, stops, or restarts,
 *   [FinalizedPlayTimestamp] emits so the saved row's `playedAt` is updated to the true end
 *   time—matching Spotify's `/recently-played` `played_at` timestamp within seconds for accurate
 *   ±45s deduplication even hours later.
 */
object OfflinePlayMatcher {

    const val DEFAULT_MIN_PLAY_MS = 30_000L
    const val REPLAY_SEEK_RESET_THRESHOLD_MS = 10_000L
    private const val MAX_SINGLE_TICK_MS = 10 * 60_000L // Cap wall-clock jumps after sleep/doze

    private val SPOTIFY_TRACK_URI_REGEX = Regex("""^spotify:track:([A-Za-z0-9]{10,40})$""")

    fun extractSpotifyTrackId(rawId: String?): String? {
        val trimmed = rawId?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val match = SPOTIFY_TRACK_URI_REGEX.matchEntire(trimmed)
        if (match != null) return match.groupValues[1]
        return null
    }

    fun minPlayThresholdMs(durationMs: Long): Long {
        if (durationMs <= 0L) return DEFAULT_MIN_PLAY_MS
        return minOf(DEFAULT_MIN_PLAY_MS, (durationMs / 2L).coerceAtLeast(5_000L))
    }

    /**
     * Matches local playback metadata to a seeded [TrackEloEntity]:
     * 1. Exact Spotify track ID match when available.
     * 2. Normalized title match (edition-stripped) + credited artist match.
     * 3. Disambiguates ties by normalized album match, then higher matchCount / deterministic trackId.
     */
    fun matchTrack(
        metadata: PlaybackMetadata,
        catalog: List<TrackEloEntity>,
    ): TrackEloEntity? {
        if (catalog.isEmpty()) return null

        val exactId = metadata.spotifyTrackId
        if (exactId != null) {
            catalog.firstOrNull { it.trackId == exactId }?.let { return it }
        }

        val targetTitleKey = FavoriteEntityNormalizer.normalizeTrackTitleKey(metadata.title)
        val rawTitleNorm = FavoriteEntityNormalizer.normalizeToken(metadata.title)
        if (targetTitleKey.isEmpty() && rawTitleNorm.isEmpty()) return null

        val targetArtistNorm = FavoriteEntityNormalizer.normalizeToken(metadata.artist)
        val targetArtists = FavoriteEntityNormalizer.splitLegacyArtistString(metadata.artist)
            .map { FavoriteEntityNormalizer.normalizeToken(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        if (targetArtistNorm.isEmpty() && targetArtists.isEmpty()) return null

        val rawCandidates = catalog.filter { entity ->
            val entityTitleKey = FavoriteEntityNormalizer.normalizeTrackTitleKey(entity.title)
            val entityTitleNorm = FavoriteEntityNormalizer.normalizeToken(entity.title)
            val titleMatches = (targetTitleKey.isNotEmpty() && entityTitleKey == targetTitleKey) ||
                (rawTitleNorm.isNotEmpty() && entityTitleNorm == rawTitleNorm)
            if (!titleMatches) return@filter false

            val entityArtists = FavoriteEntityNormalizer.extractCreditedArtists(entity)
                .map { FavoriteEntityNormalizer.normalizeToken(it) }
                .filter { it.isNotEmpty() }
                .toSet()
            val entityArtistRawNorm = FavoriteEntityNormalizer.normalizeToken(entity.artist)

            (targetArtistNorm.isNotEmpty() && (entityArtistRawNorm == targetArtistNorm || targetArtistNorm in entityArtists)) ||
                (targetArtists.isNotEmpty() && entityArtists.any { it in targetArtists })
        }

        val candidates = if (rawCandidates.any { !VersionDuplicateDetector.isLocalTrack(it) }) {
            rawCandidates
        } else {
            val targetMirrorKeys = VersionDuplicateDetector.buildLocalMirrorKeys(metadata.artist, metadata.title).toSet()
            if (targetMirrorKeys.isEmpty()) {
                rawCandidates
            } else {
                val mirrorMatches = catalog.filter { entity ->
                    VersionDuplicateDetector.buildLocalMirrorKeys(entity).any { it in targetMirrorKeys }
                }
                (rawCandidates + mirrorMatches).distinctBy { it.trackId }
            }
        }

        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first()

        // Prefer non-local Spotify tracks over local file duplicates if both exist in catalog
        val nonLocalCandidates = candidates.filterNot { VersionDuplicateDetector.isLocalTrack(it) }
        val preferredPool = if (nonLocalCandidates.isNotEmpty()) nonLocalCandidates else candidates
        if (preferredPool.size == 1) return preferredPool.first()

        val targetAlbumNorm = metadata.album
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { FavoriteEntityNormalizer.normalizeToken(FavoriteEntityNormalizer.stripEditionSuffixes(it)) }

        if (!targetAlbumNorm.isNullOrEmpty()) {
            val albumMatches = preferredPool.filter { entity ->
                val entityAlbum = entity.albumName?.trim()?.takeIf { it.isNotEmpty() } ?: return@filter false
                val entityAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                    FavoriteEntityNormalizer.stripEditionSuffixes(entityAlbum),
                )
                entityAlbumNorm == targetAlbumNorm
            }
            if (albumMatches.isNotEmpty()) {
                return albumMatches.maxWithOrNull(
                    compareBy<TrackEloEntity> { it.matchCount }
                        .thenByDescending { it.elo }
                        .thenBy { it.trackId },
                )
            }
        }

        return preferredPool.maxWithOrNull(
            compareBy<TrackEloEntity> { it.matchCount }
                .thenByDescending { it.elo }
                .thenBy { it.trackId },
        )
    }

    /**
     * Stateful play qualifier with completion-timestamp finalization:
     * - Accumulates actual playing time across pause/resume events.
     * - Emits [QualifiedPlay] once per spin after [minPlayThresholdMs] (≥30s, or 50% for short tracks).
     * - Emits [FinalizedPlayTimestamp] when the qualified spin finishes / transitions / stops / restarts,
     *   updating the stored timestamp to match Spotify's end-of-track `played_at`.
     */
    class PlaybackSessionTracker {
        private var currentTrack: PlaybackMetadata? = null
        private var isPlaying: Boolean = false
        private var accumulatedPlayedMs: Long = 0L
        private var lastTickAtMs: Long? = null
        private var lastPositionMs: Long? = null
        private var loggedAtMs: Long? = null
        private var lastFinalizedAtMs: Long? = null

        fun onMetadataChanged(metadata: PlaybackMetadata, eventAtMs: Long): TrackerStepResult {
            if (metadata.title.isBlank()) return TrackerStepResult()

            val existing = currentTrack
            if (existing != null && existing.stableKey == metadata.stableKey) {
                if (metadata.durationMs > 0L || !metadata.album.isNullOrBlank()) {
                    currentTrack = existing.copy(
                        durationMs = if (existing.durationMs > 0L) existing.durationMs else metadata.durationMs,
                        album = existing.album ?: metadata.album,
                    )
                }
                return TrackerStepResult(qualifiedPlay = maybeEmitQualified(eventAtMs))
            }

            // Advance previous track time and either emit qualified (at finish) or finalize timestamp.
            val prevQualified = advanceAndMaybeEmit(eventAtMs)
            val prevFinalized = finalizeCurrentSpin(eventAtMs)

            currentTrack = metadata
            accumulatedPlayedMs = 0L
            lastTickAtMs = eventAtMs
            lastPositionMs = 0L
            loggedAtMs = null
            lastFinalizedAtMs = null
            return TrackerStepResult(
                qualifiedPlay = prevQualified,
                finalizedTimestamp = prevFinalized,
            )
        }

        fun onPlaybackStateChanged(
            playing: Boolean,
            positionMs: Long?,
            eventAtMs: Long,
        ): TrackerStepResult {
            val qualifiedBefore = advanceAndMaybeEmit(eventAtMs)
            var finalized: FinalizedPlayTimestamp? = null

            // Detect repeat / manual restart after a spin was already logged.
            val prevPos = lastPositionMs
            val isRestart = loggedAtMs != null && positionMs != null && prevPos != null &&
                prevPos - positionMs > REPLAY_SEEK_RESET_THRESHOLD_MS &&
                positionMs < REPLAY_SEEK_RESET_THRESHOLD_MS

            if (isRestart) {
                finalized = finalizeCurrentSpin(eventAtMs)
                accumulatedPlayedMs = 0L
                loggedAtMs = null
                lastFinalizedAtMs = null
            } else if (!playing && loggedAtMs != null) {
                // Keep timestamp fresh whenever user pauses after qualifying (in case playback never resumes).
                finalized = finalizeCurrentSpin(eventAtMs)
            }

            isPlaying = playing
            lastTickAtMs = eventAtMs
            if (positionMs != null) {
                lastPositionMs = positionMs
            }

            val qualifiedAfter = if (!playing) null else (qualifiedBefore ?: maybeEmitQualified(eventAtMs))
            return TrackerStepResult(
                qualifiedPlay = qualifiedAfter,
                finalizedTimestamp = finalized,
            )
        }

        fun onStopped(eventAtMs: Long): TrackerStepResult {
            val qualified = advanceAndMaybeEmit(eventAtMs)
            val finalized = finalizeCurrentSpin(eventAtMs)
            reset()
            return TrackerStepResult(qualifiedPlay = qualified, finalizedTimestamp = finalized)
        }

        fun flushNow(nowMs: Long): QualifiedPlay? = advanceAndMaybeEmit(nowMs)

        fun remainingUntilQualifyMs(nowMs: Long): Long? {
            val track = currentTrack ?: return null
            if (!isPlaying || loggedAtMs != null) return null
            val last = lastTickAtMs ?: return null
            val delta = (nowMs - last).coerceIn(0L, MAX_SINGLE_TICK_MS)
            val threshold = minPlayThresholdMs(track.durationMs)
            return (threshold - (accumulatedPlayedMs + delta)).coerceAtLeast(0L)
        }

        fun reset() {
            currentTrack = null
            isPlaying = false
            accumulatedPlayedMs = 0L
            lastTickAtMs = null
            lastPositionMs = null
            loggedAtMs = null
            lastFinalizedAtMs = null
        }

        private fun advanceAndMaybeEmit(nowMs: Long): QualifiedPlay? {
            val last = lastTickAtMs
            if (isPlaying && last != null && currentTrack != null) {
                val delta = (nowMs - last).coerceIn(0L, MAX_SINGLE_TICK_MS)
                accumulatedPlayedMs += delta
                lastPositionMs = lastPositionMs?.plus(delta)
            }
            lastTickAtMs = nowMs
            return maybeEmitQualified(nowMs)
        }

        private fun maybeEmitQualified(nowMs: Long): QualifiedPlay? {
            val track = currentTrack ?: return null
            if (loggedAtMs != null) return null
            val threshold = minPlayThresholdMs(track.durationMs)
            if (accumulatedPlayedMs < threshold) return null

            loggedAtMs = nowMs
            lastFinalizedAtMs = nowMs
            return QualifiedPlay(metadata = track, playedAtMs = nowMs)
        }

        private fun finalizeCurrentSpin(endMs: Long): FinalizedPlayTimestamp? {
            val track = currentTrack ?: return null
            val original = loggedAtMs ?: return null
            val prevEnd = lastFinalizedAtMs ?: original
            if (endMs <= prevEnd) return null
            lastFinalizedAtMs = endMs
            return FinalizedPlayTimestamp(
                metadata = track,
                originalPlayedAtMs = prevEnd,
                finishedAtMs = endMs,
            )
        }
    }
}
