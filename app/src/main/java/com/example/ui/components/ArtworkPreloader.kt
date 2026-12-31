package com.example.ui.components

import android.content.Context
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest

/**
 * Lightweight Coil artwork prefetcher used by ranking arenas to warm upcoming album/artist/track
 * cover images into Coil's memory and disk cache before those matchups appear on screen.
 */
class ArtworkPreloader(
    private val appContext: Context,
) {
    private val lock = Any()
    private val recentlyRequestedUrls = LinkedHashSet<String>()

    fun preloadUrls(urls: Iterable<String?>) {
        val toFetch = ArrayList<String>()
        synchronized(lock) {
            for (raw in urls) {
                val url = raw?.trim().orEmpty()
                if (url.isEmpty()) continue
                if (url in recentlyRequestedUrls) continue
                recentlyRequestedUrls.add(url)
                toFetch.add(url)
                while (recentlyRequestedUrls.size > MAX_TRACKED_URLS) {
                    val oldest = recentlyRequestedUrls.firstOrNull() ?: break
                    recentlyRequestedUrls.remove(oldest)
                }
            }
        }
        if (toFetch.isEmpty()) return
        runCatching {
            val loader = Coil.imageLoader(appContext)
            for (url in toFetch) {
                val request = ImageRequest.Builder(appContext)
                    .data(url)
                    .memoryCachePolicy(CachePolicy.ENABLED)
                    .diskCachePolicy(CachePolicy.ENABLED)
                    .allowHardware(true)
                    .build()
                loader.enqueue(request)
            }
        }
    }

    companion object {
        private const val MAX_TRACKED_URLS = 240
    }
}
