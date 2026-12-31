package com.example.domain

/**
 * Deterministic lookahead buffer for pairwise ranking arenas (Songs, Albums, and Artists).
 *
 * Keeps up to [targetBufferSize] upcoming matchups preloaded ahead of [current] so voting or
 * skipping advances immediately (0ms wait) and artwork / Recent Form context can be warmed in
 * the background before the user ever sees the next card.
 *
 * [undoTo] pushes the displaced [current] matchup back onto the front of the buffer so tapping
 * Undo and choosing a different outcome always returns the exact same next matchup.
 */
class MatchupLookaheadQueue<T>(
    val targetBufferSize: Int = DEFAULT_BUFFER_SIZE,
) {
    private val upcoming = ArrayDeque<T>()

    var current: T? = null
        private set

    val bufferedCount: Int
        get() = upcoming.size

    val needsRefill: Boolean
        get() = upcoming.size < targetBufferSize

    fun peekUpcoming(): List<T> = upcoming.toList()

    fun peekNext(): T? = upcoming.firstOrNull()

    fun snapshotAll(): List<T> = buildList(upcoming.size + 1) {
        current?.let(::add)
        addAll(upcoming)
    }

    fun reset(firstMatchup: T?, initialUpcoming: List<T> = emptyList()) {
        upcoming.clear()
        current = firstMatchup
        for (item in initialUpcoming) {
            upcoming.addLast(item)
        }
    }

    fun clear() {
        upcoming.clear()
        current = null
    }

    fun enqueueUpcoming(matchup: T) {
        upcoming.addLast(matchup)
    }

    fun enqueueUpcoming(matchups: List<T>) {
        for (item in matchups) {
            upcoming.addLast(item)
        }
    }

    /**
     * Advances [current] to the next preloaded matchup from the front of [upcoming],
     * falling back to [fallback] if the buffer is temporarily empty.
     */
    fun advance(fallback: T? = null): T? {
        val next = upcoming.removeFirstOrNull() ?: fallback
        current = next
        return next
    }

    /**
     * Restores [previousMatchup] as [current] and places the displaced [current] matchup
     * at the very front of [upcoming] so re-voting presents the exact same next matchup.
     */
    fun undoTo(previousMatchup: T) {
        val displaced = current
        if (displaced != null) {
            upcoming.addFirst(displaced)
        }
        current = previousMatchup
    }

    /**
     * Refreshes [current] and all buffered [upcoming] entries in place (e.g., after an Elo update).
     */
    fun transformAll(transform: (T) -> T) {
        current = current?.let(transform)
        if (upcoming.isNotEmpty()) {
            val refreshed = upcoming.map(transform)
            upcoming.clear()
            for (item in refreshed) {
                upcoming.addLast(item)
            }
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 5
    }
}
