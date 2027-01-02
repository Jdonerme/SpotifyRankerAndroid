package com.example.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.TrackEloEntity
import com.example.domain.CreditRoleFilter
import com.example.domain.CreditSortMode
import com.example.domain.CreditStatsRow
import com.example.domain.EraStatsRow
import com.example.domain.GenreSortMode
import com.example.domain.GenreStatsRow
import com.example.domain.LibraryStatsSnapshot
import com.example.domain.MetadataEnrichmentState
import com.example.domain.MoverTimeWindow
import com.example.domain.PeakTrackRecord
import com.example.domain.TasteQuadrant
import com.example.domain.TrackMoverRecord
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.InlineInfoTooltipIcon
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.rankings.TrackDetailBottomSheet
import com.example.ui.rankings.TrackDetailSnapshot
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private enum class StatsSubTab(val label: String, val testTag: String) {
    OVERVIEW("Overview", "stats_subtab_overview"),
    GENRES_ERAS("Genres", "stats_subtab_genres"),
    CREDITS("Writers", "stats_subtab_credits"),
    PEAKS_ACTIVITY("Peaks", "stats_subtab_peaks"),
    LOOKUP("Lookup", "stats_subtab_lookup"),
}

private enum class PeaksFilterMode(val label: String) {
    HALL_OF_FAME("All-Time Peaks"),
    CLIMBERS("Rising"),
    FALLERS("Falling"),
}

