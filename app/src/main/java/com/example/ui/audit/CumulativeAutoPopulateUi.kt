package com.example.ui.audit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.store.AppSettings
import com.example.domain.CumulativeAutoPopulateReport
import com.example.domain.CumulativeLocalActionType
import com.example.domain.CumulativeLocalFileAction
import com.example.domain.CumulativePlaylistSyncItem
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
fun ConfirmAutoPopulateCumulativeDialog(
    settings: AppSettings,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val clean = settings.playlistConfig.sanitized()
    val tierCount = settings.tierCount.coerceIn(2, 4)
    val needsCum13 = tierCount >= 3
    val createCum12 = clean.cumulative12Id.isBlank()
    val createCum13 = needsCum13 && clean.cumulative13Id.isBlank()
    val willCreateAny = createCum12 || createCum13

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.AutoFixHigh,
                contentDescription = null,
                tint = studio.sky,
            )
        },
        title = {
            Text(
                text = if (willCreateAny) {
                    "Create & Auto-Populate Cumulative?"
                } else {
                    "Auto-Populate Cumulative Playlists?"
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Your active Tier playlists will be used as the single source of truth:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = buildString {
                        append("• Cumulative 1–2: ")
                        if (createCum12) {
                            append("Will create a new playlist, save its ID to Settings, and populate it from Tiers 1–2.")
                        } else {
                            append("Will add missing Tier 1–2 tracks and remove tracks not in Tiers 1–2.")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (needsCum13) {
                    Text(
                        text = buildString {
                            append("• Cumulative 1–3: ")
                            if (createCum13) {
                                append("Will create a new playlist, save its ID to Settings, and populate it from Tiers 1–3.")
                            } else {
                                append("Will add missing Tier 1–3 tracks and remove tracks not in Tiers 1–3.")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Local files cannot be modified via Spotify's API — any standalone local files needing manual adds or removals will appear in the report afterward.",
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.amber,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.sky,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("confirm_auto_populate_cumulative_button"),
            ) {
                Text(
                    text = if (willCreateAny) "Create & Sync" else "Auto-Populate",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("cancel_auto_populate_cumulative_button"),
            ) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun CumulativeAutoPopulateReportCard(
    report: CumulativeAutoPopulateReport,
    copiedNotice: Boolean,
    onCopyReport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val localActions = report.allLocalFileActions
    val borderColor = when {
        report.hasErrors -> MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
        localActions.isNotEmpty() -> studio.amber.copy(alpha = 0.55f)
        else -> studio.emerald.copy(alpha = 0.55f)
    }
    val headerTint = when {
        report.hasErrors -> MaterialTheme.colorScheme.error
        localActions.isNotEmpty() -> studio.amber
        else -> studio.emerald
    }

    StudioCard(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = borderColor,
        contentPadding = 14.dp,
        modifier = Modifier.testTag("cumulative_auto_populate_report_card"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = when {
                        report.hasErrors -> Icons.Outlined.ErrorOutline
                        localActions.isNotEmpty() -> Icons.Rounded.WarningAmber
                        else -> Icons.Outlined.CheckCircle
                    },
                    contentDescription = "Cumulative auto-populate status",
                    tint = headerTint,
                    modifier = Modifier.size(20.dp),
                )
                Column {
                    Text(
                        text = if (report.usedMockData) {
                            "Cumulative Auto-Populate Report (Mock)"
                        } else {
                            "Cumulative Auto-Populate Report"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = headerTint,
                    )
                    Text(
                        text = buildString {
                            if (report.createdCount > 0) {
                                append("${report.createdCount} created & saved · ")
                            }
                            append("+${report.totalAdded} added · -${report.totalRemoved} removed")
                            if (localActions.isNotEmpty()) {
                                append(" · ${localActions.size} local manual")
                            }
                        },
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("dismiss_cumulative_report_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss cumulative report",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (item in report.items) {
                CumulativeSyncItemRow(item = item)
            }
        }

        if (localActions.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = studio.amber.copy(alpha = 0.25f))
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                shape = MaterialTheme.shapes.small,
                color = studio.amberContainer,
                border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cumulative_local_files_report_section"),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = "Manual local file actions",
                            tint = studio.amber,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Local Files Requiring Manual Action (${localActions.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = studio.amber,
                        )
                    }
                    Text(
                        text = "Spotify's API cannot add or remove local files. Update these directly in Spotify:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (action in localActions) {
                            LocalFileActionRow(action = action)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = onCopyReport,
            border = BorderStroke(1.dp, studio.borderStrong),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("copy_cumulative_report_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.ContentCopy,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (copiedNotice) {
                    "Copied Report to Clipboard"
                } else if (localActions.isNotEmpty()) {
                    "Copy Report & Local File List"
                } else {
                    "Copy Report"
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun CumulativeSyncItemRow(item: CumulativePlaylistSyncItem) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, studio.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (item.wasCreated) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = studio.emeraldContainer,
                        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "Created & Saved",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.emerald,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (!item.isSuccess) {
                Text(
                    text = item.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                val summaryLine = when {
                    item.alreadyInSync -> "Already in sync · ${item.targetTrackCount} tracks"
                    else -> buildString {
                        append("+${item.addedCount} added · -${item.removedCount} removed")
                        val localTotal = item.localFilesToAdd.size + item.localFilesToRemove.size
                        if (localTotal > 0) {
                            append(" · $localTotal local manual")
                        }
                    }
                }
                Text(
                    text = summaryLine,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = if (item.alreadyInSync) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.wasCreated && item.playlistId.isNotBlank()) {
                    Text(
                        text = "Saved ID to Settings: ${item.playlistId}",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.sky,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalFileActionRow(action: CumulativeLocalFileAction) {
    val studio = LocalStudioColors.current
    val isAdd = action.actionType == CumulativeLocalActionType.ADD_MANUALLY
    val badgeColor = if (isAdd) studio.emerald else studio.rose
    val badgeContainer = if (isAdd) studio.emeraldContainer else MaterialTheme.colorScheme.errorContainer

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = badgeContainer,
            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.5f)),
        ) {
            Text(
                text = if (isAdd) "ADD" else "REMOVE",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = badgeColor,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = action.track.name,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(action.track.artists.ifBlank { "Unknown Artist" })
                    append(" · ")
                    append(action.playlistLabel)
                    if (isAdd && !action.sourceTierLabel.isNullOrBlank()) {
                        append(" (from ${action.sourceTierLabel})")
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
