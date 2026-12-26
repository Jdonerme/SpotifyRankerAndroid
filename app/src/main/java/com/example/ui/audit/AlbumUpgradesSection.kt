package com.example.ui.audit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.SingleToAlbumMatchBasis
import com.example.domain.AlbumUpgradeGroup
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatDurationMs
import com.example.ui.components.formatTimestamp
import com.example.ui.components.openSpotifyExternalUrl
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

/**
 * Modular LazyColumn section for Single-to-Album Upgrades inside the Audit screen.
 * Groups discovered single-version tracks by their target studio album so users can review
 * and stage swaps in bulk while preserving Elo, RD, play history, and comparison logs.
 */
fun LazyListScope.albumUpgradesSection(
    upgradeState: AlbumUpgradeUiState,
    groups: List<AlbumUpgradeGroup>,
    stagedSingleTrackIds: Set<String>,
    isBusy: Boolean,
    isMockMode: Boolean,
    searchQuery: String,
    onScanIncremental: () -> Unit,
    onForceRescanAll: () -> Unit,
    onCancelScan: () -> Unit,
    onToggleShowDismissed: () -> Unit,
    onStageSwap: (SingleToAlbumCandidate) -> Unit,
    onStageAlbum: (AlbumUpgradeGroup) -> Unit,
    onStageAll: () -> Unit,
    onSetDismissed: (singleTrackId: String, dismissed: Boolean) -> Unit,
) {
    item(key = "album_upgrades_header_card") {
        AlbumUpgradesControlCard(
            upgradeState = upgradeState,
            stagedSingleTrackIds = stagedSingleTrackIds,
            isBusy = isBusy,
            isMockMode = isMockMode,
            onScanIncremental = onScanIncremental,
            onForceRescanAll = onForceRescanAll,
            onCancelScan = onCancelScan,
            onToggleShowDismissed = onToggleShowDismissed,
            onStageAll = onStageAll,
        )
    }

    if (groups.isEmpty() && !upgradeState.isScanning) {
        val stagedMatchingCount = upgradeState.stagedMatchingSingleCount(stagedSingleTrackIds)
        item(key = "album_upgrades_empty") {
            StudioCard(contentPadding = 18.dp) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = if (upgradeState.lastScanAtMs != null || stagedMatchingCount > 0) {
                            Icons.Outlined.CheckCircle
                        } else {
                            Icons.Outlined.Album
                        },
                        contentDescription = null,
                        tint = LocalStudioColors.current.emerald,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = when {
                            searchQuery.isNotBlank() -> "No album upgrades match \"$searchQuery\""
                            upgradeState.showDismissed -> "No Dismissed Album Upgrades"
                            stagedMatchingCount > 0 -> "All Pending Upgrades Staged"
                            upgradeState.lastScanAtMs != null -> "No Pending Album Upgrades"
                            else -> "Find Missing Studio Albums"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = when {
                            searchQuery.isNotBlank() -> "Clear the search filter to see all album upgrade groups."
                            upgradeState.showDismissed ->
                                "Dismissed single-to-album upgrades stay cached here so future scans skip them and you can still swap them later."
                            stagedMatchingCount > 0 ->
                                "$stagedMatchingCount upgrade(s) are queued in Staged Commits — commit to apply them, or undo/clear staged edits to bring them back here."
                            upgradeState.dismissedCount > 0 ->
                                "${upgradeState.dismissedCount} dismissed upgrade(s) are cached under Dismissed — tap Dismissed above anytime to swap or restore them."
                            upgradeState.lastScanAtMs != null ->
                                "Every checked single is already on its studio album or has no verified LP match yet."
                            else ->
                                "Scan saved singles on-demand to group them into their parent studio albums (like Revelation) and optionally stage swaps to album tracks without losing Elo or play history."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    } else {
        items(groups, key = { "alb_grp:${it.canonicalKey}" }) { group ->
            AlbumUpgradeGroupCard(
                group = group,
                stagedSingleTrackIds = stagedSingleTrackIds,
                isBusy = isBusy,
                onStageSwap = onStageSwap,
                onStageAlbum = { onStageAlbum(group) },
                onSetDismissed = onSetDismissed,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlbumUpgradesControlCard(
    upgradeState: AlbumUpgradeUiState,
    stagedSingleTrackIds: Set<String>,
    isBusy: Boolean,
    isMockMode: Boolean,
    onScanIncremental: () -> Unit,
    onForceRescanAll: () -> Unit,
    onCancelScan: () -> Unit,
    onToggleShowDismissed: () -> Unit,
    onStageAll: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    var showDiagnostics by remember { mutableStateOf(false) }
    var copiedDiagnostics by remember { mutableStateOf(false) }
    val unstagedActiveCount = upgradeState.candidates
        .asSequence()
        .filterNot { it.isDismissed || it.singleTrack.id in stagedSingleTrackIds }
        .map { it.singleTrack.id }
        .distinct()
        .count()

    StudioCard(contentPadding = 16.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Outlined.Album,
                contentDescription = null,
                tint = studio.violet,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Single-to-Album Upgrades",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (isMockMode) {
                        "Mock Mode · 0 Spotify API calls"
                    } else {
                        "DB-cached · skips checked singles · Elo kept on swap"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (upgradeState.lastScanAtMs != null || upgradeState.checkedCount > 0) {
            val stagedMatchingCount = upgradeState.stagedMatchingSingleCount(stagedSingleTrackIds)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = buildString {
                    if (upgradeState.lastScanAtMs != null) {
                        append("Last scan ${formatTimestamp(upgradeState.lastScanAtMs)} · ")
                    }
                    append("$unstagedActiveCount pending")
                    if (stagedMatchingCount > 0) {
                        append(" · $stagedMatchingCount staged")
                    }
                    append(" · ${upgradeState.checkedCount} cached in DB")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (upgradeState.isScanning) {
            val prog = upgradeState.progress
            Spacer(modifier = Modifier.height(12.dp))
            val fraction = if (prog.totalSingles > 0) {
                (prog.scannedSingles.toFloat() / prog.totalSingles.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    color = studio.violet,
                    trackColor = studio.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(
                    color = studio.violet,
                    trackColor = studio.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = prog.phaseLabel.ifBlank { "Scanning singles…" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!prog.rateLimitNote.isNullOrBlank()) {
                        Text(
                            text = prog.rateLimitNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.amber,
                        )
                    } else if (prog.apiCallsMade > 0) {
                        Text(
                            text = "${prog.foundCount} matched · ${prog.apiCallsMade} API call(s)",
                            style = MonoTabularStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(
                    onClick = onCancelScan,
                    modifier = Modifier.testTag("cancel_album_upgrade_scan_button"),
                ) {
                    Text("Pause", color = studio.amber)
                }
            }
        } else {
            Spacer(modifier = Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onScanIncremental,
                    enabled = !isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.violet,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("find_album_versions_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (upgradeState.lastScanAtMs != null || upgradeState.checkedCount > 0) {
                            "Scan New Singles"
                        } else {
                            "Find Album Versions"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                if (upgradeState.lastScanAtMs != null || upgradeState.checkedCount > 0) {
                    OutlinedButton(
                        onClick = onForceRescanAll,
                        enabled = !isBusy,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("rescan_all_album_versions_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Re-check Unmatched", style = MaterialTheme.typography.labelMedium)
                    }
                }

                if (unstagedActiveCount > 0) {
                    OutlinedButton(
                        onClick = onStageAll,
                        enabled = !isBusy,
                        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stage_all_album_upgrades_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SwapHoriz,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Stage All ($unstagedActiveCount)", style = MaterialTheme.typography.labelMedium)
                    }
                }

                if (upgradeState.dismissedCount > 0 || upgradeState.showDismissed) {
                    OutlinedButton(
                        onClick = onToggleShowDismissed,
                        border = BorderStroke(
                            1.dp,
                            if (upgradeState.showDismissed) studio.violet else studio.border,
                        ),
                        colors = if (upgradeState.showDismissed) {
                            ButtonDefaults.outlinedButtonColors(contentColor = studio.violet)
                        } else {
                            ButtonDefaults.outlinedButtonColors()
                        },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("toggle_dismissed_album_upgrades_button"),
                    ) {
                        Icon(
                            imageVector = if (upgradeState.showDismissed) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (upgradeState.showDismissed) {
                                "Active ($unstagedActiveCount)"
                            } else {
                                "Dismissed (${upgradeState.dismissedCount})"
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                if (upgradeState.diagnostics.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            showDiagnostics = !showDiagnostics
                            copiedDiagnostics = false
                        },
                        border = BorderStroke(1.dp, studio.border),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("toggle_album_scan_diagnostics_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BugReport,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Scan Log (${upgradeState.diagnostics.size})",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Icon(
                            imageVector = if (showDiagnostics) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        if (showDiagnostics && upgradeState.diagnostics.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = studio.border)
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Scan Diagnostics",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText(
                                "Album Upgrade Scan Log",
                                upgradeState.diagnostics.joinToString("\n"),
                            ),
                        )
                        copiedDiagnostics = true
                    },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("copy_album_scan_diagnostics_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (copiedDiagnostics) "Copied" else "Copy Log",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .background(studio.surfaceElevated, RoundedCornerShape(10.dp))
                    .border(1.dp, studio.border, RoundedCornerShape(10.dp))
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("album_scan_diagnostics_box"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                upgradeState.diagnostics.forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AlbumUpgradeGroupCard(
    group: AlbumUpgradeGroup,
    stagedSingleTrackIds: Set<String>,
    isBusy: Boolean,
    onStageSwap: (SingleToAlbumCandidate) -> Unit,
    onStageAlbum: () -> Unit,
    onSetDismissed: (singleTrackId: String, dismissed: Boolean) -> Unit,
) {
    val studio = LocalStudioColors.current
    val unstagedActiveCount = group.activeCandidates
        .asSequence()
        .filterNot { it.singleTrack.id in stagedSingleTrackIds }
        .map { it.singleTrack.id }
        .distinct()
        .count()

    StudioCard(contentPadding = 14.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = group.albumArtUrl,
                contentDescription = "${group.albumName} artwork",
                size = 48.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.albumName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(group.albumArtist.ifBlank { "Unknown Artist" })
                        if (group.albumTotalTracks != null && group.albumTotalTracks > 0) {
                            append(" · ${group.albumTotalTracks} tracks")
                        }
                        append(" · ${group.candidates.size} match(es)")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (unstagedActiveCount > 1) {
                OutlinedButton(
                    onClick = onStageAlbum,
                    enabled = !isBusy,
                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("stage_album_group_${group.canonicalKey.hashCode()}"),
                ) {
                    Text("Stage Album", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        group.candidates.forEachIndexed { idx, candidate ->
            if (idx > 0) {
                HorizontalDivider(
                    color = studio.border,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            AlbumUpgradeCandidateRow(
                candidate = candidate,
                isStaged = candidate.singleTrack.id in stagedSingleTrackIds,
                isBusy = isBusy,
                onStageSwap = { onStageSwap(candidate) },
                onSetDismissed = { dismissed -> onSetDismissed(candidate.singleTrack.id, dismissed) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlbumUpgradeCandidateRow(
    candidate: SingleToAlbumCandidate,
    isStaged: Boolean,
    isBusy: Boolean,
    onStageSwap: () -> Unit,
    onSetDismissed: (Boolean) -> Unit,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val basisColor = if (candidate.matchBasis == SingleToAlbumMatchBasis.ISRC) studio.emerald else studio.amber
    val basisText = if (candidate.matchBasis == SingleToAlbumMatchBasis.ISRC) {
        val code = candidate.singleTrack.isrc?.takeIf { it.isNotBlank() }
        if (code != null) "ISRC $code" else "ISRC Match"
    } else {
        "Title + Duration"
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = candidate.singleTrack.name,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = if (candidate.isDismissed) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${candidate.singleTrack.albumName.ifBlank { "Single" }} → ${candidate.albumTrack.albumName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (candidate.isDismissed) {
                        CompactPill(label = "Dismissed · Cached", color = studio.muted)
                    }
                    CompactPill(label = candidate.tierLabel, color = studio.sky)
                    CompactPill(label = basisText, color = basisColor)
                    if (candidate.isLocalMatch) {
                        CompactPill(label = "In Library", color = studio.violet)
                    }
                    if (candidate.isAlbumTrackAlreadyInPlaylist) {
                        CompactPill(label = "Already in Tier", color = studio.amber)
                    }
                    if (candidate.singleTrack.durationMs != null || candidate.albumTrack.durationMs != null) {
                        CompactPill(
                            label = "${formatDurationMs(candidate.singleTrack.durationMs)} → ${formatDurationMs(candidate.albumTrack.durationMs)}",
                            color = studio.muted,
                        )
                    }
                }
            }

            IconButton(
                onClick = {
                    val url = "https://open.spotify.com/track/${candidate.albumTrack.id}"
                    openSpotifyExternalUrl(context, url)
                },
                modifier = Modifier.testTag("open_album_track_${candidate.id}"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = "Open album version in Spotify",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isStaged) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.emeraldContainer,
                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.4f)),
                ) {
                    Text(
                        text = "Staged for review",
                        style = MaterialTheme.typography.labelMedium,
                        color = studio.emerald,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                OutlinedButton(
                    onClick = onStageSwap,
                    enabled = !isBusy,
                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("stage_swap_${candidate.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SwapHoriz,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (candidate.isAlbumTrackAlreadyInPlaylist) {
                            "Stage Remove Single"
                        } else {
                            "Stage Swap"
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            TextButton(
                onClick = { onSetDismissed(!candidate.isDismissed) },
                modifier = Modifier
                    .height(48.dp)
                    .testTag("dismiss_upgrade_${candidate.id}"),
            ) {
                if (!candidate.isDismissed) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                }
                Text(
                    text = if (candidate.isDismissed) "Restore" else "Dismiss",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CompactPill(
    label: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.3f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
