package com.example

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.example.domain.HistorySyncWorker
import com.example.ui.components.ArtworkPreloader
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SpotifyRankerApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        appScope.launch {
            val interval = runCatching { container.settingsStore.current().backgroundSyncMinutes }
                .getOrDefault(com.example.data.store.AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES)
            HistorySyncWorker.schedulePeriodic(this@SpotifyRankerApp, interval)
        }
        appScope.launch {
            runCatching {
                val tracks = container.rankerDao.getAllTracksOnce()
                val needsBackfill = tracks.any {
                    it.peakElo == null || it.eloHistorySerialized.isNullOrBlank()
                }
                if (needsBackfill) {
                    val logs = container.rankerDao.getAllComparisonLogsOnce()
                    val backfilled = com.example.domain.TrackPeakTracker.backfillTracksNeedingPeaks(
                        tracks = tracks,
                        logs = logs,
                    )
                    for (chunk in backfilled.chunked(400)) {
                        container.rankerDao.upsertTracks(chunk)
                    }
                }
            }
        }
        appScope.launch {
            delay(4_000L)
            runCatching {
                container.artworkPreloader.warmAllLibraryArtwork(
                    rankerDao = container.rankerDao,
                    silentIfOffline = true,
                    wifiOnly = true,
                )
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { container.okHttpClient }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(filesDir, ArtworkPreloader.ARTWORK_CACHE_DIR_NAME))
                    .maxSizeBytes(ArtworkPreloader.MAX_DISK_CACHE_BYTES)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
    }
}
