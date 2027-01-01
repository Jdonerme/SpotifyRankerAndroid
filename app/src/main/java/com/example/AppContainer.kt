package com.example

import android.content.Context
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiStatusTracker
import com.example.data.auth.SpotifyAuthManager
import com.example.data.db.SpotifyRankerDatabase
import com.example.data.drive.GoogleDriveApiClient
import com.example.data.drive.GoogleDriveAuthManager
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AlbumUpgradeStore
import com.example.data.store.AppSettingsStore
import com.example.data.store.AuditResultStore
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.StagedAuditCommitStore
import com.example.domain.CumulativeSyncEngine
import com.example.domain.DriveBackupEngine
import com.example.domain.EffectiveRotationSyncEngine
import com.example.domain.EloSeedingEngine
import com.example.domain.FavoriteEntitySeedingEngine
import com.example.domain.FavoriteEntitySyncEngine
import com.example.domain.LeaderboardRefreshTracker
import com.example.domain.LibrarySyncEventHolder
import com.example.domain.ListenMoreSyncEngine
import com.example.domain.ListeningHistorySyncer
import com.example.domain.ModifierRuleEventHolder
import com.example.domain.PlaylistAuditor
import com.example.domain.RankerBackupManager
import com.example.domain.SingleToAlbumUpgradeEngine
import com.example.domain.StagedAuditCommitEngine
import com.example.domain.SyncForegroundHelper
import com.example.domain.TargetedAlbumSyncHelper
import com.example.domain.Tier1ReorderEngine
import com.example.domain.TierSyncEngine
import com.squareup.moshi.Moshi
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Lightweight manual dependency container keeping constructor injection clean across
 * Activities, ViewModels, and WorkManager CoroutineWorkers.
 */
class AppContainer(context: Context) {
    val applicationContext: Context = context.applicationContext
    private val appContext = applicationContext

    val moshi: Moshi = Moshi.Builder().build()

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val database: SpotifyRankerDatabase = SpotifyRankerDatabase.create(appContext)
    val rankerDao = database.rankerDao()

    val settingsStore: AppSettingsStore = AppSettingsStore(appContext, moshi)

    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val auditResultStore: AuditResultStore = AuditResultStore(
        snapshotFile = File(appContext.filesDir, "audit_snapshot.json"),
        moshi = moshi,
    )

    val spotifyApiStatusTracker: SpotifyApiStatusTracker = SpotifyApiStatusTracker(
        context = appContext,
        onGlobalErrorCleared = {
            appScope.launch {
                runCatching { auditResultStore.clearError() }
            }
        },
    )

    val authManager: SpotifyAuthManager = SpotifyAuthManager(
        context = appContext,
        okHttpClient = okHttpClient,
        moshi = moshi,
        onAuthRestored = { spotifyApiStatusTracker.clearAuthIssues() },
        onAuthExpired = { msg -> spotifyApiStatusTracker.recordAuthExpired(url = null, detailMessage = msg) },
    )

    val cacheStore: PlaylistCacheStore = PlaylistCacheStore(
        cacheDir = File(appContext.filesDir, "playlist_cache"),
        moshi = moshi,
    )

    val snapshotCache: PlaylistSnapshotCache = PlaylistSnapshotCache(
        rankerDao = rankerDao,
        payloadDir = File(appContext.filesDir, "snapshot_payloads"),
        moshi = moshi,
    )

    val playlistCacheCoordinator: com.example.data.store.PlaylistCacheCoordinator =
        com.example.data.store.PlaylistCacheCoordinator(
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
        )

    val mockDataProvider: OfflineMockDataProvider = OfflineMockDataProvider()

    val stagedAuditCommitStore: StagedAuditCommitStore = StagedAuditCommitStore(
        queueFile = File(appContext.filesDir, "staged_audit_edits.json"),
        moshi = moshi,
    )

    val albumUpgradeStore: AlbumUpgradeStore = AlbumUpgradeStore(
        cacheFile = File(appContext.filesDir, "album_upgrade_cache.json"),
        moshi = moshi,
    )

    val sessionProgressStore: com.example.data.store.SessionProgressStore =
        com.example.data.store.SessionProgressStore(
            storeFile = File(appContext.filesDir, "session_progress_v1.json"),
            moshi = moshi,
        )

    val artworkPreloader: com.example.ui.components.ArtworkPreloader =
        com.example.ui.components.ArtworkPreloader(appContext)

    val trackPreviewResolver: com.example.data.api.TrackPreviewResolver =
        com.example.data.api.TrackPreviewResolver(okHttpClient)

    val snippetAudioPlayer: com.example.ui.components.SnippetAudioPlayer =
        com.example.ui.components.SnippetAudioPlayer(appContext, trackPreviewResolver)

    val genreMetadataResolver: com.example.domain.GenreMetadataResolver =
        com.example.domain.GenreMetadataResolver(appContext, okHttpClient, rankerDao)

