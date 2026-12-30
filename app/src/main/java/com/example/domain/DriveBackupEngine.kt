package com.example.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.db.RankerDao
import com.example.data.drive.DriveBackupFile
import com.example.data.drive.GoogleDriveApiClient
import com.example.data.store.AppSettingsStore
import com.example.data.store.DriveBackupConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class NetworkBackupStatus(
    val isOnline: Boolean,
    val isUnmeteredWifi: Boolean,
)

data class StagedDriveBackup(
    val tempFile: File,
    val fileName: String,
    val sizeBytes: Long,
    val trackCount: Int,
    val playEventCount: Int,
    val dataVersionMs: Long,
    val isAutoTrigger: Boolean,
    val networkStatus: NetworkBackupStatus,
    val warnOnCellular: Boolean,
    val largeFilePromptMb: Int,
) {
    val triggersNonWifiPrompt: Boolean
        get() = warnOnCellular && !networkStatus.isUnmeteredWifi

    val triggersLargeFilePrompt: Boolean
        get() = !networkStatus.isUnmeteredWifi &&
            sizeBytes >= largeFilePromptMb.toLong() * DriveBackupEngine.BYTES_PER_MB

    val needsUserConfirmation: Boolean
        get() = triggersNonWifiPrompt || triggersLargeFilePrompt
}

data class DriveBackupUploadResult(
    val uploadedFile: DriveBackupFile,
    val prunedOldCount: Int,
    val totalRemoteCount: Int,
    val usedMockData: Boolean,
)

data class DriveRetentionPlan(
    val keptFiles: List<DriveBackupFile>,
    val filesToDelete: List<DriveBackupFile>,
    val monthlyArchiveIds: Set<String>,
)

/**
 * Coordinates automatic daily Google Drive JSON backups, Wi-Fi & large-file guardrails,
 * remote 30-day + 1-per-month retention pruning, cloud restore, and local Mock Drive testing.
 */