@Composable
fun StatsScreen(
    viewModel: StatsViewModel,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val bannerMessage by viewModel.statusBanner.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var activeSubTab by rememberSaveable { mutableStateOf(StatsSubTab.OVERVIEW) }
    var lookupQuery by rememberSaveable { mutableStateOf("") }
    var lookupCategory by rememberSaveable { mutableStateOf(StatsLookupCategory.ALL) }
    var genreSortMode by rememberSaveable { mutableStateOf(GenreSortMode.GENRE_SCORE) }
    var creditRoleFilter by rememberSaveable { mutableStateOf(CreditRoleFilter.SONGWRITERS) }
    var creditSortMode by rememberSaveable { mutableStateOf(CreditSortMode.CREDIT_SCORE) }
    var creditBehindTheScenesOnly by rememberSaveable { mutableStateOf(true) }
    var activeQuadrant by rememberSaveable { mutableStateOf(TasteQuadrant.HIDDEN_GEMS) }
    var peaksFilter by rememberSaveable { mutableStateOf(PeaksFilterMode.HALL_OF_FAME) }
    var moverWindow by rememberSaveable { mutableStateOf(MoverTimeWindow.LAST_30D) }
    var userChoseMoverWindow by rememberSaveable { mutableStateOf(false) }

    var inspectedGenre by remember { mutableStateOf<GenreStatsRow?>(null) }
    var inspectedCredit by remember { mutableStateOf<CreditStatsRow?>(null) }
    var inspectedEra by remember { mutableStateOf<EraStatsRow?>(null) }
    var showEnrichDialog by remember { mutableStateOf(false) }
    var showCreditsEnrichDialog by remember { mutableStateOf(false) }

    var inspectedTrack by remember { mutableStateOf<TrackEloEntity?>(null) }
    var trackDetailSnapshot by remember { mutableStateOf<TrackDetailSnapshot?>(null) }
    var inspectedEntity by remember { mutableStateOf<FavoriteEntityElo?>(null) }
    var entityDetailSnapshot by remember { mutableStateOf<EntityStatsDetailSnapshot?>(null) }
    var editingGenresForTrack by remember { mutableStateOf<TrackEloEntity?>(null) }

    LaunchedEffect(bannerMessage) {
        val msg = bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearStatusBanner()
    }

    fun openTrackDetail(track: TrackEloEntity) {
        inspectedTrack = track
        trackDetailSnapshot = null
        scope.launch {
            trackDetailSnapshot = viewModel.loadTrackDetail(track)
        }
    }

    fun openEntityDetail(entity: FavoriteEntityElo) {
        inspectedEntity = entity
        entityDetailSnapshot = null
        scope.launch {
            entityDetailSnapshot = viewModel.loadEntityStatsDetail(entity)
        }
    }

    val snapshot = state.snapshot

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .align(Alignment.TopCenter),
        ) {
            // Header + Top-Bar Settings Gear
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Stats",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (snapshot.totalTracks > 0) {
                            "${snapshot.totalTracks} songs · Median ${snapshot.medianElo.roundToInt()} Elo"
                        } else {
                            "Library taste analytics & career peaks"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { activeSubTab = StatsSubTab.LOOKUP },
                        modifier = Modifier.testTag("stats_top_search_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = "Look up song, album, or artist stats",
                            tint = if (activeSubTab == StatsSubTab.LOOKUP) {
                                studio.emerald
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    IconButton(
                        onClick = onNavigateToSettings,
                        modifier = Modifier.testTag("top_bar_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 5-Pill Segmented Sub-Tab Switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatsSubTab.entries.forEach { tab ->
                    val selected = activeSubTab == tab
                    Surface(
                        onClick = { activeSubTab = tab },
                        color = if (selected) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) studio.emerald.copy(alpha = 0.6f) else studio.border,
                        ),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag(tab.testTag),
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = if (selected) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            val hasAnyCatalogData = snapshot.totalTracks > 0 || state.hasFavoriteEntities
            if (!hasAnyCatalogData && !state.isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    StudioCard {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.BarChart,
                                contentDescription = null,
                                tint = studio.muted,
                                modifier = Modifier.size(36.dp),
                            )
                            Text(
                                text = "No Library Stats Yet",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Seed your Spotify playlists in Settings and complete a few rankings to unlock genre scores, career peaks, and Elo charts.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else if (activeSubTab == StatsSubTab.LOOKUP) {
                val lookupCatalog by viewModel.lookupCatalog.collectAsStateWithLifecycle()
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("stats_main_list"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    statsLookupItems(
                        catalog = lookupCatalog,
                        query = lookupQuery,
                        category = lookupCategory,
                        onQueryChange = { lookupQuery = it },
                        onCategoryChange = { lookupCategory = it },
                        onTrackClick = ::openTrackDetail,
                        onEntityClick = ::openEntityDetail,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("stats_main_list"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (activeSubTab) {
                        StatsSubTab.OVERVIEW -> {
                            item(key = "hero_snapshot") {
                                HeroTasteSnapshotCard(snapshot = snapshot)
                            }
                            item(key = "elo_histogram") {
                                EloDistributionCard(snapshot = snapshot)
                            }
                            item(key = "quadrant_card") {
                                TasteQuadrantCard(
                                    snapshot = snapshot,
                                    activeQuadrant = activeQuadrant,
                                    onSelectQuadrant = { activeQuadrant = it },
                                    onTrackClick = ::openTrackDetail,
                                )
                            }
                        }

                        StatsSubTab.GENRES_ERAS -> {
                            item(key = "metadata_enrich_banner") {
                                MetadataEnrichCard(
                                    snapshot = snapshot,
                                    enrichment = state.enrichment,
                                    onOpenEnrichDialog = { showEnrichDialog = true },
                                    onCancelEnrich = { viewModel.cancelMetadataEnrichment() },
                                    onResumeEnrich = { viewModel.resumeMetadataEnrichment() },
                                )
                            }
                            item(key = "top_genres_card") {
                                TopGenresLeaderboardCard(
                                    genres = snapshot.genreRows,
                                    sortMode = genreSortMode,
                                    onSelectSortMode = { genreSortMode = it },
                                    onSelectGenre = { inspectedGenre = it },
                                )
                            }
                            item(key = "era_card") {
                                ReleaseEraCard(
                                    eras = snapshot.eraRows,
                                    datedCount = snapshot.releaseYearTracksCount,
                                    totalCount = snapshot.totalTracks,
                                    selectedDecade = inspectedEra?.decadeStart,
                                    onSelectEra = { inspectedEra = it },
                                )
                            }
                        }

                        StatsSubTab.CREDITS -> {
                            item(key = "credits_enrich_banner") {
                                CreditsEnrichCard(
                                    snapshot = snapshot,
                                    enrichment = state.creditsEnrichment,
                                    onOpenDialog = { showCreditsEnrichDialog = true },
                                    onCancel = { viewModel.cancelCreditsEnrichment() },
                                    onResume = { viewModel.resumeCreditsEnrichment() },
                                )
                            }
                            item(key = "top_credits_card") {
                                TopCreditsLeaderboardCard(
                                    snapshot = snapshot,
                                    roleFilter = creditRoleFilter,
                                    sortMode = creditSortMode,
                                    behindTheScenesOnly = creditBehindTheScenesOnly,
                                    onSelectRoleFilter = { creditRoleFilter = it },
                                    onSelectSortMode = { creditSortMode = it },
                                    onToggleBehindTheScenes = { creditBehindTheScenesOnly = it },
                                    onSelectCredit = { inspectedCredit = it },
                                )
                            }
                        }

                        StatsSubTab.PEAKS_ACTIVITY -> {
                            item(key = "peaks_card") {
                                val effectiveWindow = if (userChoseMoverWindow) {
                                    moverWindow
                                } else {
                                    // Smart default: prefer 30d if active, else 90d, else All-Time
                                    val w30 = snapshot.moversByWindow[MoverTimeWindow.LAST_30D]
                                    val w90 = snapshot.moversByWindow[MoverTimeWindow.LAST_90D]
                                    when {
                                        w30 != null && (w30.risers.isNotEmpty() || w30.fallers.isNotEmpty()) -> MoverTimeWindow.LAST_30D
                                        w90 != null && (w90.risers.isNotEmpty() || w90.fallers.isNotEmpty()) -> MoverTimeWindow.LAST_90D
                                        else -> MoverTimeWindow.ALL_TIME
                                    }
                                }
                                CareerPeaksCard(
                                    snapshot = snapshot,
                                    filterMode = peaksFilter,
                                    moverWindow = effectiveWindow,
                                    onSelectFilter = { peaksFilter = it },
                                    onSelectMoverWindow = {
                                        moverWindow = it
                                        userChoseMoverWindow = true
                                    },
                                    onTrackClick = ::openTrackDetail,
                                )
                            }
                            item(key = "activity_card") {
                                ActivityAndUpsetCard(
                                    snapshot = snapshot,
                                    onTrackClick = ::openTrackDetail,
                                )
                            }
                        }

                        StatsSubTab.LOOKUP -> Unit
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(16.dp),
        )
    }

    inspectedGenre?.let { genre ->
        val freshGenre = snapshot.genreRows.firstOrNull { it.genreName.equals(genre.genreName, ignoreCase = true) } ?: genre
        GenreDetailBottomSheet(
            genre = freshGenre,
            onTrackClick = { track ->
                inspectedGenre = null
                openTrackDetail(track)
            },
            onDismiss = { inspectedGenre = null },
        )
    }

    inspectedEra?.let { era ->
        EraDetailBottomSheet(
            era = era,
            onTrackClick = { track ->
                inspectedEra = null
                openTrackDetail(track)
            },
            onDismiss = { inspectedEra = null },
        )
    }

    inspectedCredit?.let { credit ->
        val pool = when (creditRoleFilter) {
            CreditRoleFilter.SONGWRITERS ->
                if (creditBehindTheScenesOnly) snapshot.behindTheScenesSongwriterRows else snapshot.songwriterRows
            CreditRoleFilter.PRODUCERS ->
                if (creditBehindTheScenesOnly) snapshot.behindTheScenesProducerRows else snapshot.producerRows
            CreditRoleFilter.ALL_CREDITS ->
                if (creditBehindTheScenesOnly) snapshot.behindTheScenesAllCreditRows else snapshot.allCreditRows
        }
        val freshCredit = pool.firstOrNull { it.personName.equals(credit.personName, ignoreCase = true) } ?: credit
        CreditDetailBottomSheet(
            credit = freshCredit,
            onTrackClick = { track ->
                inspectedCredit = null
                openTrackDetail(track)
            },
            onDismiss = { inspectedCredit = null },
        )
    }

    if (showCreditsEnrichDialog) {
        CreditsEnrichDialog(
            uncheckedCount = (snapshot.totalTracks - snapshot.creditsCheckedTracksCount).coerceAtLeast(0),
            checkedCount = snapshot.creditsCheckedTracksCount,
            onStart = { forceRefresh ->
                showCreditsEnrichDialog = false
                viewModel.startCreditsEnrichment(forceRefresh = forceRefresh)
            },
            onClearCredits = {
                showCreditsEnrichDialog = false
                viewModel.clearSongCredits()
            },
            onDismiss = { showCreditsEnrichDialog = false },
        )
    }

    if (showEnrichDialog) {
        MetadataEnrichDialog(
            untaggedCount = (snapshot.totalTracks - snapshot.taggedTracksCount).coerceAtLeast(0),
            totalCount = snapshot.totalTracks,
            onStart = { includeMb, forceRefresh ->
                showEnrichDialog = false
                viewModel.startMetadataEnrichment(
                    includeMusicBrainz = includeMb,
                    forceRefreshUnlocked = forceRefresh,
                )
            },
            onClearAutoTagged = {
                showEnrichDialog = false
                viewModel.clearAutoTaggedGenres()
            },
            onDismiss = { showEnrichDialog = false },
        )
    }

    val activeEntityDetail = entityDetailSnapshot
    if (inspectedEntity != null && activeEntityDetail != null) {
        EntityStatsDetailBottomSheet(
            snapshot = activeEntityDetail,
            onTrackClick = { track ->
                inspectedEntity = null
                entityDetailSnapshot = null
                openTrackDetail(track)
            },
            onDismiss = {
                inspectedEntity = null
                entityDetailSnapshot = null
            },
        )
    }

    val activeDetail = trackDetailSnapshot
    if (inspectedTrack != null && activeDetail != null) {
        TrackDetailBottomSheet(
            row = activeDetail.row,
            showTierBadge = state.showTierBadges,
            showLocateAction = false,
            showRankAction = false,
            showStatsInsights = true,
            recentBoostWindowDays = activeDetail.recentBoostWindowDays,
            earFatigueWindowDays = activeDetail.earFatigueWindowDays,
            recentForm = activeDetail.recentForm,
            onEditGenresClick = { editingGenresForTrack = activeDetail.row.entity },
            onLocateClick = {},
            onDismiss = {
                inspectedTrack = null
                trackDetailSnapshot = null
            },
        )
    }

    editingGenresForTrack?.let { target ->
        GenreEditorDialog(
            track = target,
            suggestedGenres = state.suggestedGenres,
            onSave = { genres, applyToArtist ->
                editingGenresForTrack = null
                viewModel.saveManualGenres(
                    trackId = target.trackId,
                    genres = genres,
                    applyToArtist = applyToArtist,
                ) {
                    if (inspectedTrack?.trackId == target.trackId) {
                        scope.launch {
                            trackDetailSnapshot = viewModel.loadTrackDetail(target)
                        }
                    }
                }
            },
            onDismiss = { editingGenresForTrack = null },
        )
    }
}

@Composable
private fun HeroTasteSnapshotCard(snapshot: LibraryStatsSnapshot) {
    val studio = LocalStudioColors.current
    val rankedPct = if (snapshot.totalTracks > 0) {
        ((snapshot.rankedTracksCount.toDouble() / snapshot.totalTracks.toDouble()) * 100.0).roundToInt()
    } else {
        0
    }
    val upsetLabel = snapshot.activityStats.upsetRatePct?.let { "${it.roundToInt()}%" } ?: "—"

    StudioCard {
        Text(
            text = "TASTE SNAPSHOT",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = studio.muted,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Top Genre",
                value = snapshot.topGenre?.genreName ?: "Untagged",
                accentColor = if (snapshot.topGenre != null) studio.emerald else studio.muted,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Golden Era",
                value = snapshot.goldenEra?.label ?: "—",
                accentColor = if (snapshot.goldenEra != null) studio.violet else studio.muted,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Ranked Library",
                value = "$rankedPct% (${snapshot.rankedTracksCount})",
                accentColor = studio.sky,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Upset Rate",
                value = upsetLabel,
                accentColor = studio.amber,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun EloDistributionCard(snapshot: LibraryStatsSnapshot) {
    val studio = LocalStudioColors.current
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "Elo Distribution",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Mean ${snapshot.meanElo.roundToInt()} · Median ${snapshot.medianElo.roundToInt()}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (snapshot.tierCutoffs.isNotEmpty()) {
                Text(
                    text = "Cutoffs: ${snapshot.tierCutoffs.joinToString(" / ")}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        EloDistributionHistogramChart(
            buckets = snapshot.histogramBuckets,
            tierCutoffs = snapshot.tierCutoffs,
            medianElo = snapshot.medianElo,
        )
    }
}

@Composable
private fun TasteQuadrantCard(
    snapshot: LibraryStatsSnapshot,
    activeQuadrant: TasteQuadrant,
    onSelectQuadrant: (TasteQuadrant) -> Unit,
    onTrackClick: (TrackEloEntity) -> Unit,
) {
    val studio = LocalStudioColors.current
    val quadrantList = when (activeQuadrant) {
        TasteQuadrant.HIDDEN_GEMS -> snapshot.hiddenGems
        TasteQuadrant.CROWN_JEWELS -> snapshot.crownJewels
        TasteQuadrant.COMFORT_LOOPS -> snapshot.comfortLoops
        TasteQuadrant.DEEP_CUTS -> snapshot.deepCuts
    }
    val quadAccent = when (activeQuadrant) {
        TasteQuadrant.HIDDEN_GEMS -> studio.emerald
        TasteQuadrant.CROWN_JEWELS -> studio.sky
        TasteQuadrant.COMFORT_LOOPS -> studio.amber
        TasteQuadrant.DEEP_CUTS -> studio.muted
    }

    StudioCard {
        Text(
            text = "Hidden Gems vs. Overplayed",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "Pure Elo plotted against listening volume (median ${snapshot.scatterMedianPlays.roundToInt()} plays).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(10.dp))

        TasteQuadrantScatterChart(
            points = snapshot.scatterPoints,
            medianElo = snapshot.scatterMedianElo,
            medianPlays = snapshot.scatterMedianPlays,
            highlightedQuadrant = activeQuadrant,
            onSelectPoint = { onTrackClick(it.track) },
        )

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TasteQuadrant.entries.forEach { quad ->
                FilterChip(
                    selected = activeQuadrant == quad,
                    onClick = { onSelectQuadrant(quad) },
                    label = { Text(quad.label, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = quadAccent.copy(alpha = 0.18f),
                        selectedLabelColor = quadAccent,
                    ),
                    modifier = Modifier.testTag("stats_quadrant_chip_${quad.name.lowercase()}"),
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = activeQuadrant.subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = studio.muted,
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (quadrantList.isEmpty()) {
            Text(
                text = "Sync more listening plays or complete rankings to populate this quadrant.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                quadrantList.take(6).forEachIndexed { idx, pt ->
                    StatsCompactTrackRow(
                        rank = idx + 1,
                        track = pt.track,
                        trailingPrimary = formatElo(pt.elo),
                        trailingSecondary = "${pt.playCount} ${if (pt.playCount == 1) "play" else "plays"}",
                        accentColor = quadAccent,
                        onClick = { onTrackClick(pt.track) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MetadataEnrichCard(
    snapshot: LibraryStatsSnapshot,
    enrichment: MetadataEnrichmentState,
    onOpenEnrichDialog: () -> Unit,
    onCancelEnrich: () -> Unit,
    onResumeEnrich: () -> Unit,
) {
    val studio = LocalStudioColors.current
    StudioCard(
        borderColor = when {
            enrichment.isRunning -> studio.sky.copy(alpha = 0.5f)
            enrichment.isPaused -> studio.amber.copy(alpha = 0.45f)
            else -> studio.border
        },
    ) {
        if (enrichment.isRunning || enrichment.isPaused) {
            val badgeColor = if (enrichment.isRunning) studio.sky else studio.amber
            val badgeContainer = if (enrichment.isRunning) studio.skyContainer else studio.amberContainer
            val badgeLabel = if (enrichment.isRunning) "RUNNING IN BACKGROUND" else "PAUSED · PROGRESS SAVED"
            Surface(
                color = badgeContainer,
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.4f)),
            ) {
                Text(
                    text = badgeLabel,
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = badgeColor,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Genre & Release Year Tagging",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${snapshot.taggedTracksCount}/${snapshot.totalTracks} genres · ${snapshot.releaseYearTracksCount}/${snapshot.totalTracks} release years",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = when {
                        enrichment.isRunning -> studio.sky
                        enrichment.isPaused -> studio.amber
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            when {
                enrichment.isRunning -> {
                    OutlinedButton(
                        onClick = onCancelEnrich,
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_cancel_enrich_button"),
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Pause")
                    }
                }
                enrichment.isPaused -> {
                    Button(
                        onClick = onResumeEnrich,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_resume_genres_button"),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Resume")
                    }
                }
                else -> {
                    Button(
                        onClick = onOpenEnrichDialog,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_fetch_genres_button"),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (snapshot.taggedTracksCount == 0) "Fetch Genres" else "Enrich")
                    }
                }
            }
        }

        if (enrichment.isRunning) {
            Spacer(modifier = Modifier.height(10.dp))
            val frac = if (enrichment.totalBuckets > 0) {
                (enrichment.processedBuckets.toFloat() / enrichment.totalBuckets.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            LinearProgressIndicator(
                progress = { frac },
                color = studio.sky,
                trackColor = studio.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
            )
        }
        if (!enrichment.statusMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = enrichment.statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (enrichment.isError) studio.rose else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (enrichment.isPaused) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onOpenEnrichDialog,
                    modifier = Modifier.testTag("stats_genres_options_button"),
                ) {
                    Text("Options / Clear…", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun TopGenresLeaderboardCard(
    genres: List<GenreStatsRow>,
    sortMode: GenreSortMode,
    onSelectSortMode: (GenreSortMode) -> Unit,
    onSelectGenre: (GenreStatsRow) -> Unit,
) {
    val studio = LocalStudioColors.current
    val sortedGenres = remember(genres, sortMode) {
        when (sortMode) {
            GenreSortMode.GENRE_SCORE -> genres.sortedWith(compareByDescending<GenreStatsRow> { it.genreScore }.thenByDescending { it.songCount })
            GenreSortMode.AVG_ELO -> genres.sortedWith(compareByDescending<GenreStatsRow> { it.avgElo }.thenByDescending { it.songCount })
            GenreSortMode.SONG_COUNT -> genres.sortedWith(compareByDescending<GenreStatsRow> { it.songCount }.thenByDescending { it.avgElo })
        }
    }
    val maxScore = remember(sortedGenres) { sortedGenres.maxOfOrNull { it.genreScore }?.coerceAtLeast(1200.0) ?: 1800.0 }

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Top Genres Leaderboard",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Tap any genre to inspect its songs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            InlineInfoTooltipIcon(
                title = "Genre Score",
                description = MetricDefinitions.GENRE_SCORE,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GenreSortMode.entries.forEach { mode ->
                FilterChip(
                    selected = sortMode == mode,
                    onClick = { onSelectSortMode(mode) },
                    label = { Text(mode.label, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.skyContainer,
                        selectedLabelColor = studio.sky,
                    ),
                    modifier = Modifier.testTag("stats_genre_sort_${mode.name.lowercase()}"),
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (sortedGenres.isEmpty()) {
            Text(
                text = "Tap Fetch Genres above (or edit genres manually on any song detail sheet) to build your Genre Leaderboard.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                sortedGenres.take(20).forEachIndexed { idx, row ->
                    val fillFrac = ((row.genreScore - 1000.0) / (maxScore - 1000.0).coerceAtLeast(100.0))
                        .toFloat()
                        .coerceIn(0.12f, 1f)
                    Surface(
                        onClick = { onSelectGenre(row) },
                        color = studio.surfaceElevated.copy(alpha = 0.7f),
                        border = BorderStroke(1.dp, if (idx == 0) studio.emerald.copy(alpha = 0.45f) else studio.border),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("stats_genre_row_${idx + 1}"),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = "#${idx + 1}",
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = if (idx == 0) studio.emerald else studio.muted,
                                        modifier = Modifier.width(28.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = row.genreName,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${row.songCount} ${if (row.songCount == 1) "song" else "songs"} · avg ${row.roundedAvgElo} Elo",
                                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = "${row.roundedScore}",
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.titleSmall.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = if (idx == 0) studio.emerald else studio.sky,
                                    )
                                    Text(
                                        text = "Genre Score",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = studio.muted,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(studio.border),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fillFrac)
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(if (idx == 0) studio.emerald else studio.sky),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseEraCard(
    eras: List<EraStatsRow>,
    datedCount: Int,
    totalCount: Int,
    selectedDecade: Int?,
    onSelectEra: (EraStatsRow) -> Unit,
) {
    val studio = LocalStudioColors.current
    val golden = eras.firstOrNull { it.isGoldenEra }

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Release Decades & Eras",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (golden != null) {
                        "Golden Era: ${golden.label} (${golden.roundedAvgElo} avg Elo · ${golden.songCount} songs)"
                    } else {
                        "$datedCount of $totalCount songs have release years"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (golden != null) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        if (eras.isEmpty()) {
            Text(
                text = "Run a Library Sync or tap Fetch Genres above to populate release years and unlock your Era chart.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            EraDistributionChart(
                eras = eras,
                selectedDecade = selectedDecade,
                onSelectEra = onSelectEra,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Numbers above bars = Avg Elo · Numbers below = Song count · Tap a decade to browse.",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
        }
    }
}

@Composable
private fun CareerPeaksCard(
    snapshot: LibraryStatsSnapshot,
    filterMode: PeaksFilterMode,
    moverWindow: MoverTimeWindow,
    onSelectFilter: (PeaksFilterMode) -> Unit,
    onSelectMoverWindow: (MoverTimeWindow) -> Unit,
    onTrackClick: (TrackEloEntity) -> Unit,
) {
    val studio = LocalStudioColors.current
    val windowedMovers = snapshot.moversByWindow[moverWindow] ?: com.example.domain.WindowedMovers()

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Peaks & Movers",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = when (filterMode) {
                        PeaksFilterMode.HALL_OF_FAME ->
                            "Sorted by highest Elo ever reached · right shows current live rank."
                        PeaksFilterMode.CLIMBERS ->
                            "Post-calibration Elo gains (${moverWindow.label}) · ignores initial placement."
                        PeaksFilterMode.FALLERS ->
                            "Post-calibration Elo drops (${moverWindow.label}) · ignores initial placement."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            InlineInfoTooltipIcon(
                title = "Peaks & Movers",
                description = "All-Time Peaks ranks songs by the highest Elo they've ever reached (a song can rank lower here than its live rank if another song peaked higher in the past and later dropped). Rising & Falling measure net Elo movement after initial calibration, skipping Binary Search placement and a new song's first 5 matches.",
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PeaksFilterMode.entries.forEach { mode ->
                FilterChip(
                    selected = filterMode == mode,
                    onClick = { onSelectFilter(mode) },
                    label = { Text(mode.label, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.emeraldContainer,
                        selectedLabelColor = studio.emerald,
                    ),
                    modifier = Modifier.testTag("stats_peaks_filter_${mode.name.lowercase()}"),
                )
            }
        }

        if (filterMode != PeaksFilterMode.HALL_OF_FAME) {
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Window:",
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.muted,
                )
                MoverTimeWindow.entries.forEach { window ->
                    val selected = moverWindow == window
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectMoverWindow(window) },
                        label = { Text(window.label, style = MaterialTheme.typography.labelSmall) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.skyContainer,
                            selectedLabelColor = studio.sky,
                        ),
                        modifier = Modifier.testTag("stats_mover_window_${window.name.lowercase()}"),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        when (filterMode) {
            PeaksFilterMode.HALL_OF_FAME -> {
                val records = snapshot.hallOfFamePeaks
                if (records.isEmpty()) {
                    Text(
                        text = "Rank songs to start building your all-time Peak Elo Hall of Fame.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        records.take(12).forEachIndexed { idx, rec ->
                            StatsCompactTrackRow(
                                rank = idx + 1,
                                track = rec.track,
                                trailingPrimary = formatElo(rec.peakElo),
                                trailingSecondary = "Now #${rec.currentRank}",
                                accentColor = if (rec.isAtPeak) studio.emerald else studio.amber,
                                badgeText = if (rec.isAtPeak) "At Peak" else "−${rec.dropFromPeakElo.roundToInt()}",
                                onClick = { onTrackClick(rec.track) },
                            )
                        }
                    }
                }
            }

            PeaksFilterMode.CLIMBERS -> {
                val movers: List<TrackMoverRecord> = windowedMovers.risers
                if (movers.isEmpty()) {
                    Text(
                        text = if (moverWindow == MoverTimeWindow.ALL_TIME) {
                            "No calibrated songs have climbed 8+ Elo after their first 5 matches yet."
                        } else {
                            "No calibrated songs have climbed 8+ Elo in the last ${moverWindow.label}. Try a wider window."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        movers.take(12).forEachIndexed { idx, rec ->
                            StatsCompactTrackRow(
                                rank = idx + 1,
                                track = rec.track,
                                trailingPrimary = "+${rec.netDeltaElo.roundToInt()}",
                                trailingSecondary = "${formatElo(rec.startElo)} → ${formatElo(rec.endElo)}",
                                accentColor = studio.emerald,
                                badgeText = if (rec.isAtPeak) "At Peak" else null,
                                onClick = { onTrackClick(rec.track) },
                            )
                        }
                    }
                }
            }

            PeaksFilterMode.FALLERS -> {
                val movers: List<TrackMoverRecord> = windowedMovers.fallers
                if (movers.isEmpty()) {
                    Text(
                        text = if (moverWindow == MoverTimeWindow.ALL_TIME) {
                            "No calibrated songs have dropped 8+ Elo after their first 5 matches yet."
                        } else {
                            "No calibrated songs have dropped 8+ Elo in the last ${moverWindow.label}. Try a wider window."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        movers.take(12).forEachIndexed { idx, rec ->
                            StatsCompactTrackRow(
                                rank = idx + 1,
                                track = rec.track,
                                trailingPrimary = "−${abs(rec.netDeltaElo).roundToInt()}",
                                trailingSecondary = "${formatElo(rec.startElo)} → ${formatElo(rec.endElo)}",
                                accentColor = studio.rose,
                                badgeText = null,
                                onClick = { onTrackClick(rec.track) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityAndUpsetCard(
    snapshot: LibraryStatsSnapshot,
    onTrackClick: (TrackEloEntity) -> Unit,
) {
    val studio = LocalStudioColors.current
    val activity = snapshot.activityStats
    val settledPct = if (snapshot.totalTracks > 0) {
        ((activity.settledTracksCount.toDouble() / snapshot.totalTracks.toDouble()) * 100.0).roundToInt()
    } else {
        0
    }

    StudioCard {
        Text(
            text = "Ranking Activity & Consistency",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "8-week match & listening pulse, confidence stability, and underdog upsets.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))

        WeeklyActivityChart(buckets = activity.weeklyActivity)

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Comparisons",
                value = "${activity.totalLifetimeComparisons}",
                accentColor = studio.emerald,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Sessions",
                value = "${activity.totalSessionsCompleted}",
                accentColor = studio.sky,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Streak",
                value = "${activity.currentStreakDays}d",
                accentColor = if (activity.currentStreakDays > 0) studio.amber else studio.muted,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Upset Rate",
                value = activity.upsetRatePct?.let { "${it.roundToInt()}%" } ?: "—",
                accentColor = studio.amber,
                infoTooltip = MetricDefinitions.UPSET_RATE,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Tie Rate",
                value = activity.tieRatePct?.let { "${it.roundToInt()}%" } ?: "—",
                accentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Settled (RD≤85)",
                value = "$settledPct%",
                accentColor = studio.violet,
                infoTooltip = MetricDefinitions.SETTLED_RD,
                infoTitle = "Settled Tracks (RD ≤ 85)",
                modifier = Modifier.weight(1f),
            )
        }

        val upset = activity.biggestUpset
        if (upset != null) {
            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = studio.border)
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Bolt,
                    contentDescription = null,
                    tint = studio.amber,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "BIGGEST SINGLE UPSET",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = studio.amber,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Surface(
                onClick = { onTrackClick(upset.winnerTrack) },
                color = studio.amberContainer.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.4f)),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AlbumArtworkThumbnail(
                        imageUrl = upset.winnerTrack.albumArtUrl,
                        contentDescription = "${upset.winnerTrack.title} artwork",
                        size = 40.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${upset.winnerTrack.title} beat ${upset.loserTrack.title}",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "+${upset.winnerGain.roundToInt()} Elo upset swing",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.amber,
                        )
                    }
                }
            }
        }
    }
}
