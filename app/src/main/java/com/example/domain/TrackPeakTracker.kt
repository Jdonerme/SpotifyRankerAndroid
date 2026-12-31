package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class EloHistoryPoint(
    val timestampMs: Long,
    val elo: Double,
)

/**
 * Maintains persistent per-song career records (`peakElo`, `peakEloAt`, `peakRank`, `peakRankAt`)
 * and a compact bounded Elo history trail (`eloHistorySerialized`, max 32 checkpoints) so song
 * peaks and sparkline trajectories survive comparison-log pruning and backup/restore cycles.
 */
object TrackPeakTracker {
    const val MAX_HISTORY_POINTS = 32
    private const val COALESCE_WINDOW_MS = 60_000L // Merge rapid multi-pair updates within 1 min

    fun parseHistory(serialized: String?): List<EloHistoryPoint> {
        if (serialized.isNullOrBlank()) return emptyList()
        val result = ArrayList<EloHistoryPoint>()
        for (token in serialized.split(';')) {
            val idx = token.indexOf(':')
            if (idx <= 0 || idx >= token.lastIndex) continue
            val ts = token.substring(0, idx).toLongOrNull() ?: continue
            val elo = token.substring(idx + 1).toDoubleOrNull() ?: continue
            if (!elo.isFinite()) continue
            result.add(EloHistoryPoint(timestampMs = ts, elo = elo))
        }
        return result.sortedBy { it.timestampMs }
    }

    fun encodeHistory(points: List<EloHistoryPoint>): String? {
        if (points.isEmpty()) return null
        val bounded = downsamplePreservingExtremes(points.sortedBy { it.timestampMs }, MAX_HISTORY_POINTS)
        return bounded.joinToString(";") { pt ->
            val rounded = (pt.elo * 10.0).roundToInt() / 10.0
            "${pt.timestampMs}:${String.format(Locale.US, "%.1f", rounded)}"
        }
    }

    /**
     * Downsamples a chronological series to at most [maxPoints] while always preserving:
     * - the very first point (career start)
     * - the all-time highest peak point
     * - the all-time lowest trough point
     * - the most recent point (current Elo)
     */
    fun downsamplePreservingExtremes(
        sortedPoints: List<EloHistoryPoint>,
        maxPoints: Int = MAX_HISTORY_POINTS,
    ): List<EloHistoryPoint> {
        if (sortedPoints.size <= maxPoints || maxPoints < 4) return sortedPoints

        val mustKeep = LinkedHashSet<Int>()
        mustKeep.add(0)
        mustKeep.add(sortedPoints.lastIndex)
        val peakIdx = sortedPoints.indices.maxByOrNull { sortedPoints[it].elo } ?: 0
        val troughIdx = sortedPoints.indices.minByOrNull { sortedPoints[it].elo } ?: 0
        mustKeep.add(peakIdx)
        mustKeep.add(troughIdx)

        val remainingBudget = (maxPoints - mustKeep.size).coerceAtLeast(0)
        if (remainingBudget > 0) {
            val step = (sortedPoints.size - 1).toDouble() / (remainingBudget + 1).toDouble()
            for (k in 1..remainingBudget) {
                val candidate = (k * step).roundToInt().coerceIn(0, sortedPoints.lastIndex)
                mustKeep.add(candidate)
            }
        }
        // Fill any leftover slots evenly if duplicates collided with mustKeep
        var cursor = sortedPoints.lastIndex - 1
        while (mustKeep.size < maxPoints && cursor > 0) {
            mustKeep.add(cursor)
            cursor--
        }

        return mustKeep.sorted().map { sortedPoints[it] }
    }

    /**
     * Updates a track's `peakElo`, `peakEloAt`, and compact `eloHistorySerialized` after a rating
     * change. Preserves prior higher peaks and coalesces sub-minute rapid updates cleanly.
     */
    fun withRecordedRating(
        track: TrackEloEntity,
        nowMs: Long = track.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
    ): TrackEloEntity {
        val currentPeak = track.peakElo
        val isNewPeak = currentPeak == null || track.elo >= currentPeak - 0.05
        val nextPeakElo = if (currentPeak == null || track.elo > currentPeak) track.elo else currentPeak
        val nextPeakAt = when {
            currentPeak == null -> nowMs
            track.elo > currentPeak + 0.05 -> nowMs
            else -> track.peakEloAt ?: nowMs
        }

        val existing = parseHistory(track.eloHistorySerialized).toMutableList()
        if (existing.isEmpty()) {
            // Seed starting anchor if the track has already moved away from baseElo
            val startElo = if (abs(track.baseElo - track.elo) >= 1.0) track.baseElo else track.elo
            val startTs = (nowMs - 86_400_000L).coerceAtLeast(1L)
            if (abs(startElo - track.elo) >= 1.0) {
                existing.add(EloHistoryPoint(timestampMs = startTs, elo = startElo))
            }
            existing.add(EloHistoryPoint(timestampMs = nowMs, elo = track.elo))
        } else {
            val last = existing.last()
            if (abs(nowMs - last.timestampMs) <= COALESCE_WINDOW_MS) {
                existing[existing.lastIndex] = EloHistoryPoint(
                    timestampMs = maxOf(nowMs, last.timestampMs),
                    elo = track.elo,
                )
            } else if (abs(track.elo - last.elo) >= 0.25 || isNewPeak) {
                existing.add(EloHistoryPoint(timestampMs = maxOf(nowMs, last.timestampMs + 1L), elo = track.elo))
            }
        }

        return track.copy(
            peakElo = nextPeakElo,
            peakEloAt = nextPeakAt,
            eloHistorySerialized = encodeHistory(existing),
        )
    }

