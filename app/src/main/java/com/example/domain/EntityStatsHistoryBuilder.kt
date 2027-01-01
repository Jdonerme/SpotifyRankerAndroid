package com.example.domain

import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import java.util.Locale
import kotlin.math.abs

data class EntityEloHistorySummary(
    val points: List<EloHistoryPoint>,
    val peakElo: Double,
    val peakEloAt: Long?,
    val startingElo: Double,
)

/**
 * Pure domain builder for Favorite Album & Favorite Artist Stats deep-dive data:
 * - Reconstructs chronological Elo trajectory and Career Peak Elo from `entity_comparison_log`
 *   via backward delta replay (zero Room schema migration required).
 * - Resolves library tracks, top genres, and release year / era spans for any Album or Artist.
 * - Evaluates Stats Lookup search queries (supporting plain text and `album:` / `artist:` / `genre:` tags).
 */
object EntityStatsHistoryBuilder {
    const val MAX_ENTITY_HISTORY_POINTS = 48
    private const val ONE_DAY_MS = 86_400_000L

    fun buildHistory(
        entity: FavoriteEntityElo,
        logs: List<EntityComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
    ): EntityEloHistorySummary {
        val orderedLogs = logs.sortedWith(
            compareBy<EntityComparisonLogEntity> { it.createdAt }.thenBy { it.id },
        )

        val groupedByTs = LinkedHashMap<Long, Double>()
        for (log in orderedLogs) {
            val delta = when (entity.entityKey) {
                log.winnerEntityKey -> log.winnerEloDelta
                log.loserEntityKey -> log.loserEloDelta
                else -> continue
            }
            if (!delta.isFinite() || delta == 0.0) continue
            groupedByTs[log.createdAt] = (groupedByTs[log.createdAt] ?: 0.0) + delta
        }

        val reconstructed = ArrayList<EloHistoryPoint>()
        val startingElo: Double
        if (groupedByTs.isNotEmpty()) {
            val entries = groupedByTs.entries.toList()
            var runningElo = entity.elo
            val reversed = ArrayList<EloHistoryPoint>(entries.size + 1)
            for (i in entries.indices.reversed()) {
                val (ts, delta) = entries[i]
                reversed.add(EloHistoryPoint(timestampMs = ts, elo = runningElo))
                runningElo -= delta
            }
            startingElo = runningElo
            val earliestTs = (entries.first().key - ONE_DAY_MS).coerceAtLeast(1L)
            reversed.add(EloHistoryPoint(timestampMs = earliestTs, elo = startingElo))
            reconstructed.addAll(reversed.reversed())
        } else {
            val anchorTs = entity.updatedAt.takeIf { it > 0L } ?: nowMs
            startingElo = if (abs(entity.baseElo - entity.elo) >= 1.0) entity.baseElo else entity.elo
            if (abs(startingElo - entity.elo) >= 1.0) {
                reconstructed.add(
                    EloHistoryPoint(
                        timestampMs = (anchorTs - ONE_DAY_MS).coerceAtLeast(1L),
                        elo = startingElo,
                    ),
                )
            }
            reconstructed.add(EloHistoryPoint(timestampMs = anchorTs, elo = entity.elo))
        }

        val bestPoint = reconstructed.maxByOrNull { it.elo }
        val peakElo = maxOf(bestPoint?.elo ?: entity.elo, entity.elo)
        val peakEloAt = when {
            bestPoint != null && bestPoint.elo >= entity.elo - 0.05 -> bestPoint.timestampMs
            else -> entity.updatedAt.takeIf { it > 0L } ?: nowMs
        }

        val downsampled = TrackPeakTracker.downsamplePreservingExtremes(
            sortedPoints = reconstructed,
            maxPoints = MAX_ENTITY_HISTORY_POINTS,
        )
        return EntityEloHistorySummary(
            points = downsampled,
            peakElo = peakElo,
            peakEloAt = peakEloAt,
            startingElo = startingElo,
        )
    }

