package com.example.domain

import android.content.ContentResolver
import android.net.Uri
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.PlayEventEntity
import com.example.data.db.PlaylistSnapshotEntity
import com.example.data.db.RankerDao
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.AppSettingsStore
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink
import okio.source

@JsonClass(generateAdapter = true)
data class RankerBackupPayload(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val exportedAtMs: Long,
    val tierCount: Int? = null,
    val appMode: String = AppSettings.APP_MODE_HIERARCHY,
    val singlePlaylistId: String = "",
    val singlePlaylistSeedStyle: String = AppSettings.SEED_STYLE_NEUTRAL_1500,
    val backgroundSyncMinutes: Int = AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES,
    val sessionMaxBatchTracks: Int? = null,
    val playlistConfig: PlaylistConfig,
    val modifierConfig: ModifierPlaylistConfig,
    val modifierRules: List<com.example.data.store.EloModifierRule>? = null,
    val phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
    val listenMoreConfig: ListenMoreConfig = ListenMoreConfig(),
    val effectiveRotationConfig: EffectiveRotationConfig? = null,
    val favoriteEntitiesConfig: FavoriteEntitiesConfig? = null,
    val tracks: List<TrackEloEntity>,
    val playEvents: List<PlayEventEntity>,
    val rankingSessions: List<RankingSessionEntity>,
    val comparisonLogs: List<ComparisonLogEntity>,
    val playlistSnapshots: List<PlaylistSnapshotEntity> = emptyList(),
    val favoriteEntities: List<FavoriteEntityElo> = emptyList(),
    val entityComparisonLogs: List<EntityComparisonLogEntity> = emptyList(),
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class BackupPreview(
    val payload: RankerBackupPayload,
    val trackCount: Int,
    val playEventCount: Int,
    val sessionCount: Int,
    val comparisonCount: Int,
    val snapshotCount: Int,
    val favoriteEntityCount: Int = 0,
    val exportedAtMs: Long,
)

/**
 * Self-contained versioned JSON Export & Import manager using Android Storage Access Framework (SAF).
 * Streams directly via Okio BufferedSink/BufferedSource to avoid large in-memory String/ByteArray
 * allocations at 12,000+ tracks, and excludes replaceable playlist cache snapshots from exports.
 */
class RankerBackupManager(
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(RankerBackupPayload::class.java)

    suspend fun buildPayload(): RankerBackupPayload = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        RankerBackupPayload(
            schemaVersion = RankerBackupPayload.CURRENT_SCHEMA_VERSION,
            exportedAtMs = System.currentTimeMillis(),
            tierCount = settings.tierCount,
            appMode = settings.appMode,
            singlePlaylistId = settings.singlePlaylistId,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            backgroundSyncMinutes = settings.backgroundSyncMinutes,
            sessionMaxBatchTracks = settings.sessionMaxBatchTracks,
            playlistConfig = settings.playlistConfig,
            modifierConfig = settings.modifierConfig,
            modifierRules = settings.modifierRules,
            phase3Config = settings.phase3Config,
            listenMoreConfig = settings.listenMoreConfig,
            effectiveRotationConfig = settings.effectiveRotationConfig,
            favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
            tracks = rankerDao.getAllTracksOnce(),
            playEvents = rankerDao.getAllPlayEventsOnce(),
            rankingSessions = rankerDao.getAllSessionsOnce(),
            comparisonLogs = rankerDao.getAllComparisonLogsOnce(),
            // Exclude replaceable playlist cache snapshots so exports stay lean at 12k+ tracks
            playlistSnapshots = emptyList(),
            favoriteEntities = rankerDao.getAllFavoriteEntitiesOnce(),
            entityComparisonLogs = rankerDao.getAllEntityComparisonLogsOnce(),
        )
    }

    suspend fun exportToUri(contentResolver: ContentResolver, uri: Uri): RankerBackupPayload =
        withContext(Dispatchers.IO) {
            val payload = buildPayload()
            val stream = contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Could not open output file for writing.")
            stream.sink().buffer().use { sink ->
                adapter.toJson(sink, payload)
                sink.flush()
            }
            payload
        }

    /**
     * Streams the backup JSON directly into a local staging file (for Google Drive upload) and
     * returns the payload alongside its exact serialized byte length.
     */
    suspend fun exportToTempFile(destFile: File): Pair<RankerBackupPayload, Long> =
        withContext(Dispatchers.IO) {
            destFile.parentFile?.mkdirs()
            val payload = buildPayload()
            destFile.sink().buffer().use { sink ->
                adapter.toJson(sink, payload)
                sink.flush()
            }
            payload to destFile.length()
        }

    suspend fun parseAndValidate(contentResolver: ContentResolver, uri: Uri): BackupPreview =
        withContext(Dispatchers.IO) {
            val stream = contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not open selected backup file.")
            stream.use { parseAndValidateStream(it) }
        }

    suspend fun parseAndValidateStream(inputStream: InputStream): BackupPreview =
        withContext(Dispatchers.IO) {
            val payload = try {
                BoundedInputStream(inputStream, MAX_BACKUP_BYTES).source().buffer().use { source ->
                    adapter.fromJson(source)
                }
            } catch (e: BackupTooLargeException) {
                throw IllegalArgumentException(e.message)
            } catch (_: Exception) {
                null
            } ?: throw IllegalArgumentException("Invalid JSON format. Choose a Spotify Ranker backup file.")

            if (payload.schemaVersion != RankerBackupPayload.CURRENT_SCHEMA_VERSION) {
                throw IllegalArgumentException(
                    "Unsupported backup schemaVersion=${payload.schemaVersion}. Expected ${RankerBackupPayload.CURRENT_SCHEMA_VERSION}.",
                )
            }

            for (track in payload.tracks) {
                require(track.trackId.isNotBlank() && track.uri.isNotBlank()) {
                    "Backup contains a track with an empty ID or URI."
                }
                require(
                    track.elo.isFinite() &&
                        track.ratingDeviation.isFinite() &&
                        track.baseElo.isFinite() &&
                        track.modifierDelta.isFinite(),
                ) {
                    "Backup contains non-finite Elo or RD values."
                }
                require(track.currentTier in 1..4) {
                    "Backup contains an invalid tier (${track.currentTier})."
                }
            }

            for (entity in payload.favoriteEntities) {
                require(entity.entityKey.isNotBlank() && entity.displayName.isNotBlank()) {
                    "Backup contains an album/artist entry with an empty key or name."
                }
                require(entity.elo.isFinite() && entity.ratingDeviation.isFinite() && entity.baseElo.isFinite()) {
                    "Backup contains non-finite Album/Artist Elo or RD values."
                }
            }

            BackupPreview(
                payload = payload,
                trackCount = payload.tracks.size,
                playEventCount = payload.playEvents.size,
                sessionCount = payload.rankingSessions.size,
                comparisonCount = payload.comparisonLogs.size,
                snapshotCount = payload.playlistSnapshots.size,
                favoriteEntityCount = payload.favoriteEntities.size,
                exportedAtMs = payload.exportedAtMs,
            )
        }

    suspend fun applyImport(preview: BackupPreview) = withContext(Dispatchers.IO) {
        val payload = preview.payload
        rankerDao.restoreFullBackup(
            tracks = payload.tracks,
            playEvents = payload.playEvents,
            sessions = payload.rankingSessions,
            comparisonLogs = payload.comparisonLogs,
            playlistSnapshots = payload.playlistSnapshots,
            favoriteEntities = payload.favoriteEntities,
            entityComparisonLogs = payload.entityComparisonLogs,
        )
        val resolvedTierCount = payload.tierCount
            ?: if (payload.appMode == AppSettings.APP_MODE_SINGLE_PLAYLIST) 1 else AppSettings.DEFAULT_TIER_COUNT
        settingsStore.updateTierCount(resolvedTierCount)
        settingsStore.updateSinglePlaylistConfig(payload.singlePlaylistId, payload.singlePlaylistSeedStyle)
        settingsStore.updateBackgroundSyncMinutes(payload.backgroundSyncMinutes)
        payload.sessionMaxBatchTracks?.let { settingsStore.setSessionMaxBatchTracks(it) }
        settingsStore.updatePlaylistConfig(payload.playlistConfig)
        settingsStore.updateModifierConfig(payload.modifierConfig)
        settingsStore.updateModifierRules(
            payload.modifierRules ?: com.example.data.store.EloModifierRule.defaultRules(payload.modifierConfig),
        )
        settingsStore.updatePhase3Config(payload.phase3Config)
        settingsStore.updateListenMoreConfig(payload.listenMoreConfig)
        payload.effectiveRotationConfig?.let { settingsStore.updateEffectiveRotationConfig(it) }
        payload.favoriteEntitiesConfig?.let { settingsStore.updateFavoriteEntitiesConfig(it) }
    }

    private class BackupTooLargeException(message: String) : RuntimeException(message)

    private class BoundedInputStream(
        input: InputStream,
        private val maxBytes: Long,
    ) : FilterInputStream(input) {
        private var bytesRead: Long = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                bytesRead++
                checkLimit()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) {
                bytesRead += count
                checkLimit()
            }
            return count
        }

        private fun checkLimit() {
            if (bytesRead > maxBytes) {
                throw BackupTooLargeException("Backup file exceeds the 50 MB safety limit.")
            }
        }
    }

    companion object {
        private const val MAX_BACKUP_BYTES = 50L * 1024L * 1024L // 50 MB
    }
}
