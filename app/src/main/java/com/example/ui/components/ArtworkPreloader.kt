package com.example.ui.components

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.data.db.RankerDao
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class ArtworkCacheState(
    val cachedUrlsCount: Int = 0,
    val totalLibraryUrlsCount: Int = 0,
    val diskSizeBytes: Long = 0L,
    val isWarming: Boolean = false,
    val warmProcessed: Int = 0,
    val warmTotal: Int = 0,
    val warmFailed: Int = 0,
    val lastSummary: String? = null,
)

data class ArtworkWarmResult(
    val totalUniqueUrls: Int,
    val alreadyCached: Int,
    val newlyCached: Int,
    val failed: Int,
    val offlineSkipped: Boolean = false,
    val diskSizeBytes: Long = 0L,
)

/**
 * Coil artwork prefetcher and persistent offline cache manager.
 *
 * - Keeps ranking arenas smooth via lightweight ahead-of-time preloading (`preloadUrls`).
 * - Warms all unique library cover URLs (tracks + favorite albums/artists) into the app's
 *   persistent Coil disk cache (`filesDir/artwork_cache`) so artwork stays available offline.
 */
class ArtworkPreloader(
    private val appContext: Context,
) {
    private val lock = Any()
    private val recentlyRequestedUrls = LinkedHashSet<String>()
    private val warmMutex = Mutex()

    private val _cacheState = MutableStateFlow(ArtworkCacheState())
    val cacheState: StateFlow<ArtworkCacheState> = _cacheState.asStateFlow()

    fun preloadUrls(urls: Iterable<String?>) {
        val toFetch = ArrayList<String>()
        synchronized(lock) {
            for (raw in urls) {
                val url = raw?.trim().orEmpty()
                if (!isHttpArtworkUrl(url)) continue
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

    @OptIn(ExperimentalCoilApi::class)
    suspend fun refreshStats(rankerDao: RankerDao): ArtworkCacheState = withContext(Dispatchers.IO) {
        val uniqueUrls = loadLibraryArtworkUrls(rankerDao)
        val loader = Coil.imageLoader(appContext)
        val diskCache = loader.diskCache
        var cachedCount = 0
        if (diskCache != null) {
            for (url in uniqueUrls) {
                if (isCachedOnDisk(diskCache, url)) {
                    cachedCount++
                }
            }
        }
        val diskBytes = readDiskCacheSizeBytes(diskCache)
        _cacheState.update { current ->
            current.copy(
                cachedUrlsCount = cachedCount,
                totalLibraryUrlsCount = uniqueUrls.size,
                diskSizeBytes = diskBytes,
            )
        }
        _cacheState.value
    }

    @OptIn(ExperimentalCoilApi::class)
    suspend fun warmAllLibraryArtwork(
        rankerDao: RankerDao,
        silentIfOffline: Boolean = false,
        wifiOnly: Boolean = false,
    ): ArtworkWarmResult = withContext(Dispatchers.IO) {
        if (wifiOnly && !hasUnmeteredConnection(appContext)) {
            val current = _cacheState.value
            return@withContext ArtworkWarmResult(
                totalUniqueUrls = current.totalLibraryUrlsCount,
                alreadyCached = current.cachedUrlsCount,
                newlyCached = 0,
                failed = 0,
                offlineSkipped = true,
                diskSizeBytes = current.diskSizeBytes,
            )
        }
        if (!warmMutex.tryLock()) {
            val current = _cacheState.value
            return@withContext ArtworkWarmResult(
                totalUniqueUrls = current.totalLibraryUrlsCount,
                alreadyCached = current.cachedUrlsCount,
                newlyCached = 0,
                failed = current.warmFailed,
                offlineSkipped = false,
                diskSizeBytes = current.diskSizeBytes,
            )
        }
        try {
            val uniqueUrls = loadLibraryArtworkUrls(rankerDao)
            val loader = Coil.imageLoader(appContext)
            val diskCache = loader.diskCache

            val missingUrls = ArrayList<String>()
            var alreadyCached = 0
            for (url in uniqueUrls) {
                if (diskCache != null && isCachedOnDisk(diskCache, url)) {
                    alreadyCached++
                } else {
                    missingUrls.add(url)
                }
            }

            if (missingUrls.isEmpty()) {
                val diskBytes = readDiskCacheSizeBytes(diskCache)
                _cacheState.update { current ->
                    current.copy(
                        cachedUrlsCount = alreadyCached,
                        totalLibraryUrlsCount = uniqueUrls.size,
                        diskSizeBytes = diskBytes,
                        isWarming = false,
                        warmProcessed = 0,
                        warmTotal = 0,
                        warmFailed = 0,
                        lastSummary = if (uniqueUrls.isEmpty()) {
                            "No library artwork URLs found yet."
                        } else if (!silentIfOffline) {
                            "All $alreadyCached covers already cached for offline use."
                        } else {
                            current.lastSummary
                        },
                    )
                }
                return@withContext ArtworkWarmResult(
                    totalUniqueUrls = uniqueUrls.size,
                    alreadyCached = alreadyCached,
                    newlyCached = 0,
                    failed = 0,
                    offlineSkipped = false,
                    diskSizeBytes = diskBytes,
                )
            }

            if (!hasInternetConnection(appContext)) {
                val diskBytes = readDiskCacheSizeBytes(diskCache)
                _cacheState.update { current ->
                    current.copy(
                        cachedUrlsCount = alreadyCached,
                        totalLibraryUrlsCount = uniqueUrls.size,
                        diskSizeBytes = diskBytes,
                        isWarming = false,
                        warmProcessed = 0,
                        warmTotal = 0,
                        warmFailed = 0,
                        lastSummary = if (silentIfOffline) {
                            current.lastSummary
                        } else {
                            "Offline — connect to cache ${missingUrls.size} missing cover${if (missingUrls.size == 1) "" else "s"}."
                        },
                    )
                }
                return@withContext ArtworkWarmResult(
                    totalUniqueUrls = uniqueUrls.size,
                    alreadyCached = alreadyCached,
                    newlyCached = 0,
                    failed = 0,
                    offlineSkipped = true,
                    diskSizeBytes = diskBytes,
                )
            }

            val totalMissing = missingUrls.size
            _cacheState.update { current ->
                current.copy(
                    cachedUrlsCount = alreadyCached,
                    totalLibraryUrlsCount = uniqueUrls.size,
                    isWarming = true,
                    warmProcessed = 0,
                    warmTotal = totalMissing,
                    warmFailed = 0,
                    lastSummary = null,
                )
            }

            val semaphore = Semaphore(MAX_WARM_CONCURRENCY)
            val processedCounter = AtomicInteger(0)
            val newlyCachedCounter = AtomicInteger(0)
            val failedCounter = AtomicInteger(0)

            coroutineScope {
                missingUrls.map { url ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val ok = runCatching {
                                val request = ImageRequest.Builder(appContext)
                                    .data(url)
                                    .memoryCachePolicy(CachePolicy.DISABLED)
                                    .diskCachePolicy(CachePolicy.ENABLED)
                                    .size(64, 64)
                                    .allowHardware(false)
                                    .build()
                                loader.execute(request) is SuccessResult
                            }.getOrDefault(false)

                            if (ok) {
                                newlyCachedCounter.incrementAndGet()
                            } else {
                                failedCounter.incrementAndGet()
                            }
                            val done = processedCounter.incrementAndGet()
                            if (done == totalMissing || done % PROGRESS_UPDATE_STRIDE == 0) {
                                val cachedNow = alreadyCached + newlyCachedCounter.get()
                                _cacheState.update { current ->
                                    current.copy(
                                        cachedUrlsCount = cachedNow,
                                        warmProcessed = done,
                                        warmTotal = totalMissing,
                                        warmFailed = failedCounter.get(),
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            val newlyCached = newlyCachedCounter.get()
            val failed = failedCounter.get()
            val finalCachedCount = if (diskCache != null) {
                uniqueUrls.count { isCachedOnDisk(diskCache, it) }
            } else {
                alreadyCached + newlyCached
            }
            val diskBytes = readDiskCacheSizeBytes(diskCache)
            val summary = when {
                failed == 0 -> "Cached $newlyCached new cover${if (newlyCached == 1) "" else "s"} ($finalCachedCount/${uniqueUrls.size} ready offline)."
                newlyCached > 0 -> "Cached $newlyCached cover${if (newlyCached == 1) "" else "s"}; $failed could not be fetched."
                else -> "Could not download $failed cover${if (failed == 1) "" else "s"}."
            }
            _cacheState.update { current ->
                current.copy(
                    cachedUrlsCount = finalCachedCount,
                    totalLibraryUrlsCount = uniqueUrls.size,
                    diskSizeBytes = diskBytes,
                    isWarming = false,
                    warmProcessed = totalMissing,
                    warmTotal = totalMissing,
                    warmFailed = failed,
                    lastSummary = summary,
                )
            }
            ArtworkWarmResult(
                totalUniqueUrls = uniqueUrls.size,
                alreadyCached = alreadyCached,
                newlyCached = newlyCached,
                failed = failed,
                offlineSkipped = false,
                diskSizeBytes = diskBytes,
            )
        } finally {
            warmMutex.unlock()
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    suspend fun clearArtworkCache(rankerDao: RankerDao) = withContext(Dispatchers.IO) {
        warmMutex.withLock {
            runCatching {
                val loader = Coil.imageLoader(appContext)
                loader.diskCache?.clear()
                loader.memoryCache?.clear()
            }
            synchronized(lock) {
                recentlyRequestedUrls.clear()
            }
            val uniqueUrls = loadLibraryArtworkUrls(rankerDao)
            _cacheState.value = ArtworkCacheState(
                cachedUrlsCount = 0,
                totalLibraryUrlsCount = uniqueUrls.size,
                diskSizeBytes = 0L,
                isWarming = false,
                warmProcessed = 0,
                warmTotal = 0,
                warmFailed = 0,
                lastSummary = "Cleared offline artwork cache.",
            )
        }
    }

    private suspend fun loadLibraryArtworkUrls(rankerDao: RankerDao): List<String> {
        val tracks = runCatching { rankerDao.getAllTracksOnce() }.getOrDefault(emptyList())
        val favorites = runCatching { rankerDao.getAllFavoriteEntitiesOnce() }.getOrDefault(emptyList())
        val rawUrls = ArrayList<String?>(tracks.size * 2 + favorites.size)
        for (track in tracks) {
            rawUrls.add(track.albumArtUrl)
            rawUrls.add(track.resolvedAlbumArtUrl)
        }
        for (favorite in favorites) {
            rawUrls.add(favorite.artworkUrl)
        }
        return collectUniqueArtworkUrls(rawUrls)
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun isCachedOnDisk(diskCache: coil.disk.DiskCache, url: String): Boolean {
        return runCatching {
            diskCache.openSnapshot(url)?.use { true } ?: false
        }.getOrDefault(false)
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun readDiskCacheSizeBytes(diskCache: coil.disk.DiskCache?): Long {
        val reported = runCatching { diskCache?.size }.getOrNull()
        if (reported != null && reported >= 0L) return reported
        return computeDirectorySize(File(appContext.filesDir, ARTWORK_CACHE_DIR_NAME))
    }

    private fun computeDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    total += child.length()
                }
            }
        }
        return total
    }

    private fun hasInternetConnection(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching true
            val network = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private fun hasUnmeteredConnection(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            val network = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
    }

    companion object {
        const val ARTWORK_CACHE_DIR_NAME = "artwork_cache"
        const val MAX_DISK_CACHE_BYTES = 120L * 1024L * 1024L
        private const val MAX_TRACKED_URLS = 240
        private const val MAX_WARM_CONCURRENCY = 3
        private const val PROGRESS_UPDATE_STRIDE = 5

        fun isHttpArtworkUrl(raw: String?): Boolean {
            val trimmed = raw?.trim().orEmpty()
            return trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
        }

        fun collectUniqueArtworkUrls(rawUrls: Iterable<String?>): List<String> {
            val seen = LinkedHashSet<String>()
            for (raw in rawUrls) {
                val trimmed = raw?.trim().orEmpty()
                if (isHttpArtworkUrl(trimmed)) {
                    seen.add(trimmed)
                }
            }
            return seen.toList()
        }

        fun formatByteSize(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1024L -> "$safe B"
                safe < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
                safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            }
        }
    }
}