class DriveBackupEngine(
    private val context: Context,
    private val apiClient: GoogleDriveApiClient,
    private val backupManager: RankerBackupManager,
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
) {
    private val mockDriveDir: File
        get() = File(context.filesDir, "mock_drive_backups")

    private val stagingFile: File
        get() = File(context.cacheDir, "spotify_ranker_drive_staging.json.gz")

    fun checkNetworkStatus(): NetworkBackupStatus {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkBackupStatus(isOnline = true, isUnmeteredWifi = false)
        val active = cm.activeNetwork ?: return NetworkBackupStatus(isOnline = false, isUnmeteredWifi = false)
        val caps = cm.getNetworkCapabilities(active)
            ?: return NetworkBackupStatus(isOnline = false, isUnmeteredWifi = false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isNotMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            !cm.isActiveNetworkMetered
        return NetworkBackupStatus(
            isOnline = hasInternet,
            isUnmeteredWifi = hasInternet && isWifi && isNotMetered,
        )
    }

    suspend fun isEligibleForDailyAutoBackup(nowMs: Long = System.currentTimeMillis()): Boolean {
        val settings = settingsStore.current()
        val config = settings.driveBackupConfig.sanitized()
        if (!config.isConnected || !config.autoBackupEnabled) return false

        val trackCount = rankerDao.getTrackCountOnce()
        val latestChangeMs = rankerDao.getLatestDataChangeTimestampMs() ?: 0L
        return shouldRunDailyAutoBackup(
            config = config,
            trackCount = trackCount,
            latestDataChangeMs = latestChangeMs,
            nowMs = nowMs,
        )
    }

    /**
     * Serializes the current database to a local staging file so the app knows the exact byte size
     * before asking the user about cellular usage or large-file uploads.
     */
    suspend fun stageBackup(
        isAutoTrigger: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): StagedDriveBackup = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        val config = settings.driveBackupConfig.sanitized()
        val (payload, sizeBytes) = backupManager.exportToTempFile(stagingFile)
        val dataVersionMs = rankerDao.getLatestDataChangeTimestampMs() ?: nowMs
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        val fileName = "spotify-ranker-$stamp.json.gz"
        val networkStatus = if (settings.mockDevModeEnabled) {
            // In Mock Dev Mode, still honor real device Wi-Fi state so users can test cellular prompts
            val real = checkNetworkStatus()
            real.copy(isOnline = true)
        } else {
            checkNetworkStatus()
        }

        StagedDriveBackup(
            tempFile = stagingFile,
            fileName = fileName,
            sizeBytes = sizeBytes,
            trackCount = payload.tracks.size,
            playEventCount = payload.playEvents.size,
            dataVersionMs = dataVersionMs,
            isAutoTrigger = isAutoTrigger,
            networkStatus = networkStatus,
            warnOnCellular = config.warnOnCellular,
            largeFilePromptMb = config.largeFilePromptMb,
        )
    }

    fun cleanupStagedFile(staged: StagedDriveBackup?) {
        runCatching { staged?.tempFile?.delete() }
    }

    suspend fun uploadStagedBackup(
        staged: StagedDriveBackup,
        accessToken: String,
        mockDevModeEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): DriveBackupUploadResult = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        val config = settings.driveBackupConfig.sanitized()
        try {
            if (mockDevModeEnabled) {
                mockDriveDir.mkdirs()
                val dest = File(mockDriveDir, staged.fileName)
                staged.tempFile.copyTo(dest, overwrite = true)
                dest.setLastModified(nowMs)

                val uploaded = DriveBackupFile(
                    id = "mock_${dest.name}",
                    name = dest.name,
                    createdTimeMs = nowMs,
                    sizeBytes = dest.length(),
                )
                val allMockFiles = listMockDriveFiles()
                val retention = planRetentionPruning(allMockFiles, nowMs = nowMs)
                var pruned = 0
                for (old in retention.filesToDelete) {
                    val target = File(mockDriveDir, old.name)
                    if (target.exists() && target.delete()) pruned += 1
                }
                val note = buildBackupNote(staged.sizeBytes, pruned, staged.isAutoTrigger, usedMock = true)
                settingsStore.recordDriveBackupResult(
                    folderId = MOCK_FOLDER_ID,
                    backedUpAtMs = nowMs,
                    sizeBytes = uploaded.sizeBytes,
                    fileName = uploaded.name,
                    dataVersionMs = staged.dataVersionMs,
                    note = note,
                    email = config.connectedEmail ?: MOCK_EMAIL,
                )
                DriveBackupUploadResult(
                    uploadedFile = uploaded,
                    prunedOldCount = pruned,
                    totalRemoteCount = retention.keptFiles.size,
                    usedMockData = true,
                )
            } else {
                val email = config.connectedEmail ?: runCatching { apiClient.fetchUserEmail(accessToken) }.getOrNull()
                val folderId = apiClient.findOrCreateBackupFolder(
                    accessToken = accessToken,
                    cachedFolderId = config.folderId,
                )
                val uploaded = apiClient.uploadJsonBackup(
                    accessToken = accessToken,
                    folderId = folderId,
                    fileName = staged.fileName,
                    jsonFile = staged.tempFile,
                )
                val allFiles = runCatching {
                    apiClient.listBackupFiles(accessToken, folderId)
                }.getOrElse { listOf(uploaded) }

                val retention = planRetentionPruning(allFiles, nowMs = nowMs)
                var pruned = 0
                for (old in retention.filesToDelete) {
                    val deleted = runCatching {
                        apiClient.deleteFile(accessToken, old.id)
                        true
                    }.getOrDefault(false)
                    if (deleted) pruned += 1
                }

                val note = buildBackupNote(uploaded.sizeBytes, pruned, staged.isAutoTrigger, usedMock = false)
                settingsStore.recordDriveBackupResult(
                    folderId = folderId,
                    backedUpAtMs = nowMs,
                    sizeBytes = uploaded.sizeBytes,
                    fileName = uploaded.name,
                    dataVersionMs = staged.dataVersionMs,
                    note = note,
                    email = email,
                )
                DriveBackupUploadResult(
                    uploadedFile = uploaded,
                    prunedOldCount = pruned,
                    totalRemoteCount = retention.keptFiles.size,
                    usedMockData = false,
                )
            }
        } finally {
            cleanupStagedFile(staged)
        }
    }

    suspend fun verifyConnectionAndFolder(
        accessToken: String,
        mockDevModeEnabled: Boolean,
    ): Pair<String?, String> = withContext(Dispatchers.IO) {
        if (mockDevModeEnabled) {
            mockDriveDir.mkdirs()
            settingsStore.updateDriveConnection(
                isConnected = true,
                email = MOCK_EMAIL,
                folderId = MOCK_FOLDER_ID,
            )
            MOCK_EMAIL to MOCK_FOLDER_ID
        } else {
            val currentConfig = settingsStore.current().driveBackupConfig.sanitized()
            val email = runCatching { apiClient.fetchUserEmail(accessToken) }.getOrNull()
                ?: currentConfig.connectedEmail
            val folderId = apiClient.findOrCreateBackupFolder(
                accessToken = accessToken,
                cachedFolderId = currentConfig.folderId,
            )
            settingsStore.updateDriveConnection(
                isConnected = true,
                email = email,
                folderId = folderId,
            )
            email to folderId
        }
    }

    suspend fun listRemoteBackups(
        accessToken: String,
        mockDevModeEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DriveBackupFile> = withContext(Dispatchers.IO) {
        val rawFiles = if (mockDevModeEnabled) {
            listMockDriveFiles()
        } else {
            val config = settingsStore.current().driveBackupConfig.sanitized()
            val folderId = apiClient.findOrCreateBackupFolder(
                accessToken = accessToken,
                cachedFolderId = config.folderId,
            )
            if (folderId != config.folderId) {
                settingsStore.updateDriveConnection(
                    isConnected = true,
                    email = config.connectedEmail,
                    folderId = folderId,
                )
            }
            apiClient.listBackupFiles(accessToken, folderId)
        }
        val retention = planRetentionPruning(rawFiles, nowMs = nowMs)
        rawFiles.map { file ->
            file.copy(isMonthlyArchive = file.id in retention.monthlyArchiveIds)
        }
    }

    suspend fun downloadAndValidateBackup(
        accessToken: String,
        file: DriveBackupFile,
        mockDevModeEnabled: Boolean,
    ): BackupPreview = withContext(Dispatchers.IO) {
        if (mockDevModeEnabled) {
            val localFile = resolveSafeMockFile(file.name)
                ?: throw IllegalArgumentException("Invalid mock Drive backup filename.")
            if (!localFile.exists()) {
                throw IllegalStateException("Mock Drive backup file is no longer present.")
            }
            localFile.inputStream().use { stream ->
                backupManager.parseAndValidateStream(stream)
            }
        } else {
            apiClient.downloadBackupStream(accessToken, file.id) { stream ->
                backupManager.parseAndValidateStream(stream)
            }
        }
    }

    private fun resolveSafeMockFile(fileName: String): File? {
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) return null
        val baseCanonical = mockDriveDir.canonicalFile
        val candidate = File(baseCanonical, fileName).canonicalFile
        return candidate.takeIf { it.parentFile == baseCanonical }
    }

    private fun listMockDriveFiles(): List<DriveBackupFile> {
        val dir = mockDriveDir
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            .orEmpty()
            .filter { it.isFile && (it.name.endsWith(".json.gz") || it.name.endsWith(".json")) }
            .map { file ->
                DriveBackupFile(
                    id = "mock_${file.name}",
                    name = file.name,
                    createdTimeMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                    sizeBytes = file.length(),
                )
            }
            .sortedByDescending { it.createdTimeMs }
    }

    private fun buildBackupNote(
        sizeBytes: Long,
        prunedCount: Int,
        isAuto: Boolean,
        usedMock: Boolean,
    ): String {
        val prefix = if (isAuto) "Auto-backed up" else "Backed up"
        val sizeText = formatFileSize(sizeBytes)
        val prunedText = if (prunedCount > 0) " · pruned $prunedCount old" else ""
        val mockTag = if (usedMock) " · Mock" else ""
        return "$prefix $sizeText$prunedText$mockTag"
    }

    companion object {
        const val RETENTION_RECENT_DAYS = 30
        const val BYTES_PER_MB = 1024L * 1024L
        private const val MS_PER_DAY = 86_400_000L
        const val MOCK_EMAIL = "mock.curator@gmail.com"
        const val MOCK_FOLDER_ID = "mock_drive_folder_spotify_ranker"

        /**
         * Pure retention planner:
         * - Retains EVERY backup created within the past `retentionDays` (default 30 days).
         * - For backups older than `retentionDays`, groups by calendar month (`YYYY-MM` UTC),
         *   retains ONLY the earliest (first) backup from each month, and marks all other older
         *   backups in that month for deletion.
         */
        fun planRetentionPruning(
            files: List<DriveBackupFile>,
            nowMs: Long,
            retentionDays: Int = RETENTION_RECENT_DAYS,
        ): DriveRetentionPlan {
            if (files.isEmpty()) {
                return DriveRetentionPlan(emptyList(), emptyList(), emptySet())
            }
            val recentCutoffMs = nowMs - retentionDays.coerceAtLeast(1).toLong() * MS_PER_DAY
            val recentKeep = mutableListOf<DriveBackupFile>()
            val olderByMonth = linkedMapOf<String, MutableList<DriveBackupFile>>()

            for (file in files) {
                if (file.createdTimeMs >= recentCutoffMs) {
                    recentKeep.add(file)
                } else {
                    val monthKey = formatYearMonthUtc(file.createdTimeMs)
                    olderByMonth.getOrPut(monthKey) { mutableListOf() }.add(file)
                }
            }

            val monthlyKeep = mutableListOf<DriveBackupFile>()
            val monthlyArchiveIds = HashSet<String>()
            val toDelete = mutableListOf<DriveBackupFile>()

            for ((_, monthFiles) in olderByMonth) {
                val chronological = monthFiles.sortedWith(
                    compareBy<DriveBackupFile> { it.createdTimeMs }
                        .thenBy { it.name }
                        .thenBy { it.id },
                )
                val earliest = chronological.first()
                monthlyKeep.add(earliest.copy(isMonthlyArchive = true))
                monthlyArchiveIds.add(earliest.id)
                for (i in 1 until chronological.size) {
                    toDelete.add(chronological[i])
                }
            }

            val keptAll = (recentKeep + monthlyKeep).sortedByDescending { it.createdTimeMs }
            val deleteAll = toDelete.sortedBy { it.createdTimeMs }
            return DriveRetentionPlan(
                keptFiles = keptAll,
                filesToDelete = deleteAll,
                monthlyArchiveIds = monthlyArchiveIds,
            )
        }

        /**
         * Pure daily dirty-check predicate: runs at most once per local calendar day on app open,
         * and ONLY if the database is non-empty and has changed since the last cloud snapshot.
         */
        fun shouldRunDailyAutoBackup(
            config: DriveBackupConfig,
            trackCount: Int,
            latestDataChangeMs: Long,
            nowMs: Long,
            timeZone: TimeZone = TimeZone.getDefault(),
        ): Boolean {
            if (!config.isConnected || !config.autoBackupEnabled || trackCount <= 0) return false
            val todayKey = formatDayKey(nowMs, timeZone)
            if (config.lastPromptedDayKey == todayKey) return false
            val lastBackupMs = config.lastBackupAtMs
            if (lastBackupMs != null && formatDayKey(lastBackupMs, timeZone) == todayKey) {
                return false
            }
            val lastBackedUpVersion = config.lastBackedUpDataVersionMs ?: 0L
            if (lastBackupMs != null && latestDataChangeMs <= lastBackedUpVersion) {
                return false
            }
            return true
        }

        fun formatDayKey(
            epochMs: Long,
            timeZone: TimeZone = TimeZone.getDefault(),
        ): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            this.timeZone = timeZone
        }.format(Date(epochMs))

        fun formatYearMonthUtc(epochMs: Long): String =
            SimpleDateFormat("yyyy-MM", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(epochMs))

        fun formatFileSize(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
            val mb = kb / 1024.0
            return String.format(Locale.US, "%.1f MB", mb)
        }
    }
}
