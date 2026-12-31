package com.example.ui.rankings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.SkipNext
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.BinarySearchVote
import com.example.domain.EntityScoreMetrics
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.SnippetErrorBanner
import com.example.ui.components.SnippetPlayIconButton
import com.example.ui.components.SnippetPlaybackState
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.favorites.EntityBinarySearchRankUiState
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

private enum class BinarySearchArtworkKind {
    SONG,
    ALBUM,
    ARTIST,
}

private data class BinarySearchCardModel(
    val title: String,
    val subtitle: String,
    val artworkUrl: String?,
    val artworkKind: BinarySearchArtworkKind,
    val rankLabel: String,
    val openSpotifyUrl: String?,
    val scoreBadgeText: String? = null,
    val scoreDetailText: String? = null,
    val previewTrackId: String? = null,
    val isLocalTrack: Boolean = false,
)

private data class BinarySearchCompletionModel(
    val title: String,
    val subtitle: String,
    val artworkUrl: String?,
    val artworkKind: BinarySearchArtworkKind,
    val oldRank: Int,
    val newRank: Int,
    val newElo: Double,
    val deltaElo: Double,
    val rdBefore: Double,
    val rdAfter: Double,
    val comparisonsCount: Int,
)

/**
 * Focused Beli-style windowed binary search view for placing a specific song at its exact Elo rank.
 */
