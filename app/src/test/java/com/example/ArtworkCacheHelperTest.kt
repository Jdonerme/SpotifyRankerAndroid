package com.example

import com.example.ui.components.ArtworkPreloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkCacheHelperTest {

    @Test
    fun collectUniqueArtworkUrls_deduplicatesAndFiltersInvalidEntries() {
        val input = listOf(
            null,
            "",
            "   ",
            "spotify:local:artist:album:track:123",
            "https://i.scdn.co/image/ab67616d00004851aaa",
            "  https://i.scdn.co/image/ab67616d00004851aaa  ",
            "http://i.scdn.co/image/ab67616d00004851bbb",
            "file:///tmp/not-remote.jpg",
            "https://i.scdn.co/image/ab67616d00004851ccc",
        )

        val result = ArtworkPreloader.collectUniqueArtworkUrls(input)

        assertEquals(
            listOf(
                "https://i.scdn.co/image/ab67616d00004851aaa",
                "http://i.scdn.co/image/ab67616d00004851bbb",
                "https://i.scdn.co/image/ab67616d00004851ccc",
            ),
            result,
        )
    }

    @Test
    fun isHttpArtworkUrl_validatesSchemesCaseInsensitively() {
        assertTrue(ArtworkPreloader.isHttpArtworkUrl("HTTPS://i.scdn.co/image/123"))
        assertTrue(ArtworkPreloader.isHttpArtworkUrl("http://example.com/art.jpg"))
        assertFalse(ArtworkPreloader.isHttpArtworkUrl("spotify:track:123"))
        assertFalse(ArtworkPreloader.isHttpArtworkUrl("   "))
        assertFalse(ArtworkPreloader.isHttpArtworkUrl(null))
    }

    @Test
    fun formatByteSize_formatsBytesKbMbAndGbCleanly() {
        assertEquals("0 B", ArtworkPreloader.formatByteSize(-10L))
        assertEquals("0 B", ArtworkPreloader.formatByteSize(0L))
        assertEquals("512 B", ArtworkPreloader.formatByteSize(512L))
        assertEquals("4 KB", ArtworkPreloader.formatByteSize(4L * 1024L))
        assertEquals("3.5 MB", ArtworkPreloader.formatByteSize((3.5 * 1024 * 1024).toLong()))
        assertEquals("1.25 GB", ArtworkPreloader.formatByteSize((1.25 * 1024 * 1024 * 1024).toLong()))
    }
}
