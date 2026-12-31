package com.example.domain

import android.content.ContentResolver
import android.net.Uri
import com.example.data.db.CalibrationConvergenceSnapshotEntity
import com.example.data.db.CalibrationMatchupSnapshotEntity
import com.example.data.db.RankerDao
import com.example.data.store.AppSettingsStore
import com.squareup.moshi.Moshi
import java.io.OutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink

/**
 * Exports a self-contained, gzip-compressed JSON calibration bundle (`spotify-ranker-calibration-*.json.gz`)
 * combining:
 * 1. Manifest with active formula constants & Phase 3 tuning config,
 * 2. All recorded Artist / Album / Song point-in-time matchup snapshots,
 * 3. Longitudinal Convergence Snapshots + a fresh live convergence snapshot, and
 * 4. A live cross-sectional Artist & Album intrinsic-feature matrix for immediate residual audits.
 */
class CalibrationExportManager(
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
    private val moshi: Moshi,
) {
    suspend fun buildBundle(nowMs: Long = System.currentTimeMillis()): CalibrationExportBundle =
        withContext(Dispatchers.IO) {
            val settings = settingsStore.current()
            val tracks = rankerDao.getAllTracksOnce()
            val songLogs = rankerDao.getAllComparisonLogsOnce()
            val favoriteEntities = rankerDao.getAllFavoriteEntitiesOnce()
            val entityLogs = rankerDao.getAllEntityComparisonLogsOnce()
            val matchupSnapshots = rankerDao.getAllCalibrationMatchupsOnce()
            val convergenceSnapshots = rankerDao.getAllConvergenceSnapshotsOnce()
            val plays30d = rankerDao.getRecentPlayCountsSinceOnce(nowMs - WINDOW_30D_MS)
                .associate { it.trackId to it.recentPlays }
            val plays90d = rankerDao.getRecentPlayCountsSinceOnce(nowMs - WINDOW_90D_MS)
                .associate { it.trackId to it.recentPlays }

            val liveConvergence = CalibrationFeatureExtractor.computeConvergenceSnapshot(
                tracks = tracks,
                songLogs = songLogs,
                favoriteEntities = favoriteEntities,
                entityLogs = entityLogs,
                prunedSongCount = settings.prunedSongComparisonsCount,
                prunedAlbumCount = settings.prunedAlbumComparisonsCount,
                prunedArtistCount = settings.prunedArtistComparisonsCount,
                previousSnapshot = convergenceSnapshots.lastOrNull(),
                triggerReason = CalibrationConvergenceSnapshotEntity.TRIGGER_MANUAL_EXPORT,
                moshi = moshi,
                nowMs = nowMs,
            )

            val liveEntityMatrix = CalibrationFeatureExtractor.buildLiveEntityMatrix(
                tracks = tracks,
                entities = favoriteEntities,
                entityLogs = entityLogs,
                plays30dByTrack = plays30d,
                plays90dByTrack = plays90d,
                nowMs = nowMs,
            )

            val artistCount = matchupSnapshots.count { it.domain == CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST }
            val albumCount = matchupSnapshots.count { it.domain == CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM }
            val songCount = matchupSnapshots.count { it.domain == CalibrationMatchupSnapshotEntity.DOMAIN_SONG }

            CalibrationExportBundle(
                manifest = CalibrationManifest(
                    exportedAtMs = nowMs,
                    totalLibraryTracks = tracks.size,
                    artistMatchupCount = artistCount,
                    albumMatchupCount = albumCount,
                    songMatchupCount = songCount,
                    convergenceSnapshotCount = convergenceSnapshots.size,
                    liveEntityCount = liveEntityMatrix.size,
                    phase3Config = settings.phase3Config,
                ),
                matchupSnapshots = matchupSnapshots,
                convergenceSnapshots = convergenceSnapshots,
                liveConvergenceSnapshot = liveConvergence,
                liveEntityMatrix = liveEntityMatrix,
            )
        }

    suspend fun exportToUri(
        contentResolver: ContentResolver,
        uri: Uri,
        nowMs: Long = System.currentTimeMillis(),
    ): CalibrationExportSummary = withContext(Dispatchers.IO) {
        val bundle = buildBundle(nowMs)
        val rawStream = contentResolver.openOutputStream(uri, "wt")
            ?: throw IllegalStateException("Could not open calibration export file for writing.")
        val counting = CountingOutputStream(rawStream)
        counting.use { out ->
            writeGzipBundle(moshi = moshi, bundle = bundle, outputStream = out)
        }
        CalibrationExportSummary(
            artistMatchups = bundle.manifest.artistMatchupCount,
            albumMatchups = bundle.manifest.albumMatchupCount,
            songMatchups = bundle.manifest.songMatchupCount,
            convergenceSnapshots = bundle.manifest.convergenceSnapshotCount + 1,
            liveEntityRows = bundle.manifest.liveEntityCount,
            compressedBytes = counting.bytesWritten,
        )
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    companion object {
        private const val WINDOW_30D_MS = 30L * 24L * 60L * 60L * 1000L
        private const val WINDOW_90D_MS = 90L * 24L * 60L * 60L * 1000L

        fun writeGzipBundle(
            moshi: Moshi,
            bundle: CalibrationExportBundle,
            outputStream: OutputStream,
        ) {
            val adapter = moshi.adapter(CalibrationExportBundle::class.java)
            GZIPOutputStream(outputStream).sink().buffer().use { sink ->
                adapter.toJson(sink, bundle)
                sink.flush()
            }
        }
    }
}
