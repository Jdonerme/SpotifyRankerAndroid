package com.example.domain

import com.example.data.db.CalibrationConvergenceSnapshotEntity
import com.example.data.db.CalibrationMatchupSnapshotEntity
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure, deterministic feature extractor & convergence diagnostics engine for calibration telemetry.
 * Separates intrinsic catalog shape features (song Elo distribution, depth, certainty, plays) from
 * transient head-to-head momentum so offline analysis can independently evaluate each predictor.
 */
object CalibrationFeatureExtractor {
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val WINDOW_30D_MS = 30L * DAY_MS
    private const val HIGH_ELO_THRESHOLD = 1600.0
    private const val CALIBRATED_RD_THRESHOLD = 100.0
    private const val CALIBRATED_MATCH_THRESHOLD = 5
    private const val UPSET_EXPECTED_PROB_THRESHOLD = 0.35

    fun expectedWinProbability(ratingA: Double, ratingB: Double): Double =
        1.0 / (1.0 + 10.0.pow((ratingB - ratingA) / 400.0))

    fun extractArtistFeatures(
        entity: FavoriteEntityElo,
        artistTracks: List<TrackEloEntity>,
        recentEntityLogs: List<EntityComparisonLogEntity>,
        plays30dByTrack: Map<String, Int>,
        plays90dByTrack: Map<String, Int>,
        nowMs: Long,
    ): ArtistCalibrationFeatures {
        val metrics = if (artistTracks.isNotEmpty()) {
            EntityScoreCalculator.computeArtistMetrics(artistTracks)
        } else {
            EntityScoreCalculator.computeArtistMetrics(entity.rankedSongCount, entity.avgSongElo)
        }
        val sortedElosDesc = artistTracks.map { it.elo }.sortedDescending()
        val sortedElosAsc = sortedElosDesc.asReversed()

        val form = TrackFormCalculator.fromEntityLogs(entity, recentEntityLogs, nowMs = nowMs)
        val delta30d = computeEntityEloDeltaSince(
            entityKey = entity.entityKey,
            logs = recentEntityLogs,
            sinceMs = nowMs - WINDOW_30D_MS,
        )

        var t1 = 0
        var t2 = 0
        var t3 = 0
        var t4 = 0
        var calibrated = 0
        var totalPlays = 0
        var plays30d = 0
        var plays90d = 0
        val distinctAlbums = HashSet<String>()
        val genreFreq = HashMap<String, Int>()
        for (t in artistTracks) {
            when (t.currentTier) {
                1 -> t1++
                2 -> t2++
                3 -> t3++
                else -> t4++
            }
            if (t.ratingDeviation <= CALIBRATED_RD_THRESHOLD || t.matchCount >= CALIBRATED_MATCH_THRESHOLD) {
                calibrated++
            }
            totalPlays += t.playCount
            plays30d += plays30dByTrack[t.trackId] ?: 0
            plays90d += plays90dByTrack[t.trackId] ?: 0
            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(t)?.let { distinctAlbums.add(it) }
            for (g in t.parsedGenres()) {
                genreFreq[g] = (genreFreq[g] ?: 0) + 1
            }
        }
        val topGenres = genreFreq.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(3)
            .map { it.key }

        return ArtistCalibrationFeatures(
            artistScore = metrics.score,
            avgSongElo = metrics.avgSongElo,
            smoothedAvgElo = metrics.smoothedAvgElo,
            depthBonus = metrics.depthBonus,
            rankedSongCount = metrics.rankedSongCount,
            top1SongElo = sortedElosDesc.firstOrNull(),
            top3AvgElo = sortedElosDesc.take(3).takeIf { it.isNotEmpty() }?.average(),
            top5AvgElo = sortedElosDesc.take(5).takeIf { it.isNotEmpty() }?.average(),
            top10AvgElo = sortedElosDesc.take(10).takeIf { it.isNotEmpty() }?.average(),
            medianSongElo = percentile(sortedElosAsc, 0.50),
            p25SongElo = percentile(sortedElosAsc, 0.25),
            p75SongElo = percentile(sortedElosAsc, 0.75),
            eloStdDev = stdDev(sortedElosAsc),
            tier1Count = t1,
            tier2Count = t2,
            tier3Count = t3,
            tier4Count = t4,
            distinctAlbumCount = distinctAlbums.size,
            peakSongEloAvg = artistTracks.takeIf { it.isNotEmpty() }?.map { it.effectivePeakElo }?.average(),
            primaryGenres = topGenres,
            meanSongRd = artistTracks.takeIf { it.isNotEmpty() }?.map { it.ratingDeviation }?.average(),
            calibratedSongRatio = artistTracks.takeIf { it.isNotEmpty() }?.let { calibrated.toDouble() / it.size },
            meanSongMatches = artistTracks.takeIf { it.isNotEmpty() }?.map { it.matchCount.toDouble() }?.average(),
            totalPlayCount = totalPlays,
            playsLast30d = plays30d,
            playsLast90d = plays90d,
            entityElo = entity.elo,
            entityRd = entity.ratingDeviation,
            entityEffectiveRd = form.effectiveRd,
            entityMatchCount = entity.matchCount,
            inPlaylist = entity.inPlaylist,
            recentNetForm = form.netForm,
            eloDelta30d = delta30d,
        )
    }