    val songwriterMetadataResolver: com.example.domain.SongwriterMetadataResolver =
        com.example.domain.SongwriterMetadataResolver(appContext, okHttpClient, rankerDao)

    val apiClient: SpotifyApiClient = SpotifyApiClient(
        okHttpClient = okHttpClient,
        moshi = moshi,
        onWritePermissionDenied = { authManager.flagPermissionUpgradeRequired() },
        waitForNetwork = { timeoutMs ->
            SyncForegroundHelper.waitForInternetCapability(appContext, timeoutMs)
        },
        statusTracker = spotifyApiStatusTracker,
    )

    val librarySyncEventHolder: LibrarySyncEventHolder = LibrarySyncEventHolder()

    val modifierRuleEventHolder: ModifierRuleEventHolder = ModifierRuleEventHolder()

    val leaderboardRefreshTracker: LeaderboardRefreshTracker = LeaderboardRefreshTracker()

    val stagedAuditCommitEngine: StagedAuditCommitEngine = StagedAuditCommitEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        stagedStore = stagedAuditCommitStore,
        rankerDao = rankerDao,
        albumUpgradeStore = albumUpgradeStore,
    )

    val singleToAlbumUpgradeEngine: SingleToAlbumUpgradeEngine = SingleToAlbumUpgradeEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        rankerDao = rankerDao,
        albumUpgradeStore = albumUpgradeStore,
    )

    val targetedAlbumSyncHelper: TargetedAlbumSyncHelper = TargetedAlbumSyncHelper(
        apiClient = apiClient,
        rankerDao = rankerDao,
        albumUpgradeStore = albumUpgradeStore,
        upgradeEngine = singleToAlbumUpgradeEngine,
    )

    val albumSwapPlanner: com.example.domain.AlbumSwapPlanner = com.example.domain.AlbumSwapPlanner(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val playlistAuditor: PlaylistAuditor = PlaylistAuditor(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
    )

    val cumulativeSyncEngine: CumulativeSyncEngine = CumulativeSyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        settingsStore = settingsStore,
    )

    val eloSeedingEngine: EloSeedingEngine = EloSeedingEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val onboardingSetupEngine: com.example.domain.OnboardingSetupEngine =
        com.example.domain.OnboardingSetupEngine(
            apiClient = apiClient,
            authManager = authManager,
            settingsStore = settingsStore,
            eloSeedingEngine = eloSeedingEngine,
            leaderboardRefreshTracker = leaderboardRefreshTracker,
        )

    val librarySyncEngine: com.example.domain.LibrarySyncEngine = com.example.domain.LibrarySyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
        targetedAlbumSyncHelper = targetedAlbumSyncHelper,
    )

    val favoriteEntitySeedingEngine: FavoriteEntitySeedingEngine = FavoriteEntitySeedingEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val favoriteEntitySyncEngine: FavoriteEntitySyncEngine = FavoriteEntitySyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        stagedStore = stagedAuditCommitStore,
        rankerDao = rankerDao,
    )

    val backupManager: RankerBackupManager = RankerBackupManager(
        rankerDao = rankerDao,
        settingsStore = settingsStore,
        moshi = moshi,
    )

    val calibrationRecorder: com.example.domain.CalibrationRecorder = com.example.domain.CalibrationRecorder(
        rankerDao = rankerDao,
        settingsStore = settingsStore,
        moshi = moshi,
    )

    val calibrationExportManager: com.example.domain.CalibrationExportManager =
        com.example.domain.CalibrationExportManager(
            rankerDao = rankerDao,
            settingsStore = settingsStore,
            moshi = moshi,
        )

    val listeningHistorySyncer: ListeningHistorySyncer = ListeningHistorySyncer(
        apiClient = apiClient,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
        settingsStore = settingsStore,
        sessionProgressStore = sessionProgressStore,
    )

    val tierSyncEngine: TierSyncEngine = TierSyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val tier1ReorderEngine: Tier1ReorderEngine = Tier1ReorderEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val listenMoreSyncEngine: ListenMoreSyncEngine = ListenMoreSyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val effectiveRotationSyncEngine: EffectiveRotationSyncEngine = EffectiveRotationSyncEngine(
        apiClient = apiClient,
        cacheStore = cacheStore,
        snapshotCache = snapshotCache,
        mockDataProvider = mockDataProvider,
        rankerDao = rankerDao,
    )

    val googleDriveAuthManager: GoogleDriveAuthManager = GoogleDriveAuthManager()

    val googleDriveApiClient: GoogleDriveApiClient = GoogleDriveApiClient(
        okHttpClient = okHttpClient,
        moshi = moshi,
    )

    val driveBackupEngine: DriveBackupEngine = DriveBackupEngine(
        context = appContext,
        apiClient = googleDriveApiClient,
        backupManager = backupManager,
        rankerDao = rankerDao,
        settingsStore = settingsStore,
    )
}
