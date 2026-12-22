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

            assertEquals(100, t1.size)
            assertEquals(251, t2.size) // 250 unique Tier 2 + 1 intentional cross-tier dup (m_t1_10)
            assertEquals(350, t3.size)
            assertEquals(300, t4.size)
            assertEquals(1000, (t1 + t2 + t3 + t4).distinctBy { it.id }.size)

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

    @Test
    fun `eloMath computes dynamic chess K-factors, wins, ties, RD contraction, and ordered list deltas`() {
        assertEquals(40.0, com.example.domain.EloMath.kFactorFor(0), 0.001)
        assertEquals(40.0, com.example.domain.EloMath.kFactorFor(9), 0.001)
        assertEquals(24.0, com.example.domain.EloMath.kFactorFor(10), 0.001)
        assertEquals(24.0, com.example.domain.EloMath.kFactorFor(25), 0.001)
        assertEquals(16.0, com.example.domain.EloMath.kFactorFor(26), 0.001)

        val now = 1_700_000_000_000L
        val a = sampleTrackElo("a", "Track A", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        val b = sampleTrackElo("b", "Track B", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)

        // Equal ratings: win yields +20 / -20 with K=40, RD contracts from 200 -> 180
        val winRes = com.example.domain.EloMath.evaluateMatchup(
            a, b, com.example.domain.ComparisonOutcome.WINNER_A, sessionId = "s1", nowMs = now,
        )
        assertEquals(20.0, winRes.deltaA, 0.01)
        assertEquals(-20.0, winRes.deltaB, 0.01)
        assertEquals(1420.0, winRes.updatedTrackA.elo, 0.01)
        assertEquals(180.0, winRes.updatedTrackA.ratingDeviation, 0.01)
        assertEquals(1, winRes.updatedTrackA.matchCount)
        assertFalse(winRes.log.isTie)

        // Tie between unequal tracks shifts underdog up and favorite down
        val favorite = sampleTrackElo("fav", "Fav", tier = 1, elo = 1700.0, rd = 90.0, matches = 15)
        val underdog = sampleTrackElo("dog", "Dog", tier = 2, elo = 1400.0, rd = 200.0, matches = 2)
        val tieRes = com.example.domain.EloMath.evaluateMatchup(
            favorite, underdog, com.example.domain.ComparisonOutcome.TIE, sessionId = null, nowMs = now,
        )
        assertTrue(tieRes.log.isTie)
        assertTrue(tieRes.deltaA < 0.0)
        assertTrue(tieRes.deltaB > 0.0)
        // Underdog faced low-RD anchor (<=110) so contracts at 0.86x -> 172.0
        assertEquals(172.0, tieRes.updatedTrackB.ratingDeviation, 0.01)

        // Ordered list (drag-and-drop) awards positive delta to #1 and negative delta to #4
        val ordered = listOf(
            sampleTrackElo("o1", "One", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
            sampleTrackElo("o2", "Two", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
            sampleTrackElo("o3", "Three", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
            sampleTrackElo("o4", "Four", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
        )
        val batch = com.example.domain.EloMath.evaluateOrderedList(ordered, sessionId = "s2", nowMs = now)
        assertEquals(6, batch.logs.size)
        assertTrue((batch.deltasByTrackId["o1"] ?: 0.0) > 0.0)
        assertTrue((batch.deltasByTrackId["o4"] ?: 0.0) < 0.0)
    }

    @Test
    fun `pairwiseMatchmaker blends session bursts and enforces 70-20-10 quick compare schedule`() {
        // Verify exact 70/20/10 schedule over 10 consecutive slots
        val buckets = (0 until 10).map { com.example.domain.PairwiseMatchmaker.bucketForQuickCompareSlot(it) }
        assertEquals(7, buckets.count { it == com.example.domain.MatchupBucket.HIGH_RD_LOCAL })
        assertEquals(2, buckets.count { it == com.example.domain.MatchupBucket.CROSS_CLUSTER_BRIDGE })
        assertEquals(1, buckets.count { it == com.example.domain.MatchupBucket.ANCHOR_CALIBRATION })

        val library = listOf(
            sampleTrackElo("t1a", "T1A", tier = 1, elo = 1780.0, rd = 60.0, matches = 20),
            sampleTrackElo("t1b", "T1B", tier = 1, elo = 1720.0, rd = 190.0, matches = 1),
            sampleTrackElo("t2a", "T2A", tier = 2, elo = 1450.0, rd = 200.0, matches = 0),
            sampleTrackElo("t2b", "T2B", tier = 2, elo = 1400.0, rd = 80.0, matches = 18),
            sampleTrackElo("t3a", "T3A", tier = 3, elo = 1200.0, rd = 200.0, matches = 0),
            sampleTrackElo("t3b", "T3B", tier = 3, elo = 1180.0, rd = 180.0, matches = 2),
        )

        // Diverse session (wide Elo spread: T1 + T2 + T3) still yields a blended burst with library anchors
        val diverseSession = listOf(library[0], library[2], library[4])
        val burst = com.example.domain.PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = diverseSession,
            allTracks = library,
            targetCount = 6,
            maxCount = 8,
        )
        assertTrue(burst.size >= 5)
        assertTrue(burst.any { it.bucket == com.example.domain.MatchupBucket.LIBRARY_ANCHOR })
        assertEquals(burst.size, burst.map { it.pairKey }.toSet().size)

        // Quick Compare bridge slot (index 3) picks a cross-cluster pair
        val bridge = com.example.domain.PairwiseMatchmaker.pickNextQuickCompare(
            allTracks = library,
            tierFilter = null,
            recentLogs = emptyList(),
            sessionSeenPairKeys = emptySet(),
            slotIndex = 3,
        )
        assertEquals(com.example.domain.MatchupBucket.CROSS_CLUSTER_BRIDGE, bridge?.bucket)
    }

    @Test
    fun `listeningHistorySyncer groups plays by 45-minute threshold and parses Spotify ISO-8601 timestamps`() {
        val minute = 60_000L
        val t0 = 1_700_000_000_000L
        val plays = listOf(
            "trk1" to t0,
            "trk2" to t0 + 10 * minute,
            "trk3" to t0 + 35 * minute,
            // 60 minute gap -> must start a second session
            "trk4" to t0 + 95 * minute,
            "trk5" to t0 + 105 * minute,
        )
        val grouped = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = plays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
        )
        assertEquals(2, grouped.sessionsToUpsert.size)
        assertEquals(5, grouped.eventsToInsert.size)
        assertEquals(3, grouped.sessionsToUpsert[0].trackCount)
        assertEquals(2, grouped.sessionsToUpsert[1].trackCount)

        // ISO-8601 timestamp parsing with & without milliseconds
        val parsedMillis = SpotifyApiClient.parseIso8601TimestampMs("2026-12-22T18:30:15.123Z")
        val parsedSec = SpotifyApiClient.parseIso8601TimestampMs("2026-12-22T18:30:15Z")
        assertTrue(parsedMillis != null && parsedSec != null)
        assertEquals(123L, parsedMillis!! - parsedSec!!)
    }

    private fun sampleTrackElo(
        id: String,
        title: String,
        tier: Int,
        elo: Double,
        rd: Double,
        matches: Int,
    ) = com.example.data.db.TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = "Test Artist",
        currentTier = tier,
        elo = elo,
        ratingDeviation = rd,
        baseElo = elo,
        matchCount = matches,
        updatedAt = 0L,
    )
}
