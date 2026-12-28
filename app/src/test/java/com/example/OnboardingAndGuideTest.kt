package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.store.PlaylistConfig
import com.example.domain.OnboardingSetupEngine
import com.example.domain.OnboardingSlotMode
import com.example.domain.guide.GuideCategory
import com.example.domain.guide.GuideRegistry
import com.example.domain.guide.GuideTopicId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingAndGuideTest {

    @Test
    fun guideRegistryCoversEveryTopicIdWithCompleteContent() {
        val topics = GuideRegistry.allTopics
        val registeredIds = topics.map { it.id }.toSet()

        assertEquals(
            "Every GuideTopicId must have a matching GuideTopic entry",
            GuideTopicId.entries.toSet(),
            registeredIds,
        )

        for (topic in topics) {
            assertTrue("${topic.id} title blank", topic.title.isNotBlank())
            assertTrue("${topic.id} shortSummary blank", topic.shortSummary.isNotBlank())
            assertTrue("${topic.id} whatItDoes blank", topic.whatItDoes.isNotBlank())
            assertTrue("${topic.id} whyUseIt blank", topic.whyUseIt.isNotBlank())
            assertTrue("${topic.id} needs at least one usage example", topic.examples.isNotEmpty())
            topic.examples.forEach { example ->
                assertTrue("${topic.id} example title blank", example.title.isNotBlank())
                assertTrue("${topic.id} example body blank", example.body.isNotBlank())
            }
        }
    }

    @Test
    fun guideRegistrySearchMatchesKeywordsAndCategories() {
        val albumHits = GuideRegistry.search("album", null)
        assertTrue(albumHits.any { it.id == GuideTopicId.SINGLE_TO_ALBUM_UPGRADE })

        val anchorHits = GuideRegistry.search("anchor", null)
        assertTrue(anchorHits.any { it.id == GuideTopicId.SESSION_RANKING })

        val workflowHits = GuideRegistry.search("", GuideCategory.WORKFLOWS)
        assertTrue(workflowHits.isNotEmpty())
        assertTrue(workflowHits.all { it.category == GuideCategory.WORKFLOWS })
    }

    @Test
    fun defaultTierSlotsProduceEditableNamesAndRespectExistingLinks() {
        for (tierCount in 1..4) {
            val fresh = OnboardingSetupEngine.defaultTierSlots(tierCount)
            assertEquals(tierCount, fresh.size)
            assertTrue(fresh.all { it.mode == OnboardingSlotMode.CREATE_NEW })
            assertTrue(fresh.all { it.newPlaylistName.isNotBlank() })
        }

        val existing = OnboardingSetupEngine.defaultTierSlots(
            tierCount = 3,
            existingConfig = PlaylistConfig(
                tier1Id = "37i9dQZF1DXcBWIGoYBM5M",
                tier2Id = "",
                tier3Id = "37i9dQZF1DX0XUsuxWHRQd",
            ),
        )
        assertEquals(OnboardingSlotMode.LINK_EXISTING, existing[0].mode)
        assertEquals(OnboardingSlotMode.CREATE_NEW, existing[1].mode)
        assertEquals(OnboardingSlotMode.LINK_EXISTING, existing[2].mode)
    }

    @Test
    fun defaultStartingImportTierChoosesMiddleTierForMultiTierSetups() {
        assertEquals(1, OnboardingSetupEngine.defaultStartingImportTier(1))
        assertEquals(2, OnboardingSetupEngine.defaultStartingImportTier(2))
        assertEquals(2, OnboardingSetupEngine.defaultStartingImportTier(3))
        assertEquals(2, OnboardingSetupEngine.defaultStartingImportTier(4))
    }

    @Test
    fun filterAndDeduplicateImportTracksSkipsLocalFilesAndDuplicates() {
        fun track(id: String, uri: String, isLocal: Boolean = false) = NormalizedTrack(
            id = id,
            name = "Song $id",
            artists = "Artist",
            uri = uri,
            isLocal = isLocal,
        )

        val result = OnboardingSetupEngine.filterAndDeduplicateImportTracks(
            listOf(
                track("1", "spotify:track:aaa"),
                track("2", "spotify:local:Artist:Album:Title:180", isLocal = true),
                track("3", "spotify:track:bbb"),
                track("4", "spotify:track:aaa"),
                track("5", "spotify:local:OnlyUriLocal:120", isLocal = false),
                track("6", ""),
            ),
        )

        assertEquals(listOf("spotify:track:aaa", "spotify:track:bbb"), result.streamableUris)
        assertEquals(3, result.skippedLocalCount)
        assertEquals(1, result.duplicateCount)
    }
}
