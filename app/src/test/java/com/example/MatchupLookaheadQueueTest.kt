package com.example

import com.example.domain.MatchupLookaheadQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchupLookaheadQueueTest {

    private data class DummyMatchup(
        val id: String,
        val scoreA: Int = 1500,
    )

    @Test
    fun resetAndAdvanceFollowFifoOrderAndTrackRefill() {
        val queue = MatchupLookaheadQueue<DummyMatchup>(targetBufferSize = 3)
        val m1 = DummyMatchup("m1")
        val m2 = DummyMatchup("m2")
        val m3 = DummyMatchup("m3")
        val m4 = DummyMatchup("m4")

        queue.reset(firstMatchup = m1, initialUpcoming = listOf(m2, m3, m4))

        assertEquals(m1, queue.current)
        assertEquals(3, queue.bufferedCount)
        assertFalse(queue.needsRefill)
        assertEquals(listOf(m1, m2, m3, m4), queue.snapshotAll())

        assertEquals(m2, queue.advance())
        assertEquals(m2, queue.current)
        assertEquals(2, queue.bufferedCount)
        assertTrue(queue.needsRefill)

        val m5 = DummyMatchup("m5")
        queue.enqueueUpcoming(m5)
        assertEquals(3, queue.bufferedCount)
        assertFalse(queue.needsRefill)
        assertEquals(listOf(m3, m4, m5), queue.peekUpcoming())
    }

    @Test
    fun undoAndReAdvanceReturnsExactSameNextMatchup() {
        val queue = MatchupLookaheadQueue<DummyMatchup>(targetBufferSize = 5)
        val m1 = DummyMatchup("m1")
        val m2 = DummyMatchup("m2")
        val m3 = DummyMatchup("m3")

        queue.reset(firstMatchup = m1, initialUpcoming = listOf(m2, m3))

        // User votes on m1 -> sees m2
        assertEquals(m2, queue.advance())
        assertEquals(m2, queue.current)

        // User clicks Undo -> returns to m1, and m2 is pushed back to the front of upcoming
        queue.undoTo(m1)
        assertEquals(m1, queue.current)
        assertEquals(m2, queue.peekNext())
        assertEquals(listOf(m2, m3), queue.peekUpcoming())

        // User re-picks a different outcome on m1 -> must still see the exact same m2, then m3
        assertEquals(m2, queue.advance())
        assertEquals(m3, queue.advance())
    }

    @Test
    fun multiStepUndoPreservesExactSequenceOfPreloadedCards() {
        val queue = MatchupLookaheadQueue<DummyMatchup>(targetBufferSize = 5)
        val cards = (1..5).map { DummyMatchup("m$it") }
        queue.reset(firstMatchup = cards[0], initialUpcoming = cards.drop(1))

        // Advance through m1 -> m2 -> m3 -> m4
        assertEquals(cards[1], queue.advance())
        assertEquals(cards[2], queue.advance())
        assertEquals(cards[3], queue.advance())
        assertEquals(cards[3], queue.current)

        // Undo 3 times back to m1
        queue.undoTo(cards[2])
        queue.undoTo(cards[1])
        queue.undoTo(cards[0])

        assertEquals(cards[0], queue.current)
        assertEquals(cards.drop(1), queue.peekUpcoming())

        // Advancing again replays m2, m3, m4, m5 in identical order
        assertEquals(cards[1], queue.advance())
        assertEquals(cards[2], queue.advance())
        assertEquals(cards[3], queue.advance())
        assertEquals(cards[4], queue.advance())
    }

    @Test
    fun transformAllRefreshesCurrentAndBufferedEntriesInPlace() {
        val queue = MatchupLookaheadQueue<DummyMatchup>(targetBufferSize = 3)
        queue.reset(
            firstMatchup = DummyMatchup("m1", 1500),
            initialUpcoming = listOf(DummyMatchup("m2", 1500), DummyMatchup("m3", 1600)),
        )

        queue.transformAll { it.copy(scoreA = it.scoreA + 25) }

        assertEquals(DummyMatchup("m1", 1525), queue.current)
        assertEquals(
            listOf(DummyMatchup("m2", 1525), DummyMatchup("m3", 1625)),
            queue.peekUpcoming(),
        )
    }

    @Test
    fun advanceWhenEmptyUsesFallbackAndClearResetsQueue() {
        val queue = MatchupLookaheadQueue<DummyMatchup>(targetBufferSize = 2)
        val m1 = DummyMatchup("m1")
        val fallback = DummyMatchup("fallback")

        queue.reset(firstMatchup = m1)
        assertEquals(fallback, queue.advance(fallback = fallback))
        assertEquals(fallback, queue.current)
        assertNull(queue.advance())

        queue.enqueueUpcoming(listOf(m1, fallback))
        assertEquals(2, queue.bufferedCount)
        queue.clear()
        assertNull(queue.current)
        assertEquals(0, queue.bufferedCount)
        assertTrue(queue.needsRefill)
    }
}
