package com.example.ui.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlinx.coroutines.delay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.auth.SpotifyAuthManager
import com.example.data.db.FavoriteEntityType
import com.example.data.store.AppSettings
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.example.data.store.isValidSpotifyClientId
import com.example.data.store.sanitizeClientId
import androidx.compose.foundation.layout.heightIn
import com.example.domain.EffectiveScoreEngine
import com.example.domain.ListeningHistorySyncer
import com.example.domain.SpotifyNotificationListenerService
import com.example.domain.guide.GuideTopicId
import com.example.ui.components.ArtworkPreloader
import com.example.ui.components.StudioCard
import com.example.ui.components.formatTimestamp
import com.example.ui.components.rememberSyncActionWithNotificationPermission
import com.example.ui.guide.InlineHelpButton
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onSeedDatabaseRequested: (wipeHistory: Boolean, alsoSeedFavorites: Boolean) -> Unit,
    onSeedFavoritesOnlyRequested: (FavoriteEntityType?) -> Unit = {},
    onOpenGuide: () -> Unit = {},
    onReplayWelcomeSlides: () -> Unit = {},
    onOpenSetupWizard: () -> Unit = {},
    onOpenHelp: (GuideTopicId) -> Unit = {},
    onNavigateBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = onNavigateBack != null) {
        onNavigateBack?.invoke()
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasNotificationAccess by remember {
        mutableStateOf(SpotifyNotificationListenerService.isNotificationAccessEnabled(context))
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationAccess = SpotifyNotificationListenerService.isNotificationAccessEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val tierCount = state.settings.tierCount.coerceIn(1, 4)
    val isSinglePlaylist = state.settings.isSinglePlaylistMode
    var pendingModifierRuleForPermission by remember { mutableStateOf<EloModifierRule?>(null) }
    val launchPendingModifierRule = rememberSyncActionWithNotificationPermission {
        val target = pendingModifierRuleForPermission
        pendingModifierRuleForPermission = null
        if (target != null) {
            viewModel.triggerModifierRuleNow(target)
        }
    }

    // Local editable form state synced when DataStore emits
    var clientIdInput by remember { mutableStateOf(state.settings.clientId) }
    var tier1Input by remember { mutableStateOf(state.settings.playlistConfig.tier1Id) }
    var tier2Input by remember { mutableStateOf(state.settings.playlistConfig.tier2Id) }
    var tier3Input by remember { mutableStateOf(state.settings.playlistConfig.tier3Id) }
    var tier4Input by remember { mutableStateOf(state.settings.playlistConfig.tier4Id) }
    var cum12Input by remember { mutableStateOf(state.settings.playlistConfig.cumulative12Id) }
    var cum13Input by remember { mutableStateOf(state.settings.playlistConfig.cumulative13Id) }
    var singleSeedStyleInput by remember { mutableStateOf(state.settings.singlePlaylistSeedStyle) }

    var p3RecentBoostInput by remember { mutableStateOf(state.settings.phase3Config.momentumWeightW1.roundToInt().toString()) }
    var p3LossShieldInput by remember { mutableStateOf(state.settings.phase3Config.overplayLossShieldPct.roundToInt().toString()) }
    var p3OverplayThresholdInput by remember { mutableStateOf(state.settings.phase3Config.overplayThresholdPlays.toString()) }
    var p3EarFatigueWindowInput by remember { mutableStateOf(state.settings.phase3Config.earFatigueWindowDays.toString()) }
    var p3RecentBoostWindowInput by remember { mutableStateOf(state.settings.phase3Config.recentBoostWindowDays.toString()) }
    var p3TimeDecayRatioInput by remember {
        val ratio = state.settings.phase3Config.timeDecayRatio
        mutableStateOf(
            if (ratio == ratio.roundToInt().toDouble()) ratio.roundToInt().toString()
            else String.format(java.util.Locale.US, "%.1f", ratio),
        )
    }
    var p3T1Input by remember { mutableStateOf(state.settings.phase3Config.tier1Boundary.roundToInt().toString()) }
    var p3T2Input by remember { mutableStateOf(state.settings.phase3Config.tier2Boundary.roundToInt().toString()) }
    var p3T3Input by remember { mutableStateOf(state.settings.phase3Config.tier3Boundary.roundToInt().toString()) }
    var p3BufferInput by remember { mutableStateOf(state.settings.phase3Config.hysteresisBufferElo.roundToInt().toString()) }
    var p3MinMatchesInput by remember { mutableStateOf(state.settings.phase3Config.minMatchesForTierMove.toString()) }
    var sessionMaxBatchInput by remember { mutableStateOf(state.settings.sessionMaxBatchTracks.toString()) }

    var lmTargetPlaylistInput by remember { mutableStateOf(state.settings.listenMoreConfig.targetPlaylistId) }
    var lmTargetSizeInput by remember { mutableStateOf(state.settings.listenMoreConfig.targetQueueSize.toString()) }
    var lmMinEloInput by remember { mutableStateOf(state.settings.listenMoreConfig.minEloThreshold.roundToInt().toString()) }
    var lmLookbackDaysInput by remember { mutableStateOf(state.settings.listenMoreConfig.neglectedDays.toString()) }
    var lmRemovePlaysInput by remember { mutableStateOf(state.settings.listenMoreConfig.graduateAfterPlays.toString()) }

    var effRotPlaylistInput by remember { mutableStateOf(state.settings.effectiveRotationConfig.targetPlaylistId) }
    var effRotTopNInput by remember { mutableStateOf(state.settings.effectiveRotationConfig.topN.toString()) }

    var favAlbumsPlaylistInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.favoriteAlbumsPlaylistId) }
    var favArtistsPlaylistInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.favoriteArtistsPlaylistId) }
    var favMinAlbumSongsInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.minSongsForAlbum.toString()) }
    var favMinArtistSongsInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.minSongsForArtist.toString()) }
    var favMinMatchesInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.minMatchesForSuggestion.toString()) }
    var favHysteresisInput by remember { mutableStateOf(state.settings.favoriteEntitiesConfig.suggestionHysteresisElo.roundToInt().toString()) }

    LaunchedEffect(state.settings.clientId) {
        clientIdInput = state.settings.clientId
    }
    LaunchedEffect(state.settings.singlePlaylistSeedStyle) {
        singleSeedStyleInput = state.settings.singlePlaylistSeedStyle
    }
    LaunchedEffect(state.settings.listenMoreConfig) {
        val lm = state.settings.listenMoreConfig
        lmTargetPlaylistInput = lm.targetPlaylistId
        lmTargetSizeInput = lm.targetQueueSize.toString()
        lmMinEloInput = lm.minEloThreshold.roundToInt().toString()
        lmLookbackDaysInput = lm.neglectedDays.toString()
        lmRemovePlaysInput = lm.graduateAfterPlays.toString()
    }
    LaunchedEffect(state.settings.effectiveRotationConfig) {
        val er = state.settings.effectiveRotationConfig
        effRotPlaylistInput = er.targetPlaylistId
        effRotTopNInput = er.topN.toString()
    }
    LaunchedEffect(state.settings.favoriteEntitiesConfig) {
        val fav = state.settings.favoriteEntitiesConfig
        favAlbumsPlaylistInput = fav.favoriteAlbumsPlaylistId
        favArtistsPlaylistInput = fav.favoriteArtistsPlaylistId
        favMinAlbumSongsInput = fav.minSongsForAlbum.toString()
        favMinArtistSongsInput = fav.minSongsForArtist.toString()
        favMinMatchesInput = fav.minMatchesForSuggestion.toString()
        favHysteresisInput = fav.suggestionHysteresisElo.roundToInt().toString()
    }
    LaunchedEffect(state.settings.playlistConfig) {
        tier1Input = state.settings.playlistConfig.tier1Id
        tier2Input = state.settings.playlistConfig.tier2Id
        tier3Input = state.settings.playlistConfig.tier3Id
        tier4Input = state.settings.playlistConfig.tier4Id
        cum12Input = state.settings.playlistConfig.cumulative12Id
        cum13Input = state.settings.playlistConfig.cumulative13Id
    }
    LaunchedEffect(state.settings.phase3Config) {
        val p3 = state.settings.phase3Config
        p3RecentBoostInput = p3.momentumWeightW1.roundToInt().toString()
        p3LossShieldInput = p3.overplayLossShieldPct.roundToInt().toString()
        p3OverplayThresholdInput = p3.overplayThresholdPlays.toString()
        p3EarFatigueWindowInput = p3.earFatigueWindowDays.toString()
        p3RecentBoostWindowInput = p3.recentBoostWindowDays.toString()
        p3TimeDecayRatioInput = if (p3.timeDecayRatio == p3.timeDecayRatio.roundToInt().toDouble()) {
            p3.timeDecayRatio.roundToInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", p3.timeDecayRatio)
        }
        p3T1Input = p3.tier1Boundary.roundToInt().toString()
        p3T2Input = p3.tier2Boundary.roundToInt().toString()
        p3T3Input = p3.tier3Boundary.roundToInt().toString()
        p3BufferInput = p3.hysteresisBufferElo.roundToInt().toString()
        p3MinMatchesInput = p3.minMatchesForTierMove.toString()
    }
    LaunchedEffect(state.settings.sessionMaxBatchTracks) {
        sessionMaxBatchInput = state.settings.sessionMaxBatchTracks.toString()
    }

    var showSeedConfirm by remember { mutableStateOf(false) }
    var pendingSeedFavoritesType by remember { mutableStateOf<FavoriteEntityType?>(null) }
    var preserveHistory by remember { mutableStateOf(true) }
    var alsoSeedFavorites by remember { mutableStateOf(true) }
    var showAdvancedClientId by rememberSaveable { mutableStateOf(false) }
    var showRedirectUriHelp by remember { mutableStateOf(false) }
    var copiedRedirect by remember { mutableStateOf(false) }
    var recentSavedSection by remember { mutableStateOf<String?>(null) }
    val expandedSectionsSaver = remember {
        listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() },
        )
    }
    var expandedSections by rememberSaveable(stateSaver = expandedSectionsSaver) {
        mutableStateOf(emptySet())
    }
    fun isExpanded(sectionKey: String): Boolean = sectionKey in expandedSections
    fun toggleSection(sectionKey: String) {
        expandedSections = if (sectionKey in expandedSections) {
            expandedSections - sectionKey
        } else {
            expandedSections + sectionKey
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.statusFeedback?.id) {
        val feedback = state.statusFeedback ?: return@LaunchedEffect
        recentSavedSection = feedback.sectionKey
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = feedback.message,
            actionLabel = "OK",
            duration = SnackbarDuration.Short,
        )
    }

    LaunchedEffect(state.statusFeedback?.id, recentSavedSection) {
        if (recentSavedSection != null) {
            delay(1800L)
            recentSavedSection = null
        }
    }

    var showClearCalibrationConfirm by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/gzip"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportDatabaseToUri(context.contentResolver, uri)
        }
    }

    val calibrationExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/gzip"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportCalibrationToUri(context.contentResolver, uri)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.prepareImportFromUri(context.contentResolver, uri)
        }
    }

    if (showSeedConfirm) {
        val isReseedingExisting = state.trackCount > 0
        AlertDialog(
            onDismissRequest = { showSeedConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = if (isReseedingExisting) "Are You Sure? Re-Seed Elo" else "Seed Elo Database?",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (isReseedingExisting) {
                        Text(
                            text = "Are you sure you want to re-seed? This overwrites all existing Song Elo ratings and resets match counts to 0. To read playlist changes without losing Elo, use Sync Library on the Leaderboard instead.",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = studio.amber,
                        )
                    }
                    Text(
                        text = when {
                            isSinglePlaylist && state.settings.mockDevModeEnabled ->
                                "Seeds your mock single playlist (0 API calls) using your selected seed style (Playlist Order: 2000 → 1600, pre-calibrated RD 120; Neutral: 1500, RD 200). All tracks start at 0 matches."
                            isSinglePlaylist ->
                                "Recomputes Elo ratings from your configured playlist using your selected seed style (Playlist Order: 2000 → 1600, pre-calibrated RD 120; Neutral: 1500, RD 200). All tracks start at 0 matches."
                            state.settings.mockDevModeEnabled ->
                                "Recomputes baseline Elo ratings from Offline Mock Dev Mode playlists (0 API calls) for your $tierCount-tier setup and ${state.settings.modifierRules.size} modifier rule(s). Tier 1 seeds 2000 → 1600 pre-calibrated (RD 120); Tiers 2–$tierCount start at RD 200. All tracks start at 0 matches."
                            else ->
                                "Recomputes baseline Elo ratings from Tiers 1–$tierCount and ${state.settings.modifierRules.size} modifier rule(s). Tier 1 seeds 2000 → 1600 pre-calibrated (RD 120); Tiers 2–$tierCount start at RD 200. All tracks start at 0 matches."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = preserveHistory,
                            onCheckedChange = { preserveHistory = it },
                            modifier = Modifier.testTag("settings_seed_preserve_history_checkbox"),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Preserve PlayEvent & RankingSession history",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = alsoSeedFavorites,
                            onCheckedChange = { alsoSeedFavorites = it },
                            modifier = Modifier.testTag("settings_seed_also_favorites_checkbox"),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Also re-seed Favorite Albums & Artists together",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSeedConfirm = false
                        onSeedDatabaseRequested(!preserveHistory, alsoSeedFavorites)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isReseedingExisting) studio.amber else studio.emerald,
                        contentColor = MaterialTheme.colorScheme.background,
                    ),
                    modifier = Modifier.testTag("settings_confirm_seed_button"),
                ) {
                    Text(if (isReseedingExisting) "Yes, Re-Seed" else "Seed Now")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSeedConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    pendingSeedFavoritesType?.let { targetType ->
        val otherLabel = if (targetType == FavoriteEntityType.ALBUM) "Artist" else "Album"
        AlertDialog(
            onDismissRequest = { pendingSeedFavoritesType = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = "Are You Sure? Re-Seed ${targetType.pluralLabel}",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Are you sure you want to re-seed? This overwrites existing ${targetType.singularLabel} Elo ratings and resets their match counts to 0 based on your Favorite ${targetType.pluralLabel} playlist ($otherLabel & Song Elo stay untouched).",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = studio.amber,
                    )
                    Text(
                        text = "To read playlist additions, removals, or reordering without losing Elo, use the refresh icon on the ${targetType.pluralLabel} Leaderboard instead.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingSeedFavoritesType = null
                        onSeedFavoritesOnlyRequested(targetType)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.amber,
                        contentColor = MaterialTheme.colorScheme.background,
                    ),
                    modifier = Modifier.testTag("settings_confirm_seed_favorites_button"),
                ) {
                    Text("Yes, Re-Seed ${targetType.pluralLabel}")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingSeedFavoritesType = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    val preview = state.pendingImportPreview
    if (preview != null) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelImportPreview() },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Restore Database Backup?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Backup validated (schemaVersion ${preview.payload.schemaVersion}). Restoring will atomically replace your current Room database and playlist settings:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = buildString {
                            append("Tracks: ${preview.trackCount}\n")
                            if (preview.favoriteEntityCount > 0) {
                                append("Favorite Albums & Artists: ${preview.favoriteEntityCount}\n")
                            }
                            append("Play Events: ${preview.playEventCount}\n")
                            append("Ranking Sessions: ${preview.sessionCount}\n")
                            append("Comparison Logs: ${preview.comparisonCount}\n")
                            if (preview.calibrationRowCount > 0) {
                                append("Calibration Telemetry Rows: ${preview.calibrationRowCount}\n")
                            }
                            append("Exported: ${formatTimestamp(preview.exportedAtMs)}")
                        },
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.bodySmall.fontSize,
                            lineHeight = MaterialTheme.typography.bodyLarge.lineHeight,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmImport() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier.testTag("settings_confirm_import_button"),
                ) {
                    Text("Restore Backup")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelImportPreview() }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showClearCalibrationConfirm) {
        AlertDialog(
            onDismissRequest = { showClearCalibrationConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Clear Calibration Data?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    text = "Deletes all ${state.calibrationCounts.totalMatchups} recorded matchup snapshots and ${state.calibrationCounts.convergenceCount} convergence snapshots. Your song, album, and artist rankings will not be affected.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearCalibrationConfirm = false
                        viewModel.clearCalibrationData()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.rose,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("settings_confirm_clear_calibration_button"),
                ) {
                    Text("Clear Data")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearCalibrationConfirm = false },
                    modifier = Modifier.height(48.dp),
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    if (state.driveState.showRestorePicker) {
        DriveRestorePickerDialog(
            isLoading = state.driveState.isListingFiles,
            files = state.driveState.remoteFiles,
            onRefresh = { viewModel.openDriveRestorePicker(context) },
            onSelectFile = { file -> viewModel.selectDriveBackupForRestore(context, file) },
            onDismiss = { viewModel.closeDriveRestorePicker() },
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onNavigateBack != null) {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.testTag("settings_back_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Settings",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Spotify OAuth · Playlist Tiers · Ranking Tuning · Discovery · Backup",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Status / Auth Error Banner
            val bannerText = state.statusMessage ?: state.authState.lastAuthError
            val bannerIsError = state.isStatusError || state.authState.lastAuthError != null
            if (!bannerText.isNullOrBlank()) {
                item(key = "status_banner") {
                    StudioCard(
                        containerColor = if (bannerIsError) MaterialTheme.colorScheme.errorContainer else studio.emeraldContainer,
                        borderColor = (if (bannerIsError) MaterialTheme.colorScheme.error else studio.emerald).copy(alpha = 0.4f),
                        contentPadding = 12.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = bannerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (bannerIsError) MaterialTheme.colorScheme.onErrorContainer else studio.emerald,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { viewModel.dismissStatus() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss notification",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 0. Help, User Guide & Onboarding Card
            item(key = "help_guide_onboarding_card") {
                StudioCard(
                    borderColor = studio.emerald.copy(alpha = 0.35f),
                    contentPadding = 16.dp,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                            contentDescription = null,
                            tint = studio.emerald,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "User Guide & Setup",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Searchable manual with examples, workflows, and playlist setup wizard.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = onOpenGuide,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emeraldContainer,
                            contentColor = studio.emerald,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("settings_open_guide_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Open User Guide & Manual", style = MaterialTheme.typography.labelLarge)
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onReplayWelcomeSlides,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_replay_welcome_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PlayCircleOutline,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Welcome Slides", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = onOpenSetupWizard,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_open_setup_wizard_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Setup Wizard", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 1. Offline / Mock Dev Mode Card
            item(key = "mock_dev_mode_card") {
                val isMock = state.settings.mockDevModeEnabled
                val isFrozen = state.settings.freezeLocalDb
                val mockSummary = when {
                    isMock && isFrozen -> "Mock mode On · Local DB frozen"
                    isMock -> "Mock mode On · 0 API calls"
                    isFrozen -> "Live mode · Local DB frozen"
                    else -> "Off · Local DB unlocked"
                }
                CollapsibleSettingsCard(
                    title = "Offline / Mock Dev Mode",
                    summary = mockSummary,
                    titleColor = if (isMock) studio.amber else MaterialTheme.colorScheme.onSurface,
                    borderColor = if (isMock) studio.amber.copy(alpha = 0.55f) else studio.border,
                    expanded = isExpanded("mock_dev_mode"),
                    onToggleExpanded = { toggleSection("mock_dev_mode") },
                    testTag = "settings_section_header_mock_dev_mode",
                    trailingContent = if (isMock || isFrozen) {
                        {
                            Surface(
                                color = studio.amber.copy(alpha = 0.16f),
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text(
                                    text = if (isMock) "Mock" else "Frozen",
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = studio.amber,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    } else {
                        null
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Offline / Mock Dev Mode",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (isMock) studio.amber else MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Test Audits, fixes, Elo Seeding, Rankings, and Discovery with deterministic local playlists and 0 Spotify API calls.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = isMock,
                            onCheckedChange = { viewModel.setMockDevModeEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.amber,
                            ),
                            modifier = Modifier.testTag("mock_dev_mode_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Freeze Local Room DB",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Prevent accidental re-seeds while inspecting rankings or testing backups.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.settings.freezeLocalDb,
                            onCheckedChange = { viewModel.setFreezeLocalDb(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.amber,
                            ),
                            modifier = Modifier.testTag("freeze_db_switch"),
                        )
                    }

                    if (isMock) {
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = { viewModel.resetMockDataset() },
                            border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("reset_mock_data_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Reset Mock Playlists & Discrepancies", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // 2. Spotify OAuth PKCE Card
            item(key = "spotify_auth") {
                val authSummary = if (state.authState.isConnected) {
                    "Connected${state.authState.userDisplayName?.let { " as $it" }.orEmpty()}"
                } else {
                    "Not connected · Enter Client ID"
                }
                CollapsibleSettingsCard(
                    title = "Spotify OAuth (PKCE)",
                    summary = authSummary,
                    expanded = isExpanded("spotify_auth"),
                    onToggleExpanded = { toggleSection("spotify_auth") },
                    testTag = "settings_section_header_spotify_auth",
                    trailingContent = {
                        Surface(
                            color = if (state.authState.isConnected) studio.emeraldContainer else studio.surfaceElevated,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = if (state.authState.isConnected) "Connected" else "Off",
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (state.authState.isConnected) studio.emerald else studio.muted,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    },
                ) {
                    val hasBuiltInId = state.settings.hasBuiltInClientId
                    val sanitizedClientPreview = sanitizeClientId(clientIdInput)
                    val clientIdValid = isValidSpotifyClientId(sanitizedClientPreview)
                    val showClientIdEditor = showAdvancedClientId || (!hasBuiltInId && !state.authState.isConnected)

                    Text(
                        text = if (state.authState.isConnected) {
                            "Connected${state.authState.userDisplayName?.let { " as $it" }.orEmpty()}"
                        } else if (hasBuiltInId) {
                            "Not connected · Tap Connect Spotify to sign in securely"
                        } else {
                            "Not connected · Expand Advanced below if this build needs a custom Spotify Client ID"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.authState.isConnected) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { viewModel.connectSpotify(context, clientIdInput) },
                            enabled = !state.authState.isExchangingToken,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("connect_spotify_button"),
                        ) {
                            Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (state.authState.isConnected) "Reconnect Spotify" else "Connect Spotify",
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        if (state.authState.isConnected) {
                            OutlinedButton(
                                onClick = { viewModel.disconnectSpotify() },
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("disconnect_spotify_button"),
                            ) {
                                Text("Disconnect", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = { showAdvancedClientId = !showClientIdEditor },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("toggle_advanced_client_id_button"),
                    ) {
                        Icon(
                            imageVector = if (showClientIdEditor) {
                                Icons.Outlined.ExpandLess
                            } else {
                                Icons.Outlined.ExpandMore
                            },
                            contentDescription = null,
                            tint = studio.muted,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (showClientIdEditor) {
                                "Hide Advanced · Custom Spotify Client ID"
                            } else {
                                "Advanced · Custom Spotify Client ID"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = studio.muted,
                        )
                    }

                    if (showClientIdEditor) {
                        Spacer(modifier = Modifier.height(6.dp))
                        StudioIdTextField(
                            label = if (hasBuiltInId) "Custom Spotify Client ID (optional override)" else "Spotify Client ID",
                            value = clientIdInput,
                            onValueChange = { clientIdInput = sanitizeClientId(it) },
                            placeholder = "32-char lowercase hex Client ID",
                            testTag = "settings_client_id_input",
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = when {
                                sanitizedClientPreview.isEmpty() && hasBuiltInId ->
                                    "Leave blank to use this app's built-in Spotify Client ID."
                                sanitizedClientPreview.isEmpty() ->
                                    "Find your 32-character Client ID in developer.spotify.com/dashboard."
                                clientIdValid ->
                                    "32/32 hex characters · valid Spotify Client ID format"
                                else ->
                                    "Expected 32 lowercase hex characters (0–9, a–f) — currently ${sanitizedClientPreview.length} chars"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = when {
                                sanitizedClientPreview.isEmpty() -> studio.muted
                                clientIdValid -> studio.emerald
                                else -> studio.amber
                            },
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { viewModel.saveClientId(clientIdInput) },
                            border = BorderStroke(
                                1.dp,
                                if (recentSavedSection == "client_id") studio.emerald else studio.borderStrong,
                            ),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("save_client_id_button"),
                        ) {
                            if (recentSavedSection == "client_id") {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = studio.emerald,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Saved", style = MaterialTheme.typography.labelLarge, color = studio.emerald)
                            } else {
                                Text("Save Custom ID", style = MaterialTheme.typography.labelLarge)
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        TextButton(
                            onClick = { showRedirectUriHelp = !showRedirectUriHelp },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("toggle_redirect_uri_help_button"),
                        ) {
                            Text(
                                text = if (showRedirectUriHelp) {
                                    "Hide Spotify Dashboard Redirect URI"
                                } else {
                                    "Need Redirect URI for Spotify Dashboard setup?"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = studio.muted,
                            )
                        }
                        if (showRedirectUriHelp) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Redirect URI",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = SpotifyAuthManager.REDIRECT_URI,
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.bodyMedium.fontSize,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        clipboard.setText(AnnotatedString(SpotifyAuthManager.REDIRECT_URI))
                                        copiedRedirect = true
                                    },
                                    border = BorderStroke(1.dp, studio.borderStrong),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("copy_redirect_uri_button"),
                                ) {
                                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(if (copiedRedirect) "Copied" else "Copy", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Scopes upfront: ${SpotifyAuthManager.REQUIRED_SCOPES.joinToString(" · ")}",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.muted,
                    )
                }
            }

            // 2b. Leaderboard Display & Rating Legend Card
            item(key = "leaderboard_display_card") {
                CollapsibleSettingsCard(
                    title = "Leaderboard Display & Stats",
                    summary = if (state.settings.showSecondaryStats) {
                        "Secondary stats On · Rating legend"
                    } else {
                        "Secondary stats Off · Rating legend"
                    },
                    expanded = isExpanded("leaderboard_display"),
                    onToggleExpanded = { toggleSection("leaderboard_display") },
                    testTag = "settings_section_header_leaderboard_display",
                    trailingContent = {
                        InlineHelpButton(
                            topicId = GuideTopicId.ELO_AND_RD,
                            onOpenHelp = onOpenHelp,
                            contentDescription = "Help on Elo, RD, and Momentum",
                        )
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Show Secondary Stats on Cards",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Display RD, match counts, and plays directly on leaderboard rows. Even when off, tap any row to open its full breakdown.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.settings.showSecondaryStats,
                            onCheckedChange = { viewModel.setShowSecondaryStats(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("settings_show_secondary_stats_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = studio.surfaceElevated,
                        border = BorderStroke(1.dp, studio.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "RATING STATS LEGEND",
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = studio.emerald,
                            )
                            Text(
                                text = "• Elo — Overall taste rating. Higher means stronger preference.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "• RD (Rating Deviation) — Rating uncertainty from 200 (newly seeded Tiers 2–4) or 120 (pre-calibrated Tier 1) down to 45 (high confidence, moves gently).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "• Matches (m) & Plays — Completed pairwise votes and synced Spotify listens.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 3. Unified N-Tier Playlist Setup (1–4 Tiers; 1 Tier auto-switches to Single-Playlist Mode)
            item(key = "playlist_tiers_card") {
                CollapsibleSettingsCard(
                    title = "Playlist Tiers & IDs",
                    summary = if (isSinglePlaylist) {
                        "Single-Playlist Mode"
                    } else {
                        "$tierCount Tiers configured"
                    },
                    borderColor = if (isSinglePlaylist) studio.sky.copy(alpha = 0.55f) else studio.border,
                    expanded = isExpanded("playlist_tiers"),
                    onToggleExpanded = { toggleSection("playlist_tiers") },
                    testTag = "settings_section_header_playlist_tiers",
                    trailingContent = {
                        InlineHelpButton(
                            topicId = GuideTopicId.TIERS_AND_MODES,
                            onOpenHelp = onOpenHelp,
                            contentDescription = "Help on Playlist Tiers",
                        )
                    },
                ) {
                    Text(
                        text = "Choose how many ranked tier playlists you use (1–4). Selecting 1 Tier automatically switches to Single-Playlist Mode.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (count in 1..4) {
                            val selected = tierCount == count
                            FilterChip(
                                selected = selected,
                                onClick = { viewModel.setTierCount(count) },
                                label = {
                                    Text(
                                        text = if (count == 1) "1 Tier" else "$count Tiers",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = if (count == 1) studio.skyContainer else studio.emeraldContainer,
                                    selectedLabelColor = if (count == 1) studio.sky else studio.emerald,
                                ),
                                modifier = Modifier.testTag("tier_count_chip_$count"),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    if (isSinglePlaylist) {
                        Text(
                            text = "Single-Playlist Mode active — Audits and Tier Sync are hidden so you (or a friend) can rank and sort any single playlist.",
                            style = MaterialTheme.typography.bodySmall,
                            color = studio.sky,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        StudioIdTextField(
                            label = "Playlist ID or Share Link",
                            value = tier1Input,
                            onValueChange = { tier1Input = it },
                            placeholder = "Paste any Spotify playlist ID or URL",
                            testTag = "input_single_playlist_id",
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "INITIAL ELO SEEDING STYLE",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.sky,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = singleSeedStyleInput != AppSettings.SEED_STYLE_PLAYLIST_ORDER,
                                onClick = { singleSeedStyleInput = AppSettings.SEED_STYLE_NEUTRAL_1500 },
                                label = { Text("Neutral 1500 Elo", style = MaterialTheme.typography.labelMedium) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.skyContainer,
                                    selectedLabelColor = studio.sky,
                                ),
                                modifier = Modifier.testTag("single_seed_neutral_chip"),
                            )
                            FilterChip(
                                selected = singleSeedStyleInput == AppSettings.SEED_STYLE_PLAYLIST_ORDER,
                                onClick = { singleSeedStyleInput = AppSettings.SEED_STYLE_PLAYLIST_ORDER },
                                label = { Text("Playlist Order", style = MaterialTheme.typography.labelMedium) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.skyContainer,
                                    selectedLabelColor = studio.sky,
                                ),
                                modifier = Modifier.testTag("single_seed_order_chip"),
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = {
                                viewModel.saveSinglePlaylistSettings(tier1Input, singleSeedStyleInput)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (recentSavedSection == "single_playlist") studio.emerald else studio.sky,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("save_single_playlist_button"),
                        ) {
                            if (recentSavedSection == "single_playlist") {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Saved Single-Playlist Settings", style = MaterialTheme.typography.labelLarge)
                            } else {
                                Text("Save Single-Playlist Settings", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    } else {
                        Text(
                            text = "Paste raw IDs, spotify:playlist: URIs, or share links — query parameters are stripped automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = studio.muted,
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        StudioIdTextField("Tier 1 Playlist ID (Required)", tier1Input, { tier1Input = it }, testTag = "input_tier1")
                        Spacer(modifier = Modifier.height(8.dp))
                        StudioIdTextField("Tier 2 Playlist ID (Required)", tier2Input, { tier2Input = it }, testTag = "input_tier2")
                        if (tierCount >= 3) {
                            Spacer(modifier = Modifier.height(8.dp))
                            StudioIdTextField("Tier 3 Playlist ID (Required)", tier3Input, { tier3Input = it }, testTag = "input_tier3")
                        }
                        if (tierCount >= 4) {
                            Spacer(modifier = Modifier.height(8.dp))
                            StudioIdTextField(
                                label = "Tier 4 Playlist ID (Optional — blank to skip)",
                                value = tier4Input,
                                onValueChange = { tier4Input = it },
                                placeholder = "Optional",
                                testTag = "input_tier4",
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        StudioIdTextField(
                            label = "Cumulative 1–2 Playlist ID (Optional · Tier 1 ∪ Tier 2)",
                            value = cum12Input,
                            onValueChange = { cum12Input = it },
                            placeholder = "Leave blank to auto-create from Audit",
                            testTag = "input_cum12",
                        )
                        if (tierCount >= 3) {
                            Spacer(modifier = Modifier.height(8.dp))
                            StudioIdTextField(
                                label = "Cumulative 1–3 Playlist ID (Optional · Tiers 1–3)",
                                value = cum13Input,
                                onValueChange = { cum13Input = it },
                                placeholder = "Leave blank to auto-create from Audit",
                                testTag = "input_cum13",
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Button(
                                onClick = {
                                    viewModel.savePlaylistConfig(
                                        PlaylistConfig(
                                            tier1Id = tier1Input,
                                            tier2Id = tier2Input,
                                            tier3Id = tier3Input,
                                            tier4Id = tier4Input,
                                            cumulative12Id = cum12Input,
                                            cumulative13Id = cum13Input,
                                        ),
                                    )
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("save_playlists_button"),
                            ) {
                                if (recentSavedSection == "playlists") {
                                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Saved Playlists", style = MaterialTheme.typography.labelLarge)
                                } else {
                                    Text("Save Playlists", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            OutlinedButton(
                                onClick = { viewModel.resetPlaylistDefaults() },
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("reset_playlists_button"),
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Clear", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // 3b. Favorite Albums & Favorite Artists Configuration Card
            item(key = "favorite_entities_card") {
                val favCfg = state.settings.favoriteEntitiesConfig
                CollapsibleSettingsCard(
                    title = "Favorite Albums & Artists",
                    summary = "Min ${favCfg.minSongsForAlbum} album / ${favCfg.minSongsForArtist} artist songs · ±${favCfg.suggestionHysteresisElo.roundToInt()} Elo",
                    expanded = isExpanded("favorite_entities"),
                    onToggleExpanded = { toggleSection("favorite_entities") },
                    testTag = "settings_section_header_favorite_entities",
                ) {
                    Text(
                        text = "Optional target Spotify playlists for Add/Remove suggestions and in-place LIS Elo Auto-Sort (groups tracks by Album/Artist Elo while preserving date added). Leave blank to rank library candidates locally.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    StudioIdTextField(
                        label = "Favorite Albums Playlist ID / URL (Optional)",
                        value = favAlbumsPlaylistInput,
                        onValueChange = { favAlbumsPlaylistInput = it },
                        placeholder = "Paste Spotify playlist ID or link (optional)",
                        testTag = "input_fav_albums_playlist",
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField(
                        label = "Favorite Artists Playlist ID / URL (Optional)",
                        value = favArtistsPlaylistInput,
                        onValueChange = { favArtistsPlaylistInput = it },
                        placeholder = "Paste Spotify playlist ID or link (optional)",
                        testTag = "input_fav_artists_playlist",
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    LabeledNumberSetting(
                        label = "Min Ranked Songs for Album Candidate",
                        value = favMinAlbumSongsInput,
                        onValueChange = { favMinAlbumSongsInput = it },
                        helper = "Albums with at least this many ranked songs in your library qualify as candidates (default 3). Editions like Deluxe/Remastered merge automatically.",
                        testTag = "input_fav_min_album_songs",
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LabeledNumberSetting(
                        label = "Min Ranked Songs for Artist Candidate",
                        value = favMinArtistSongsInput,
                        onValueChange = { favMinArtistSongsInput = it },
                        helper = "Artists with at least this many ranked songs (including features) qualify as candidates (default 5).",
                        testTag = "input_fav_min_artist_songs",
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LabeledNumberSetting(
                        label = "Min Votes Before Add/Remove Suggestion",
                        value = favMinMatchesInput,
                        onValueChange = { favMinMatchesInput = it },
                        helper = "Minimum head-to-head votes on an album or artist before suggesting playlist edits (default 3).",
                        testTag = "input_fav_min_matches",
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LabeledNumberSetting(
                        label = "Suggestion Hysteresis Buffer (Elo)",
                        value = favHysteresisInput,
                        onValueChange = { favHysteresisInput = it },
                        helper = "Extra Elo margin past the playlist boundary required before suggesting an add or removal (default 25).",
                        testTag = "input_fav_hysteresis",
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                val fallback = state.settings.favoriteEntitiesConfig
                                viewModel.saveFavoriteEntitiesConfig(
                                    FavoriteEntitiesConfig(
                                        favoriteAlbumsPlaylistId = favAlbumsPlaylistInput,
                                        favoriteArtistsPlaylistId = favArtistsPlaylistInput,
                                        minSongsForAlbum = favMinAlbumSongsInput.toIntOrNull() ?: fallback.minSongsForAlbum,
                                        minSongsForArtist = favMinArtistSongsInput.toIntOrNull() ?: fallback.minSongsForArtist,
                                        minMatchesForSuggestion = favMinMatchesInput.toIntOrNull() ?: fallback.minMatchesForSuggestion,
                                        suggestionHysteresisElo = favHysteresisInput.toDoubleOrNull() ?: fallback.suggestionHysteresisElo,
                                    ),
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("save_favorite_entities_button"),
                        ) {
                            if (recentSavedSection == "favorite_entities") {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Saved Favorites", style = MaterialTheme.typography.labelLarge)
                            } else {
                                Text("Save Favorites", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        OutlinedButton(
                            onClick = { viewModel.resetFavoriteEntitiesDefaults() },
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("reset_favorite_entities_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Defaults", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    if (state.trackCount > 0) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { pendingSeedFavoritesType = FavoriteEntityType.ALBUM },
                                enabled = !state.isBusy && !state.settings.freezeLocalDb,
                                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("settings_seed_favorite_albums_button"),
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Re-Seed Albums",
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = { pendingSeedFavoritesType = FavoriteEntityType.ARTIST },
                                enabled = !state.isBusy && !state.settings.freezeLocalDb,
                                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("settings_seed_favorite_artists_button"),
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Re-Seed Artists",
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // 4. Generalized Dynamic Elo Modifier Rules Card (only for 2–4 tier hierarchies)
            if (!isSinglePlaylist) {
                item(key = "modifier_rules_card") {
                    ModifierRulesCard(
                        rules = state.settings.modifierRules,
                        onUpsertRule = { viewModel.upsertModifierRule(it) },
                        onDeleteRule = { viewModel.deleteModifierRule(it) },
                        onResetDefaults = { viewModel.resetModifierRulesToDefaults() },
                        triggeringRuleId = state.triggeringModifierRuleId,
                        triggeringRuleProgress = state.modifierRuleProgress,
                        isAnyBusy = state.isBusy,
                        hasSeededTracks = state.trackCount > 0,
                        isDbFrozen = state.settings.freezeLocalDb,
                        onTriggerRule = { rule ->
                            pendingModifierRuleForPermission = rule
                            launchPendingModifierRule()
                        },
                        expanded = isExpanded("modifier_rules"),
                        onToggleExpanded = { toggleSection("modifier_rules") },
                    )
                }
            }

            // 5. Ranking & Tier Sync Tuning Card (Zero Truncated Labels, Clear Units & Descriptions)
            item(key = "phase3_tuning_card") {
                val p3Cfg = state.settings.phase3Config
                CollapsibleSettingsCard(
                    title = "Ranking & Tier Sync Tuning",
                    summary = "Batch ${state.settings.sessionMaxBatchTracks} · Boost ${p3Cfg.momentumWeightW1.roundToInt()} · Fatigue ${p3Cfg.earFatigueWindowDays}d · ±${p3Cfg.hysteresisBufferElo.roundToInt()} Elo",
                    expanded = isExpanded("phase3_tuning"),
                    onToggleExpanded = { toggleSection("phase3_tuning") },
                    testTag = "settings_section_header_phase3_tuning",
                    trailingContent = {
                        InlineHelpButton(
                            topicId = GuideTopicId.EFFECTIVE_SORT_AND_FATIGUE,
                            onOpenHelp = onOpenHelp,
                            contentDescription = "Help on Hot Factor and Ear Fatigue",
                        )
                    },
                ) {
                    Text(
                        text = "Tune how recent plays boost Hot Factor, how overplayed songs are protected from ear-fatigue losses, and when tier moves are suggested.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "HOT FACTOR",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.sky,
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    LabeledNumberSetting(
                        label = "Recent Play Boost Weight",
                        value = p3RecentBoostInput,
                        onValueChange = { p3RecentBoostInput = it },
                        helper = "Uncapped boost added to Hot Factor from recent listens. Pure Elo never changes; set to 0 to turn boost off.",
                        testTag = "input_p3_w1",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Recent Listening Boost Window (days)",
                        value = p3RecentBoostWindowInput,
                        onValueChange = { p3RecentBoostWindowInput = it },
                        helper = "Past days of Spotify listens counted toward the uncapped Recent Play Boost (default 180d).",
                        testTag = "input_p3_boost_window",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Recency Decay Ratio",
                        value = p3TimeDecayRatioInput,
                        onValueChange = { p3TimeDecayRatioInput = it },
                        helper = "How many times more a play today counts than one at the end of the window, decaying logarithmically (default 5; set to 1 for no decay).",
                        testTag = "input_p3_time_decay_ratio",
                    )
                    val previewWeight = p3RecentBoostInput.toDoubleOrNull()?.coerceIn(0.0, 200.0)
                        ?: state.settings.phase3Config.momentumWeightW1
                    val previewWindowDays = (p3RecentBoostWindowInput.toIntOrNull()
                        ?: state.settings.phase3Config.recentBoostWindowDays).coerceIn(1, 3650)
                    val previewRatio = Phase3TuningConfig.normalizeTimeDecayRatio(
                        p3TimeDecayRatioInput.toDoubleOrNull() ?: state.settings.phase3Config.timeDecayRatio,
                    )
                    val midDay = (previewWindowDays / 2).coerceAtLeast(1)
                    val msPerDay = 86_400_000L
                    val previewNowMs = previewWindowDays.toLong() * msPerDay
                    val wMid = EffectiveScoreEngine.computePlayTimeDecayWeight(
                        playedAtMs = previewNowMs - midDay.toLong() * msPerDay,
                        windowDays = previewWindowDays,
                        decayRatio = previewRatio,
                        nowMs = previewNowMs,
                    )
                    val wEnd = EffectiveScoreEngine.computePlayTimeDecayWeight(
                        playedAtMs = previewNowMs - previewWindowDays.toLong() * msPerDay,
                        windowDays = previewWindowDays,
                        decayRatio = previewRatio,
                        nowMs = previewNowMs,
                    )
                    val p5Today = EffectiveScoreEngine.computeBoostPoints(5.0, previewWeight).roundToInt()
                    val p20Today = EffectiveScoreEngine.computeBoostPoints(20.0, previewWeight).roundToInt()
                    val p50Today = EffectiveScoreEngine.computeBoostPoints(50.0, previewWeight).roundToInt()
                    val p5End = EffectiveScoreEngine.computeBoostPoints(5.0 * wEnd, previewWeight).roundToInt()
                    val p20End = EffectiveScoreEngine.computeBoostPoints(20.0 * wEnd, previewWeight).roundToInt()
                    val p50End = EffectiveScoreEngine.computeBoostPoints(50.0 * wEnd, previewWeight).roundToInt()
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = String.format(
                            java.util.Locale.US,
                            "Decay weight: Day 0 = 1.00 · Day %d = %.2f · Day %d = %.2f",
                            midDay,
                            wMid,
                            previewWindowDays,
                            wEnd,
                        ),
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.sky,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Boost (weight × ln(1 + weighted)): Today 5=+$p5Today, 20=+$p20Today, 50=+$p50Today · Day $previewWindowDays: 5=+$p5End, 20=+$p20End, 50=+$p50End pts",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "EAR-FATIGUE PROTECTION",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.amber,
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    LabeledNumberSetting(
                        label = "Ear Fatigue Window (days)",
                        value = p3EarFatigueWindowInput,
                        onValueChange = { p3EarFatigueWindowInput = it },
                        helper = "Independent shorter lookback window for detecting overplayed tracks (default 60d).",
                        testTag = "input_p3_fatigue_window",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Overplay Loss Reduction (%)",
                        value = p3LossShieldInput,
                        onValueChange = { p3LossShieldInput = it },
                        helper = "Percentage cut to Elo losses when a song is overplayed. Example: 50% reduces a −14 loss to −7 while wins still earn 100%.",
                        testTag = "input_p3_loss_shield",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Overplay Trigger (plays in fatigue window)",
                        value = p3OverplayThresholdInput,
                        onValueChange = { p3OverplayThresholdInput = it },
                        helper = "Plays within the Ear Fatigue Window before loss reduction activates and the song is skipped in Quick Compare while fresher songs are available.",
                        testTag = "input_p3_overplay_threshold",
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(14.dp))

                    val savedBatchLimit = state.settings.sessionMaxBatchTracks
                    val parsedBatchInput = sessionMaxBatchInput.toIntOrNull()
                    val previewBatchLimit = AppSettings.normalizeSessionMaxBatchTracks(
                        parsedBatchInput ?: savedBatchLimit,
                    )
                    val previewMinBatch = ListeningHistorySyncer.deriveMinBatchTracks(previewBatchLimit)

                    Text(
                        text = "LISTENING SESSION BATCH SIZE",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.emerald,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Maximum distinct songs grouped into one pending Listening Session (${AppSettings.MIN_SESSION_MAX_BATCH_TRACKS}–${AppSettings.MAX_SESSION_MAX_BATCH_TRACKS}). Longer listening stretches split into multiple batches; short sessions under $previewMinBatch songs combine into $previewMinBatch–$previewBatchLimit track batches.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AppSettings.SESSION_MAX_BATCH_PRESETS.forEach { (limit, label) ->
                            val selected = savedBatchLimit == limit
                            Surface(
                                onClick = {
                                    sessionMaxBatchInput = limit.toString()
                                    viewModel.setSessionMaxBatchTracks(limit)
                                },
                                shape = MaterialTheme.shapes.small,
                                color = if (selected) studio.emeraldContainer else studio.surfaceElevated,
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) studio.emerald else studio.borderStrong,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("session_max_batch_preset_$limit"),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        ),
                                        color = if (selected) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            LabeledNumberSetting(
                                label = "Custom Max Songs per Batch (${AppSettings.MIN_SESSION_MAX_BATCH_TRACKS}–${AppSettings.MAX_SESSION_MAX_BATCH_TRACKS})",
                                value = sessionMaxBatchInput,
                                onValueChange = { raw ->
                                    sessionMaxBatchInput = raw.filter { it.isDigit() }.take(3)
                                },
                                helper = "Applies immediately to pending sessions (active in-progress sessions stay locked).",
                                testTag = "input_session_max_batch_tracks",
                            )
                        }
                        val hasCustomChange = parsedBatchInput != null &&
                            AppSettings.normalizeSessionMaxBatchTracks(parsedBatchInput) != savedBatchLimit
                        OutlinedButton(
                            onClick = {
                                val nextLimit = parsedBatchInput ?: savedBatchLimit
                                val normalized = AppSettings.normalizeSessionMaxBatchTracks(nextLimit)
                                sessionMaxBatchInput = normalized.toString()
                                viewModel.setSessionMaxBatchTracks(normalized)
                            },
                            enabled = hasCustomChange,
                            border = BorderStroke(
                                1.dp,
                                if (hasCustomChange) studio.emerald else studio.borderStrong,
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = studio.emerald,
                            ),
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .height(48.dp)
                                .testTag("apply_session_max_batch_button"),
                        ) {
                            Text("Apply", style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "SESSION ORDERING ANCHORS",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.sky,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Include 1 or 2 read-only library anchor songs in Order Session so all-high or all-low sessions can calibrate up or down together. Anchors keep their Elo, matches, and Recent Form untouched (saves immediately).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val currentAnchors = state.settings.orderSessionAnchorCount
                        AppSettings.ORDER_SESSION_ANCHOR_OPTIONS.forEach { (count, label) ->
                            val selected = currentAnchors == count
                            Surface(
                                onClick = { viewModel.setOrderSessionAnchorCount(count) },
                                shape = MaterialTheme.shapes.small,
                                color = if (selected) studio.skyContainer else studio.surfaceElevated,
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) studio.sky else studio.borderStrong,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("order_session_anchors_option_$count"),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        ),
                                        color = if (selected) studio.sky else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    if (!isSinglePlaylist) {
                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = studio.border)
                        Spacer(modifier = Modifier.height(14.dp))

                        Text(
                            text = "TIER CUTOFFS & ANTI–FLIP-FLOP BUFFER",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.emerald,
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        LabeledNumberSetting(
                            label = "Tier 1 Minimum Elo",
                            value = p3T1Input,
                            onValueChange = { p3T1Input = it },
                            helper = "Baseline Elo cutoff separating Tier 1 from Tier 2.",
                            testTag = "input_p3_t1",
                        )
                        if (tierCount >= 3) {
                            Spacer(modifier = Modifier.height(8.dp))
                            LabeledNumberSetting(
                                label = "Tier 2 Minimum Elo",
                                value = p3T2Input,
                                onValueChange = { p3T2Input = it },
                                helper = "Baseline Elo cutoff separating Tier 2 from Tier 3.",
                                testTag = "input_p3_t2",
                            )
                        }
                        if (tierCount >= 4) {
                            Spacer(modifier = Modifier.height(8.dp))
                            LabeledNumberSetting(
                                label = "Tier 3 Minimum Elo",
                                value = p3T3Input,
                                onValueChange = { p3T3Input = it },
                                helper = "Baseline Elo cutoff separating Tier 3 from Tier 4.",
                                testTag = "input_p3_t3",
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        LabeledNumberSetting(
                            label = "Extra Margin Past Cutoff (±Elo)",
                            value = p3BufferInput,
                            onValueChange = { p3BufferInput = it },
                            helper = "Extra Elo points past a tier cutoff required before suggesting a promotion or demotion (e.g., 1600 cutoff ± 30 promotes at 1630 and demotes at 1570).",
                            testTag = "input_p3_hysteresis",
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LabeledNumberSetting(
                            label = "Minimum Comparisons Before Moving",
                            value = p3MinMatchesInput,
                            onValueChange = { p3MinMatchesInput = it },
                            helper = "Minimum head-to-head matchups required on a song before suggesting a tier move.",
                            testTag = "input_p3_min_matches",
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                val fallback = state.settings.phase3Config
                                viewModel.savePhase3Config(
                                    config = Phase3TuningConfig(
                                        momentumWeightW1 = p3RecentBoostInput.toDoubleOrNull() ?: fallback.momentumWeightW1,
                                        overplayWeightW2 = 0.0,
                                        rediscoveryBoostWeight = 0.0,
                                        overplayLossShieldPct = p3LossShieldInput.toDoubleOrNull() ?: fallback.overplayLossShieldPct,
                                        overplayThresholdPlays = p3OverplayThresholdInput.toIntOrNull() ?: fallback.overplayThresholdPlays,
                                        earFatigueWindowDays = p3EarFatigueWindowInput.toIntOrNull() ?: fallback.earFatigueWindowDays,
                                        recentBoostWindowDays = p3RecentBoostWindowInput.toIntOrNull() ?: fallback.recentBoostWindowDays,
                                        timeDecayRatio = Phase3TuningConfig.normalizeTimeDecayRatio(
                                            p3TimeDecayRatioInput.toDoubleOrNull() ?: fallback.timeDecayRatio,
                                        ),
                                        boostCurveType = Phase3TuningConfig.BOOST_CURVE_LOGARITHMIC,
                                        tier1Boundary = p3T1Input.toDoubleOrNull() ?: fallback.tier1Boundary,
                                        tier2Boundary = p3T2Input.toDoubleOrNull() ?: fallback.tier2Boundary,
                                        tier3Boundary = p3T3Input.toDoubleOrNull() ?: fallback.tier3Boundary,
                                        hysteresisBufferElo = p3BufferInput.toDoubleOrNull() ?: fallback.hysteresisBufferElo,
                                        minMatchesForTierMove = p3MinMatchesInput.toIntOrNull() ?: fallback.minMatchesForTierMove,
                                    ),
                                    sessionMaxBatchTracks = sessionMaxBatchInput.toIntOrNull()
                                        ?: state.settings.sessionMaxBatchTracks,
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("save_phase3_tuning_button"),
                        ) {
                            if (recentSavedSection == "tuning") {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Saved Tuning", style = MaterialTheme.typography.labelLarge)
                            } else {
                                Text("Save Tuning", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        OutlinedButton(
                            onClick = { viewModel.resetPhase3Defaults() },
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("reset_phase3_tuning_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Defaults", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 5b. Effective Score Rotation Playlist Card (Multi-Tier Mode)
            if (!isSinglePlaylist) {
                item(key = "effective_rotation_card") {
                    CollapsibleSettingsCard(
                        title = "Hot Rotation Playlist",
                        summary = "Top ${state.settings.effectiveRotationConfig.topN} songs across all tiers",
                        expanded = isExpanded("effective_rotation"),
                        onToggleExpanded = { toggleSection("effective_rotation") },
                        testTag = "settings_section_header_effective_rotation",
                    ) {
                        Text(
                            text = "Auto-manages a dedicated playlist with your Top N songs across all tiers ranked by Hot Factor. Canonical Tier 1 stays strictly sorted by Pure Elo.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        StudioIdTextField(
                            label = "Target Hot Rotation Playlist ID",
                            value = effRotPlaylistInput,
                            onValueChange = { effRotPlaylistInput = it },
                            placeholder = "Paste existing Spotify playlist ID or share link",
                            testTag = "input_eff_rot_playlist_id",
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        LabeledNumberSetting(
                            label = "Top Tracks Limit (Top N)",
                            value = effRotTopNInput,
                            onValueChange = { effRotTopNInput = it },
                            helper = "Number of top tracks across all tiers to keep in this playlist by Hot Factor (10–10,000). Defaults to 1000.",
                            testTag = "input_eff_rot_top_n",
                        )

                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Button(
                                onClick = {
                                    val fallback = state.settings.effectiveRotationConfig
                                    viewModel.saveEffectiveRotationConfig(
                                        EffectiveRotationConfig(
                                            targetPlaylistId = effRotPlaylistInput,
                                            topN = effRotTopNInput.toIntOrNull() ?: fallback.topN,
                                        ),
                                    )
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (recentSavedSection == "effective_rotation") studio.emerald else studio.sky,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("save_effective_rotation_button"),
                            ) {
                                if (recentSavedSection == "effective_rotation") {
                                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Saved Rotation Rules", style = MaterialTheme.typography.labelLarge)
                                } else {
                                    Text("Save Rotation Rules", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            OutlinedButton(
                                onClick = { viewModel.resetEffectiveRotationDefaults() },
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("reset_effective_rotation_button"),
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Defaults", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // 6. Discovery Queue (Suggestions Tab) Card
            item(key = "listen_more_rules_card") {
                val lmCfg = state.settings.listenMoreConfig
                CollapsibleSettingsCard(
                    title = "Discovery Queue (Suggestions Tab)",
                    summary = "Max ${lmCfg.targetQueueSize} · ≥${lmCfg.minEloThreshold.roundToInt()} Elo · ${lmCfg.neglectedDays}d window",
                    expanded = isExpanded("listen_more_rules"),
                    onToggleExpanded = { toggleSection("listen_more_rules") },
                    testTag = "settings_section_header_listen_more_rules",
                ) {
                    Text(
                        text = "Finds high-rated songs with the biggest Discovery Gap between your rating and recent listening, and syncs your picks into an existing Spotify playlist (does not create a new playlist).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    StudioIdTextField(
                        label = "Target Discovery Playlist ID (separate from seeding)",
                        value = lmTargetPlaylistInput,
                        onValueChange = { lmTargetPlaylistInput = it },
                        placeholder = "Paste existing Spotify playlist ID or share link",
                        testTag = "input_lm_target_playlist_id",
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Max Discovery Suggestions",
                        value = lmTargetSizeInput,
                        onValueChange = { lmTargetSizeInput = it },
                        helper = "Maximum number of top Discovery Gap songs shown in the Suggestions tab.",
                        testTag = "input_lm_target_size",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Minimum Song Rating (Elo)",
                        value = lmMinEloInput,
                        onValueChange = { lmMinEloInput = it },
                        helper = "Only surface songs rated at or above this Elo.",
                        testTag = "input_lm_min_elo",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Lookback Window (days)",
                        value = lmLookbackDaysInput,
                        onValueChange = { lmLookbackDaysInput = it },
                        helper = "Days of listening history checked when computing each song's Discovery Gap.",
                        testTag = "input_lm_neglected_days",
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LabeledNumberSetting(
                        label = "Remove After Recent Plays",
                        value = lmRemovePlaysInput,
                        onValueChange = { lmRemovePlaysInput = it },
                        helper = "Suggest clearing a song from your Discovery playlist once you've played it this many times in the lookback window.",
                        testTag = "input_lm_graduate_plays",
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                val fallback = state.settings.listenMoreConfig
                                viewModel.saveListenMoreConfig(
                                    ListenMoreConfig(
                                        targetPlaylistId = lmTargetPlaylistInput,
                                        targetQueueSize = lmTargetSizeInput.toIntOrNull() ?: fallback.targetQueueSize,
                                        minEloThreshold = lmMinEloInput.toDoubleOrNull() ?: fallback.minEloThreshold,
                                        neglectedDays = lmLookbackDaysInput.toIntOrNull() ?: fallback.neglectedDays,
                                        graduateAfterPlays = lmRemovePlaysInput.toIntOrNull() ?: fallback.graduateAfterPlays,
                                    ),
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (recentSavedSection == "discovery") studio.emerald else studio.violet,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("save_listen_more_config_button"),
                        ) {
                            if (recentSavedSection == "discovery") {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Saved Discovery Rules", style = MaterialTheme.typography.labelLarge)
                            } else {
                                Text("Save Discovery Rules", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        OutlinedButton(
                            onClick = { viewModel.resetListenMoreDefaults() },
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("reset_listen_more_config_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Defaults", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 7. Background Play Tracking Cadence & Offline Notification Listener
            item(key = "background_sync_card") {
                val syncLabel = AppSettings.BACKGROUND_SYNC_OPTIONS
                    .firstOrNull { it.first == state.settings.backgroundSyncMinutes }
                    ?.second
                    ?: "Off"
                val offlineEnabled = state.settings.offlineNotificationLoggerEnabled
                val summaryText = when {
                    offlineEnabled && hasNotificationAccess -> "Sync: $syncLabel · Offline listener active"
                    offlineEnabled && !hasNotificationAccess -> "Sync: $syncLabel · Needs access"
                    else -> "Currently: $syncLabel"
                }
                CollapsibleSettingsCard(
                    title = "Background Play Sync Cadence",
                    summary = summaryText,
                    expanded = isExpanded("background_sync"),
                    onToggleExpanded = { toggleSection("background_sync") },
                    testTag = "settings_section_header_background_sync",
                ) {
                    Text(
                        text = "Polls Spotify's last 50 played tracks automatically via battery-friendly WorkManager (30m, 1h, 6h, 1d, or Off).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for ((mins, label) in AppSettings.BACKGROUND_SYNC_OPTIONS) {
                            FilterChip(
                                selected = state.settings.backgroundSyncMinutes == mins,
                                onClick = { viewModel.setBackgroundSyncMinutes(context, mins) },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.emeraldContainer,
                                    selectedLabelColor = studio.emerald,
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("bg_sync_chip_$mins"),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Offline Play Logging (Notification Access)",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Event-driven listener for Spotify's MediaSession (ignores all other apps, zero polling). Logs plays offline after 30s (or 50% of short tracks), reconciles against Spotify sync within ±10m so plays are never double-counted, and caps each song to at most one session card per hour.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = offlineEnabled,
                            onCheckedChange = { viewModel.setOfflineNotificationLoggerEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = studio.emerald,
                                checkedTrackColor = studio.emeraldContainer,
                            ),
                            modifier = Modifier.testTag("offline_notification_logger_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { SpotifyNotificationListenerService.openNotificationAccessSettings(context) },
                            border = BorderStroke(
                                1.dp,
                                if (hasNotificationAccess) studio.emerald.copy(alpha = 0.6f) else studio.amber,
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("open_notification_access_button"),
                        ) {
                            Text(
                                text = if (hasNotificationAccess) "Manage Access" else "Grant Notification Access",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (hasNotificationAccess) studio.emerald else studio.amber,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    val statusLine = when {
                        !hasNotificationAccess ->
                            "Android Notification Access is off. Tap \"Grant Notification Access\" and enable Spotify Ranker Offline Plays."
                        !offlineEnabled ->
                            "Notification Access is granted, but offline logging is paused by the switch above."
                        !state.settings.lastOfflinePlayTitle.isNullOrBlank() ->
                            "Active · Last offline play: ${state.settings.lastOfflinePlayTitle}"
                        state.offlineLoggerState.isTrackingSpotifySession ->
                            "Active · Connected to Spotify playback session (${state.offlineLoggerState.sessionPlaysLogged} logged)."
                        state.offlineLoggerState.isServiceConnected ->
                            "Active · Listening for Spotify playback (${state.offlineLoggerState.sessionPlaysLogged} logged)."
                        else ->
                            "Access granted · Waiting for Android to connect listener…"
                    }
                    Text(
                        text = statusLine,
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = if (hasNotificationAccess && offlineEnabled) {
                            studio.emerald
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.testTag("offline_notification_logger_status"),
                    )
                }
            }

            // 8. Elo Database & JSON Backup (SAF) Card
            item(key = "elo_backup_card") {
                CollapsibleSettingsCard(
                    title = "Elo Database & JSON Backup",
                    summary = "${state.trackCount} tracks · Seed, Export, or Import",
                    expanded = isExpanded("elo_backup"),
                    onToggleExpanded = { toggleSection("elo_backup") },
                    testTag = "settings_section_header_elo_backup",
                    trailingContent = {
                        InlineHelpButton(
                            topicId = GuideTopicId.SYNC_CACHE_AND_BACKUP,
                            onOpenHelp = onOpenHelp,
                            contentDescription = "Help on Sync, Cache, and Backups",
                        )
                    },
                ) {
                    Text(
                        text = "${state.trackCount} tracks in Room DB · schemaVersion 2 · RD tracked",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            preserveHistory = true
                            showSeedConfirm = true
                        },
                        enabled = !state.isBusy && !state.settings.freezeLocalDb,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emeraldContainer,
                            contentColor = studio.emerald,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("settings_seed_reset_button"),
                    ) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = when {
                                state.settings.freezeLocalDb -> "Seeding Locked (DB Frozen)"
                                state.settings.mockDevModeEnabled -> "Seed Mock Elo Database (0 API Calls)"
                                else -> "Seed / Reset Elo Database"
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                exportLauncher.launch("spotify-ranker-backup-$stamp.json.gz")
                            },
                            enabled = !state.isBusy,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("export_json_button"),
                        ) {
                            Icon(Icons.Outlined.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Export Backup", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = {
                                importLauncher.launch(
                                    arrayOf("application/gzip", "application/x-gzip", "application/json", "*/*"),
                                )
                            },
                            enabled = !state.isBusy,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("import_json_button"),
                        ) {
                            Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Import Backup", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(12.dp))

                    // Quiet opt-in Calibration & Tuning Telemetry sub-section
                    Surface(
                        color = studio.surfaceElevated,
                        border = BorderStroke(1.dp, studio.border),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Calibration & Tuning Data",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "Quietly logs pre-pick Artist, Album & Song feature snapshots plus periodic convergence checks.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = state.settings.calibrationRecordingEnabled,
                                    onCheckedChange = { viewModel.setCalibrationRecordingEnabled(it) },
                                    colors = SwitchDefaults.colors(checkedTrackColor = studio.emerald),
                                    modifier = Modifier.testTag("settings_calibration_recording_switch"),
                                )
                            }

                            AnimatedVisibility(
                                visible = state.settings.calibrationRecordingEnabled || state.calibrationCounts.totalRows > 0,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val c = state.calibrationCounts
                                    Text(
                                        text = "${c.artistCount} Artists · ${c.albumCount} Albums · ${c.songCount} Songs · ${c.convergenceCount} Snapshots",
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        ),
                                        color = studio.muted,
                                        modifier = Modifier.testTag("settings_calibration_counts_text"),
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "Include in Regular Backups",
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = "Embeds calibration rows inside local & Drive backups.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Switch(
                                            checked = state.settings.includeCalibrationInBackups,
                                            onCheckedChange = { viewModel.setIncludeCalibrationInBackups(it) },
                                            colors = SwitchDefaults.colors(checkedTrackColor = studio.emerald),
                                            modifier = Modifier.testTag("settings_calibration_in_backups_switch"),
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                                calibrationExportLauncher.launch(
                                                    "spotify-ranker-calibration-$stamp.json.gz",
                                                )
                                            },
                                            enabled = !state.isBusy,
                                            border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.55f)),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                                            contentPadding = PaddingValues(horizontal = 10.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("export_calibration_button"),
                                        ) {
                                            Icon(
                                                Icons.Outlined.Upload,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "Export Dataset",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = { showClearCalibrationConfirm = true },
                                            enabled = !state.isBusy && c.totalRows > 0,
                                            border = BorderStroke(1.dp, studio.rose.copy(alpha = 0.5f)),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.rose),
                                            contentPadding = PaddingValues(horizontal = 10.dp),
                                            modifier = Modifier
                                                .height(48.dp)
                                                .testTag("clear_calibration_button"),
                                        ) {
                                            Icon(
                                                Icons.Outlined.DeleteSweep,
                                                contentDescription = "Clear calibration data",
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("Clear", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 8b. Google Drive Automatic Cloud Backups Card
            item(key = "google_drive_backup_card") {
                GoogleDriveBackupCard(
                    config = state.settings.driveBackupConfig,
                    driveState = state.driveState,
                    isMockMode = state.settings.mockDevModeEnabled,
                    recentSavedSection = recentSavedSection,
                    onConnect = { viewModel.startDriveConnect(context) },
                    onDisconnect = { viewModel.disconnectDrive(context) },
                    onBackupNow = { viewModel.runManualDriveBackup(context) },
                    onOpenRestorePicker = { viewModel.openDriveRestorePicker(context) },
                    onSavePreferences = { autoBackup, warnCellular, largeMb ->
                        viewModel.saveDriveBackupPreferences(autoBackup, warnCellular, largeMb)
                    },
                    expanded = isExpanded("google_drive"),
                    onToggleExpanded = { toggleSection("google_drive") },
                )
            }

            // 9. Cache & Bulk Staging Card (non-configurable internal snapshot_id cache hidden)
            item(key = "dev_cache_card") {
                val cacheStateLabel = if (state.settings.cacheModeEnabled) "Cache On" else "Cache Off"
                val stageStateLabel = if (state.settings.stageEditsEnabled) "Bulk Stage On" else "Instant Edits"
                val likedSkippedNote = if (state.settings.skipLikedSongsAudit) " · Liked skipped" else ""
                val artState = state.artworkCacheState
                val artExpanded = isExpanded("dev_cache")
                LaunchedEffect(artExpanded) {
                    if (artExpanded) {
                        viewModel.refreshArtworkCacheStats()
                    }
                }
                val artSummaryChip = if (artState.totalLibraryUrlsCount > 0) {
                    " · ${artState.cachedUrlsCount}/${artState.totalLibraryUrlsCount} art"
                } else {
                    ""
                }
                CollapsibleSettingsCard(
                    title = "Cache & Bulk Staging",
                    summary = "$cacheStateLabel · $stageStateLabel$likedSkippedNote · ${state.cacheSummary.playlistCount} cached$artSummaryChip",
                    expanded = artExpanded,
                    onToggleExpanded = { toggleSection("dev_cache") },
                    testTag = "settings_section_header_dev_cache",
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Cache Cumulative & Liked Songs",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Reuse locally cached Cumulative playlists and Liked Songs during Audits, Syncs, and Seeding to cut API calls. Unprotected Tier playlists still check snapshot_id live when connected.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.settings.cacheModeEnabled,
                            onCheckedChange = { viewModel.setCacheModeEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("developer_cache_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Stage Edits for Bulk Commit",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Queue Audit fixes, Tier Moves, and Favorite playlist edits locally so you can review, undo, and commit them to Spotify in batched API calls (up to 100 tracks per call) instead of sending each edit immediately.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.settings.stageEditsEnabled,
                            onCheckedChange = { viewModel.setStageEditsEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.sky,
                            ),
                            modifier = Modifier.testTag("stage_edits_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Skip Liked Songs in Audit",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Skip paginating Liked Songs during Audit scans to avoid heavy API usage. Disables the Missing from Liked Songs check.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = state.settings.skipLikedSongsAudit,
                            onCheckedChange = { viewModel.setSkipLikedSongsAudit(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                checkedTrackColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("skip_liked_songs_audit_switch"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(10.dp))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${state.cacheSummary.playlistCount} playlists cached · ${state.cacheSummary.totalTracks} tracks · Updated ${formatTimestamp(state.cacheSummary.lastUpdatedMs)}",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.clearCachedTierPlaylists() },
                                enabled = !state.settings.isSinglePlaylistMode || state.cacheSummary.playlistCount > 0,
                                border = BorderStroke(1.dp, studio.borderStrong),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("clear_tiers_cache_button"),
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Clear Tiers", style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = { viewModel.clearCachedPlaylists() },
                                enabled = state.cacheSummary.playlistCount > 0,
                                border = BorderStroke(1.dp, studio.borderStrong),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("clear_cache_button"),
                            ) {
                                Icon(Icons.Outlined.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Clear All", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(10.dp))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Offline Album Artwork",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Keep compact album and artist covers stored on-device so artwork stays visible offline across leaderboards and matchups.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (artState.isWarming) {
                                "Caching ${artState.warmProcessed}/${artState.warmTotal} missing covers… (${artState.cachedUrlsCount}/${artState.totalLibraryUrlsCount} ready)"
                            } else {
                                "${artState.cachedUrlsCount}/${artState.totalLibraryUrlsCount} covers cached · ${ArtworkPreloader.formatByteSize(artState.diskSizeBytes)}"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = if (artState.isWarming) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("artwork_cache_stats_text"),
                        )
                        if (artState.isWarming) {
                            val progress = if (artState.warmTotal > 0) {
                                (artState.warmProcessed.toFloat() / artState.warmTotal.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            LinearProgressIndicator(
                                progress = { progress },
                                color = studio.emerald,
                                trackColor = studio.surfaceElevated,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp),
                            )
                        } else if (!artState.lastSummary.isNullOrBlank()) {
                            Text(
                                text = artState.lastSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { viewModel.warmOfflineArtworkCache() },
                                enabled = !artState.isWarming && artState.totalLibraryUrlsCount > 0,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("warm_artwork_cache_button"),
                            ) {
                                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (artState.isWarming) "Caching…" else "Cache Covers",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            OutlinedButton(
                                onClick = { viewModel.clearOfflineArtworkCache() },
                                enabled = !artState.isWarming && (artState.cachedUrlsCount > 0 || artState.diskSizeBytes > 0L),
                                border = BorderStroke(1.dp, studio.borderStrong),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("clear_artwork_cache_button"),
                            ) {
                                Icon(Icons.Outlined.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Clear Art", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(72.dp))
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 720.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("settings_feedback_snackbar"),
        ) { data ->
            val isErr = state.isStatusError
            com.example.ui.components.SwipeToDismissContainer(
                dismissKey = data,
                onDismiss = { data.dismiss() },
            ) {
                Snackbar(
                    snackbarData = data,
                    containerColor = if (isErr) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        studio.emeraldContainer
                    },
                    contentColor = if (isErr) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        studio.emerald
                    },
                    actionColor = if (isErr) {
                        MaterialTheme.colorScheme.error
                    } else {
                        studio.emerald
                    },
                )
            }
        }
    }
}

@Composable
private fun StudioIdTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    testTag: String,
) {
    val studio = LocalStudioColors.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        placeholder = if (placeholder.isNotEmpty()) {
            { Text(placeholder, style = MaterialTheme.typography.bodySmall) }
        } else {
            null
        },
        textStyle = MonoTabularStyle.copy(
            fontSize = MaterialTheme.typography.bodySmall.fontSize,
            color = MaterialTheme.colorScheme.onSurface,
        ),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
        ),
        shape = MaterialTheme.shapes.small,
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = studio.borderStrong,
            focusedBorderColor = studio.emerald,
            unfocusedContainerColor = MaterialTheme.colorScheme.background,
            focusedContainerColor = MaterialTheme.colorScheme.background,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
    )
}

@Composable
private fun LabeledNumberSetting(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    helper: String,
    testTag: String,
) {
    val studio = LocalStudioColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = { raw ->
                onValueChange(raw.filter { it.isDigit() || it == '.' })
            },
            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
            textStyle = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.bodyMedium.fontSize,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            shape = MaterialTheme.shapes.small,
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = studio.borderStrong,
                focusedBorderColor = studio.emerald,
                unfocusedContainerColor = MaterialTheme.colorScheme.background,
                focusedContainerColor = MaterialTheme.colorScheme.background,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = helper,
            style = MaterialTheme.typography.bodySmall,
            color = studio.muted,
        )
    }
}