    /**
     * Returns all library tracks belonging to [entity], sorted by Pure Elo descending.
     * For Albums, cross-edition duplicates are collapsed using [EntityScoreCalculator.deduplicateAlbumTracks].
     */
    fun tracksForEntity(
        entity: FavoriteEntityElo,
        libraryTracks: List<TrackEloEntity>,
    ): List<TrackEloEntity> {
        val matched = when (entity.type) {
            FavoriteEntityType.ALBUM -> {
                val raw = libraryTracks.filter { track ->
                    FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) == entity.entityKey
                }
                EntityScoreCalculator.deduplicateAlbumTracks(raw)
            }
            FavoriteEntityType.ARTIST -> {
                libraryTracks.filter { track ->
                    FavoriteEntityNormalizer.extractCreditedArtists(track).any { credited ->
                        FavoriteEntityNormalizer.canonicalArtistKey(credited) == entity.entityKey
                    }
                }
            }
        }
        return matched.sortedWith(
            compareByDescending<TrackEloEntity> { it.elo }
                .thenBy { it.title.lowercase(Locale.US) },
        )
    }

    fun aggregateTopGenres(
        tracks: List<TrackEloEntity>,
        limit: Int = 6,
    ): List<String> {
        if (tracks.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (track in tracks) {
            for (genre in track.parsedGenres()) {
                val norm = genre.trim().lowercase(Locale.US)
                if (norm.isBlank()) continue
                val existing = counts[norm]
                if (existing == null) {
                    counts[norm] = genre.trim() to 1
                } else {
                    counts[norm] = existing.first to (existing.second + 1)
                }
            }
        }
        return counts.values
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.US) })
            .take(limit)
            .map { it.first }
    }

    fun aggregateTopWriters(
        tracks: List<TrackEloEntity>,
        limit: Int = 8,
    ): List<String> = aggregateCountedStrings(tracks, limit) { it.parsedSongwriters() }

    fun aggregateTopProducers(
        tracks: List<TrackEloEntity>,
        limit: Int = 8,
    ): List<String> = aggregateCountedStrings(tracks, limit) { it.parsedProducers() }

    private fun aggregateCountedStrings(
        tracks: List<TrackEloEntity>,
        limit: Int,
        extractor: (TrackEloEntity) -> List<String>,
    ): List<String> {
        if (tracks.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (track in tracks) {
            for (value in extractor(track)) {
                val norm = value.trim().lowercase(Locale.US)
                if (norm.isBlank()) continue
                val existing = counts[norm]
                if (existing == null) {
                    counts[norm] = value.trim() to 1
                } else {
                    counts[norm] = existing.first to (existing.second + 1)
                }
            }
        }
        return counts.values
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.US) })
            .take(limit)
            .map { it.first }
    }

    fun releaseYearLabel(
        tracks: List<TrackEloEntity>,
        isAlbum: Boolean,
    ): String? {
        val years = tracks.mapNotNull { it.releaseYear?.takeIf { y -> y in 1900..2100 } }
        if (years.isEmpty()) return null
        return if (isAlbum) {
            // Prefer the most frequent release year across album tracks (fallback to earliest)
            years.groupingBy { it }.eachCount()
                .entries
                .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
                .first()
                .key
                .toString()
        } else {
            val minYear = years.min()
            val maxYear = years.max()
            if (minYear == maxYear) "$minYear" else "$minYear–$maxYear"
        }
    }

    /**
     * Matches a Favorite Album or Favorite Artist against a user search query across Album/Artist
     * Leaderboards and Stats Lookup.
     * Supports plain free-text tokens as well as `album:`, `artist:`, `genre:`, `writer:`,
     * `producer:`, `credit:`, and `year:` tags.
     */
    fun matchesEntityQuery(
        entity: FavoriteEntityElo,
        rawQuery: String,
        entityGenres: List<String> = emptyList(),
        entityWriters: List<String> = emptyList(),
        entityProducers: List<String> = emptyList(),
        entityYears: Set<Int> = emptySet(),
    ): Boolean {
        val parsed = TrackSearchQuery.parse(rawQuery)
        if (parsed.isEmpty) return true

        val isAlbum = entity.type == FavoriteEntityType.ALBUM
        val nameNorm = entity.displayName.lowercase(Locale.US)
        val subtitleNorm = entity.subtitle.lowercase(Locale.US)
        val repTrackNorm = entity.representativeTrackTitle?.lowercase(Locale.US).orEmpty()
        val genresNorm = entityGenres.map { it.lowercase(Locale.US) }
        val writersNorm = entityWriters.map { it.lowercase(Locale.US) }
        val producersNorm = entityProducers.map { it.lowercase(Locale.US) }

        for (filter in parsed.tagFilters) {
            val matched = when (filter.field) {
                TrackSearchQuery.Field.ALBUM -> isAlbum && nameNorm.contains(filter.value)
                TrackSearchQuery.Field.ARTIST -> if (isAlbum) {
                    subtitleNorm.contains(filter.value)
                } else {
                    nameNorm.contains(filter.value)
                }
                TrackSearchQuery.Field.GENRE -> genresNorm.any { it.contains(filter.value) }
                TrackSearchQuery.Field.WRITER -> writersNorm.any { it.contains(filter.value) }
                TrackSearchQuery.Field.PRODUCER -> producersNorm.any { it.contains(filter.value) }
                TrackSearchQuery.Field.CREDIT ->
                    writersNorm.any { it.contains(filter.value) } ||
                        producersNorm.any { it.contains(filter.value) }
                TrackSearchQuery.Field.YEAR ->
                    entityYears.any { yr -> TrackSearchQuery.matchesYear(yr, filter.value) }
                TrackSearchQuery.Field.TITLE -> false
            }
            if (!matched) return false
        }

        if (parsed.freeTextTerms.isNotEmpty()) {
            fun anyFieldContains(needle: String): Boolean =
                nameNorm.contains(needle) ||
                    subtitleNorm.contains(needle) ||
                    repTrackNorm.contains(needle) ||
                    genresNorm.any { it.contains(needle) } ||
                    writersNorm.any { it.contains(needle) } ||
                    producersNorm.any { it.contains(needle) }

            for (term in parsed.freeTextTerms) {
                if (anyFieldContains(term)) continue
                val words = term.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.size <= 1 || !words.all { anyFieldContains(it) }) {
                    return false
                }
            }
        }

        return true
    }
}
