package com.example.domain

import com.example.data.db.CalibrationConvergenceSnapshotEntity
import com.example.data.db.CalibrationMatchupSnapshotEntity
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettingsStore
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Quiet, opt-in background recorder for Artist, Album, and Song calibration snapshots plus
 * throttled longitudinal Convergence Snapshots.
 *
 * - Strictly no-ops whenever `calibrationRecordingEnabled == false` or `freezeLocalDb == true`.
 * - Caches track buckets and 30d/90d play maps briefly in memory so rapid Quick Compare tapping
 *   incurs minimal SQLite read overhead.
 * - Deletes rows atomically when the user hits Undo via `linkedLogId`.
 * - Protects Artist & Album rows under the 20,000-row rolling retention cap by trimming oldest
 *   Song rows first.
 */
class CalibrationRecorder(
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
    private val moshi: Moshi,
) {
    private val artistFeaturesAdapter = moshi.adapter(ArtistCalibrationFeatures::class.java)
    private val albumFeaturesAdapter = moshi.adapter(AlbumCalibrationFeatures::class.java)
    private val songFeaturesAdapter = moshi.adapter(SongCalibrationFeatures::class.java)

    private data class CachedCatalogContext(
        val fetchedAtMs: Long,
        val tracksById: Map<String, TrackEloEntity>,
        val artistBuckets: Map<String, List<TrackEloEntity>>,
        val albumBuckets: Map<String, List<TrackEloEntity>>,
        val plays30dByTrack: Map<String, Int>,
        val plays90dByTrack: Map<String, Int>,
    )

    @Volatile
    private var cachedContext: CachedCatalogContext? = null

    private suspend fun isRecordingActive(): Boolean {
        val settings = settingsStore.current()
        return settings.calibrationRecordingEnabled && !settings.freezeLocalDb
    }

    private suspend fun loadCatalogContext(nowMs: Long): CachedCatalogContext {
        val existing = cachedContext
        if (existing != null && (nowMs - existing.fetchedAtMs) < CATALOG_CACHE_TTL_MS) {
            return existing
        }
        val tracks = rankerDao.getAllTracksOnce()
        val tracksById = HashMap<String, TrackEloEntity>(tracks.size)
        val artistBuckets = HashMap<String, MutableList<TrackEloEntity>>()
        val albumBuckets = HashMap<String, MutableList<TrackEloEntity>>()
        for (track in tracks) {
            tracksById[track.trackId] = track
            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)?.let { albumKey ->
                albumBuckets.getOrPut(albumKey) { mutableListOf() }.add(track)
            }
            val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
            val seen = HashSet<String>(credited.size)
            for (name in credited) {
                val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                if (seen.add(key)) {
                    artistBuckets.getOrPut(key) { mutableListOf() }.add(track)
                }
            }
        }
        val plays30d = rankerDao.getRecentPlayCountsSinceOnce(nowMs - WINDOW_30D_MS)
            .associate { it.trackId to it.recentPlays }
        val plays90d = rankerDao.getRecentPlayCountsSinceOnce(nowMs - WINDOW_90D_MS)
            .associate { it.trackId to it.recentPlays }

        val fresh = CachedCatalogContext(
            fetchedAtMs = nowMs,
            tracksById = tracksById,
            artistBuckets = artistBuckets,
            albumBuckets = albumBuckets,
            plays30dByTrack = plays30d,
            plays90dByTrack = plays90d,
        )
        cachedContext = fresh
        return fresh
    }

    suspend fun recordEntityMatchup(
        entityA: FavoriteEntityElo,
        entityB: FavoriteEntityElo,
        outcome: ComparisonOutcome,
        interactionMode: String,
        kFactor: Double,
        eloDeltaA: Double,
        eloDeltaB: Double,
        linkedLogId: Long?,
        recentLogsA: List<EntityComparisonLogEntity>? = null,
        recentLogsB: List<EntityComparisonLogEntity>? = null,
        decisionLatencyMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRecordingActive()) return@runCatching
            val ctx = loadCatalogContext(nowMs)
            val logsA = recentLogsA ?: rankerDao.getEntityComparisonLogsForKey(entityA.entityKey)
            val logsB = recentLogsB ?: rankerDao.getEntityComparisonLogsForKey(entityB.entityKey)

            val snapshot = buildEntitySnapshot(
                entityA = entityA,
                entityB = entityB,
                outcome = outcome,
                interactionMode = interactionMode,
                kFactor = kFactor,
                eloDeltaA = eloDeltaA,
                eloDeltaB = eloDeltaB,
                linkedLogId = linkedLogId,
                logsA = logsA,
                logsB = logsB,
                ctx = ctx,
                decisionLatencyMs = decisionLatencyMs,
                nowMs = nowMs,
            )
            rankerDao.insertCalibrationMatchup(snapshot)
            afterMatchupsRecorded(countDelta = 1, nowMs = nowMs)
        }
    }

    suspend fun recordEntityDragBatch(
        previousByKey: Map<String, FavoriteEntityElo>,
        logs: List<EntityComparisonLogEntity>,
        insertedLogIds: List<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRecordingActive() || logs.isEmpty()) return@runCatching
            val ctx = loadCatalogContext(nowMs)
            val logsByKey = HashMap<String, List<EntityComparisonLogEntity>>()
            val snapshots = ArrayList<CalibrationMatchupSnapshotEntity>(logs.size)
            for (i in logs.indices) {
                val log = logs[i]
                val entityA = previousByKey[log.winnerEntityKey] ?: continue
                val entityB = previousByKey[log.loserEntityKey] ?: continue
                val logsA = logsByKey.getOrPut(entityA.entityKey) {
                    rankerDao.getEntityComparisonLogsForKey(entityA.entityKey)
                }
                val logsB = logsByKey.getOrPut(entityB.entityKey) {
                    rankerDao.getEntityComparisonLogsForKey(entityB.entityKey)
                }
                snapshots.add(
                    buildEntitySnapshot(
                        entityA = entityA,
                        entityB = entityB,
                        outcome = if (log.isTie) ComparisonOutcome.TIE else ComparisonOutcome.WINNER_A,
                        interactionMode = CalibrationMatchupSnapshotEntity.MODE_DRAG_REORDER,
                        kFactor = log.kFactor,
                        eloDeltaA = log.winnerEloDelta,
                        eloDeltaB = log.loserEloDelta,
                        linkedLogId = insertedLogIds.getOrNull(i),
                        logsA = logsA,
                        logsB = logsB,
                        ctx = ctx,
                        decisionLatencyMs = null,
                        nowMs = log.createdAt,
                    ),
                )
            }
            if (snapshots.isNotEmpty()) {
                rankerDao.insertCalibrationMatchups(snapshots)
                afterMatchupsRecorded(countDelta = snapshots.size, nowMs = nowMs)
            }
        }
    }

    suspend fun recordSongMatchup(
        trackA: TrackEloEntity,
        trackB: TrackEloEntity,
        outcome: ComparisonOutcome,
        interactionMode: String,
        kFactor: Double,
        eloDeltaA: Double,
        eloDeltaB: Double,
        linkedLogId: Long?,
        formA: TrackRecentForm? = null,
        formB: TrackRecentForm? = null,
        decisionLatencyMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRecordingActive()) return@runCatching
            val ctx = loadCatalogContext(nowMs)
            val resolvedFormA = formA ?: TrackFormCalculator.fromLogs(
                track = trackA,
                logsForTrack = rankerDao.getRecentComparisonLogsForTrack(trackA.trackId),
                nowMs = nowMs,
            )
            val resolvedFormB = formB ?: TrackFormCalculator.fromLogs(
                track = trackB,
                logsForTrack = rankerDao.getRecentComparisonLogsForTrack(trackB.trackId),
                nowMs = nowMs,
            )
            val snapshot = buildSongSnapshot(
                trackA = trackA,
                trackB = trackB,
                outcome = outcome,
                interactionMode = interactionMode,
                kFactor = kFactor,
                eloDeltaA = eloDeltaA,
                eloDeltaB = eloDeltaB,
                linkedLogId = linkedLogId,
                formA = resolvedFormA,
                formB = resolvedFormB,
                ctx = ctx,
                decisionLatencyMs = decisionLatencyMs,
                nowMs = nowMs,
            )
            rankerDao.insertCalibrationMatchup(snapshot)
            afterMatchupsRecorded(countDelta = 1, nowMs = nowMs)
        }
    }

    suspend fun recordSongBatch(
        previousTracksById: Map<String, TrackEloEntity>,
        logs: List<ComparisonLogEntity>,
        insertedLogIds: List<Long?> = emptyList(),
        interactionMode: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        runCatching {
            if (!isRecordingActive() || logs.isEmpty()) return@runCatching
            val ctx = loadCatalogContext(nowMs)
            val formCache = HashMap<String, TrackRecentForm>()
            val snapshots = ArrayList<CalibrationMatchupSnapshotEntity>(logs.size)
            for (i in logs.indices) {
                val log = logs[i]
                val trackA = previousTracksById[log.winnerTrackId] ?: continue
                val trackB = previousTracksById[log.loserTrackId] ?: continue
                val formA = formCache.getOrPut(trackA.trackId) {
                    TrackFormCalculator.fromLogs(
                        track = trackA,
                        logsForTrack = rankerDao.getRecentComparisonLogsForTrack(trackA.trackId),
                        nowMs = log.createdAt,
                    )
                }
                val formB = formCache.getOrPut(trackB.trackId) {
                    TrackFormCalculator.fromLogs(
                        track = trackB,
                        logsForTrack = rankerDao.getRecentComparisonLogsForTrack(trackB.trackId),
                        nowMs = log.createdAt,
                    )
                }
                snapshots.add(
                    buildSongSnapshot(
                        trackA = trackA,
                        trackB = trackB,
                        outcome = if (log.isTie) ComparisonOutcome.TIE else ComparisonOutcome.WINNER_A,
                        interactionMode = interactionMode,
                        kFactor = log.kFactor,
                        eloDeltaA = log.winnerEloDelta,
                        eloDeltaB = log.loserEloDelta,
                        linkedLogId = insertedLogIds.getOrNull(i),
                        formA = formA,
                        formB = formB,
                        ctx = ctx,
                        decisionLatencyMs = null,
                        nowMs = log.createdAt,
                    ),
                )
            }
            if (snapshots.isNotEmpty()) {
                rankerDao.insertCalibrationMatchups(snapshots)
                afterMatchupsRecorded(countDelta = snapshots.size, nowMs = nowMs)
            }
        }
    }

    suspend fun deleteByLinkedLogIds(
        domain: String,
        logIds: List<Long>,
    ) = withContext(Dispatchers.IO) {
        val validIds = logIds.filter { it > 0L }.distinct()
        if (validIds.isEmpty()) return@withContext
        runCatching {
            for (chunk in validIds.chunked(500)) {
                rankerDao.deleteCalibrationMatchupsByLinkedLogIds(domain, chunk)
            }
        }
    }

    suspend fun clearAllData() = withContext(Dispatchers.IO) {
        cachedContext = null
        rankerDao.clearAllCalibrationData()
    }

    private fun buildEntitySnapshot(
        entityA: FavoriteEntityElo,
        entityB: FavoriteEntityElo,
        outcome: ComparisonOutcome,
        interactionMode: String,
        kFactor: Double,
        eloDeltaA: Double,
        eloDeltaB: Double,
        linkedLogId: Long?,
        logsA: List<EntityComparisonLogEntity>,
        logsB: List<EntityComparisonLogEntity>,
        ctx: CachedCatalogContext,
        decisionLatencyMs: Long?,
        nowMs: Long,
    ): CalibrationMatchupSnapshotEntity {
        val domain: String
        val scoreA: Double
        val scoreB: Double
        val jsonA: String
        val jsonB: String

        when (entityA.type) {
            FavoriteEntityType.ARTIST -> {
                domain = CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST
                val featA = CalibrationFeatureExtractor.extractArtistFeatures(
                    entity = entityA,
                    artistTracks = ctx.artistBuckets[entityA.entityKey].orEmpty(),
                    recentEntityLogs = logsA,
                    plays30dByTrack = ctx.plays30dByTrack,
                    plays90dByTrack = ctx.plays90dByTrack,
                    nowMs = nowMs,
                )
                val featB = CalibrationFeatureExtractor.extractArtistFeatures(
                    entity = entityB,
                    artistTracks = ctx.artistBuckets[entityB.entityKey].orEmpty(),
                    recentEntityLogs = logsB,
                    plays30dByTrack = ctx.plays30dByTrack,
                    plays90dByTrack = ctx.plays90dByTrack,
                    nowMs = nowMs,
                )
                scoreA = featA.artistScore
                scoreB = featB.artistScore
                jsonA = artistFeaturesAdapter.toJson(featA)
                jsonB = artistFeaturesAdapter.toJson(featB)
            }
            FavoriteEntityType.ALBUM -> {
                domain = CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM
                val featA = CalibrationFeatureExtractor.extractAlbumFeatures(
                    entity = entityA,
                    albumTracks = ctx.albumBuckets[entityA.entityKey].orEmpty(),
                    recentEntityLogs = logsA,
                    plays30dByTrack = ctx.plays30dByTrack,
                    plays90dByTrack = ctx.plays90dByTrack,
                    nowMs = nowMs,
                )
                val featB = CalibrationFeatureExtractor.extractAlbumFeatures(
                    entity = entityB,
                    albumTracks = ctx.albumBuckets[entityB.entityKey].orEmpty(),
                    recentEntityLogs = logsB,
                    plays30dByTrack = ctx.plays30dByTrack,
                    plays90dByTrack = ctx.plays90dByTrack,
                    nowMs = nowMs,
                )
                scoreA = featA.albumScore
                scoreB = featB.albumScore
                jsonA = albumFeaturesAdapter.toJson(featA)
                jsonB = albumFeaturesAdapter.toJson(featB)
            }
        }

        return CalibrationMatchupSnapshotEntity(
            domain = domain,
            interactionMode = interactionMode,
            linkedLogId = linkedLogId,
            entityAKey = entityA.entityKey,
            entityBKey = entityB.entityKey,
            entityALabel = entityA.displayName,
            entityBLabel = entityB.displayName,
            outcome = outcomeToDbValue(outcome),
            scoreA = scoreA,
            scoreB = scoreB,
            eloA = entityA.elo,
            eloB = entityB.elo,
            predictedWinProbByScore = CalibrationFeatureExtractor.expectedWinProbability(scoreA, scoreB),
            predictedWinProbByElo = CalibrationFeatureExtractor.expectedWinProbability(entityA.elo, entityB.elo),
            kFactor = kFactor,
            eloDeltaA = eloDeltaA,
            eloDeltaB = eloDeltaB,
            decisionLatencyMs = decisionLatencyMs?.coerceIn(0L, MAX_RECORDED_LATENCY_MS),
            formulaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FORMULA_VERSION,
            featureSchemaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FEATURE_SCHEMA_VERSION,
            sideAFeaturesJson = jsonA,
            sideBFeaturesJson = jsonB,
            createdAt = nowMs,
        )
    }

    private fun buildSongSnapshot(
        trackA: TrackEloEntity,
        trackB: TrackEloEntity,
        outcome: ComparisonOutcome,
        interactionMode: String,
        kFactor: Double,
        eloDeltaA: Double,
        eloDeltaB: Double,
        linkedLogId: Long?,
        formA: TrackRecentForm?,
        formB: TrackRecentForm?,
        ctx: CachedCatalogContext,
        decisionLatencyMs: Long?,
        nowMs: Long,
    ): CalibrationMatchupSnapshotEntity {
        val featA = CalibrationFeatureExtractor.extractSongFeatures(
            track = trackA,
            recentForm = formA,
            plays30d = ctx.plays30dByTrack[trackA.trackId] ?: 0,
            plays90d = ctx.plays90dByTrack[trackA.trackId] ?: 0,
            appliedDelta = eloDeltaA,
            opponentMatchCount = trackB.matchCount,
            nowMs = nowMs,
        )
        val featB = CalibrationFeatureExtractor.extractSongFeatures(
            track = trackB,
            recentForm = formB,
            plays30d = ctx.plays30dByTrack[trackB.trackId] ?: 0,
            plays90d = ctx.plays90dByTrack[trackB.trackId] ?: 0,
            appliedDelta = eloDeltaB,
            opponentMatchCount = trackA.matchCount,
            nowMs = nowMs,
        )
        return CalibrationMatchupSnapshotEntity(
            domain = CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
            interactionMode = interactionMode,
            linkedLogId = linkedLogId,
            entityAKey = trackA.trackId,
            entityBKey = trackB.trackId,
            entityALabel = "${trackA.title} — ${trackA.artist}",
            entityBLabel = "${trackB.title} — ${trackB.artist}",
            outcome = outcomeToDbValue(outcome),
            scoreA = trackA.baseElo,
            scoreB = trackB.baseElo,
            eloA = trackA.elo,
            eloB = trackB.elo,
            predictedWinProbByScore = CalibrationFeatureExtractor.expectedWinProbability(trackA.baseElo, trackB.baseElo),
            predictedWinProbByElo = CalibrationFeatureExtractor.expectedWinProbability(trackA.elo, trackB.elo),
            kFactor = kFactor,
            eloDeltaA = eloDeltaA,
            eloDeltaB = eloDeltaB,
            decisionLatencyMs = decisionLatencyMs?.coerceIn(0L, MAX_RECORDED_LATENCY_MS),
            formulaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FORMULA_VERSION,
            featureSchemaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FEATURE_SCHEMA_VERSION,
            sideAFeaturesJson = songFeaturesAdapter.toJson(featA),
            sideBFeaturesJson = songFeaturesAdapter.toJson(featB),
            createdAt = nowMs,
        )
    }

    private suspend fun afterMatchupsRecorded(countDelta: Int, nowMs: Long) {
        enforceRetentionCap()
        val settings = settingsStore.current()
        val newCounter = settingsStore.incrementComparisonsSinceConvergenceSnapshot(countDelta)
        val lastSnapMs = settings.lastConvergenceSnapshotAtMs
        val triggerReason = when {
            newCounter >= CONVERGENCE_EVERY_N_COMPARISONS ->
                CalibrationConvergenceSnapshotEntity.TRIGGER_PERIODIC_25
            lastSnapMs == null || (nowMs - lastSnapMs) >= CONVERGENCE_DAILY_MS ->
                CalibrationConvergenceSnapshotEntity.TRIGGER_DAILY_24H
            else -> null
        }
        if (triggerReason != null) {
            captureConvergenceSnapshot(triggerReason = triggerReason, nowMs = nowMs)
        }
    }

    private suspend fun enforceRetentionCap() {
        val total = rankerDao.getCalibrationMatchupCountOnce()
        if (total <= MAX_MATCHUP_ROWS) return
        val overflow = total - MAX_MATCHUP_ROWS
        val trimmedSongs = rankerDao.trimOldestSongCalibrationMatchups(overflow)
        val remaining = overflow - trimmedSongs
        if (remaining > 0) {
            rankerDao.trimOldestCalibrationMatchups(remaining)
        }
    }

    private suspend fun captureConvergenceSnapshot(
        triggerReason: String,
        nowMs: Long,
    ) {
        val settings = settingsStore.current()
        val snapshot = CalibrationFeatureExtractor.computeConvergenceSnapshot(
            tracks = rankerDao.getAllTracksOnce(),
            songLogs = rankerDao.getAllComparisonLogsOnce(),
            favoriteEntities = rankerDao.getAllFavoriteEntitiesOnce(),
            entityLogs = rankerDao.getAllEntityComparisonLogsOnce(),
            prunedSongCount = settings.prunedSongComparisonsCount,
            prunedAlbumCount = settings.prunedAlbumComparisonsCount,
            prunedArtistCount = settings.prunedArtistComparisonsCount,
            previousSnapshot = rankerDao.getLatestConvergenceSnapshot(),
            triggerReason = triggerReason,
            moshi = moshi,
            nowMs = nowMs,
        )
        rankerDao.insertConvergenceSnapshot(snapshot)
        rankerDao.trimOldestConvergenceSnapshots(MAX_CONVERGENCE_SNAPSHOTS)
        settingsStore.markConvergenceSnapshotTaken(nowMs)
    }

    companion object {
        const val MAX_MATCHUP_ROWS = 20_000
        const val MAX_CONVERGENCE_SNAPSHOTS = 500
        private const val CONVERGENCE_EVERY_N_COMPARISONS = 25
        private const val CONVERGENCE_DAILY_MS = 24L * 60L * 60L * 1000L
        private const val CATALOG_CACHE_TTL_MS = 20_000L
        private const val WINDOW_30D_MS = 30L * 24L * 60L * 60L * 1000L
        private const val WINDOW_90D_MS = 90L * 24L * 60L * 60L * 1000L
        private const val MAX_RECORDED_LATENCY_MS = 300_000L // cap at 5 minutes so idle pauses don't skew stats

        fun outcomeToDbValue(outcome: ComparisonOutcome): String = when (outcome) {
            ComparisonOutcome.WINNER_A -> CalibrationMatchupSnapshotEntity.OUTCOME_A_WIN
            ComparisonOutcome.WINNER_B -> CalibrationMatchupSnapshotEntity.OUTCOME_B_WIN
            ComparisonOutcome.TIE -> CalibrationMatchupSnapshotEntity.OUTCOME_TIE
        }
    }
}
