package com.example

import com.example.data.db.CalibrationConvergenceSnapshotEntity
import com.example.data.db.CalibrationMatchupSnapshotEntity
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.CalibrationExportBundle
import com.example.domain.CalibrationExportManager
import com.example.domain.CalibrationFeatureExtractor
import com.example.domain.CalibrationManifest
import com.example.domain.ConvergenceBottleneckPayload
import com.squareup.moshi.Moshi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationPipelineTest {

    private val moshi: Moshi = Moshi.Builder().build()

    private fun track(
        id: String,
        artist: String = "Frank Ocean",
        album: String = "Blonde",
        elo: Double = 1600.0,
        tier: Int = 1,
        rd: Double = 70.0,
        matchCount: Int = 8,
        playCount: Int = 20,
        totalAlbumTracks: Int = 10,
        releaseYear: Int = 2016,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = "Track $id",
        artist = artist,
        albumName = album,
        albumArtist = artist,
        albumTotalTracks = totalAlbumTracks,
        currentTier = tier,
        elo = elo,
        ratingDeviation = rd,
        baseElo = elo,
        matchCount = matchCount,
        playCount = playCount,
        releaseYear = releaseYear,
        genresSerialized = "R&B / Soul",
        updatedAt = 1_750_000_000_000L,
    )

    @Test
    fun extractArtistAndAlbumFeatures_capturesIntrinsicCatalogShapeAndMomentum() {
        val now = 1_750_000_000_000L
        val tracks = listOf(
            track("t1", album = "Blonde", elo = 1900.0, tier = 1, playCount = 40),
            track("t2", album = "Blonde", elo = 1750.0, tier = 1, playCount = 25),
            track("t3", album = "Channel Orange", elo = 1550.0, tier = 2, playCount = 15),
            track("t4", album = "Channel Orange", elo = 1400.0, tier = 3, playCount = 10),
        )
        val artistEntity = FavoriteEntityElo(
            entityKey = "artist:frank ocean",
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Frank Ocean",
            elo = 1820.0,
            ratingDeviation = 85.0,
            baseElo = 1700.0,
            matchCount = 9,
            rankedSongCount = 4,
            avgSongElo = 1650.0,
            inPlaylist = true,
            updatedAt = now,
        )
        val entityLogs = listOf(
            EntityComparisonLogEntity(
                id = 1L,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                winnerEntityKey = artistEntity.entityKey,
                loserEntityKey = "artist:other",
                winnerEloDelta = 24.0,
                loserEloDelta = -24.0,
                kFactor = 32.0,
                createdAt = now - 3_600_000L,
            ),
            EntityComparisonLogEntity(
                id = 2L,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                winnerEntityKey = artistEntity.entityKey,
                loserEntityKey = "artist:other2",
                winnerEloDelta = 18.0,
                loserEloDelta = -18.0,
                kFactor = 32.0,
                createdAt = now - 7_200_000L,
            ),
        )
        val plays30d = mapOf("t1" to 8, "t2" to 4)
        val plays90d = mapOf("t1" to 20, "t2" to 10, "t3" to 5)

        val artistFeat = CalibrationFeatureExtractor.extractArtistFeatures(
            entity = artistEntity,
            artistTracks = tracks,
            recentEntityLogs = entityLogs,
            plays30dByTrack = plays30d,
            plays90dByTrack = plays90d,
            nowMs = now,
        )

        assertEquals(4, artistFeat.rankedSongCount)
        assertEquals(1900.0, artistFeat.top1SongElo!!, 0.01)
        assertEquals((1900.0 + 1750.0 + 1550.0) / 3.0, artistFeat.top3AvgElo!!, 0.01)
        assertEquals(1650.0, artistFeat.medianSongElo!!, 0.01)
        assertEquals(2, artistFeat.tier1Count)
        assertEquals(1, artistFeat.tier2Count)
        assertEquals(1, artistFeat.tier3Count)
        assertEquals(2, artistFeat.distinctAlbumCount)
        assertEquals(90, artistFeat.totalPlayCount)
        assertEquals(12, artistFeat.playsLast30d)
        assertEquals(35, artistFeat.playsLast90d)
        assertEquals(2, artistFeat.recentNetForm)
        assertEquals(42.0, artistFeat.eloDelta30d, 0.01)
        assertEquals(listOf("R&B / Soul"), artistFeat.primaryGenres)

        val albumEntity = FavoriteEntityElo(
            entityKey = "album:frank ocean::blonde",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Blonde",
            subtitle = "Frank Ocean",
            elo = 1860.0,
            ratingDeviation = 78.0,
            baseElo = 1750.0,
            matchCount = 7,
            rankedSongCount = 2,
            totalAlbumTracks = 10,
            avgSongElo = 1825.0,
            inPlaylist = true,
            updatedAt = now,
        )
        val albumFeat = CalibrationFeatureExtractor.extractAlbumFeatures(
            entity = albumEntity,
            albumTracks = tracks.take(2),
            recentEntityLogs = emptyList(),
            plays30dByTrack = plays30d,
            plays90dByTrack = plays90d,
            nowMs = now,
        )
        assertEquals(2, albumFeat.rankedSongCount)
        assertEquals(10, albumFeat.totalAlbumTracks)
        assertEquals(20.0, albumFeat.presencePercent!!, 0.01)
        assertEquals(1.0, albumFeat.highEloShare!!, 0.01)
        assertEquals(2016, albumFeat.releaseYear)
        assertEquals(1750.0, albumFeat.minSongElo!!, 0.01)
    }

    @Test
    fun spearmanCorrelation_andTop50Churn_computeExactValues() {
        assertNull(CalibrationFeatureExtractor.computeSpearmanCorrelation(listOf(1.0 to 1.0, 2.0 to 2.0)))

        val perfect = CalibrationFeatureExtractor.computeSpearmanCorrelation(
            listOf(10.0 to 100.0, 20.0 to 200.0, 30.0 to 300.0, 40.0 to 400.0),
        )
        assertEquals(1.0, perfect!!, 1e-6)

        val inverse = CalibrationFeatureExtractor.computeSpearmanCorrelation(
            listOf(10.0 to 400.0, 20.0 to 300.0, 30.0 to 200.0, 40.0 to 100.0),
        )
        assertEquals(-1.0, inverse!!, 1e-6)

        val churn = CalibrationFeatureExtractor.computeTop50RankChurn(
            previousIds = listOf("a", "b", "c", "d"),
            currentIds = listOf("a", "c", "b", "e"),
        )
        assertEquals(3, churn) // b moved, c moved, e entered
    }

    @Test
    fun convergenceSnapshot_detectsStuckMomentumBottleneckAndSerializesGzipBundle() {
        val now = 1_750_000_000_000L
        val entrenched = track("entrenched", elo = 1720.0, rd = 60.0, matchCount = 20)
        val rising = track("rising", elo = 1702.0, rd = 110.0, matchCount = 6)

        val logs = listOf(
            // rising has 4 straight wins (+4 net form)
            ComparisonLogEntity(1L, null, "rising", "other1", false, 18.0, -18.0, 28.0, now - 40_000L),
            ComparisonLogEntity(2L, null, "rising", "other2", false, 18.0, -18.0, 28.0, now - 30_000L),
            ComparisonLogEntity(3L, null, "rising", "other3", false, 18.0, -18.0, 28.0, now - 20_000L),
            ComparisonLogEntity(4L, null, "rising", "other4", false, 18.0, -18.0, 28.0, now - 10_000L),
            // entrenched lost its last 3 matches (-3 net form)
            ComparisonLogEntity(5L, null, "other1", "entrenched", false, 12.0, -12.0, 24.0, now - 35_000L),
            ComparisonLogEntity(6L, null, "other2", "entrenched", false, 12.0, -12.0, 24.0, now - 25_000L),
            ComparisonLogEntity(7L, null, "other3", "entrenched", false, 12.0, -12.0, 24.0, now - 15_000L),
        )

        val snapshot = CalibrationFeatureExtractor.computeConvergenceSnapshot(
            tracks = listOf(entrenched, rising),
            songLogs = logs,
            favoriteEntities = emptyList(),
            entityLogs = emptyList(),
            prunedSongCount = 10,
            prunedAlbumCount = 0,
            prunedArtistCount = 0,
            previousSnapshot = null,
            triggerReason = CalibrationConvergenceSnapshotEntity.TRIGGER_MANUAL_EXPORT,
            moshi = moshi,
            nowMs = now,
        )

        assertEquals(2, snapshot.totalTracks)
        assertEquals(17, snapshot.totalSongComparisons)
        val bottleneck = moshi.adapter(ConvergenceBottleneckPayload::class.java)
            .fromJson(snapshot.bottleneckJson)
        assertNotNull(bottleneck)
        assertEquals(1, bottleneck!!.songs.size)
        assertEquals("rising", bottleneck.songs.first().key)
        assertEquals("entrenched", bottleneck.songs.first().neighborKey)
        assertEquals(4, bottleneck.songs.first().netForm)
        assertEquals(-3, bottleneck.songs.first().neighborNetForm)

        // Verify standalone gzip calibration bundle round-trip
        val bundle = CalibrationExportBundle(
            manifest = CalibrationManifest(
                exportedAtMs = now,
                totalLibraryTracks = 2,
                artistMatchupCount = 0,
                albumMatchupCount = 0,
                songMatchupCount = 1,
                convergenceSnapshotCount = 1,
                liveEntityCount = 0,
            ),
            matchupSnapshots = listOf(
                CalibrationMatchupSnapshotEntity(
                    id = 1L,
                    domain = CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                    interactionMode = CalibrationMatchupSnapshotEntity.MODE_QUICK_COMPARE,
                    linkedLogId = 4L,
                    entityAKey = "rising",
                    entityBKey = "other4",
                    entityALabel = "Track rising",
                    entityBLabel = "Other",
                    outcome = CalibrationMatchupSnapshotEntity.OUTCOME_A_WIN,
                    eloA = 1684.0,
                    eloB = 1680.0,
                    predictedWinProbByElo = 0.505,
                    kFactor = 28.0,
                    eloDeltaA = 18.0,
                    eloDeltaB = -18.0,
                    formulaVersion = CalibrationMatchupSnapshotEntity.CURRENT_FORMULA_VERSION,
                    sideAFeaturesJson = "{}",
                    sideBFeaturesJson = "{}",
                    createdAt = now,
                ),
            ),
            convergenceSnapshots = listOf(snapshot),
            liveConvergenceSnapshot = snapshot,
            liveEntityMatrix = emptyList(),
        )
        val bytesOut = ByteArrayOutputStream()
        CalibrationExportManager.writeGzipBundle(moshi, bundle, bytesOut)
        val compressed = bytesOut.toByteArray()
        assertTrue(compressed.size > 20)

        val decoded = GZIPInputStream(ByteArrayInputStream(compressed)).source().buffer().use { src ->
            moshi.adapter(CalibrationExportBundle::class.java).fromJson(src)
        }
        assertNotNull(decoded)
        assertEquals(1, decoded!!.matchupSnapshots.size)
        assertEquals("rising", decoded.matchupSnapshots.first().entityAKey)
        assertEquals(1, decoded.convergenceSnapshots.size)
    }
}
