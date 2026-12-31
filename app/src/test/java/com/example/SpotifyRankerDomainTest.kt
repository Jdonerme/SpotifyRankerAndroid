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

        // Pass 1 ISRC duplicate is flagged, while localFile mirroring spotifyRemaster is ignored!
        assertEquals(1, groups.size)
        val isrcGroup = groups.first { it.reason == VersionMatchReason.ISRC }
        assertTrue(isrcGroup.reasonLabel.contains("USABC1234567"))
        assertEquals(2, isrcGroup.occurrences.size)
        assertFalse(groups.any { it.reason == VersionMatchReason.LOCAL_MATCH })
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
            val config = com.example.data.mock.OfflineMockDataProvider.resolveMockPlaylistConfig(
                com.example.data.store.PlaylistConfig(),
            )
            val modifiers = com.example.data.store.ModifierPlaylistConfig(
                promoteId = com.example.data.mock.OfflineMockDataProvider.MOCK_MOD_PROMOTE_ID,
            )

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

            // VersionDuplicateDetector flags Pass 1 (ISRC) in mock tiers while ignoring local mirror of Spotify track & skipping Live
            val tierEntries = listOf(
                TierOption("tier1", "Tier 1", config.tier1Id) to t1,
                TierOption("tier2", "Tier 2", config.tier2Id) to t2,
                TierOption("tier3", "Tier 3", config.tier3Id) to t3,
            ).flatMap { (tier, tracks) ->
                tracks.map { VersionDuplicateDetector.TierTrackEntry(tier, it) }
            }
            val versionGroups = VersionDuplicateDetector.detect(tierEntries)
            assertEquals(1, versionGroups.size)
            assertTrue(versionGroups.any { it.reason == VersionMatchReason.ISRC })
            assertFalse(versionGroups.any { it.reason == VersionMatchReason.LOCAL_MATCH })

            // Liked songs is intentionally missing a local track and a regular track
            assertFalse(liked.any { it.id == "m_t2_08" })
            assertFalse(liked.any { it.isLocal })

            // Modifiers resolve via mock/configured IDs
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
        assertEquals(28.0, com.example.domain.EloMath.kFactorFor(0), 0.001)
        assertEquals(28.0, com.example.domain.EloMath.kFactorFor(9), 0.001)
        assertEquals(18.0, com.example.domain.EloMath.kFactorFor(10), 0.001)
        assertEquals(18.0, com.example.domain.EloMath.kFactorFor(25), 0.001)
        assertEquals(12.0, com.example.domain.EloMath.kFactorFor(26), 0.001)

        val now = 1_700_000_000_000L
        val a = sampleTrackElo("a", "Track A", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        val b = sampleTrackElo("b", "Track B", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)

        // Equal ratings (both 0 matches): winner gets +14 with K=28, loser is softened by 0.40x
        // uncalibrated opponent reliability (-5.6), RD contracts from 200 -> 186 (0.93x vs fresh opponent)
        val winRes = com.example.domain.EloMath.evaluateMatchup(
            a, b, com.example.domain.ComparisonOutcome.WINNER_A, sessionId = "s1", nowMs = now,
        )
        assertEquals(14.0, winRes.deltaA, 0.01)
        assertEquals(-5.6, winRes.deltaB, 0.01)
        assertTrue(winRes.trackBLossDampened)
        assertEquals(1414.0, winRes.updatedTrackA.elo, 0.01)
        assertEquals(186.0, winRes.updatedTrackA.ratingDeviation, 0.01)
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
        // Underdog faced low-RD anchor (<=110) so contracts at 0.90x -> 180.0
        assertEquals(180.0, tieRes.updatedTrackB.ratingDeviation, 0.01)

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
    fun `listeningHistorySyncer groups plays by 45-minute threshold, coalesces short sessions into 30-50 batches, and parses ISO-8601 timestamps`() {
        val minute = 60_000L
        val t0 = 1_700_000_000_000L

        // Two short clusters (3 + 2 tracks) separated by 60 minutes stay separate when coalescing is disabled,
        // and coalesce into 1 batch of 5 tracks under default 30-50 batching.
        val shortPlays = listOf(
            "trk1" to t0,
            "trk2" to t0 + 10 * minute,
            "trk3" to t0 + 35 * minute,
            "trk4" to t0 + 95 * minute,
            "trk5" to t0 + 105 * minute,
        )
        val unbatched = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = shortPlays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
            minBatchTracks = 1,
        )
        assertEquals(2, unbatched.sessionsToUpsert.size)
        assertEquals(3, unbatched.sessionsToUpsert[0].trackCount)
        assertEquals(2, unbatched.sessionsToUpsert[1].trackCount)

        val batchedShort = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = shortPlays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
        )
        assertEquals(1, batchedShort.sessionsToUpsert.size)
        assertEquals(5, batchedShort.sessionsToUpsert[0].trackCount)
        assertEquals(5, batchedShort.eventsToInsert.size)
        assertEquals(
            setOf(batchedShort.sessionsToUpsert[0].sessionId),
            batchedShort.eventsToInsert.map { it.sessionId }.toSet(),
        )

        // Multiple short sessions (12, 15, 10, 14, 18) separated by >45 min coalesce into [27, 24, 18]
        // (20..35 window; 12+15=27 closed, 10+14=24 closed, 18 open)
        val multiPlays = mutableListOf<Pair<String, Long>>()
        var cursor = t0
        var trackSeq = 1
        for (clusterSize in listOf(12, 15, 10, 14, 18)) {
            repeat(clusterSize) { i ->
                multiPlays.add("t_${trackSeq++}" to (cursor + i * 3 * minute))
            }
            cursor += 6 * 60 * minute // 6 hours gap between listening sessions
        }
        val coalesced = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = multiPlays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
        )
        assertEquals(3, coalesced.sessionsToUpsert.size)
        assertEquals(listOf(27, 24, 18), coalesced.sessionsToUpsert.map { it.trackCount })
        assertEquals(69, coalesced.eventsToInsert.size)

        // Open-bucket coalescing when two consecutive <20 sessions exceed 35 (19, 18, 12, 10 -> [31, 28])
        val trickyPlays = mutableListOf<Pair<String, Long>>()
        cursor = t0
        trackSeq = 1000
        for (clusterSize in listOf(19, 18, 12, 10)) {
            repeat(clusterSize) { i ->
                trickyPlays.add("k_${trackSeq++}" to (cursor + i * 3 * minute))
            }
            cursor += 8 * 60 * minute
        }
        val trickyBatches = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = trickyPlays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
        )
        assertEquals(2, trickyBatches.sessionsToUpsert.size)
        assertEquals(31, trickyBatches.sessionsToUpsert[0].trackCount)
        assertEquals(28, trickyBatches.sessionsToUpsert[1].trackCount)

        // Existing DB pending sessions: coalesces unstarted <20 sessions, reassigns events, deletes absorbed rows,
        // and leaves already >=20 sessions and partially-ranked (comparisonsDone > 0) sessions untouched!
        val s1 = com.example.data.db.RankingSessionEntity("db_s1", t0, t0 + 30 * minute, "PENDING", 14, 0)
        val sInProgress = com.example.data.db.RankingSessionEntity("db_prog", t0 + 200 * minute, t0 + 220 * minute, "PENDING", 10, 3)
        val sLarge = com.example.data.db.RankingSessionEntity("db_big", t0 + 400 * minute, t0 + 500 * minute, "PENDING", 25, 0)
        val s2 = com.example.data.db.RankingSessionEntity("db_s2", t0 + 700 * minute, t0 + 730 * minute, "PENDING", 12, 0)
        val existingEvs = buildList {
            repeat(14) { i -> add(com.example.data.db.PlayEventEntity(trackId = "a_$i", playedAt = t0 + i * minute, sessionId = "db_s1")) }
            repeat(10) { i -> add(com.example.data.db.PlayEventEntity(trackId = "p_$i", playedAt = t0 + 200 * minute + i * minute, sessionId = "db_prog")) }
            repeat(25) { i -> add(com.example.data.db.PlayEventEntity(trackId = "b_$i", playedAt = t0 + 400 * minute + i * minute, sessionId = "db_big")) }
            repeat(12) { i -> add(com.example.data.db.PlayEventEntity(trackId = "c_$i", playedAt = t0 + 700 * minute + i * minute, sessionId = "db_s2")) }
        }
        val dbCoalesced = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = emptyList(),
            existingPendingSessions = listOf(s1, sInProgress, sLarge, s2),
            existingEvents = existingEvs,
        )
        assertEquals(listOf("db_s2"), dbCoalesced.sessionIdsToDelete)
        assertEquals(mapOf("db_s2" to "db_s1"), dbCoalesced.sessionReassignments)
        assertEquals(1, dbCoalesced.sessionsToUpsert.size)
        assertEquals("db_s1", dbCoalesced.sessionsToUpsert[0].sessionId)
        assertEquals(26, dbCoalesced.sessionsToUpsert[0].trackCount)
        assertEquals(s2.endedAt, dbCoalesced.sessionsToUpsert[0].endedAt)

        // ISO-8601 timestamp parsing with & without milliseconds
        val parsedMillis = SpotifyApiClient.parseIso8601TimestampMs("2026-12-22T18:30:15.123Z")
        val parsedSec = SpotifyApiClient.parseIso8601TimestampMs("2026-12-22T18:30:15Z")
        assertTrue(parsedMillis != null && parsedSec != null)
        assertEquals(123L, parsedMillis!! - parsedSec!!)
    }

    @Test
    fun `groupPlaysIntoSessions isolates locked active session and deduplicates repeated tracks`() {
        val t0 = 1_750_000_000_000L
        val minute = 60_000L
        val activeSession = com.example.data.db.RankingSessionEntity(
            sessionId = "active_zero_votes",
            startedAt = t0,
            endedAt = t0 + 10 * minute,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 4,
            comparisonsDone = 0,
        )
        val activeEvents = (1..4).map { i ->
            com.example.data.db.PlayEventEntity(
                trackId = "orig_$i",
                playedAt = t0 + i * minute,
                sessionId = "active_zero_votes",
            )
        }

        // New play arrives just 5 minutes after the active session AND repeats track "dup_song" twice.
        val grouped = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf(
                "dup_song" to (t0 + 15 * minute),
                "other_song" to (t0 + 18 * minute),
                "dup_song" to (t0 + 22 * minute),
            ),
            existingPendingSessions = listOf(activeSession),
            existingEvents = activeEvents,
            lockedSessionIds = setOf("active_zero_votes"),
        )

        // Must NOT merge or coalesce into the locked session even though comparisonsDone == 0.
        assertTrue(grouped.sessionIdsToDelete.isEmpty())
        assertTrue(grouped.sessionReassignments.isEmpty())
        assertEquals(1, grouped.sessionsToUpsert.size)
        val created = grouped.sessionsToUpsert.single()
        assertTrue(created.sessionId != "active_zero_votes")
        // Track count deduplicates the repeated play of "dup_song" while all 3 play events are kept.
        assertEquals(2, created.trackCount)
        assertEquals(3, grouped.eventsToInsert.size)
        assertTrue(grouped.eventsToInsert.all { it.sessionId == created.sessionId })

        // Coalescing two unstarted existing pending sessions must also leave the locked one untouched.
        val otherPending = com.example.data.db.RankingSessionEntity(
            sessionId = "other_small",
            startedAt = t0 + 120 * minute,
            endedAt = t0 + 130 * minute,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 5,
            comparisonsDone = 0,
        )
        val otherEvents = (1..5).map { i ->
            com.example.data.db.PlayEventEntity(
                trackId = "other_$i",
                playedAt = t0 + 120 * minute + i * minute,
                sessionId = "other_small",
            )
        }
        val coalescedLocked = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = emptyList(),
            existingPendingSessions = listOf(activeSession, otherPending),
            existingEvents = activeEvents + otherEvents,
            lockedSessionIds = setOf("active_zero_votes"),
        )
        assertTrue(coalescedLocked.sessionIdsToDelete.isEmpty())
        assertTrue(coalescedLocked.sessionReassignments.isEmpty())
        assertTrue(coalescedLocked.sessionsToUpsert.isEmpty())
    }

    @Test
    fun `groupPlaysIntoSessions caps sessions at 35 tracks across contiguous, out-of-order, and existing oversized sessions`() {
        val t0 = 1_750_000_000_000L
        val minute = 60_000L

        // 1. Single contiguous batch of 82 distinct tracks splits into 35 + 35 + 12
        val marathonPlays = (1..82).map { i -> "m_$i" to (t0 + i * 3 * minute) }
        val marathonResult = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = marathonPlays,
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
        )
        assertEquals(listOf(35, 35, 12), marathonResult.sessionsToUpsert.map { it.trackCount })
        assertTrue(marathonResult.sessionsToUpsert.all { it.trackCount <= 35 })
        assertEquals(82, marathonResult.eventsToInsert.size)

        // 2. Existing 32-track pending session + 10 out-of-order plays overlapping its time range ->
        //    fills existing to exact 35 and spills remaining 7 into a second session!
        val existing32 = com.example.data.db.RankingSessionEntity(
            sessionId = "sess_32",
            startedAt = t0,
            endedAt = t0 + 180 * minute,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 32,
            comparisonsDone = 0,
        )
        val existing32Events = (1..32).map { i ->
            com.example.data.db.PlayEventEntity(
                id = i.toLong(),
                trackId = "ex_$i",
                playedAt = t0 + i * 3 * minute,
                sessionId = "sess_32",
            )
        }
        val outOfOrderPlays = listOf(
            "oo_1" to (t0 + 150 * minute),
            "oo_2" to (t0 + 20 * minute),
            "oo_3" to (t0 + 165 * minute),
            "oo_4" to (t0 + 5 * minute),
            "oo_5" to (t0 + 170 * minute),
            "oo_6" to (t0 + 10 * minute),
            "oo_7" to (t0 + 175 * minute),
            "oo_8" to (t0 + 30 * minute),
            "oo_9" to (t0 + 185 * minute),
            "oo_10" to (t0 + 40 * minute),
        )
        val overflowResult = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = outOfOrderPlays,
            existingPendingSessions = listOf(existing32),
            existingEvents = existing32Events,
        )
        val existingUpdated = overflowResult.sessionsToUpsert.first { it.sessionId == "sess_32" }
        assertEquals(35, existingUpdated.trackCount)
        assertTrue(overflowResult.sessionsToUpsert.all { it.trackCount <= 35 })
        assertEquals(10, overflowResult.eventsToInsert.size)
        val newSessionTrackSum = overflowResult.sessionsToUpsert
            .filter { it.sessionId != "sess_32" }
            .sumOf { it.trackCount }
        assertEquals(7, newSessionTrackSum)

        // 3. Existing full 35-track pending session + 6 overlapping out-of-order plays ->
        //    35-track session stays untouched at 35; new plays form a separate 6-track session.
        val existing35 = com.example.data.db.RankingSessionEntity(
            sessionId = "sess_35",
            startedAt = t0,
            endedAt = t0 + 150 * minute,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 35,
            comparisonsDone = 0,
        )
        val existing35Events = (1..35).map { i ->
            com.example.data.db.PlayEventEntity(
                id = i.toLong(),
                trackId = "f_$i",
                playedAt = t0 + i * 3 * minute,
                sessionId = "sess_35",
            )
        }
        val lateOverlapping = (1..6).map { i -> "late_$i" to (t0 + 45 * minute + i * 2 * minute) }
        val fullSessionResult = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = lateOverlapping,
            existingPendingSessions = listOf(existing35),
            existingEvents = existing35Events,
        )
        assertEquals(1, fullSessionResult.sessionsToUpsert.size)
        assertTrue(fullSessionResult.sessionsToUpsert.single().sessionId != "sess_35")
        assertEquals(6, fullSessionResult.sessionsToUpsert.single().trackCount)

        // 4. Existing oversized 54-track pending session in DB auto-splits in discovery order (id ASC)
        //    into 35 + 19 with per-event reassignments for the 19 overflow play events!
        val oversized54 = com.example.data.db.RankingSessionEntity(
            sessionId = "sess_54",
            startedAt = t0,
            endedAt = t0 + 200 * minute,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 54,
            comparisonsDone = 0,
        )
        val oversizedEvents = (1..54).map { i ->
            com.example.data.db.PlayEventEntity(
                id = (1000 + i).toLong(),
                trackId = "ov_$i",
                // Deliberately out-of-order timestamps to confirm split uses discovery order (`id ASC`)
                playedAt = if (i % 2 == 0) t0 + i * minute else t0 + (60 - i) * minute,
                sessionId = "sess_54",
            )
        }
        val splitResult = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = emptyList(),
            existingPendingSessions = listOf(oversized54),
            existingEvents = oversizedEvents,
        )
        assertEquals(2, splitResult.sessionsToUpsert.size)
        val kept = splitResult.sessionsToUpsert.first { it.sessionId == "sess_54" }
        val spawned = splitResult.sessionsToUpsert.first { it.sessionId != "sess_54" }
        assertEquals(35, kept.trackCount)
        assertEquals(19, spawned.trackCount)
        assertEquals(
            (1036L..1054L).toSet(),
            splitResult.eventReassignments.keys,
        )
        assertTrue(splitResult.eventReassignments.values.all { it == spawned.sessionId })
    }

    @Test
    fun `computeSessionEloDeltas sums wins losses and ties per track`() {
        val t0 = 1_750_000_000_000L
        val logs = listOf(
            com.example.data.db.ComparisonLogEntity(
                sessionId = "s1",
                winnerTrackId = "track_a",
                loserTrackId = "track_b",
                isTie = false,
                winnerEloDelta = 14.5,
                loserEloDelta = -12.0,
                kFactor = 20.0,
                createdAt = t0,
            ),
            com.example.data.db.ComparisonLogEntity(
                sessionId = "s1",
                winnerTrackId = "track_b",
                loserTrackId = "track_c",
                isTie = false,
                winnerEloDelta = 6.0,
                loserEloDelta = -6.0,
                kFactor = 20.0,
                createdAt = t0 + 1_000L,
            ),
            com.example.data.db.ComparisonLogEntity(
                sessionId = "s1",
                winnerTrackId = "track_a",
                loserTrackId = "track_c",
                isTie = true,
                winnerEloDelta = -1.5,
                loserEloDelta = 1.5,
                kFactor = 18.0,
                createdAt = t0 + 2_000L,
            ),
        )

        val deltas = com.example.ui.sessions.computeSessionEloDeltas(logs)
        assertEquals(13.0, deltas["track_a"] ?: 0.0, 0.001)
        assertEquals(-6.0, deltas["track_b"] ?: 0.0, 0.001)
        assertEquals(-4.5, deltas["track_c"] ?: 0.0, 0.001)
        assertTrue(com.example.ui.sessions.computeSessionEloDeltas(emptyList()).isEmpty())
    }

    @Test
    fun `effectiveScoreEngine uses uncapped boost curves, independent fatigue window, and computes standalone discovery gap`() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L
        val tuning = com.example.data.store.Phase3TuningConfig(
            momentumWeightW1 = 15.0,
            overplayThresholdPlays = 5,
            earFatigueWindowDays = 60,
            recentBoostWindowDays = 180,
            boostCurveType = com.example.data.store.Phase3TuningConfig.BOOST_CURVE_LOGARITHMIC,
            tier2Boundary = 1400.0,
        )
        // High-Elo favorite with 0 recent plays stays strictly at pure Elo (no rediscovery mixed into Effective Score)
        val unplayed = com.example.domain.EffectiveScoreEngine.compute(1500.0, recentPlays = 0, tuning = tuning)
        assertEquals(0.0, unplayed.momentumBoost, 0.001)
        assertEquals(1500.0, unplayed.effectiveScore, 0.001)
        assertFalse(unplayed.isOverplayed)

        // Moderate listening (3 plays): positive Recent Play Boost, no overplay flag
        val warm = com.example.domain.EffectiveScoreEngine.compute(1500.0, recentPlays = 3, tuning = tuning)
        assertTrue(warm.momentumBoost > 20.0)
        assertEquals(1500.0 + warm.momentumBoost, warm.effectiveScore, 0.001)
        assertFalse(warm.isOverplayed)

        // Heavy listening (20 plays): UNCAPPED boost continues growing past 6 plays with gentle diminishing returns
        val at6 = com.example.domain.EffectiveScoreEngine.compute(1500.0, recentPlays = 6, tuning = tuning)
        val at20 = com.example.domain.EffectiveScoreEngine.compute(1500.0, recentPlays = 20, tuning = tuning)
        val at50 = com.example.domain.EffectiveScoreEngine.compute(1500.0, recentPlays = 50, tuning = tuning)
        assertTrue(at20.effectiveScore > at6.effectiveScore)
        assertTrue(at50.effectiveScore > at20.effectiveScore)
        assertTrue(at20.isOverplayed)
        assertEquals(1500.0, at20.pureElo, 0.001)

        // Independent Ear Fatigue Window vs Recent Boost Window:
        // 20 plays over 180d earns full boost, while only 2 plays in the 60d fatigue window keeps isOverplayed == false!
        val longTermFavorite = com.example.domain.EffectiveScoreEngine.compute(
            pureElo = 1500.0,
            recentPlays = 20,
            fatiguePlays = 2,
            tuning = tuning,
        )
        assertEquals(at20.momentumBoost, longTermFavorite.momentumBoost, 0.001)
        assertEquals(2, longTermFavorite.fatiguePlays)
        assertFalse(longTermFavorite.isOverplayed)

        // Verify alternative uncapped boost curves (SQRT and LINEAR)
        val sqrtBoost = com.example.domain.EffectiveScoreEngine.computeBoostPoints(
            plays = 16,
            weight = 10.0,
            curveType = com.example.data.store.Phase3TuningConfig.BOOST_CURVE_SQRT,
        )
        assertEquals(40.0, sqrtBoost, 0.001)
        val linearBoost = com.example.domain.EffectiveScoreEngine.computeBoostPoints(
            plays = 16,
            weight = 3.0,
            curveType = com.example.data.store.Phase3TuningConfig.BOOST_CURVE_LINEAR,
        )
        assertEquals(48.0, linearBoost, 0.001)

        // Standalone Discovery Gap ranks unplayed high-Elo songs above played or lower-Elo songs
        val gapHighUnplayed = com.example.domain.EffectiveScoreEngine.computeDiscoveryGap(
            pureElo = 1780.0,
            recentPlays = 0,
            lastPlayedAtMs = null,
            minEloThreshold = 1400.0,
            lookbackDays = 30,
            nowMs = now,
        )
        val gapHighPlayedOnce = com.example.domain.EffectiveScoreEngine.computeDiscoveryGap(
            pureElo = 1780.0,
            recentPlays = 1,
            lastPlayedAtMs = now - 5 * dayMs,
            minEloThreshold = 1400.0,
            lookbackDays = 30,
            nowMs = now,
        )
        val gapBelowFloor = com.example.domain.EffectiveScoreEngine.computeDiscoveryGap(
            pureElo = 1350.0,
            recentPlays = 0,
            lastPlayedAtMs = null,
            minEloThreshold = 1400.0,
            lookbackDays = 30,
            nowMs = now,
        )
        assertTrue(gapHighUnplayed > gapHighPlayedOnce)
        assertTrue(gapHighPlayedOnce > 0.0)
        assertEquals(0.0, gapBelowFloor, 0.001)
    }

    @Test
    fun `effectiveScoreEngine applies logarithmic time decay to boost while keeping fatigue unweighted`() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L
        val windowDays = 180
        val ratio = 5.0

        val wDay0 = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now, windowDays, ratio, now)
        val wDay30 = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now - 30 * dayMs, windowDays, ratio, now)
        val wDay90 = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now - 90 * dayMs, windowDays, ratio, now)
        val wDay180 = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now - 180 * dayMs, windowDays, ratio, now)
        val wDay181 = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now - 181 * dayMs, windowDays, ratio, now)
        val wNoDecay = com.example.domain.EffectiveScoreEngine.computePlayTimeDecayWeight(now - 180 * dayMs, windowDays, 1.0, now)

        assertEquals(1.0, wDay0, 0.001)
        assertEquals(0.20, wDay180, 0.001)
        assertEquals(5.0, wDay0 / wDay180, 0.001)
        assertTrue(wDay0 > wDay30 && wDay30 > wDay90 && wDay90 > wDay180)
        assertEquals(0.68, wDay30, 0.02)
        assertEquals(0.41, wDay90, 0.02)
        assertEquals(0.0, wDay181, 0.0001)
        assertEquals(1.0, wNoDecay, 0.0001)

        val tuning = com.example.data.store.Phase3TuningConfig(
            momentumWeightW1 = 15.0,
            overplayThresholdPlays = 5,
            earFatigueWindowDays = 60,
            recentBoostWindowDays = windowDays,
            timeDecayRatio = ratio,
        )

        val freshTimestamps = List(5) { now }
        val oldTimestamps = List(5) { now - 180 * dayMs }
        val freshWeighted = com.example.domain.EffectiveScoreEngine.computeWeightedPlays(freshTimestamps, windowDays, ratio, now)
        val oldWeighted = com.example.domain.EffectiveScoreEngine.computeWeightedPlays(oldTimestamps, windowDays, ratio, now)

        assertEquals(5.0, freshWeighted, 0.001)
        assertEquals(1.0, oldWeighted, 0.001)

        val freshBreakdown = com.example.domain.EffectiveScoreEngine.compute(
            pureElo = 1500.0,
            recentPlays = 5,
            tuning = tuning,
            fatiguePlays = 6,
            weightedRecentPlays = freshWeighted,
        )
        val oldBreakdown = com.example.domain.EffectiveScoreEngine.compute(
            pureElo = 1500.0,
            recentPlays = 5,
            tuning = tuning,
            fatiguePlays = 0,
            weightedRecentPlays = oldWeighted,
        )

        // 5 plays today: 15 * ln(1 + 5) = ~26.88; 5 plays at day 180: 15 * ln(1 + 1) = ~10.40
        assertEquals(26.88, freshBreakdown.momentumBoost, 0.1)
        assertEquals(10.40, oldBreakdown.momentumBoost, 0.1)
        assertTrue(freshBreakdown.effectiveScore > oldBreakdown.effectiveScore)
        // Ear fatigue remains driven by raw unweighted fatiguePlays
        assertTrue(freshBreakdown.isOverplayed)
        assertFalse(oldBreakdown.isOverplayed)

        // EffectiveRotationSyncEngine ranks fresh plays ahead of equal-raw-count old plays
        val trackOld = sampleTrackElo("t_old", "Old Plays", tier = 1, elo = 1500.0, rd = 100.0, matches = 5)
        val trackFresh = sampleTrackElo("t_fresh", "Fresh Plays", tier = 1, elo = 1500.0, rd = 100.0, matches = 5)
        val plan = com.example.domain.EffectiveRotationSyncEngine.computePlan(
            allTracks = listOf(trackOld, trackFresh),
            recentPlaysByTrack = mapOf("t_old" to 5, "t_fresh" to 5),
            currentPlaylistTracks = emptyList(),
            config = com.example.data.store.EffectiveRotationConfig(topN = 2),
            tuning = tuning,
            weightedPlaysByTrack = mapOf("t_old" to oldWeighted, "t_fresh" to freshWeighted),
        )
        assertEquals(listOf("t_fresh", "t_old"), plan.targetTopTracks.map { it.entity.trackId })

        // Tier1ReorderEngine also respects weightedPlaysByTrack when sorting by Effective Score
        val orderedItems = com.example.domain.Tier1ReorderEngine.computeTargetOrder(
            currentItems = listOf(
                com.example.domain.IndexedPlaylistItem(0, "t_old", trackOld.uri, "Old Plays", "Artist", false),
                com.example.domain.IndexedPlaylistItem(1, "t_fresh", trackFresh.uri, "Fresh Plays", "Artist", false),
            ),
            tracksById = mapOf("t_old" to trackOld, "t_fresh" to trackFresh),
            recentPlaysByTrack = mapOf("t_old" to 5, "t_fresh" to 5),
            tuning = tuning,
            useEffectiveScore = true,
            weightedPlaysByTrack = mapOf("t_old" to oldWeighted, "t_fresh" to freshWeighted),
        )
        assertEquals(listOf("t_fresh", "t_old"), orderedItems.map { it.trackId })
    }

    @Test
    fun `eloMath applies asymmetric overplay loss shield to losses while preserving 100pct win Elo`() {
        val now = 1_700_000_000_000L
        val overplayed = sampleTrackElo("hot", "Overplayed Favorite", tier = 1, elo = 1600.0, rd = 80.0, matches = 5)
        val fresh = sampleTrackElo("fresh", "Fresh Challenger", tier = 1, elo = 1600.0, rd = 80.0, matches = 5)

        // When the overplayed track LOSES (equal Elo, RD=80 -> K=18 -> raw -9), 50% shield dampens loss to -4.5
        val lossResult = com.example.domain.EloMath.evaluateMatchup(
            trackA = overplayed,
            trackB = fresh,
            outcome = com.example.domain.ComparisonOutcome.WINNER_B,
            sessionId = null,
            nowMs = now,
            recentPlaysA = 8,
            recentPlaysB = 1,
            overplayThreshold = 5,
            overplayLossShieldPct = 50.0,
        )
        assertEquals(-4.5, lossResult.deltaA, 0.01)
        assertEquals(9.0, lossResult.deltaB, 0.01)
        assertTrue(lossResult.trackALossShielded)
        assertFalse(lossResult.trackBLossShielded)

        // When the overplayed track WINS, it gets full 100% +9 Elo (no dampening on wins!)
        val winResult = com.example.domain.EloMath.evaluateMatchup(
            trackA = overplayed,
            trackB = fresh,
            outcome = com.example.domain.ComparisonOutcome.WINNER_A,
            sessionId = null,
            nowMs = now,
            recentPlaysA = 8,
            recentPlaysB = 1,
            overplayThreshold = 5,
            overplayLossShieldPct = 50.0,
        )
        assertEquals(9.0, winResult.deltaA, 0.01)
        assertEquals(-9.0, winResult.deltaB, 0.01)
        assertFalse(winResult.trackALossShielded)
        assertFalse(winResult.trackBLossShielded)
    }

    @Test
    fun `pairwiseMatchmaker deprioritizes overplayed tracks in Quick Compare`() {
        val pool = listOf(
            // Highest RD (200) but heavily overplayed (9 plays > 5) -> should rest!
            sampleTrackElo("fatigued", "Fatigued Song", tier = 1, elo = 1700.0, rd = 200.0, matches = 0),
            // Lower RD (140, 130) and fresh (0-1 plays) -> should be picked ahead of fatigued song!
            sampleTrackElo("fresh1", "Fresh One", tier = 1, elo = 1690.0, rd = 140.0, matches = 3),
            sampleTrackElo("fresh2", "Fresh Two", tier = 1, elo = 1680.0, rd = 130.0, matches = 4),
        )
        val pick = com.example.domain.PairwiseMatchmaker.pickNextQuickCompareFromPool(
            pool = pool,
            cooldownPairKeys = emptySet(),
            sessionSeenPairKeys = emptySet(),
            slotIndex = 0,
            recentPlaysByTrack = mapOf("fatigued" to 9, "fresh1" to 1, "fresh2" to 0),
            overplayThreshold = 5,
        )
        assertTrue(pick != null)
        val pickedIds = setOf(pick!!.trackA.trackId, pick.trackB.trackId)
        assertEquals(setOf("fresh1", "fresh2"), pickedIds)
    }

    @Test
    fun `tierSyncEngine enforces hysteresis buffer, confidence gate, and affected cumulative playlists`() {
        val tuning = com.example.data.store.Phase3TuningConfig(
            tier1Boundary = 1600.0,
            tier2Boundary = 1400.0,
            tier3Boundary = 1200.0,
            hysteresisBufferElo = 30.0,
            minMatchesForTierMove = 5,
        )

        val tracks = listOf(
            // Inside hysteresis buffer (1620 < 1630) -> must NOT suggest move
            sampleTrackElo("inside_buf", "Inside Buffer", tier = 2, elo = 1620.0, rd = 100.0, matches = 8),
            // Past hysteresis (1650 >= 1630) but low confidence (matches=2, RD=180) -> must NOT suggest move
            sampleTrackElo("low_conf", "Low Confidence", tier = 2, elo = 1650.0, rd = 180.0, matches = 2),
            // Eligible Promote T2 -> T1 (no Cum 1-2 change since both T1 & T2 are in Cum 1-2)
            sampleTrackElo("promo_t1", "Promote T1", tier = 2, elo = 1655.0, rd = 110.0, matches = 6),
            // Eligible Promote T3 -> T2 (must add +Cum 1-2!)
            sampleTrackElo("promo_t2", "Promote T2", tier = 3, elo = 1450.0, rd = 105.0, matches = 6),
            // Eligible Demote T2 -> T3 (must remove -Cum 1-2!)
            sampleTrackElo("demo_t3", "Demote T3", tier = 2, elo = 1350.0, rd = 95.0, matches = 7),
            // Eligible Demote T3 -> T4 (must remove -Cum 1-3!)
            sampleTrackElo("demo_t4", "Demote T4", tier = 3, elo = 1150.0, rd = 115.0, matches = 5),
        )

        val suggestions = com.example.domain.TierSyncEngine.evaluateSuggestions(
            tracks = tracks,
            tuning = tuning,
            hasTier4Playlist = true,
        )
        val byId = suggestions.associateBy { it.track.trackId }

        assertEquals(4, suggestions.size)
        assertFalse("inside_buf" in byId)
        assertFalse("low_conf" in byId)

        assertEquals(1, byId["promo_t1"]?.toTier)
        assertTrue(byId["promo_t1"]?.affectedCumulativeLabels.orEmpty().isEmpty())

        assertEquals(2, byId["promo_t2"]?.toTier)
        assertEquals(listOf("+Cum 1–2"), byId["promo_t2"]?.affectedCumulativeLabels)

        assertEquals(3, byId["demo_t3"]?.toTier)
        assertEquals(listOf("−Cum 1–2"), byId["demo_t3"]?.affectedCumulativeLabels)

        assertEquals(4, byId["demo_t4"]?.toTier)
        assertEquals(listOf("−Cum 1–3"), byId["demo_t4"]?.affectedCumulativeLabels)

        // When configured for 2 tiers (maxTier = 2), Tier 2 tracks never demote below Tier 2
        val twoTierSuggestions = com.example.domain.TierSyncEngine.evaluateSuggestions(
            tracks = tracks,
            tuning = tuning,
            hasTier4Playlist = false,
            maxTier = 2,
        )
        assertFalse(twoTierSuggestions.any { it.track.trackId == "demo_t3" })
        assertTrue(twoTierSuggestions.all { it.toTier in 1..2 })
    }

    @Test
    fun `tier1ReorderEngine LIS planner computes minimal moves and reconstructs exact target order with duplicate URIs`() {
        val current = listOf(
            com.example.domain.IndexedPlaylistItem(0, "a", "spotify:track:a", "A", "Art", false),
            com.example.domain.IndexedPlaylistItem(1, "b", "spotify:track:b", "B", "Art", false),
            com.example.domain.IndexedPlaylistItem(2, "c", "spotify:track:c", "C", "Art", false),
            com.example.domain.IndexedPlaylistItem(3, "dup1", "spotify:track:dup", "Dup 1", "Art", false),
            com.example.domain.IndexedPlaylistItem(4, "e", "spotify:local:Art::Local:180", "Local", "Art", true),
            com.example.domain.IndexedPlaylistItem(5, "dup2", "spotify:track:dup", "Dup 2", "Art", false),
        )
        // Target moves E to #1 and C to #6; A, B, Dup1, Dup2 stay in relative order (LIS = 4 -> only 2 moves!)
        val target = listOf(current[4], current[0], current[1], current[3], current[5], current[2])

        val (lisKept, moves) = com.example.domain.Tier1ReorderEngine.planMinimalMoves(current, target)
        assertEquals(4, lisKept)
        assertEquals(2, moves.size)

        val simulated = com.example.domain.Tier1ReorderEngine.simulateMoves(current, moves)
        assertEquals(target, simulated)

        // Already sorted list yields 0 moves
        val (alreadyLis, zeroMoves) = com.example.domain.Tier1ReorderEngine.planMinimalMoves(target, target)
        assertEquals(target.size, alreadyLis)
        assertTrue(zeroMoves.isEmpty())
    }

    @Test
    fun `listenMoreSyncEngine ranks by Discovery Gap, clears recently played songs, and uses dedicated target playlist`() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L
        val sanitized = com.example.data.store.ListenMoreConfig(
            targetPlaylistId = "https://open.spotify.com/playlist/customDiscoveryPlaylist123?si=abc",
            targetQueueSize = 25,
            minEloThreshold = 1400.0,
            neglectedDays = 30,
            graduateAfterPlays = 2,
        ).sanitized()
        assertEquals("customDiscoveryPlaylist123", sanitized.targetPlaylistId)
        val config = sanitized.copy(targetQueueSize = 3)

        val tracks = listOf(
            // Already in playlist & played 3 times -> ready to clear!
            sampleTrackElo("in_grad", "Graduating Song", tier = 1, elo = 1750.0, rd = 100.0, matches = 5),
            // Already in playlist & played 0 times -> stays in playlist (not re-suggested)
            sampleTrackElo("in_keep", "Stay In Queue", tier = 2, elo = 1520.0, rd = 120.0, matches = 3),
            // Unplayed high Elo -> #1 Discovery Gap
            sampleTrackElo("add_top", "Unplayed Classic", tier = 1, elo = 1780.0, rd = 110.0, matches = 6),
            // 0 recent plays (45 days ago) high Elo -> #2 Discovery Gap
            sampleTrackElo("add_old", "Old Favorite", tier = 1, elo = 1650.0, rd = 110.0, matches = 6)
                .copy(lastPlayedAt = now - 45 * dayMs),
            // 0 recent plays (50 days ago) medium-high Elo -> #3 Discovery Gap (still surfaced since maxSuggestions = 3!)
            sampleTrackElo("add_third", "Third Favorite", tier = 2, elo = 1550.0, rd = 110.0, matches = 4)
                .copy(lastPlayedAt = now - 50 * dayMs),
            // Played once recently (10 days ago) -> smaller Discovery Gap than 0-play songs, pushed to #4 (> maxSuggestions = 3)
            sampleTrackElo("recent_once", "Played Once", tier = 1, elo = 1810.0, rd = 100.0, matches = 8)
                .copy(lastPlayedAt = now - 10 * dayMs),
            // Played 2+ times recently -> excluded because recentPlays >= graduateAfterPlays
            sampleTrackElo("recent_twice", "Played Twice", tier = 1, elo = 1850.0, rd = 100.0, matches = 8)
                .copy(lastPlayedAt = now - 2 * dayMs),
            // Below minEloThreshold -> excluded
            sampleTrackElo("low_elo", "Deep Cut", tier = 4, elo = 1150.0, rd = 140.0, matches = 2),
            // Local file -> excluded
            sampleTrackElo("local_fav", "Local Track", tier = 1, elo = 1900.0, rd = 100.0, matches = 5)
                .copy(uri = "spotify:local:Art::Local:180"),
        )

        val currentQueue = listOf(
            NormalizedTrack(id = "in_grad", name = "Graduating Song", artists = "Test Artist", uri = "spotify:track:in_grad"),
            NormalizedTrack(id = "in_keep", name = "Stay In Queue", artists = "Test Artist", uri = "spotify:track:in_keep"),
        )

        val plan = com.example.domain.ListenMoreSyncEngine.computeQueuePlan(
            allTracks = tracks,
            recentPlaysByTrack = mapOf("in_grad" to 3, "recent_once" to 1, "recent_twice" to 2),
            currentQueueTracks = currentQueue,
            config = config,
            nowMs = now,
        )

        // Top 3 eligible overall are: add_top (1780, unplayed), add_old (1650, 45d ago), add_third (1550, 50d ago).
        // in_keep (1520, unplayed) falls outside Top 3 (wait: unplayed has 1.25x staleness vs 45d/30d=1.25x!),
        // so both in_grad (played recently) and in_keep (outside Top 3) should be cleared!
        assertEquals("customDiscoveryPlaylist123", plan.playlistId)
        assertEquals(listOf("in_grad", "in_keep"), plan.suggestedRemovals.map { it.trackId })
        assertEquals(listOf("add_top", "add_old", "add_third"), plan.suggestedAdditions.map { it.track.trackId })
        assertTrue(plan.suggestedAdditions[0].discoveryGap > plan.suggestedAdditions[1].discoveryGap)
        assertTrue(plan.suggestedAdditions[1].discoveryGap > plan.suggestedAdditions[2].discoveryGap)
        assertEquals("Unplayed in history", plan.suggestedAdditions[0].reasonLabel)
        assertEquals("0 plays (30d) · last played 45d ago", plan.suggestedAdditions[1].reasonLabel)
        assertEquals("Outside Top 3 · Ready to clear", plan.suggestedRemovals.first { it.trackId == "in_keep" }.reasonLabel)

        // Right after syncing to the Top 3 playlist, recomputing stays static (0 adds, 0 removals!)
        val syncedQueue = plan.suggestedAdditions.map { cand ->
            NormalizedTrack(
                id = cand.track.trackId,
                name = cand.track.title,
                artists = cand.track.artist,
                uri = cand.track.uri,
            )
        }
        val postSyncPlan = com.example.domain.ListenMoreSyncEngine.computeQueuePlan(
            allTracks = tracks,
            recentPlaysByTrack = mapOf("in_grad" to 3, "recent_once" to 1, "recent_twice" to 2),
            currentQueueTracks = syncedQueue,
            config = config,
            nowMs = now,
        )
        assertTrue(postSyncPlan.suggestedAdditions.isEmpty())
        assertTrue(postSyncPlan.suggestedRemovals.isEmpty())
        assertEquals(3, postSyncPlan.currentQueueCount)

        // Default Discovery Queue starts blank on fresh install, with Top 100 size, 2-year (730d) lookback, and 5-play remove threshold
        val defaultDiscovery = com.example.data.store.ListenMoreConfig()
        assertEquals("", defaultDiscovery.targetPlaylistId)
        assertEquals(100, defaultDiscovery.targetQueueSize)
        assertEquals(100, defaultDiscovery.sanitized().targetQueueSize)
        assertEquals(730, defaultDiscovery.neglectedDays)
        assertEquals(730, defaultDiscovery.sanitized().neglectedDays)
        assertEquals(5, defaultDiscovery.graduateAfterPlays)
        assertEquals(now - 730L * dayMs, com.example.domain.EffectiveScoreEngine.windowStartMs(730, now))
        val defaultRules = com.example.data.store.EloModifierRule.defaultRules()
        assertEquals(5, defaultRules.size)
        assertTrue(defaultRules.any { it.eloDelta < 0.0 })
        assertTrue(defaultRules.any { it.excludeTier1 })

        // TierSyncUiState direction filter and per-song dismiss exclude hidden moves from selection
        val promo = com.example.domain.TierSyncSuggestion(
            track = sampleTrackElo("p1", "Rising", tier = 2, elo = 1660.0, rd = 100.0, matches = 6),
            fromTier = 2,
            toTier = 1,
            direction = com.example.domain.TierSyncDirection.PROMOTE,
            boundaryElo = 1600.0,
            marginPastBoundaryElo = 60.0,
            affectedCumulativeLabels = emptyList(),
            isLocalTrack = false,
        )
        val demo = com.example.domain.TierSyncSuggestion(
            track = sampleTrackElo("d1", "Falling", tier = 2, elo = 1340.0, rd = 100.0, matches = 6),
            fromTier = 2,
            toTier = 3,
            direction = com.example.domain.TierSyncDirection.DEMOTE,
            boundaryElo = 1400.0,
            marginPastBoundaryElo = 60.0,
            affectedCumulativeLabels = listOf("−Cum 1–2"),
            isLocalTrack = false,
        )
        val uiState = com.example.ui.rankings.TierSyncUiState(
            suggestions = listOf(promo, demo),
            dismissedTrackIds = setOf("d1"),
            directionFilter = com.example.ui.rankings.TierMoveFilter.PROMOTIONS,
        )
        assertEquals(1, uiState.dismissedCount)
        assertEquals(listOf("p1"), uiState.visibleSuggestions.map { it.track.trackId })
        assertEquals(listOf("p1"), uiState.selectedSuggestions.map { it.track.trackId })
    }

    @Test
    fun `eloSeedingEngine Tier 1 scales 2000-to-1600 pre-calibrated while Tiers 2-4 start uncalibrated`() {
        // Neutral 1500 mode: every position starts at 1500.0
        assertEquals(1500.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(0, 50, true), 0.001)
        assertEquals(1500.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(25, 50, true), 0.001)
        assertEquals(1500.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(49, 50, true), 0.001)

        // Tier 1 / Playlist Order mode: linear 2000 (#1) -> 1800 (middle) -> 1600 (last)
        assertEquals(2000.0, com.example.domain.EloSeedingEngine.computeTier1BaseElo(0, 11), 0.001)
        assertEquals(1800.0, com.example.domain.EloSeedingEngine.computeTier1BaseElo(5, 11), 0.001)
        assertEquals(1600.0, com.example.domain.EloSeedingEngine.computeTier1BaseElo(10, 11), 0.001)
        assertEquals(2000.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(0, 11, false), 0.001)
        assertEquals(1800.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(5, 11, false), 0.001)
        assertEquals(1600.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(10, 11, false), 0.001)
        // Single-track edge case -> 2000.0
        assertEquals(2000.0, com.example.domain.EloSeedingEngine.computeSinglePlaylistBaseElo(0, 1, false), 0.001)

        // Tier 1 pre-calibrated maturity (RD=150, honest matchCount=0) vs Tiers 2-4 (RD=200, matchCount=0)
        assertEquals(150.0 to 0, com.example.domain.EloSeedingEngine.initialMaturityForTier(1))
        assertEquals(200.0 to 0, com.example.domain.EloSeedingEngine.initialMaturityForTier(2))
        assertEquals(200.0 to 0, com.example.domain.EloSeedingEngine.initialMaturityForTier(3))
        assertEquals(200.0 to 0, com.example.domain.EloSeedingEngine.initialMaturityForTier(4))

        // RD-aware K-factor transitions cleanly: RD > 85 -> K=28, RD <= 85 -> K=18, RD <= 60 -> K=12
        assertEquals(28.0, com.example.domain.EloMath.kFactorFor(0, 150.0), 0.001)
        assertEquals(18.0, com.example.domain.EloMath.kFactorFor(0, 80.0), 0.001)
        assertEquals(28.0, com.example.domain.EloMath.kFactorFor(0, 200.0), 0.001)
        assertEquals(12.0, com.example.domain.EloMath.kFactorFor(0, 55.0), 0.001)
    }

    @Test
    fun `effectiveRotationConfig defaults to blank playlist and Top 1000 with safe sanitization`() {
        val defaults = com.example.data.store.EffectiveRotationConfig()
        assertEquals("", defaults.targetPlaylistId)
        assertEquals(1000, defaults.topN)

        val sanitizedUrl = com.example.data.store.EffectiveRotationConfig(
            targetPlaylistId = "https://open.spotify.com/playlist/1mOPWtsgLUKYJiLUI866Ep?si=d0f9e658d4a449fc",
            topN = 50_000,
        ).sanitized()
        assertEquals("1mOPWtsgLUKYJiLUI866Ep", sanitizedUrl.targetPlaylistId)
        assertEquals(10_000, sanitizedUrl.topN)

        val clampedLow = com.example.data.store.EffectiveRotationConfig(topN = 2).sanitized()
        assertEquals(10, clampedLow.topN)
    }

    @Test
    fun `effectiveRotationSyncEngine ranks across all tiers by Effective Score, zero-moves empty playlists, and preserves Date Added via LIS`() {
        val tuning = com.example.data.store.Phase3TuningConfig(
            momentumWeightW1 = 20.0, // 6 recent plays => +20 * ln(7) ≈ +38.92 pts
        )
        // Build 12 tracks spanning Tiers 1-3 where a surging Tier 2 track beats a cold Tier 1 track
        val t1Cold = sampleTrackElo("t1_cold", "Cold Tier 1", tier = 1, elo = 1650.0, rd = 100.0, matches = 6)
        val t2Hot = sampleTrackElo("t2_hot", "Surging Tier 2", tier = 2, elo = 1630.0, rd = 100.0, matches = 6) // +38.9 => 1668.9!
        val t1Top = sampleTrackElo("t1_top", "Top Tier 1", tier = 1, elo = 1780.0, rd = 100.0, matches = 8)
        val extraLow = (1..9).map { i ->
            sampleTrackElo("low_$i", "Low Track $i", tier = 3, elo = 1300.0 - i * 10.0, rd = 120.0, matches = 2)
        }
        val localTrack = sampleTrackElo("local_1", "Local File", tier = 1, elo = 2000.0, rd = 100.0, matches = 5)
            .copy(uri = "spotify:local:Art::Local:180")
        val allTracks = listOf(t1Cold, t2Hot, t1Top, localTrack) + extraLow
        val recentPlays = mapOf("t2_hot" to 6)

        val config = com.example.data.store.EffectiveRotationConfig(
            targetPlaylistId = "1mOPWtsgLUKYJiLUI866Ep",
            topN = 10,
        )

        // 1. Empty playlist -> all 10 tracks added in exact target order, ZERO LIS moves!
        val emptyPlan = com.example.domain.EffectiveRotationSyncEngine.computePlan(
            allTracks = allTracks,
            recentPlaysByTrack = recentPlays,
            currentPlaylistTracks = emptyList(),
            config = config,
            tuning = tuning,
        )
        assertEquals(10, emptyPlan.targetCount)
        assertEquals(10, emptyPlan.additions.size)
        assertTrue(emptyPlan.removals.isEmpty())
        assertTrue(emptyPlan.reorderMoves.isEmpty())
        // Surging Tier 2 track (1668.9 Effective) must rank #2 ahead of Cold Tier 1 (1650.0)!
        assertEquals(listOf("t1_top", "t2_hot", "t1_cold"), emptyPlan.targetTopTracks.take(3).map { it.entity.trackId })
        // Local file must be excluded
        assertFalse(emptyPlan.targetTopTracks.any { it.entity.trackId == "local_1" })

        // 2. Partially populated playlist with 1 extra out-of-Top-N track and out-of-order retained tracks
        val currentPlaylist = listOf(
            NormalizedTrack(id = "t1_cold", name = "Cold Tier 1", artists = "Test Artist", uri = "spotify:track:t1_cold"),
            NormalizedTrack(id = "out_old", name = "Old Extra", artists = "Test Artist", uri = "spotify:track:out_old"),
            NormalizedTrack(id = "t1_top", name = "Top Tier 1", artists = "Test Artist", uri = "spotify:track:t1_top"),
            NormalizedTrack(id = "low_1", name = "Low Track 1", artists = "Test Artist", uri = "spotify:track:low_1"),
        )
        val partialPlan = com.example.domain.EffectiveRotationSyncEngine.computePlan(
            allTracks = allTracks,
            recentPlaysByTrack = recentPlays,
            currentPlaylistTracks = currentPlaylist,
            config = config,
            tuning = tuning,
        )
        assertEquals(listOf("out_old"), partialPlan.removals.map { it.trackId })
        assertEquals(7, partialPlan.additions.size) // 10 target - 3 retained = 7 additions
        assertTrue(partialPlan.reorderMoves.isNotEmpty())

        // Simulating removals -> appended additions -> LIS moves must produce the exact target order
        val postRem = currentPlaylist.filterNot { it.uri in partialPlan.removalUris }
        val postAdd = buildList {
            postRem.forEachIndexed { idx, t ->
                add(com.example.domain.IndexedPlaylistItem(idx, t.id, t.uri, t.name, t.artists, false))
            }
            partialPlan.additions.forEachIndexed { off, a ->
                add(
                    com.example.domain.IndexedPlaylistItem(
                        postRem.size + off,
                        a.entity.trackId,
                        a.entity.uri,
                        a.entity.title,
                        a.entity.artist,
                        false,
                    ),
                )
            }
        }
        val finalOrder = com.example.domain.Tier1ReorderEngine.simulateMoves(postAdd, partialPlan.reorderMoves)
        assertEquals(
            partialPlan.targetTopTracks.map { it.entity.trackId },
            finalOrder.map { it.trackId },
        )
    }

    @Test
    fun `driveBackupEngine retention planner keeps all under 30d and only first backup per older calendar month`() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        fun utcMs(year: Int, month: Int, day: Int, hour: Int = 12): Long =
            java.util.Calendar.getInstance(utc).apply {
                set(year, month - 1, day, hour, 0, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis

        val now = utcMs(2026, 6, 15, 12) // 30-day cutoff is 2026-05-16 12:00 UTC

        val recent1 = com.example.data.drive.DriveBackupFile("r1", "spotify-ranker-20260614.json", utcMs(2026, 6, 14), 1000)
        val recent2 = com.example.data.drive.DriveBackupFile("r2", "spotify-ranker-20260520.json", utcMs(2026, 5, 20), 1000)
        // Older than 30 days in May 2026: May 2 (earliest -> keep) and May 10 (delete)
        val mayFirst = com.example.data.drive.DriveBackupFile("may_02", "spotify-ranker-20260502.json", utcMs(2026, 5, 2), 1000)
        val mayLater = com.example.data.drive.DriveBackupFile("may_10", "spotify-ranker-20260510.json", utcMs(2026, 5, 10), 1000)
        // Older than 30 days in April 2026: Apr 1 (earliest -> keep), Apr 12 & Apr 28 (delete)
        val aprFirst = com.example.data.drive.DriveBackupFile("apr_01", "spotify-ranker-20260401.json", utcMs(2026, 4, 1), 1000)
        val aprMid = com.example.data.drive.DriveBackupFile("apr_12", "spotify-ranker-20260412.json", utcMs(2026, 4, 12), 1000)
        val aprLate = com.example.data.drive.DriveBackupFile("apr_28", "spotify-ranker-20260428.json", utcMs(2026, 4, 28), 1000)

        val plan = com.example.domain.DriveBackupEngine.planRetentionPruning(
            files = listOf(recent1, recent2, mayLater, mayFirst, aprLate, aprFirst, aprMid),
            nowMs = now,
        )

        assertEquals(setOf("r1", "r2", "may_02", "apr_01"), plan.keptFiles.map { it.id }.toSet())
        assertEquals(setOf("may_10", "apr_12", "apr_28"), plan.filesToDelete.map { it.id }.toSet())
        assertEquals(setOf("may_02", "apr_01"), plan.monthlyArchiveIds)
        assertTrue(plan.keptFiles.first { it.id == "apr_01" }.isMonthlyArchive)
        assertFalse(plan.keptFiles.first { it.id == "r1" }.isMonthlyArchive)
    }

    @Test
    fun `driveBackupEngine daily auto-backup triggers once per day only when DB changed and config sanitizes defaults`() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val day1 = 1_780_000_000_000L
        val day2 = day1 + 86_400_000L
        val day1Key = com.example.domain.DriveBackupEngine.formatDayKey(day1, utc)
        val day2Key = com.example.domain.DriveBackupEngine.formatDayKey(day2, utc)

        // Defaults & clamping
        val defaultCfg = com.example.data.store.DriveBackupConfig()
        assertEquals(5, defaultCfg.largeFilePromptMb)
        assertEquals("Spotify Ranker Backups", com.example.data.store.DriveBackupConfig.BACKUP_FOLDER_NAME)
        assertEquals(1, defaultCfg.copy(largeFilePromptMb = 0).sanitized().largeFilePromptMb)
        assertEquals(50, defaultCfg.copy(largeFilePromptMb = 999).sanitized().largeFilePromptMb)

        // Disconnected or empty DB -> never runs
        assertFalse(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = defaultCfg,
                trackCount = 100,
                latestDataChangeMs = day1,
                nowMs = day1,
                timeZone = utc,
            ),
        )
        val connected = defaultCfg.copy(isConnected = true, autoBackupEnabled = true)
        assertFalse(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = connected,
                trackCount = 0,
                latestDataChangeMs = day1,
                nowMs = day1,
                timeZone = utc,
            ),
        )

        // Connected with tracks and no prior backup -> runs
        assertTrue(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = connected,
                trackCount = 50,
                latestDataChangeMs = day1 - 10_000L,
                nowMs = day1,
                timeZone = utc,
            ),
        )

        // Already backed up today -> false even if DB changed
        val backedUpDay1 = connected.copy(
            lastBackupAtMs = day1,
            lastBackedUpDataVersionMs = day1 - 1_000L,
        )
        assertFalse(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = backedUpDay1,
                trackCount = 50,
                latestDataChangeMs = day1 + 5_000L,
                nowMs = day1 + 10_000L,
                timeZone = utc,
            ),
        )

        // Next day, DB UNCHANGED since last backup -> false
        assertFalse(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = backedUpDay1,
                trackCount = 50,
                latestDataChangeMs = day1 - 1_000L,
                nowMs = day2,
                timeZone = utc,
            ),
        )

        // Next day, DB CHANGED since last backup -> true
        assertTrue(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = backedUpDay1,
                trackCount = 50,
                latestDataChangeMs = day2 - 60_000L,
                nowMs = day2,
                timeZone = utc,
            ),
        )

        // Next day, already prompted & postponed today -> false
        assertFalse(
            com.example.domain.DriveBackupEngine.shouldRunDailyAutoBackup(
                config = backedUpDay1.copy(lastPromptedDayKey = day2Key),
                trackCount = 50,
                latestDataChangeMs = day2 - 60_000L,
                nowMs = day2,
                timeZone = utc,
            ),
        )
        assertTrue(day1Key != day2Key)
    }

    @Test
    fun `dragRankEloEngine computes exact neighbor midpoint, boundary margins, preserves other Elos, and enforces monotonic order`() {
        val now = 1_785_000_000_000L
        val tracks = listOf(
            sampleTrackElo("s1", "Song 1", tier = 1, elo = 1800.0, rd = 100.0, matches = 10),
            sampleTrackElo("s2", "Song 2", tier = 1, elo = 1740.0, rd = 100.0, matches = 10),
            sampleTrackElo("s3", "Song 3", tier = 1, elo = 1680.0, rd = 100.0, matches = 10),
            sampleTrackElo("s4", "Song 4", tier = 2, elo = 1520.0, rd = 150.0, matches = 3),
        )

        // 1. Drag s4 (index 3) UP between s1 (1800) and s2 (1740) -> lands cleanly at exact midpoint 1770.0
        val moveUp = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tracks,
            fromIndex = 3,
            toIndex = 1,
            nowMs = now,
        )!!
        assertTrue(moveUp.movedUp)
        assertEquals(2, moveUp.logs.size)
        assertTrue(moveUp.logs.all { it.winnerTrackId == "s4" })
        // Only the dragged track is updated when neighbors have distinct Elos
        assertEquals(1, moveUp.updatedTracks.size)
        assertEquals(1770.0, moveUp.movedTrackAfter.elo, 0.001)
        assertTrue(moveUp.movedTrackAfter.elo > 1520.0)
        assertTrue(1800.0 > moveUp.movedTrackAfter.elo && moveUp.movedTrackAfter.elo > 1740.0)
        assertEquals(4, moveUp.movedTrackAfter.matchCount)

        // 2. Drag s1 (index 0) DOWN to bottom (index 3) -> bottomNeighbor - 10.0 = 1510.0
        val moveDownBottom = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tracks,
            fromIndex = 0,
            toIndex = 3,
            nowMs = now,
        )!!
        assertFalse(moveDownBottom.movedUp)
        assertEquals(1510.0, moveDownBottom.movedTrackAfter.elo, 0.001)

        // 3. Drag s4 (index 3) UP to #1 (index 0) -> topNeighbor + 10.0 = 1810.0
        val moveTop = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tracks,
            fromIndex = 3,
            toIndex = 0,
            nowMs = now,
        )!!
        assertEquals(1810.0, moveTop.movedTrackAfter.elo, 0.001)

        // 4. Tied neighbors (e.g., freshly seeded Tier 2 tracks all at 1400.0) never lose Elo when moved up
        val tied = listOf(
            sampleTrackElo("t1", "Tied A", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
            sampleTrackElo("t2", "Tied B", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
            sampleTrackElo("t3", "Tied C", tier = 2, elo = 1400.0, rd = 200.0, matches = 0),
        )
        val tieDrop = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tied,
            fromIndex = 2,
            toIndex = 1,
            nowMs = now,
        )!!
        val tieMap = tieDrop.updatedTracks.associateBy { it.trackId }
        val upperT1 = tieMap["t1"]?.elo ?: 1400.0
        val movedT3 = tieMap["t3"]!!.elo
        val lowerT2 = tieMap["t2"]?.elo ?: 1400.0
        assertTrue(movedT3 >= 1400.0) // moving up must never lose Elo
        assertTrue(upperT1 > movedT3 && movedT3 > lowerT2)

        // 4b. Tight cluster: dragging up 1 slot lands strictly between 1502 and 1501 (1501.5) and gains Elo
        val tight = listOf(
            sampleTrackElo("c1", "Close 1", tier = 1, elo = 1502.0, rd = 150.0, matches = 2),
            sampleTrackElo("c2", "Close 2", tier = 1, elo = 1501.0, rd = 150.0, matches = 2),
            sampleTrackElo("c3", "Close 3", tier = 1, elo = 1500.0, rd = 150.0, matches = 2),
            sampleTrackElo("c4", "Close 4", tier = 1, elo = 1499.0, rd = 150.0, matches = 2),
        )
        val tightUp = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tight,
            fromIndex = 2,
            toIndex = 1,
            nowMs = now,
        )!!
        assertEquals(1501.5, tightUp.movedTrackAfter.elo, 0.001)
        assertTrue(tightUp.movedTrackAfter.elo > 1500.0)

        // 4c. Tight cluster symmetric: dragging down 1 slot lands strictly between 1500 and 1499 (1499.5) and loses Elo
        val tightDown = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tight,
            fromIndex = 1,
            toIndex = 2,
            nowMs = now,
        )!!
        assertEquals(1499.5, tightDown.movedTrackAfter.elo, 0.001)
        assertTrue(tightDown.movedTrackAfter.elo < 1501.0)

        // 5. Long drag caps synthetic comparison logs at MAX_NUDGED_PASSED_TRACKS (15)
        val longList = (0 until 26).map { i ->
            sampleTrackElo("tr_$i", "Track $i", tier = 2, elo = 1800.0 - i * 10.0, rd = 120.0, matches = 5)
        }
        val longDrag = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = longList,
            fromIndex = 25,
            toIndex = 1,
            nowMs = now,
        )!!
        assertEquals(15, longDrag.logs.size)
        assertEquals(1795.0, longDrag.movedTrackAfter.elo, 0.001)
    }

    @Test
    fun `spotify2026DeleteApiPayloadsAndScopeUpgradeChecksMatchSpec`() {
        val moshi = com.squareup.moshi.Moshi.Builder().build()
        val client = SpotifyApiClient(okhttp3.OkHttpClient(), moshi)

        // Playlist delete URL must use 2026 /items endpoint (never /tracks)
        val deleteUrl = client.buildDeletePlaylistItemsUrl("pl_123")
        assertEquals("https://api.spotify.com/v1/playlists/pl_123/items", deleteUrl)

        // Playlist delete JSON body must use {"items":[{"uri":"..."}]} (never "tracks")
        val deleteJson = client.buildDeletePlaylistItemsJson(listOf("spotify:track:abc"))
        assertEquals("""{"items":[{"uri":"spotify:track:abc"}]}""", deleteJson)

        // Liked songs endpoint must use 2026 /me/library?uris=...
        val likedUrl = client.buildLikedSongsLibraryUrl(listOf("spotify:track:abc"))
        assertTrue(likedUrl.startsWith("https://api.spotify.com/v1/me/library?uris="))

        // OAuth PKCE requests all required write scopes
        assertTrue("playlist-modify-public" in com.example.data.auth.SpotifyAuthManager.REQUIRED_SCOPES)
        assertTrue("playlist-modify-private" in com.example.data.auth.SpotifyAuthManager.REQUIRED_SCOPES)
        assertTrue("user-library-modify" in com.example.data.auth.SpotifyAuthManager.REQUIRED_SCOPES)

        // Missing write scopes or runtime 403 triggers needsScopeUpgrade
        val missingWrite = com.example.data.auth.SpotifyAuthState(
            isConnected = true,
            grantedScopes = setOf("playlist-read-private", "user-read-recently-played"),
        )
        assertTrue(missingWrite.needsScopeUpgrade)
        assertTrue("playlist-modify-public" in missingWrite.missingScopes)

        val flagged403 = com.example.data.auth.SpotifyAuthState(
            isConnected = true,
            grantedScopes = com.example.data.auth.SpotifyAuthManager.REQUIRED_SCOPES.toSet(),
            permissionUpgradeRequired = true,
        )
        assertTrue(flagged403.needsScopeUpgrade)
        assertTrue(flagged403.missingScopes.containsAll(com.example.data.auth.SpotifyAuthManager.WRITE_SCOPES))

        // Secondary leaderboard stats toggle defaults to OFF
        assertFalse(com.example.data.store.AppSettings().showSecondaryStats)
    }

    @Test
    fun `pairwiseMatchmaker enforces 15-comparison track cooldown, small-pool fallback, and local least-recently-shown anchors`() {
        // 1. 40-track pool: over 16 consecutive Quick Compare comparisons, NO track may reappear within 15 comparisons
        val largePool = (0 until 40).map { i ->
            sampleTrackElo(
                id = "tr_$i",
                title = "Track $i",
                tier = if (i < 15) 1 else 2,
                elo = 1980.0 - i * 15.0,
                rd = if (i < 15) 120.0 else 200.0,
                matches = if (i < 15) 15 else 0,
            )
        }
        val historyNewestFirst = ArrayDeque<Pair<String, String>>()
        val seenPairs = mutableSetOf<String>()
        val lastSeenStep = mutableMapOf<String, Int>()

        for (step in 0 until 16) {
            val recency = com.example.domain.PairwiseMatchmaker.buildTrackRecencyMapFromHistory(historyNewestFirst)
            val pick = com.example.domain.PairwiseMatchmaker.pickNextQuickCompareFromPool(
                pool = largePool,
                cooldownPairKeys = emptySet(),
                sessionSeenPairKeys = seenPairs,
                slotIndex = step,
                trackRecency = recency,
            )
            assertTrue("Expected non-null matchup at step $step", pick != null)
            val aId = pick!!.trackA.trackId
            val bId = pick.trackB.trackId
            lastSeenStep[aId]?.let { prev ->
                assertTrue(
                    "Track $aId reappeared after only ${step - prev} comparisons (min 15)",
                    step - prev >= com.example.domain.PairwiseMatchmaker.TRACK_COOLDOWN_COMPARISONS,
                )
            }
            lastSeenStep[bId]?.let { prev ->
                assertTrue(
                    "Track $bId reappeared after only ${step - prev} comparisons (min 15)",
                    step - prev >= com.example.domain.PairwiseMatchmaker.TRACK_COOLDOWN_COMPARISONS,
                )
            }
            lastSeenStep[aId] = step
            lastSeenStep[bId] = step
            seenPairs.add(pick.pairKey)
            historyNewestFirst.addFirst(aId to bId)
        }

        // 2. Small 6-track pool: falls back gracefully when all tracks are within cooldown, without repeating immediately prior pair
        val smallPool = (0 until 6).map { i ->
            sampleTrackElo("sm_$i", "Small $i", tier = 2, elo = 1450.0 - i * 10.0, rd = 180.0, matches = 1)
        }
        val smallHistory = ArrayDeque<Pair<String, String>>()
        var prevPairKey: String? = null
        for (step in 0 until 8) {
            val recency = com.example.domain.PairwiseMatchmaker.buildTrackRecencyMapFromHistory(smallHistory)
            val pick = com.example.domain.PairwiseMatchmaker.pickNextQuickCompareFromPool(
                pool = smallPool,
                cooldownPairKeys = emptySet(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = step,
                trackRecency = recency,
            )
            assertTrue("Small pool must always produce a matchup at step $step", pick != null)
            if (prevPairKey != null) {
                assertTrue("Small pool should not repeat exact same pair back-to-back", pick!!.pairKey != prevPairKey)
            }
            prevPairKey = pick!!.pairKey
            smallHistory.addFirst(pick.trackA.trackId to pick.trackB.trackId)
        }

        // 3. Anchor Calibration slot (slotIndex = 9, 19, 29): must NOT lock onto the global #1 track (2000 Elo, 50 matches)
        //    when calibrating mid-range candidates (~1400 Elo), and must choose least-recently-shown anchors within ±200 Elo.
        val globalKing = sampleTrackElo("king", "Global #1", tier = 1, elo = 2000.0, rd = 50.0, matches = 50)
        val localAnchor1 = sampleTrackElo("anch1", "Local Anchor 1", tier = 2, elo = 1460.0, rd = 90.0, matches = 12)
        val localAnchor2 = sampleTrackElo("anch2", "Local Anchor 2", tier = 2, elo = 1430.0, rd = 95.0, matches = 10)
        val localAnchor3 = sampleTrackElo("anch3", "Local Anchor 3", tier = 2, elo = 1380.0, rd = 100.0, matches = 9)
        val candidates = (1..10).map { i ->
            sampleTrackElo("cand_$i", "Candidate $i", tier = 2, elo = 1400.0 + i * 2.0, rd = 200.0, matches = 0)
        }
        val anchorPool = listOf(globalKing, localAnchor1, localAnchor2, localAnchor3) + candidates
        val anchorHistory = ArrayDeque<Pair<String, String>>()
        val pickedAnchorIds = mutableListOf<String>()

        for (slot in listOf(9, 19, 29)) {
            val recency = com.example.domain.PairwiseMatchmaker.buildTrackRecencyMapFromHistory(anchorHistory)
            val pick = com.example.domain.PairwiseMatchmaker.pickNextQuickCompareFromPool(
                pool = anchorPool,
                cooldownPairKeys = emptySet(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = slot,
                trackRecency = recency,
            )
            assertTrue(pick != null)
            assertEquals(com.example.domain.MatchupBucket.ANCHOR_CALIBRATION, pick!!.bucket)
            assertTrue("Global #1 (2000 Elo) must not be picked against a ~1400 Elo candidate", pick.trackB.trackId != "king")
            assertTrue(
                "Anchor must be within ±200 Elo of candidate (was ${pick.eloGap})",
                pick.eloGap <= com.example.domain.PairwiseMatchmaker.ANCHOR_ELO_WINDOW,
            )
            pickedAnchorIds.add(pick.trackB.trackId)
            anchorHistory.addFirst(pick.trackA.trackId to pick.trackB.trackId)
        }
        // All 3 anchor slots should rotate across the 3 distinct local anchors instead of repeating one!
        assertEquals(3, pickedAnchorIds.toSet().size)
    }

    @Test
    fun `binarySearchRankEngine narrows ±250 Elo bracket in 4-6 comparisons, logs comparisons, reduces RD, and computes exact midpoint Elo`() {
        // 40 tracks spanning 2000 down to 1220 (step = 20 Elo each)
        val allTracks = (0 until 40).map { i ->
            sampleTrackElo(
                id = "s_$i",
                title = "Song $i",
                tier = if (i < 20) 1 else 2,
                elo = 2000.0 - i * 20.0,
                rd = 200.0,
                matches = 2,
            )
        }
        // Target is s_20 (1600 Elo, index 20 -> rank #21). True preference is 1670 Elo (between s_16=1680 and s_17=1660)
        val target = allTracks[20]
        var session = com.example.domain.BinarySearchRankEngine.startSession(
            target = target,
            allTracks = allTracks,
            initialWindowElo = 250.0,
        )!!
        assertEquals(21, session.initialGlobalRank)
        assertFalse(session.isComplete)
        // Initial bracket covers ±250 Elo around 1600 (1350..1850) -> indices ~8..31
        assertTrue(session.lowPos > 0)
        assertTrue(session.highPos < session.sortedOthers.size)

        val trueRating = 1670.0
        var guard = 0
        while (!session.isComplete && guard < 20) {
            val bench = session.currentChallenger!!
            val vote = if (trueRating > bench.elo) {
                com.example.domain.BinarySearchVote.PREFER_TARGET
            } else {
                com.example.domain.BinarySearchVote.PREFER_CHALLENGER
            }
            session = com.example.domain.BinarySearchRankEngine.applyVote(session, vote)
            guard++
        }

        assertTrue("Expected binary search to finish", session.isComplete)
        assertTrue("Expected ~4-6 comparisons, got ${session.steps.size}", session.steps.size in 4..7)

        val result = com.example.domain.BinarySearchRankEngine.finalizePlacement(session, nowMs = 1_790_000_000_000L)
        // Must land strictly between s_16 (1680) and s_17 (1660) -> exact midpoint 1670.0!
        assertEquals(1670.0, result.targetAfter.elo, 0.001)
        assertEquals(18, result.newRank) // 17 tracks above (indices 0..16), target becomes index 17 -> rank #18
        assertEquals(session.steps.size, result.logs.size)
        assertEquals(target.matchCount + session.steps.size, result.targetAfter.matchCount)
        assertTrue("RD must contract after binary search", result.targetAfter.ratingDeviation < target.ratingDeviation)
        assertTrue(result.logs.all { it.winnerTrackId == target.trackId || it.loserTrackId == target.trackId })
    }

    @Test
    fun `binarySearchRankEngine gallops upward to #1, gallops downward to last place, handles ties, and separates flat tied neighbors`() {
        val allTracks = (0 until 30).map { i ->
            sampleTrackElo(
                id = "g_$i",
                title = "Song $i",
                tier = 1,
                elo = 1980.0 - i * 20.0, // 1980 down to 1400
                rd = 180.0,
                matches = 1,
            )
        }

        // 1. Galloping UP: start at g_25 (1480 Elo), beat every challenger -> expands out of ±250 bracket all the way to #1!
        var upSession = com.example.domain.BinarySearchRankEngine.startSession(
            target = allTracks[25],
            allTracks = allTracks,
            initialWindowElo = 250.0,
        )!!
        var steps = 0
        while (!upSession.isComplete && steps < 25) {
            upSession = com.example.domain.BinarySearchRankEngine.applyVote(
                upSession,
                com.example.domain.BinarySearchVote.PREFER_TARGET,
            )
            steps++
        }
        assertTrue(upSession.isComplete)
        val upResult = com.example.domain.BinarySearchRankEngine.finalizePlacement(upSession, nowMs = 1000L)
        assertEquals(1, upResult.newRank)
        assertEquals(1990.0, upResult.targetAfter.elo, 0.001) // topNeighbor (1980) + 10.0

        // 2. Galloping DOWN: start at g_3 (1920 Elo), lose to every challenger -> expands downward to #30!
        var downSession = com.example.domain.BinarySearchRankEngine.startSession(
            target = allTracks[3],
            allTracks = allTracks,
            initialWindowElo = 250.0,
        )!!
        steps = 0
        while (!downSession.isComplete && steps < 25) {
            downSession = com.example.domain.BinarySearchRankEngine.applyVote(
                downSession,
                com.example.domain.BinarySearchVote.PREFER_CHALLENGER,
            )
            steps++
        }
        assertTrue(downSession.isComplete)
        val downResult = com.example.domain.BinarySearchRankEngine.finalizePlacement(downSession, nowMs = 1000L)
        assertEquals(30, downResult.newRank)
        assertEquals(1390.0, downResult.targetAfter.elo, 0.001) // bottomNeighbor (1400) - 10.0

        // 3. Tie immediately places adjacent and records isTie = true
        val tieStart = com.example.domain.BinarySearchRankEngine.startSession(
            target = allTracks[15],
            allTracks = allTracks,
            initialWindowElo = 250.0,
        )!!
        val tieChallenger = tieStart.currentChallenger!!
        val tieEnd = com.example.domain.BinarySearchRankEngine.applyVote(
            tieStart,
            com.example.domain.BinarySearchVote.TIE,
        )
        assertTrue(tieEnd.isComplete)
        val tieResult = com.example.domain.BinarySearchRankEngine.finalizePlacement(tieEnd, nowMs = 1000L)
        assertEquals(1, tieResult.logs.size)
        assertTrue(tieResult.logs.first().isTie)
        assertTrue(tieResult.targetAfter.elo < tieChallenger.elo)

        // 4. Flat tied tier (all tracks at 1400.0): finalization guarantees strict monotonic order around placed target
        val flatTracks = (0 until 8).map { i ->
            sampleTrackElo("flat_$i", "Flat $i", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        }
        var flatSession = com.example.domain.BinarySearchRankEngine.startSession(
            target = flatTracks[4],
            allTracks = flatTracks,
            initialWindowElo = 250.0,
        )!!
        var flip = true
        while (!flatSession.isComplete) {
            flatSession = com.example.domain.BinarySearchRankEngine.applyVote(
                flatSession,
                if (flip) com.example.domain.BinarySearchVote.PREFER_TARGET else com.example.domain.BinarySearchVote.PREFER_CHALLENGER,
            )
            flip = !flip
        }
        val flatResult = com.example.domain.BinarySearchRankEngine.finalizePlacement(flatSession, nowMs = 1000L)
        val updatedById = flatResult.updatedTracks.associateBy { it.trackId }
        val finalPos = flatResult.newRank - 1
        val upperNeighbor = flatSession.sortedOthers.getOrNull(finalPos - 1)
        val lowerNeighbor = flatSession.sortedOthers.getOrNull(finalPos)
        if (upperNeighbor != null) {
            val upperElo = updatedById[upperNeighbor.trackId]?.elo ?: upperNeighbor.elo
            assertTrue("Upper neighbor ($upperElo) must stay > target (${flatResult.targetAfter.elo})", upperElo > flatResult.targetAfter.elo)
        }
        if (lowerNeighbor != null) {
            val lowerElo = updatedById[lowerNeighbor.trackId]?.elo ?: lowerNeighbor.elo
            assertTrue("Target (${flatResult.targetAfter.elo}) must stay > lower neighbor ($lowerElo)", flatResult.targetAfter.elo > lowerElo)
        }

        // Skipping swaps to a nearby benchmark inside the same bracket without logging a step or moving bounds
        val skipStart = com.example.domain.BinarySearchRankEngine.startSession(
            target = flatTracks[4],
            allTracks = flatTracks,
            initialWindowElo = 250.0,
        )!!
        val originalMidIdx = skipStart.currentMidIndex!!
        val originalChallengerId = skipStart.currentChallenger!!.trackId
        assertTrue(skipStart.canSkipChallenger)
        val afterSkip = com.example.domain.BinarySearchRankEngine.skipCurrentChallenger(skipStart)
        assertEquals(skipStart.lowPos, afterSkip.lowPos)
        assertEquals(skipStart.highPos, afterSkip.highPos)
        assertEquals(0, afterSkip.steps.size)
        assertTrue(afterSkip.currentMidIndex!! != originalMidIdx)
        assertTrue(afterSkip.currentChallenger!!.trackId != originalChallengerId)
        assertTrue(afterSkip.currentMidIndex!! in afterSkip.lowPos until afterSkip.highPos)

        // Voting on the alternate benchmark still narrows validly using the alternate index
        val altIdx = afterSkip.currentMidIndex!!
        val afterVoteOnAlt = com.example.domain.BinarySearchRankEngine.applyVote(
            afterSkip,
            com.example.domain.BinarySearchVote.PREFER_TARGET,
        )
        assertEquals(altIdx, afterVoteOnAlt.highPos)
        assertEquals(1, afterVoteOnAlt.steps.size)
        assertEquals(afterSkip.currentChallenger!!.trackId, afterVoteOnAlt.steps.first().opponent.trackId)
    }

    @Test
    fun `favoriteEntitySyncEngine groups tracks by Album and Artist Elo contiguously even on tied Elos and unranked tracks`() {
        // Interleaved playlist:
        // 0: Album B track 1 (Tied 1600 Elo)
        // 1: Album C track 1 (Tied 1600 Elo)
        // 2: Album A track 1 (Top 1800 Elo)
        // 3: Album B track 2 (Tied 1600 Elo)
        // 4: Unranked Album Z track 1
        // 5: Album C track 2 (Tied 1600 Elo)
        // 6: Album A track 2 (Top 1800 Elo)
        val tracks = listOf(
            NormalizedTrack(id = "t0", name = "B1", artists = "Artist B", albumName = "Album B", albumArtist = "Artist B", uri = "spotify:track:t0"),
            NormalizedTrack(id = "t1", name = "C1", artists = "Artist C", albumName = "Album C", albumArtist = "Artist C", uri = "spotify:track:t1"),
            NormalizedTrack(id = "t2", name = "A1", artists = "Artist A", albumName = "Album A", albumArtist = "Artist A", uri = "spotify:track:t2"),
            NormalizedTrack(id = "t3", name = "B2", artists = "Artist B", albumName = "Album B", albumArtist = "Artist B", uri = "spotify:track:t3"),
            NormalizedTrack(id = "t4", name = "Z1", artists = "Artist Z", albumName = "Album Z", albumArtist = "Artist Z", uri = "spotify:track:t4"),
            NormalizedTrack(id = "t5", name = "C2", artists = "Artist C", albumName = "Album C", albumArtist = "Artist C", uri = "spotify:track:t5"),
            NormalizedTrack(id = "t6", name = "A2", artists = "Artist A", albumName = "Album A (Deluxe Edition)", albumArtist = "Artist A", uri = "spotify:track:t6"),
        )
        val items = tracks.mapIndexed { idx, t ->
            com.example.domain.IndexedPlaylistItem(idx, t.id, t.uri, t.albumName, t.artists, false)
        }
        val entities = listOf(
            com.example.data.db.FavoriteEntityElo(
                entityKey = com.example.domain.FavoriteEntityNormalizer.canonicalAlbumKey("Artist A", "Album A"),
                entityType = com.example.data.db.FavoriteEntityType.ALBUM.dbValue,
                displayName = "Album A",
                subtitle = "Artist A",
                elo = 1800.0,
                baseElo = 1800.0,
                inPlaylist = true,
                representativeTrackId = "t2",
                updatedAt = 0L,
            ),
            com.example.data.db.FavoriteEntityElo(
                entityKey = com.example.domain.FavoriteEntityNormalizer.canonicalAlbumKey("Artist B", "Album B"),
                entityType = com.example.data.db.FavoriteEntityType.ALBUM.dbValue,
                displayName = "Album B",
                subtitle = "Artist B",
                elo = 1600.0,
                baseElo = 1600.0,
                inPlaylist = true,
                representativeTrackId = "t0",
                updatedAt = 0L,
            ),
            com.example.data.db.FavoriteEntityElo(
                entityKey = com.example.domain.FavoriteEntityNormalizer.canonicalAlbumKey("Artist C", "Album C"),
                entityType = com.example.data.db.FavoriteEntityType.ALBUM.dbValue,
                displayName = "Album C",
                subtitle = "Artist C",
                elo = 1600.0, // Tied with Album B!
                baseElo = 1600.0,
                inPlaylist = true,
                representativeTrackId = "t1",
                updatedAt = 0L,
            ),
        )

        val grouped = com.example.domain.FavoriteEntitySyncEngine.computeGroupedTargetOrder(
            currentTracks = tracks,
            currentItems = items,
            entityType = com.example.data.db.FavoriteEntityType.ALBUM,
            entities = entities,
        )

        // Expected order: [A1, A2] (1800), [B1, B2] (1600, seen first at 0), [C1, C2] (1600, seen at 1), [Z1] (unranked)
        assertEquals(
            listOf("t2", "t6", "t0", "t3", "t1", "t5", "t4"),
            grouped.targetOrder.map { it.trackId },
        )

        // Simulating the planned minimal LIS moves produces the exact grouped target order
        val (_, moves) = com.example.domain.Tier1ReorderEngine.planMinimalMoves(items, grouped.targetOrder)
        val simulated = com.example.domain.Tier1ReorderEngine.simulateMoves(items, moves)
        assertEquals(grouped.targetOrder.map { it.trackId }, simulated.map { it.trackId })
    }

    @Test
    fun `playlistAuditor resolves Missing demote target tiers and cached-snapshot fallbacks cleanly`() {
        val dummyTrack = NormalizedTrack(id = "trk_1", name = "2ba Master", artists = "Artist", uri = "spotify:track:trk_1")
        val config3Tier = com.example.data.store.PlaylistConfig(
            tier1Id = "p_t1",
            tier2Id = "p_t2",
            tier3Id = "p_t3",
            tier4Id = "",
            cumulative12Id = "p_c12",
            cumulative13Id = "p_c13",
        )
        val config4Tier = config3Tier.copy(tier4Id = "p_t4")
        val manifest = listOf(
            com.example.domain.PlaylistManifestEntry("tier2", "Tier 2", "Tier 2 (Great)", "", "p_t2", 10, 1, com.example.domain.PlaylistFetchStatus.COMPLETED_CACHED),
            com.example.domain.PlaylistManifestEntry("tier3", "Tier 3", "Tier 3 (Good)", "", "p_t3", 10, 1, com.example.domain.PlaylistFetchStatus.COMPLETED_CACHED),
            com.example.domain.PlaylistManifestEntry("tier4", "Tier 4", "Tier 4 (Bench)", "", "p_t4", 10, 1, com.example.domain.PlaylistFetchStatus.COMPLETED_CACHED),
        )

        // 1. Legacy cached snapshot missing from Cum 1-2 (demoteTargetTier = null, sourceTierOptions empty) -> falls back to Tier 3!
        val legacyCum12 = com.example.domain.MissingTrackDiscrepancy(
            id = "missing:cum12:trk_1",
            track = dummyTrack,
            sourceTiers = listOf("Tier 2 (Great)"),
            targetRoleKey = com.example.domain.PlaylistRole.CUMULATIVE_12.key,
            targetLabel = "Cumulative 1-2",
            targetPlaylistId = "p_c12",
            sourceTierOptions = emptyList(),
            demoteTargetTier = null,
        )
        val resolvedSources12 = com.example.domain.PlaylistAuditor.resolveSourceTierOptions(legacyCum12, manifest, config3Tier, activeTierCount = 3)
        assertEquals(listOf("tier2"), resolvedSources12.map { it.key })
        val demote12 = com.example.domain.PlaylistAuditor.resolveDemoteTargetTier(legacyCum12, manifest, config3Tier, activeTierCount = 3, resolvedSources = resolvedSources12)
        assertEquals("tier3", demote12?.key)
        assertEquals("Tier 3 (Good)", demote12?.label)

        // 2. Missing from Cum 1-3 in 4-tier setup -> resolves demote target to Tier 4!
        val cum13Item = com.example.domain.MissingTrackDiscrepancy(
            id = "missing:cum13:trk_1",
            track = dummyTrack,
            sourceTiers = listOf("Tier 3 (Good)"),
            targetRoleKey = com.example.domain.PlaylistRole.CUMULATIVE_13.key,
            targetLabel = "Cumulative 1-3",
            targetPlaylistId = "p_c13",
            sourceTierOptions = listOf(com.example.domain.TierOption("tier3", "Tier 3 (Good)", "p_t3")),
            demoteTargetTier = null,
        )
        val demote13WithTier4 = com.example.domain.PlaylistAuditor.resolveDemoteTargetTier(cum13Item, manifest, config4Tier, activeTierCount = 4)
        assertEquals("tier4", demote13WithTier4?.key)
        assertEquals("Tier 4 (Bench)", demote13WithTier4?.label)

        // 3. Missing from Cum 1-3 in 3-tier setup (no Tier 4) -> returns null so UI shows "Remove from Tier 3"
        val demote13WithoutTier4 = com.example.domain.PlaylistAuditor.resolveDemoteTargetTier(cum13Item, manifest, config3Tier, activeTierCount = 3)
        assertEquals(null, demote13WithoutTier4)
    }

    @Test
    fun `session burst keeps 6-comparison minimum for short sessions and scales to at least 1 comparison per track covering all tracks`() {
        // Minimum floor of 6 for short sessions, 1:1 scaling for larger sessions up to cap
        assertEquals(6, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(1))
        assertEquals(6, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(3))
        assertEquals(6, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(6))
        assertEquals(14, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(14))
        assertEquals(35, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(80))

        // Build a 14-track listening session (including a high-Elo outlier at 2350) + 25 library anchors
        val sessionTracks = (0 until 13).map { i ->
            sampleTrackElo("sess_$i", "Session $i", tier = 2, elo = 1400.0 + i * 25.0, rd = 200.0, matches = 0)
        } + sampleTrackElo("sess_outlier", "Outlier", tier = 1, elo = 2350.0, rd = 120.0, matches = 0)

        val libraryAnchors = (0 until 25).map { i ->
            sampleTrackElo("lib_$i", "Library $i", tier = 2, elo = 1350.0 + i * 22.0, rd = 100.0, matches = 8)
        }
        val allTracks = sessionTracks + libraryAnchors

        val target = com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(sessionTracks.size)
        val burst = com.example.domain.PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = sessionTracks,
            allTracks = allTracks,
            targetCount = target,
            maxCount = target,
        )

        assertEquals(14, burst.size)
        assertEquals(14, burst.map { it.pairKey }.toSet().size)

        // Every single distinct session track — including the Elo outlier — must appear at least once
        val coveredIds = burst.flatMap { listOf(it.trackA.trackId, it.trackB.trackId) }.toSet()
        for (track in sessionTracks) {
            assertTrue("Expected session track ${track.trackId} to appear in burst", track.trackId in coveredIds)
        }
    }

    @Test
    fun `background sync cadence options normalize and format cleanly for 30m, 1h, 6h, 1d, and Off`() {
        assertEquals(listOf(30, 60, 360, 1440, 0), com.example.data.store.AppSettings.BACKGROUND_SYNC_OPTIONS.map { it.first })

        assertEquals(0, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(0))
        assertEquals(0, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(-10))
        assertEquals(30, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(15)) // legacy 15m -> 30m
        assertEquals(30, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(30))
        assertEquals(30, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(45)) // legacy 45m -> 30m
        assertEquals(60, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(60))
        assertEquals(360, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(360))
        assertEquals(1440, com.example.data.store.AppSettings.normalizeBackgroundSyncMinutes(1440))

        assertEquals("Off", com.example.data.store.AppSettings.formatSyncInterval(0))
        assertEquals("30m", com.example.data.store.AppSettings.formatSyncInterval(30))
        assertEquals("1h", com.example.data.store.AppSettings.formatSyncInterval(60))
        assertEquals("6h", com.example.data.store.AppSettings.formatSyncInterval(360))
        assertEquals("1d", com.example.data.store.AppSettings.formatSyncInterval(1440))
    }

    @Test
    fun `modifier rules stay sorted descending by Elo delta with alphabetical tie-breaker`() {
        val unsorted = listOf(
            com.example.data.store.EloModifierRule("r1", "Demote?", "p1", -75.0),
            com.example.data.store.EloModifierRule("r2", "Zebra Boost", "p2", 40.0),
            com.example.data.store.EloModifierRule("r3", "Mega Boost", "p3", 120.0),
            com.example.data.store.EloModifierRule("r4", "Alpha Boost", "p4", 40.0),
            com.example.data.store.EloModifierRule("r5", "Severe Penalty", "p5", -150.0),
        )
        val sorted = com.example.data.store.EloModifierRule.sortByEloDelta(unsorted)
        assertEquals(
            listOf("Mega Boost", "Alpha Boost", "Zebra Boost", "Demote?", "Severe Penalty"),
            sorted.map { it.name },
        )
    }

    @Test
    fun `computeSingleModifierUpdates updates only matching seeded tracks, respects excludeTier1, and preserves history`() {
        val existing = listOf(
            sampleTrackElo("t1", "Tier 1 Song", tier = 1, elo = 1850.0, rd = 110.0, matches = 6).copy(playCount = 12),
            sampleTrackElo("t2", "Tier 2 Song", tier = 2, elo = 1420.0, rd = 175.0, matches = 4).copy(playCount = 7, modifierDelta = 25.0),
            sampleTrackElo("t3", "Untouched Song", tier = 3, elo = 1200.0, rd = 200.0, matches = 1),
        )
        val playlistTracks = listOf(
            com.example.data.api.NormalizedTrack(id = "t1", uri = "spotify:track:t1", name = "Tier 1 Song", artists = "Artist", isLocal = false),
            com.example.data.api.NormalizedTrack(id = "t2_relinked", uri = "spotify:track:t2_relinked", name = "Tier 2 Song", artists = "Artist", isLocal = false, linkedFromId = "t2"),
            com.example.data.api.NormalizedTrack(id = "t2", uri = "spotify:track:t2", name = "Tier 2 Song", artists = "Artist", isLocal = false), // duplicate in playlist -> applied once
            com.example.data.api.NormalizedTrack(id = "t_missing", uri = "spotify:track:t_missing", name = "Not In DB", artists = "Artist", isLocal = false),
        )
        val rule = com.example.data.store.EloModifierRule(
            id = "custom_boost",
            name = "Replay Boost",
            playlistId = "pl_boost",
            eloDelta = 60.0,
            excludeTier1 = true,
        )

        val result = com.example.domain.EloSeedingEngine.computeSingleModifierUpdates(
            rule = rule,
            playlistTracks = playlistTracks,
            existingTracks = existing,
            nowMs = 9999L,
        )

        assertEquals(1, result.updatedTracks.size)
        assertEquals(1, result.skippedTier1Count)
        assertEquals(1, result.notInDatabaseCount)

        val updatedT2 = result.updatedTracks.single()
        assertEquals("t2", updatedT2.trackId)
        assertEquals(1480.0, updatedT2.elo, 0.001)
        assertEquals(85.0, updatedT2.modifierDelta, 0.001)
        assertEquals(4, updatedT2.matchCount)
        assertEquals(175.0, updatedT2.ratingDeviation, 0.001)
        assertEquals(7, updatedT2.playCount)
        assertEquals(9999L, updatedT2.updatedAt)
    }

    @Test
    fun `eloMath scales Tier 1 and cross-tier upsets significantly above equal matchups and decays upset boost with matchCount`() {
        val now = 1_700_000_000_000L

        // 1. Within Tier 1 (0 matches, calibrated RD=80 -> K=18):
        //    - Equal Elo -> winner +9, loser softened by 0.40x uncalibrated reliability (-3.6)
        val t1EqA = sampleTrackElo("t1_eq_a", "T1 Eq A", tier = 1, elo = 1750.0, rd = 80.0, matches = 0)
        val t1EqB = sampleTrackElo("t1_eq_b", "T1 Eq B", tier = 1, elo = 1750.0, rd = 80.0, matches = 0)
        val t1EqRes = com.example.domain.EloMath.evaluateMatchup(t1EqA, t1EqB, com.example.domain.ComparisonOutcome.WINNER_A, null, now)
        assertEquals(9.0, t1EqRes.deltaA, 0.05)
        assertEquals(-3.6, t1EqRes.deltaB, 0.05)

        //    - 200 Elo gap upset within Tier 1 (both 0 matches) -> winner still climbs ~+39,
        //      loser is softened (~-5.5) against unproven 0-match winner (no upset stack)
        val t1Low = sampleTrackElo("t1_low", "T1 Low", tier = 1, elo = 1650.0, rd = 80.0, matches = 0)
        val t1High = sampleTrackElo("t1_high", "T1 High", tier = 1, elo = 1850.0, rd = 80.0, matches = 0)
        val t1Upset200 = com.example.domain.EloMath.evaluateMatchup(t1Low, t1High, com.example.domain.ComparisonOutcome.WINNER_A, null, now)
        assertTrue("Expected Tier 1 200-gap upset winner around +39, got ${t1Upset200.deltaA}", t1Upset200.deltaA in 37.0..42.0)
        assertTrue("Expected Tier 1 early loser dampened around -5.5, got ${t1Upset200.deltaB}", t1Upset200.deltaB in -7.0..-4.0)

        // 2. Tiers 2-4 (0 matches, RD=200, K=28): equal Elo winner stays +14, 200-Elo upset climbs (~+60.6),
        //    while a battle-tested Tier 1 favorite (15 matches, RD=55 -> K=12) losing to an uncalibrated 0-match track
        //    is further softened (~-3.6) until the challenger proves itself.
        val eqA = sampleTrackElo("eq_a", "Eq A", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        val eqB = sampleTrackElo("eq_b", "Eq B", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        val eqRes = com.example.domain.EloMath.evaluateMatchup(eqA, eqB, com.example.domain.ComparisonOutcome.WINNER_A, null, now)
        assertEquals(14.0, eqRes.deltaA, 0.05)

        val tier2Underdog = sampleTrackElo("u200", "Underdog 200", tier = 2, elo = 1400.0, rd = 200.0, matches = 0)
        val veteranTier1 = sampleTrackElo("vet1600", "Veteran T1", tier = 1, elo = 1600.0, rd = 55.0, matches = 15)
        val crossUpset = com.example.domain.EloMath.evaluateMatchup(
            tier2Underdog, veteranTier1, com.example.domain.ComparisonOutcome.WINNER_A, null, now,
        )
        assertTrue("Expected unranked Tier 2 200-gap upset ~+60.6, got ${crossUpset.deltaA}", crossUpset.deltaA in 58.0..63.0)
        assertTrue("Expected veteran 15-match Tier 1 loser vs 0-match track ~-3.6, got ${crossUpset.deltaB}", crossUpset.deltaB in -4.5..-2.8)

        // 3. 300 Elo gap upset jumps even more than 200 Elo gap
        val tier3Underdog = sampleTrackElo("u300", "Underdog 300", tier = 3, elo = 1200.0, rd = 200.0, matches = 0)
        val opp1500 = sampleTrackElo("o1500", "Opp 1500", tier = 2, elo = 1500.0, rd = 200.0, matches = 0)
        val upset300 = com.example.domain.EloMath.evaluateMatchup(
            tier3Underdog, opp1500, com.example.domain.ComparisonOutcome.WINNER_A, null, now,
        )
        assertTrue("Expected 300-gap upset > 200-gap upset", upset300.deltaA > crossUpset.deltaA)

        // 4. Favorite wins by 200 Elo: no upset multiplier, stays small (~+4.3 for Tier 1 K=18)
        val favWin = com.example.domain.EloMath.evaluateMatchup(
            t1High, t1Low, com.example.domain.ComparisonOutcome.WINNER_A, null, now,
        )
        assertTrue("Expected favorite win to stay tiny (< 6 Elo), got ${favWin.deltaA}", favWin.deltaA in 3.0..6.0)

        // 5. Upset multiplier decays smoothly as matchCount increases, reaching 1.0x at 15+ matches
        val m0 = com.example.domain.EloMath.upsetMultiplierFor(200.0, matchCount = 0)
        val m5 = com.example.domain.EloMath.upsetMultiplierFor(200.0, matchCount = 5)
        val m10 = com.example.domain.EloMath.upsetMultiplierFor(200.0, matchCount = 10)
        val m15 = com.example.domain.EloMath.upsetMultiplierFor(200.0, matchCount = 15)
        assertTrue("Expected monotonic decay: $m0 > $m5 > $m10 > $m15", m0 > m5 && m5 > m10 && m10 > m15)
        assertEquals(1.0, m15, 0.001)
    }

    @Test
    fun `playCountDisplayCapsAtTenPlusWhileEffectiveScoreStaysUncapped`() {
        assertEquals("0", com.example.domain.formatCappedPlayCount(-2))
        assertEquals("0", com.example.domain.formatCappedPlayCount(0))
        assertEquals("1", com.example.domain.formatCappedPlayCount(1))
        assertEquals("9", com.example.domain.formatCappedPlayCount(9))
        assertEquals("10+", com.example.domain.formatCappedPlayCount(10))
        assertEquals("10+", com.example.domain.formatCappedPlayCount(42))

        assertEquals("0 plays", com.example.domain.formatCappedPlaysLabel(0))
        assertEquals("1 play", com.example.domain.formatCappedPlaysLabel(1))
        assertEquals("9 plays", com.example.domain.formatCappedPlaysLabel(9))
        assertEquals("10+ plays", com.example.domain.formatCappedPlaysLabel(10))
        assertEquals("10+ plays", com.example.domain.formatCappedPlaysLabel(25))

        assertEquals("1 recent play", com.example.domain.formatCappedPlaysLabel(1, recent = true))
        assertEquals("10+ recent plays", com.example.domain.formatCappedPlaysLabel(10, recent = true))
        assertEquals("10+ recent plays", com.example.domain.formatCappedPlaysLabel(30, recent = true))

        // Underlying Effective Score math MUST stay uncapped past 10 plays
        val tuning = com.example.data.store.Phase3TuningConfig()
        val at10 = com.example.domain.EffectiveScoreEngine.compute(pureElo = 1500.0, recentPlays = 10, tuning = tuning)
        val at25 = com.example.domain.EffectiveScoreEngine.compute(pureElo = 1500.0, recentPlays = 25, tuning = tuning)
        assertEquals(10, at10.recentPlays)
        assertEquals(25, at25.recentPlays)
        assertTrue(
            "Expected Effective Score at 25 plays (${at25.effectiveScore}) > at 10 plays (${at10.effectiveScore})",
            at25.effectiveScore > at10.effectiveScore,
        )
    }

    @Test
    fun `librarySyncEnginePreservesEloHandlesRelinksAppliesModifiersAndGuardsPartialFetch`() {
        val now = 1_700_000_000_000L

        val existingKept = sampleTrackElo("tr_keep", "Keep Song", tier = 1, elo = 1880.0, rd = 85.0, matches = 12).copy(playCount = 9)
        val existingMoved = sampleTrackElo("tr_move", "Moved Song", tier = 3, elo = 1365.0, rd = 110.0, matches = 7).copy(playCount = 5)
        val existingRelinked = sampleTrackElo("tr_old_id", "Relinked Song", tier = 2, elo = 1490.0, rd = 95.0, matches = 9).copy(playCount = 4)
        val existingRemovedHigh = sampleTrackElo("tr_rem_hi", "Removed High", tier = 1, elo = 1790.0, rd = 75.0, matches = 18)
        val existingRemovedLow = sampleTrackElo("tr_rem_lo", "Removed Low", tier = 4, elo = 980.0, rd = 190.0, matches = 1)

        val existing = listOf(existingKept, existingMoved, existingRelinked, existingRemovedLow, existingRemovedHigh)

        fun norm(id: String, name: String, linkedFrom: String? = null) = com.example.data.api.NormalizedTrack(
            id = id,
            uri = "spotify:track:$id",
            name = name,
            artists = "Test Artist",
            linkedFromId = linkedFrom,
        )

        val tier1 = listOf(norm("tr_keep", "Keep Song"), norm("tr_new_t1", "Brand New T1"))
        val tier2 = listOf(
            norm("tr_move", "Moved Song"),
            norm("tr_new_relink_id", "Relinked Song", linkedFrom = "tr_old_id"),
            norm("tr_new_t2", "Brand New T2"),
        )
        val modifierRule = com.example.data.store.EloModifierRule(
            id = "mod_boost",
            name = "Replay Favs",
            playlistId = "pl_mod",
            eloDelta = 50.0,
            excludeTier1 = true,
        )

        val diff = com.example.domain.LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to tier1, 2 to tier2),
            existingTracks = existing,
            modifierTracksByRule = listOf(modifierRule to listOf(norm("tr_new_t1", "Brand New T1"), norm("tr_new_t2", "Brand New T2"))),
            nowMs = now,
        )

        // 1. Relinked song must NOT appear as removed or added; its Elo/RD/matches/playCount stay intact & ID migrates cleanly
        assertEquals(2, diff.addedTracks.size)
        assertEquals(setOf("tr_new_t1", "tr_new_t2"), diff.addedTracks.map { it.baseEntity.trackId }.toSet())
        assertEquals(2, diff.removedTracks.size)
        assertEquals(listOf("tr_rem_hi", "tr_rem_lo"), diff.removedTracks.map { it.trackId }) // sorted by Elo DESC
        assertEquals("tr_new_relink_id", diff.trackIdMigrations["tr_old_id"])
        assertTrue(diff.metadataUpdatedTracks.any { it.trackId == "tr_new_relink_id" && it.elo == 1490.0 && it.matchCount == 9 && it.playCount == 4 })

        // 2. External tier move 3 -> 2 clamps Elo up to Tier 2 floor (1400) & bumps RD to 150 while preserving matchCount & playCount
        assertEquals(1, diff.tierChangedTracks.size)
        val moved = diff.tierChangedTracks.single()
        assertEquals(3, moved.oldTier)
        assertEquals(2, moved.newTier)
        assertTrue(moved.isPromotion)
        assertTrue(moved.eloAdjusted)
        assertTrue(moved.rdBumped)
        assertEquals(1400.0, moved.updated.elo, 0.001)
        assertEquals(com.example.domain.LibrarySyncEngine.TIER_MOVE_CLAMP_MIN_RD, moved.updated.ratingDeviation, 0.001)
        assertEquals(7, moved.updated.matchCount)
        assertEquals(5, moved.updated.playCount)

        // 3. New songs get tier baseline + modifier delta (respecting excludeTier1)
        val addedT1 = diff.addedTracks.first { it.baseEntity.trackId == "tr_new_t1" }
        assertEquals(0.0, addedT1.modifierDelta, 0.001)
        assertEquals(1600.0, addedT1.resolveEntity(applyModifiers = true).elo, 0.001) // bottom of 2-track Tier 1

        val addedT2 = diff.addedTracks.first { it.baseEntity.trackId == "tr_new_t2" }
        assertEquals(50.0, addedT2.modifierDelta, 0.001)
        assertEquals(1400.0, addedT2.resolveEntity(applyModifiers = false).elo, 0.001)
        assertEquals(1450.0, addedT2.resolveEntity(applyModifiers = true).elo, 0.001)

        // 4. Partial-fetch guard blocks ALL removals when any tier playlist failed to fetch
        val partialDiff = com.example.domain.LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to tier1),
            existingTracks = existing,
            removalsBlockedReason = "Tier 2 failed to fetch",
            nowMs = now,
        )
        assertTrue("Removals must be empty when removalsBlockedReason is set", partialDiff.removedTracks.isEmpty())
        assertEquals("Tier 2 failed to fetch", partialDiff.removalsBlockedReason)
    }

    @Test
    fun `librarySyncTierMoveClampsEloAndBumpsRdOnlyWhenOutOfRange`() {
        val defaults = com.example.data.store.Phase3TuningConfig() // T1=1600, T2=1400, T3=1200

        // Promotion up below floor -> raises to floor & bumps low RD to 150
        val promoLow = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1420.0,
            currentRd = 80.0,
            oldTier = 2,
            newTier = 1,
            phase3Config = defaults,
        )
        assertEquals(1600.0, promoLow.newElo, 0.001)
        assertEquals(150.0, promoLow.newRatingDeviation, 0.001)
        assertTrue(promoLow.eloAdjusted)
        assertTrue(promoLow.rdBumped)

        // Promotion up already above floor -> never lowers Elo, keeps RD unchanged
        val promoHigh = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1715.0,
            currentRd = 80.0,
            oldTier = 2,
            newTier = 1,
            phase3Config = defaults,
        )
        assertEquals(1715.0, promoHigh.newElo, 0.001)
        assertEquals(80.0, promoHigh.newRatingDeviation, 0.001)
        assertFalse(promoHigh.eloAdjusted)
        assertFalse(promoHigh.rdBumped)

        // Promotion up with high RD (> 150) -> clamps Elo, never lowers RD
        val promoHighRd = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1100.0,
            currentRd = 200.0,
            oldTier = 4,
            newTier = 3,
            phase3Config = defaults,
        )
        assertEquals(1200.0, promoHighRd.newElo, 0.001)
        assertEquals(200.0, promoHighRd.newRatingDeviation, 0.001)
        assertTrue(promoHighRd.eloAdjusted)
        assertFalse(promoHighRd.rdBumped)

        // Demotion down above ceiling -> lowers to ceiling & bumps low RD to 150
        val demoHigh = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1780.0,
            currentRd = 70.0,
            oldTier = 1,
            newTier = 2,
            phase3Config = defaults,
        )
        assertEquals(1600.0, demoHigh.newElo, 0.001)
        assertEquals(150.0, demoHigh.newRatingDeviation, 0.001)
        assertTrue(demoHigh.eloAdjusted)
        assertTrue(demoHigh.rdBumped)

        // Demotion down already below ceiling -> never raises Elo, keeps RD unchanged
        val demoLow = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1520.0,
            currentRd = 70.0,
            oldTier = 1,
            newTier = 2,
            phase3Config = defaults,
        )
        assertEquals(1520.0, demoLow.newElo, 0.001)
        assertEquals(70.0, demoLow.newRatingDeviation, 0.001)
        assertFalse(demoLow.eloAdjusted)
        assertFalse(demoLow.rdBumped)

        // Multi-tier demotion T1 -> T4 clamps to Tier 4 ceiling (tier3Boundary = 1200)
        val demoMulti = com.example.domain.LibrarySyncEngine.computeTierMoveEloAdjustment(
            currentElo = 1850.0,
            currentRd = 65.0,
            oldTier = 1,
            newTier = 4,
            phase3Config = defaults,
        )
        assertEquals(1200.0, demoMulti.newElo, 0.001)
        assertEquals(150.0, demoMulti.newRatingDeviation, 0.001)

        // Custom tier boundaries are respected inside computeDiff
        val customConfig = defaults.copy(tier1Boundary = 1650.0, tier2Boundary = 1450.0, tier3Boundary = 1250.0)
        val tPromo = sampleTrackElo("p1", "Promoted Song", tier = 2, elo = 1480.0, rd = 90.0, matches = 10)
        val tDemo = sampleTrackElo("d1", "Demoted Song", tier = 1, elo = 1820.0, rd = 85.0, matches = 12)
        val tAlready = sampleTrackElo("k1", "Already In Range", tier = 2, elo = 1700.0, rd = 95.0, matches = 8)
        fun norm(id: String, name: String) = com.example.data.api.NormalizedTrack(
            id = id,
            uri = "spotify:track:$id",
            name = name,
            artists = "Artist",
        )
        val diff = com.example.domain.LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(
                1 to listOf(norm("p1", "Promoted Song"), norm("k1", "Already In Range")),
                2 to listOf(norm("d1", "Demoted Song")),
            ),
            existingTracks = listOf(tPromo, tDemo, tAlready),
            phase3Config = customConfig,
            nowMs = 1_700_000_000_000L,
        )
        val promoChange = diff.tierChangedTracks.first { it.existing.trackId == "p1" }
        assertEquals(1650.0, promoChange.updated.elo, 0.001)
        assertEquals(150.0, promoChange.updated.ratingDeviation, 0.001)
        assertTrue(promoChange.eloAdjusted)
        assertTrue(promoChange.rdBumped)

        val demoChange = diff.tierChangedTracks.first { it.existing.trackId == "d1" }
        assertEquals(1650.0, demoChange.updated.elo, 0.001)
        assertEquals(150.0, demoChange.updated.ratingDeviation, 0.001)
        assertTrue(demoChange.eloAdjusted)
        assertTrue(demoChange.rdBumped)

        val keptChange = diff.tierChangedTracks.first { it.existing.trackId == "k1" }
        assertEquals(1700.0, keptChange.updated.elo, 0.001)
        assertEquals(95.0, keptChange.updated.ratingDeviation, 0.001)
        assertFalse(keptChange.eloAdjusted)
        assertFalse(keptChange.rdBumped)
    }

    @Test
    fun `librarySyncEngineMatchesMovedSongsAcrossDifferentSpotifyVersionIdsWithoutTreatingAsAdded`() {
        val now = 1_700_000_000_000L

        // Existing DB has single release in Tier 3, plus another song in Tier 3 whose old copy is still in Tier 3
        val singleRelease = sampleTrackElo("id_single_1", "Midnight City", tier = 3, elo = 1485.0, rd = 92.0, matches = 11)
            .copy(artist = "M83", playCount = 8)
        val dupVersionOld = sampleTrackElo("id_orig_2", "Motion Sickness", tier = 3, elo = 1420.0, rd = 105.0, matches = 6)
            .copy(artist = "Phoebe Bridgers", playCount = 4)

        fun norm(id: String, name: String, artist: String, isrc: String? = null) = com.example.data.api.NormalizedTrack(
            id = id,
            uri = "spotify:track:$id",
            name = name,
            artists = artist,
            isrc = isrc,
        )

        // User moved Midnight City to Tier 2 using the Album/Remastered Spotify ID (no linkedFromId!)
        // User also added Motion Sickness (Deluxe ID) to Tier 2 while leaving the old ID in Tier 3
        // User also added a genuinely distinct Live version of Midnight City to Tier 2
        val tier2 = listOf(
            norm("id_album_1", "Midnight City (2021 Remaster)", "M83", isrc = "FRZ011100001"),
            norm("id_deluxe_2", "Motion Sickness", "Phoebe Bridgers", isrc = "USJ5G1710001"),
            norm("id_live_1", "Midnight City - Live", "M83", isrc = "FRZ011299999"),
        )
        val tier3 = listOf(
            norm("id_orig_2", "Motion Sickness", "Phoebe Bridgers", isrc = "USJ5G1710001"),
        )

        val diff = com.example.domain.LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(2 to tier2, 3 to tier3),
            existingTracks = listOf(singleRelease, dupVersionOld),
            nowMs = now,
        )

        // Both moved songs MUST appear in tierChangedTracks (NOT added, NOT removed!), preserving Elo & migrating IDs
        assertEquals(2, diff.tierChangedTracks.size)
        assertTrue(diff.removedTracks.isEmpty())

        val movedMidnight = diff.tierChangedTracks.first { it.existing.trackId == "id_single_1" }
        assertEquals(3, movedMidnight.oldTier)
        assertEquals(2, movedMidnight.newTier)
        assertEquals("id_album_1", movedMidnight.updated.trackId)
        assertEquals("id_single_1", movedMidnight.migratedFromTrackId)
        assertEquals(1485.0, movedMidnight.updated.elo, 0.001)
        assertEquals(11, movedMidnight.updated.matchCount)
        assertEquals(8, movedMidnight.updated.playCount)
        assertEquals("id_album_1", diff.trackIdMigrations["id_single_1"])

        val movedMotion = diff.tierChangedTracks.first { it.existing.trackId == "id_orig_2" }
        assertEquals(3, movedMotion.oldTier)
        assertEquals(2, movedMotion.newTier)
        assertEquals("id_deluxe_2", movedMotion.updated.trackId)
        assertEquals(1420.0, movedMotion.updated.elo, 0.001)
        assertEquals("id_deluxe_2", diff.trackIdMigrations["id_orig_2"])
        assertEquals(1, diff.crossTierDuplicates.size)

        // The Live recording is a distinct musical variant, so ONLY it should appear as newly added!
        assertEquals(1, diff.addedTracks.size)
        assertEquals("id_live_1", diff.addedTracks.single().baseEntity.trackId)
    }

    @Test
    fun `postSessionReorderEngine is zero-op when unchanged, skips agreed card votes, and applies 0_5x flips and tie-breaks`() {
        val a = sampleTrackElo("a", "Track A", tier = 2, elo = 1520.0, rd = 100.0, matches = 4)
        val b = sampleTrackElo("b", "Track B", tier = 2, elo = 1500.0, rd = 100.0, matches = 4)
        val c = sampleTrackElo("c", "Track C", tier = 2, elo = 1480.0, rd = 100.0, matches = 4)
        val d = sampleTrackElo("d", "Track D", tier = 2, elo = 1460.0, rd = 100.0, matches = 4)
        val initial = listOf(a, b, c, d)

        // Prior card votes inside this session:
        // - C beat A earlier (even though A ended higher in Elo -> list putting C above A AGREES with card vote -> skip!)
        // - B beat D earlier (list putting D above B REVERSES card vote -> 0.5x cycle flip!)
        // - B tied C earlier (list putting C above B BREAKS tie -> 0.5x tie-break!)
        // - D vs A was never compared -> fresh swap (1.0x!)
        val sessionLogs = listOf(
            com.example.data.db.ComparisonLogEntity(
                id = 1L,
                sessionId = "s1",
                winnerTrackId = "c",
                loserTrackId = "a",
                isTie = false,
                winnerEloDelta = 12.0,
                loserEloDelta = -12.0,
                kFactor = 18.0,
                createdAt = 100L,
            ),
            com.example.data.db.ComparisonLogEntity(
                id = 2L,
                sessionId = "s1",
                winnerTrackId = "b",
                loserTrackId = "d",
                isTie = false,
                winnerEloDelta = 10.0,
                loserEloDelta = -10.0,
                kFactor = 18.0,
                createdAt = 200L,
            ),
            com.example.data.db.ComparisonLogEntity(
                id = 3L,
                sessionId = "s1",
                winnerTrackId = "b",
                loserTrackId = "c",
                isTie = true,
                winnerEloDelta = 0.0,
                loserEloDelta = 0.0,
                kFactor = 18.0,
                createdAt = 300L,
            ),
        )

        // 1. Unchanged Elo-sorted order -> strict no-op (zero updates, zero logs)
        val noOp = com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = initial,
            finalTracks = initial,
            sessionId = "s1",
            sessionLogs = sessionLogs,
        )
        assertTrue(noOp.updatedTracks.isEmpty())
        assertTrue(noOp.logs.isEmpty())
        assertFalse(noOp.stats.hasChanges)

        // 2. Final order: C, D, B, A
        val finalOrder = listOf(c, d, b, a)
        val result = com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = initial,
            finalTracks = finalOrder,
            sessionId = "s1",
            sessionLogs = sessionLogs,
        )
        // Crossed pairs: (C,A) agreed-skip, (C,B) tie-break, (D,B) reversed flip, (D,A) fresh, (B,A) fresh
        assertEquals(5, result.stats.crossedPairsCount)
        assertEquals(1, result.stats.agreedSkippedCount)
        assertEquals(1, result.stats.reversedCardFlipsCount)
        assertEquals(1, result.stats.tieBrokenCount)
        assertEquals(2, result.stats.freshSwapsCount)
        assertEquals(4, result.logs.size) // Agreed (C,A) skipped -> only 4 logs emitted
        assertTrue("d" in result.stats.flippedTrackIds && "b" in result.stats.flippedTrackIds)
        assertTrue("c" !in result.stats.flippedTrackIds)
        assertTrue((result.deltasByTrackId["c"] ?: 0.0) > 0.0)
        assertTrue((result.deltasByTrackId["a"] ?: 0.0) < 0.0)
        assertEquals(result.updatedTracks.size, result.previousTracks.size)

        // 3. Large 40-track coalesced batch moving 1 track by 2 spots generates only 2 logs (not 780)
        val batch40 = (0 until 40).map { i ->
            sampleTrackElo("t_$i", "Track $i", tier = 2, elo = 1700.0 - i * 5.0, rd = 100.0, matches = 3)
        }
        val moved40 = batch40.toMutableList().apply {
            val item = removeAt(10)
            add(8, item)
        }
        val batchResult = com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = batch40,
            finalTracks = moved40,
            sessionId = "s40",
            sessionLogs = emptyList(),
        )
        assertEquals(2, batchResult.logs.size)
        assertEquals(3, batchResult.updatedTracks.size)
    }

    @Test
    fun `selectPastSessionIdsToPrune keeps max 15 or 30 days whichever expires first and ignores pending`() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L

        // Case 1: 18 recent past sessions (all within 30 days) -> prune oldest 3, keep newest 15
        val recent18 = (0 until 18).map { i ->
            com.example.data.db.RankingSessionEntity(
                sessionId = "r_$i",
                startedAt = now - (i + 1) * dayMs,
                endedAt = now - i * dayMs,
                status = if (i % 2 == 0) {
                    com.example.data.db.RankingSessionEntity.STATUS_COMPLETED
                } else {
                    com.example.data.db.RankingSessionEntity.STATUS_DISMISSED
                },
                trackCount = 10,
                comparisonsDone = if (i % 2 == 0) 8 else 0,
            )
        }
        val oldPending = com.example.data.db.RankingSessionEntity(
            sessionId = "pending_old",
            startedAt = now - 90 * dayMs,
            endedAt = now - 90 * dayMs,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 12,
            comparisonsDone = 0,
        )
        val prunedByCount = com.example.domain.ListeningHistorySyncer.selectPastSessionIdsToPrune(
            allSessions = recent18 + oldPending,
            nowMs = now,
        )
        assertEquals(setOf("r_15", "r_16", "r_17"), prunedByCount.toSet())
        assertFalse("pending_old" in prunedByCount)

        // Case 2: Only 3 past sessions, 2 older than 30 days -> prune both old ones even though < 15 total
        val mixedAge = listOf(
            com.example.data.db.RankingSessionEntity(
                sessionId = "fresh",
                startedAt = now - 5 * dayMs,
                endedAt = now - 5 * dayMs,
                status = com.example.data.db.RankingSessionEntity.STATUS_COMPLETED,
            ),
            com.example.data.db.RankingSessionEntity(
                sessionId = "stale_completed",
                startedAt = now - 31 * dayMs,
                endedAt = now - 31 * dayMs,
                status = com.example.data.db.RankingSessionEntity.STATUS_COMPLETED,
            ),
            com.example.data.db.RankingSessionEntity(
                sessionId = "stale_dismissed",
                startedAt = now - 45 * dayMs,
                endedAt = now - 45 * dayMs,
                status = com.example.data.db.RankingSessionEntity.STATUS_DISMISSED,
            ),
            oldPending,
        )
        val prunedByAge = com.example.domain.ListeningHistorySyncer.selectPastSessionIdsToPrune(
            allSessions = mixedAge,
            nowMs = now,
        )
        assertEquals(setOf("stale_completed", "stale_dismissed"), prunedByAge.toSet())
        assertFalse("fresh" in prunedByAge)
        assertFalse("pending_old" in prunedByAge)
    }

    @Test
    fun `configurable sessionMaxBatchTracks clamps 10 to 100, scales coalescing floor, splits existing sessions, and updates burst cap`() {
        assertEquals(35, com.example.data.store.AppSettings.DEFAULT_SESSION_MAX_BATCH_TRACKS)
        assertEquals(10, com.example.data.store.AppSettings.normalizeSessionMaxBatchTracks(3))
        assertEquals(20, com.example.data.store.AppSettings.normalizeSessionMaxBatchTracks(20))
        assertEquals(50, com.example.data.store.AppSettings.normalizeSessionMaxBatchTracks(50))
        assertEquals(100, com.example.data.store.AppSettings.normalizeSessionMaxBatchTracks(250))

        assertEquals(6, com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(10))
        assertEquals(12, com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(20))
        assertEquals(20, com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(35))
        assertEquals(29, com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(50))

        // Burst count respects custom max cap
        assertEquals(48, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(48, maxBurstComparisons = 50))
        assertEquals(50, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(80, maxBurstComparisons = 50))
        assertEquals(20, com.example.domain.PairwiseMatchmaker.recommendedSessionBurstCount(35, maxBurstComparisons = 20))

        // Lowering limit from 35 -> 20 automatically splits an existing 35-track pending session into 20 + 15
        val base = 1_700_000_000_000L
        val existing35Session = com.example.data.db.RankingSessionEntity(
            sessionId = "sess_existing_35",
            startedAt = base,
            endedAt = base + 34L * 180_000L,
            status = com.example.data.db.RankingSessionEntity.STATUS_PENDING,
            trackCount = 35,
            comparisonsDone = 0,
        )
        val existing35Events = (0 until 35).map { idx ->
            com.example.data.db.PlayEventEntity(
                id = (idx + 1).toLong(),
                trackId = "trk_$idx",
                playedAt = base + idx * 180_000L,
                sessionId = existing35Session.sessionId,
            )
        }
        val splitFor20 = com.example.domain.ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = emptyList(),
            existingPendingSessions = listOf(existing35Session),
            existingEvents = existing35Events,
            minBatchTracks = com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(20),
            maxBatchTracks = 20,
        )
        assertEquals(2, splitFor20.sessionsToUpsert.size)
        assertEquals(listOf(20, 15), splitFor20.sessionsToUpsert.map { it.trackCount }.sortedDescending())
        assertEquals(15, splitFor20.eventReassignments.size)
    }

    @Test
    fun `resolveSessionDisplayOrder prefers saved session order over drifted global Elo and encodes cleanly`() {
        val encoded = com.example.data.db.RankingSessionEntity.encodeOrderedTrackIds(
            listOf("s3", "s1", "s2", "s1", ""),
        )
        assertEquals("s3\ns1\ns2", encoded)
        val sessionEntity = com.example.data.db.RankingSessionEntity(
            sessionId = "sess_saved",
            startedAt = 1_000L,
            endedAt = 2_000L,
            orderedTrackIds = encoded,
        )
        assertEquals(listOf("s3", "s1", "s2"), sessionEntity.parsedOrderedTrackIds())

        // Later global Elo drifts in the exact opposite order: s2 (1900) > s1 (1700) > s3 (1500), plus a new track s4 (1600)
        val tracks = listOf(
            sampleTrackElo("s2", "Song 2", tier = 1, elo = 1900.0, rd = 80.0, matches = 12),
            sampleTrackElo("s1", "Song 1", tier = 1, elo = 1700.0, rd = 90.0, matches = 10),
            sampleTrackElo("s4", "Song 4", tier = 2, elo = 1600.0, rd = 140.0, matches = 3),
            sampleTrackElo("s3", "Song 3", tier = 2, elo = 1500.0, rd = 100.0, matches = 8),
        )
        val resolved = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
            sessionTracks = tracks,
            savedOrderedTrackIds = sessionEntity.parsedOrderedTrackIds(),
            sessionLogs = emptyList(),
        )
        assertEquals(com.example.domain.SessionOrderSource.SAVED_ORDER, resolved.source)
        assertEquals(listOf("s3", "s1", "s2", "s4"), resolved.orderedTracks.map { it.trackId })
    }

    @Test
    fun `resolveSessionDisplayOrder reconstructs session order from card votes and breaks cycles deterministically`() {
        // Track A has highest global Elo (1800), B=1650, C=1500, D=1400.
        // In-session card mode: C upset A, and D upset B -> expected session order starts with C ahead of A and D ahead of B.
        val a = sampleTrackElo("a", "Track A", tier = 1, elo = 1800.0, rd = 90.0, matches = 10)
        val b = sampleTrackElo("b", "Track B", tier = 1, elo = 1650.0, rd = 95.0, matches = 8)
        val c = sampleTrackElo("c", "Track C", tier = 2, elo = 1500.0, rd = 130.0, matches = 4)
        val d = sampleTrackElo("d", "Track D", tier = 2, elo = 1400.0, rd = 150.0, matches = 2)

        val logs = listOf(
            com.example.data.db.ComparisonLogEntity(
                id = 1L,
                sessionId = "sess_votes",
                winnerTrackId = "c",
                loserTrackId = "a",
                isTie = false,
                winnerEloDelta = 20.0,
                loserEloDelta = -20.0,
                kFactor = 24.0,
                createdAt = 1_000L,
            ),
            com.example.data.db.ComparisonLogEntity(
                id = 2L,
                sessionId = "sess_votes",
                winnerTrackId = "d",
                loserTrackId = "b",
                isTie = false,
                winnerEloDelta = 18.0,
                loserEloDelta = -18.0,
                kFactor = 24.0,
                createdAt = 2_000L,
            ),
        )
        val resolved = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
            sessionTracks = listOf(a, b, c, d),
            savedOrderedTrackIds = emptyList(),
            sessionLogs = logs,
        )
        assertEquals(com.example.domain.SessionOrderSource.SESSION_VOTES, resolved.source)
        val orderIds = resolved.orderedTracks.map { it.trackId }
        assertTrue("Expected C ahead of A", orderIds.indexOf("c") < orderIds.indexOf("a"))
        assertTrue("Expected D ahead of B", orderIds.indexOf("d") < orderIds.indexOf("b"))

        // 3-way cycle (a > b > c > a) still returns all 3 tracks deterministically without dropping any
        val cycleLogs = listOf(
            com.example.data.db.ComparisonLogEntity(
                id = 1L,
                sessionId = "sess_cycle",
                winnerTrackId = "a",
                loserTrackId = "b",
                isTie = false,
                winnerEloDelta = 10.0,
                loserEloDelta = -10.0,
                kFactor = 20.0,
                createdAt = 100L,
            ),
            com.example.data.db.ComparisonLogEntity(
                id = 2L,
                sessionId = "sess_cycle",
                winnerTrackId = "b",
                loserTrackId = "c",
                isTie = false,
                winnerEloDelta = 10.0,
                loserEloDelta = -10.0,
                kFactor = 20.0,
                createdAt = 200L,
            ),
            com.example.data.db.ComparisonLogEntity(
                id = 3L,
                sessionId = "sess_cycle",
                winnerTrackId = "c",
                loserTrackId = "a",
                isTie = false,
                winnerEloDelta = 10.0,
                loserEloDelta = -10.0,
                kFactor = 20.0,
                createdAt = 300L,
            ),
        )
        val cycleResolved = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
            sessionTracks = listOf(a, b, c),
            savedOrderedTrackIds = emptyList(),
            sessionLogs = cycleLogs,
        )
        assertEquals(com.example.domain.SessionOrderSource.SESSION_VOTES, cycleResolved.source)
        assertEquals(setOf("a", "b", "c"), cycleResolved.orderedTracks.map { it.trackId }.toSet())

        // No saved order and no non-tie in-session logs -> falls back to CURRENT_ELO
        val fallback = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
            sessionTracks = listOf(d, b, a, c),
            savedOrderedTrackIds = emptyList(),
            sessionLogs = emptyList(),
        )
        assertEquals(com.example.domain.SessionOrderSource.CURRENT_ELO, fallback.source)
        assertEquals(listOf("a", "b", "c", "d"), fallback.orderedTracks.map { it.trackId })
    }

    @Test
    fun `insertAnchorsPreservingOrder keeps session order intact and reopening saved order avoids double counting`() {
        // Saved session order deliberately disagrees with current global Elo: [s3 (1400), s1 (1750), s2 (1550)]
        val s3 = sampleTrackElo("s3", "Session Favorite", tier = 2, elo = 1400.0, rd = 120.0, matches = 5)
        val s1 = sampleTrackElo("s1", "Session Second", tier = 1, elo = 1750.0, rd = 90.0, matches = 10)
        val s2 = sampleTrackElo("s2", "Session Third", tier = 2, elo = 1550.0, rd = 110.0, matches = 6)
        val anchor = sampleTrackElo("anchor_1", "Library Anchor", tier = 1, elo = 1650.0, rd = 60.0, matches = 25)

        val orderedSession = listOf(s3, s1, s2)
        val combined = com.example.domain.PostSessionReorderEngine.insertAnchorsPreservingOrder(
            orderedSessionTracks = orderedSession,
            anchors = listOf(anchor),
        )
        // Session tracks must remain in exact relative order [s3, s1, s2] even with anchor inserted
        val sessionOnlyIds = combined.filter { it.trackId != "anchor_1" }.map { it.trackId }
        assertEquals(listOf("s3", "s1", "s2"), sessionOnlyIds)
        assertTrue(combined.any { it.trackId == "anchor_1" })

        // Original session had a log s3 > s1
        val priorSessionLogs = listOf(
            com.example.data.db.ComparisonLogEntity(
                id = 10L,
                sessionId = "sess_reopen",
                winnerTrackId = "s3",
                loserTrackId = "s1",
                isTie = false,
                winnerEloDelta = 15.0,
                loserEloDelta = -15.0,
                kFactor = 20.0,
                createdAt = 1_000L,
            ),
        )

        // 1. Reopening and making no drag changes produces 0 swaps & 0 Elo updates (zero double-counting)
        val unchangedEval = com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = combined,
            finalTracks = combined,
            sessionId = "sess_reopen",
            sessionLogs = priorSessionLogs,
            readOnlyAnchorIds = setOf("anchor_1"),
        )
        assertTrue(unchangedEval.logs.isEmpty())
        assertTrue(unchangedEval.updatedTracks.isEmpty())

        // 2. Swapping s1 back above s3 registers 1 reversed flip (0.5x damped) and leaves untouched pairs alone
        val swapped = combined.toMutableList()
        val idxS3 = swapped.indexOfFirst { it.trackId == "s3" }
        val idxS1 = swapped.indexOfFirst { it.trackId == "s1" }
        swapped[idxS3] = s1
        swapped[idxS1] = s3

        val flippedEval = com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = combined,
            finalTracks = swapped,
            sessionId = "sess_reopen",
            sessionLogs = priorSessionLogs,
            readOnlyAnchorIds = setOf("anchor_1"),
        )
        assertEquals(1, flippedEval.stats.reversedCardFlipsCount)
        assertEquals(1, flippedEval.logs.size)
        assertEquals("s1", flippedEval.logs.single().winnerTrackId)
        assertEquals("s3", flippedEval.logs.single().loserTrackId)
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