    fun extractAlbumFeatures(
        entity: FavoriteEntityElo,
        albumTracks: List<TrackEloEntity>,
        recentEntityLogs: List<EntityComparisonLogEntity>,
        plays30dByTrack: Map<String, Int>,
        plays90dByTrack: Map<String, Int>,
        nowMs: Long,
    ): AlbumCalibrationFeatures {
        val uniqueTracks = EntityScoreCalculator.deduplicateAlbumTracks(albumTracks)
        val metrics = if (uniqueTracks.isNotEmpty()) {
            EntityScoreCalculator.computeAlbumMetrics(
                tracks = uniqueTracks,
                fallbackTotalTracks = entity.totalAlbumTracks,
            )
        } else {
            EntityScoreCalculator.computeAlbumMetrics(
                rankedSongCount = entity.rankedSongCount,
                avgSongElo = entity.avgSongElo,
                totalAlbumTracks = entity.totalAlbumTracks,
            )
        }
        val sortedElosDesc = uniqueTracks.map { it.elo }.sortedDescending()
        val sortedElosAsc = sortedElosDesc.asReversed()
        val form = TrackFormCalculator.fromEntityLogs(entity, recentEntityLogs, nowMs = nowMs)
        val delta30d = computeEntityEloDeltaSince(
            entityKey = entity.entityKey,
            logs = recentEntityLogs,
            sinceMs = nowMs - WINDOW_30D_MS,
        )

        var t1 = 0
        var t2 = 0
        var highEloCount = 0
        var calibrated = 0
        var totalPlays = 0
        var plays30d = 0
        var plays90d = 0
        for (t in uniqueTracks) {
            if (t.currentTier == 1) t1++ else if (t.currentTier == 2) t2++
            if (t.elo >= HIGH_ELO_THRESHOLD) highEloCount++
            if (t.ratingDeviation <= CALIBRATED_RD_THRESHOLD || t.matchCount >= CALIBRATED_MATCH_THRESHOLD) {
                calibrated++
            }
            totalPlays += t.playCount
            plays30d += plays30dByTrack[t.trackId] ?: 0
            plays90d += plays90dByTrack[t.trackId] ?: 0
        }
        val releaseYear = uniqueTracks.mapNotNull { it.releaseYear }.minOrNull()

        return AlbumCalibrationFeatures(
            albumScore = metrics.score,
            avgSongElo = metrics.avgSongElo,
            rankedSongCount = metrics.rankedSongCount,
            totalAlbumTracks = metrics.totalAlbumTracks,
            presencePercent = metrics.presencePercent,
            bonusTrackCount = metrics.bonusTrackCount,
            top1SongElo = sortedElosDesc.firstOrNull(),
            top3AvgElo = sortedElosDesc.take(3).takeIf { it.isNotEmpty() }?.average(),
            medianSongElo = percentile(sortedElosAsc, 0.50),
            minSongElo = sortedElosAsc.firstOrNull(),
            eloStdDev = stdDev(sortedElosAsc),
            tier1Count = t1,
            tier2Count = t2,
            highEloShare = uniqueTracks.takeIf { it.isNotEmpty() }?.let { highEloCount.toDouble() / it.size },
            peakSongEloAvg = uniqueTracks.takeIf { it.isNotEmpty() }?.map { it.effectivePeakElo }?.average(),
            releaseYear = releaseYear,
            meanSongRd = uniqueTracks.takeIf { it.isNotEmpty() }?.map { it.ratingDeviation }?.average(),
            calibratedSongRatio = uniqueTracks.takeIf { it.isNotEmpty() }?.let { calibrated.toDouble() / it.size },
            meanSongMatches = uniqueTracks.takeIf { it.isNotEmpty() }?.map { it.matchCount.toDouble() }?.average(),
            totalPlayCount = totalPlays,
            playsLast30d = plays30d,
            playsLast90d = plays90d,
            entityElo = entity.elo,
            entityRd = entity.ratingDeviation,
            entityEffectiveRd = form.effectiveRd,
            entityMatchCount = entity.matchCount,
            inPlaylist = entity.inPlaylist,
            recentNetForm = form.netForm,
            eloDelta30d = delta30d,
        )
    }

