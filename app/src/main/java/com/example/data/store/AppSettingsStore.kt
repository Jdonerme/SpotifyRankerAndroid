package com.example.data.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "spotify_ranker_settings",
)

data class AppSettings(
    val clientId: String = "",
    val tierCount: Int = DEFAULT_TIER_COUNT,
    val appMode: String = APP_MODE_HIERARCHY,
    val singlePlaylistId: String = "",
    val singlePlaylistSeedStyle: String = SEED_STYLE_NEUTRAL_1500,
    val backgroundSyncMinutes: Int = DEFAULT_BACKGROUND_SYNC_MINUTES,
    val playlistConfig: PlaylistConfig = PlaylistConfig(),
    val modifierConfig: ModifierPlaylistConfig = ModifierPlaylistConfig(),
    val modifierRules: List<EloModifierRule> = EloModifierRule.defaultRules(),
    val phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
    val listenMoreConfig: ListenMoreConfig = ListenMoreConfig(),
    val effectiveRotationConfig: EffectiveRotationConfig = EffectiveRotationConfig(),
    val favoriteEntitiesConfig: FavoriteEntitiesConfig = FavoriteEntitiesConfig(),
    val driveBackupConfig: DriveBackupConfig = DriveBackupConfig(),
    val cacheModeEnabled: Boolean = false,
    val stageEditsEnabled: Boolean = false,
    val skipLikedSongsAudit: Boolean = false,
    val auditTiersOnly: Boolean = false,
    val mockDevModeEnabled: Boolean = false,
    val freezeLocalDb: Boolean = false,
    val showSecondaryStats: Boolean = false,
    val recentlyPlayedAfterCursorMs: Long? = null,
    val lastHistorySyncMs: Long? = null,
    val offlineNotificationLoggerEnabled: Boolean = true,
    val lastOfflinePlayLoggedMs: Long? = null,
    val lastOfflinePlayTitle: String? = null,
    val activeRankingSessionId: String? = null,
    val orderSessionAnchorCount: Int = DEFAULT_ORDER_SESSION_ANCHOR_COUNT,
    val sessionMaxBatchTracks: Int = DEFAULT_SESSION_MAX_BATCH_TRACKS,
    val hasCompletedOnboarding: Boolean = false,
    val prunedSongComparisonsCount: Int = 0,
    val prunedAlbumComparisonsCount: Int = 0,
    val prunedArtistComparisonsCount: Int = 0,
    val calibrationRecordingEnabled: Boolean = false,
    val includeCalibrationInBackups: Boolean = false,
    val lastConvergenceSnapshotAtMs: Long? = null,
    val comparisonsSinceConvergenceSnapshot: Int = 0,
) {
    /** Selecting 1 playlist tier automatically operates in Single-Playlist Mode. */
    val isSinglePlaylistMode: Boolean
        get() = tierCount <= 1

    /** When in 1-tier (Single-Playlist) mode, uses Tier 1's playlist ID (falling back to legacy singlePlaylistId). */
    val effectiveSinglePlaylistId: String
        get() = playlistConfig.sanitized().tier1Id.ifBlank { sanitizePlaylistId(singlePlaylistId) }

    /**
     * Resolves the Spotify Client ID to use for PKCE login: prefers an explicit user override if valid,
     * otherwise falls back seamlessly to the app's build-time `BuildConfig.SPOTIFY_CLIENT_ID` secret
     * so end users never have to handle developer credentials.
     */
    val effectiveClientId: String
        get() {
            val userOverride = sanitizeClientId(clientId)
            if (isValidSpotifyClientId(userOverride)) return userOverride
            val builtIn = sanitizeClientId(BuildConfig.SPOTIFY_CLIENT_ID)
            if (isValidSpotifyClientId(builtIn)) return builtIn
            return userOverride
        }

    val hasBuiltInClientId: Boolean
        get() = isValidSpotifyClientId(sanitizeClientId(BuildConfig.SPOTIFY_CLIENT_ID))

    /** True when the user has already configured at least one tier or single playlist. */
    val hasAnyConfiguredPlaylist: Boolean
        get() {
            val p = playlistConfig.sanitized()
            return p.tier1Id.isNotBlank() ||
                p.tier2Id.isNotBlank() ||
                p.tier3Id.isNotBlank() ||
                p.tier4Id.isNotBlank() ||
                sanitizePlaylistId(singlePlaylistId).isNotBlank()
        }

    companion object {
        const val DEFAULT_TIER_COUNT = 4

        const val APP_MODE_HIERARCHY = "HIERARCHY"
        const val APP_MODE_SINGLE_PLAYLIST = "SINGLE_PLAYLIST"

        const val SEED_STYLE_NEUTRAL_1500 = "NEUTRAL_1500"
        const val SEED_STYLE_PLAYLIST_ORDER = "PLAYLIST_ORDER"

        const val DEFAULT_BACKGROUND_SYNC_MINUTES = 30

        val BACKGROUND_SYNC_OPTIONS: List<Pair<Int, String>> = listOf(
            30 to "30m",
            60 to "1h",
            360 to "6h",
            1440 to "1d",
            0 to "Off",
        )

        fun normalizeBackgroundSyncMinutes(minutes: Int): Int = when {
            minutes <= 0 -> 0
            minutes <= 45 -> 30
            minutes <= 180 -> 60
            minutes <= 720 -> 360
            else -> 1440
        }

        const val DEFAULT_ORDER_SESSION_ANCHOR_COUNT = 0
        const val MAX_ORDER_SESSION_ANCHOR_COUNT = 2

        val ORDER_SESSION_ANCHOR_OPTIONS: List<Pair<Int, String>> = listOf(
            0 to "Off",
            1 to "1 Anchor",
            2 to "2 Anchors",
        )

        fun normalizeOrderSessionAnchorCount(count: Int): Int =
            count.coerceIn(0, MAX_ORDER_SESSION_ANCHOR_COUNT)

        const val MIN_SESSION_MAX_BATCH_TRACKS = 10
        const val MAX_SESSION_MAX_BATCH_TRACKS = 100
        const val DEFAULT_SESSION_MAX_BATCH_TRACKS = 35

        val SESSION_MAX_BATCH_PRESETS: List<Pair<Int, String>> = listOf(
            20 to "20",
            35 to "35 (Default)",
            50 to "50",
        )

        fun normalizeSessionMaxBatchTracks(limit: Int): Int =
            limit.coerceIn(MIN_SESSION_MAX_BATCH_TRACKS, MAX_SESSION_MAX_BATCH_TRACKS)

        fun formatSyncInterval(minutes: Int): String = when {
            minutes <= 0 -> "Off"
            minutes % 1440 == 0 -> "${minutes / 1440}d"
            minutes % 60 == 0 -> "${minutes / 60}h"
            else -> "${minutes}m"
        }
    }
}

