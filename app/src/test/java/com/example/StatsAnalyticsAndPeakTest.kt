package com.example

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.PlayEventEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import com.example.domain.EloHistoryPoint
import com.example.domain.GenreMetadataResolver
import com.example.domain.StatsAnalyticsEngine
import com.example.domain.TasteQuadrant
import com.example.domain.TrackPeakTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsAnalyticsAndPeakTest {

    private fun makeTrack(
        id: String,
        title: String = "Track $id",
        artist: String = "Artist $id",
        elo: Double = 1500.0,
        baseElo: Double = 1500.0,
        tier: Int = 2,
        rd: Double = 120.0,
        matchCount: Int = 5,
        playCount: Int = 10,
        genres: List<String> = emptyList(),
        releaseYear: Int? = null,
        peakElo: Double? = null,
        peakRank: Int? = null,
        history: String? = null,
        updatedAt: Long = 1_700_000_000_000L,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = artist,
        albumArtUrl = null,
        currentTier = tier,
        elo = elo,
        ratingDeviation = rd,
        baseElo = baseElo,
        playCount = playCount,
        matchCount = matchCount,
        updatedAt = updatedAt,
        genresSerialized = TrackEloEntity.encodeGenres(genres),
        releaseYear = releaseYear,
        peakElo = peakElo,
        peakEloAt = if (peakElo != null) 1_700_000_000_000L else null,
        peakRank = peakRank,
        peakRankAt = if (peakRank != null) 1_700_000_000_000L else null,
        eloHistorySerialized = history,
    )

    @Test
    fun peakTracker_updatesPeakOnlyWhenNewHighReached_andTracksHistory() {
        val t0 = 1_700_000_000_000L
        val base = makeTrack("t1", elo = 1500.0, peakElo = 1500.0, history = "$t0:1500.0")
        val raised = TrackPeakTracker.withRecordedRating(
            track = base.copy(elo = 1620.0),
            nowMs = t0 + 120_000L,
        )
        assertEquals(1620.0, raised.peakElo!!, 0.01)
        assertEquals(t0 + 120_000L, raised.peakEloAt)

        val dropped = TrackPeakTracker.withRecordedRating(
            track = raised.copy(elo = 1560.0),
            nowMs = t0 + 240_000L,
        )
        assertEquals(1620.0, dropped.peakElo!!, 0.01)
        assertEquals(t0 + 120_000L, dropped.peakEloAt)

        val parsed = TrackPeakTracker.parseHistory(dropped.eloHistorySerialized)
        assertEquals(3, parsed.size)
        assertEquals(1500.0, parsed[0].elo, 0.01)
        assertEquals(1620.0, parsed[1].elo, 0.01)
        assertEquals(1560.0, parsed[2].elo, 0.01)
    }

    @Test
    fun peakTracker_downsamplingPreservesStartPeakTroughAndLatest() {
        val points = (1..80).map { i ->
            val elo = when (i) {
                23 -> 1988.0 // global peak
                51 -> 1102.0 // global trough
                else -> 1400.0 + (i % 10) * 15.0
            }
            EloHistoryPoint(timestampMs = i * 1000L, elo = elo)
        }
        val compact = TrackPeakTracker.downsamplePreservingExtremes(points, maxPoints = 32)
        assertTrue(compact.size <= 32)
        assertEquals(points.first(), compact.first())
        assertEquals(points.last(), compact.last())
        assertTrue("Global peak must be preserved", compact.any { it.elo == 1988.0 })
        assertTrue("Global trough must be preserved", compact.any { it.elo == 1102.0 })
    }

    @Test
    fun peakTracker_backfillsPeakAndHistoryFromLogs() {
        // Track started at 1500 -> +150 = 1650 (peak!) -> -70 = 1580 (current)
        val t = makeTrack("t1", elo = 1580.0, baseElo = 1500.0, peakElo = null, history = null)
        val logs = listOf(
            ComparisonLogEntity(
                id = 1L,
                winnerTrackId = "t1",
                loserTrackId = "t2",
                winnerEloDelta = 150.0,
                loserEloDelta = -150.0,
                kFactor = 40.0,
                createdAt = 1_700_000_100_000L,
            ),
            ComparisonLogEntity(
                id = 2L,
                winnerTrackId = "t3",
                loserTrackId = "t1",
                winnerEloDelta = 70.0,
                loserEloDelta = -70.0,
                kFactor = 40.0,
                createdAt = 1_700_000_200_000L,
            ),
        )
        val updated = TrackPeakTracker.backfillTracksNeedingPeaks(listOf(t), logs)
        assertEquals(1, updated.size)
        val backfilled = updated.first()
        assertEquals(1650.0, backfilled.peakElo!!, 0.01)
        assertEquals(1_700_000_100_000L, backfilled.peakEloAt)
        val history = TrackPeakTracker.parseHistory(backfilled.eloHistorySerialized)
        assertTrue(history.size >= 3)
        assertEquals(1500.0, history.first().elo, 0.01)
        assertEquals(1580.0, history.last().elo, 0.01)
    }

    @Test
    fun genreNormalization_mergesSynonymsAndFiltersJunk() {
        assertEquals("Hip-Hop / Rap", GenreMetadataResolver.normalizeGenreName("rap/hip hop"))
        assertEquals("R&B / Soul", GenreMetadataResolver.normalizeGenreName("r&b/soul"))
        assertEquals("Electronic", GenreMetadataResolver.normalizeGenreName("Electro"))
        assertNull(GenreMetadataResolver.normalizeGenreName("Music"))
        assertNull(GenreMetadataResolver.normalizeGenreName("2020s"))
        assertNull(GenreMetadataResolver.normalizeGenreName("seen live"))

        val merged = GenreMetadataResolver.normalizeGenreList(
            listOf("Rap", "hip-hop", "Indie Rock", "Music", "Synth-Pop"),
        )
        assertEquals(listOf("Hip-Hop / Rap", "Indie Rock", "Synth-Pop"), merged)
    }

    @Test
    fun genreScore_rewardsBothHighAverageEloAndCatalogueDepth() {
        // Single high-Elo song is smoothed toward prior more than 20 high-Elo songs
        val (oneSongScore, _, _) = StatsAnalyticsEngine.computeGenreScore(songCount = 1, avgElo = 1800.0)
        val (twentySongsScore, _, _) = StatsAnalyticsEngine.computeGenreScore(songCount = 20, avgElo = 1800.0)
        assertTrue(
            "20 songs at 1800 ($twentySongsScore) should score higher than 1 song at 1800 ($oneSongScore)",
            twentySongsScore > oneSongScore,
        )

        // Same song count: higher average Elo always wins
        val (lowAvgScore, _, _) = StatsAnalyticsEngine.computeGenreScore(songCount = 12, avgElo = 1400.0)
        val (highAvgScore, _, _) = StatsAnalyticsEngine.computeGenreScore(songCount = 12, avgElo = 1700.0)
        assertTrue(highAvgScore > lowAvgScore)
    }

    @Test
    fun statsSnapshot_computesGenresErasQuadrantsPeaksAndUpsets() {
        val now = 1_750_000_000_000L
        val tracks = listOf(
            makeTrack("a", elo = 1920.0, tier = 1, rd = 60.0, playCount = 4, genres = listOf("Indie Rock"), releaseYear = 2016, peakElo = 1920.0, peakRank = 1),
            makeTrack("b", elo = 1850.0, tier = 1, rd = 65.0, playCount = 45, genres = listOf("Indie Rock", "Dream Pop"), releaseYear = 2018, peakElo = 1940.0, peakRank = 1),
            makeTrack("c", elo = 1710.0, tier = 1, rd = 75.0, playCount = 3, genres = listOf("Indie Rock"), releaseYear = 2014, peakElo = 1710.0, peakRank = 3),
            makeTrack("d", elo = 1480.0, tier = 2, rd = 90.0, playCount = 52, genres = listOf("Pop"), releaseYear = 2022, peakElo = 1600.0, peakRank = 4),
            makeTrack("e", elo = 1320.0, tier = 3, rd = 150.0, playCount = 2, genres = listOf("Pop"), releaseYear = 2023, peakElo = 1350.0, peakRank = 5),
            makeTrack("f", elo = 1240.0, tier = 4, rd = 180.0, playCount = 60, genres = listOf("Electronic"), releaseYear = 1998, peakElo = 1260.0, peakRank = 6),
        )
        val logs = listOf(
            ComparisonLogEntity(
                id = 1L,
                winnerTrackId = "e",
                loserTrackId = "b",
                winnerEloDelta = 34.0, // > 0.55 * kFactor (40) -> upset!
                loserEloDelta = -34.0,
                kFactor = 40.0,
                createdAt = now - 3_600_000L,
            ),
            ComparisonLogEntity(
                id = 2L,
                winnerTrackId = "a",
                loserTrackId = "c",
                winnerEloDelta = 12.0,
                loserEloDelta = -12.0,
                kFactor = 40.0,
                createdAt = now - 7_200_000L,
            ),
        )
        val playEvents = listOf(
            PlayEventEntity(id = 1L, trackId = "a", playedAt = now - 1000L),
            PlayEventEntity(id = 2L, trackId = "b", playedAt = now - 5000L),
        )

        val snapshot = StatsAnalyticsEngine.computeSnapshot(
            tracks = tracks,
            playEvents = playEvents,
            comparisonLogs = logs,
            sessions = emptyList(),
            phase3Config = Phase3TuningConfig(),
            tierCount = 4,
            isSinglePlaylistMode = false,
            nowMs = now,
        )

        assertEquals(6, snapshot.totalTracks)
        assertEquals(6, snapshot.taggedTracksCount)
        assertEquals(6, snapshot.releaseYearTracksCount)

        // Top genre should be Indie Rock (3 high-Elo songs)
        assertEquals("Indie Rock", snapshot.genreRows.first().genreName)
        assertEquals(3, snapshot.genreRows.first().songCount)

        // Golden Era should be 2010s (3 high-Elo tracks)
        val golden = snapshot.eraRows.firstOrNull { it.isGoldenEra }
        assertNotNull(golden)
        assertEquals(2010, golden!!.decadeStart)

        // Quadrants: track "a" has high Elo + low plays -> Hidden Gem; track "f" has low Elo + high plays -> Overplayed (COMFORT_LOOPS)
        val hiddenGemIds = snapshot.scatterPoints.filter { it.quadrant == TasteQuadrant.HIDDEN_GEMS }.map { it.track.trackId }
        val overplayedIds = snapshot.scatterPoints.filter { it.quadrant == TasteQuadrant.COMFORT_LOOPS }.map { it.track.trackId }
        assertTrue("a" in hiddenGemIds)
        assertTrue("f" in overplayedIds)

        // Biggest faller should be track "d" (-120 from peak)
        assertTrue(snapshot.biggestFallers.isNotEmpty())
        assertEquals("d", snapshot.biggestFallers.first().track.trackId)

        // Activity & upset spotlight
        assertEquals(2, snapshot.activityStats.totalLifetimeComparisons)
        val upset = requireNotNull(snapshot.activityStats.biggestUpset)
        assertEquals("e", upset.winnerTrack.trackId)
        assertEquals("b", upset.loserTrack.trackId)
        assertFalse(snapshot.histogramBuckets.isEmpty())
    }

    @Test
    fun backfill_doesNotStampMisleadingPeakRankOnDroppedTrack() {
        val dropped = makeTrack("drop", elo = 1580.0, baseElo = 1500.0, peakElo = null, peakRank = null, history = null)
        val atPeak = makeTrack("top", elo = 1700.0, baseElo = 1700.0, peakElo = null, peakRank = null, history = null)
        val logs = listOf(
            ComparisonLogEntity(
                id = 1L,
                winnerTrackId = "drop",
                loserTrackId = "other",
                winnerEloDelta = 150.0,
                loserEloDelta = -150.0,
                kFactor = 40.0,
                createdAt = 1_700_000_100_000L,
            ),
            ComparisonLogEntity(
                id = 2L,
                winnerTrackId = "other",
                loserTrackId = "drop",
                winnerEloDelta = 70.0,
                loserEloDelta = -70.0,
                kFactor = 40.0,
                createdAt = 1_700_000_200_000L,
            ),
        )
        val updated = TrackPeakTracker.backfillTracksNeedingPeaks(listOf(atPeak, dropped), logs)
            .associateBy { it.trackId }

        assertEquals(1, updated.getValue("top").peakRank)
        assertNull("Dropped track should not stamp its post-drop current rank as peakRank", updated.getValue("drop").peakRank)
    }

    @Test
    fun windowedMovers_ignoreBinarySearchAndFirstFiveCalibrationMatches() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L
        val newTrack = makeTrack("new1", elo = 1850.0, matchCount = 5)
        val settledRiser = makeTrack("settled_up", elo = 1720.0, matchCount = 8)
        val tier1Faller = makeTrack("t1_down", elo = 1880.0, matchCount = 2).copy(tier1Position = 3)

        val logs = buildList {
            // Binary Search placement jump on newTrack (+350) -> MUST be ignored
            add(
                ComparisonLogEntity(
                    id = 1L,
                    sessionId = "__binary_search_placement__",
                    winnerTrackId = "new1",
                    loserTrackId = "x",
                    winnerEloDelta = 350.0,
                    loserEloDelta = 0.0,
                    kFactor = 40.0,
                    createdAt = now - 2 * dayMs,
                ),
            )
            // First 5 calibration matches on newTrack (+100 total) -> MUST be ignored
            repeat(5) { idx ->
                add(
                    ComparisonLogEntity(
                        id = 10L + idx,
                        winnerTrackId = "new1",
                        loserTrackId = "x",
                        winnerEloDelta = 20.0,
                        loserEloDelta = -20.0,
                        kFactor = 40.0,
                        createdAt = now - (10 - idx) * dayMs,
                    ),
                )
            }
            // settledRiser has 5 calibration matches 60d ago + 2 post-calibration wins (10d ago = +36 Elo)
            repeat(5) { idx ->
                add(
                    ComparisonLogEntity(
                        id = 20L + idx,
                        winnerTrackId = "settled_up",
                        loserTrackId = "x",
                        winnerEloDelta = 25.0,
                        loserEloDelta = -25.0,
                        kFactor = 40.0,
                        createdAt = now - (60 + idx) * dayMs,
                    ),
                )
            }
            add(
                ComparisonLogEntity(
                    id = 30L,
                    winnerTrackId = "settled_up",
                    loserTrackId = "x",
                    winnerEloDelta = 18.0,
                    loserEloDelta = -18.0,
                    kFactor = 24.0,
                    createdAt = now - 10 * dayMs,
                ),
            )
            add(
                ComparisonLogEntity(
                    id = 31L,
                    winnerTrackId = "settled_up",
                    loserTrackId = "x",
                    winnerEloDelta = 18.0,
                    loserEloDelta = -18.0,
                    kFactor = 24.0,
                    createdAt = now - 5 * dayMs,
                ),
            )
            // Pre-calibrated Tier 1 track drops -28 Elo 45d ago (should appear in 90d & All-Time, NOT 30d)
            add(
                ComparisonLogEntity(
                    id = 40L,
                    winnerTrackId = "x",
                    loserTrackId = "t1_down",
                    winnerEloDelta = 28.0,
                    loserEloDelta = -28.0,
                    kFactor = 24.0,
                    createdAt = now - 45 * dayMs,
                ),
            )
        }

        val snapshot = StatsAnalyticsEngine.computeSnapshot(
            tracks = listOf(newTrack, settledRiser, tier1Faller),
            playEvents = emptyList(),
            comparisonLogs = logs,
            sessions = emptyList(),
            phase3Config = Phase3TuningConfig(),
            tierCount = 4,
            isSinglePlaylistMode = false,
            nowMs = now,
        )

        val w30 = snapshot.moversByWindow.getValue(com.example.domain.MoverTimeWindow.LAST_30D)
        val w90 = snapshot.moversByWindow.getValue(com.example.domain.MoverTimeWindow.LAST_90D)
        val wAll = snapshot.moversByWindow.getValue(com.example.domain.MoverTimeWindow.ALL_TIME)

        // newTrack must NOT appear in any window
        assertTrue(w30.risers.none { it.track.trackId == "new1" })
        assertTrue(wAll.risers.none { it.track.trackId == "new1" })

        // settledRiser should appear in 30d with +36 (ignoring its 5 calibration matches)
        assertEquals(1, w30.risers.size)
        assertEquals("settled_up", w30.risers.first().track.trackId)
        assertEquals(36.0, w30.risers.first().netDeltaElo, 0.01)

        // tier1Faller dropped 45d ago -> NOT in 30d, YES in 90d
        assertTrue(w30.fallers.isEmpty())
        assertEquals(1, w90.fallers.size)
        assertEquals("t1_down", w90.fallers.first().track.trackId)
        assertEquals(-28.0, w90.fallers.first().netDeltaElo, 0.01)
    }

    @Test
    fun genreMetadataResolver_respectsDeviceLocaleAndMapsDeezerIdsForEnglish() {
        val enUs = java.util.Locale.US
        val enTr = java.util.Locale.Builder().setLanguage("en").setRegion("TR").build()
        val deDe = java.util.Locale.GERMANY
        val jaJp = java.util.Locale.JAPAN

        assertEquals("en-US,en;q=0.9", GenreMetadataResolver.buildAcceptLanguageHeader(enUs))
        assertEquals("en-US,en;q=0.9", GenreMetadataResolver.buildAcceptLanguageHeader(enTr))
        assertEquals("de-DE,de;q=0.9", GenreMetadataResolver.buildAcceptLanguageHeader(deDe))

        assertEquals("US" to "en_us", GenreMetadataResolver.buildItunesLocaleParams(enUs))
        assertEquals("US" to "en_us", GenreMetadataResolver.buildItunesLocaleParams(enTr))
        assertEquals("DE" to null, GenreMetadataResolver.buildItunesLocaleParams(deDe))
        assertEquals("JP" to "ja_jp", GenreMetadataResolver.buildItunesLocaleParams(jaJp))

        assertEquals("Alternative", GenreMetadataResolver.mapDeezerGenreIdToEnglish(85))
        assertEquals("Electronic", GenreMetadataResolver.mapDeezerGenreIdToEnglish(106))
        assertEquals("Hip-Hop / Rap", GenreMetadataResolver.mapDeezerGenreIdToEnglish(116))
        assertEquals("Soundtrack", GenreMetadataResolver.mapDeezerGenreIdToEnglish(173))
    }
}
