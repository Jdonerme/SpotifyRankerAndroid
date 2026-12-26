package com.example

import com.example.data.db.TrackEloEntity
import com.example.domain.EditModeReorderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditModeReorderSessionTest {

    private fun track(id: String, title: String, elo: Double, tier: Int = 1) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = "Artist",
        currentTier = tier,
        elo = elo,
        ratingDeviation = 100.0,
        baseElo = elo,
        matchCount = 5,
        updatedAt = 1_750_000_000_000L,
    )

    private fun sampleTracks() = listOf(
        track("t1", "Song 1", 1800.0),
        track("t2", "Song 2", 1750.0),
        track("t3", "Song 3", 1700.0),
        track("t4", "Song 4", 1650.0),
        track("t5", "Song 5", 1600.0),
    )

    @Test
    fun `summary and commit payload include only dragged song and skip dragged-past songs`() {
        val base = sampleTracks()
        // Drag Song 5 (#5) up between Song 1 and Song 2 (#2)
        val session = EditModeReorderSession.applyDrag(
            existingSession = null,
            allDbTracksPureElo = base,
            visibleTracks = base,
            fromIndex = 4,
            toIndex = 1,
            nowMs = 2_000_000L,
        )
        assertNotNull(session)

        val summaries = EditModeReorderSession.buildMoveSummaries(session)
        assertEquals(1, summaries.size)
        assertEquals("t5", summaries[0].trackId)
        assertEquals(5, summaries[0].beforeRank)
        assertEquals(2, summaries[0].afterRank)
        assertTrue(summaries[0].eloDelta > 0.0)

        val payload = EditModeReorderSession.buildCommitPayload(session)
        assertNotNull(payload)
        assertEquals(listOf("t5"), payload!!.updatedTracks.map { it.trackId })
    }

    @Test
    fun `dragging the same song multiple times coalesces into one net move entry`() {
        val base = sampleTracks()
        // First drag t5 from #5 -> #3
        val s1 = EditModeReorderSession.applyDrag(null, base, base, fromIndex = 4, toIndex = 2, nowMs = 1L)
        assertNotNull(s1)
        val afterS1 = EditModeReorderSession.applyOverlay(s1!!.baselineTracks, s1.overlaidById)

        // Second drag t5 from #3 -> #1
        val s2 = EditModeReorderSession.applyDrag(s1, afterS1, afterS1, fromIndex = 2, toIndex = 0, nowMs = 2L)
        assertNotNull(s2)

        val summaries = EditModeReorderSession.buildMoveSummaries(s2)
        assertEquals(1, summaries.size)
        assertEquals("t5", summaries[0].trackId)
        assertEquals(5, summaries[0].beforeRank)
        assertEquals(1, summaries[0].afterRank)
    }

    @Test
    fun `multiple distinct dragged songs appear in summary while bystanders stay excluded`() {
        val base = sampleTracks()
        // Drag t5 to #2
        val s1 = EditModeReorderSession.applyDrag(null, base, base, fromIndex = 4, toIndex = 1, nowMs = 1L)!!
        val afterS1 = EditModeReorderSession.applyOverlay(s1.baselineTracks, s1.overlaidById)
        // Drag t4 (now at #5) to #3
        val idxT4 = afterS1.indexOfFirst { it.trackId == "t4" }
        val s2 = EditModeReorderSession.applyDrag(s1, afterS1, afterS1, fromIndex = idxT4, toIndex = 2, nowMs = 2L)!!

        val summaries = EditModeReorderSession.buildMoveSummaries(s2)
        assertEquals(listOf("t5", "t4"), summaries.map { it.trackId })

        val payload = EditModeReorderSession.buildCommitPayload(s2)!!
        assertEquals(setOf("t5", "t4"), payload.updatedTracks.map { it.trackId }.toSet())
    }

    @Test
    fun `undoLastDrag reverts latest staged move cleanly in memory`() {
        val base = sampleTracks()
        val s1 = EditModeReorderSession.applyDrag(null, base, base, fromIndex = 4, toIndex = 1, nowMs = 1L)!!
        val afterS1 = EditModeReorderSession.applyOverlay(s1.baselineTracks, s1.overlaidById)
        val idxT4 = afterS1.indexOfFirst { it.trackId == "t4" }
        val s2 = EditModeReorderSession.applyDrag(s1, afterS1, afterS1, fromIndex = idxT4, toIndex = 2, nowMs = 2L)!!

        val undoneOne = EditModeReorderSession.undoLastDrag(s2)
        assertNotNull(undoneOne)
        assertEquals(listOf("t5"), EditModeReorderSession.buildMoveSummaries(undoneOne).map { it.trackId })

        val undoneAll = EditModeReorderSession.undoLastDrag(undoneOne)
        assertNull(undoneAll)
        assertTrue(EditModeReorderSession.buildMoveSummaries(undoneAll).isEmpty())
    }
}
