package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankerDao
import com.example.data.store.AppSettingsStore

data class SongLogPrunePlan(
    val keptLogs: List<ComparisonLogEntity>,
    val deletedIds: List<Long>,
)

data class EntityLogPrunePlan(
    val keptLogs: List<EntityComparisonLogEntity>,
    val deletedIds: List<Long>,
    val deletedAlbumCount: Int,
    val deletedArtistCount: Int,
)

data class ComparisonPruneResult(
    val deletedSongLogs: Int = 0,
    val deletedAlbumLogs: Int = 0,
    val deletedArtistLogs: Int = 0,
) {
    val totalDeleted: Int
        get() = deletedSongLogs + deletedAlbumLogs + deletedArtistLogs
}

/**
 * Bounds `comparison_log` (songs) and `entity_comparison_log` (albums & artists) strictly to
 * library size without losing any feature data:
 *
 * - **Songs (`comparison_log`)**: retains every row that is:
 *   1. Part of the newest [TrackFormCalculator.RECENT_FORM_WINDOW] (10) real form events for
 *      either its winner or loser (matching `TrackFormCalculator.fromLogs` batch collapsing so
 *      Recent Form and idle RD drift stay 100% identical for every song), OR
 *   2. Within the [PairwiseMatchmaker.COOLDOWN_DAYS_MS] (7-day) pair cooldown window, OR
 *   3. Linked to any currently surviving `ranking_session`.
 * - **Albums & Artists (`entity_comparison_log`)**: retains every row that is:
 *   1. Part of the newest [TrackFormCalculator.RECENT_FORM_WINDOW] (10) real head-to-head
 *      matches for either participant, OR
 *   2. Within the [PairwiseMatchmaker.COOLDOWN_DAYS_MS] (7-day) pair cooldown window.
 *
 * Never prunes `play_event` rows (full listening history is preserved indefinitely).
 * Deleted row counts are added to persistent offsets in [AppSettingsStore] so displayed
 * lifetime comparison totals never drop.
 */
object ComparisonHistoryPruner {

    private data class CandidateFormEvent(
        val createdAt: Long,
        val sortId: Long,
        val logIds: List<Long>,
    )

    fun planSongLogPruning(
        logs: List<ComparisonLogEntity>,
        activeSessionIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        formWindow: Int = TrackFormCalculator.RECENT_FORM_WINDOW,
        cooldownMs: Long = PairwiseMatchmaker.COOLDOWN_DAYS_MS,
    ): SongLogPrunePlan {
        if (logs.isEmpty()) {
            return SongLogPrunePlan(emptyList(), emptyList())
        }

        val keptIds = HashSet<Long>(logs.size)
        val cooldownCutoffMs = nowMs - cooldownMs.coerceAtLeast(0L)
        val safeWindow = formWindow.coerceAtLeast(1)

        // Collect per-track eligible form logs (excluding placement logs & read-only anchor sides)
        val eligibleByTrack = HashMap<String, MutableList<ComparisonLogEntity>>()

        for (log in logs) {
            if (log.createdAt >= cooldownCutoffMs) {
                keptIds.add(log.id)
            }
            val sid = log.sessionId
            if (sid != null && sid in activeSessionIds) {
                keptIds.add(log.id)
            }

            if (TrackFormCalculator.isExcludedPlacementLog(log)) continue

            val winnerIsReadOnlyAnchor = !log.isTie && log.winnerEloDelta == 0.0
            if (!winnerIsReadOnlyAnchor) {
                eligibleByTrack.getOrPut(log.winnerTrackId) { mutableListOf() }.add(log)
            }

            val loserIsReadOnlyAnchor = !log.isTie && log.loserEloDelta == 0.0
            if (!loserIsReadOnlyAnchor && log.loserTrackId != log.winnerTrackId) {
                eligibleByTrack.getOrPut(log.loserTrackId) { mutableListOf() }.add(log)
            }
        }

        for ((_, trackLogs) in eligibleByTrack) {
            val events = ArrayList<CandidateFormEvent>(trackLogs.size)
            val sessionBatches = LinkedHashMap<Pair<String, Long>, MutableList<ComparisonLogEntity>>()

            for (log in trackLogs) {
                val sid = log.sessionId
                if (sid != null) {
                    sessionBatches.getOrPut(sid to log.createdAt) { mutableListOf() }.add(log)
                } else {
                    events.add(
                        CandidateFormEvent(
                            createdAt = log.createdAt,
                            sortId = log.id,
                            logIds = listOf(log.id),
                        ),
                    )
                }
            }

            for ((key, batchLogs) in sessionBatches) {
                val (_, createdAt) = key
                var maxId = Long.MIN_VALUE
                val ids = ArrayList<Long>(batchLogs.size)
                for (log in batchLogs) {
                    if (log.id > maxId) maxId = log.id
                    ids.add(log.id)
                }
                events.add(
                    CandidateFormEvent(
                        createdAt = createdAt,
                        sortId = maxId,
                        logIds = ids,
                    ),
                )
            }

            events
                .sortedWith(compareByDescending<CandidateFormEvent> { it.createdAt }.thenByDescending { it.sortId })
                .take(safeWindow)
                .forEach { event ->
                    keptIds.addAll(event.logIds)
                }
        }

        val kept = ArrayList<ComparisonLogEntity>(keptIds.size)
        val deletedIds = ArrayList<Long>()
        for (log in logs) {
            if (log.id in keptIds) {
                kept.add(log)
            } else {
                deletedIds.add(log.id)
            }
        }
        return SongLogPrunePlan(keptLogs = kept, deletedIds = deletedIds)
    }

