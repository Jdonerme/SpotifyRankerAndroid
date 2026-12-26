package com.example.ui.rankings

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import com.example.domain.StagedSongMoveSummary
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.abs

/**
 * Confirmation modal shown when saving or leaving Songs Edit Order mode with unsaved drags.
 * Lists strictly the songs that were actually dragged to a new position, excluding songs that
 * were only dragged past.
 */
@Composable
fun EditOrderConfirmDialog(
    moves: List<StagedSongMoveSummary>,
    isCommitting: Boolean,
    onSave: () -> Unit,
    onBackToEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    val studio = LocalStudioColors.current

    AlertDialog(
        onDismissRequest = { if (!isCommitting) onBackToEditing() },
        title = {
            Text(
                text = "Save Ranking Changes?",
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "${moves.size} dragged ${if (moves.size == 1) "song" else "songs"} changed position. Songs that were only dragged past will not be updated.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.surfaceElevated,
                    border = BorderStroke(1.dp, studio.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .testTag("edit_order_summary_list"),
                    ) {
                        items(moves, key = { it.trackId }) { move ->
                            EditOrderMoveRow(move = move)
                            if (move.trackId != moves.lastOrNull()?.trackId) {
                                HorizontalDivider(color = studio.border)
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onSave,
                        enabled = !isCommitting,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("edit_order_confirm_save_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isCommitting) "Saving…" else "Save Changes",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onBackToEditing,
                            enabled = !isCommitting,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("edit_order_back_to_editing_button"),
                        ) {
                            Text(
                                text = "Back to Editing",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        TextButton(
                            onClick = onDiscard,
                            enabled = !isCommitting,
                            colors = ButtonDefaults.textButtonColors(contentColor = studio.rose),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("edit_order_discard_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Discard",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {},
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
private fun EditOrderMoveRow(move: StagedSongMoveSummary) {
    val studio = LocalStudioColors.current
    val movedUp = move.rankDelta > 0
    val rankMoved = move.rankDelta != 0
    val accent = when {
        movedUp -> studio.emerald
        move.rankDelta < 0 -> studio.amber
        else -> studio.sky
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = move.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = move.artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(horizontalAlignment = Alignment.End) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (rankMoved) {
                    Icon(
                        imageVector = if (movedUp) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                        contentDescription = if (movedUp) "Moved up" else "Moved down",
                        tint = accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = "#${move.beforeRank} → #${move.afterRank}",
                    style = MonoTabularStyle.copy(fontWeight = FontWeight.Bold),
                    color = accent,
                    maxLines = 1,
                )
            }
            val eloLine = if (abs(move.eloDelta) >= 0.5) {
                "${formatElo(move.beforeElo)} → ${formatElo(move.afterElo)} (${formatSignedDelta(move.eloDelta)})"
            } else {
                "Elo ${formatElo(move.afterElo)}"
            }
            Text(
                text = eloLine,
                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}
