package com.example.ui.rankings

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.TrackEloEntity
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.SingleToAlbumMatchBasis
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

data class LiveVersionLookupUiState(
    val track: TrackEloEntity,
    val isLoading: Boolean = true,
    val isStaging: Boolean = false,
    val candidates: List<SingleToAlbumCandidate> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * Compact bottom sheet opened from a Song's 3-dot overflow menu ("Find Album / Live Version").
 * Shows live Spotify studio album editions for that track (including standard LPs for singles
 * and current live re-uploads of an album) and stages an Elo-preserving swap via Audit.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveVersionPickerSheet(
    state: LiveVersionLookupUiState,
    onStageSwap: (SingleToAlbumCandidate) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val track = state.track

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("live_version_picker_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = track.albumArtUrl,
                    contentDescription = "${track.title} artwork",
                    size = 46.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Find Album / Live Version",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${track.title} · ${track.artist}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!track.albumName.isNullOrBlank()) {
                        val trackCountSuffix = track.albumTotalTracks?.takeIf { it > 0 }?.let { " ($it tracks)" }.orEmpty()
                        Text(
                            text = "Current: ${track.albumName}$trackCountSuffix",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            HorizontalDivider(color = studio.border)

            when {
                state.isLoading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = studio.violet,
                        )
                        Text(
                            text = "Searching Spotify for live studio album versions…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                !state.errorMessage.isNullOrBlank() -> {
                    StudioCard(
                        borderColor = studio.rose.copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Text(
                            text = state.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = studio.rose,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onRetry,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("live_version_retry_button"),
                        ) {
                            Text("Retry Search")
                        }
                    }
                }

                state.candidates.isEmpty() -> {
                    StudioCard(contentPadding = 16.dp) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Album,
                                contentDescription = null,
                                tint = studio.muted,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = "No alternate live studio album versions found on Spotify for this track.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                else -> {
                    if (state.isStaging) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = studio.emerald,
                            )
                            Text(
                                text = "Staging swap into Audit…",
                                style = MaterialTheme.typography.labelMedium,
                                color = studio.emerald,
                            )
                        }
                    } else {
                        Text(
                            text = "Swaps are staged into Audit so your Elo, RD, and comparison history carry over untouched.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                    ) {
                        items(state.candidates, key = { it.id }) { candidate ->
                            val alb = candidate.albumTrack
                            val basisLabel = when (candidate.matchBasis) {
                                SingleToAlbumMatchBasis.ISRC -> "ISRC match"
                                SingleToAlbumMatchBasis.TITLE_DURATION -> "Title + duration"
                            }
                            StudioCard(
                                borderColor = studio.borderStrong,
                                contentPadding = 12.dp,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    AlbumArtworkThumbnail(
                                        imageUrl = alb.albumImageUrl,
                                        contentDescription = "${alb.albumName} artwork",
                                        size = 44.dp,
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = alb.albumName.ifBlank { alb.name },
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val metaParts = buildList {
                                            alb.albumTotalTracks?.takeIf { it > 0 }?.let { add("$it tracks") }
                                            alb.releaseYear?.takeIf { it > 0 }?.let { add(it.toString()) }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            if (metaParts.isNotEmpty()) {
                                                Text(
                                                    text = metaParts.joinToString(" · "),
                                                    style = MonoTabularStyle.copy(
                                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            Surface(
                                                color = if (candidate.matchBasis == SingleToAlbumMatchBasis.ISRC) {
                                                    studio.emeraldContainer
                                                } else {
                                                    studio.violetContainer
                                                },
                                                shape = MaterialTheme.shapes.extraSmall,
                                            ) {
                                                Text(
                                                    text = basisLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (candidate.matchBasis == SingleToAlbumMatchBasis.ISRC) {
                                                        studio.emerald
                                                    } else {
                                                        studio.violet
                                                    },
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                    }
                                    Button(
                                        onClick = { onStageSwap(candidate) },
                                        enabled = !state.isStaging,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = studio.emerald,
                                            contentColor = MaterialTheme.colorScheme.onPrimary,
                                        ),
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("stage_live_version_${alb.id}"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.SwapHoriz,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(if (state.isStaging) "…" else "Stage", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