    fun extractSongFeatures(
        track: TrackEloEntity,
        recentForm: TrackRecentForm?,
        plays30d: Int,
        plays90d: Int,
        appliedDelta: Double,
        opponentMatchCount: Int,
        nowMs: Long,
    ): SongCalibrationFeatures {
        val effRd = recentForm?.effectiveRd ?: track.ratingDeviation
        val netForm = recentForm?.netForm ?: 0
        val peakElo = track.effectivePeakElo
        val daysSincePlayed = track.lastPlayedAt?.let { ((nowMs - it).coerceAtLeast(0L)).toDouble() / DAY_MS }
        val daysSinceCompared = recentForm?.lastComparedAtMs?.let { ((nowMs - it).coerceAtLeast(0L)).toDouble() / DAY_MS }
        val momentumMult = TrackFormCalculator.momentumMultiplierFor(netForm, appliedDelta)
        val oppRel = if (appliedDelta < 0.0) {
            TrackFormCalculator.opponentReliabilityFor(opponentMatchCount)
        } else {
            1.0
        }

        return SongCalibrationFeatures(
            elo = track.elo,
            baseElo = track.baseElo,
            modifierDelta = track.modifierDelta,
            ratingDeviation = track.ratingDeviation,
            effectiveRd = effRd,
            matchCount = track.matchCount,
            currentTier = track.currentTier,
            tier1Position = track.tier1Position,
            peakElo = peakElo,
            dropFromPeak = (peakElo - track.elo).coerceAtLeast(0.0),
            playCount = track.playCount,
            playsLast30d = plays30d,
            playsLast90d = plays90d,
            daysSinceLastPlayed = daysSincePlayed,
            daysSinceLastCompared = daysSinceCompared,
            recentWins = recentForm?.wins ?: 0,
            recentLosses = recentForm?.losses ?: 0,
            recentTies = recentForm?.ties ?: 0,
            netForm = netForm,
            appliedMomentumMultiplier = momentumMult,
            appliedOpponentReliability = oppRel,
            releaseYear = track.releaseYear,
            genres = track.parsedGenres(),
        )
    }

    fun buildLiveEntityMatrix(
        tracks: List<TrackEloEntity>,
        entities: List<FavoriteEntityElo>,
        entityLogs: List<EntityComparisonLogEntity>,
        plays30dByTrack: Map<String, Int>,
        plays90dByTrack: Map<String, Int>,
        nowMs: Long,
    ): List<LiveEntityCalibrationRow> {
        val artistBuckets = HashMap<String, MutableList<TrackEloEntity>>()
        val albumBuckets = HashMap<String, MutableList<TrackEloEntity>>()
        for (track in tracks) {
            val albumKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)
            if (albumKey != null) {
                albumBuckets.getOrPut(albumKey) { mutableListOf() }.add(track)
            }
            val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
            val seen = HashSet<String>(credited.size)
            for (artistName in credited) {
                val key = FavoriteEntityNormalizer.canonicalArtistKey(artistName)
                if (seen.add(key)) {
                    artistBuckets.getOrPut(key) { mutableListOf() }.add(track)
                }
            }
        }
        val logsByEntity = HashMap<String, MutableList<EntityComparisonLogEntity>>()
        for (log in entityLogs) {
            logsByEntity.getOrPut(log.winnerEntityKey) { mutableListOf() }.add(log)
            if (log.loserEntityKey != log.winnerEntityKey) {
                logsByEntity.getOrPut(log.loserEntityKey) { mutableListOf() }.add(log)
            }
        }

