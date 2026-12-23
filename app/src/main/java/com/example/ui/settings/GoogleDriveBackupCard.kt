package com.example.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.drive.DriveBackupFile
import com.example.data.store.DriveBackupConfig
import com.example.domain.DriveBackupEngine
import com.example.domain.StagedDriveBackup
import com.example.ui.components.StudioCard
import com.example.ui.components.formatTimestamp
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
fun GoogleDriveBackupCard(
    config: DriveBackupConfig,
    driveState: DriveBackupUiState,
    isMockMode: Boolean,
    recentSavedSection: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onBackupNow: () -> Unit,
    onOpenRestorePicker: () -> Unit,
    onSavePreferences: (autoBackup: Boolean, warnOnCellular: Boolean, largePromptMb: Int) -> Unit,
) {
    val studio = LocalStudioColors.current
    var autoEnabled by remember { mutableStateOf(config.autoBackupEnabled) }
    var warnCellular by remember { mutableStateOf(config.warnOnCellular) }
    var largeMbInput by remember { mutableStateOf(config.largeFilePromptMb.toString()) }

    LaunchedEffect(config.autoBackupEnabled, config.warnOnCellular, config.largeFilePromptMb) {
        autoEnabled = config.autoBackupEnabled
        warnCellular = config.warnOnCellular
        largeMbInput = config.largeFilePromptMb.toString()
    }

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = if (config.isConnected) Icons.Outlined.CloudDone else Icons.Outlined.CloudOff,
                    contentDescription = "Google Drive backup status",
                    tint = if (config.isConnected) studio.sky else studio.muted,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "Google Drive Cloud Backups",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (driveState.isWorking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = studio.sky,
                )
            } else {
                Surface(
                    color = if (config.isConnected) studio.emeraldContainer else studio.surfaceElevated,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = if (config.isConnected) "Connected" else "Off",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (config.isConnected) studio.emerald else studio.muted,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Stores JSON backups in your visible Google Drive/${DriveBackupConfig.BACKUP_FOLDER_NAME} folder. Keeps all backups for 30 days, then only the 1st backup of each older month.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!config.isConnected) {
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onConnect,
                enabled = !driveState.isWorking,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.sky,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("connect_drive_button"),
            ) {
                Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isMockMode) "Connect Mock Google Drive" else "Connect Google Drive",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        } else {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = studio.surfaceElevated,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = config.connectedEmail ?: "Google Drive Authorized",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val lastBackupLine = if (config.lastBackupAtMs != null) {
                        val sizePart = config.lastBackupSizeBytes?.let {
                            " · ${DriveBackupEngine.formatFileSize(it)}"
                        }.orEmpty()
                        "Last backup: ${formatTimestamp(config.lastBackupAtMs)}$sizePart"
                    } else {
                        "No cloud backup uploaded yet"
                    }
                    Text(
                        text = lastBackupLine,
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!config.lastAutoBackupNote.isNullOrBlank()) {
                        Text(
                            text = config.lastAutoBackupNote,
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.sky,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onBackupNow,
                    enabled = !driveState.isWorking,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.sky,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("drive_backup_now_button"),
                ) {
                    Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Back Up Now", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = onOpenRestorePicker,
                    enabled = !driveState.isWorking && !driveState.isListingFiles,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("drive_restore_button"),
                ) {
                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Restore", style = MaterialTheme.typography.labelMedium)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = studio.border)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Backup Daily on App Open",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Runs once per day on launch only if your rankings or history changed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoEnabled,
                    onCheckedChange = { next ->
                        autoEnabled = next
                        onSavePreferences(
                            next,
                            warnCellular,
                            largeMbInput.toIntOrNull() ?: config.largeFilePromptMb,
                        )
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = studio.sky,
                    ),
                    modifier = Modifier.testTag("drive_auto_backup_switch"),
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Warn When Not on Wi-Fi",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Asks before uploading over cellular or metered data.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = warnCellular,
                    onCheckedChange = { next ->
                        warnCellular = next
                        onSavePreferences(
                            autoEnabled,
                            next,
                            largeMbInput.toIntOrNull() ?: config.largeFilePromptMb,
                        )
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = studio.sky,
                    ),
                    modifier = Modifier.testTag("drive_warn_cellular_switch"),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Large Backup Prompt Threshold (MB)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Ask before uploading if the serialized JSON backup reaches or exceeds this size (1–50 MB).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = largeMbInput,
                onValueChange = { raw -> largeMbInput = raw.filter { it.isDigit() } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = studio.borderStrong,
                    focusedBorderColor = studio.sky,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                ),
                textStyle = MonoTabularStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_drive_large_mb"),
            )

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        onSavePreferences(
                            autoEnabled,
                            warnCellular,
                            largeMbInput.toIntOrNull() ?: config.largeFilePromptMb,
                        )
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (recentSavedSection == "drive_backup") studio.emerald else studio.sky,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("save_drive_rules_button"),
                ) {
                    if (recentSavedSection == "drive_backup") {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Saved Cloud Rules", style = MaterialTheme.typography.labelLarge)
                    } else {
                        Text("Save Cloud Rules", style = MaterialTheme.typography.labelLarge)
                    }
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    enabled = !driveState.isWorking,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("disconnect_drive_button"),
                ) {
                    Text("Disconnect", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
fun DriveBackupGuardrailDialog(
    staged: StagedDriveBackup,
    onBackupAnyway: () -> Unit,
    onSkipOrWait: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sizeText = DriveBackupEngine.formatFileSize(staged.sizeBytes)
    val title = when {
        staged.triggersNonWifiPrompt && staged.triggersLargeFilePrompt -> "Large Backup on Cellular?"
        staged.triggersNonWifiPrompt -> "Not Connected to Wi-Fi"
        else -> "Large Cloud Backup Ready"
    }
    val body = buildString {
        if (staged.triggersNonWifiPrompt) {
            append("You're currently on cellular or metered data. ")
        }
        if (staged.triggersLargeFilePrompt) {
            append("This backup ($sizeText) is at or above your ${staged.largeFilePromptMb} MB prompt threshold. ")
        } else {
            append("Estimated backup size is $sizeText ")
        }
        append("(${staged.trackCount} tracks, ${staged.playEventCount} play events). ")
        append("Would you like to upload it to Google Drive now?")
    }

    AlertDialog(
        onDismissRequest = onSkipOrWait,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = "Backup confirmation",
                tint = studio.amber,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            Button(
                onClick = onBackupAnyway,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.sky,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("confirm_drive_guardrail_button"),
            ) {
                Text("Back Up Anyway")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onSkipOrWait,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("dismiss_drive_guardrail_button"),
            ) {
                Text(if (staged.triggersNonWifiPrompt) "Wait for Wi-Fi" else "Skip Today")
            }
        },
    )
}

@Composable
fun DriveRestorePickerDialog(
    isLoading: Boolean,
    files: List<DriveBackupFile>,
    onRefresh: () -> Unit,
    onSelectFile: (DriveBackupFile) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Restore from Google Drive",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.testTag("drive_restore_refresh_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh Drive backup list",
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Folder: ${DriveBackupConfig.BACKUP_FOLDER_NAME}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(10.dp))
                when {
                    isLoading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(vertical = 16.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = studio.sky,
                            )
                            Text(
                                text = "Loading cloud backups…",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    files.isEmpty() -> {
                        Text(
                            text = "No JSON backups found in ${DriveBackupConfig.BACKUP_FOLDER_NAME} yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(items = files, key = { it.id }) { file ->
                                Surface(
                                    color = studio.surfaceElevated,
                                    shape = MaterialTheme.shapes.medium,
                                    border = BorderStroke(1.dp, studio.border),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clickable { onSelectFile(file) }
                                        .testTag("drive_backup_item_${file.id}"),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = formatTimestamp(file.createdTimeMs),
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "${DriveBackupEngine.formatFileSize(file.sizeBytes)} · ${file.name}",
                                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (file.isMonthlyArchive) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Surface(
                                                color = studio.skyContainer,
                                                shape = MaterialTheme.shapes.small,
                                            ) {
                                                Text(
                                                    text = "Monthly",
                                                    style = MonoTabularStyle.copy(
                                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                        fontWeight = FontWeight.SemiBold,
                                                    ),
                                                    color = studio.sky,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp),
            ) {
                Text("Close")
            }
        },
    )
}