class AppSettingsStore(
    private val context: Context,
    moshi: Moshi = Moshi.Builder().build(),
) {
    private val modifierListAdapter = moshi.adapter<List<EloModifierRule>>(
        Types.newParameterizedType(List::class.java, EloModifierRule::class.java),
    )

    private object Keys {
        val CLIENT_ID = stringPreferencesKey("spotify_client_id")
        val TIER_COUNT = intPreferencesKey("active_tier_count")
        val APP_MODE = stringPreferencesKey("app_mode")
        val SINGLE_PLAYLIST_ID = stringPreferencesKey("single_playlist_id")
        val SINGLE_PLAYLIST_SEED_STYLE = stringPreferencesKey("single_playlist_seed_style")
        val BACKGROUND_SYNC_MINUTES = intPreferencesKey("background_sync_minutes")

        val TIER_1_ID = stringPreferencesKey("playlist_tier_1")
        val TIER_2_ID = stringPreferencesKey("playlist_tier_2")
        val TIER_3_ID = stringPreferencesKey("playlist_tier_3")
        val TIER_4_ID = stringPreferencesKey("playlist_tier_4")
        val CUM_12_ID = stringPreferencesKey("playlist_cum_12")
        val CUM_13_ID = stringPreferencesKey("playlist_cum_13")

        val MOD_PROMOTE_ID = stringPreferencesKey("mod_promote")
        val MOD_RANK_TODO_ID = stringPreferencesKey("mod_rank_todo")
        val MOD_HISTORIC_ID = stringPreferencesKey("mod_historic_favorites")
        val MOD_LISTEN_MORE_ID = stringPreferencesKey("mod_listen_more")
        val MOD_DEMOTE_ID = stringPreferencesKey("mod_demote")
        val MODIFIER_RULES_JSON = stringPreferencesKey("elo_modifier_rules_json")

        val CACHE_MODE_ENABLED = booleanPreferencesKey("developer_cache_mode")
        val STAGE_EDITS_ENABLED = booleanPreferencesKey("stage_edits_enabled")
        val SKIP_LIKED_SONGS_AUDIT = booleanPreferencesKey("skip_liked_songs_audit")
        val AUDIT_TIERS_ONLY = booleanPreferencesKey("audit_tiers_only")
        val MOCK_DEV_MODE_ENABLED = booleanPreferencesKey("offline_mock_dev_mode")
        val FREEZE_LOCAL_DB = booleanPreferencesKey("freeze_local_db")
        val SHOW_SECONDARY_STATS = booleanPreferencesKey("leaderboard_show_secondary_stats")

        val P3_W1 = doublePreferencesKey("phase3_w1")
        val P3_W2 = doublePreferencesKey("phase3_w2")
        val P3_REDISCOVERY_BOOST = doublePreferencesKey("phase3_rediscovery_boost")
        val P3_LOSS_SHIELD_PCT = doublePreferencesKey("phase3_loss_shield_pct")
        val P3_OVERPLAY_THRESHOLD = intPreferencesKey("phase3_overplay_threshold")
        val P3_EAR_FATIGUE_WINDOW_DAYS = intPreferencesKey("phase3_ear_fatigue_window_days")
        val P3_RECENT_BOOST_WINDOW_DAYS = intPreferencesKey("phase3_recent_boost_window_days")
        val P3_TIME_DECAY_RATIO = doublePreferencesKey("phase3_time_decay_ratio")
        val P3_BOOST_CURVE_TYPE = stringPreferencesKey("phase3_boost_curve_type")
        val P3_T1_BOUNDARY = doublePreferencesKey("phase3_t1_boundary")
        val P3_T2_BOUNDARY = doublePreferencesKey("phase3_t2_boundary")
        val P3_T3_BOUNDARY = doublePreferencesKey("phase3_t3_boundary")
        val P3_HYSTERESIS = doublePreferencesKey("phase3_hysteresis")
        val P3_MIN_MATCHES = intPreferencesKey("phase3_min_matches")

        val LM_TARGET_PLAYLIST_ID = stringPreferencesKey("listen_more_target_playlist_id")
        val LM_TARGET_SIZE = intPreferencesKey("listen_more_target_size")
        val LM_MIN_ELO = doublePreferencesKey("listen_more_min_elo")
        val LM_NEGLECTED_DAYS = intPreferencesKey("listen_more_neglected_days")
        val LM_GRADUATE_PLAYS = intPreferencesKey("listen_more_graduate_plays")

        val EFF_ROT_TARGET_PLAYLIST_ID = stringPreferencesKey("effective_rotation_target_playlist_id")
        val EFF_ROT_TOP_N = intPreferencesKey("effective_rotation_top_n")

        val FAV_ALBUMS_PLAYLIST_ID = stringPreferencesKey("favorite_albums_playlist_id")
        val FAV_ARTISTS_PLAYLIST_ID = stringPreferencesKey("favorite_artists_playlist_id")
        val FAV_MIN_SONGS_ALBUM = intPreferencesKey("favorite_min_songs_album")
        val FAV_MIN_SONGS_ARTIST = intPreferencesKey("favorite_min_songs_artist")
        val FAV_MIN_MATCHES_SUGGESTION = intPreferencesKey("favorite_min_matches_suggestion")
        val FAV_SUGGESTION_HYSTERESIS = doublePreferencesKey("favorite_suggestion_hysteresis_elo")

        val DRIVE_CONNECTED = booleanPreferencesKey("drive_backup_connected")
        val DRIVE_EMAIL = stringPreferencesKey("drive_backup_email")
        val DRIVE_FOLDER_ID = stringPreferencesKey("drive_backup_folder_id")
        val DRIVE_AUTO_ENABLED = booleanPreferencesKey("drive_backup_auto_enabled")
        val DRIVE_WARN_CELLULAR = booleanPreferencesKey("drive_backup_warn_cellular")
        val DRIVE_LARGE_PROMPT_MB = intPreferencesKey("drive_backup_large_prompt_mb")
        val DRIVE_LAST_BACKUP_MS = longPreferencesKey("drive_backup_last_at_ms")
        val DRIVE_LAST_SIZE_BYTES = longPreferencesKey("drive_backup_last_size_bytes")
        val DRIVE_LAST_FILE_NAME = stringPreferencesKey("drive_backup_last_file_name")
        val DRIVE_LAST_DATA_VERSION_MS = longPreferencesKey("drive_backup_last_data_version_ms")
        val DRIVE_LAST_PROMPTED_DAY = stringPreferencesKey("drive_backup_last_prompted_day")
        val DRIVE_LAST_NOTE = stringPreferencesKey("drive_backup_last_note")

        val RECENTLY_PLAYED_AFTER_CURSOR = longPreferencesKey("recently_played_after_cursor")
        val LAST_HISTORY_SYNC_MS = longPreferencesKey("last_history_sync_ms")

        val OFFLINE_NOTIFICATION_LOGGER_ENABLED = booleanPreferencesKey("offline_notification_logger_enabled")
        val LAST_OFFLINE_PLAY_LOGGED_MS = longPreferencesKey("last_offline_play_logged_ms")
        val LAST_OFFLINE_PLAY_TITLE = stringPreferencesKey("last_offline_play_title")
        val ACTIVE_RANKING_SESSION_ID = stringPreferencesKey("active_ranking_session_id")
        val ORDER_SESSION_ANCHOR_COUNT = intPreferencesKey("order_session_anchor_count")
        val SESSION_MAX_BATCH_TRACKS = intPreferencesKey("session_max_batch_tracks")
        val HAS_COMPLETED_ONBOARDING = booleanPreferencesKey("has_completed_onboarding")
        val PRUNED_SONG_COMPARISONS_COUNT = intPreferencesKey("pruned_song_comparisons_count")
        val PRUNED_ALBUM_COMPARISONS_COUNT = intPreferencesKey("pruned_album_comparisons_count")
        val PRUNED_ARTIST_COMPARISONS_COUNT = intPreferencesKey("pruned_artist_comparisons_count")
        val CALIBRATION_RECORDING_ENABLED = booleanPreferencesKey("calibration_recording_enabled")
        val INCLUDE_CALIBRATION_IN_BACKUPS = booleanPreferencesKey("include_calibration_in_backups")
        val LAST_CONVERGENCE_SNAPSHOT_AT_MS = longPreferencesKey("last_convergence_snapshot_at_ms")
        val COMPARISONS_SINCE_CONVERGENCE_SNAPSHOT = intPreferencesKey("comparisons_since_convergence_snapshot")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val storedAppMode = prefs[Keys.APP_MODE] ?: AppSettings.APP_MODE_HIERARCHY
        val resolvedTierCount = (
            prefs[Keys.TIER_COUNT]
                ?: if (storedAppMode == AppSettings.APP_MODE_SINGLE_PLAYLIST) 1 else AppSettings.DEFAULT_TIER_COUNT
            ).coerceIn(1, 4)

        val legacyModifiers = ModifierPlaylistConfig(
            promoteId = prefs[Keys.MOD_PROMOTE_ID] ?: ModifierPlaylistConfig.DEFAULT_PROMOTE_ID,
            rankTodoId = prefs[Keys.MOD_RANK_TODO_ID] ?: ModifierPlaylistConfig.DEFAULT_RANK_TODO_ID,
            historicFavoritesId = prefs[Keys.MOD_HISTORIC_ID]
                ?: ModifierPlaylistConfig.DEFAULT_HISTORIC_FAVORITES_ID,
            listenMoreId = prefs[Keys.MOD_LISTEN_MORE_ID]
                ?: ModifierPlaylistConfig.DEFAULT_LISTEN_MORE_ID,
            demoteId = prefs[Keys.MOD_DEMOTE_ID] ?: ModifierPlaylistConfig.DEFAULT_DEMOTE_ID,
        )

        val resolvedRules = EloModifierRule.sortByEloDelta(
            prefs[Keys.MODIFIER_RULES_JSON]?.let { rawJson ->
                runCatching { modifierListAdapter.fromJson(rawJson) }.getOrNull()
            } ?: EloModifierRule.defaultRules(legacyModifiers),
        )

        val resolvedListenMorePlaylistId = prefs[Keys.LM_TARGET_PLAYLIST_ID]
            ?: ListenMoreConfig.DEFAULT_TARGET_PLAYLIST_ID

        AppSettings(
            clientId = sanitizeClientId(prefs[Keys.CLIENT_ID].orEmpty()),
            tierCount = resolvedTierCount,
            appMode = if (resolvedTierCount == 1) {
                AppSettings.APP_MODE_SINGLE_PLAYLIST
            } else {
                AppSettings.APP_MODE_HIERARCHY
            },
            singlePlaylistId = prefs[Keys.SINGLE_PLAYLIST_ID].orEmpty(),
            singlePlaylistSeedStyle = prefs[Keys.SINGLE_PLAYLIST_SEED_STYLE]
                ?: AppSettings.SEED_STYLE_NEUTRAL_1500,
            backgroundSyncMinutes = AppSettings.normalizeBackgroundSyncMinutes(
                prefs[Keys.BACKGROUND_SYNC_MINUTES] ?: AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES,
            ),
            playlistConfig = PlaylistConfig(
                tier1Id = prefs[Keys.TIER_1_ID] ?: PlaylistConfig.DEFAULT_TIER_1_ID,
                tier2Id = prefs[Keys.TIER_2_ID] ?: PlaylistConfig.DEFAULT_TIER_2_ID,
                tier3Id = prefs[Keys.TIER_3_ID] ?: PlaylistConfig.DEFAULT_TIER_3_ID,
                tier4Id = prefs[Keys.TIER_4_ID] ?: PlaylistConfig.DEFAULT_TIER_4_ID,
                cumulative12Id = prefs[Keys.CUM_12_ID] ?: PlaylistConfig.DEFAULT_CUMULATIVE_12_ID,
                cumulative13Id = prefs[Keys.CUM_13_ID] ?: PlaylistConfig.DEFAULT_CUMULATIVE_13_ID,
            ),
            modifierConfig = legacyModifiers,
            modifierRules = resolvedRules,
            phase3Config = Phase3TuningConfig(
                momentumWeightW1 = prefs[Keys.P3_W1] ?: 15.0,
                overplayWeightW2 = prefs[Keys.P3_W2] ?: 0.0,
                rediscoveryBoostWeight = prefs[Keys.P3_REDISCOVERY_BOOST] ?: 0.0,
                overplayLossShieldPct = prefs[Keys.P3_LOSS_SHIELD_PCT] ?: 50.0,
                overplayThresholdPlays = prefs[Keys.P3_OVERPLAY_THRESHOLD] ?: 5,
                earFatigueWindowDays = prefs[Keys.P3_EAR_FATIGUE_WINDOW_DAYS]
                    ?: Phase3TuningConfig.DEFAULT_EAR_FATIGUE_WINDOW_DAYS,
                recentBoostWindowDays = prefs[Keys.P3_RECENT_BOOST_WINDOW_DAYS]
                    ?: Phase3TuningConfig.DEFAULT_RECENT_BOOST_WINDOW_DAYS,
                timeDecayRatio = Phase3TuningConfig.normalizeTimeDecayRatio(prefs[Keys.P3_TIME_DECAY_RATIO]),
                boostCurveType = Phase3TuningConfig.normalizeBoostCurve(prefs[Keys.P3_BOOST_CURVE_TYPE]),
                tier1Boundary = prefs[Keys.P3_T1_BOUNDARY] ?: 1600.0,
                tier2Boundary = prefs[Keys.P3_T2_BOUNDARY] ?: 1400.0,
                tier3Boundary = prefs[Keys.P3_T3_BOUNDARY] ?: 1200.0,
                hysteresisBufferElo = prefs[Keys.P3_HYSTERESIS] ?: 30.0,
                minMatchesForTierMove = prefs[Keys.P3_MIN_MATCHES] ?: 5,
            ),
            listenMoreConfig = ListenMoreConfig(
                targetPlaylistId = resolvedListenMorePlaylistId,
                targetQueueSize = prefs[Keys.LM_TARGET_SIZE] ?: ListenMoreConfig.DEFAULT_TARGET_QUEUE_SIZE,
                minEloThreshold = prefs[Keys.LM_MIN_ELO] ?: 1400.0,
                neglectedDays = prefs[Keys.LM_NEGLECTED_DAYS] ?: ListenMoreConfig.DEFAULT_LOOKBACK_DAYS,
                graduateAfterPlays = prefs[Keys.LM_GRADUATE_PLAYS] ?: 5,
            ),
            effectiveRotationConfig = EffectiveRotationConfig(
                targetPlaylistId = prefs[Keys.EFF_ROT_TARGET_PLAYLIST_ID]
                    ?: EffectiveRotationConfig.DEFAULT_TARGET_PLAYLIST_ID,
                topN = prefs[Keys.EFF_ROT_TOP_N] ?: EffectiveRotationConfig.DEFAULT_TOP_N,
            ),
            favoriteEntitiesConfig = FavoriteEntitiesConfig(
                favoriteAlbumsPlaylistId = prefs[Keys.FAV_ALBUMS_PLAYLIST_ID]
                    ?: FavoriteEntitiesConfig.DEFAULT_FAVORITE_ALBUMS_PLAYLIST_ID,
                favoriteArtistsPlaylistId = prefs[Keys.FAV_ARTISTS_PLAYLIST_ID]
                    ?: FavoriteEntitiesConfig.DEFAULT_FAVORITE_ARTISTS_PLAYLIST_ID,
                minSongsForAlbum = prefs[Keys.FAV_MIN_SONGS_ALBUM]
                    ?: FavoriteEntitiesConfig.DEFAULT_MIN_SONGS_FOR_ALBUM,
                minSongsForArtist = prefs[Keys.FAV_MIN_SONGS_ARTIST]
                    ?: FavoriteEntitiesConfig.DEFAULT_MIN_SONGS_FOR_ARTIST,
                minMatchesForSuggestion = prefs[Keys.FAV_MIN_MATCHES_SUGGESTION]
                    ?: FavoriteEntitiesConfig.DEFAULT_MIN_MATCHES_FOR_SUGGESTION,
                suggestionHysteresisElo = prefs[Keys.FAV_SUGGESTION_HYSTERESIS]
                    ?: FavoriteEntitiesConfig.DEFAULT_SUGGESTION_HYSTERESIS_ELO,
            ),
            driveBackupConfig = DriveBackupConfig(
                isConnected = prefs[Keys.DRIVE_CONNECTED] ?: false,
                connectedEmail = prefs[Keys.DRIVE_EMAIL],
                folderId = prefs[Keys.DRIVE_FOLDER_ID],
                autoBackupEnabled = prefs[Keys.DRIVE_AUTO_ENABLED] ?: true,
                warnOnCellular = prefs[Keys.DRIVE_WARN_CELLULAR] ?: true,
                largeFilePromptMb = (prefs[Keys.DRIVE_LARGE_PROMPT_MB] ?: DriveBackupConfig.DEFAULT_LARGE_FILE_PROMPT_MB)
                    .coerceIn(1, 50),
                lastBackupAtMs = prefs[Keys.DRIVE_LAST_BACKUP_MS],
                lastBackupSizeBytes = prefs[Keys.DRIVE_LAST_SIZE_BYTES],
                lastBackupFileName = prefs[Keys.DRIVE_LAST_FILE_NAME],
                lastBackedUpDataVersionMs = prefs[Keys.DRIVE_LAST_DATA_VERSION_MS],
                lastPromptedDayKey = prefs[Keys.DRIVE_LAST_PROMPTED_DAY],
                lastAutoBackupNote = prefs[Keys.DRIVE_LAST_NOTE],
            ),
            cacheModeEnabled = prefs[Keys.CACHE_MODE_ENABLED] ?: false,
            stageEditsEnabled = prefs[Keys.STAGE_EDITS_ENABLED] ?: (prefs[Keys.CACHE_MODE_ENABLED] ?: false),
            skipLikedSongsAudit = prefs[Keys.SKIP_LIKED_SONGS_AUDIT] ?: false,
            auditTiersOnly = prefs[Keys.AUDIT_TIERS_ONLY] ?: false,
            mockDevModeEnabled = prefs[Keys.MOCK_DEV_MODE_ENABLED] ?: false,
            freezeLocalDb = prefs[Keys.FREEZE_LOCAL_DB] ?: false,
            showSecondaryStats = prefs[Keys.SHOW_SECONDARY_STATS] ?: false,
            recentlyPlayedAfterCursorMs = prefs[Keys.RECENTLY_PLAYED_AFTER_CURSOR],
            lastHistorySyncMs = prefs[Keys.LAST_HISTORY_SYNC_MS],
            offlineNotificationLoggerEnabled = prefs[Keys.OFFLINE_NOTIFICATION_LOGGER_ENABLED] ?: true,
            lastOfflinePlayLoggedMs = prefs[Keys.LAST_OFFLINE_PLAY_LOGGED_MS],
            lastOfflinePlayTitle = prefs[Keys.LAST_OFFLINE_PLAY_TITLE],
            activeRankingSessionId = prefs[Keys.ACTIVE_RANKING_SESSION_ID]?.takeIf { it.isNotBlank() },
            orderSessionAnchorCount = AppSettings.normalizeOrderSessionAnchorCount(
                prefs[Keys.ORDER_SESSION_ANCHOR_COUNT] ?: AppSettings.DEFAULT_ORDER_SESSION_ANCHOR_COUNT,
            ),
            sessionMaxBatchTracks = AppSettings.normalizeSessionMaxBatchTracks(
                prefs[Keys.SESSION_MAX_BATCH_TRACKS] ?: AppSettings.DEFAULT_SESSION_MAX_BATCH_TRACKS,
            ),
            hasCompletedOnboarding = prefs[Keys.HAS_COMPLETED_ONBOARDING] ?: false,
            prunedSongComparisonsCount = (prefs[Keys.PRUNED_SONG_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0),
            prunedAlbumComparisonsCount = (prefs[Keys.PRUNED_ALBUM_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0),
            prunedArtistComparisonsCount = (prefs[Keys.PRUNED_ARTIST_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0),
            calibrationRecordingEnabled = prefs[Keys.CALIBRATION_RECORDING_ENABLED] ?: false,
            includeCalibrationInBackups = prefs[Keys.INCLUDE_CALIBRATION_IN_BACKUPS] ?: false,
            lastConvergenceSnapshotAtMs = prefs[Keys.LAST_CONVERGENCE_SNAPSHOT_AT_MS],
            comparisonsSinceConvergenceSnapshot = (prefs[Keys.COMPARISONS_SINCE_CONVERGENCE_SNAPSHOT] ?: 0)
                .coerceAtLeast(0),
        )
    }

    suspend fun current(): AppSettings = settingsFlow.first()

    suspend fun updateClientId(clientId: String) {
        context.settingsDataStore.edit { it[Keys.CLIENT_ID] = sanitizeClientId(clientId) }
    }

    suspend fun updateTierCount(count: Int) {
        val clamped = count.coerceIn(1, 4)
        context.settingsDataStore.edit {
            it[Keys.TIER_COUNT] = clamped
            it[Keys.APP_MODE] = if (clamped == 1) {
                AppSettings.APP_MODE_SINGLE_PLAYLIST
            } else {
                AppSettings.APP_MODE_HIERARCHY
            }
        }
    }

    suspend fun updateAppMode(appMode: String) {
        val nextCount = if (appMode == AppSettings.APP_MODE_SINGLE_PLAYLIST) 1 else AppSettings.DEFAULT_TIER_COUNT
        updateTierCount(nextCount)
    }

    suspend fun updateSinglePlaylistConfig(playlistId: String, seedStyle: String) {
        val cleanId = sanitizePlaylistId(playlistId)
        val cleanStyle = if (seedStyle == AppSettings.SEED_STYLE_PLAYLIST_ORDER) {
            AppSettings.SEED_STYLE_PLAYLIST_ORDER
        } else {
            AppSettings.SEED_STYLE_NEUTRAL_1500
        }
        context.settingsDataStore.edit {
            it[Keys.SINGLE_PLAYLIST_ID] = cleanId
            if (cleanId.isNotBlank()) {
                it[Keys.TIER_1_ID] = cleanId
            }
            it[Keys.SINGLE_PLAYLIST_SEED_STYLE] = cleanStyle
        }
    }

    suspend fun updateSinglePlaylistSeedStyle(seedStyle: String) {
        val cleanStyle = if (seedStyle == AppSettings.SEED_STYLE_PLAYLIST_ORDER) {
            AppSettings.SEED_STYLE_PLAYLIST_ORDER
        } else {
            AppSettings.SEED_STYLE_NEUTRAL_1500
        }
        context.settingsDataStore.edit {
            it[Keys.SINGLE_PLAYLIST_SEED_STYLE] = cleanStyle
        }
    }

    suspend fun updateBackgroundSyncMinutes(minutes: Int) {
        val allowed = AppSettings.normalizeBackgroundSyncMinutes(minutes)
        context.settingsDataStore.edit { it[Keys.BACKGROUND_SYNC_MINUTES] = allowed }
    }

    suspend fun updatePlaylistConfig(config: PlaylistConfig) {
        val clean = config.sanitized()
        context.settingsDataStore.edit {
            it[Keys.TIER_1_ID] = clean.tier1Id
            it[Keys.TIER_2_ID] = clean.tier2Id
            it[Keys.TIER_3_ID] = clean.tier3Id
            it[Keys.TIER_4_ID] = clean.tier4Id
            it[Keys.CUM_12_ID] = clean.cumulative12Id
            it[Keys.CUM_13_ID] = clean.cumulative13Id
        }
    }

    suspend fun updateModifierConfig(config: ModifierPlaylistConfig) {
        val clean = config.sanitized()
        context.settingsDataStore.edit {
            it[Keys.MOD_PROMOTE_ID] = clean.promoteId
            it[Keys.MOD_RANK_TODO_ID] = clean.rankTodoId
            it[Keys.MOD_HISTORIC_ID] = clean.historicFavoritesId
            it[Keys.MOD_LISTEN_MORE_ID] = clean.listenMoreId
            it[Keys.MOD_DEMOTE_ID] = clean.demoteId
        }
    }

    suspend fun updateModifierRules(rules: List<EloModifierRule>) {
        val cleanRules = EloModifierRule.sortByEloDelta(rules.map { it.sanitized() })
        val json = modifierListAdapter.toJson(cleanRules)
        context.settingsDataStore.edit {
            it[Keys.MODIFIER_RULES_JSON] = json
        }
    }

    suspend fun updatePhase3Config(config: Phase3TuningConfig) {
        context.settingsDataStore.edit {
            it[Keys.P3_W1] = config.momentumWeightW1
            it[Keys.P3_W2] = config.overplayWeightW2
            it[Keys.P3_REDISCOVERY_BOOST] = config.rediscoveryBoostWeight
            it[Keys.P3_LOSS_SHIELD_PCT] = config.overplayLossShieldPct
            it[Keys.P3_OVERPLAY_THRESHOLD] = config.overplayThresholdPlays
            it[Keys.P3_EAR_FATIGUE_WINDOW_DAYS] = config.earFatigueWindowDays.coerceIn(1, 3650)
            it[Keys.P3_RECENT_BOOST_WINDOW_DAYS] = config.recentBoostWindowDays.coerceIn(1, 3650)
            it[Keys.P3_TIME_DECAY_RATIO] = Phase3TuningConfig.normalizeTimeDecayRatio(config.timeDecayRatio)
            it[Keys.P3_BOOST_CURVE_TYPE] = Phase3TuningConfig.normalizeBoostCurve(config.boostCurveType)
            it[Keys.P3_T1_BOUNDARY] = config.tier1Boundary
            it[Keys.P3_T2_BOUNDARY] = config.tier2Boundary
            it[Keys.P3_T3_BOUNDARY] = config.tier3Boundary
            it[Keys.P3_HYSTERESIS] = config.hysteresisBufferElo
            it[Keys.P3_MIN_MATCHES] = config.minMatchesForTierMove
        }
    }

    suspend fun updateListenMoreConfig(config: ListenMoreConfig) {
        val clean = config.sanitized()
        context.settingsDataStore.edit {
            it[Keys.LM_TARGET_PLAYLIST_ID] = clean.targetPlaylistId
            it[Keys.LM_TARGET_SIZE] = clean.targetQueueSize
            it[Keys.LM_MIN_ELO] = clean.minEloThreshold
            it[Keys.LM_NEGLECTED_DAYS] = clean.neglectedDays
            it[Keys.LM_GRADUATE_PLAYS] = clean.graduateAfterPlays
        }
    }

    suspend fun updateEffectiveRotationConfig(config: EffectiveRotationConfig) {
        val clean = config.sanitized()
        context.settingsDataStore.edit {
            it[Keys.EFF_ROT_TARGET_PLAYLIST_ID] = clean.targetPlaylistId
            it[Keys.EFF_ROT_TOP_N] = clean.topN
        }
    }

    suspend fun updateFavoriteEntitiesConfig(config: FavoriteEntitiesConfig) {
        val clean = config.sanitized()
        context.settingsDataStore.edit {
            it[Keys.FAV_ALBUMS_PLAYLIST_ID] = clean.favoriteAlbumsPlaylistId
            it[Keys.FAV_ARTISTS_PLAYLIST_ID] = clean.favoriteArtistsPlaylistId
            it[Keys.FAV_MIN_SONGS_ALBUM] = clean.minSongsForAlbum
            it[Keys.FAV_MIN_SONGS_ARTIST] = clean.minSongsForArtist
            it[Keys.FAV_MIN_MATCHES_SUGGESTION] = clean.minMatchesForSuggestion
            it[Keys.FAV_SUGGESTION_HYSTERESIS] = clean.suggestionHysteresisElo
        }
    }

    suspend fun setCacheModeEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CACHE_MODE_ENABLED] = enabled }
    }

    suspend fun setStageEditsEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.STAGE_EDITS_ENABLED] = enabled }
    }

    suspend fun setSkipLikedSongsAudit(skip: Boolean) {
        context.settingsDataStore.edit { it[Keys.SKIP_LIKED_SONGS_AUDIT] = skip }
    }

    suspend fun setAuditTiersOnly(tiersOnly: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUDIT_TIERS_ONLY] = tiersOnly }
    }

    suspend fun setMockDevModeEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.MOCK_DEV_MODE_ENABLED] = enabled }
    }

    suspend fun setFreezeLocalDb(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.FREEZE_LOCAL_DB] = enabled }
    }

    suspend fun setShowSecondaryStats(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SHOW_SECONDARY_STATS] = enabled }
    }

    suspend fun updateHistorySyncCursor(afterCursorMs: Long?, syncedAtMs: Long) {
        context.settingsDataStore.edit {
            if (afterCursorMs != null && afterCursorMs > 0L) {
                it[Keys.RECENTLY_PLAYED_AFTER_CURSOR] = afterCursorMs
            }
            it[Keys.LAST_HISTORY_SYNC_MS] = syncedAtMs
        }
    }

    suspend fun setOfflineNotificationLoggerEnabled(enabled: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.OFFLINE_NOTIFICATION_LOGGER_ENABLED] = enabled
        }
    }

    suspend fun recordOfflinePlayLogged(loggedAtMs: Long, trackLabel: String) {
        context.settingsDataStore.edit {
            it[Keys.LAST_OFFLINE_PLAY_LOGGED_MS] = loggedAtMs
            it[Keys.LAST_OFFLINE_PLAY_TITLE] = trackLabel
        }
    }

    suspend fun updateDriveConnection(
        isConnected: Boolean,
        email: String? = null,
        folderId: String? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DRIVE_CONNECTED] = isConnected
            if (!email.isNullOrBlank()) {
                prefs[Keys.DRIVE_EMAIL] = email.trim()
            } else if (!isConnected) {
                prefs.remove(Keys.DRIVE_EMAIL)
            }
            if (!folderId.isNullOrBlank()) {
                prefs[Keys.DRIVE_FOLDER_ID] = folderId.trim()
            } else if (!isConnected) {
                prefs.remove(Keys.DRIVE_FOLDER_ID)
            }
            if (!isConnected) {
                prefs.remove(Keys.DRIVE_LAST_NOTE)
            }
        }
    }

    suspend fun updateDriveBackupPreferences(
        autoBackupEnabled: Boolean,
        warnOnCellular: Boolean,
        largeFilePromptMb: Int,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DRIVE_AUTO_ENABLED] = autoBackupEnabled
            prefs[Keys.DRIVE_WARN_CELLULAR] = warnOnCellular
            prefs[Keys.DRIVE_LARGE_PROMPT_MB] = largeFilePromptMb.coerceIn(1, 50)
        }
    }

    suspend fun recordDriveBackupResult(
        folderId: String?,
        backedUpAtMs: Long,
        sizeBytes: Long,
        fileName: String,
        dataVersionMs: Long,
        note: String?,
        email: String? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DRIVE_CONNECTED] = true
            if (!folderId.isNullOrBlank()) prefs[Keys.DRIVE_FOLDER_ID] = folderId
            if (!email.isNullOrBlank()) prefs[Keys.DRIVE_EMAIL] = email.trim()
            prefs[Keys.DRIVE_LAST_BACKUP_MS] = backedUpAtMs
            prefs[Keys.DRIVE_LAST_SIZE_BYTES] = sizeBytes
            prefs[Keys.DRIVE_LAST_FILE_NAME] = fileName
            prefs[Keys.DRIVE_LAST_DATA_VERSION_MS] = dataVersionMs
            if (!note.isNullOrBlank()) {
                prefs[Keys.DRIVE_LAST_NOTE] = note
            }
        }
    }

    suspend fun recordDrivePromptedDay(dayKey: String, note: String? = null) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DRIVE_LAST_PROMPTED_DAY] = dayKey
            if (!note.isNullOrBlank()) {
                prefs[Keys.DRIVE_LAST_NOTE] = note
            }
        }
    }

    suspend fun setActiveRankingSessionId(sessionId: String?) {
        val clean = sessionId?.trim().orEmpty()
        context.settingsDataStore.edit { prefs ->
            if (clean.isEmpty()) {
                prefs.remove(Keys.ACTIVE_RANKING_SESSION_ID)
            } else {
                prefs[Keys.ACTIVE_RANKING_SESSION_ID] = clean
            }
        }
    }

    suspend fun setOrderSessionAnchorCount(count: Int) {
        val normalized = AppSettings.normalizeOrderSessionAnchorCount(count)
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.ORDER_SESSION_ANCHOR_COUNT] = normalized
        }
    }

    suspend fun setSessionMaxBatchTracks(limit: Int) {
        val normalized = AppSettings.normalizeSessionMaxBatchTracks(limit)
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SESSION_MAX_BATCH_TRACKS] = normalized
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.HAS_COMPLETED_ONBOARDING] = completed
        }
    }

    suspend fun addPrunedComparisonCounts(
        songsDelta: Int = 0,
        albumsDelta: Int = 0,
        artistsDelta: Int = 0,
    ) {
        if (songsDelta <= 0 && albumsDelta <= 0 && artistsDelta <= 0) return
        context.settingsDataStore.edit { prefs ->
            if (songsDelta > 0) {
                val cur = (prefs[Keys.PRUNED_SONG_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0)
                prefs[Keys.PRUNED_SONG_COMPARISONS_COUNT] = cur + songsDelta
            }
            if (albumsDelta > 0) {
                val cur = (prefs[Keys.PRUNED_ALBUM_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0)
                prefs[Keys.PRUNED_ALBUM_COMPARISONS_COUNT] = cur + albumsDelta
            }
            if (artistsDelta > 0) {
                val cur = (prefs[Keys.PRUNED_ARTIST_COMPARISONS_COUNT] ?: 0).coerceAtLeast(0)
                prefs[Keys.PRUNED_ARTIST_COMPARISONS_COUNT] = cur + artistsDelta
            }
        }
    }

    suspend fun setPrunedComparisonCounts(
        songs: Int,
        albums: Int,
        artists: Int,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PRUNED_SONG_COMPARISONS_COUNT] = songs.coerceAtLeast(0)
            prefs[Keys.PRUNED_ALBUM_COMPARISONS_COUNT] = albums.coerceAtLeast(0)
            prefs[Keys.PRUNED_ARTIST_COMPARISONS_COUNT] = artists.coerceAtLeast(0)
        }
    }

    suspend fun resetPrunedSongComparisonsCount() {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PRUNED_SONG_COMPARISONS_COUNT] = 0
        }
    }

    suspend fun resetPrunedEntityComparisonsCounts() {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PRUNED_ALBUM_COMPARISONS_COUNT] = 0
            prefs[Keys.PRUNED_ARTIST_COMPARISONS_COUNT] = 0
        }
    }

    suspend fun setCalibrationRecordingEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.CALIBRATION_RECORDING_ENABLED] = enabled
        }
    }

    suspend fun setIncludeCalibrationInBackups(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.INCLUDE_CALIBRATION_IN_BACKUPS] = enabled
        }
    }

    suspend fun incrementComparisonsSinceConvergenceSnapshot(delta: Int = 1): Int {
        if (delta <= 0) return current().comparisonsSinceConvergenceSnapshot
        var updated = 0
        context.settingsDataStore.edit { prefs ->
            val cur = (prefs[Keys.COMPARISONS_SINCE_CONVERGENCE_SNAPSHOT] ?: 0).coerceAtLeast(0)
            updated = cur + delta
            prefs[Keys.COMPARISONS_SINCE_CONVERGENCE_SNAPSHOT] = updated
        }
        return updated
    }

    suspend fun markConvergenceSnapshotTaken(nowMs: Long) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.LAST_CONVERGENCE_SNAPSHOT_AT_MS] = nowMs
            prefs[Keys.COMPARISONS_SINCE_CONVERGENCE_SNAPSHOT] = 0
        }
    }
}
