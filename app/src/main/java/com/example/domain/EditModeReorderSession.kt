package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import java.util.Locale
import kotlin.math.abs

data class StagedSongMoveSummary(
    val trackId: String,
    val title: String,
    val artist: String,
    val beforeRank: Int,
    val afterRank: Int,
    val beforeElo: Double,
    val afterElo: Double,
) {
    val rankDelta: Int
        get() = beforeRank - afterRank

    val eloDelta: Double
        get() = afterElo - beforeElo
}

data class StagedDragStep(
    val movedTrackId: String,
    val previousOverlaidById: Map<String, TrackEloEntity>,
    val previousLogs: List<ComparisonLogEntity>,
    val previousDraggedTrackIds: List<String>,
)

data class EditModeCommitPayload(
    val summaries: List<StagedSongMoveSummary>,
    val updatedTracks: List<TrackEloEntity>,
    val previousTracks: List<TrackEloEntity>,
    val logs: List<ComparisonLogEntity>,
    val primaryMovedTrackId: String,
    val primaryMovedTitle: String,
    val primaryMovedDeltaElo: Double,
)

/**
 * In-memory staged Edit Order session for the Songs Leaderboard.
 *
 * - Stages every drag-and-drop move without writing to Room until the user confirms **Save**.
 * - Tracks **only** the songs the user actually grabbed and dragged (`draggedTrackIds`) so the
 *   Save Confirmation summary lists solely the intentionally moved songs—never songs that were
 *   merely dragged past.
 * - Keeps dragged-past songs untouched on Save (and prunes songs dragged back to their starting spot).
 */
