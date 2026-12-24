package com.example.ui.rankings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.TrackEloEntity
import com.example.domain.BinarySearchRankResult
import com.example.domain.BinarySearchVote
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Focused Beli-style windowed binary search view for placing a specific song at its exact Elo rank.
 */
@Composable
fun BinarySearchRankView(
    state: BinarySearchRankUiState,
    showTierBadge: Boolean,
    onVote: (BinarySearchVote) -> Unit,
    onUndoStep: () -> Unit,
    onUndoCompleted: () -> Unit,
    onDoneLocate: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = !state.isPersisting) {
        if (state.completionResult != null) {
            onDoneLocate()
        } else {
            onCancel()
        }
    }

    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val session = state.session
    val result = state.completionResult

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    IconButton(
                        onClick = { if (result != null) onDoneLocate() else onCancel() },
                        enabled = !state.isPersisting,
                        modifier = Modifier.testTag("binary_rank_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Leaderboard",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Column {
                        Text(
                            text = "Rank This Song",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (result != null) {
                                "Placement complete · ${result.comparisonsCount} comparison${if (result.comparisonsCount == 1) "" else "s"}"
                            } else if (session != null) {
                                "Step ${session.steps.size + 1} · ~${session.estimatedRemainingSteps} left"
                            } else {
                                "Binary search insertion"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.emerald,
                        )
                    }
                }

                if (result == null) {
                    OutlinedButton(
                        onClick = onCancel,
                        enabled = !state.isPersisting,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("binary_rank_cancel_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Cancel", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            // Error Notice
            if (!state.errorMessage.isNullOrBlank()) {
                StudioCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                    contentPadding = 12.dp,
                ) {
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            if (state.isPersisting) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(color = studio.emerald)
                        Text(
                            text = "Saving exact rank & logging comparisons…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (result != null) {
                BinarySearchCompletionCard(
                    result = result,
                    canUndo = state.lastCompletedUndoSnapshot != null,
                    onDoneLocate = onDoneLocate,
                    onUndoCompleted = onUndoCompleted,
                )
            } else if (session != null && session.currentChallenger != null) {
                val challenger = session.currentChallenger!!
                val challengerRank = session.currentChallengerRank ?: 1

                // Progress Banner (e.g., "Narrowing between #14 and #28...")
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = studio.surfaceElevated,
                    border = BorderStroke(
                        1.dp,
                        if (session.isGallopingUp || session.isGallopingDown) {
                            studio.sky.copy(alpha = 0.45f)
                        } else {
                            studio.emerald.copy(alpha = 0.35f)
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("binary_rank_progress_banner"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = session.progressText,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (session.isGallopingUp || session.isGallopingDown) studio.sky else studio.emerald,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Started #${session.initialGlobalRank}",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val totalEst = (session.steps.size + session.estimatedRemainingSteps).coerceAtLeast(1)
                        LinearProgressIndicator(
                            progress = { (session.steps.size.toFloat() / totalEst.toFloat()).coerceIn(0.06f, 0.96f) },
                            color = if (session.isGallopingUp || session.isGallopingDown) studio.sky else studio.emerald,
                            trackColor = studio.border,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Text(
                    text = "Which song do you prefer right now?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Target Song Card
                BinarySearchTrackCard(
                    badgeText = "RANKING THIS SONG",
                    badgeColor = studio.emerald,
                    borderColor = studio.emerald.copy(alpha = 0.55f),
                    track = session.target,
                    rankLabel = "Currently #${session.initialGlobalRank}" +
                        if (showTierBadge) " · Tier ${session.target.currentTier}" else "",
                    onSelect = { onVote(BinarySearchVote.PREFER_TARGET) },
                    onOpenSpotify = { openTrackInSpotifyExternal(context, session.target) },
                    testTag = "binary_rank_pick_target",
                )

                // VS Divider
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(modifier = Modifier.weight(1f), color = studio.borderStrong)
                    Text(
                        text = "VS",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelLarge.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = studio.muted,
                    )
                    HorizontalDivider(modifier = Modifier.weight(1f), color = studio.borderStrong)
                }

                // Bracket Midpoint Challenger Card
                BinarySearchTrackCard(
                    badgeText = "BENCHMARK #$challengerRank",
                    badgeColor = studio.sky,
                    borderColor = studio.borderStrong,
                    track = challenger,
                    rankLabel = "#$challengerRank · Elo ${formatElo(challenger.elo)}" +
                        if (showTierBadge) " · Tier ${challenger.currentTier}" else "",
                    onSelect = { onVote(BinarySearchVote.PREFER_CHALLENGER) },
                    onOpenSpotify = { openTrackInSpotifyExternal(context, challenger) },
                    testTag = "binary_rank_pick_challenger",
                )

                Spacer(modifier = Modifier.height(4.dp))

                // Action Row: Too Close (Tie) + Undo Step
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onVote(BinarySearchVote.TIE) },
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1.3f)
                            .height(48.dp)
                            .testTag("binary_rank_tie_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Balance,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Too Close (Place Here)", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = onUndoStep,
                        enabled = state.canUndoStep,
                        border = BorderStroke(1.dp, if (state.canUndoStep) studio.amber.copy(alpha = 0.55f) else studio.border),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(0.9f)
                            .height(48.dp)
                            .testTag("binary_rank_undo_step_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Undo,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Undo", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun BinarySearchTrackCard(
    badgeText: String,
    badgeColor: androidx.compose.ui.graphics.Color,
    borderColor: androidx.compose.ui.graphics.Color,
    track: TrackEloEntity,
    rankLabel: String,
    onSelect: () -> Unit,
    onOpenSpotify: () -> Unit,
    testTag: String,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .testTag(testTag),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = badgeText,
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = badgeColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onOpenSpotify,
                    modifier = Modifier.testTag("${testTag}_open_spotify"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = "Open ${track.title} in Spotify",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = track.albumArtUrl,
                    contentDescription = "${track.title} artwork",
                    size = 64.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = studio.border)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = rankLabel,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Tap to Pick",
                    style = MaterialTheme.typography.labelMedium,
                    color = badgeColor,
                )
            }
        }
    }
}

@Composable
private fun BinarySearchCompletionCard(
    result: BinarySearchRankResult,
    canUndo: Boolean,
    onDoneLocate: () -> Unit,
    onUndoCompleted: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val deltaRounded = result.deltaElo.roundToInt()
    val rankShift = result.oldRank - result.newRank
    val rankShiftText = when {
        rankShift > 0 -> "▲ $rankShift spot${if (rankShift == 1) "" else "s"}"
        rankShift < 0 -> "▼ ${-rankShift} spot${if (-rankShift == 1) "" else "s"}"
        else -> "Held rank"
    }

    StudioCard(
        borderColor = studio.emerald.copy(alpha = 0.55f),
        contentPadding = 18.dp,
        modifier = Modifier.testTag("binary_rank_completion_card"),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = "Placement saved",
                    tint = studio.emerald,
                    modifier = Modifier.size(28.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Exact Rank Placed!",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = studio.emerald,
                    )
                    Text(
                        text = "${result.comparisonsCount} comparison${if (result.comparisonsCount == 1) "" else "s"} logged to history",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = result.targetAfter.albumArtUrl,
                    contentDescription = "${result.targetAfter.title} artwork",
                    size = 56.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = result.targetAfter.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = result.targetAfter.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HorizontalDivider(color = studio.border)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "New Rank",
                    value = "#${result.newRank}",
                    accentColor = studio.emerald,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Change",
                    value = "#${result.oldRank} → #${result.newRank}",
                    accentColor = if (rankShift >= 0) studio.emerald else studio.amber,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Move",
                    value = rankShiftText,
                    accentColor = if (rankShift >= 0) studio.emerald else studio.amber,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "New Elo",
                    value = formatElo(result.targetAfter.elo),
                    accentColor = studio.emerald,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Elo Delta",
                    value = formatSignedDelta(deltaRounded.toDouble()),
                    accentColor = if (deltaRounded >= 0) studio.emerald else studio.amber,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "RD",
                    value = "${result.targetBefore.ratingDeviation.roundToInt()} → ${result.targetAfter.ratingDeviation.roundToInt()}",
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
            }

            Button(
                onClick = onDoneLocate,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("binary_rank_done_locate_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.MyLocation,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("View at #${result.newRank} in Leaderboard")
            }

            if (canUndo) {
                OutlinedButton(
                    onClick = onUndoCompleted,
                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("binary_rank_undo_completed_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Undo Placement")
                }
            }
        }
    }
}

private fun openTrackInSpotifyExternal(context: Context, track: TrackEloEntity) {
    val cleanId = track.trackId
    if (track.uri.startsWith("spotify:local:") || cleanId.startsWith("local:")) return
    val uri = Uri.parse("https://open.spotify.com/track/$cleanId")
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
