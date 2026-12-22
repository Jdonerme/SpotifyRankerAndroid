package com.example.domain

import android.content.ContentResolver
import android.net.Uri
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.PlayEventEntity
import com.example.data.db.PlaylistSnapshotEntity
import com.example.data.db.RankerDao
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.AppSettingsStore
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@JsonClass(generateAdapter = true)
data class RankerBackupPayload(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val exportedAtMs: Long,
    val appMode: String = AppSettings.APP_MODE_HIERARCHY,
    val playlistConfig: PlaylistConfig,
    val modifierConfig: ModifierPlaylistConfig,
    val phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
    val tracks: List<TrackEloEntity>,
    val playEvents: List<PlayEventEntity>,
    val rankingSessions: List<RankingSessionEntity>,
    val comparisonLogs: List<ComparisonLogEntity>,
    val playlistSnapshots: List<PlaylistSnapshotEntity> = emptyList(),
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
    val exportedAtMs: Long,
)

/**
 * Self-contained versioned JSON Export & Import manager using Android Storage Access Framework (SAF).
 */
class RankerBackupManager(
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(RankerBackupPayload::class.java).indent("  ")

    suspend fun exportToUri(contentResolver: ContentResolver, uri: Uri): RankerBackupPayload =
        withContext(Dispatchers.IO) {
            val settings = settingsStore.current()
            val payload = RankerBackupPayload(
                schemaVersion = RankerBackupPayload.CURRENT_SCHEMA_VERSION,
                exportedAtMs = System.currentTimeMillis(),
                appMode = settings.appMode,
                playlistConfig = settings.playlistConfig,
                modifierConfig = settings.modifierConfig,
                phase3Config = settings.phase3Config,
                tracks = rankerDao.getAllTracksOnce(),
                playEvents = rankerDao.getAllPlayEventsOnce(),
                rankingSessions = rankerDao.getAllSessionsOnce(),
                comparisonLogs = rankerDao.getAllComparisonLogsOnce(),
                playlistSnapshots = rankerDao.getAllSnapshotsOnce(),
            )
            val json = adapter.toJson(payload)
            val stream = contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Could not open output file for writing.")
            stream.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            payload
        }

    suspend fun parseAndValidate(contentResolver: ContentResolver, uri: Uri): BackupPreview =
        withContext(Dispatchers.IO) {
            val stream = contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not open selected backup file.")
            val rawBytes = stream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_BACKUP_BYTES) {
                        throw IllegalArgumentException("Backup file exceeds the 25 MB safety limit.")
                    }
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }

            val json = rawBytes.toString(Charsets.UTF_8)
            val payload = runCatching { adapter.fromJson(json) }.getOrNull()
                ?: throw IllegalArgumentException("Invalid JSON format. Choose a Spotify Ranker backup file.")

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

            BackupPreview(
                payload = payload,
                trackCount = payload.tracks.size,
                playEventCount = payload.playEvents.size,
                sessionCount = payload.rankingSessions.size,
                comparisonCount = payload.comparisonLogs.size,
                snapshotCount = payload.playlistSnapshots.size,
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
        )
        settingsStore.updateAppMode(payload.appMode)
        settingsStore.updatePlaylistConfig(payload.playlistConfig)
        settingsStore.updateModifierConfig(payload.modifierConfig)
        settingsStore.updatePhase3Config(payload.phase3Config)
    }

    companion object {
        private const val MAX_BACKUP_BYTES = 25 * 1024 * 1024 // 25 MB
    }
}
