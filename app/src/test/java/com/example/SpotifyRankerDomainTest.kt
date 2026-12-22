package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.store.sanitizePlaylistId
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistRole
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateDetector
import com.example.domain.VersionMatchReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyRankerDomainTest {

    @Test
    fun `sanitizePlaylistId strips share URLs, query strings, and Spotify URIs`() {
        assertEquals(
            "3OuY5SBIb6QQUTUPE38rVw",
            sanitizePlaylistId("https://open.spotify.com/playlist/3OuY5SBIb6QQUTUPE38rVw?si=abc123&pt=xyz"),
        )
        assertEquals(
            "5eCVSJIrnIaH2IoaEHDf1w",
            sanitizePlaylistId("spotify:playlist:5eCVSJIrnIaH2IoaEHDf1w"),
        )
        assertEquals(
            "3snlbMRwf8QgHFyAhypHFb",
            sanitizePlaylistId("  3snlbMRwf8QgHFyAhypHFb  "),
        )
        assertEquals("", sanitizePlaylistId("   "))
    }

    @Test
    fun `version duplicate detector matches exact ISRC and local-vs-spotify while separating live or remix`() {
        val tier1 = TierOption("tier1", "Tier 1", "id1")
        val tier2 = TierOption("tier2", "Tier 2", "id2")

        // Pass 1: Same ISRC, different track IDs (Album vs Single)
        val albumVersion = NormalizedTrack(
            id = "track_album",
            isrc = "USABC1234567",
            durationMs = 210_000,
            name = "Midnight Drive",
            artists = "The Echoes",
            albumName = "Full Album",
            uri = "spotify:track:track_album",
        )
        val singleVersion = NormalizedTrack(
            id = "track_single",
            isrc = "USABC1234567",
            durationMs = 210_500,
            name = "Midnight Drive - Single Version",
            artists = "The Echoes",
            albumName = "Midnight Drive (Single)",
            uri = "spotify:track:track_single",
        )

        // Pass 2: Local file vs Spotify Remaster (same duration within 4s)
        val localFile = NormalizedTrack(
            id = "spotify:local:Echoes::Sunburst:200",
            isLocal = true,
            isrc = null,
            durationMs = 200_000,
            name = "Sunburst",
            artists = "Echoes",
            albumName = "",
            uri = "spotify:local:Echoes::Sunburst:200",
        )
        val spotifyRemaster = NormalizedTrack(
            id = "track_remaster",
            isLocal = false,
            isrc = "GBXYZ0001111",
            durationMs = 201_500,
            name = "Sunburst (2021 Remaster)",
            artists = "The Echoes, Guest Artist",
            albumName = "Sunburst Deluxe Edition",
            uri = "spotify:track:track_remaster",
        )

        // Distinct recording: Live version must NOT match studio local file
        val liveVersion = NormalizedTrack(
            id = "track_live",
            isLocal = false,
            isrc = null,
            durationMs = 201_000,
            name = "Sunburst - Live",
            artists = "The Echoes",
            albumName = "Live at Red Rocks",
            uri = "spotify:track:track_live",
        )

        val groups = VersionDuplicateDetector.detect(
            listOf(
                VersionDuplicateDetector.TierTrackEntry(tier1, albumVersion),
                VersionDuplicateDetector.TierTrackEntry(tier2, singleVersion),
                VersionDuplicateDetector.TierTrackEntry(tier1, localFile),
                VersionDuplicateDetector.TierTrackEntry(tier2, spotifyRemaster),
                VersionDuplicateDetector.TierTrackEntry(tier2, liveVersion),
            ),
        )

        assertEquals(2, groups.size)
        val isrcGroup = groups.first { it.reason == VersionMatchReason.ISRC }
        assertTrue(isrcGroup.reasonLabel.contains("USABC1234567"))
        assertEquals(2, isrcGroup.occurrences.size)

        val localGroup = groups.first { it.reason == VersionMatchReason.LOCAL_MATCH }
        assertEquals(2, localGroup.occurrences.size)
        assertFalse(localGroup.occurrences.any { it.track.id == "track_live" })
    }

    @Test
    fun `rate limit duration formatting and QUOTA_EXCEEDED error message`() {
        assertEquals("2 hours 5 minutes", SpotifyApiClient.formatRetryAfterDuration(7500))
        assertEquals("45 seconds", SpotifyApiClient.formatRetryAfterDuration(45))

        val quotaErr = SpotifyApiClient.buildRateLimitException(
            isQuotaExceeded = true,
            retryAfterSeconds = 3660,
        )
        assertTrue(quotaErr.isQuotaExceeded)
        assertTrue(quotaErr.message!!.contains("QUOTA_EXCEEDED"))
        assertTrue(quotaErr.message!!.contains("1 hour 1 minute"))
        assertTrue(quotaErr.message!!.contains("Retry-After: 3660s"))
    }

    @Test
    fun `formatRoleLabel omits redundant playlist name matching role`() {
        assertEquals(
            "Tier 1 (All-Time Favorites)",
            PlaylistAuditor.formatRoleLabel(PlaylistRole.TIER_1, "All-Time Favorites"),
        )
        assertEquals(
            "Tier 1",
            PlaylistAuditor.formatRoleLabel(PlaylistRole.TIER_1, "tier 1"),
        )
        assertEquals(
            "Tier 2",
            PlaylistAuditor.formatRoleLabel(PlaylistRole.TIER_2, "  "),
        )
    }

    @Test
    fun `offline mock provider supplies realistic audit discrepancies, version duplicates, and resets cleanly`() =
        kotlinx.coroutines.runBlocking {
            val provider = com.example.data.mock.OfflineMockDataProvider()
            val config = com.example.data.store.PlaylistConfig()
            val modifiers = com.example.data.store.ModifierPlaylistConfig()

            val t1 = provider.getAuditPlaylist(PlaylistRole.TIER_1).tracks
            val t2 = provider.getAuditPlaylist(PlaylistRole.TIER_2).tracks
            val t3 = provider.getAuditPlaylist(PlaylistRole.TIER_3).tracks
            val t4 = provider.getAuditPlaylist(PlaylistRole.TIER_4).tracks
            val cum12 = provider.getAuditPlaylist(PlaylistRole.CUMULATIVE_12).tracks
            val liked = provider.getAuditPlaylist(PlaylistRole.LIKED_SONGS).tracks

            assertEquals(10, t1.size)
            assertEquals(10, t2.size)
            assertEquals(9, t3.size)
            assertEquals(6, t4.size)

            // Intentional exact cross-tier duplicate (m_t1_10 in both Tier 1 and Tier 2)
            assertTrue(t1.any { it.id == "m_t1_10" } && t2.any { it.id == "m_t1_10" })

            // Cumulative 1-2 has orphan extra m_extra_01 AND misplaced Tier 3 track m_t3_05 (Lantern Glow)
            assertTrue(cum12.any { it.id == "m_extra_01" })
            assertTrue(cum12.any { it.id == "m_t3_05" })
            assertTrue(t3.any { it.id == "m_t3_05" })

            // Cumulative 1-3 has orphan extra m_extra_03 AND misplaced Tier 4 track m_t4_01 (Distant Freight)
            val cum13 = provider.getAuditPlaylist(PlaylistRole.CUMULATIVE_13).tracks
            assertTrue(cum13.any { it.id == "m_extra_03" })
            assertTrue(cum13.any { it.id == "m_t4_01" })
            assertTrue(t4.any { it.id == "m_t4_01" })

            val extraTrack = cum12.first { it.id == "m_extra_01" }
            provider.removeTrackFromPlaylist(config.cumulative12Id, extraTrack, config)
            assertFalse(provider.getAuditPlaylist(PlaylistRole.CUMULATIVE_12).tracks.any { it.id == "m_extra_01" })

            provider.reset()
            assertTrue(provider.getAuditPlaylist(PlaylistRole.CUMULATIVE_12).tracks.any { it.id == "m_extra_01" })

            // VersionDuplicateDetector finds both Pass 1 (ISRC) and Pass 2 (Local) in mock tiers, skipping Live
            val tierEntries = listOf(
                TierOption("tier1", "Tier 1", config.tier1Id) to t1,
                TierOption("tier2", "Tier 2", config.tier2Id) to t2,
                TierOption("tier3", "Tier 3", config.tier3Id) to t3,
            ).flatMap { (tier, tracks) ->
                tracks.map { VersionDuplicateDetector.TierTrackEntry(tier, it) }
            }
            val versionGroups = VersionDuplicateDetector.detect(tierEntries)
            assertEquals(2, versionGroups.size)
            assertTrue(versionGroups.any { it.reason == VersionMatchReason.ISRC })
            assertTrue(versionGroups.any { it.reason == VersionMatchReason.LOCAL_MATCH })

            // Liked songs is intentionally missing a local track and a regular track
            assertFalse(liked.any { it.id == "m_t2_08" })
            assertFalse(liked.any { it.isLocal })

            // Modifiers resolve via configured IDs
            val promote = provider.getPlaylistByConfiguredId(modifiers.promoteId, config, modifiers)
            assertTrue((promote?.tracks?.size ?: 0) >= 4)
        }

    @Test
    fun `extra discrepancy defaultTargetTier picks lowest applicable tier for cumulative playlist`() {
        val t1 = TierOption("tier1", "Tier 1", "p1")
        val t2 = TierOption("tier2", "Tier 2", "p2")
        val t3 = TierOption("tier3", "Tier 3", "p3")
        val track = NormalizedTrack(id = "trk1", name = "Song", artists = "Artist", uri = "spotify:track:trk1")

        val extraCum12 = com.example.domain.ExtraTrackDiscrepancy(
            id = "extra:cum12:trk1",
            track = track,
            cumulativeRoleKey = "cumulative12",
            cumulativeLabel = "Cumulative 1-2",
            cumulativePlaylistId = "c12",
            eligibleTiers = listOf(t1, t2),
            existingOtherTiers = listOf(t3),
        )
        assertEquals("tier2", extraCum12.defaultTargetTier?.key)
        assertEquals(listOf(t3), extraCum12.existingOtherTiers)

        val extraCum13 = com.example.domain.ExtraTrackDiscrepancy(
            id = "extra:cum13:trk1",
            track = track,
            cumulativeRoleKey = "cumulative13",
            cumulativeLabel = "Cumulative 1-3",
            cumulativePlaylistId = "c13",
            eligibleTiers = listOf(t1, t2, t3),
        )
        assertEquals("tier3", extraCum13.defaultTargetTier?.key)
        assertTrue(extraCum13.existingOtherTiers.isEmpty())
    }
}