    /**
     * Reconstructs historical peak Elo, initial peak Rank, and Elo sparkline points for existing
     * tracks upgrading from DB v8 -> v9 by walking persisted comparison logs backwards from each
     * track's current Elo. Returns only the tracks that need updating.
     */
    fun backfillTracksNeedingPeaks(
        tracks: List<TrackEloEntity>,
        logs: List<ComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<TrackEloEntity> {
        if (tracks.isEmpty()) return emptyList()

        // Compute current global leaderboard ranks (1-indexed, descending Elo)
        val sortedByElo = tracks.sortedWith(
            compareByDescending<TrackEloEntity> { it.elo }
                .thenBy { it.tier1Position ?: Int.MAX_VALUE }
                .thenBy { it.title.lowercase(Locale.US) },
        )
        val currentRankById = HashMap<String, Int>(tracks.size)
        sortedByElo.forEachIndexed { idx, t -> currentRankById[t.trackId] = idx + 1 }

        // Group comparison logs by trackId (ascending time)
        val logsByTrack = HashMap<String, MutableList<Pair<Long, Double>>>()
        val orderedLogs = logs.sortedWith(compareBy<ComparisonLogEntity> { it.createdAt }.thenBy { it.id })
        for (log in orderedLogs) {
            if (log.winnerEloDelta != 0.0) {
                logsByTrack.getOrPut(log.winnerTrackId) { mutableListOf() }
                    .add(log.createdAt to log.winnerEloDelta)
            }
            if (log.loserEloDelta != 0.0) {
                logsByTrack.getOrPut(log.loserTrackId) { mutableListOf() }
                    .add(log.createdAt to log.loserEloDelta)
            }
        }

        val updated = ArrayList<TrackEloEntity>()
        for (track in tracks) {
            val needsPeakElo = track.peakElo == null
            val needsHistory = track.eloHistorySerialized.isNullOrBlank()
            if (!needsPeakElo && !needsHistory) continue

            val trackEvents = logsByTrack[track.trackId].orEmpty()
            val reconstructedPoints = ArrayList<EloHistoryPoint>()
            if (trackEvents.isNotEmpty()) {
                // Coalesce batch deltas at the exact same timestamp, then walk backwards from current elo
                val groupedByTs = LinkedHashMap<Long, Double>()
                for ((ts, delta) in trackEvents) {
                    groupedByTs[ts] = (groupedByTs[ts] ?: 0.0) + delta
                }
                val entries = groupedByTs.entries.toList()
                var runningElo = track.elo
                val reversedPoints = ArrayList<EloHistoryPoint>(entries.size + 1)
                for (i in entries.indices.reversed()) {
                    val (ts, delta) = entries[i]
                    reversedPoints.add(EloHistoryPoint(timestampMs = ts, elo = runningElo))
                    runningElo -= delta
                }
                val earliestTs = (entries.first().key - 86_400_000L).coerceAtLeast(1L)
                reversedPoints.add(EloHistoryPoint(timestampMs = earliestTs, elo = runningElo))
                reconstructedPoints.addAll(reversedPoints.reversed())
            } else {
                val baseTs = (track.updatedAt - 86_400_000L).coerceAtLeast(1L)
                if (abs(track.baseElo - track.elo) >= 1.0) {
                    reconstructedPoints.add(EloHistoryPoint(timestampMs = baseTs, elo = track.baseElo))
                }
                reconstructedPoints.add(
                    EloHistoryPoint(
                        timestampMs = track.updatedAt.takeIf { it > 0L } ?: nowMs,
                        elo = track.elo,
                    ),
                )
            }

            val bestPoint = reconstructedPoints.maxByOrNull { it.elo }
            val computedPeakElo = maxOf(track.peakElo ?: Double.NEGATIVE_INFINITY, bestPoint?.elo ?: track.elo, track.elo)
            val computedPeakAt = when {
                track.peakElo != null && track.peakElo >= computedPeakElo - 0.05 -> track.peakEloAt ?: nowMs
                bestPoint != null && bestPoint.elo >= track.elo - 0.05 -> bestPoint.timestampMs
                else -> track.updatedAt.takeIf { it > 0L } ?: nowMs
            }

            // Only backfill peakRank when the track is currently at its all-time peak;
            // for tracks that peaked earlier and dropped, we don't know their historical rank
            // and shouldn't mislabel their current post-drop rank as their peak rank.
            val isCurrentlyAtPeak = (computedPeakElo - track.elo) < 1.0
            val rankNow = currentRankById[track.trackId] ?: 1
            val computedPeakRank = when {
                track.peakRank != null && isCurrentlyAtPeak -> minOf(track.peakRank, rankNow)
                track.peakRank != null -> track.peakRank
                isCurrentlyAtPeak -> rankNow
                else -> null
            }
            val computedPeakRankAt = when {
                computedPeakRank == null -> null
                track.peakRank != null && track.peakRank == computedPeakRank -> track.peakRankAt ?: nowMs
                else -> track.updatedAt.takeIf { it > 0L } ?: nowMs
            }

            val encodedHistory = if (needsHistory) {
                encodeHistory(reconstructedPoints)
            } else {
                track.eloHistorySerialized
            }

            updated.add(
                track.copy(
                    peakElo = computedPeakElo,
                    peakEloAt = computedPeakAt,
                    peakRank = computedPeakRank,
                    peakRankAt = computedPeakRankAt,
                    eloHistorySerialized = encodedHistory,
                ),
            )
        }
        return updated
    }
}
