package com.example.ui.sessions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Reorder
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.RankingSessionEntity
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.formatElo
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PastSessionDetailSheet(
    detail: PastSessionDetail,
    timeWindowLabel: String,
    onOrderList: () -> Unit,
    onRunCardRound: () -> Unit,
    onRestoreToPending: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val session = detail.session
    val isCompleted = session.status == RankingSessionEntity.STATUS_COMPLETED
    val canRank = detail.tracks.size >= 2

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = studio.surfaceElevated,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.testTag("past_session_detail_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = timeWindowLabel,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${detail.tracks.size} seeded ${if (detail.tracks.size == 1) "track" else "tracks"} · ${session.comparisonsDone} comparisons",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    color = if (isCompleted) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (isCompleted) studio.emerald.copy(alpha = 0.4f) else studio.borderStrong,
                    ),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = if (isCompleted) "Ranked" else "Dismissed",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (isCompleted) studio.emerald else studio.muted,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            HorizontalDivider(color = studio.border)

            // Tracks ordered by this session's saved/card ranking (or Pure Elo if unranked)
            if (detail.tracks.isEmpty()) {
                Text(
                    text = "No seeded tracks remain for this session.",
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                val sectionLabel = when (detail.orderSource) {
                    com.example.domain.SessionOrderSource.SAVED_ORDER -> "SESSION RANKING (SAVED ORDER)"
                    com.example.domain.SessionOrderSource.SESSION_VOTES -> "SESSION RANKING (FROM CARD VOTES)"
                    com.example.domain.SessionOrderSource.CURRENT_ELO -> "SESSION TRACKS (BY PURE ELO)"
                }
                Text(
                    text = sectionLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.muted,
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(
                        items = detail.tracks,
                        key = { _, it -> it.trackId },
                    ) { index, track ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "#${index + 1}",
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (index == 0 && detail.orderSource != com.example.domain.SessionOrderSource.CURRENT_ELO) {
                                    studio.emerald
                                } else {
                                    studio.muted
                                },
                                modifier = Modifier.widthIn(min = 24.dp),
                            )
                            AlbumArtworkThumbnail(
                                imageUrl = track.albumArtUrl,
                                contentDescription = "${track.title} artwork",
                                size = 38.dp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = track.artist,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isCompleted) {
                                val rawDelta = detail.eloDeltaByTrackId[track.trackId]
                                if (rawDelta != null) {
                                    val roundedDelta = rawDelta.roundToInt()
                                    val bgColor = when {
                                        roundedDelta > 0 -> studio.emeraldContainer
                                        roundedDelta < 0 -> studio.amberContainer
                                        else -> MaterialTheme.colorScheme.surface
                                    }
                                    val fgColor = when {
                                        roundedDelta > 0 -> studio.emerald
                                        roundedDelta < 0 -> studio.amber
                                        else -> studio.muted
                                    }
                                    val deltaText = when {
                                        roundedDelta > 0 -> "+$roundedDelta"
                                        roundedDelta < 0 -> "$roundedDelta"
                                        else -> "0"
                                    }
                                    Surface(
                                        color = bgColor,
                                        shape = MaterialTheme.shapes.extraSmall,
                                        modifier = Modifier.testTag("past_session_track_delta_${track.trackId}"),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(
                                                start = if (roundedDelta != 0) 2.dp else 5.dp,
                                                end = 5.dp,
                                                top = 1.dp,
                                                bottom = 1.dp,
                                            ),
                                        ) {
                                            if (roundedDelta != 0) {
                                                Icon(
                                                    imageVector = if (roundedDelta > 0) {
                                                        Icons.Rounded.ArrowDropUp
                                                    } else {
                                                        Icons.Rounded.ArrowDropDown
                                                    },
                                                    contentDescription = null,
                                                    tint = fgColor,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                            Text(
                                                text = deltaText,
                                                style = MonoTabularStyle.copy(
                                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = fgColor,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                            Text(
                                text = "T${track.currentTier}",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = studio.muted,
                            )
                            Text(
                                text = formatElo(track.elo),
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = studio.border)

            // Primary / Secondary actions
            Button(
                onClick = onOrderList,
                enabled = canRank,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("past_session_order_list_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Reorder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Order Session List", style = MaterialTheme.typography.labelLarge)
            }

            OutlinedButton(
                onClick = onRunCardRound,
                enabled = canRank,
                border = BorderStroke(1.dp, studio.borderStrong),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("past_session_card_round_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CompareArrows,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Run Card Round", style = MaterialTheme.typography.labelLarge)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!isCompleted) {
                    OutlinedButton(
                        onClick = onRestoreToPending,
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("past_session_restore_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Restore to Pending", style = MaterialTheme.typography.labelLarge)
                    }
                }
                TextButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = studio.amber),
                    modifier = Modifier
                        .then(if (isCompleted) Modifier.fillMaxWidth() else Modifier)
                        .height(48.dp)
                        .testTag("past_session_delete_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Delete Session", style = MaterialTheme.typography.labelLarge)
                }
            }

            Text(
                text = "Deleting only removes this history card. Your play history, recency decay, and Elo logs stay intact.",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
        }
    }
}
