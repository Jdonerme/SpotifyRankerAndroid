package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.EntityCompareScope
import com.example.domain.LeaderboardRefreshTracker
import com.example.ui.favorites.FavoriteEntitiesViewModel
import com.example.ui.sessions.SessionsViewModel
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CardSyncAndLeaderboardResetTest {

    private lateinit var context: Context
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        container = AppContainer(context)
        runBlocking {
            container.rankerDao.clearTracks()
            container.rankerDao.clearComparisonLogs()
            container.rankerDao.clearAllFavoriteEntities()
            container.rankerDao.clearAllEntityComparisonLogs()
        }
    }

    @After
    fun tearDown() {
        container.database.close()
    }

    @Test
    fun `leaderboard refresh tracker resets only after non-leaderboard actions`() {
        val tracker = LeaderboardRefreshTracker()

        // Initial visit to Leaderboard with no external action -> stays at epoch 0
        tracker.setOnLeaderboard(true)
        assertEquals(0L, tracker.resetToTopEpoch.value)

        // Action performed ON Leaderboard -> ignored (preserves scroll during edits)
        tracker.recordExternalAction()
        assertFalse(tracker.hasPendingReset)
        assertEquals(0L, tracker.resetToTopEpoch.value)

        // Leave Leaderboard, peek at another tab without acting, return -> stays at epoch 0
        tracker.setOnLeaderboard(false)
        tracker.setOnLeaderboard(true)
        assertEquals(0L, tracker.resetToTopEpoch.value)

        // Leave Leaderboard, perform an action on another screen, return -> increments epoch once
        tracker.setOnLeaderboard(false)
        tracker.recordExternalAction()
        assertTrue(tracker.hasPendingReset)
        assertEquals(0L, tracker.resetToTopEpoch.value)

        tracker.setOnLeaderboard(true)
        assertFalse(tracker.hasPendingReset)
        assertEquals(1L, tracker.resetToTopEpoch.value)

        // Repeated idempotent setOnLeaderboard(true) does not double-increment
        tracker.setOnLeaderboard(true)
        assertEquals(1L, tracker.resetToTopEpoch.value)

        // Explicit reset request while on Leaderboard increments immediately
        tracker.requestResetToTop()
        assertEquals(2L, tracker.resetToTopEpoch.value)
    }

    @Test
    fun `data mutation fingerprint changes when track elo is updated`() = runBlocking {
        val t1 = sampleTrack("tr_1", "Song One", 1600.0, updatedAt = 1000L)
        container.rankerDao.upsertTrack(t1)
        val before = container.rankerDao.observeDataMutationFingerprint().first()

        container.rankerDao.upsertTrack(t1.copy(elo = 1850.0, updatedAt = 2000L))
        val after = container.rankerDao.observeDataMutationFingerprint().first()

        assertNotEquals(before, after)
    }

    @Test
    fun `changing song elo from leaderboard updates elo on active quick compare card`() = runBlocking {
        val t1 = sampleTrack("tr_a", "Alpha", 1600.0, updatedAt = 1000L)
        val t2 = sampleTrack("tr_b", "Beta", 1550.0, updatedAt = 1000L)
        container.rankerDao.upsertTracks(listOf(t1, t2))

        val sessionsVm = SessionsViewModel(context, container)
        val collectJob = launch { sessionsVm.uiState.collect { } }
        try {
            sessionsVm.startQuickCompare()

            val initialMatchup = withTimeout(5_000L) {
                while (sessionsVm.uiState.value.arena.currentMatchup == null) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
                sessionsVm.uiState.value.arena.currentMatchup!!
            }
            assertNotNull(initialMatchup)
            val targetTrack = initialMatchup.trackA
            val otherTrack = initialMatchup.trackB
            val newElo = 1925.0

            // Simulate user switching to Leaderboard and changing targetTrack's Elo
            container.rankerDao.upsertTrack(
                targetTrack.copy(
                    elo = newElo,
                    matchCount = targetTrack.matchCount + 1,
                    updatedAt = 5000L,
                ),
            )

            // Active Quick Compare card should automatically display the updated Elo & Elo gap
            val updatedMatchup = withTimeout(5_000L) {
                while (true) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    val m = sessionsVm.uiState.value.arena.currentMatchup
                    if (m != null && abs(m.trackA.elo - newElo) < 0.01) {
                        return@withTimeout m
                    }
                    delay(20L)
                }
            } as com.example.domain.PairwiseMatchup

            assertEquals(newElo, updatedMatchup.trackA.elo, 0.01)
            assertEquals(abs(newElo - otherTrack.elo), updatedMatchup.eloGap, 0.01)
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `changing album elo from leaderboard updates elo on active entity arena card`() = runBlocking {
        val a1 = sampleAlbum("album::one", "Pinkerton", "Weezer", 1700.0, updatedAt = 1000L)
        val a2 = sampleAlbum("album::two", "Blue Album", "Weezer", 1680.0, updatedAt = 1000L)
        container.rankerDao.upsertFavoriteEntities(listOf(a1, a2))

        val favVm = FavoriteEntitiesViewModel(container)
        val collectJob = launch { favVm.uiState.collect { } }
        try {
            favVm.startPairwiseArena(FavoriteEntityType.ALBUM, EntityCompareScope.ALL_ELIGIBLE)

            val initialMatchup = withTimeout(5_000L) {
                while (favVm.uiState.value.arena.currentMatchup == null) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(20L)
                }
                favVm.uiState.value.arena.currentMatchup!!
            }
            val targetAlbum = initialMatchup.entityA
            val otherAlbum = initialMatchup.entityB
            val newElo = 1960.0

            // Simulate user editing Album Elo on the Leaderboard
            container.rankerDao.upsertFavoriteEntity(
                targetAlbum.copy(
                    elo = newElo,
                    matchCount = targetAlbum.matchCount + 1,
                    updatedAt = 6000L,
                ),
            )

            // Active Album card in EntityPairwiseArenaView should reflect the updated Elo
            val updatedMatchup = withTimeout(5_000L) {
                while (true) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    val m = favVm.uiState.value.arena.currentMatchup
                    if (m != null && abs(m.entityA.elo - newElo) < 0.01) {
                        return@withTimeout m
                    }
                    delay(20L)
                }
            } as com.example.domain.EntityMatchup

            assertEquals(newElo, updatedMatchup.entityA.elo, 0.01)
            assertEquals(abs(newElo - otherAlbum.elo), updatedMatchup.eloGap, 0.01)
        } finally {
            collectJob.cancel()
        }
    }

    private fun sampleTrack(
        id: String,
        title: String,
        elo: Double,
        updatedAt: Long,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = "Test Artist",
        currentTier = 1,
        tier1Position = 0,
        elo = elo,
        ratingDeviation = 120.0,
        baseElo = elo,
        modifierDelta = 0.0,
        matchCount = 10,
        updatedAt = updatedAt,
    )

    private fun sampleAlbum(
        key: String,
        name: String,
        artist: String,
        elo: Double,
        updatedAt: Long,
    ): FavoriteEntityElo = FavoriteEntityElo(
        entityKey = key,
        entityType = FavoriteEntityType.ALBUM.dbValue,
        displayName = name,
        subtitle = artist,
        inPlaylist = true,
        playlistPosition = 0,
        elo = elo,
        ratingDeviation = 120.0,
        baseElo = elo,
        matchCount = 5,
        rankedSongCount = 5,
        totalAlbumTracks = 10,
        avgSongElo = elo,
        updatedAt = updatedAt,
    )
}
