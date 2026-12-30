package com.example

import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.SessionProgressStore
import com.example.domain.ListeningHistorySyncer
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchup
import com.example.ui.sessions.SessionCardItem
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPauseResumeTest {

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    @Test
    fun `burst progress persists across store restart and rehydrates with fresh Elos`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_burst").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store1 = SessionProgressStore(file, moshi)

            val t1 = sampleTrack("t1", "Song One", elo = 1500.0)
            val t2 = sampleTrack("t2", "Song Two", elo = 1510.0)
            val t3 = sampleTrack("t3", "Song Three", elo = 1490.0)
            val t4 = sampleTrack("t4", "Song Four", elo = 1520.0)
            val queue = listOf(
                PairwiseMatchup(t1, t2, MatchupBucket.IN_SESSION_CLOSE),
                PairwiseMatchup(t2, t3, MatchupBucket.LIBRARY_ANCHOR),
                PairwiseMatchup(t3, t4, MatchupBucket.IN_SESSION_WIDENED),
                PairwiseMatchup(t1, t4, MatchupBucket.IN_SESSION_CLOSE),
            )

            // User completed 2 of 4 matchups and exited / app was killed
            store1.saveBurstProgress(
                sessionId = "sess_1",
                queue = queue,
                queueIndex = 2,
                comparisonsInRun = 2,
                runMoversDeltaByTrackId = mapOf("t1" to 14.5, "t2" to -6.0),
            )

            assertTrue(file.exists())
            assertEquals(setOf("sess_1"), store1.inProgressSessionIds())

            // Simulate process death & cold app restart with a brand new store instance
            val store2 = SessionProgressStore(file, moshi)
            val saved = store2.get("sess_1")?.burst
            assertNotNull(saved)
            assertEquals(4, saved!!.totalCount)
            assertEquals(2, saved.queueIndex)
            assertEquals(2, saved.remainingCount)
            assertEquals(2, saved.comparisonsInRun)
            assertTrue(saved.hasProgress)

            // Rehydrate with updated Elos from DB
            val freshTracksById = mapOf(
                "t1" to t1.copy(elo = 1514.5, matchCount = 5),
                "t2" to t2.copy(elo = 1504.0, matchCount = 5),
                "t3" to t3.copy(elo = 1498.0, matchCount = 4),
                "t4" to t4.copy(elo = 1520.0, matchCount = 3),
            )
            val resumed = SessionProgressStore.rehydrateBurst(saved, freshTracksById)
            assertNotNull(resumed)
            assertEquals(4, resumed!!.queue.size)
            assertEquals(2, resumed.queueIndex)
            assertEquals(2, resumed.comparisonsInRun)
            assertEquals("t3", resumed.queue[resumed.queueIndex].trackA.trackId)
            assertEquals("t4", resumed.queue[resumed.queueIndex].trackB.trackId)
            assertEquals(MatchupBucket.IN_SESSION_WIDENED, resumed.queue[resumed.queueIndex].bucket)
            assertEquals(1498.0, resumed.queue[resumed.queueIndex].trackA.elo, 0.001)
            assertEquals("Song One", resumed.runMovers["t1"]?.first)
            assertEquals(14.5, resumed.runMovers["t1"]!!.second, 0.001)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `zero progress burst is not saved and undo back to zero clears saved progress`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_zero").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store = SessionProgressStore(file, moshi)

            val t1 = sampleTrack("t1", "A")
            val t2 = sampleTrack("t2", "B")
            val t3 = sampleTrack("t3", "C")
            val queue = listOf(
                PairwiseMatchup(t1, t2, MatchupBucket.IN_SESSION_CLOSE),
                PairwiseMatchup(t2, t3, MatchupBucket.IN_SESSION_CLOSE),
            )

            // Opening and backing out at 0/2 should not mark session as in progress
            store.saveBurstProgress("sess_1", queue, queueIndex = 0, comparisonsInRun = 0, emptyMap())
            assertNull(store.get("sess_1"))
            assertFalse(file.exists())

            // Vote once -> saved
            store.saveBurstProgress("sess_1", queue, queueIndex = 1, comparisonsInRun = 1, mapOf("t1" to 12.0))
            assertNotNull(store.get("sess_1"))
            assertTrue(file.exists())

            // Undo back to 0/2 -> cleared and file cleaned up
            store.saveBurstProgress("sess_1", queue, queueIndex = 0, comparisonsInRun = 0, emptyMap())
            assertNull(store.get("sess_1"))
            assertFalse(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rehydrateBurst handles deleted tracks cleanly while preserving exact next remaining matchup`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_deleted").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store = SessionProgressStore(file, moshi)

            val t1 = sampleTrack("t1", "One")
            val t2 = sampleTrack("t2", "Two")
            val t3 = sampleTrack("t3", "Three")
            val t4 = sampleTrack("t4", "Four")
            val queue = listOf(
                PairwiseMatchup(t1, t2, MatchupBucket.IN_SESSION_CLOSE), // idx 0 (done, t2 deleted)
                PairwiseMatchup(t1, t3, MatchupBucket.IN_SESSION_CLOSE), // idx 1 (done, survives)
                PairwiseMatchup(t2, t4, MatchupBucket.IN_SESSION_CLOSE), // idx 2 (next, t2 deleted)
                PairwiseMatchup(t3, t4, MatchupBucket.LIBRARY_ANCHOR),   // idx 3 (survives -> new next!)
            )

            store.saveBurstProgress("sess_1", queue, queueIndex = 2, comparisonsInRun = 2, emptyMap())
            val saved = store.get("sess_1")!!.burst!!

            // Track t2 was deleted from library
            val tracksById = mapOf("t1" to t1, "t3" to t3, "t4" to t4)
            val resumed = SessionProgressStore.rehydrateBurst(saved, tracksById)
            assertNotNull(resumed)
            assertEquals(2, resumed!!.queue.size)
            assertEquals(1, resumed.queueIndex)
            assertEquals("t3", resumed.queue[resumed.queueIndex].trackA.trackId)
            assertEquals("t4", resumed.queue[resumed.queueIndex].trackB.trackId)

            // If all remaining tracks are deleted, returns null to regenerate cleanly
            val emptyResumed = SessionProgressStore.rehydrateBurst(saved, mapOf("t1" to t1, "t3" to t3))
            assertNull(emptyResumed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reorder draft persists across restart, preserves anchors, and clears on reset`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_reorder").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store1 = SessionProgressStore(file, moshi)

            val t1 = sampleTrack("t1", "One", elo = 1600.0)
            val t2 = sampleTrack("t2", "Two", elo = 1550.0)
            val t3 = sampleTrack("t3", "Three", elo = 1500.0)
            val anchor = sampleTrack("a1", "Anchor", elo = 1560.0)

            val initial = listOf("t1", "a1", "t2", "t3")
            val reordered = listOf("t3", "t1", "a1", "t2")

            store1.saveReorderDraft(
                sessionId = "sess_order",
                orderedTrackIds = reordered,
                initialTrackIds = initial,
                anchorTrackIds = setOf("a1"),
                isPostCardFinalize = false,
            )

            // Restart store
            val store2 = SessionProgressStore(file, moshi)
            val savedDraft = store2.get("sess_order")?.reorderDraft
            assertNotNull(savedDraft)
            assertTrue(savedDraft!!.hasChanges)

            val tracksById = mapOf(
                "t1" to t1.copy(elo = 1612.0),
                "t2" to t2,
                "t3" to t3,
                "a1" to anchor,
            )
            val resumed = SessionProgressStore.rehydrateReorderDraft(
                saved = savedDraft,
                expectedSessionTrackIds = setOf("t1", "t2", "t3"),
                tracksById = tracksById,
                expectedIsPostCardFinalize = false,
            )
            assertNotNull(resumed)
            assertEquals(reordered, resumed!!.reorderTracks.map { it.trackId })
            assertEquals(initial, resumed.initialTracks.map { it.trackId })
            assertEquals(setOf("a1"), resumed.anchorTrackIds)
            assertEquals(1612.0, resumed.reorderTracks[1].elo, 0.001)

            // Post-card finalize flag mismatch returns null
            assertNull(
                SessionProgressStore.rehydrateReorderDraft(
                    saved = savedDraft,
                    expectedSessionTrackIds = setOf("t1", "t2", "t3"),
                    tracksById = tracksById,
                    expectedIsPostCardFinalize = true,
                ),
            )

            // Resetting back to initial order clears the draft
            store2.saveReorderDraft(
                sessionId = "sess_order",
                orderedTrackIds = initial,
                initialTrackIds = initial,
                anchorTrackIds = setOf("a1"),
                isPostCardFinalize = false,
            )
            assertNull(store2.get("sess_order"))
            assertFalse(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `paused in-progress session with zero DB comparisons is protected from coalescing`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_lock").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store = SessionProgressStore(file, moshi)

            // User started reordering sess_a (0 DB comparisons yet) and left
            store.saveReorderDraft(
                sessionId = "sess_a",
                orderedTrackIds = listOf("t3", "t1", "t2"),
                initialTrackIds = listOf("t1", "t2", "t3"),
                anchorTrackIds = emptySet(),
                isPostCardFinalize = false,
            )

            val sessA = RankingSessionEntity(
                sessionId = "sess_a",
                startedAt = 1_000L,
                endedAt = 2_000L,
                trackCount = 3,
                comparisonsDone = 0,
                status = RankingSessionEntity.STATUS_PENDING,
            )
            val sessB = RankingSessionEntity(
                sessionId = "sess_b",
                startedAt = 5_000L,
                endedAt = 6_000L,
                trackCount = 3,
                comparisonsDone = 0,
                status = RankingSessionEntity.STATUS_PENDING,
            )
            val events = listOf(
                PlayEventEntity(id = 1, trackId = "t1", playedAt = 1_000L, sessionId = "sess_a", isRanked = false),
                PlayEventEntity(id = 2, trackId = "t2", playedAt = 1_500L, sessionId = "sess_a", isRanked = false),
                PlayEventEntity(id = 3, trackId = "t3", playedAt = 2_000L, sessionId = "sess_a", isRanked = false),
                PlayEventEntity(id = 4, trackId = "t4", playedAt = 5_000L, sessionId = "sess_b", isRanked = false),
                PlayEventEntity(id = 5, trackId = "t5", playedAt = 5_500L, sessionId = "sess_b", isRanked = false),
                PlayEventEntity(id = 6, trackId = "t6", playedAt = 6_000L, sessionId = "sess_b", isRanked = false),
            )

            val grouped = ListeningHistorySyncer.groupPlaysIntoSessions(
                newPlays = emptyList(),
                existingPendingSessions = listOf(sessA, sessB),
                existingEvents = events,
                minBatchTracks = 20,
                maxBatchTracks = 35,
                lockedSessionIds = store.inProgressSessionIds(),
            )

            // Because sess_a is locked via SessionProgressStore, it must NOT be deleted or merged into sess_b
            assertFalse("sess_a" in grouped.sessionIdsToDelete)
            assertFalse(grouped.eventReassignments.any { (eventId, targetSid) -> targetSid == "sess_b" && eventId in listOf(1L, 2L, 3L) })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `retainOnly prunes orphaned sessions and SessionCardItem computes in-progress states accurately`() = runBlocking {
        val dir = Files.createTempDirectory("session_progress_prune").toFile()
        try {
            val file = File(dir, "session_progress_v1.json")
            val store = SessionProgressStore(file, moshi)
            val t1 = sampleTrack("t1", "One")
            val t2 = sampleTrack("t2", "Two")
            val queue = listOf(
                PairwiseMatchup(t1, t2, MatchupBucket.IN_SESSION_CLOSE),
                PairwiseMatchup(t2, t1, MatchupBucket.IN_SESSION_CLOSE),
            )

            store.saveBurstProgress("keep_me", queue, queueIndex = 1, comparisonsInRun = 1, emptyMap())
            store.saveBurstProgress("drop_me", queue, queueIndex = 1, comparisonsInRun = 1, emptyMap())

            store.retainOnly(setOf("keep_me"))
            assertNotNull(store.get("keep_me"))
            assertNull(store.get("drop_me"))

            val baseSession = RankingSessionEntity(
                sessionId = "keep_me",
                startedAt = 1_000L,
                endedAt = 2_000L,
                trackCount = 4,
                comparisonsDone = 0,
                status = RankingSessionEntity.STATUS_PENDING,
            )
            val freshCard = SessionCardItem(baseSession, listOf(t1, t2), canDragReorder = false)
            assertFalse(freshCard.isInProgress)
            assertNull(freshCard.savedBurstRemainingCount)

            val pausedBurstCard = SessionCardItem(
                session = baseSession,
                previewTracks = listOf(t1, t2),
                canDragReorder = false,
                savedBurstDoneCount = 3,
                savedBurstTotalCount = 10,
            )
            assertTrue(pausedBurstCard.isInProgress)
            assertEquals(7, pausedBurstCard.savedBurstRemainingCount)

            val fallbackDbProgressCard = SessionCardItem(
                session = baseSession.copy(comparisonsDone = 2),
                previewTracks = listOf(t1, t2),
                canDragReorder = false,
            )
            assertTrue(fallbackDbProgressCard.isInProgress)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sampleTrack(
        id: String,
        title: String,
        elo: Double = 1500.0,
    ) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = "Artist",
        albumName = "Album",
        currentTier = 1,
        elo = elo,
        ratingDeviation = 180.0,
        baseElo = elo,
        matchCount = 2,
        playCount = 4,
        lastPlayedAt = 1_000L,
        updatedAt = 1_000L,
    )
}