    fun planEntityLogPruning(
        logs: List<EntityComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
        formWindow: Int = TrackFormCalculator.RECENT_FORM_WINDOW,
        cooldownMs: Long = PairwiseMatchmaker.COOLDOWN_DAYS_MS,
    ): EntityLogPrunePlan {
        if (logs.isEmpty()) {
            return EntityLogPrunePlan(emptyList(), emptyList(), 0, 0)
        }

        val keptIds = HashSet<Long>(logs.size)
        val cooldownCutoffMs = nowMs - cooldownMs.coerceAtLeast(0L)
        val safeWindow = formWindow.coerceAtLeast(1)
        val eligibleByEntity = HashMap<String, MutableList<EntityComparisonLogEntity>>()

        for (log in logs) {
            if (log.createdAt >= cooldownCutoffMs) {
                keptIds.add(log.id)
            }
            if (TrackFormCalculator.isExcludedEntityPlacementLog(log)) continue

            eligibleByEntity.getOrPut(log.winnerEntityKey) { mutableListOf() }.add(log)
            if (log.loserEntityKey != log.winnerEntityKey) {
                eligibleByEntity.getOrPut(log.loserEntityKey) { mutableListOf() }.add(log)
            }
        }

        for ((_, entityLogs) in eligibleByEntity) {
            entityLogs
                .sortedWith(
                    compareByDescending<EntityComparisonLogEntity> { it.createdAt }
                        .thenByDescending { it.id },
                )
                .take(safeWindow)
                .forEach { keptIds.add(it.id) }
        }

        val kept = ArrayList<EntityComparisonLogEntity>(keptIds.size)
        val deletedIds = ArrayList<Long>()
        var deletedAlbums = 0
        var deletedArtists = 0

        for (log in logs) {
            if (log.id in keptIds) {
                kept.add(log)
            } else {
                deletedIds.add(log.id)
                when (FavoriteEntityType.fromDbValue(log.entityType)) {
                    FavoriteEntityType.ALBUM -> deletedAlbums += 1
                    FavoriteEntityType.ARTIST -> deletedArtists += 1
                }
            }
        }

        return EntityLogPrunePlan(
            keptLogs = kept,
            deletedIds = deletedIds,
            deletedAlbumCount = deletedAlbums,
            deletedArtistCount = deletedArtists,
        )
    }

    /**
     * Prunes obsolete comparison log rows from Room and persists the deleted counts into
     * [AppSettingsStore] so lifetime match totals remain exact.
     *
     * Respects `freezeLocalDb`: returns a zero-deletion result without mutating Room when frozen.
     */
    suspend fun pruneDatabase(
        rankerDao: RankerDao,
        settingsStore: AppSettingsStore,
        nowMs: Long = System.currentTimeMillis(),
    ): ComparisonPruneResult {
        val settings = settingsStore.current()
        if (settings.freezeLocalDb) {
            return ComparisonPruneResult()
        }

        val activeSessionIds = rankerDao.getAllSessionsOnce().map { it.sessionId }.toSet()
        val songLogs = rankerDao.getAllComparisonLogsOnce()
        val entityLogs = rankerDao.getAllEntityComparisonLogsOnce()

        val songPlan = planSongLogPruning(
            logs = songLogs,
            activeSessionIds = activeSessionIds,
            nowMs = nowMs,
        )
        val entityPlan = planEntityLogPruning(
            logs = entityLogs,
            nowMs = nowMs,
        )

        if (songPlan.deletedIds.isNotEmpty()) {
            songPlan.deletedIds.chunked(500).forEach { chunk ->
                rankerDao.deleteComparisonLogsByIds(chunk)
            }
        }
        if (entityPlan.deletedIds.isNotEmpty()) {
            entityPlan.deletedIds.chunked(500).forEach { chunk ->
                rankerDao.deleteEntityComparisonLogsByIds(chunk)
            }
        }

        val deletedSongs = songPlan.deletedIds.size
        val deletedAlbums = entityPlan.deletedAlbumCount
        val deletedArtists = entityPlan.deletedArtistCount

        if (deletedSongs > 0 || deletedAlbums > 0 || deletedArtists > 0) {
            settingsStore.addPrunedComparisonCounts(
                songsDelta = deletedSongs,
                albumsDelta = deletedAlbums,
                artistsDelta = deletedArtists,
            )
        }

        return ComparisonPruneResult(
            deletedSongLogs = deletedSongs,
            deletedAlbumLogs = deletedAlbums,
            deletedArtistLogs = deletedArtists,
        )
    }
}
