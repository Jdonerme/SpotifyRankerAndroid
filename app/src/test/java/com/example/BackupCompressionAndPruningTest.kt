package com.example

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.PlaylistConfig
import com.example.domain.BinarySearchRankEngine
import com.example.domain.ComparisonHistoryPruner
import com.example.domain.DragRankEloEngine
import com.example.domain.DriveBackupEngine
import com.example.domain.NetworkBackupStatus
import com.example.domain.PairwiseMatchmaker
import com.example.domain.RankerBackupManager
import com.example.domain.RankerBackupPayload
import com.example.domain.StagedDriveBackup
import com.example.domain.TrackFormCalculator
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCompressionAndPruningTest {

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    @Test
    fun `song comparison pruning preserves exact Recent Form, 7-day cooldowns, active sessions, and prunes old rows`() {
        val nowMs = 1_800_000_000_000L
        val dayMs = 86_400_000L
        val oldBaseMs = nowMs - 40L * dayMs

        val trackA = sampleTrack("tA", matchCount = 25)
        val trackB = sampleTrack("tB", matchCount = 25)
        val trackC = sampleTrack("tC", matchCount = 5)

        val logs = mutableListOf<ComparisonLogEntity>()
        var nextId = 1L

        // 15 old 1v1 matches between tA and tB (all > 7 days old) -> only newest 10 should survive
        for (i in 1..15) {
            val aWins = i % 2 == 0
            logs.add(
                ComparisonLogEntity(
                    id = nextId++,
                    sessionId = null,
                    winnerTrackId = if (aWins) "tA" else "tB",
                    loserTrackId = if (aWins) "tB" else "tA",
                    isTie = false,
                    winnerEloDelta = 12.0,
                    loserEloDelta = -12.0,
                    kFactor = 24.0,
                    createdAt = oldBaseMs + i * 60_000L,
                ),
            )
        }

        // Old drag-reorder & binary-search placement rows (> 7 days old) -> should be pruned
        val oldDragId = nextId++
        logs.add(
            ComparisonLogEntity(
                id = oldDragId,
                sessionId = DragRankEloEngine.DRAG_REORDER_LOG_TAG,
                winnerTrackId = "tA",
                loserTrackId = "tB",
                isTie = false,
                winnerEloDelta = 25.0,
                loserEloDelta = 0.0,
                kFactor = 0.0,
                createdAt = oldBaseMs + 20 * 60_000L,
            ),
        )
        val oldBinaryId = nextId++
        logs.add(
            ComparisonLogEntity(
                id = oldBinaryId,
                sessionId = BinarySearchRankEngine.BINARY_SEARCH_LOG_TAG,
                winnerTrackId = "tA",
                loserTrackId = "tC",
                isTie = false,
                winnerEloDelta = 18.0,
                loserEloDelta = 0.0,
                kFactor = 0.0,
                createdAt = oldBaseMs + 21 * 60_000L,
            ),
        )

        // Old log belonging to an ACTIVE surviving session -> must be kept even if outside top 10
        val activeSessionLogId = nextId++
        logs.add(
            ComparisonLogEntity(
                id = activeSessionLogId,
                sessionId = "sess_active",
                winnerTrackId = "tA",
                loserTrackId = "tB",
                isTie = false,
                winnerEloDelta = 10.0,
                loserEloDelta = -10.0,
                kFactor = 20.0,
                createdAt = oldBaseMs - 10L * dayMs,
            ),
        )

        // Collapsed multi-pair batch session write for tC (only 1 form event for tC, older than 7d) -> all 3 rows kept
        val batchTs = oldBaseMs + 30 * 60_000L
        val batchIds = mutableListOf<Long>()
        repeat(3) { idx ->
            val id = nextId++
            batchIds.add(id)
            logs.add(
                ComparisonLogEntity(
                    id = id,
                    sessionId = "sess_expired_batch",
                    winnerTrackId = "tC",
                    loserTrackId = "tB",
                    isTie = false,
                    winnerEloDelta = 5.0 + idx,
                    loserEloDelta = -(5.0 + idx),
                    kFactor = 16.0,
                    createdAt = batchTs,
                ),
            )
        }

        // Recent match within 7-day cooldown (even if a placement log) -> kept
        val recentCooldownId = nextId++
        logs.add(
            ComparisonLogEntity(
                id = recentCooldownId,
                sessionId = DragRankEloEngine.DRAG_REORDER_LOG_TAG,
                winnerTrackId = "tA",
                loserTrackId = "tB",
                isTie = false,
                winnerEloDelta = 8.0,
                loserEloDelta = 0.0,
                kFactor = 0.0,
                createdAt = nowMs - 2L * dayMs,
            ),
        )

        val plan = ComparisonHistoryPruner.planSongLogPruning(
            logs = logs,
            activeSessionIds = setOf("sess_active"),
            nowMs = nowMs,
        )

        // Exact form preservation for every single track!
        for (track in listOf(trackA, trackB, trackC)) {
            val formBefore = TrackFormCalculator.fromLogs(track, logs, nowMs = nowMs)
            val formAfter = TrackFormCalculator.fromLogs(track, plan.keptLogs, nowMs = nowMs)
            assertEquals("Form mismatch for ${track.trackId}", formBefore, formAfter)
        }

        val keptIds = plan.keptLogs.map { it.id }.toSet()
        // First 5 old 1v1 matches (ids 1..5) and old placement rows are pruned
        for (oldId in 1L..5L) {
            assertTrue("Expected old log $oldId to be pruned", oldId in plan.deletedIds)
        }
        assertTrue(oldDragId in plan.deletedIds)
        assertTrue(oldBinaryId in plan.deletedIds)

        // Active session log, recent cooldown log, and full collapsed batch for tC are retained
        assertTrue(activeSessionLogId in keptIds)
        assertTrue(recentCooldownId in keptIds)
        assertTrue(batchIds.all { it in keptIds })
        assertEquals(logs.size, plan.keptLogs.size + plan.deletedIds.size)
    }

    @Test
    fun `entity comparison pruning preserves Recent Form and separates album vs artist deleted counts`() {
        val nowMs = 1_800_000_000_000L
        val dayMs = 86_400_000L
        val oldBaseMs = nowMs - 30L * dayMs

        val albumA = sampleEntity("album:a", FavoriteEntityType.ALBUM, matchCount = 14)
        val albumB = sampleEntity("album:b", FavoriteEntityType.ALBUM, matchCount = 14)
        val artistA = sampleEntity("artist:a", FavoriteEntityType.ARTIST, matchCount = 12)
        val artistB = sampleEntity("artist:b", FavoriteEntityType.ARTIST, matchCount = 12)

        val logs = mutableListOf<EntityComparisonLogEntity>()
        var nextId = 1L

        // 14 old album matches -> 4 oldest pruned
        for (i in 1..14) {
            logs.add(
                EntityComparisonLogEntity(
                    id = nextId++,
                    entityType = FavoriteEntityType.ALBUM.dbValue,
                    winnerEntityKey = if (i % 2 == 0) albumA.entityKey else albumB.entityKey,
                    loserEntityKey = if (i % 2 == 0) albumB.entityKey else albumA.entityKey,
                    isTie = false,
                    winnerEloDelta = 11.0,
                    loserEloDelta = -11.0,
                    kFactor = 22.0,
                    createdAt = oldBaseMs + i * 60_000L,
                ),
            )
        }
        // 12 old artist matches -> 2 oldest pruned
        for (i in 1..12) {
            logs.add(
                EntityComparisonLogEntity(
                    id = nextId++,
                    entityType = FavoriteEntityType.ARTIST.dbValue,
                    winnerEntityKey = artistA.entityKey,
                    loserEntityKey = artistB.entityKey,
                    isTie = false,
                    winnerEloDelta = 9.0,
                    loserEloDelta = -9.0,
                    kFactor = 18.0,
                    createdAt = oldBaseMs + i * 60_000L,
                ),
            )
        }
        // 1 old artist placement log (zero loser delta) -> pruned
        logs.add(
            EntityComparisonLogEntity(
                id = nextId++,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                winnerEntityKey = artistA.entityKey,
                loserEntityKey = artistB.entityKey,
                isTie = false,
                winnerEloDelta = 20.0,
                loserEloDelta = 0.0,
                kFactor = 0.0,
                createdAt = oldBaseMs + 99 * 60_000L,
            ),
        )

        val plan = ComparisonHistoryPruner.planEntityLogPruning(logs = logs, nowMs = nowMs)
        assertEquals(4, plan.deletedAlbumCount)
        assertEquals(3, plan.deletedArtistCount)
        assertEquals(7, plan.deletedIds.size)

        for (entity in listOf(albumA, albumB, artistA, artistB)) {
            val before = TrackFormCalculator.fromEntityLogs(entity, logs, nowMs = nowMs)
            val after = TrackFormCalculator.fromEntityLogs(entity, plan.keptLogs, nowMs = nowMs)
            assertEquals("Entity form mismatch for ${entity.entityKey}", before, after)
        }
    }

    @Test
    fun `backupManager writes compressed gzip and auto-detects both gzip and legacy plain JSON on import`() = runBlocking {
        val nowMs = 1_800_000_000_000L
        val tracks = (1..40).map { i -> sampleTrack("track_$i", matchCount = i) }
        val playEvents = (1..80).map { i ->
            PlayEventEntity(
                id = i.toLong(),
                trackId = "track_${(i % 40) + 1}",
                playedAt = nowMs - i * 3_600_000L,
                sessionId = "sess_1",
            )
        }
        val payload = RankerBackupPayload(
            exportedAtMs = nowMs,
            playlistConfig = PlaylistConfig(tier1Id = "tier1_pl"),
            modifierConfig = ModifierPlaylistConfig(),
            tracks = tracks,
            playEvents = playEvents,
            rankingSessions = listOf(
                RankingSessionEntity(
                    sessionId = "sess_1",
                    startedAt = nowMs - 10_000L,
                    endedAt = nowMs,
                    trackCount = 4,
                    comparisonsDone = 2,
                ),
            ),
            comparisonLogs = listOf(
                ComparisonLogEntity(
                    id = 1L,
                    winnerTrackId = "track_1",
                    loserTrackId = "track_2",
                    winnerEloDelta = 10.0,
                    loserEloDelta = -10.0,
                    kFactor = 20.0,
                    createdAt = nowMs,
                ),
            ),
            prunedSongComparisonsCount = 249,
            prunedAlbumComparisonsCount = 17,
            prunedArtistComparisonsCount = 9,
        )

        val rawJsonBytes = moshi.adapter(RankerBackupPayload::class.java).toJson(payload).toByteArray(Charsets.UTF_8)

        // Write gzip using RankerBackupManager.writeGzipPayload
        val gzOut = ByteArrayOutputStream()
        RankerBackupManager.writeGzipPayload(moshi, payload, gzOut)
        val gzBytes = gzOut.toByteArray()

        // Gzip magic bytes & strong compression ratio
        assertEquals(0x1F.toByte(), gzBytes[0])
        assertEquals(0x8B.toByte(), gzBytes[1])
        assertTrue(
            "Expected gzip (${gzBytes.size}B) to be much smaller than raw JSON (${rawJsonBytes.size}B)",
            gzBytes.size < rawJsonBytes.size / 3,
        )

        // 1. Auto-detect and parse GZIP stream
        val fromGzip = RankerBackupManager.parseAndValidateStream(moshi, ByteArrayInputStream(gzBytes))
        assertEquals(40, fromGzip.trackCount)
        assertEquals(80, fromGzip.playEventCount)
        assertEquals(250, fromGzip.comparisonCount) // 1 active log + 249 pruned offset
        assertEquals(249, fromGzip.payload.prunedSongComparisonsCount)
        assertEquals(17, fromGzip.payload.prunedAlbumComparisonsCount)
        assertEquals(9, fromGzip.payload.prunedArtistComparisonsCount)

        // 2. Auto-detect and parse legacy plain JSON stream (without pruned count fields)
        val legacyJson = rawJsonBytes.toString(Charsets.UTF_8)
            .replace(""""prunedSongComparisonsCount":249,""", "")
            .replace(""""prunedAlbumComparisonsCount":17,""", "")
            .replace(""""prunedArtistComparisonsCount":9,""", "")
            .replace(""","prunedSongComparisonsCount":249""", "")
            .replace(""","prunedAlbumComparisonsCount":17""", "")
            .replace(""","prunedArtistComparisonsCount":9""", "")
        val fromLegacy = RankerBackupManager.parseAndValidateStream(
            moshi,
            ByteArrayInputStream(legacyJson.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(40, fromLegacy.trackCount)
        assertEquals(80, fromLegacy.playEventCount)
        assertEquals(1, fromLegacy.comparisonCount)
        assertEquals(0, fromLegacy.payload.prunedSongComparisonsCount)
    }

    @Test
    fun `driveBackupEngine size warning only triggers off unmetered Wi-Fi`() {
        val dummyFile = File("dummy.json.gz")
        val tenMb = 10L * DriveBackupEngine.BYTES_PER_MB
        val oneMb = 1L * DriveBackupEngine.BYTES_PER_MB

        // 1. Unmetered Wi-Fi + large 10 MB file (threshold 5 MB) -> NO prompt!
        val largeOnWifi = StagedDriveBackup(
            tempFile = dummyFile,
            fileName = "spotify-ranker-20261230.json.gz",
            sizeBytes = tenMb,
            trackCount = 5000,
            playEventCount = 20000,
            dataVersionMs = 1L,
            isAutoTrigger = true,
            networkStatus = NetworkBackupStatus(isOnline = true, isUnmeteredWifi = true),
            warnOnCellular = true,
            largeFilePromptMb = 5,
        )
        assertFalse(largeOnWifi.triggersNonWifiPrompt)
        assertFalse(largeOnWifi.triggersLargeFilePrompt)
        assertFalse(largeOnWifi.needsUserConfirmation)

        // 2. Cellular + large 10 MB file with warnOnCellular=false -> STILL triggers large cellular prompt!
        val largeOnCellularWarnOff = largeOnWifi.copy(
            networkStatus = NetworkBackupStatus(isOnline = true, isUnmeteredWifi = false),
            warnOnCellular = false,
        )
        assertFalse(largeOnCellularWarnOff.triggersNonWifiPrompt)
        assertTrue(largeOnCellularWarnOff.triggersLargeFilePrompt)
        assertTrue(largeOnCellularWarnOff.needsUserConfirmation)

        // 3. Cellular + small 1 MB file with warnOnCellular=true -> triggers cellular prompt only
        val smallOnCellularWarnOn = largeOnWifi.copy(
            sizeBytes = oneMb,
            networkStatus = NetworkBackupStatus(isOnline = true, isUnmeteredWifi = false),
            warnOnCellular = true,
        )
        assertTrue(smallOnCellularWarnOn.triggersNonWifiPrompt)
        assertFalse(smallOnCellularWarnOn.triggersLargeFilePrompt)
        assertTrue(smallOnCellularWarnOn.needsUserConfirmation)

        // 4. Cellular + small 1 MB file with warnOnCellular=false -> silent upload
        val smallOnCellularWarnOff = smallOnCellularWarnOn.copy(warnOnCellular = false)
        assertFalse(smallOnCellularWarnOff.needsUserConfirmation)
    }

    private fun sampleTrack(id: String, matchCount: Int): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = "Title $id",
        artist = "Artist $id",
        currentTier = 1,
        elo = 1650.0,
        ratingDeviation = 110.0,
        baseElo = 1600.0,
        matchCount = matchCount,
        playCount = 12,
        updatedAt = 1_790_000_000_000L,
    )

    private fun sampleEntity(key: String, type: FavoriteEntityType, matchCount: Int): FavoriteEntityElo =
        FavoriteEntityElo(
            entityKey = key,
            entityType = type.dbValue,
            displayName = "Name $key",
            elo = 1550.0,
            ratingDeviation = 120.0,
            baseElo = 1500.0,
            matchCount = matchCount,
            rankedSongCount = 6,
            updatedAt = 1_790_000_000_000L,
        )
}