@Composable
fun BinarySearchRankView(
    state: BinarySearchRankUiState,
    snippetState: SnippetPlaybackState = SnippetPlaybackState(),
    showTierBadge: Boolean,
    onVote: (BinarySearchVote) -> Unit,
    onSkip: () -> Unit = {},
    onUndoStep: () -> Unit,
    onUndoCompleted: () -> Unit,
    onDoneLocate: () -> Unit,
    onCancel: () -> Unit,
    onToggleSnippet: (TrackEloEntity) -> Unit = {},
    onStopSnippet: () -> Unit = {},
    onLoadTrackDetail: (suspend (TrackEloEntity) -> TrackDetailSnapshot?)? = null,
    modifier: Modifier = Modifier,
) {
    DisposableEffect(Unit) {
        onDispose { onStopSnippet() }
    }

    val session = state.session
    val result = state.completionResult
    var inspectedTrack by remember { mutableStateOf<TrackEloEntity?>(null) }
    var detailSnapshot by remember { mutableStateOf<TrackDetailSnapshot?>(null) }

    LaunchedEffect(inspectedTrack?.trackId, session?.steps?.size) {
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
            showTierBadge = showTierBadge,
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

    val targetCard = session?.let {
        BinarySearchCardModel(
            title = it.target.title,
            subtitle = it.target.artist,
            artworkUrl = it.target.albumArtUrl,
            artworkKind = BinarySearchArtworkKind.SONG,
            rankLabel = "Currently #${it.initialGlobalRank}" +
                if (showTierBadge) " · Tier ${it.target.currentTier}" else "",
            openSpotifyUrl = spotifyTrackUrl(it.target),
            previewTrackId = it.target.trackId,
            isLocalTrack = it.target.uri.startsWith("spotify:local:") || it.target.trackId.startsWith("local:"),
        )
    }
    val challengerCard = session?.currentChallenger?.let { challenger ->
        val challengerRank = session.currentChallengerRank ?: 1
        BinarySearchCardModel(
            title = challenger.title,
            subtitle = challenger.artist,
            artworkUrl = challenger.albumArtUrl,
            artworkKind = BinarySearchArtworkKind.SONG,
            rankLabel = "#$challengerRank · Elo ${formatElo(challenger.elo)}" +
                if (showTierBadge) " · Tier ${challenger.currentTier}" else "",
            openSpotifyUrl = spotifyTrackUrl(challenger),
            previewTrackId = challenger.trackId,
            isLocalTrack = challenger.uri.startsWith("spotify:local:") || challenger.trackId.startsWith("local:"),
        )
    }
    val completionModel = result?.let {
        BinarySearchCompletionModel(
            title = it.targetAfter.title,
            subtitle = it.targetAfter.artist,
            artworkUrl = it.targetAfter.albumArtUrl,
            artworkKind = BinarySearchArtworkKind.SONG,
            oldRank = it.oldRank,
            newRank = it.newRank,
            newElo = it.targetAfter.elo,
            deltaElo = it.deltaElo,
            rdBefore = it.targetBefore.ratingDeviation,
            rdAfter = it.targetAfter.ratingDeviation,
            comparisonsCount = it.comparisonsCount,
        )
    }

    SharedBinarySearchRankView(
        itemKindSingular = "Song",
        isPersisting = state.isPersisting,
        errorMessage = state.errorMessage,
        stepNumber = (session?.steps?.size ?: 0) + 1,
        stepsCompleted = session?.steps?.size ?: 0,
        estimatedRemainingSteps = session?.estimatedRemainingSteps ?: 0,
        initialGlobalRank = session?.initialGlobalRank ?: 1,
        progressText = session?.progressText.orEmpty(),
        isGalloping = session?.let { it.isGallopingUp || it.isGallopingDown } == true,
        challengerRank = session?.currentChallengerRank ?: 1,
        targetCard = targetCard,
        challengerCard = challengerCard,
        completion = completionModel,
        canSkip = session?.canSkipChallenger == true,
        canUndoStep = state.canUndoStep,
        canUndoCompleted = state.lastCompletedUndoSnapshot != null,
        snippetState = snippetState,
        onToggleTargetSnippet = session?.target?.let { target -> { onToggleSnippet(target) } },
        onToggleChallengerSnippet = session?.currentChallenger?.let { ch -> { onToggleSnippet(ch) } },
        onInspectTarget = if (onLoadTrackDetail != null && session?.target != null) {
            { inspectedTrack = session.target }
        } else {
            null
        },
        onInspectChallenger = if (onLoadTrackDetail != null && session?.currentChallenger != null) {
            { inspectedTrack = session.currentChallenger }
        } else {
            null
        },
        onVote = onVote,
        onSkip = onSkip,
        onUndoStep = onUndoStep,
        onUndoCompleted = onUndoCompleted,
        onDoneLocate = onDoneLocate,
        onCancel = onCancel,
        modifier = modifier,
    )
}

/**
 * Identical Beli-style windowed binary search view for placing a specific Album or Artist
 * at its exact Elo rank, sharing 100% of the layout and interaction flow with Songs.
 */
@Composable
fun EntityBinarySearchRankView(
    state: EntityBinarySearchRankUiState,
    topSongsByKey: Map<String, List<String>>,
    scoreMetricsByKey: Map<String, EntityScoreMetrics> = emptyMap(),
    onVote: (BinarySearchVote) -> Unit,
    onSkip: () -> Unit = {},
    onUndoStep: () -> Unit,
    onUndoCompleted: () -> Unit,
    onDoneLocate: () -> Unit,
    onCancel: () -> Unit,
    onLoadEntityDetail: (suspend (FavoriteEntityElo) -> com.example.ui.favorites.EntityDetailSnapshot?)? = null,
    modifier: Modifier = Modifier,
) {
    val session = state.session
    val result = state.completionResult
    var inspectedEntity by remember { mutableStateOf<FavoriteEntityElo?>(null) }
    var detailSnapshot by remember { mutableStateOf<com.example.ui.favorites.EntityDetailSnapshot?>(null) }

    LaunchedEffect(inspectedEntity?.entityKey, session?.steps?.size) {
        val target = inspectedEntity
        if (target != null && onLoadEntityDetail != null) {
            detailSnapshot = onLoadEntityDetail(target)
        } else {
            detailSnapshot = null
        }
    }

    detailSnapshot?.let { snap ->
        com.example.ui.favorites.FavoriteEntityDetailBottomSheet(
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
    val entityType = session?.target?.type ?: result?.targetAfter?.type ?: FavoriteEntityType.ALBUM
    val kindSingular = entityType.singularLabel
    val artKind = if (entityType == FavoriteEntityType.ALBUM) {
        BinarySearchArtworkKind.ALBUM
    } else {
        BinarySearchArtworkKind.ARTIST
    }

    fun buildEntitySubtitle(entity: FavoriteEntityElo): String {
        if (entity.type == FavoriteEntityType.ALBUM && entity.subtitle.isNotBlank()) {
            return entity.subtitle
        }
        val songs = topSongsByKey[entity.entityKey].orEmpty()
        if (songs.isNotEmpty()) {
            return songs.take(2).joinToString(" · ")
        }
        return if (entity.rankedSongCount > 0) {
            "${entity.rankedSongCount} library songs · avg ${entity.avgSongElo.roundToInt()}"
        } else if (entity.inPlaylist) {
            "In Favorite ${entity.type.pluralLabel} Playlist"
        } else {
            "Library Candidate"
        }
    }

    fun buildEntityBadgeSuffix(entity: FavoriteEntityElo): String =
        if (entity.inPlaylist) {
            val pos = entity.playlistPosition?.let { " #${it + 1}" } ?: ""
            " · Playlist$pos"
        } else {
            " · Candidate"
        }

    fun buildScoreBadge(entity: FavoriteEntityElo): Pair<String, String>? {
        val metrics = scoreMetricsByKey[entity.entityKey] ?: return null
        return if (metrics.hasLibrarySongs) {
            metrics.formatCompareScoreBadge(entity.type) to metrics.formatCompareSongDetail(entity.type)
        } else {
            null
        }
    }

    val targetCard = session?.let {
        val scoreInfo = buildScoreBadge(it.target)
        BinarySearchCardModel(
            title = it.target.displayName,
            subtitle = buildEntitySubtitle(it.target),
            artworkUrl = it.target.artworkUrl,
            artworkKind = artKind,
            rankLabel = "Currently #${it.initialGlobalRank}${buildEntityBadgeSuffix(it.target)}",
            openSpotifyUrl = spotifyRepresentativeTrackUrl(it.target),
            scoreBadgeText = scoreInfo?.first,
            scoreDetailText = scoreInfo?.second,
        )
    }
    val challengerCard = session?.currentChallenger?.let { challenger ->
        val challengerRank = session.currentChallengerRank ?: 1
        val scoreInfo = buildScoreBadge(challenger)
        BinarySearchCardModel(
            title = challenger.displayName,
            subtitle = buildEntitySubtitle(challenger),
            artworkUrl = challenger.artworkUrl,
            artworkKind = artKind,
            rankLabel = "#$challengerRank · Elo ${formatElo(challenger.elo)}${buildEntityBadgeSuffix(challenger)}",
            openSpotifyUrl = spotifyRepresentativeTrackUrl(challenger),
            scoreBadgeText = scoreInfo?.first,
            scoreDetailText = scoreInfo?.second,
        )
    }
    val completionModel = result?.let {
        BinarySearchCompletionModel(
            title = it.targetAfter.displayName,
            subtitle = buildEntitySubtitle(it.targetAfter),
            artworkUrl = it.targetAfter.artworkUrl,
            artworkKind = artKind,
            oldRank = it.oldRank,
            newRank = it.newRank,
            newElo = it.targetAfter.elo,
            deltaElo = it.deltaElo,
            rdBefore = it.targetBefore.ratingDeviation,
            rdAfter = it.targetAfter.ratingDeviation,
            comparisonsCount = it.comparisonsCount,
        )
    }

    SharedBinarySearchRankView(
        itemKindSingular = kindSingular,
        isPersisting = state.isPersisting,
        errorMessage = state.errorMessage,
        stepNumber = (session?.steps?.size ?: 0) + 1,
        stepsCompleted = session?.steps?.size ?: 0,
        estimatedRemainingSteps = session?.estimatedRemainingSteps ?: 0,
        initialGlobalRank = session?.initialGlobalRank ?: 1,
        progressText = session?.progressText.orEmpty(),
        isGalloping = session?.let { it.isGallopingUp || it.isGallopingDown } == true,
        challengerRank = session?.currentChallengerRank ?: 1,
        targetCard = targetCard,
        challengerCard = challengerCard,
        completion = completionModel,
        canSkip = session?.canSkipChallenger == true,
        canUndoStep = state.canUndoStep,
        canUndoCompleted = state.lastCompletedUndoSnapshot != null,
        onInspectTarget = if (onLoadEntityDetail != null && session?.target != null) {
            { inspectedEntity = session.target }
        } else {
            null
        },
        onInspectChallenger = if (onLoadEntityDetail != null && session?.currentChallenger != null) {
            { inspectedEntity = session.currentChallenger }
        } else {
            null
        },
        onVote = onVote,
        onSkip = onSkip,
        onUndoStep = onUndoStep,
        onUndoCompleted = onUndoCompleted,
        onDoneLocate = onDoneLocate,
        onCancel = onCancel,
        modifier = modifier,
    )
}

@Composable
private fun SharedBinarySearchRankView(
    itemKindSingular: String,
    isPersisting: Boolean,
    errorMessage: String?,
    stepNumber: Int,
    stepsCompleted: Int,
    estimatedRemainingSteps: Int,
    initialGlobalRank: Int,
    progressText: String,
    isGalloping: Boolean,
    challengerRank: Int,
    targetCard: BinarySearchCardModel?,
    challengerCard: BinarySearchCardModel?,
    completion: BinarySearchCompletionModel?,
    canSkip: Boolean,
    canUndoStep: Boolean,
    canUndoCompleted: Boolean,
    snippetState: SnippetPlaybackState? = null,
    onToggleTargetSnippet: (() -> Unit)? = null,
    onToggleChallengerSnippet: (() -> Unit)? = null,
    onInspectTarget: (() -> Unit)? = null,
    onInspectChallenger: (() -> Unit)? = null,
    onVote: (BinarySearchVote) -> Unit,
    onSkip: () -> Unit,
    onUndoStep: () -> Unit,
    onUndoCompleted: () -> Unit,
    onDoneLocate: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = !isPersisting) {
        if (completion != null) {
            onDoneLocate()
        } else {
            onCancel()
        }
    }

    val studio = LocalStudioColors.current
    val context = LocalContext.current
    val lowerKind = itemKindSingular.lowercase()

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
                        onClick = { if (completion != null) onDoneLocate() else onCancel() },
                        enabled = !isPersisting,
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
                            text = "Rank This $itemKindSingular",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (completion != null) {
                                "Placement complete · ${completion.comparisonsCount} comparison${if (completion.comparisonsCount == 1) "" else "s"}"
                            } else if (targetCard != null) {
                                "Step $stepNumber · ~$estimatedRemainingSteps left"
                            } else {
                                "Binary search insertion"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.emerald,
                        )
                    }
                }

                if (completion == null) {
                    OutlinedButton(
                        onClick = onCancel,
                        enabled = !isPersisting,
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
            if (!errorMessage.isNullOrBlank()) {
                StudioCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                    contentPadding = 12.dp,
                ) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            if (isPersisting) {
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
            } else if (completion != null) {
                BinarySearchCompletionCard(
                    result = completion,
                    canUndo = canUndoCompleted,
                    onDoneLocate = onDoneLocate,
                    onUndoCompleted = onUndoCompleted,
                )
            } else if (targetCard != null && challengerCard != null) {
                // Progress Banner
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = studio.surfaceElevated,
                    border = BorderStroke(
                        1.dp,
                        if (isGalloping) studio.sky.copy(alpha = 0.45f) else studio.emerald.copy(alpha = 0.35f),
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
                                text = progressText,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (isGalloping) studio.sky else studio.emerald,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Started #$initialGlobalRank",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val totalEst = (stepsCompleted + estimatedRemainingSteps).coerceAtLeast(1)
                        LinearProgressIndicator(
                            progress = { (stepsCompleted.toFloat() / totalEst.toFloat()).coerceIn(0.06f, 0.96f) },
                            color = if (isGalloping) studio.sky else studio.emerald,
                            trackColor = studio.border,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                Text(
                    text = if (onInspectTarget != null || onInspectChallenger != null) {
                        "Which $lowerKind do you prefer right now? Hold a card for details."
                    } else {
                        "Which $lowerKind do you prefer right now?"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Target Card
                BinarySearchCandidateCard(
                    badgeText = "RANKING THIS ${itemKindSingular.uppercase()}",
                    badgeColor = studio.emerald,
                    borderColor = studio.emerald.copy(alpha = 0.55f),
                    model = targetCard,
                    snippetState = snippetState,
                    onToggleSnippet = onToggleTargetSnippet,
                    onSelect = { onVote(BinarySearchVote.PREFER_TARGET) },
                    onInspect = onInspectTarget,
                    onOpenSpotify = targetCard.openSpotifyUrl?.let { url ->
                        { openSpotifyUrlExternal(context, url) }
                    },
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
                BinarySearchCandidateCard(
                    badgeText = "BENCHMARK #$challengerRank",
                    badgeColor = studio.sky,
                    borderColor = studio.borderStrong,
                    model = challengerCard,
                    snippetState = snippetState,
                    onToggleSnippet = onToggleChallengerSnippet,
                    onSelect = { onVote(BinarySearchVote.PREFER_CHALLENGER) },
                    onInspect = onInspectChallenger,
                    onOpenSpotify = challengerCard.openSpotifyUrl?.let { url ->
                        { openSpotifyUrlExternal(context, url) }
                    },
                    testTag = "binary_rank_pick_challenger",
                )

                val snippetError = snippetState?.errorMessage
                if (!snippetError.isNullOrBlank()) {
                    SnippetErrorBanner(message = snippetError)
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Action Row: Too Close (Tie) + Skip Benchmark + Undo Step
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onVote(BinarySearchVote.TIE) },
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1.15f)
                            .height(48.dp)
                            .testTag("binary_rank_tie_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Balance,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Too Close", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = onSkip,
                        enabled = canSkip,
                        border = BorderStroke(1.dp, if (canSkip) studio.borderStrong else studio.border),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(0.95f)
                            .height(48.dp)
                            .testTag("binary_rank_skip_button"),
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
                        onClick = onUndoStep,
                        enabled = canUndoStep,
                        border = BorderStroke(1.dp, if (canUndoStep) studio.amber.copy(alpha = 0.55f) else studio.border),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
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
private fun BinarySearchArtwork(
    artworkUrl: String?,
    kind: BinarySearchArtworkKind,
    title: String,
    size: Dp,
) {
    val studio = LocalStudioColors.current
    if (kind == BinarySearchArtworkKind.SONG) {
        AlbumArtworkThumbnail(
            imageUrl = artworkUrl,
            contentDescription = "$title artwork",
            size = size,
        )
        return
    }
    val shape = if (kind == BinarySearchArtworkKind.ALBUM) {
        RoundedCornerShape(10.dp)
    } else {
        RoundedCornerShape(18.dp)
    }
    var loadFailed by remember(artworkUrl) { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(studio.surfaceElevated),
        contentAlignment = Alignment.Center,
    ) {
        if (!artworkUrl.isNullOrBlank()) {
            AsyncImage(
                model = artworkUrl,
                contentDescription = "$title artwork",
                contentScale = ContentScale.Crop,
                onSuccess = { loadFailed = false },
                onError = { loadFailed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (artworkUrl.isNullOrBlank() || loadFailed) {
            Icon(
                imageVector = if (kind == BinarySearchArtworkKind.ALBUM) Icons.Outlined.Album else Icons.Outlined.Person,
                contentDescription = if (artworkUrl.isNullOrBlank()) "$title placeholder" else null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.45f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BinarySearchCandidateCard(
    badgeText: String,
    badgeColor: Color,
    borderColor: Color,
    model: BinarySearchCardModel,
    snippetState: SnippetPlaybackState?,
    onToggleSnippet: (() -> Unit)?,
    onSelect: () -> Unit,
    onInspect: (() -> Unit)? = null,
    onOpenSpotify: (() -> Unit)?,
    testTag: String,
) {
    val studio = LocalStudioColors.current
    val haptic = LocalHapticFeedback.current
    val previewId = model.previewTrackId
    val canShowSnippet = previewId != null && !model.isLocalTrack && snippetState != null && onToggleSnippet != null
    val isSnippetPlaying = previewId != null && snippetState?.isTrackPlaying(previewId) == true
    val isSnippetLoading = previewId != null && snippetState?.isTrackLoading(previewId) == true
    val isSnippetUnavailable = previewId != null && snippetState?.isTrackUnavailable(previewId) == true
    val snippetProgress = if (previewId != null) snippetState?.progressFor(previewId) ?: 0f else 0f
    val isAudioActive = canShowSnippet && (isSnippetPlaying || isSnippetLoading)
    val accentContainer = if (badgeColor == studio.sky) studio.skyContainer else studio.emeraldContainer

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (isAudioActive) 1.5.dp else 1.dp,
            color = if (isAudioActive) badgeColor.copy(alpha = 0.8f) else borderColor,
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (canShowSnippet) {
                        SnippetPlayIconButton(
                            trackTitle = model.title,
                            isPlaying = isSnippetPlaying,
                            isLoading = isSnippetLoading,
                            isUnavailable = isSnippetUnavailable,
                            progress = snippetProgress,
                            accentColor = badgeColor,
                            accentContainerColor = accentContainer,
                            onClick = onToggleSnippet,
                            testTag = "${testTag}_play_snippet",
                        )
                    }
                    if (onOpenSpotify != null) {
                        IconButton(
                            onClick = onOpenSpotify,
                            modifier = Modifier.testTag("${testTag}_open_spotify"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                contentDescription = "Open ${model.title} in Spotify",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                BinarySearchArtwork(
                    artworkUrl = model.artworkUrl,
                    kind = model.artworkKind,
                    title = model.title,
                    size = 64.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = model.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (model.subtitle.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = model.subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!model.scoreBadgeText.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(5.dp))
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.testTag("${testTag}_score_badge"),
                        ) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = studio.skyContainer,
                            ) {
                                Text(
                                    text = model.scoreBadgeText,
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = studio.sky,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                            if (!model.scoreDetailText.isNullOrBlank()) {
                                Surface(
                                    shape = MaterialTheme.shapes.extraSmall,
                                    color = studio.surfaceElevated,
                                ) {
                                    Text(
                                        text = model.scoreDetailText,
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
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
                    text = model.rankLabel,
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
    result: BinarySearchCompletionModel,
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
                BinarySearchArtwork(
                    artworkUrl = result.artworkUrl,
                    kind = result.artworkKind,
                    title = result.title,
                    size = 56.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = result.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (result.subtitle.isNotBlank()) {
                        Text(
                            text = result.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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
                    value = formatElo(result.newElo),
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
                    value = "${result.rdBefore.roundToInt()} → ${result.rdAfter.roundToInt()}",
                    accentColor = studio.sky,
                    infoTooltip = MetricDefinitions.RD,
                    infoTitle = "Rating Deviation (RD)",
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

private fun spotifyTrackUrl(track: TrackEloEntity): String? {
    val cleanId = track.trackId
    if (track.uri.startsWith("spotify:local:") || cleanId.startsWith("local:") || cleanId.isBlank()) return null
    return "https://open.spotify.com/track/$cleanId"
}

private fun spotifyRepresentativeTrackUrl(entity: FavoriteEntityElo): String? {
    val trackId = entity.representativeTrackId?.takeIf { it.isNotBlank() } ?: return null
    if (trackId.startsWith("local:") || entity.representativeTrackUri?.startsWith("spotify:local:") == true) {
        return null
    }
    return "https://open.spotify.com/track/$trackId"
}

private fun openSpotifyUrlExternal(context: Context, rawUrl: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
