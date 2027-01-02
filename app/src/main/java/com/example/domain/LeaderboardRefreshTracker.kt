package com.example.domain

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates Leaderboard re-initialization to the top whenever an action occurs on a
 * non-Leaderboard screen (Audit, Rank, Suggestions, or Settings).
 *
 * - Actions occurring while [isOnLeaderboard] is `true` (e.g., drag-to-rank or binary search
 *   directly on the Leaderboard) are ignored so the user's current scroll position is preserved.
 * - Navigating away and back without performing any action leaves [resetToTopEpoch] unchanged.
 * - Navigating back to the Leaderboard after any external action increments [resetToTopEpoch]
 *   once so Songs, Albums, and Artists leaderboards snap cleanly back to the top.
 */
class LeaderboardRefreshTracker {
    private val onLeaderboard = AtomicBoolean(false)
    private val pendingResetToTop = AtomicBoolean(false)

    private val _resetToTopEpoch = MutableStateFlow(0L)
    val resetToTopEpoch: StateFlow<Long> = _resetToTopEpoch.asStateFlow()

    /**
     * `true` only while the user is away from the Leaderboard and no external mutation has been
     * recorded yet. Callers gate expensive Room table-fingerprint queries on this flag so rapid
     * voting or editing never keeps running 14 SQL subqueries after the first change is detected.
     */
    private val _needsMutationWatch = MutableStateFlow(true)
    val needsMutationWatch: StateFlow<Boolean> = _needsMutationWatch.asStateFlow()

    val isOnLeaderboard: Boolean
        get() = onLeaderboard.get()

    val hasPendingReset: Boolean
        get() = pendingResetToTop.get()

    private fun refreshWatchFlag() {
        _needsMutationWatch.value = !onLeaderboard.get() && !pendingResetToTop.get()
    }

    fun setOnLeaderboard(active: Boolean) {
        val wasActive = onLeaderboard.getAndSet(active)
        if (active && !wasActive && pendingResetToTop.getAndSet(false)) {
            _resetToTopEpoch.update { it + 1L }
        }
        refreshWatchFlag()
    }

    fun recordExternalAction() {
        if (!onLeaderboard.get()) {
            pendingResetToTop.set(true)
            refreshWatchFlag()
        }
    }

    fun requestResetToTop() {
        if (onLeaderboard.get()) {
            pendingResetToTop.set(false)
            _resetToTopEpoch.update { it + 1L }
        } else {
            pendingResetToTop.set(true)
        }
        refreshWatchFlag()
    }
}