data class EditModeReorderSession(
    val baselineTracks: List<TrackEloEntity>,
    val baselineById: Map<String, TrackEloEntity>,
    val baselineRankById: Map<String, Int>,
    val overlaidById: Map<String, TrackEloEntity> = emptyMap(),
    val logs: List<ComparisonLogEntity> = emptyList(),
    val draggedTrackIds: List<String> = emptyList(),
    val historyStack: List<StagedDragStep> = emptyList(),
) {
    val canUndoLastDrag: Boolean
        get() = historyStack.isNotEmpty()

    companion object {
        private const val ELO_EPSILON = 0.05

        fun sortPureElo(tracks: List<TrackEloEntity>): List<TrackEloEntity> =
            tracks.sortedWith(
                compareByDescending<TrackEloEntity> { it.elo }
                    .thenBy { it.tier1Position == null }
                    .thenBy { it.tier1Position ?: Int.MAX_VALUE }
                    .thenBy { it.title.lowercase(Locale.US) },
            )

        fun applyOverlay(
            baseTracks: List<TrackEloEntity>,
            overlaidById: Map<String, TrackEloEntity>,
        ): List<TrackEloEntity> {
            if (overlaidById.isEmpty()) return baseTracks
            val mapped = baseTracks.map { overlaidById[it.trackId] ?: it }
            return sortPureElo(mapped)
        }

        fun applyDrag(
            existingSession: EditModeReorderSession?,
            allDbTracksPureElo: List<TrackEloEntity>,
            visibleTracks: List<TrackEloEntity>,
            fromIndex: Int,
            toIndex: Int,
            nowMs: Long = System.currentTimeMillis(),
        ): EditModeReorderSession? {
            if (fromIndex == toIndex) return existingSession
            val result = DragRankEloEngine.computeDragReorder(
                visibleTracks = visibleTracks,
                fromIndex = fromIndex,
                toIndex = toIndex,
                nowMs = nowMs,
            ) ?: return existingSession

            val base = existingSession ?: run {
                val sorted = sortPureElo(allDbTracksPureElo)
                val byId = sorted.associateBy { it.trackId }
                val ranks = sorted.withIndex().associate { (idx, t) -> t.trackId to (idx + 1) }
                EditModeReorderSession(
                    baselineTracks = sorted,
                    baselineById = byId,
                    baselineRankById = ranks,
                )
            }

            val movedId = result.movedTrackAfter.trackId
            val step = StagedDragStep(
                movedTrackId = movedId,
                previousOverlaidById = base.overlaidById,
                previousLogs = base.logs,
                previousDraggedTrackIds = base.draggedTrackIds,
            )

            val nextOverlaid = base.overlaidById.toMutableMap()
            for (updated in result.updatedTracks) {
                nextOverlaid[updated.trackId] = updated
            }
            val nextDraggedIds = if (movedId in base.draggedTrackIds) {
                base.draggedTrackIds
            } else {
                base.draggedTrackIds + movedId
            }

            return base.copy(
                overlaidById = nextOverlaid,
                logs = base.logs + result.logs,
                draggedTrackIds = nextDraggedIds,
                historyStack = base.historyStack + step,
            )
        }

        fun undoLastDrag(session: EditModeReorderSession?): EditModeReorderSession? {
            if (session == null || session.historyStack.isEmpty()) return null
            val prev = session.historyStack.last()
            val remainingStack = session.historyStack.dropLast(1)
            return if (remainingStack.isEmpty()) {
                null
            } else {
                session.copy(
                    overlaidById = prev.previousOverlaidById,
                    logs = prev.previousLogs,
                    draggedTrackIds = prev.previousDraggedTrackIds,
                    historyStack = remainingStack,
                )
            }
        }

        /**
         * Returns net move summaries ONLY for songs that were actually dragged by the user and
         * ended up in a different position/Elo than before Edit Mode started.
         */
        fun buildMoveSummaries(session: EditModeReorderSession?): List<StagedSongMoveSummary> {
            if (session == null || session.draggedTrackIds.isEmpty()) return emptyList()
            val currentOrder = applyOverlay(session.baselineTracks, session.overlaidById)
            val currentRankById = currentOrder.withIndex().associate { (idx, t) -> t.trackId to (idx + 1) }

            return session.draggedTrackIds.mapNotNull { trackId ->
                val before = session.baselineById[trackId] ?: return@mapNotNull null
                val after = session.overlaidById[trackId] ?: before
                val beforeRank = session.baselineRankById[trackId] ?: return@mapNotNull null
                val afterRank = currentRankById[trackId] ?: return@mapNotNull null
                if (beforeRank == afterRank && abs(after.elo - before.elo) < ELO_EPSILON) {
                    return@mapNotNull null
                }
                StagedSongMoveSummary(
                    trackId = trackId,
                    title = before.title,
                    artist = before.artist,
                    beforeRank = beforeRank,
                    afterRank = afterRank,
                    beforeElo = before.elo,
                    afterElo = after.elo,
                )
            }
        }

        /**
         * Builds the minimal atomic Room commit payload:
         * - Excludes songs that were dragged back to their starting spot.
         * - Never writes unchanged dragged-past songs to Room.
         */
        fun buildCommitPayload(session: EditModeReorderSession?): EditModeCommitPayload? {
            if (session == null) return null
            val summaries = buildMoveSummaries(session)
            if (summaries.isEmpty()) return null

            val movedIds = summaries.map { it.trackId }.toSet()
            val updatedTracks = mutableListOf<TrackEloEntity>()
            val previousTracks = mutableListOf<TrackEloEntity>()

            for ((trackId, updated) in session.overlaidById) {
                val before = session.baselineById[trackId] ?: continue
                val isDraggedMover = trackId in movedIds
                val hasStrictTieBreakShift = abs(updated.elo - before.elo) > 1e-6
                if (isDraggedMover || hasStrictTieBreakShift) {
                    updatedTracks.add(updated)
                    previousTracks.add(before)
                }
            }

            if (updatedTracks.isEmpty()) return null

            val filteredLogs = session.logs.filter { log ->
                (log.winnerTrackId in movedIds && log.winnerEloDelta != 0.0) ||
                    (log.loserTrackId in movedIds && log.loserEloDelta != 0.0) ||
                    (log.winnerTrackId in movedIds || log.loserTrackId in movedIds)
            }
            val primary = summaries.last()

            return EditModeCommitPayload(
                summaries = summaries,
                updatedTracks = updatedTracks,
                previousTracks = previousTracks,
                logs = filteredLogs,
                primaryMovedTrackId = primary.trackId,
                primaryMovedTitle = primary.title,
                primaryMovedDeltaElo = primary.eloDelta,
            )
        }
    }
}