        return entities
            .sortedWith(compareBy<FavoriteEntityElo> { it.entityType }.thenByDescending { it.elo })
            .map { entity ->
                val logs = logsByEntity[entity.entityKey].orEmpty()
                when (entity.type) {
                    FavoriteEntityType.ARTIST -> {
                        val features = extractArtistFeatures(
                            entity = entity,
                            artistTracks = artistBuckets[entity.entityKey].orEmpty(),
                            recentEntityLogs = logs,
                            plays30dByTrack = plays30dByTrack,
                            plays90dByTrack = plays90dByTrack,
                            nowMs = nowMs,
                        )
                        LiveEntityCalibrationRow(
                            domain = CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST,
                            entityKey = entity.entityKey,
                            displayName = entity.displayName,
                            subtitle = entity.subtitle,
                            inPlaylist = entity.inPlaylist,
                            playlistPosition = entity.playlistPosition,
                            entityElo = entity.elo,
                            entityRd = entity.ratingDeviation,
                            entityMatchCount = entity.matchCount,
                            computedScore = features.artistScore,
                            artistFeatures = features,
                        )
                    }
                    FavoriteEntityType.ALBUM -> {
                        val features = extractAlbumFeatures(
                            entity = entity,
                            albumTracks = albumBuckets[entity.entityKey].orEmpty(),
                            recentEntityLogs = logs,
                            plays30dByTrack = plays30dByTrack,
                            plays90dByTrack = plays90dByTrack,
                            nowMs = nowMs,
                        )
                        LiveEntityCalibrationRow(
                            domain = CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM,
                            entityKey = entity.entityKey,
                            displayName = entity.displayName,
                            subtitle = entity.subtitle,
                            inPlaylist = entity.inPlaylist,
                            playlistPosition = entity.playlistPosition,
                            entityElo = entity.elo,
                            entityRd = entity.ratingDeviation,
                            entityMatchCount = entity.matchCount,
                            computedScore = features.albumScore,
                            albumFeatures = features,
                        )
                    }
                }
            }
    }

    fun computeConvergenceSnapshot(
        tracks: List<TrackEloEntity>,
        songLogs: List<ComparisonLogEntity>,
        favoriteEntities: List<FavoriteEntityElo>,
        entityLogs: List<EntityComparisonLogEntity>,
        prunedSongCount: Int,
        prunedAlbumCount: Int,
        prunedArtistCount: Int,
        previousSnapshot: CalibrationConvergenceSnapshotEntity?,
        triggerReason: String,
        moshi: Moshi,
        nowMs: Long,
    ): CalibrationConvergenceSnapshotEntity {
        val sortedTracks = tracks.sortedWith(
            compareByDescending<TrackEloEntity> { it.elo }
                .thenBy { it.tier1Position ?: Int.MAX_VALUE }
                .thenBy { it.title.lowercase() },
        )
        val totalTracks = sortedTracks.size
        val calibratedCount = sortedTracks.count {
            it.ratingDeviation <= CALIBRATED_RD_THRESHOLD || it.matchCount >= CALIBRATED_MATCH_THRESHOLD
        }
        val calibratedPct = if (totalTracks > 0) (calibratedCount * 100.0 / totalTracks) else 0.0
        val medianSongRd = percentile(sortedTracks.map { it.ratingDeviation }.sorted(), 0.50) ?: 0.0
        val tier1Rds = sortedTracks.filter { it.currentTier == 1 }.map { it.ratingDeviation }.sorted()
        val tier1MedianRd = percentile(tier1Rds, 0.50)

        val albums = favoriteEntities.filter { it.type == FavoriteEntityType.ALBUM }
        val artists = favoriteEntities.filter { it.type == FavoriteEntityType.ARTIST }
        val medianAlbumRd = percentile(albums.map { it.ratingDeviation }.sorted(), 0.50)
        val medianArtistRd = percentile(artists.map { it.ratingDeviation }.sorted(), 0.50)

        // Stability & upset diagnostics over recent real song comparisons
        val realSongLogs = songLogs
            .filterNot { TrackFormCalculator.isExcludedPlacementLog(it) }
            .sortedWith(compareByDescending<ComparisonLogEntity> { it.createdAt }.thenByDescending { it.id })

        val last25 = realSongLogs.take(25)
        val meanAbsDelta25 = if (last25.isNotEmpty()) {
            last25.map { (abs(it.winnerEloDelta) + abs(it.loserEloDelta)) / 2.0 }.average()
        } else {
            null
        }

        val last50NonTie = realSongLogs.filter { !it.isTie && it.kFactor > 0.0 }.take(50)
        val upsetRate50 = if (last50NonTie.isNotEmpty()) {
            val upsets = last50NonTie.count { log ->
                // Approx expected prob of winner from standard Elo delta: delta ≈ K * (1 - E) => E ≈ 1 - delta/K
                val impliedExpected = (1.0 - (log.winnerEloDelta / log.kFactor)).coerceIn(0.0, 1.0)
                impliedExpected < UPSET_EXPECTED_PROB_THRESHOLD
            }
            upsets.toDouble() / last50NonTie.size.toDouble()
        } else {
            null
        }

        val top50Ids = sortedTracks.take(50).map { it.trackId }
        val stringListAdapter = moshi.adapter<List<String>>(
            Types.newParameterizedType(List::class.java, String::class.java),
        )
        val prevTop50 = previousSnapshot?.top50TrackIdsJson?.let { raw ->
            runCatching { stringListAdapter.fromJson(raw) }.getOrNull()
        }
        val top50Churn = if (prevTop50 != null && prevTop50.isNotEmpty()) {
            computeTop50RankChurn(prevTop50, top50Ids)
        } else {
            null
        }

        val liveArtistScores = EntityScoreCalculator.computeLiveArtistMetricsByKey(sortedTracks, artists)
        val liveAlbumScores = EntityScoreCalculator.computeLiveAlbumMetricsByKey(sortedTracks, albums)
        val artistPairs = artists
            .filter { it.matchCount > 0 || it.inPlaylist }
            .mapNotNull { e -> liveArtistScores[e.entityKey]?.takeIf { it.hasLibrarySongs }?.let { it.score to e.elo } }
        val albumPairs = albums
            .filter { it.matchCount > 0 || it.inPlaylist }
            .mapNotNull { e -> liveAlbumScores[e.entityKey]?.takeIf { it.hasLibrarySongs }?.let { it.score to e.elo } }

        val artistSpearman = computeSpearmanCorrelation(artistPairs)
        val albumSpearman = computeSpearmanCorrelation(albumPairs)

        val bottlenecks = detectStuckMomentumBottlenecks(
            sortedTracks = sortedTracks,
            songLogs = songLogs,
            albums = albums,
            artists = artists,
            entityLogs = entityLogs,
            nowMs = nowMs,
        )

        val albumLogCount = entityLogs.count { FavoriteEntityType.fromDbValue(it.entityType) == FavoriteEntityType.ALBUM }
        val artistLogCount = entityLogs.count { FavoriteEntityType.fromDbValue(it.entityType) == FavoriteEntityType.ARTIST }

        val bottleneckAdapter = moshi.adapter(ConvergenceBottleneckPayload::class.java)

        return CalibrationConvergenceSnapshotEntity(
            createdAt = nowMs,
            triggerReason = triggerReason,
            formulaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FORMULA_VERSION,
            totalTracks = totalTracks,
            calibratedTracksPct = calibratedPct,
            medianSongRd = medianSongRd,
            tier1MedianRd = tier1MedianRd,
            medianAlbumRd = medianAlbumRd,
            medianArtistRd = medianArtistRd,
            meanAbsSongDeltaLast25 = meanAbsDelta25,
            upsetRateLast50 = upsetRate50,
            top50RankChurnSincePrev = top50Churn,
            artistScoreVsEloSpearman = artistSpearman,
            albumScoreVsEloSpearman = albumSpearman,
            totalSongComparisons = songLogs.size + prunedSongCount.coerceAtLeast(0),
            totalAlbumComparisons = albumLogCount + prunedAlbumCount.coerceAtLeast(0),
            totalArtistComparisons = artistLogCount + prunedArtistCount.coerceAtLeast(0),
            top50TrackIdsJson = stringListAdapter.toJson(top50Ids),
            bottleneckJson = bottleneckAdapter.toJson(bottlenecks),
        )
    }

    /**
     * Detects rising songs, albums, and artists with strong positive recent form (`netForm >= +3`)
     * that remain trapped just behind a slower or cooling higher-ranked neighbor.
     */
    fun detectStuckMomentumBottlenecks(
        sortedTracks: List<TrackEloEntity>,
        songLogs: List<ComparisonLogEntity>,
        albums: List<FavoriteEntityElo>,
        artists: List<FavoriteEntityElo>,
        entityLogs: List<EntityComparisonLogEntity>,
        nowMs: Long,
    ): ConvergenceBottleneckPayload {
        val songLogsByTrack = HashMap<String, MutableList<ComparisonLogEntity>>()
        for (log in songLogs) {
            songLogsByTrack.getOrPut(log.winnerTrackId) { mutableListOf() }.add(log)
            if (log.loserTrackId != log.winnerTrackId) {
                songLogsByTrack.getOrPut(log.loserTrackId) { mutableListOf() }.add(log)
            }
        }
        val songForms = sortedTracks.associate { track ->
            track.trackId to TrackFormCalculator.fromLogs(
                track = track,
                logsForTrack = songLogsByTrack[track.trackId].orEmpty(),
                nowMs = nowMs,
            )
        }
        val songBottlenecks = ArrayList<BottleneckEntry>()
        for (i in 1 until sortedTracks.size) {
            val cur = sortedTracks[i]
            val curForm = songForms[cur.trackId] ?: continue
            if (curForm.netForm < TrackFormCalculator.FORM_TREND_THRESHOLD) continue
            val above = sortedTracks[i - 1]
            val aboveForm = songForms[above.trackId] ?: continue
            val gap = (above.elo - cur.elo).coerceAtLeast(0.0)
            if (aboveForm.netForm < curForm.netForm && gap <= 60.0) {
                songBottlenecks.add(
                    BottleneckEntry(
                        domain = CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                        key = cur.trackId,
                        label = "${cur.title} — ${cur.artist}",
                        elo = cur.elo,
                        rd = curForm.effectiveRd,
                        matchCount = cur.matchCount,
                        netForm = curForm.netForm,
                        rankPosition = i + 1,
                        neighborKey = above.trackId,
                        neighborLabel = "${above.title} — ${above.artist}",
                        neighborElo = above.elo,
                        neighborRd = aboveForm.effectiveRd,
                        neighborNetForm = aboveForm.netForm,
                        eloGapToNeighbor = gap,
                    ),
                )
            }
        }
        val topSongs = songBottlenecks
            .sortedWith(compareByDescending<BottleneckEntry> { it.netForm - it.neighborNetForm }.thenBy { it.eloGapToNeighbor })
            .take(10)

        val entityLogsByKey = HashMap<String, MutableList<EntityComparisonLogEntity>>()
        for (log in entityLogs) {
            entityLogsByKey.getOrPut(log.winnerEntityKey) { mutableListOf() }.add(log)
            if (log.loserEntityKey != log.winnerEntityKey) {
                entityLogsByKey.getOrPut(log.loserEntityKey) { mutableListOf() }.add(log)
            }
        }

        fun entityBottlenecks(list: List<FavoriteEntityElo>, domain: String): List<BottleneckEntry> {
            val sorted = list.sortedByDescending { it.elo }
            val forms = sorted.associate { e ->
                e.entityKey to TrackFormCalculator.fromEntityLogs(e, entityLogsByKey[e.entityKey].orEmpty(), nowMs = nowMs)
            }
            val out = ArrayList<BottleneckEntry>()
            for (i in 1 until sorted.size) {
                val cur = sorted[i]
                val curForm = forms[cur.entityKey] ?: continue
                if (curForm.netForm < TrackFormCalculator.FORM_TREND_THRESHOLD) continue
                val above = sorted[i - 1]
                val aboveForm = forms[above.entityKey] ?: continue
                val gap = (above.elo - cur.elo).coerceAtLeast(0.0)
                if (aboveForm.netForm < curForm.netForm && gap <= 80.0) {
                    out.add(
                        BottleneckEntry(
                            domain = domain,
                            key = cur.entityKey,
                            label = cur.displayName,
                            elo = cur.elo,
                            rd = curForm.effectiveRd,
                            matchCount = cur.matchCount,
                            netForm = curForm.netForm,
                            rankPosition = i + 1,
                            neighborKey = above.entityKey,
                            neighborLabel = above.displayName,
                            neighborElo = above.elo,
                            neighborRd = aboveForm.effectiveRd,
                            neighborNetForm = aboveForm.netForm,
                            eloGapToNeighbor = gap,
                        ),
                    )
                }
            }
            return out
                .sortedWith(compareByDescending<BottleneckEntry> { it.netForm - it.neighborNetForm }.thenBy { it.eloGapToNeighbor })
                .take(5)
        }

        return ConvergenceBottleneckPayload(
            songs = topSongs,
            albums = entityBottlenecks(albums, CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM),
            artists = entityBottlenecks(artists, CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST),
        )
    }

    /**
     * Counts how many slots in the Top-50 changed track IDs or moved position since the prior snapshot.
     */
    fun computeTop50RankChurn(previousIds: List<String>, currentIds: List<String>): Int {
        val prevIndex = previousIds.withIndex().associate { it.value to it.index }
        var changed = 0
        for ((idx, id) in currentIds.withIndex()) {
            val oldIdx = prevIndex[id]
            if (oldIdx == null || oldIdx != idx) {
                changed++
            }
        }
        return changed
    }

    /**
     * Exact Spearman rank correlation (handling average ranks for ties). Returns null if n < 3
     * or either series has zero variance.
     */
    fun computeSpearmanCorrelation(pairs: List<Pair<Double, Double>>): Double? {
        val n = pairs.size
        if (n < 3) return null
        val rx = averageRanks(pairs.map { it.first })
        val ry = averageRanks(pairs.map { it.second })
        val meanX = rx.average()
        val meanY = ry.average()
        var cov = 0.0
        var varX = 0.0
        var varY = 0.0
        for (i in 0 until n) {
            val dx = rx[i] - meanX
            val dy = ry[i] - meanY
            cov += dx * dy
            varX += dx * dx
            varY += dy * dy
        }
        val denom = sqrt(varX * varY)
        return if (denom <= 1e-12) null else (cov / denom).coerceIn(-1.0, 1.0)
    }

    private fun averageRanks(values: List<Double>): DoubleArray {
        val n = values.size
        val indexed = values.withIndex().sortedBy { it.value }
        val ranks = DoubleArray(n)
        var i = 0
        while (i < n) {
            var j = i
            while (j + 1 < n && indexed[j + 1].value == indexed[i].value) {
                j++
            }
            val avgRank = ((i + 1) + (j + 1)) / 2.0
            for (k in i..j) {
                ranks[indexed[k].index] = avgRank
            }
            i = j + 1
        }
        return ranks
    }

    private fun computeEntityEloDeltaSince(
        entityKey: String,
        logs: List<EntityComparisonLogEntity>,
        sinceMs: Long,
    ): Double {
        var total = 0.0
        for (log in logs) {
            if (log.createdAt < sinceMs) continue
            if (TrackFormCalculator.isExcludedEntityPlacementLog(log)) continue
            if (log.winnerEntityKey == entityKey) total += log.winnerEloDelta
            if (log.loserEntityKey == entityKey) total += log.loserEloDelta
        }
        return total
    }

    private fun percentile(sortedAsc: List<Double>, q: Double): Double? {
        if (sortedAsc.isEmpty()) return null
        if (sortedAsc.size == 1) return sortedAsc[0]
        val pos = q.coerceIn(0.0, 1.0) * (sortedAsc.size - 1)
        val lo = pos.toInt().coerceIn(0, sortedAsc.lastIndex)
        val hi = (lo + 1).coerceAtMost(sortedAsc.lastIndex)
        val frac = pos - lo
        return sortedAsc[lo] * (1.0 - frac) + sortedAsc[hi] * frac
    }

    private fun stdDev(values: List<Double>): Double? {
        if (values.size < 2) return null
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size.toDouble()
        return sqrt(variance)
    }
}
