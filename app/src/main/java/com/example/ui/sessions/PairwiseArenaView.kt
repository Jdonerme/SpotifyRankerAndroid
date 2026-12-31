package com.example.ui.sessions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.TrackEloEntity
import com.example.domain.ComparisonOutcome
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchup
import com.example.domain.formatCappedPlayCount
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.SnippetErrorBanner
import com.example.ui.components.SnippetPlayIconButton
import com.example.ui.components.SnippetPlaybackState
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.components.openSpotifyExternalUrl
import com.example.ui.rankings.TrackDetailBottomSheet
import com.example.ui.rankings.TrackDetailSnapshot
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Beli-style Head-to-Head Pairwise Comparison Arena used by both:
 * - Free-Play "Quick Compare" (70/20/10 + RD matchmaking, unlimited, 0 API calls)
 * - Listening Session Bursts (5-8 blended in-session + library anchor matchups)
 */
@Composable
fun PairwiseArenaView(
    arena: ArenaState,
    snippetState: SnippetPlaybackState = SnippetPlaybackState(),
    tierDisplayLabels: Map<Int, String> = emptyMap(),
    tierCounts: Map<Int, Int> = emptyMap(),
    tierCount: Int = 4,
    isSinglePlaylistMode: Boolean = false,
    onSwitchQuickCompareScope: (QuickCompareScope) -> Unit = {},
    onVote: (ComparisonOutcome) -> Unit,
    onSkip: () -> Unit,
    onUndo: () -> Unit,
    onToggleSnippet: (TrackEloEntity) -> Unit = {},
    onStopSnippet: () -> Unit = {},
    onExit: () -> Unit,
    onViewRankings: () -> Unit,
    onOrderSessionList: () -> Unit = {},
    onLoadTrackDetail: (suspend (TrackEloEntity) -> TrackDetailSnapshot?)? = null,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val context = LocalContext.current
    var inspectedTrack by remember { mutableStateOf<TrackEloEntity?>(null) }
    var detailSnapshot by remember { mutableStateOf<TrackDetailSnapshot?>(null) }

    LaunchedEffect(inspectedTrack?.trackId, arena.comparisonsInRun) {
        val target = inspectedTrack
        if (target != null && onLoadTrackDetail != null) {
            detailSnapshot = onLoadTrackDetail(target)
        } else {
            detailSnapshot = null
        }
    }

    detailSnapshot?.let { snap ->
        TrackDetailBottomSheet(
            row = snap.row,
            showTierBadge = !isSinglePlaylistMode,
            showLocateAction = false,
            showRankAction = false,
            canRankSong = false,
            recentBoostWindowDays = snap.recentBoostWindowDays,
            earFatigueWindowDays = snap.earFatigueWindowDays,
            recentForm = snap.recentForm,
            onLocateClick = {},
            onDismiss = {
                inspectedTrack = null
                detailSnapshot = null
            },
        )
    }

    DisposableEffect(Unit) {
        onDispose { onStopSnippet() }
    }

    BackHandler(onBack = onExit)

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("pairwise_arena_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top Arena Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    val modeTitle = when (arena.mode) {
                        ActiveRankingMode.QUICK_COMPARE -> {
                            val scopeSuffix = when (val scope = arena.quickCompareScope) {
                                QuickCompareScope.AllTiers -> " · All Tiers"
                                QuickCompareScope.SameTierOnly -> " · Within Same Tier"
                                is QuickCompareScope.SpecificTier ->
                                    " · ${tierDisplayLabels[scope.tier] ?: "Tier ${scope.tier}"}"
                            }
                            "Quick Compare$scopeSuffix"
                        }
                        ActiveRankingMode.SESSION_BURST -> {
                            val total = arena.sessionQueue.size.coerceAtLeast(1)
                            val shownIdx = (arena.queueIndex + 1).coerceAtMost(total)
                            "Session Burst · $shownIdx / $total"
                        }
                        else -> "Pairwise Arena"
                    }
                    Text(
                        text = modeTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (onLoadTrackDetail != null) {
                            "${arena.comparisonsInRun} votes · Tap to pick · Hold for details"
                        } else {
                            "${arena.comparisonsInRun} votes recorded · Tap your preferred track"
                        },
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                IconButton(
                    onClick = onExit,
                    modifier = Modifier.testTag("arena_close_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Exit comparison arena",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // In-Arena Quick Compare Scope Switcher (switch between All / Same-Tier / Tier 1..4 on the fly)
            if (arena.mode == ActiveRankingMode.QUICK_COMPARE && !isSinglePlaylistMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = arena.quickCompareScope == QuickCompareScope.AllTiers,
                        onClick = { onSwitchQuickCompareScope(QuickCompareScope.AllTiers) },
                        label = { Text("All Tiers", style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.emeraldContainer,
                            selectedLabelColor = studio.emerald,
                        ),
                        modifier = Modifier.testTag("arena_scope_all"),
                    )
                    FilterChip(
                        selected = arena.quickCompareScope == QuickCompareScope.SameTierOnly,
                        onClick = { onSwitchQuickCompareScope(QuickCompareScope.SameTierOnly) },
                        label = { Text("Same Tier Only", style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.skyContainer,
                            selectedLabelColor = studio.sky,
                        ),
                        modifier = Modifier.testTag("arena_scope_same_tier"),
                    )
                    for (tier in 1..tierCount.coerceIn(1, 4)) {
                        if ((tierCounts[tier] ?: 0) < 2) continue
                        val targetScope = QuickCompareScope.SpecificTier(tier)
                        FilterChip(
                            selected = arena.quickCompareScope == targetScope,
                            onClick = { onSwitchQuickCompareScope(targetScope) },
                            label = {
                                Text(
                                    tierDisplayLabels[tier] ?: "Tier $tier",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = studio.emeraldContainer,
                                selectedLabelColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("arena_scope_tier_$tier"),
                        )
                    }
                }
            }

            // Progress bar for fixed-length Session Bursts
            if (arena.mode == ActiveRankingMode.SESSION_BURST && arena.sessionQueue.isNotEmpty()) {
                val fraction = (arena.queueIndex.toFloat() / arena.sessionQueue.size.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    color = studio.emerald,
                    trackColor = studio.surfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp),
                )
            }

            // Last Vote Delta Strip
            arena.lastVoteFeedback?.let { fb ->
                StudioCard(
                    containerColor = studio.emeraldContainer,
                    borderColor = studio.emerald.copy(alpha = 0.35f),
                    contentPadding = 10.dp,
                ) {
                    Text(
                        text = buildString {
                            if (fb.isTie) append("Tie · ")
                            append("${fb.trackATitle} ${formatSignedDelta(fb.deltaA)}")
                            if (fb.trackALossShielded) append(" (shielded)")
                            append("  ·  ")
                            append("${fb.trackBTitle} ${formatSignedDelta(fb.deltaB)}")
                            if (fb.trackBLossShielded) append(" (shielded)")
                        },
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.emerald,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Completion Summary or Active Matchup
            val summary = arena.completionSummary
            val matchup = arena.currentMatchup

            if (summary != null) {
                ArenaCompletionCard(
                    summary = summary,
                    canUndo = arena.canUndo,
                    onUndo = onUndo,
                    onOrderSessionList = onOrderSessionList,
                    onDone = onExit,
                    onViewRankings = onViewRankings,
                )
            } else if (matchup != null) {
                // Matchup Category & Elo Gap Strip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val bucketColor = when (matchup.bucket) {
                        MatchupBucket.CROSS_CLUSTER_BRIDGE, MatchupBucket.WITHIN_TIER_SPREAD -> studio.violet
                        MatchupBucket.ANCHOR_CALIBRATION, MatchupBucket.LIBRARY_ANCHOR -> studio.sky
                        MatchupBucket.IN_SESSION_WIDENED -> studio.amber
                        else -> studio.emerald
                    }
                    Text(
                        text = matchup.bucket.label,
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelMedium.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = bucketColor,
                    )
                    Text(
                        text = "Δ ${matchup.eloGap.roundToInt()} Elo",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Track A Card
                MatchupTrackCard(
                    label = "OPTION A",
                    tierLabel = tierDisplayLabels[matchup.trackA.currentTier] ?: "Tier ${matchup.trackA.currentTier}",
                    track = matchup.trackA,
                    recentPlays = arena.trackARecentPlays,
                    earFatigueWindowDays = arena.earFatigueWindowDays,
                    overplayThreshold = arena.overplayThreshold,
                    overplayLossShieldPct = arena.overplayLossShieldPct,
                    isSnippetPlaying = snippetState.isTrackPlaying(matchup.trackA.trackId),
                    isSnippetLoading = snippetState.isTrackLoading(matchup.trackA.trackId),
                    isSnippetUnavailable = snippetState.isTrackUnavailable(matchup.trackA.trackId),
                    snippetProgress = snippetState.progressFor(matchup.trackA.trackId),
                    onToggleSnippet = { onToggleSnippet(matchup.trackA) },
                    onSelect = { onVote(ComparisonOutcome.WINNER_A) },
                    onInspect = onLoadTrackDetail?.let { { inspectedTrack = matchup.trackA } },
                    onOpenSpotify = { openTrackInSpotify(context, matchup.trackA) },
                    testTag = "arena_pick_track_a",
                )

                // Crisp VS Divider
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

                // Track B Card
                MatchupTrackCard(
                    label = "OPTION B",
                    tierLabel = tierDisplayLabels[matchup.trackB.currentTier] ?: "Tier ${matchup.trackB.currentTier}",
                    track = matchup.trackB,
                    recentPlays = arena.trackBRecentPlays,
                    earFatigueWindowDays = arena.earFatigueWindowDays,
                    overplayThreshold = arena.overplayThreshold,
                    overplayLossShieldPct = arena.overplayLossShieldPct,
                    isSnippetPlaying = snippetState.isTrackPlaying(matchup.trackB.trackId),
                    isSnippetLoading = snippetState.isTrackLoading(matchup.trackB.trackId),
                    isSnippetUnavailable = snippetState.isTrackUnavailable(matchup.trackB.trackId),
                    snippetProgress = snippetState.progressFor(matchup.trackB.trackId),
                    onToggleSnippet = { onToggleSnippet(matchup.trackB) },
                    onSelect = { onVote(ComparisonOutcome.WINNER_B) },
                    onInspect = onLoadTrackDetail?.let { { inspectedTrack = matchup.trackB } },
                    onOpenSpotify = { openTrackInSpotify(context, matchup.trackB) },
                    testTag = "arena_pick_track_b",
                )

                val snippetError = snippetState.errorMessage
                if (!snippetError.isNullOrBlank()) {
                    SnippetErrorBanner(message = snippetError)
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Bottom Action Bar: Too Close (Tie), Skip, Undo
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onVote(ComparisonOutcome.TIE) },
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1.2f)
                            .height(48.dp)
                            .testTag("arena_tie_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Balance,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Too Close", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = onSkip,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("arena_skip_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SkipNext,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Skip", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = onUndo,
                        enabled = arena.canUndo,
                        border = BorderStroke(1.dp, if (arena.canUndo) studio.amber.copy(alpha = 0.55f) else studio.border),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("arena_undo_button"),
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MatchupTrackCard(
    label: String,
    tierLabel: String,
    track: TrackEloEntity,
    recentPlays: Int,
    earFatigueWindowDays: Int,
    overplayThreshold: Int,
    overplayLossShieldPct: Double,
    isSnippetPlaying: Boolean,
    isSnippetLoading: Boolean,
    isSnippetUnavailable: Boolean,
    snippetProgress: Float,
    onToggleSnippet: () -> Unit,
    onSelect: () -> Unit,
    onInspect: (() -> Unit)? = null,
    onOpenSpotify: () -> Unit,
    testTag: String,
) {
    val studio = LocalStudioColors.current
    val haptic = LocalHapticFeedback.current
    val isOverplayed = recentPlays > overplayThreshold && overplayLossShieldPct > 0.0
    val isLocalTrack = track.uri.startsWith("spotify:local:") || track.trackId.startsWith("local:")
    val isAudioActive = isSnippetPlaying || isSnippetLoading

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (isAudioActive) 1.5.dp else 1.dp,
            color = if (isAudioActive) studio.emerald.copy(alpha = 0.75f) else studio.borderStrong,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = onSelect,
                onLongClick = onInspect?.let { inspect ->
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        inspect()
                    }
                },
            )
            .testTag(testTag),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$label · $tierLabel",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = studio.emerald,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!isLocalTrack) {
                        SnippetPlayIconButton(
                            trackTitle = track.title,
                            isPlaying = isSnippetPlaying,
                            isLoading = isSnippetLoading,
                            isUnavailable = isSnippetUnavailable,
                            progress = snippetProgress,
                            onClick = onToggleSnippet,
                            testTag = "${testTag}_play_snippet",
                        )
                    }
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

            if (isOverplayed) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.amberContainer,
                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Shield,
                            contentDescription = "Overplay loss shield active",
                            tint = studio.amber,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Played ${formatCappedPlayCount(recentPlays)}× in ${earFatigueWindowDays}d · ${overplayLossShieldPct.roundToInt()}% loss shield active",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = studio.amber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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
                    text = "Elo ${formatElo(track.elo)} · RD ${track.ratingDeviation.roundToInt()} · ${track.matchCount} matches",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Tap to Pick",
                    style = MaterialTheme.typography.labelMedium,
                    color = studio.emerald,
                )
            }
        }
    }
}

@Composable
private fun ArenaCompletionCard(
    summary: ArenaCompletionSummary,
    canUndo: Boolean,
    onUndo: () -> Unit,
    onOrderSessionList: () -> Unit,
    onDone: () -> Unit,
    onViewRankings: () -> Unit,
) {
    val studio = LocalStudioColors.current
    StudioCard(
        borderColor = studio.emerald.copy(alpha = 0.45f),
        contentPadding = 20.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = studio.emerald,
                modifier = Modifier.size(40.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = summary.modeLabel,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${summary.comparisonsDone} pairwise updates saved to Room DB",
                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!summary.topMoverTitle.isNullOrBlank() && summary.topMoverDelta != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Top mover: ${summary.topMoverTitle} (${formatSignedDelta(summary.topMoverDelta)} Elo)",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = studio.emerald,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(modifier = Modifier.height(18.dp))
            Button(
                onClick = onViewRankings,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("arena_done_view_rankings_button"),
            ) {
                Text("View Leaderboard", style = MaterialTheme.typography.labelLarge)
            }
            if (summary.canOrderSessionList) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOrderSessionList,
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.55f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("arena_order_session_list_button"),
                ) {
                    Text(
                        text = if (summary.sessionTrackCount > 0) {
                            "Order Session List (${summary.sessionTrackCount})"
                        } else {
                            "Order Session List"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDone,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("arena_back_to_sessions_button"),
                ) {
                    Text("Back to Rank", style = MaterialTheme.typography.labelLarge)
                }
                if (canUndo) {
                    OutlinedButton(
                        onClick = onUndo,
                        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("arena_completion_undo_button"),
                    ) {
                        Text("Undo Last", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

private fun openTrackInSpotify(context: android.content.Context, track: TrackEloEntity) {
    val cleanId = track.trackId.takeIf { !it.startsWith("spotify:") }
    val url = if (cleanId != null) {
        "https://open.spotify.com/track/$cleanId"
    } else {
        track.uri
    }
    openSpotifyExternalUrl(context, url)
}
