package com.example.ui.audit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.DuplicateTrackDiscrepancy
import com.example.domain.ExtraTrackDiscrepancy
import com.example.domain.MissingTrackDiscrepancy
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateGroup
import com.example.domain.VersionDuplicateOccurrence
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatDurationMs
import com.example.ui.components.openSpotifyExternalUrl
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
fun MissingDiscrepancyCard(
    item: MissingTrackDiscrepancy,
    busyActionKey: String?,
    onAdd: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val isBusy = busyActionKey == item.id
    val anyBusy = busyActionKey != null
    val isLocal = item.track.isLocal

    StudioCard(contentPadding = 12.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = item.track.albumImageUrl,
                contentDescription = "${item.track.name} artwork",
                size = 42.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.track.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.track.artists,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Missing from ${item.targetLabel} · In ${item.sourceTiers.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.amber,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!item.track.spotifyUrl.isNullOrBlank()) {
                IconButton(
                    onClick = { openSpotifyExternalUrl(context, item.track.spotifyUrl) },
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = "Open ${item.track.name} in Spotify",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isLocal) Arrangement.SpaceBetween else Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLocal) {
                Text(
                    text = "Local file · add manually in Spotify",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
            }
            Button(
                onClick = onAdd,
                enabled = !isLocal && !anyBusy,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("fix_add_${item.id}"),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Add to ${item.targetLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtraDiscrepancyCard(
    item: ExtraTrackDiscrepancy,
    busyActionKey: String?,
    onAddToTier: (TierOption) -> Unit,
    onMoveToTier: (TierOption) -> Unit,
    onRemove: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val anyBusy = busyActionKey != null
    val targetTier = item.defaultTargetTier
    val isInLowerTier = item.existingOtherTiers.isNotEmpty()
    val isRemoving = busyActionKey == "${item.id}:remove"
    val isPrimaryBusy = targetTier != null && (
        busyActionKey == "${item.id}:add:${targetTier.key}" ||
            busyActionKey == "${item.id}:move:${targetTier.key}"
        )

    val targetTierLabel = targetTier?.label ?: "Tier"

    StudioCard(contentPadding = 12.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = item.track.albumImageUrl,
                contentDescription = "${item.track.name} artwork",
                size = 42.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.track.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.track.artists,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (isInLowerTier) {
                        val lowerLabels = item.existingOtherTiers.joinToString(", ") { it.label }
                        "In ${item.cumulativeLabel} · Currently in $lowerLabels"
                    } else {
                        "Extra in ${item.cumulativeLabel} · Not in any source tier"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.rose,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!item.track.spotifyUrl.isNullOrBlank()) {
                IconButton(onClick = { openSpotifyExternalUrl(context, item.track.spotifyUrl) }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = "Open ${item.track.name} in Spotify",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (targetTier != null) {
                Button(
                    onClick = {
                        if (isInLowerTier) {
                            onMoveToTier(targetTier)
                        } else {
                            onAddToTier(targetTier)
                        }
                    },
                    enabled = !item.track.isLocal && !anyBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emeraldContainer,
                        contentColor = studio.emerald,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.testTag(
                        if (isInLowerTier) {
                            "fix_extra_move_${item.id}_${targetTier.key}"
                        } else {
                            "fix_extra_add_${item.id}_${targetTier.key}"
                        },
                    ),
                ) {
                    if (isPrimaryBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = studio.emerald,
                        )
                    } else {
                        Icon(
                            imageVector = if (isInLowerTier) Icons.Rounded.DriveFileMove else Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (isInLowerTier) {
                                "Move to $targetTierLabel"
                            } else {
                                "Add to $targetTierLabel"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onRemove,
                enabled = !anyBusy,
                border = BorderStroke(1.dp, studio.rose.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.rose),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.testTag("fix_extra_remove_${item.id}"),
            ) {
                if (isRemoving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = studio.rose,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Remove from ${item.cumulativeLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DuplicateDiscrepancyCard(
    item: DuplicateTrackDiscrepancy,
    busyActionKey: String?,
    onRemoveFromTier: (TierOption) -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val anyBusy = busyActionKey != null

    StudioCard(contentPadding = 12.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = item.track.albumImageUrl,
                contentDescription = "${item.track.name} artwork",
                size = 42.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.track.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.track.artists,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Exact duplicate across ${item.tiers.size} tiers · ${item.tiers.joinToString(" · ") { it.label }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.sky,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!item.track.spotifyUrl.isNullOrBlank()) {
                IconButton(onClick = { openSpotifyExternalUrl(context, item.track.spotifyUrl) }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = "Open ${item.track.name} in Spotify",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (tier in item.tiers) {
                val isBusy = busyActionKey == "${item.id}:remove:${tier.key}"
                OutlinedButton(
                    onClick = { onRemoveFromTier(tier) },
                    enabled = !anyBusy,
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.45f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("fix_dup_remove_${item.id}_${tier.key}"),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = studio.sky,
                        )
                    } else {
                        Text(
                            text = "Remove from ${tier.label}",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun VersionDuplicateGroupCard(
    group: VersionDuplicateGroup,
    busyActionKey: String?,
    onRemoveOccurrence: (VersionDuplicateOccurrence) -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val anyBusy = busyActionKey != null

    StudioCard(contentPadding = 12.dp) {
        Text(
            text = group.primaryTitle,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "${group.primaryArtist} · ${group.reasonLabel}",
            style = MaterialTheme.typography.bodySmall,
            color = studio.violet,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(8.dp))

        group.occurrences.forEachIndexed { idx, occ ->
            if (idx > 0) {
                HorizontalDivider(
                    color = studio.border,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            val isBusy = busyActionKey == "${group.id}:remove:${occ.occurrenceId}"
            val sourceLabel = if (occ.track.isLocal) {
                "Local file"
            } else {
                occ.track.albumName.ifBlank { "Spotify track" }
            }
            val durationLabel = formatDurationMs(occ.track.durationMs)

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = occ.track.albumImageUrl,
                    contentDescription = "${occ.track.name} artwork",
                    size = 36.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = occ.tier.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$sourceLabel · $durationLabel",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.bodySmall.fontSize,
                            lineHeight = MaterialTheme.typography.bodySmall.lineHeight,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!occ.track.spotifyUrl.isNullOrBlank()) {
                    IconButton(onClick = { openSpotifyExternalUrl(context, occ.track.spotifyUrl) }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = "Open ${occ.track.name} in Spotify",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                OutlinedButton(
                    onClick = { onRemoveOccurrence(occ) },
                    enabled = !anyBusy,
                    border = BorderStroke(1.dp, studio.violet.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.violet),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("fix_ver_remove_${occ.occurrenceId}"),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = studio.violet,
                        )
                    } else {
                        Text("Remove", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
