package com.example.ui.rankings

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.FormStatus
import com.example.domain.TrackRecentForm
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Shared leaderboard card shell used across Songs, Albums, and Artists tabs so rank badge,
 * drag-handle hit area, artwork alignment, score/delta column, overflow menu, highlight/drag
 * borders, and wrapped secondary metadata pills stay visually and ergonomically identical.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LeaderboardEntityCardShell(
    globalRank: Int,
    title: String,
    subtitle: String?,
    primaryScoreText: String,
    primaryScoreColor: Color,
    isEditMode: Boolean,
    isDragging: Boolean,
    isHighlighted: Boolean,
    showLocateAction: Boolean,
    cardTestTag: String,
    dragHandleTestTag: String,
    locateButtonTestTag: String,
    menuButtonTestTag: String,
    onRowClick: () -> Unit,
    onLocateClick: () -> Unit,
    artwork: @Composable () -> Unit,
    menuContent: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    deltaBadgeText: String? = null,
    deltaBadgePositive: Boolean = true,
    isHiddenPlaceholder: Boolean = false,
    compactMetaRow: (@Composable () -> Unit)? = null,
    secondaryRowContent: (@Composable FlowRowScope.() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val studio = LocalStudioColors.current

    val borderColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.emerald
            isHighlighted -> studio.emerald.copy(alpha = 0.85f)
            isEditMode -> studio.borderStrong
            else -> studio.border
        },
        label = "leaderboard_card_border",
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.surfaceElevated
            isHighlighted -> studio.emeraldContainer.copy(alpha = 0.55f).compositeOver(MaterialTheme.colorScheme.surface)
            else -> MaterialTheme.colorScheme.surface
        },
        label = "leaderboard_card_bg",
    )

    StudioCard(
        containerColor = containerColor,
        borderColor = borderColor,
        contentPadding = 0.dp,
        modifier = modifier
            .then(
                if (isHiddenPlaceholder) {
                    Modifier.graphicsLayer { alpha = 0f }
                } else {
                    Modifier
                },
            )
            .then(
                if (!isEditMode && !isDragging && !isHiddenPlaceholder) {
                    Modifier.clickable(onClick = onRowClick)
                } else {
                    Modifier
                },
            )
            .testTag(cardTestTag),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (isEditMode) 2.dp else 10.dp,
                    end = if (!isEditMode) 2.dp else 10.dp,
                    top = 10.dp,
                    bottom = 10.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isEditMode) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag(dragHandleTestTag),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DragIndicator,
                            contentDescription = "Drag to reorder $title",
                            tint = if (isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Text(
                    text = "#$globalRank",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (globalRank <= 10 || isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = if (isEditMode) TextAlign.Start else TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 32.dp),
                )

                Spacer(modifier = Modifier.width(6.dp))

                artwork()

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    compactMetaRow?.invoke()
                }

                if (showLocateAction) {
                    IconButton(
                        onClick = onLocateClick,
                        modifier = Modifier.testTag(locateButtonTestTag),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.MyLocation,
                            contentDescription = "Locate $title in full leaderboard",
                            tint = studio.sky,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(6.dp))
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = primaryScoreText,
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.titleMedium.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = primaryScoreColor,
                        maxLines = 1,
                    )
                    if (!deltaBadgeText.isNullOrBlank()) {
                        Surface(
                            color = if (deltaBadgePositive) studio.emeraldContainer else studio.amberContainer,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = deltaBadgeText,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (deltaBadgePositive) studio.emerald else studio.amber,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }

                if (!isEditMode) {
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.testTag(menuButtonTestTag),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More actions for $title",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            containerColor = studio.surfaceElevated,
                        ) {
                            menuContent { menuExpanded = false }
                        }
                    }
                }
            }

            if (secondaryRowContent != null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = if (isEditMode) 48.dp else 0.dp,
                            end = if (!isEditMode) 8.dp else 0.dp,
                        ),
                    content = secondaryRowContent,
                )
            }
        }
    }
}

