package com.example.ui.favorites

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.domain.ComparisonOutcome
import com.example.domain.EntityCompareScope
import com.example.domain.EntityScoreMetrics
import com.example.domain.MatchupBucket
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Full-screen head-to-head Quick Compare arena for Favorite Albums or Favorite Artists.
 */
@Composable
fun EntityPairwiseArenaView(
    arena: EntityArenaState,
    onVote: (ComparisonOutcome) -> Unit,
    onSkip: () -> Unit,
    onUndo: () -> Unit,
    onSwitchScope: (EntityCompareScope) -> Unit,
    onExit: () -> Unit,
    onLoadEntityDetail: (suspend (FavoriteEntityElo) -> EntityDetailSnapshot?)? = null,
) {
    BackHandler(onBack = onExit)

    val studio = LocalStudioColors.current
    val activeType = arena.activeType ?: FavoriteEntityType.ALBUM
    val isAlbum = activeType == FavoriteEntityType.ALBUM
    val matchup = arena.currentMatchup
    var inspectedEntity by remember { mutableStateOf<FavoriteEntityElo?>(null) }
    var detailSnapshot by remember { mutableStateOf<EntityDetailSnapshot?>(null) }

    LaunchedEffect(inspectedEntity?.entityKey, arena.comparisonsInRun) {
        val target = inspectedEntity
        if (target != null && onLoadEntityDetail != null) {
            detailSnapshot = onLoadEntityDetail(target)
        } else {
            detailSnapshot = null
        }
    }

    detailSnapshot?.let { snap ->
        FavoriteEntityDetailBottomSheet(
            row = snap.row,
            recentForm = snap.recentForm,
            isMutating = false,
            showLocateAction = false,
            canRankEntity = false,
            showRankAction = false,
            showAddCandidateAction = false,
            onRankEntityClick = {},
            onLocateClick = {},
            onAddCandidate = {},
            onDismiss = {
                inspectedEntity = null
                detailSnapshot = null
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top bar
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
                        onClick = onExit,
                        modifier = Modifier.testTag("entity_arena_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Exit ${activeType.singularLabel} Quick Compare",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Column {
                        Text(
                            text = if (isAlbum) "Compare Albums" else "Compare Artists",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (onLoadEntityDetail != null) {
                                "${com.example.ui.rankings.formatMatchCountLabel(arena.comparisonsInRun)} this run · Tap to pick · Hold for details"
                            } else {
                                "${com.example.ui.rankings.formatMatchCountLabel(arena.comparisonsInRun)} this run · Tap the stronger ${activeType.singularLabel.lowercase()}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (matchup != null) {
                    val bucketLabel = when (matchup.bucket) {
                        MatchupBucket.HIGH_RD_LOCAL -> "Close Elo"
                        MatchupBucket.CROSS_CLUSTER_BRIDGE -> "Bridge"
                        MatchupBucket.ANCHOR_CALIBRATION -> "Anchor"
                        else -> "Matchup"
                    }
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = studio.surfaceElevated,
                        border = BorderStroke(1.dp, studio.border),
                    ) {
                        Text(
                            text = bucketLabel,
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // Scope filter row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (scope in EntityCompareScope.entries) {
                    val selected = arena.scope == scope
                    FilterChip(
                        selected = selected,
                        onClick = { if (!selected) onSwitchScope(scope) },
                        label = {
                            Text(
                                text = scope.label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.emeraldContainer,
                            selectedLabelColor = studio.emerald,
                            containerColor = MaterialTheme.colorScheme.surface,
                            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = studio.border,
                            selectedBorderColor = studio.emerald.copy(alpha = 0.5f),
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("entity_arena_scope_${scope.name.lowercase()}"),
                    )
                }
            }

            // Last vote delta banner
            val feedback = arena.lastFeedback
            if (feedback != null) {
                val signedA = formatSignedDelta(feedback.deltaA)
                val signedB = formatSignedDelta(feedback.deltaB)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, studio.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (feedback.isTie) "Last vote (Tie):" else "Last vote:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "${feedback.nameA} $signedA  ·  ${feedback.nameB} $signedB",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.emerald,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 8.dp),
                        )
                    }
                }
            }

            // Main duel cards
            if (matchup == null) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, studio.border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "No fresh ${activeType.singularLabel.lowercase()} matchups in this scope.",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Try switching scope above or exit back to the Rank hub.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    EntityDuelCard(
                        entity = matchup.entityA,
                        metrics = arena.metricsA,
                        topSongs = arena.topSongsA,
                        slotBadge = "A",
                        onClick = { onVote(ComparisonOutcome.WINNER_A) },
                        onInspect = onLoadEntityDetail?.let { { inspectedEntity = matchup.entityA } },
                        modifier = Modifier.testTag("entity_arena_card_a"),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HorizontalDivider(modifier = Modifier.weight(1f), color = studio.border)
                        Text(
                            text = "VS",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider(modifier = Modifier.weight(1f), color = studio.border)
                    }

                    EntityDuelCard(
                        entity = matchup.entityB,
                        metrics = arena.metricsB,
                        topSongs = arena.topSongsB,
                        slotBadge = "B",
                        onClick = { onVote(ComparisonOutcome.WINNER_B) },
                        onInspect = onLoadEntityDetail?.let { { inspectedEntity = matchup.entityB } },
                        modifier = Modifier.testTag("entity_arena_card_b"),
                    )
                }
            }

            // Bottom action strip: Tie, Skip, Undo
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onVote(ComparisonOutcome.TIE) },
                    enabled = matchup != null,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier
                        .weight(1.2f)
                        .heightIn(min = 48.dp)
                        .testTag("entity_arena_tie_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Balance,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Too Close", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                OutlinedButton(
                    onClick = onSkip,
                    enabled = matchup != null,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("entity_arena_skip_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SkipNext,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Skip", maxLines = 1)
                }

                OutlinedButton(
                    onClick = onUndo,
                    enabled = arena.canUndo,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = studio.amber,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("entity_arena_undo_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Undo,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Undo", maxLines = 1)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun EntityDuelCard(
    entity: FavoriteEntityElo,
    metrics: EntityScoreMetrics?,
    topSongs: List<String>,
    slotBadge: String,
    onClick: () -> Unit,
    onInspect: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val haptic = LocalHapticFeedback.current
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val artShape = if (isAlbum) RoundedCornerShape(10.dp) else RoundedCornerShape(22.dp)
    val badgeColor = if (entity.inPlaylist) studio.emerald else studio.sky
    val badgeBg = if (entity.inPlaylist) studio.emeraldContainer else studio.skyContainer
    val membershipLabel = if (entity.inPlaylist) {
        val pos = entity.playlistPosition?.let { " #${it + 1}" } ?: ""
        "In Playlist$pos"
    } else {
        "Candidate"
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, studio.borderStrong),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 132.dp)
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onInspect?.let { inspect ->
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        inspect()
                    }
                },
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Cover art (Album cover or Artist's highest-ranked album cover)
                var loadFailed by remember(entity.artworkUrl) { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(artShape)
                        .background(studio.surfaceElevated),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!entity.artworkUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = entity.artworkUrl,
                            contentDescription = "${entity.displayName} artwork",
                            contentScale = ContentScale.Crop,
                            onSuccess = { loadFailed = false },
                            onError = { loadFailed = true },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (entity.artworkUrl.isNullOrBlank() || loadFailed) {
                        Icon(
                            imageVector = if (isAlbum) Icons.Outlined.Album else Icons.Outlined.Person,
                            contentDescription = if (entity.artworkUrl.isNullOrBlank()) "${entity.displayName} placeholder" else null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = badgeBg,
                        ) {
                            Text(
                                text = membershipLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                maxLines = 1,
                            )
                        }

                        Text(
                            text = "${entity.elo.roundToInt()} Elo",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    Text(
                        text = entity.displayName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (isAlbum && entity.subtitle.isNotBlank()) {
                        Text(
                            text = entity.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (metrics != null && metrics.hasLibrarySongs) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.testTag("entity_arena_score_${slotBadge.lowercase()}"),
                        ) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = studio.skyContainer,
                            ) {
                                Text(
                                    text = metrics.formatCompareScoreBadge(entity.type),
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = studio.sky,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = studio.surfaceElevated,
                            ) {
                                Text(
                                    text = metrics.formatCompareSongDetail(entity.type),
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                    } else {
                        val fallbackLine = if (entity.rankedSongCount > 0) {
                            val songWord = if (entity.rankedSongCount == 1) "song" else "songs"
                            "${entity.rankedSongCount} $songWord · avg ${entity.avgSongElo.roundToInt()} Elo"
                        } else {
                            "From playlist · ${com.example.ui.rankings.formatMatchCountLabel(entity.matchCount)}"
                        }
                        Text(
                            text = fallbackLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (entity.inPlaylist && !entity.representativeTrackTitle.isNullOrBlank()) {
                Text(
                    text = "Pinned playlist track: ${entity.representativeTrackTitle}",
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.emerald.copy(alpha = 0.9f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (topSongs.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Top ranked songs",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = topSongs.joinToString("  ·  "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Choice $slotBadge",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Tap to pick →",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = studio.emerald,
                )
            }
        }
    }
}

private fun formatSignedDelta(delta: Double): String {
    val rounded = delta.roundToInt()
    return if (rounded >= 0) "+$rounded" else "$rounded"
}
