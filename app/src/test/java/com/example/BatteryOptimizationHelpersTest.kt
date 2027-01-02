package com.example

import com.example.domain.CreditsEnrichmentState
import com.example.domain.LeaderboardRefreshTracker
import com.example.domain.MetadataEnrichmentState
import com.example.domain.SpotifyNotificationListenerService
import com.example.domain.throttleLatest
import com.example.ui.components.buildGlobalEnrichmentBannerModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryOptimizationHelpersTest {

    @Test
    fun `throttleLatest emits first value immediately and coalesces burst to latest`() = runBlocking {
        val source = flow {
            emit(1)
            delay(15L)
            emit(2)
            delay(15L)
            emit(3)
            delay(15L)
            emit(4)
            delay(140L)
            emit(5)
        }

        val collected = source.throttleLatest(100L).toList()
        assertEquals(1, collected.first())
        assertEquals(5, collected.last())
        assertTrue("Expected burst to be coalesced, got $collected", collected.size <= 3)
        assertTrue("Expected final burst value 4 to be delivered before 5, got $collected", 4 in collected)
    }

    @Test
    fun `needsMutationWatch unsubscribes on leaderboard and after first external action`() {
        val tracker = LeaderboardRefreshTracker()

        // Initially not on Leaderboard yet -> watches until Leaderboard is entered or mutated
        assertTrue(tracker.needsMutationWatch.value)

        // Entering Leaderboard -> unsubscribes Room fingerprint
        tracker.setOnLeaderboard(true)
        assertFalse(tracker.needsMutationWatch.value)

        // Navigating away -> starts watching
        tracker.setOnLeaderboard(false)
        assertTrue(tracker.needsMutationWatch.value)

        // First external mutation sets pendingResetToTop -> stops watching immediately
        tracker.recordExternalAction()
        assertFalse(tracker.needsMutationWatch.value)
        assertTrue(tracker.hasPendingReset)

        // Returning to Leaderboard consumes reset and stays unwatched
        tracker.setOnLeaderboard(true)
        assertFalse(tracker.needsMutationWatch.value)
        assertFalse(tracker.hasPendingReset)
        assertEquals(1L, tracker.resetToTopEpoch.value)
    }

    @Test
    fun `buildOfflineLikePattern extracts safe lowercase prefix token`() {
        assertEquals("%love%", SpotifyNotificationListenerService.buildOfflineLikePattern("Love Story (Taylor's Version)"))
        assertEquals("%song%", SpotifyNotificationListenerService.buildOfflineLikePattern("A Song"))
        assertEquals("%100%", SpotifyNotificationListenerService.buildOfflineLikePattern("100% Pure_Love"))
        assertEquals("", SpotifyNotificationListenerService.buildOfflineLikePattern("   "))
    }

    @Test
    fun `global enrichment banner model handles idle, active, dual-active, and paused states`() {
        // Idle -> hidden
        val idle = buildGlobalEnrichmentBannerModel(
            genreState = MetadataEnrichmentState(),
            creditsState = CreditsEnrichmentState(),
        )
        assertFalse(idle.isVisible)
        assertFalse(idle.hasActive)
        assertFalse(idle.hasPaused)

        // Single genre job active
        val genreOnly = buildGlobalEnrichmentBannerModel(
            genreState = MetadataEnrichmentState(
                isRunning = true,
                processedBuckets = 10,
                totalBuckets = 40,
                statusMessage = "Processed 10/40 albums…",
            ),
            creditsState = CreditsEnrichmentState(),
        )
        assertTrue(genreOnly.isVisible)
        assertTrue(genreOnly.hasActive)
        assertEquals(1, genreOnly.activeJobCount)
        assertEquals("Enriching Genres · 10/40 albums", genreOnly.headline)
        assertEquals(0.25f, genreOnly.progressFraction!!, 0.001f)

        // Both running -> averages progress and reports 2 active tasks
        val bothRunning = buildGlobalEnrichmentBannerModel(
            genreState = MetadataEnrichmentState(
                isRunning = true,
                processedBuckets = 20,
                totalBuckets = 40,
            ),
            creditsState = CreditsEnrichmentState(
                isRunning = true,
                processedTracks = 100,
                totalTracks = 100,
            ),
        )
        assertTrue(bothRunning.hasActive)
        assertEquals(2, bothRunning.activeJobCount)
        assertEquals("Enriching Genres & Credits", bothRunning.headline)
        assertEquals(0.75f, bothRunning.progressFraction!!, 0.001f)

        // Paused state -> shows resumable paused strip
        val paused = buildGlobalEnrichmentBannerModel(
            genreState = MetadataEnrichmentState(isRunning = false, isPaused = false),
            creditsState = CreditsEnrichmentState(
                isRunning = false,
                isPaused = true,
                processedTracks = 50,
                totalTracks = 200,
                statusMessage = "Paused at 50/200 songs (30 credited). Progress saved.",
            ),
        )
        assertTrue(paused.isVisible)
        assertFalse(paused.hasActive)
        assertTrue(paused.hasPaused)
        assertEquals("Credits enrichment paused · Progress saved", paused.headline)
        assertNull(paused.progressFraction)
    }
}