/**
 * Shared tap-to-inspect detail bottom sheet shell used by Songs, Albums, and Artists tabs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeaderboardDetailSheetShell(
    title: String,
    subtitle: String?,
    rankSummaryLabel: String,
    artwork: @Composable () -> Unit,
    infoBoxContentDescription: String = "",
    infoBoxParagraphs: List<String> = emptyList(),
    rankButtonLabel: String,
    rankButtonEnabled: Boolean,
    rankButtonTestTag: String,
    onRankClick: () -> Unit,
    showLocateAction: Boolean,
    onLocateClick: () -> Unit,
    onDismiss: () -> Unit,
    showRankAction: Boolean = true,
    locateButtonTestTag: String? = null,
    extraFooterActions: (@Composable ColumnScope.() -> Unit)? = null,
    metricsContent: @Composable ColumnScope.() -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                artwork()
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    SecondaryStatPill(rankSummaryLabel)
                }
            }

            HorizontalDivider(color = studio.border)

            metricsContent()

            if (infoBoxParagraphs.isNotEmpty()) {
                DetailInfoBox(
                    contentDescription = infoBoxContentDescription,
                    paragraphs = infoBoxParagraphs,
                )
            }

            if (showRankAction) {
                Button(
                    onClick = {
                        onDismiss()
                        onRankClick()
                    },
                    enabled = rankButtonEnabled,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag(rankButtonTestTag),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CompareArrows,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(rankButtonLabel)
                }
            }

            if (showLocateAction) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onLocateClick()
                    },
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .then(
                            if (locateButtonTestTag != null) {
                                Modifier.testTag(locateButtonTestTag)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MyLocation,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Locate in Full Leaderboard")
                }
            }

            extraFooterActions?.invoke(this)
        }
    }
}

@Composable
fun DetailInfoBox(
    contentDescription: String,
    paragraphs: List<String>,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = contentDescription,
                tint = studio.sky,
                modifier = Modifier.size(18.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (paragraph in paragraphs) {
                    Text(
                        text = paragraph,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

fun formatMatchCountLabel(matchCount: Int): String =
    "$matchCount ${if (matchCount == 1) "match" else "matches"}"

@Composable
fun SecondaryStatPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.surfaceElevated,
        shape = MaterialTheme.shapes.extraSmall,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

object MetricDefinitions {
    const val PURE_ELO =
        "Long-term head-to-head rating from pairwise matchups and leaderboard edits, unaffected by short-term listening spikes."
    const val HOT_FACTOR =
        "Pure Elo plus a temporary momentum boost from recent plays. Reflects what you're vibing with right now without altering your permanent Pure Elo."
    const val RD =
        "Rating Deviation measures rating uncertainty from 200 (newly seeded) or 120 (pre-calibrated Tier 1) down to 45 (high confidence). Comparing more shrinks RD and stabilizes Elo; sitting idle lets RD gently drift back up."
    const val ENTITY_RD =
        "Rating Deviation tracks head-to-head confidence from 200 (newly seeded) down to 45 (settled)."
    const val ALBUM_SCORE =
        "Scales your Avg Song Elo above the 1000 baseline by library presence % (with a 6-track EP floor so short singles don't outrank full LPs)."
    const val ARTIST_SCORE =
        "Blends Bayesian-smoothed Avg Song Elo (damping small-sample flukes) with a quality-weighted catalog depth bonus for artists with more ranked songs."
    const val GENRE_SCORE =
        "Uses Artist-style Bayesian smoothing plus a catalog depth bonus, balancing high average song Elo with how many songs you love in that genre."
    const val CREDIT_SCORE =
        "Blends Bayesian-smoothed Avg Song Elo with a quality-weighted catalog depth bonus across all songs written or produced by each person. Toggle Behind the Scenes to highlight non-performing writers and producers."
    const val ERA_SCORE =
        "Blends each decade's Bayesian-smoothed average song Elo with catalog depth to identify your Golden Era."
    const val UPSET_RATE =
        "Percentage of decisive head-to-head matchups won by the lower-rated song (producing a bigger-than-expected Elo gain)."
    const val SETTLED_RD =
        "Percentage of your library whose Rating Deviation has tightened to 85 or lower — meaning their rating is well-calibrated."
    const val EAR_FATIGUE =
        "When a song crosses your recent play threshold, Ear Fatigue Loss Shield softens Elo drops caused by temporary overplay burnout."
    const val FORM_STATUS =
        "Tracks momentum across recent matchups (Rising, Cooling, Steady, or Building) and shows any idle RD drift added since your last vote."
}

@Composable
fun RecentFormDetailRow(
    recentForm: TrackRecentForm,
    modifier: Modifier = Modifier,
    showInfoTooltip: Boolean = false,
) {
    val studio = LocalStudioColors.current
    val formAccent = when (recentForm.status) {
        FormStatus.RISING -> studio.emerald
        FormStatus.COOLING -> studio.amber
        FormStatus.STEADY -> studio.sky
        FormStatus.BUILDING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val driftRounded = recentForm.driftAdded.roundToInt()
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DetailMetricTile(
            label = "Form (Last 10)",
            value = recentForm.recordSummary,
            accentColor = formAccent,
            modifier = Modifier.weight(1f),
        )
        DetailMetricTile(
            label = "Form Status",
            value = if (driftRounded >= 1) {
                "${recentForm.status.label} · RD ${recentForm.effectiveRd.roundToInt()} (+$driftRounded)"
            } else {
                recentForm.status.label
            },
            accentColor = formAccent,
            infoTooltip = if (showInfoTooltip) MetricDefinitions.FORM_STATUS else null,
            modifier = Modifier
                .weight(1f)
                .testTag("detail_recent_form_status"),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailMetricTile(
    label: String,
    value: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    infoTooltip: String? = null,
    infoTitle: String? = null,
) {
    val studio = LocalStudioColors.current
    if (infoTooltip == null) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = studio.surfaceElevated,
            border = BorderStroke(1.dp, studio.border),
            modifier = modifier.heightIn(min = 48.dp),
        ) {
            DetailMetricTileBody(
                label = label,
                value = value,
                accentColor = accentColor,
                showInfoIcon = false,
            )
        }
    } else {
        val tooltipState = rememberTooltipState(isPersistent = true)
        val scope = rememberCoroutineScope()
        val resolvedTitle = infoTitle ?: label
        Box(modifier = modifier) {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                    positioning = TooltipAnchorPosition.Above,
                ),
                tooltip = {
                    RichTooltip(
                        title = {
                            Text(
                                text = resolvedTitle,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            )
                        },
                        action = {
                            TextButton(onClick = { tooltipState.dismiss() }) {
                                Text("Got it", color = studio.emerald)
                            }
                        },
                        colors = TooltipDefaults.richTooltipColors(
                            containerColor = studio.surfaceElevated,
                            titleContentColor = MaterialTheme.colorScheme.onSurface,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            actionContentColor = studio.emerald,
                        ),
                    ) {
                        Text(
                            text = infoTooltip,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                state = tooltipState,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(
                    onClick = {
                        scope.launch {
                            if (tooltipState.isVisible) {
                                tooltipState.dismiss()
                            } else {
                                tooltipState.show(MutatePriority.UserInput)
                            }
                        }
                    },
                    shape = MaterialTheme.shapes.small,
                    color = studio.surfaceElevated,
                    border = BorderStroke(
                        1.dp,
                        if (tooltipState.isVisible) studio.sky.copy(alpha = 0.7f) else studio.border,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    DetailMetricTileBody(
                        label = label,
                        value = value,
                        accentColor = accentColor,
                        showInfoIcon = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailMetricTileBody(
    label: String,
    value: String,
    accentColor: Color,
    showInfoIcon: Boolean,
) {
    val studio = LocalStudioColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showInfoIcon) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = "About $label",
                    tint = studio.sky.copy(alpha = 0.8f),
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Text(
            text = value,
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.titleSmall.fontSize,
                fontWeight = FontWeight.Bold,
            ),
            color = accentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InlineInfoTooltipIcon(
    title: String,
    description: String,
    contentDescription: String = "About $title",
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()

    Box(modifier = modifier) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                positioning = TooltipAnchorPosition.Above,
            ),
            tooltip = {
                RichTooltip(
                    title = {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        )
                    },
                    action = {
                        TextButton(onClick = { tooltipState.dismiss() }) {
                            Text("Got it", color = studio.emerald)
                        }
                    },
                    colors = TooltipDefaults.richTooltipColors(
                        containerColor = studio.surfaceElevated,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        actionContentColor = studio.emerald,
                    ),
                ) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            state = tooltipState,
        ) {
            IconButton(
                onClick = {
                    scope.launch {
                        if (tooltipState.isVisible) {
                            tooltipState.dismiss()
                        } else {
                            tooltipState.show(MutatePriority.UserInput)
                        }
                    }
                },
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = contentDescription,
                    tint = studio.sky,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

data class SearchTagHelpEntry(
    val tagPrefix: String,
    val example: String,
    val description: String,
)

object LeaderboardSearchTagSets {
    val SONGS = listOf(
        SearchTagHelpEntry("genre:", "genre:pop", "Filter by tagged genre (also g:)"),
        SearchTagHelpEntry("writer:", "writer:\"Max Martin\"", "Filter by songwriter / composer (also songwriter:)"),
        SearchTagHelpEntry("producer:", "producer:\"Dan Nigro\"", "Filter by producer (also prod:)"),
        SearchTagHelpEntry("credit:", "credit:\"Jack Antonoff\"", "Match either songwriter or producer"),
        SearchTagHelpEntry("album:", "album:Hush", "Filter by album name (also alb:)"),
        SearchTagHelpEntry("artist:", "artist:Weezer", "Filter by performing artist (also art:)"),
        SearchTagHelpEntry("title:", "title:Touch", "Filter by song title (also song:, track:)"),
        SearchTagHelpEntry("year:", "year:2010s", "Match exact year (year:2023) or decade (year:1990s)"),
    )

    val ALBUMS = listOf(
        SearchTagHelpEntry("genre:", "genre:indie", "Albums whose library songs carry this genre"),
        SearchTagHelpEntry("writer:", "writer:\"Max Martin\"", "Albums with songs written by this person"),
        SearchTagHelpEntry("producer:", "producer:\"Dan Nigro\"", "Albums with songs produced by this person"),
        SearchTagHelpEntry("credit:", "credit:Antonoff", "Match any songwriter or producer on the album"),
        SearchTagHelpEntry("artist:", "artist:\"Taylor Swift\"", "Filter by album artist"),
        SearchTagHelpEntry("album:", "album:Hush", "Filter by album title"),
        SearchTagHelpEntry("year:", "year:2010s", "Albums with songs from a year or decade"),
    )

    val ARTISTS = listOf(
        SearchTagHelpEntry("genre:", "genre:rock", "Artists whose library songs carry this genre"),
        SearchTagHelpEntry("writer:", "writer:\"Max Martin\"", "Artists with songs written by this person"),
        SearchTagHelpEntry("producer:", "producer:\"Dan Nigro\"", "Artists with songs produced by this person"),
        SearchTagHelpEntry("credit:", "credit:Antonoff", "Match any songwriter or producer across their songs"),
        SearchTagHelpEntry("artist:", "artist:Radiohead", "Filter by artist name"),
        SearchTagHelpEntry("year:", "year:2000s", "Artists with library songs from a year or decade"),
    )

    val STATS_LOOKUP = listOf(
        SearchTagHelpEntry("genre:", "genre:pop", "Filter songs, albums, and artists by genre"),
        SearchTagHelpEntry("writer:", "writer:\"Max Martin\"", "Filter by songwriter / composer"),
        SearchTagHelpEntry("producer:", "producer:\"Dan Nigro\"", "Filter by producer"),
        SearchTagHelpEntry("credit:", "credit:Antonoff", "Match either songwriter or producer"),
        SearchTagHelpEntry("album:", "album:Hush", "Filter by album title"),
        SearchTagHelpEntry("artist:", "artist:Weezer", "Filter by artist name"),
        SearchTagHelpEntry("title:", "title:Touch", "Filter by song title"),
        SearchTagHelpEntry("year:", "year:2010s", "Filter by release year or decade"),
    )
}

/**
 * Accessible 48dp Info (`i`) button placed next to leaderboard search bars that opens a clear
 * reference dialog of supported search tags. Tapping any tag row inserts that tag prefix directly
 * into the search bar if [onInsertTag] is supplied.
 */
