package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.LibrarySyncAddedTrack
import com.example.domain.LibrarySyncDiff
import com.example.domain.LibrarySyncTierChange
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

data class LibrarySyncUiState(
    val isChecking: Boolean = false,
    val progressLabel: String? = null,
    val pendingDiff: LibrarySyncDiff? = null,
    val selectedRemovalIds: Set<String> = emptySet(),
    val selectedCandidateRemovalKeys: Set<String> = emptySet(),
    val applyModifiersToNew: Boolean = true,
    val isApplying: Boolean = false,
    val errorMessage: String? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PostAuditLibrarySyncBanner(
    diff: LibrarySyncDiff,
    isDbFrozen: Boolean,
    isBusy: Boolean,
    onReviewClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    StudioCard(
        containerColor = studio.skyContainer,
        borderColor = studio.sky.copy(alpha = 0.45f),
        contentPadding = 14.dp,
        modifier = modifier.testTag("audit_library_sync_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Sync,
                contentDescription = "Library changes detected",
                tint = studio.sky,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "Rankings Library Changes Detected",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = studio.sky,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Your audited Tier playlists differ from your local Elo database. Review and sync using this audit's cached playlists (0 extra API calls) while preserving all existing Elo ratings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (diff.addedTracks.isNotEmpty()) {
                SyncDeltaChip(
                    label = "+${diff.addedTracks.size} new",
                    accentColor = studio.emerald,
                    containerColor = studio.emeraldContainer,
                )
            }
            if (diff.tierChangedTracks.isNotEmpty()) {
                SyncDeltaChip(
                    label = "~${diff.tierChangedTracks.size} tier moved",
                    accentColor = studio.sky,
                    containerColor = MaterialTheme.colorScheme.surface,
                )
            }
            if (diff.removedTracks.isNotEmpty()) {
                SyncDeltaChip(
                    label = "−${diff.removedTracks.size} removed",
                    accentColor = studio.rose,
                    containerColor = studio.roseContainer,
                )
            }
            if (diff.addedCandidateEntities.isNotEmpty()) {
                SyncDeltaChip(
                    label = "+${diff.addedCandidateEntities.size} candidates",
                    accentColor = studio.emerald,
                    containerColor = studio.emeraldContainer,
                )
            }
            if (diff.removableCandidateEntities.isNotEmpty()) {
                SyncDeltaChip(
                    label = "−${diff.removableCandidateEntities.size} candidates",
                    accentColor = studio.rose,
                    containerColor = studio.roseContainer,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Button(
            onClick = onReviewClick,
            enabled = !isBusy && !isDbFrozen,
            colors = ButtonDefaults.buttonColors(
                containerColor = studio.sky,
                contentColor = MaterialTheme.colorScheme.background,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("audit_review_library_sync_button"),
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.background,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Preparing diff…")
            } else {
                Icon(
                    imageVector = Icons.Outlined.Sync,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isDbFrozen) "Local DB Frozen in Settings" else "Review & Sync Rankings",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySyncReviewSheet(
    state: LibrarySyncUiState,
    isDbFrozen: Boolean,
    onToggleRemovalId: (String) -> Unit,
    onSelectAllRemovals: (Boolean) -> Unit,
    onToggleCandidateRemovalKey: (String) -> Unit = {},
    onSelectAllCandidateRemovals: (Boolean) -> Unit = {},
    onToggleApplyModifiers: (Boolean) -> Unit,
    onConfirmApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val diff = state.pendingDiff ?: return
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val removableIds = diff.removedTracks.map { it.trackId }.toSet()
    val selectedRemovalCount = if (diff.removalsBlockedReason == null) {
        state.selectedRemovalIds.count { it in removableIds }
    } else {
        0
    }
    val allRemovalsSelected = removableIds.isNotEmpty() && selectedRemovalCount == removableIds.size

    val removableCandidateKeys = diff.removableCandidateEntities.map { it.entityKey }.toSet()
    val selectedCandidateRemovalCount = if (diff.removalsBlockedReason == null) {
        state.selectedCandidateRemovalKeys.count { it in removableCandidateKeys }
    } else {
        0
    }
    val allCandidateRemovalsSelected = removableCandidateKeys.isNotEmpty() &&
        selectedCandidateRemovalCount == removableCandidateKeys.size

    val totalAddedCount = diff.addedTracks.size + diff.addedCandidateEntities.size
    val totalSelectedRemovalCount = selectedRemovalCount + selectedCandidateRemovalCount
    val totalActionCount = totalAddedCount +
        diff.tierChangedTracks.size +
        totalSelectedRemovalCount +
        diff.metadataUpdatedTracks.size +
        diff.updatedCandidateEntities.size
    val hasModifierDeltas = diff.addedTracks.any { it.modifierDelta != 0.0 }

    ModalBottomSheet(
        onDismissRequest = { if (!state.isApplying) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Review Library Sync",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (diff.isSinglePlaylistMode) {
                            "Single-Playlist sync · preserves all existing Elo & match history"
                        } else {
                            "Tier playlist sync · preserves all existing Elo & match history"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val sourceBadge = when {
                    diff.liveFetchedTierCount > 0 ->
                        "${diff.liveFetchedTierCount} tier${if (diff.liveFetchedTierCount == 1) "" else "s"} live" to studio.emerald
                    diff.snapshotHitTierCount > 0 ->
                        "Snapshot cached" to studio.sky
                    diff.usedCachedDataOnly ->
                        "Cached · 0 API" to studio.sky
                    else -> null
                }
                if (sourceBadge != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    SyncDeltaChip(
                        label = sourceBadge.first,
                        accentColor = sourceBadge.second,
                        containerColor = if (sourceBadge.second == studio.emerald) studio.emeraldContainer else studio.skyContainer,
                    )
                }
            }

            // 3-metric summary strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SyncMetricTile(
                    label = "Added",
                    value = "+$totalAddedCount",
                    accentColor = if (totalAddedCount > 0) studio.emerald else studio.muted,
                    modifier = Modifier.weight(1f),
                )
                SyncMetricTile(
                    label = "Tier Moved",
                    value = "~${diff.tierChangedTracks.size}",
                    accentColor = if (diff.tierChangedTracks.isNotEmpty()) studio.sky else studio.muted,
                    modifier = Modifier.weight(1f),
                )
                SyncMetricTile(
                    label = "Removed",
                    value = if (diff.removalsBlockedReason != null) "Paused" else "−$totalSelectedRemovalCount",
                    accentColor = when {
                        diff.removalsBlockedReason != null -> studio.amber
                        totalSelectedRemovalCount > 0 -> studio.rose
                        else -> studio.muted
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            if (isDbFrozen) {
                SyncWarningBanner(
                    title = "Local Room DB Frozen",
                    body = "Disable \"Freeze Local Room DB\" in Settings before applying Library Sync changes.",
                )
            }

            if (diff.protectedTierLabels.isNotEmpty()) {
                SyncWarningBanner(
                    title = "Staged Edits Protected",
                    body = "${diff.protectedTierLabels.joinToString(", ")} kept local because staged edits are pending. Commit or undo staged edits to refresh from Spotify.",
                )
            }

            if (!diff.removalsBlockedReason.isNullOrBlank()) {
                SyncWarningBanner(
                    title = "Partial Fetch Safety Guard",
                    body = diff.removalsBlockedReason,
                )
            }

            HorizontalDivider(color = studio.border)

            // Scrollable categorized diff list: weight(1f, fill = false) guarantees
            // the pinned header and bottom action buttons are always fully measured first.
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                if (diff.crossTierDuplicates.isNotEmpty()) {
                    item(key = "cross_tier_duplicates_note") {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = studio.surfaceElevated,
                            border = BorderStroke(1.dp, studio.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Highest tier wins on ${diff.crossTierDuplicates.size} cross-tier duplicate(s): ${diff.crossTierDuplicates.take(2).joinToString(", ")}${if (diff.crossTierDuplicates.size > 2) "…" else ""}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }
                }

                // 1. Removed tracks (most critical for confirmation)
                if (diff.removedTracks.isNotEmpty() && diff.removalsBlockedReason == null) {
                    item(key = "header_removed") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Removed from Tiers ($selectedRemovalCount/${diff.removedTracks.size})",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.rose,
                            )
                            TextButton(
                                onClick = { onSelectAllRemovals(!allRemovalsSelected) },
                                enabled = !state.isApplying,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("library_sync_toggle_all_removals"),
                            ) {
                                Text(
                                    text = if (allRemovalsSelected) "Keep All" else "Select All",
                                    color = studio.rose,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }

                    items(diff.removedTracks, key = { "rem_${it.trackId}" }) { track ->
                        val checked = track.trackId in state.selectedRemovalIds
                        RemovedTrackDiffRow(
                            track = track,
                            showTier = !diff.isSinglePlaylistMode,
                            checked = checked,
                            enabled = !state.isApplying,
                            onToggle = { onToggleRemovalId(track.trackId) },
                        )
                    }
                }

                // 1b. Candidate Albums & Artists below threshold (confirmation required before deleting)
                if (diff.removableCandidateEntities.isNotEmpty() && diff.removalsBlockedReason == null) {
                    item(key = "header_removed_candidates") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Candidates Below Threshold ($selectedCandidateRemovalCount/${diff.removableCandidateEntities.size})",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.rose,
                            )
                            TextButton(
                                onClick = { onSelectAllCandidateRemovals(!allCandidateRemovalsSelected) },
                                enabled = !state.isApplying,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("library_sync_toggle_all_candidate_removals"),
                            ) {
                                Text(
                                    text = if (allCandidateRemovalsSelected) "Keep All" else "Select All",
                                    color = studio.rose,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }

                    items(diff.removableCandidateEntities, key = { "rem_cand_${it.entityKey}" }) { candidate ->
                        val checked = candidate.entityKey in state.selectedCandidateRemovalKeys
                        RemovedCandidateDiffRow(
                            entity = candidate,
                            checked = checked,
                            enabled = !state.isApplying,
                            onToggle = { onToggleCandidateRemovalKey(candidate.entityKey) },
                        )
                    }
                }

                // 2. Added tracks
                if (diff.addedTracks.isNotEmpty()) {
                    item(key = "header_added") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "New Tracks to Add (${diff.addedTracks.size})",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.emerald,
                            )
                            if (hasModifierDeltas && !diff.isSinglePlaylistMode) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable(enabled = !state.isApplying) {
                                            onToggleApplyModifiers(!state.applyModifiersToNew)
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = state.applyModifiersToNew,
                                        onCheckedChange = { onToggleApplyModifiers(it) },
                                        enabled = !state.isApplying,
                                        colors = CheckboxDefaults.colors(checkedColor = studio.emerald),
                                        modifier = Modifier.testTag("library_sync_apply_modifiers_checkbox"),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Apply enabled Modifier Rules to new songs",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }

                    items(diff.addedTracks, key = { "add_${it.baseEntity.trackId}" }) { added ->
                        AddedTrackDiffRow(
                            item = added,
                            showTier = !diff.isSinglePlaylistMode,
                            applyModifiers = state.applyModifiersToNew,
                        )
                    }
                }

                // 2b. Newly qualifying Candidate Albums & Artists (added automatically on Apply)
                if (diff.addedCandidateEntities.isNotEmpty()) {
                    item(key = "header_added_candidates") {
                        Column(
                            modifier = Modifier.padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "New Candidate Albums & Artists (${diff.addedCandidateEntities.size})",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.emerald,
                            )
                            Text(
                                text = "Auto-added from your library thresholds · existing Favorites Elo preserved",
                                style = MaterialTheme.typography.labelSmall,
                                color = studio.muted,
                            )
                        }
                    }

                    items(diff.addedCandidateEntities, key = { "add_cand_${it.entityKey}" }) { candidate ->
                        AddedCandidateDiffRow(entity = candidate)
                    }
                }

                // 3. Tier-changed tracks
                if (diff.tierChangedTracks.isNotEmpty()) {
                    val clampedCount = diff.tierChangedTracks.count { it.eloAdjusted }
                    val keptCount = diff.tierChangedTracks.size - clampedCount
                    val movedSubtitle = when {
                        clampedCount == 0 -> "Elo preserved"
                        keptCount == 0 -> "Elo clamped to boundary"
                        else -> "$clampedCount Elo clamped · $keptCount preserved"
                    }
                    item(key = "header_moved") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Tier Moved in Spotify (${diff.tierChangedTracks.size})",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.sky,
                            )
                            Text(
                                text = movedSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (clampedCount > 0) studio.sky else studio.muted,
                            )
                        }
                    }

                    items(diff.tierChangedTracks, key = { "mov_${it.existing.trackId}" }) { change ->
                        TierChangedDiffRow(change = change)
                    }
                }

                // 4. Silent metadata note
                val metadataCount = diff.metadataUpdatedTracks.size + diff.updatedCandidateEntities.size
                if (metadataCount > 0) {
                    item(key = "metadata_note") {
                        Text(
                            text = "Also refreshes metadata/counts on $metadataCount unchanged item(s) without altering Elo.",
                            style = MaterialTheme.typography.bodySmall,
                            color = studio.muted,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            if (!state.errorMessage.isNullOrBlank()) {
                Text(
                    text = state.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.rose,
                )
            }

            HorizontalDivider(color = studio.border)

            // Action footer
            val actionParts = buildList {
                if (totalAddedCount > 0) add("+$totalAddedCount")
                if (diff.tierChangedTracks.isNotEmpty()) add("~${diff.tierChangedTracks.size}")
                if (totalSelectedRemovalCount > 0) add("−$totalSelectedRemovalCount")
            }
            val metadataRefreshTotal = diff.metadataUpdatedTracks.size + diff.updatedCandidateEntities.size
            val confirmLabel = when {
                totalActionCount == 0 -> "No Changes Selected"
                actionParts.isEmpty() -> "Refresh Metadata ($metadataRefreshTotal)"
                else -> "Apply Sync (${actionParts.joinToString(", ")})"
            }
            val isPureRemoval = totalSelectedRemovalCount > 0 &&
                totalAddedCount == 0 &&
                diff.tierChangedTracks.isEmpty()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !state.isApplying,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(0.34f)
                        .height(48.dp)
                        .testTag("library_sync_cancel_button"),
                ) {
                    Text("Cancel", maxLines = 1)
                }

                Button(
                    onClick = onConfirmApply,
                    enabled = !state.isApplying && !isDbFrozen && totalActionCount > 0,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isPureRemoval) studio.rose else studio.emerald,
                        contentColor = MaterialTheme.colorScheme.background,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(0.66f)
                        .height(48.dp)
                        .testTag("library_sync_confirm_button"),
                ) {
                    if (state.isApplying) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                            color = MaterialTheme.colorScheme.background,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Applying…")
                    } else {
                        Text(
                            text = confirmLabel,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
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
private fun SyncMetricTile(
    label: String,
    value: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.titleMedium.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = accentColor,
                maxLines = 1,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SyncDeltaChip(
    label: String,
    accentColor: Color,
    containerColor: Color,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = containerColor,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.4f)),
    ) {
        Text(
            text = label,
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                fontWeight = FontWeight.SemiBold,
            ),
            color = accentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun SyncWarningBanner(
    title: String,
    body: String,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.amberContainer,
        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = title,
                tint = studio.amber,
                modifier = Modifier.size(18.dp),
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = studio.amber,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun RemovedTrackDiffRow(
    track: TrackEloEntity,
    showTier: Boolean,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isWellRanked = track.currentTier == 1 || track.matchCount >= 5
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (checked) studio.roseContainer.copy(alpha = 0.45f) else studio.surfaceElevated,
        border = BorderStroke(
            width = 1.dp,
            color = if (checked) studio.rose.copy(alpha = 0.45f) else studio.border,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                enabled = enabled,
                colors = CheckboxDefaults.colors(checkedColor = studio.rose),
                modifier = Modifier.testTag("library_sync_remove_check_${track.trackId}"),
            )
            AlbumArtworkThumbnail(
                imageUrl = track.albumArtUrl,
                contentDescription = "${track.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val matchWord = if (track.matchCount == 1) "match" else "matches"
                val metaText = buildString {
                    if (showTier) append("T${track.currentTier} · ")
                    append("Elo ${formatElo(track.elo)} · ${track.matchCount} $matchWord")
                }
                Text(
                    text = metaText,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = if (isWellRanked) studio.amber else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AddedTrackDiffRow(
    item: LibrarySyncAddedTrack,
    showTier: Boolean,
    applyModifiers: Boolean,
) {
    val studio = LocalStudioColors.current
    val resolved = item.resolveEntity(applyModifiers)
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = resolved.albumArtUrl,
                contentDescription = "${resolved.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = resolved.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = resolved.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (applyModifiers && item.matchedModifierNames.isNotEmpty()) {
                    Text(
                        text = "${item.matchedModifierNames.joinToString(", ")} (${formatSignedDelta(item.modifierDelta)})",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.emerald,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                if (showTier) {
                    Text(
                        text = "Tier ${resolved.currentTier}",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = studio.emerald,
                    )
                }
                Text(
                    text = formatElo(resolved.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun TierChangedDiffRow(
    change: LibrarySyncTierChange,
) {
    val studio = LocalStudioColors.current
    val eloAccent = when {
        !change.eloAdjusted -> MaterialTheme.colorScheme.onSurfaceVariant
        change.isPromotion -> studio.emerald
        else -> studio.amber
    }
    val tierAccent = when {
        !change.eloAdjusted -> studio.sky
        change.isPromotion -> studio.emerald
        else -> studio.amber
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, tierAccent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = change.updated.albumArtUrl,
                contentDescription = "${change.updated.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = change.updated.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = change.updated.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (change.migratedFromTrackId != null) {
                    Text(
                        text = if (change.eloAdjusted) {
                            "Matched alternate Spotify version"
                        } else {
                            "Matched alternate Spotify version · Elo preserved"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.sky,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "T${change.oldTier} → T${change.newTier}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = tierAccent,
                )
                Text(
                    text = if (change.eloAdjusted) {
                        "Elo ${formatElo(change.existing.elo)} → ${formatElo(change.updated.elo)}"
                    } else {
                        "Elo ${formatElo(change.existing.elo)}"
                    },
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = if (change.eloAdjusted) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = eloAccent,
                )
                if (change.rdBumped) {
                    Text(
                        text = "RD ${change.existing.ratingDeviation.toInt()} → ${change.updated.ratingDeviation.toInt()}",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemovedCandidateDiffRow(
    entity: FavoriteEntityElo,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val isRanked = entity.matchCount > 0
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (checked) studio.roseContainer.copy(alpha = 0.45f) else studio.surfaceElevated,
        border = BorderStroke(
            width = 1.dp,
            color = if (checked) studio.rose.copy(alpha = 0.45f) else studio.border,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                enabled = enabled,
                colors = CheckboxDefaults.colors(checkedColor = studio.rose),
                modifier = Modifier.testTag("library_sync_remove_cand_check_${entity.entityKey}"),
            )
            AlbumArtworkThumbnail(
                imageUrl = entity.artworkUrl,
                contentDescription = "${entity.displayName} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entity.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = if (isAlbum && entity.subtitle.isNotBlank()) {
                    "Album · ${entity.subtitle}"
                } else {
                    "${entity.type.singularLabel} Candidate"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val songWord = if (entity.rankedSongCount == 1) "song" else "songs"
                val matchWord = if (entity.matchCount == 1) "match" else "matches"
                Text(
                    text = "${entity.rankedSongCount} $songWord left · Elo ${formatElo(entity.elo)} · ${entity.matchCount} $matchWord",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = if (isRanked) studio.amber else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AddedCandidateDiffRow(
    entity: FavoriteEntityElo,
) {
    val studio = LocalStudioColors.current
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = entity.artworkUrl,
                contentDescription = "${entity.displayName} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entity.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val songWord = if (entity.rankedSongCount == 1) "song" else "songs"
                val subtitle = if (isAlbum && entity.subtitle.isNotBlank()) {
                    "${entity.subtitle} · ${entity.rankedSongCount} $songWord"
                } else {
                    "${entity.rankedSongCount} $songWord in library"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = entity.type.singularLabel,
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = studio.emerald,
                )
                Text(
                    text = formatElo(entity.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
