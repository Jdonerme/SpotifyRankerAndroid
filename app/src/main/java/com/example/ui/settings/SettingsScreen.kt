package com.example.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.auth.SpotifyAuthManager
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.example.data.store.isValidSpotifyClientId
import com.example.data.store.sanitizeClientId
import kotlin.math.roundToInt
import com.example.ui.components.ScopeUpgradeBanner
import com.example.ui.components.StudioCard
import com.example.ui.components.formatTimestamp
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onSeedDatabaseRequested: (wipeHistory: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    // Local editable form state synced when DataStore emits (e.g. after JSON import or reset)
    var clientIdInput by remember { mutableStateOf(state.settings.clientId) }
    var tier1Input by remember { mutableStateOf(state.settings.playlistConfig.tier1Id) }
    var tier2Input by remember { mutableStateOf(state.settings.playlistConfig.tier2Id) }
    var tier3Input by remember { mutableStateOf(state.settings.playlistConfig.tier3Id) }
    var tier4Input by remember { mutableStateOf(state.settings.playlistConfig.tier4Id) }
    var cum12Input by remember { mutableStateOf(state.settings.playlistConfig.cumulative12Id) }
    var cum13Input by remember { mutableStateOf(state.settings.playlistConfig.cumulative13Id) }

    var modPromoteInput by remember { mutableStateOf(state.settings.modifierConfig.promoteId) }
    var modRankTodoInput by remember { mutableStateOf(state.settings.modifierConfig.rankTodoId) }
    var modHistoricInput by remember { mutableStateOf(state.settings.modifierConfig.historicFavoritesId) }
    var modListenMoreInput by remember { mutableStateOf(state.settings.modifierConfig.listenMoreId) }
    var modDemoteInput by remember { mutableStateOf(state.settings.modifierConfig.demoteId) }

    var p3RecentBoostInput by remember { mutableStateOf(state.settings.phase3Config.momentumWeightW1.roundToInt().toString()) }
    var p3RediscoveryInput by remember { mutableStateOf(state.settings.phase3Config.rediscoveryBoostWeight.roundToInt().toString()) }
    var p3LossShieldInput by remember { mutableStateOf(state.settings.phase3Config.overplayLossShieldPct.roundToInt().toString()) }
    var p3OverplayThresholdInput by remember { mutableStateOf(state.settings.phase3Config.overplayThresholdPlays.toString()) }
    var p3WindowInput by remember { mutableStateOf(state.settings.phase3Config.recencyWindowDays.toString()) }
    var p3T1Input by remember { mutableStateOf(state.settings.phase3Config.tier1Boundary.roundToInt().toString()) }
    var p3T2Input by remember { mutableStateOf(state.settings.phase3Config.tier2Boundary.roundToInt().toString()) }
    var p3T3Input by remember { mutableStateOf(state.settings.phase3Config.tier3Boundary.roundToInt().toString()) }
    var p3BufferInput by remember { mutableStateOf(state.settings.phase3Config.hysteresisBufferElo.roundToInt().toString()) }
    var p3MinMatchesInput by remember { mutableStateOf(state.settings.phase3Config.minMatchesForTierMove.toString()) }

    LaunchedEffect(state.settings.clientId) {
        clientIdInput = state.settings.clientId
    }
    LaunchedEffect(state.settings.playlistConfig) {
        tier1Input = state.settings.playlistConfig.tier1Id
        tier2Input = state.settings.playlistConfig.tier2Id
        tier3Input = state.settings.playlistConfig.tier3Id
        tier4Input = state.settings.playlistConfig.tier4Id
        cum12Input = state.settings.playlistConfig.cumulative12Id
        cum13Input = state.settings.playlistConfig.cumulative13Id
    }
    LaunchedEffect(state.settings.modifierConfig) {
        modPromoteInput = state.settings.modifierConfig.promoteId
        modRankTodoInput = state.settings.modifierConfig.rankTodoId
        modHistoricInput = state.settings.modifierConfig.historicFavoritesId
        modListenMoreInput = state.settings.modifierConfig.listenMoreId
        modDemoteInput = state.settings.modifierConfig.demoteId
    }
    LaunchedEffect(state.settings.phase3Config) {
        val p3 = state.settings.phase3Config
        p3RecentBoostInput = p3.momentumWeightW1.roundToInt().toString()
        p3RediscoveryInput = p3.rediscoveryBoostWeight.roundToInt().toString()
        p3LossShieldInput = p3.overplayLossShieldPct.roundToInt().toString()
        p3OverplayThresholdInput = p3.overplayThresholdPlays.toString()
        p3WindowInput = p3.recencyWindowDays.toString()
        p3T1Input = p3.tier1Boundary.roundToInt().toString()
        p3T2Input = p3.tier2Boundary.roundToInt().toString()
        p3T3Input = p3.tier3Boundary.roundToInt().toString()
        p3BufferInput = p3.hysteresisBufferElo.roundToInt().toString()
        p3MinMatchesInput = p3.minMatchesForTierMove.toString()
    }

    var showSeedConfirm by remember { mutableStateOf(false) }
    var preserveHistory by remember { mutableStateOf(true) }
    var copiedRedirect by remember { mutableStateOf(false) }

    // Android Storage Access Framework launchers for JSON Backup & Restore
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportDatabaseToUri(context.contentResolver, uri)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.prepareImportFromUri(context.contentResolver, uri)
        }
    }

    // Confirmation dialog for Seed / Reset Elo Database
    if (showSeedConfirm) {
        AlertDialog(
            onDismissRequest = { showSeedConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Seed / Reset Elo Database?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (state.settings.mockDevModeEnabled) {
                            "Recomputes baseline Elo ratings from Offline Mock Dev Mode playlists (0 API calls), resets RD to 200, and resets match counts to 0."
                        } else {
                            "Recomputes baseline Elo ratings from Tiers 1–4 and the 5 modifier playlists, resets RD to 200, and resets match counts to 0."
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
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSeedConfirm = false
                        onSeedDatabaseRequested(!preserveHistory)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier.testTag("settings_confirm_seed_button"),
                ) {
                    Text("Seed Now")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSeedConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    // Confirmation dialog for SAF JSON Import Preview
    val preview = state.pendingImportPreview
    if (preview != null) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelImportPreview() },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Restore Database Backup?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Backup validated (schemaVersion ${preview.payload.schemaVersion}). Restoring will atomically replace your current Room database and playlist IDs:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Tracks: ${preview.trackCount}\n" +
                            "Play Events: ${preview.playEventCount}\n" +
                            "Ranking Sessions: ${preview.sessionCount}\n" +
                            "Comparison Logs: ${preview.comparisonCount}\n" +
                            "Playlist Snapshots: ${preview.snapshotCount}\n" +
                            "Exported: ${formatTimestamp(preview.exportedAtMs)}",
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
                Column {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Offline Mock Dev Mode · Spotify OAuth · Playlist IDs · JSON Backup",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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

            if (state.authState.needsScopeUpgrade) {
                item(key = "scope_upgrade") {
                    ScopeUpgradeBanner(
                        missingScopes = state.authState.missingScopes,
                        onReconnect = { viewModel.connectSpotify(context, clientIdInput) },
                    )
                }
            }

            // 0. Phase 1A: Offline / Mock Dev Mode Card (Unblocks Quota Immediately)
            item(key = "mock_dev_mode_card") {
                val isMock = state.settings.mockDevModeEnabled
                StudioCard(
                    borderColor = if (isMock) studio.amber.copy(alpha = 0.55f) else studio.border,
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
                                text = "Test Audits, one-click fixes, Elo Seeding, Rankings, and JSON Backups with deterministic fake playlists and 0 Spotify API calls.",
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
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Reset Mock Playlists & Discrepancies", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // 1. Spotify OAuth PKCE Card
            item(key = "spotify_auth") {
                StudioCard {
                    Text(
                        text = "Spotify OAuth (PKCE)",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (state.authState.isConnected) {
                            "Connected${state.authState.userDisplayName?.let { " as $it" }.orEmpty()}"
                        } else {
                            "Not connected · Add Redirect URI below in your Spotify Developer Dashboard"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.authState.isConnected) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    val sanitizedClientPreview = sanitizeClientId(clientIdInput)
                    val clientIdValid = isValidSpotifyClientId(sanitizedClientPreview)
                    StudioIdTextField(
                        label = "Spotify Client ID",
                        value = clientIdInput,
                        onValueChange = { clientIdInput = sanitizeClientId(it) },
                        placeholder = "32-char lowercase hex Client ID",
                        testTag = "settings_client_id_input",
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = when {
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

                    Spacer(modifier = Modifier.height(10.dp))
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
                            modifier = Modifier.testTag("copy_redirect_uri_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (copiedRedirect) "Copied" else "Copy", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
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
                            Icon(
                                imageVector = Icons.Outlined.Link,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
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
                        } else {
                            OutlinedButton(
                                onClick = { viewModel.saveClientId(clientIdInput) },
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("save_client_id_button"),
                            ) {
                                Text("Save ID", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Scopes upfront: ${SpotifyAuthManager.REQUIRED_SCOPES.joinToString(" · ")}",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.muted,
                    )
                }
            }

            // 2. Elo Database & JSON Backup (SAF) Card
            item(key = "elo_backup_card") {
                StudioCard {
                    Text(
                        text = "Elo Database & JSON Backup",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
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
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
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
                                exportLauncher.launch("spotify-ranker-backup-$stamp.json")
                            },
                            enabled = !state.isBusy,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("export_json_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Upload,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Export JSON", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                            enabled = !state.isBusy,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("import_json_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Download,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Import JSON", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 3. Developer Cache Mode Card
            item(key = "dev_cache_card") {
                StudioCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Developer Cache Mode",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Cache playlists locally with write-through updates so repeated audits & seeds use zero API calls.",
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
                        Text(
                            text = "${state.cacheSummary.playlistCount} playlists cached · ${state.cacheSummary.totalTracks} tracks · Updated ${formatTimestamp(state.cacheSummary.lastUpdatedMs)}",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { viewModel.clearCachedPlaylists() },
                            enabled = state.cacheSummary.playlistCount > 0,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("clear_cache_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteSweep,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Clear", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "Room snapshot_id Cache (Always Active)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Live runs check fields=name,snapshot_id (1 API call) and skip item pagination completely whenever a playlist hasn't changed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${state.snapshotSummary.snapshotCount} snapshots · ${state.snapshotSummary.totalTracks} tracks · Updated ${formatTimestamp(state.snapshotSummary.lastCachedAt)}",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { viewModel.clearSnapshotCache() },
                            enabled = state.snapshotSummary.snapshotCount > 0,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("clear_snapshots_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteSweep,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Clear", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 3B. Ranking, Ear-Fatigue & Tier Sync Tuning Card
            item(key = "phase3_tuning_card") {
                StudioCard {
                    Text(
                        text = "Ranking & Tier Sync Tuning",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Adjust how recent plays lift your sort order, how overplayed songs are shielded from ear-fatigue losses, and when tier moves are suggested.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "EFFECTIVE SCORE BOOSTS",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.sky,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioNumberField(
                            label = "Recent Play Boost",
                            value = p3RecentBoostInput,
                            onValueChange = { p3RecentBoostInput = it },
                            testTag = "input_p3_w1",
                            modifier = Modifier.weight(1f),
                        )
                        StudioNumberField(
                            label = "Rediscovery Boost",
                            value = p3RediscoveryInput,
                            onValueChange = { p3RediscoveryInput = it },
                            testTag = "input_p3_rediscovery",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Recent Play Boost lifts songs you're enjoying (caps at 6 plays, never penalizes). Rediscovery gently lifts favorites with 0 plays in the window.",
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.muted,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "EAR-FATIGUE PROTECTION",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.amber,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioNumberField(
                            label = "Loss Shield (%)",
                            value = p3LossShieldInput,
                            onValueChange = { p3LossShieldInput = it },
                            testTag = "input_p3_loss_shield",
                            modifier = Modifier.weight(1f),
                        )
                        StudioNumberField(
                            label = "After (plays)",
                            value = p3OverplayThresholdInput,
                            onValueChange = { p3OverplayThresholdInput = it },
                            testTag = "input_p3_overplay_threshold",
                            modifier = Modifier.weight(1f),
                        )
                        StudioNumberField(
                            label = "Window (days)",
                            value = p3WindowInput,
                            onValueChange = { p3WindowInput = it },
                            testTag = "input_p3_window",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Songs played more than this count in the window get dampened Elo losses (wins stay 100%) and rest in Quick Compare.",
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.muted,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "TIER CUTOFFS & ANTI–FLIP-FLOP BUFFER",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.emerald,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioNumberField(
                            label = "Tier 1 Cutoff",
                            value = p3T1Input,
                            onValueChange = { p3T1Input = it },
                            testTag = "input_p3_t1",
                            modifier = Modifier.weight(1f),
                        )
                        StudioNumberField(
                            label = "Tier 2 Cutoff",
                            value = p3T2Input,
                            onValueChange = { p3T2Input = it },
                            testTag = "input_p3_t2",
                            modifier = Modifier.weight(1f),
                        )
                        StudioNumberField(
                            label = "Tier 3 Cutoff",
                            value = p3T3Input,
                            onValueChange = { p3T3Input = it },
                            testTag = "input_p3_t3",
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioNumberField(
                            label = "Tier Change Buffer (±Elo)",
                            value = p3BufferInput,
                            onValueChange = { p3BufferInput = it },
                            testTag = "input_p3_hysteresis",
                            modifier = Modifier.weight(1.25f),
                        )
                        StudioNumberField(
                            label = "Min Comparisons",
                            value = p3MinMatchesInput,
                            onValueChange = { p3MinMatchesInput = it },
                            testTag = "input_p3_min_matches",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Extra Elo past a tier cutoff required before suggesting a promotion or demotion.",
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.muted,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                val fallback = state.settings.phase3Config
                                viewModel.savePhase3Config(
                                    Phase3TuningConfig(
                                        momentumWeightW1 = p3RecentBoostInput.toDoubleOrNull() ?: fallback.momentumWeightW1,
                                        overplayWeightW2 = 0.0,
                                        rediscoveryBoostWeight = p3RediscoveryInput.toDoubleOrNull() ?: fallback.rediscoveryBoostWeight,
                                        overplayLossShieldPct = p3LossShieldInput.toDoubleOrNull() ?: fallback.overplayLossShieldPct,
                                        overplayThresholdPlays = p3OverplayThresholdInput.toIntOrNull() ?: fallback.overplayThresholdPlays,
                                        recencyWindowDays = p3WindowInput.toIntOrNull() ?: fallback.recencyWindowDays,
                                        tier1Boundary = p3T1Input.toDoubleOrNull() ?: fallback.tier1Boundary,
                                        tier2Boundary = p3T2Input.toDoubleOrNull() ?: fallback.tier2Boundary,
                                        tier3Boundary = p3T3Input.toDoubleOrNull() ?: fallback.tier3Boundary,
                                        hysteresisBufferElo = p3BufferInput.toDoubleOrNull() ?: fallback.hysteresisBufferElo,
                                        minMatchesForTierMove = p3MinMatchesInput.toIntOrNull() ?: fallback.minMatchesForTierMove,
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
                                .testTag("save_phase3_tuning_button"),
                        ) {
                            Text("Save Tuning", style = MaterialTheme.typography.labelLarge)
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

            // 4. Tier & Cumulative Playlist IDs Card
            item(key = "playlist_ids_card") {
                StudioCard {
                    Text(
                        text = "Tier & Cumulative Playlist IDs",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Paste raw IDs, spotify:playlist: URIs, or full share links — query parameters are stripped automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    StudioIdTextField("Tier 1 (Required)", tier1Input, { tier1Input = it }, testTag = "input_tier1")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Tier 2 (Required)", tier2Input, { tier2Input = it }, testTag = "input_tier2")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Tier 3 (Required)", tier3Input, { tier3Input = it }, testTag = "input_tier3")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Tier 4 (Optional — leave blank to skip)", tier4Input, { tier4Input = it }, placeholder = "Optional", testTag = "input_tier4")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Cumulative 1–2 (Tier 1 ∪ Tier 2)", cum12Input, { cum12Input = it }, testTag = "input_cum12")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Cumulative 1–3 (Tier 1 ∪ Tier 2 ∪ Tier 3)", cum13Input, { cum13Input = it }, testTag = "input_cum13")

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
                            Text("Save Playlists", style = MaterialTheme.typography.labelLarge)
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
                            Text("Defaults", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // 5. Modifier Playlist IDs Card
            item(key = "modifier_ids_card") {
                StudioCard {
                    Text(
                        text = "Elo Modifier Playlist IDs",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "All matching modifiers stack additively during Elo seeding while protecting Tier 1 from non-Tier-1 modifiers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    StudioIdTextField("Promote? (+75 Elo)", modPromoteInput, { modPromoteInput = it }, testTag = "input_mod_promote")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("rank todo (+50 Elo · NOT in Tier 1)", modRankTodoInput, { modRankTodoInput = it }, testTag = "input_mod_rank_todo")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Historic Favorites (+40 Elo · NOT in Tier 1)", modHistoricInput, { modHistoricInput = it }, testTag = "input_mod_historic")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Songs to Listen to More (+40 Elo)", modListenMoreInput, { modListenMoreInput = it }, testTag = "input_mod_listen_more")
                    Spacer(modifier = Modifier.height(8.dp))
                    StudioIdTextField("Demote? (-75 Elo)", modDemoteInput, { modDemoteInput = it }, testTag = "input_mod_demote")

                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                viewModel.saveModifierConfig(
                                    ModifierPlaylistConfig(
                                        promoteId = modPromoteInput,
                                        rankTodoId = modRankTodoInput,
                                        historicFavoritesId = modHistoricInput,
                                        listenMoreId = modListenMoreInput,
                                        demoteId = modDemoteInput,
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
                                .testTag("save_modifiers_button"),
                        ) {
                            Text("Save Modifiers", style = MaterialTheme.typography.labelLarge)
                        }
                        OutlinedButton(
                            onClick = { viewModel.resetModifierDefaults() },
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("reset_modifiers_button"),
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Defaults", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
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
private fun StudioNumberField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    OutlinedTextField(
        value = value,
        onValueChange = { raw ->
            onValueChange(raw.filter { it.isDigit() || it == '.' })
        },
        label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
        textStyle = MonoTabularStyle.copy(
            fontSize = MaterialTheme.typography.bodySmall.fontSize,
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
        modifier = modifier.testTag(testTag),
    )
}