@Composable
fun SearchTagsInfoButton(
    title: String,
    subtitle: String,
    entries: List<SearchTagHelpEntry>,
    onInsertTag: ((String) -> Unit)? = null,
    contentDescription: String = "Supported search tags",
    testTag: String = "search_tags_info_button",
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    var showDialog by remember { mutableStateOf(false) }

    IconButton(
        onClick = { showDialog = true },
        modifier = modifier.testTag(testTag),
    ) {
        Icon(
            imageVector = Icons.Outlined.Info,
            contentDescription = contentDescription,
            tint = studio.sky,
            modifier = Modifier.size(20.dp),
        )
    }

    if (showDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    entries.forEach { entry ->
                        Surface(
                            onClick = {
                                if (onInsertTag != null) {
                                    onInsertTag(entry.tagPrefix)
                                    showDialog = false
                                }
                            },
                            enabled = onInsertTag != null,
                            color = studio.surfaceElevated,
                            border = BorderStroke(1.dp, studio.border),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Surface(
                                        color = studio.skyContainer,
                                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.4f)),
                                        shape = MaterialTheme.shapes.extraSmall,
                                    ) {
                                        Text(
                                            text = entry.tagPrefix,
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            color = studio.sky,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                    Text(
                                        text = entry.example,
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        ),
                                        color = studio.emerald,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = entry.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Text(
                        text = if (onInsertTag != null) {
                            "Combine multiple tags freely and wrap multi-word values in quotes. Tap any tag above to insert it."
                        } else {
                            "Combine multiple tags freely and wrap multi-word values in quotes (e.g. writer:\"Max Martin\" genre:pop)."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Got it", color = studio.emerald)
                }
            },
        )
    }
}
