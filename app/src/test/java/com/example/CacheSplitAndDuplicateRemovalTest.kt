package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.store.AppSettings
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.domain.AuditDuplicateRemovalPlanner
import com.example.domain.StagedAuditCommitEngine
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateGroup
import com.example.domain.VersionDuplicateOccurrence
import com.example.domain.VersionMatchReason
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheSplitAndDuplicateRemovalTest {

    private fun testSettings(): AppSettings = AppSettings(
        tierCount = 4,
        playlistConfig = PlaylistConfig(
            tier1Id = "pl_t1",
            tier2Id = "pl_t2",
            tier3Id = "pl_t3",
            tier4Id = "pl_t4",
            cumulative12Id = "pl_c12",
            cumulative13Id = "pl_c13",
        ),
        modifierRules = listOf(
            EloModifierRule(id = "mod_promote", name = "Promote", playlistId = "pl_mod_promote", eloDelta = 30.0),
        ),
        listenMoreConfig = ListenMoreConfig(targetPlaylistId = "pl_discovery"),
        effectiveRotationConfig = EffectiveRotationConfig(targetPlaylistId = "pl_rotation"),
        favoriteEntitiesConfig = FavoriteEntitiesConfig(
            favoriteAlbumsPlaylistId = "pl_fav_albums",
            favoriteArtistsPlaylistId = "pl_fav_artists",
        ),
    )

    private fun track(id: String, name: String = "Track $id", album: String = "Album"): NormalizedTrack =
        NormalizedTrack(
            id = id,
            name = name,
            artists = "Artist A",
            albumName = album,
            albumImageUrl = null,
            uri = "spotify:track:$id",
        )

    private val t1Opt = TierOption(key = "tier1", label = "Tier 1", playlistId = "pl_t1")
    private val t2Opt = TierOption(key = "tier2", label = "Tier 2", playlistId = "pl_t2")
    private val t3Opt = TierOption(key = "tier3", label = "Tier 3", playlistId = "pl_t3")
    private val t4Opt = TierOption(key = "tier4", label = "Tier 4", playlistId = "pl_t4")

    @Test
    fun exactDuplicateRemovedFromTier1KeptInTier4CleansBothCumulatives() {
        val settings = testSettings()
        val song = track("trk_dup")
        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(song),
            "pl_t4" to listOf(song),
            "pl_c12" to listOf(song),
            "pl_c13" to listOf(song),
        )

        val planned = AuditDuplicateRemovalPlanner.planExactDuplicateRemoval(
            track = song,
            removedTier = t1Opt,
            remainingTiers = listOf(t4Opt),
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        assertEquals(listOf("pl_t1", "pl_c12", "pl_c13"), planned.map { it.playlistId })
    }

    @Test
    fun exactDuplicateRemovedFromTier1KeptInTier2PreservesCumulatives() {
        val settings = testSettings()
        val song = track("trk_dup")
        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(song),
            "pl_t2" to listOf(song),
            "pl_c12" to listOf(song),
            "pl_c13" to listOf(song),
        )

        val planned = AuditDuplicateRemovalPlanner.planExactDuplicateRemoval(
            track = song,
            removedTier = t1Opt,
            remainingTiers = listOf(t2Opt),
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        assertEquals(listOf("pl_t1"), planned.map { it.playlistId })
    }

    @Test
    fun exactDuplicateRemovedFromTier2KeptInTier3CleansCumulative12Only() {
        val settings = testSettings()
        val song = track("trk_dup")
        val tracksByPlaylist = mapOf(
            "pl_t2" to listOf(song),
            "pl_t3" to listOf(song),
            "pl_c12" to listOf(song),
            "pl_c13" to listOf(song),
        )

        val planned = AuditDuplicateRemovalPlanner.planExactDuplicateRemoval(
            track = song,
            removedTier = t2Opt,
            remainingTiers = listOf(t3Opt),
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        assertEquals(listOf("pl_t2", "pl_c12"), planned.map { it.playlistId })
    }

    @Test
    fun versionDuplicateRemovalCleansCumulativesAndAllOtherConfiguredPlaylists() {
        val settings = testSettings()
        val singleVersion = track("trk_single", name = "Song A", album = "Song A - Single")
        val albumVersion = track("trk_album", name = "Song A", album = "LP Album")

        val occSingle = VersionDuplicateOccurrence(
            occurrenceId = "tier2:trk_single",
            track = singleVersion,
            tier = t2Opt,
        )
        val occAlbum = VersionDuplicateOccurrence(
            occurrenceId = "tier1:trk_album",
            track = albumVersion,
            tier = t1Opt,
        )
        val group = VersionDuplicateGroup(
            id = "grp_1",
            reason = VersionMatchReason.ISRC,
            reasonLabel = "Single vs Album",
            primaryTitle = "Song A",
            primaryArtist = "Artist A",
            occurrences = listOf(occAlbum, occSingle),
        )

        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(albumVersion),
            "pl_t2" to listOf(singleVersion),
            "pl_c12" to listOf(albumVersion, singleVersion),
            "pl_c13" to listOf(albumVersion, singleVersion),
            "pl_mod_promote" to listOf(singleVersion),
            "pl_discovery" to listOf(singleVersion),
            "pl_rotation" to listOf(singleVersion),
            "pl_fav_albums" to listOf(singleVersion),
            "pl_fav_artists" to listOf(albumVersion), // does NOT contain singleVersion
        )

        val planned = AuditDuplicateRemovalPlanner.planVersionDuplicateRemoval(
            group = group,
            removedOccurrence = occSingle,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        val targetIds = planned.map { it.playlistId }
        assertEquals(
            listOf("pl_t2", "pl_c12", "pl_c13", "pl_mod_promote", "pl_discovery", "pl_rotation", "pl_fav_albums"),
            targetIds,
        )
        assertFalse("Should not touch Tier 1 holding album version", "pl_t1" in targetIds)
        assertFalse("Should not touch playlists without the removed track", "pl_fav_artists" in targetIds)
    }

    @Test
    fun versionDuplicateWithUncachedCumulativesStillDefensivelyCleansAffectedCumulatives() {
        val settings = testSettings()
        val singleVersion = track("trk_single", name = "Song A", album = "Song A - Single")
        val albumVersion = track("trk_album", name = "Song A", album = "LP Album")
        val occSingle = VersionDuplicateOccurrence("tier2:trk_single", singleVersion, t2Opt)
        val occAlbum = VersionDuplicateOccurrence("tier1:trk_album", albumVersion, t1Opt)
        val group = VersionDuplicateGroup(
            id = "grp_2",
            reason = VersionMatchReason.TITLE_DURATION,
            reasonLabel = "Same title",
            primaryTitle = "Song A",
            primaryArtist = "Artist A",
            occurrences = listOf(occAlbum, occSingle),
        )

        // Simulate Tiers-Only Audit where cumulatives have never been cached
        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(albumVersion),
            "pl_t2" to listOf(singleVersion),
        )

        val planned = AuditDuplicateRemovalPlanner.planVersionDuplicateRemoval(
            group = group,
            removedOccurrence = occSingle,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        assertEquals(listOf("pl_t2", "pl_c12", "pl_c13"), planned.map { it.playlistId })
    }

    @Test
    fun versionDuplicateWithSameTrackIdRemainingInAnotherTierPreservesQualifyingCumulatives() {
        val settings = testSettings()
        val singleVersion = track("trk_single", name = "Song A", album = "Song A - Single")
        val albumVersion = track("trk_album", name = "Song A", album = "LP Album")

        val occSingleT1 = VersionDuplicateOccurrence("tier1:trk_single", singleVersion, t1Opt)
        val occSingleT2 = VersionDuplicateOccurrence("tier2:trk_single", singleVersion, t2Opt)
        val occAlbumT3 = VersionDuplicateOccurrence("tier3:trk_album", albumVersion, t3Opt)
        val group = VersionDuplicateGroup(
            id = "grp_3",
            reason = VersionMatchReason.TITLE_DURATION,
            reasonLabel = "Same title",
            primaryTitle = "Song A",
            primaryArtist = "Artist A",
            occurrences = listOf(occSingleT1, occSingleT2, occAlbumT3),
        )

        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(singleVersion),
            "pl_t2" to listOf(singleVersion),
            "pl_t3" to listOf(albumVersion),
            "pl_c12" to listOf(singleVersion),
            "pl_c13" to listOf(singleVersion, albumVersion),
        )

        val planned = AuditDuplicateRemovalPlanner.planVersionDuplicateRemoval(
            group = group,
            removedOccurrence = occSingleT1,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )

        assertEquals(listOf("pl_t1"), planned.map { it.playlistId })
    }

    @Test
    fun tierMoveDowngradeCleansDisqualifiedCumulatives() {
        val settings = testSettings()
        val song = track("trk_move")
        val tracksByPlaylist = mapOf(
            "pl_t1" to listOf(song),
            "pl_c12" to listOf(song),
            "pl_c13" to listOf(song),
        )

        val toTier3 = AuditDuplicateRemovalPlanner.planCumulativeCleanupForTierMove(
            track = song,
            removedTiers = listOf(t1Opt),
            targetTier = t3Opt,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )
        assertEquals(listOf("pl_c12"), toTier3.map { it.playlistId })

        val toTier4 = AuditDuplicateRemovalPlanner.planCumulativeCleanupForTierMove(
            track = song,
            removedTiers = listOf(t1Opt),
            targetTier = t4Opt,
            settings = settings,
            tracksByPlaylistId = tracksByPlaylist,
        )
        assertEquals(listOf("pl_c12", "pl_c13"), toTier4.map { it.playlistId })
    }

    @Test
    fun bulkStagingWithoutReadCacheStagesEditsWithoutCreatingPartialCacheEntries() = runBlocking {
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val tmpDir: File = Files.createTempDirectory("stage_split_test").toFile()
        try {
            val cacheStore = PlaylistCacheStore(File(tmpDir, "cache"), moshi)
            val stagedStore = StagedAuditCommitStore(File(tmpDir, "staged.json"), moshi)
            val settings = testSettings().copy(cacheModeEnabled = false, stageEditsEnabled = true)
            assertFalse(settings.cacheModeEnabled)
            assertTrue(settings.stageEditsEnabled)

            val song = track("trk_stage")
            // Mutating cacheStore when no full playlist cache entry exists must be a no-op
            cacheStore.removeTrack(cacheStore.playlistKey("pl_t1"), song)
            assertNull(cacheStore.get(cacheStore.playlistKey("pl_t1")))

            // Staging an action still queues and builds a clean batched commit plan
            stagedStore.enqueue(
                StagedAuditAction(
                    id = "act_1",
                    summary = "Remove Track trk_stage from Tier 1, Cumulative 1–2",
                    operations = listOf(
                        StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t1", "Tier 1", song),
                        StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_c12", "Cumulative 1–2", song),
                    ),
                ),
            )
            val plan = StagedAuditCommitEngine.buildCommitPlan(stagedStore.actions.value)
            assertEquals(2, plan.totalNetOps)
            assertEquals(2, plan.affectedTargetCount)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
