package com.example.ui.favorites

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.ui.components.LeaderboardFastScrollOverlay
import com.example.ui.components.StudioCard
import com.example.domain.TrackRecentForm
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.FloatingDragOverlay
import com.example.ui.rankings.LeaderboardDetailSheetShell
import com.example.ui.rankings.LeaderboardEditModeBar
import com.example.ui.rankings.LeaderboardEntityCardShell
import com.example.ui.rankings.LeaderboardSearchTagSets
import com.example.ui.rankings.LeaderboardSortModeRow
import com.example.ui.rankings.SearchTagsInfoButton
import com.example.ui.rankings.LeaderboardSortOption
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.rankings.RecentFormDetailRow
import com.example.ui.rankings.SecondaryStatPill
import com.example.ui.rankings.formatMatchCountLabel
import com.example.ui.rankings.LeaderboardDragController
import com.example.ui.rankings.leaderboardDragGestureHost
import com.example.ui.rankings.rememberLeaderboardDragController
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Standardized Leaderboard list for Favorite Albums & Favorite Artists matching the Songs
 * Leaderboard's View Only / Edit Order segmented bar, drag-to-reorder handles with smooth edge
 * auto-scroll, fast-scrollbar + Back to Top button, secondary stats toggle, and tap-to-inspect
 * detail bottom sheet.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FavoriteEntityLeaderboardContent(
    entityType: FavoriteEntityType,
    state: FavoriteEntitiesUiState,
    searchQuery: String,
    resetToTopEpoch: Long = 0L,
    onSelectFilter: (EntityLeaderboardFilter) -> Unit,
    onSelectSortMode: (EntityLeaderboardSortMode) -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleEditMode: (Boolean) -> Unit,
    onMoveEntity: (List<RankedEntityRow>, Int, Int) -> Unit,
    onUndoDrag: () -> Unit,
    onOpenSuggestions: () -> Unit,
    onOpenReorder: () -> Unit,
    onSeedFavoritesOnly: () -> Unit,
    onSyncFavoritePlaylists: () -> Unit = {},
    onManualAddCandidate: (FavoriteEntityElo) -> Unit,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onRankEntity: (String) -> Unit,
    onLocateEntity: (String) -> Unit,
    onConsumePendingScroll: () -> Unit,
    onClearHighlight: (String) -> Unit = {},
    onLoadEntityRecentForm: (suspend (FavoriteEntityElo) -> TrackRecentForm)? = null,
    onSyncEntity: (FavoriteEntityElo) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val isAlbum = entityType == FavoriteEntityType.ALBUM
    val isDbFrozen = state.settings.freezeLocalDb
    val showSecondaryStats = state.settings.showSecondaryStats
    val allEntities = state.entitiesFor(entityType)
    val rows = remember(
        allEntities,
        state.leaderboardFilter,
        state.leaderboardSortMode,
        searchQuery,
        state.albumTopSongsByKey,
        state.artistTopSongsByKey,
        state.albumMetricsByKey,
        state.artistMetricsByKey,
    ) {
        state.filteredLeaderboardRows(entityType, queryOverride = searchQuery)
    }
    val suggestionsCount = state.visibleSuggestionsFor(entityType).size
    val canUndoThisType = state.lastDragUndo?.entityType == entityType
    val config = state.settings.favoriteEntitiesConfig.sanitized()
    val isEditMode = state.isEditMode &&
        state.leaderboardSortMode == EntityLeaderboardSortMode.PURE_ELO &&
        !isDbFrozen
    val isFiltered = searchQuery.isNotBlank() || state.leaderboardFilter != EntityLeaderboardFilter.ALL
    val canRankEntity = !isDbFrozen && allEntities.size >= 2

    var detailRow by remember { mutableStateOf<RankedEntityRow?>(null) }

    if (allEntities.isEmpty()) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StudioCard(
                borderColor = studio.borderStrong,
                contentPadding = 18.dp,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (state.seededSongCount == 0) {
                            "Seed Songs First"
                        } else {
                            "No ${entityType.pluralLabel} Seeded Yet"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (state.seededSongCount == 0) {
                            "Switch to the Songs sub-tab and seed your library first. You can seed Songs, Albums, and Artists together in one step."
                        } else {
                            "Seed your Favorite Albums & Favorite Artists playlists alongside library candidates " +
                                "(${config.minSongsForAlbum}+ songs for albums, ${config.minSongsForArtist}+ songs for artists). " +
                                "Existing Song Elo and history stay completely intact."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (state.isSeeding && !state.seedingStepText.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = studio.emerald,
                            )
                            Text(
                                text = state.seedingStepText,
                                style = MaterialTheme.typography.bodySmall,
                                color = studio.emerald,
                            )
                        }
                    }

                    if (state.seededSongCount > 0) {
                        Button(
                            onClick = onSeedFavoritesOnly,
                            enabled = !state.isSeeding && !isDbFrozen,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("leaderboard_seed_favorites_only"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (state.isSeeding) "Seeding…" else "Seed ${entityType.pluralLabel} (Keep Song Elo)")
                        }
                    }

                    OutlinedButton(
                        onClick = onNavigateToSettings,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("leaderboard_favorites_settings"),
                    ) {
                        Text("Configure Favorite Playlists in Settings")
                    }
                }
            }
        }
        return
    }

    val lazyListState = rememberLazyListState()
    var lastHandledResetEpoch by rememberSaveable { mutableLongStateOf(resetToTopEpoch) }
    val density = LocalDensity.current

    LaunchedEffect(resetToTopEpoch) {
        if (resetToTopEpoch > lastHandledResetEpoch) {
            detailRow = null
            if (state.pendingScrollToEntityKey == null) {
                lazyListState.scrollToItem(0)
            }
            lastHandledResetEpoch = resetToTopEpoch
        }
    }
    val haptic = LocalHapticFeedback.current
    val autoScrollEdgePx = remember(density) { with(density) { 112.dp.toPx() } }
    val handleMaxXPx = remember(density) { with(density) { 56.dp.toPx() } }
    val latestRows by rememberUpdatedState(rows)

    val dragController = rememberLeaderboardDragController<RankedEntityRow>(
        lazyListState = lazyListState,
        keyOf = { it.entity.entityKey },
        onCommit = { snapshot, fromIndex, toIndex ->
            onMoveEntity(snapshot, fromIndex, toIndex)
        },
        maxScrollBoostPx = LeaderboardDragController.LEADERBOARD_MAX_SCROLL_BOOST_PX,
    )
    val renderedRows = dragController.activeRows(rows)

    // Frame-synced velocity-scaled edge auto-scroll loop while dragging a row
    LaunchedEffect(dragController.draggingKey) {
        if (dragController.draggingKey == null) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (dragController.isDragging) {
            val frameNanos = withFrameNanos { it }
            val dtFactor = ((frameNanos - lastFrameNanos) / 16_666_667f).coerceIn(0.25f, 3f)
            lastFrameNanos = frameNanos
            dragController.performAutoScrollStep(autoScrollEdgePx, dtFactor)
        }
    }

    val headerItemCount = 1

    // Smooth scroll to entity after "Locate in Full List" or Binary Search completion clears filters
    LaunchedEffect(
        state.pendingScrollToEntityKey,
        rows,
        searchQuery,
        state.leaderboardFilter,
    ) {
        val targetKey = state.pendingScrollToEntityKey ?: return@LaunchedEffect
        if (searchQuery.isNotEmpty() || state.leaderboardFilter != EntityLeaderboardFilter.ALL) return@LaunchedEffect
        val entityIndex = rows.indexOfFirst { it.entity.entityKey == targetKey }
        if (entityIndex >= 0) {
            val targetLazyIndex = (headerItemCount + entityIndex - 2).coerceAtLeast(0)
            lazyListState.animateScrollToItem(targetLazyIndex)
            onConsumePendingScroll()
        }
    }

    LaunchedEffect(state.highlightedEntityKey) {
        val key = state.highlightedEntityKey ?: return@LaunchedEffect
        delay(2600L)
        onClearHighlight(key)
    }

    var detailRecentForm by remember { mutableStateOf<TrackRecentForm?>(null) }
    LaunchedEffect(
        detailRow?.entity?.entityKey,
        detailRow?.entity?.matchCount,
        detailRow?.entity?.ratingDeviation,
    ) {
        val selectedEntity = detailRow?.entity
        detailRecentForm = if (selectedEntity != null && onLoadEntityRecentForm != null) {
            onLoadEntityRecentForm(selectedEntity)
        } else {
            null
        }
    }

    detailRow?.let { selected ->
        FavoriteEntityDetailBottomSheet(
            row = selected,
            recentForm = detailRecentForm,
            isMutating = state.isMutatingSuggestion,
            showLocateAction = isFiltered,
            canRankEntity = canRankEntity,
            onRankEntityClick = { onRankEntity(selected.entity.entityKey) },
            onLocateClick = { onLocateEntity(selected.entity.entityKey) },
            onAddCandidate = { onManualAddCandidate(selected.entity) },
            onDismiss = { detailRow = null },
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
            .leaderboardDragGestureHost(
                enabled = isEditMode && rows.size >= 2,
                dragController = dragController,
                sourceRowsProvider = { latestRows },
                keyOf = { it.entity.entityKey },
                handleMaxXPx = handleMaxXPx,
                edgeZonePx = autoScrollEdgePx,
                onDragHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
            ),
    ) {
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .clipToBounds(),
            contentPadding = PaddingValues(top = 6.dp, end = 12.dp, bottom = 84.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Standardized Action Bar + Search + Filters + View Only / Edit Order Toggle
            item(key = "actions_bar") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onOpenSuggestions,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (suggestionsCount > 0) studio.emeraldContainer else studio.surfaceElevated,
                                contentColor = if (suggestionsCount > 0) studio.emerald else MaterialTheme.colorScheme.onSurface,
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("entity_leaderboard_suggestions_${entityType.name.lowercase()}"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Suggestions ($suggestionsCount)",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenReorder,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("entity_leaderboard_reorder_${entityType.name.lowercase()}"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Sort,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Sort Playlist",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        OutlinedButton(
                            onClick = onSyncFavoritePlaylists,
                            enabled = !state.isSeeding && !isDbFrozen,
                            border = BorderStroke(1.dp, studio.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("entity_leaderboard_sync_${entityType.name.lowercase()}"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Sync Favorite ${entityType.pluralLabel} Playlist",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    if (state.isSeeding && !state.seedingStepText.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 2.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = studio.emerald,
                            )
                            Text(
                                text = state.seedingStepText,
                                style = MaterialTheme.typography.labelSmall,
                                color = studio.emerald,
                            )
                        }
                    }

                    // Live synchronous Search input with supported search tags info button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = onSearchChange,
                            placeholder = {
                                Text(
                                    text = if (isAlbum) {
                                        "Search albums, genre:, writer:…"
                                    } else {
                                        "Search artists, genre:, writer:…"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = "Search ${entityType.pluralLabel}",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { onSearchChange("") }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = "Clear search",
                                        )
                                    }
                                }
                            },
                            singleLine = true,
                            shape = MaterialTheme.shapes.medium,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = studio.emerald,
                                unfocusedBorderColor = studio.borderStrong,
                                focusedContainerColor = MaterialTheme.colorScheme.surface,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("entity_leaderboard_search_${entityType.name.lowercase()}"),
                        )
                        SearchTagsInfoButton(
                            title = if (isAlbum) "Albums Search Tags" else "Artists Search Tags",
                            subtitle = if (isAlbum) {
                                "Filter albums by genre, songwriter, producer, artist, title, or release year."
                            } else {
                                "Filter artists by genre, songwriter, producer, name, or release year."
                            },
                            entries = if (isAlbum) LeaderboardSearchTagSets.ALBUMS else LeaderboardSearchTagSets.ARTISTS,
                            onInsertTag = { prefix ->
                                val trimmed = searchQuery.trimEnd()
                                onSearchChange(if (trimmed.isEmpty()) prefix else "$trimmed $prefix")
                            },
                            contentDescription = "${entityType.pluralLabel} search tag tips",
                            testTag = "entity_leaderboard_search_info_${entityType.name.lowercase()}",
                        )
                    }

                    // Filter chips (matching Songs horizontal row style)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val inPlaylistCount = allEntities.count { it.inPlaylist }
                        val candidatesCount = allEntities.size - inPlaylistCount
                        for (filter in EntityLeaderboardFilter.entries) {
                            val selected = state.leaderboardFilter == filter
                            val count = when (filter) {
                                EntityLeaderboardFilter.ALL -> allEntities.size
                                EntityLeaderboardFilter.IN_PLAYLIST -> inPlaylistCount
                                EntityLeaderboardFilter.CANDIDATES -> candidatesCount
                            }
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectFilter(filter) },
                                label = {
                                    Text(
                                        text = "${filter.label} · $count",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.emeraldContainer,
                                    selectedLabelColor = studio.emerald,
                                ),
                                modifier = Modifier.testTag("entity_filter_${filter.name.lowercase()}"),
                            )
                        }
                    }

                    // Standardized View Only / Edit Order segmented toggle + Undo button
                    LeaderboardEditModeBar(
                        isEditMode = isEditMode,
                        isDbFrozen = isDbFrozen,
                        canUndo = canUndoThisType,
                        isFiltered = isFiltered,
                        onToggleEditMode = onToggleEditMode,
                        onUndo = onUndoDrag,
                        editHintText = when {
                            isFiltered ->
                                "Edit Order active (Pure Elo) · Drag handles to reorder within filtered matches, or tap Locate to jump to the full Leaderboard."
                            isAlbum ->
                                "Edit Order active (Pure Elo) · Drag handles to reorder albums. Artist artwork updates automatically from each artist's top album."
                            else ->
                                "Edit Order active (Pure Elo) · Drag handles to reorder artists. Hold near top or bottom edge to auto-scroll."
                        },
                        testTagPrefix = "entity_${entityType.name.lowercase()}",
                    )

                    LeaderboardSortModeRow(
                        options = EntityLeaderboardSortMode.entries.map { mode ->
                            LeaderboardSortOption(
                                value = mode,
                                label = mode.labelFor(entityType),
                                testTag = "entity_${entityType.name.lowercase()}_sort_${mode.name.lowercase()}",
                            )
                        },
                        selected = state.leaderboardSortMode,
                        onSelect = onSelectSortMode,
                    )
                }
            }

            if (renderedRows.isEmpty()) {
                item(key = "empty_filtered") {
                    StudioCard(contentPadding = 18.dp) {
                        Text(
                            text = "No ${entityType.pluralLabel.lowercase()} match the current search or filter.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                items(
                    items = renderedRows,
                    key = { it.entity.entityKey },
                    contentType = { "favorite_entity_row" },
                ) { row ->
                    val entityKey = row.entity.entityKey
                    val isRowDragging = dragController.draggingKey == entityKey
                    val isRowHighlighted = state.highlightedEntityKey == entityKey
                    DraggableFavoriteEntityRow(
                        row = row,
                        sortMode = state.leaderboardSortMode,
                        isEditMode = isEditMode,
                        showSecondaryStats = showSecondaryStats,
                        showLocateAction = isFiltered,
                        canRankEntity = canRankEntity,
                        isDragging = false,
                        isHighlighted = isRowHighlighted,
                        recentDeltaElo = state.recentDragDeltaByKey[entityKey],
                        isMutating = state.isMutatingSuggestion,
                        onRowClick = { detailRow = row },
                        onRankEntityClick = { onRankEntity(entityKey) },
                        onLocateClick = { onLocateEntity(entityKey) },
                        onAddCandidate = { onManualAddCandidate(row.entity) },
                        onSyncEntity = { onSyncEntity(row.entity) },
                        isHiddenPlaceholder = isRowDragging,
                        modifier = if (dragController.isDragging && !isRowDragging) Modifier.animateItem() else Modifier,
                    )
                }
            }
        }

        FloatingDragOverlay(
            dragController = dragController,
            modifier = Modifier.padding(end = 12.dp),
        ) { activeRow, _ ->
            DraggableFavoriteEntityRow(
                row = activeRow,
                sortMode = state.leaderboardSortMode,
                isEditMode = isEditMode,
                showSecondaryStats = showSecondaryStats,
                showLocateAction = isFiltered,
                canRankEntity = false,
                isDragging = true,
                isHighlighted = false,
                recentDeltaElo = state.recentDragDeltaByKey[activeRow.entity.entityKey],
                isMutating = state.isMutatingSuggestion,
                onRowClick = {},
                onRankEntityClick = {},
                onLocateClick = {},
                onAddCandidate = {},
            )
        }

        LeaderboardFastScrollOverlay(
            lazyListState = lazyListState,
            itemCount = renderedRows.size,
            headerItemCount = headerItemCount,
            isDraggingRow = dragController.isDragging,
            rankLabelForItemIndex = { idx ->
                renderedRows.getOrNull(idx)?.let { "#${it.globalRank}" } ?: "#${idx + 1}"
            },
            testTagPrefix = "entity_${entityType.name.lowercase()}",
        )
    }
}

@Composable
fun FavoriteEntityArtwork(
    entity: FavoriteEntityElo,
    isAlbum: Boolean,
    size: androidx.compose.ui.unit.Dp,
    cornerRadius: androidx.compose.ui.unit.Dp,
    placeholderIconSize: androidx.compose.ui.unit.Dp,
    placeholderContentDescription: String?,
) {
    val studio = LocalStudioColors.current
    var loadFailed by remember(entity.artworkUrl) { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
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
                contentDescription = if (entity.artworkUrl.isNullOrBlank()) placeholderContentDescription else null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(placeholderIconSize),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DraggableFavoriteEntityRow(
    row: RankedEntityRow,
    sortMode: EntityLeaderboardSortMode,
    isEditMode: Boolean,
    showSecondaryStats: Boolean,
    showLocateAction: Boolean,
    canRankEntity: Boolean,
    isDragging: Boolean,
    isHighlighted: Boolean,
    recentDeltaElo: Double?,
    isMutating: Boolean,
    onRowClick: () -> Unit,
    onRankEntityClick: () -> Unit,
    onLocateClick: () -> Unit,
    onAddCandidate: () -> Unit,
    onSyncEntity: () -> Unit = {},
    isHiddenPlaceholder: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val entity = row.entity
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val showEntityScore = sortMode == EntityLeaderboardSortMode.ENTITY_SCORE
    val badgeBg = if (entity.inPlaylist) studio.emeraldContainer else studio.skyContainer
    val badgeFg = if (entity.inPlaylist) studio.emerald else studio.sky

    val primaryScoreText = if (showEntityScore) {
        if (row.scoreMetrics.hasLibrarySongs) "${row.scoreMetrics.roundedScore}" else "—"
    } else {
        "${entity.elo.roundToInt()}"
    }
    val primaryScoreColor = when {
        isDragging || isHighlighted -> studio.emerald
        showEntityScore && row.scoreMetrics.hasLibrarySongs -> studio.sky
        showEntityScore -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val deltaBadgeText: String?
    val deltaBadgePositive: Boolean
    if (recentDeltaElo != null && abs(recentDeltaElo) >= 0.5) {
        val rounded = recentDeltaElo.roundToInt()
        deltaBadgePositive = rounded >= 0
        deltaBadgeText = if (deltaBadgePositive) "+$rounded" else "$rounded"
    } else {
        deltaBadgeText = null
        deltaBadgePositive = true
    }

    val playlistBadgeLabel = if (entity.inPlaylist) {
        val pos = entity.playlistPosition?.let { " #${it + 1}" } ?: ""
        "Playlist$pos"
    } else {
        "Candidate"
    }

    LeaderboardEntityCardShell(
        globalRank = row.globalRank,
        title = entity.displayName,
        subtitle = if (isAlbum) entity.subtitle.takeIf { it.isNotBlank() } else null,
        primaryScoreText = primaryScoreText,
        primaryScoreColor = primaryScoreColor,
        deltaBadgeText = deltaBadgeText,
        deltaBadgePositive = deltaBadgePositive,
        isEditMode = isEditMode,
        isDragging = isDragging,
        isHighlighted = isHighlighted,
        isHiddenPlaceholder = isHiddenPlaceholder,
        showLocateAction = showLocateAction,
        cardTestTag = "favorite_entity_row_${row.globalRank}",
        dragHandleTestTag = "entity_drag_handle_${entity.entityKey}",
        locateButtonTestTag = "locate_entity_${entity.entityKey}",
        menuButtonTestTag = "entity_row_menu_${entity.entityKey}",
        onRowClick = onRowClick,
        onLocateClick = onLocateClick,
        artwork = {
            FavoriteEntityArtwork(
                entity = entity,
                isAlbum = isAlbum,
                size = 40.dp,
                cornerRadius = if (isAlbum) 8.dp else 14.dp,
                placeholderIconSize = 20.dp,
                placeholderContentDescription = "${entity.displayName} placeholder",
            )
        },
        menuContent = { dismiss ->
            DropdownMenuItem(
                text = { Text("Rank This ${entity.type.singularLabel}") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.CompareArrows,
                        contentDescription = null,
                        tint = studio.emerald,
                    )
                },
                enabled = canRankEntity,
                onClick = {
                    dismiss()
                    onRankEntityClick()
                },
                modifier = Modifier.testTag("row_menu_rank_entity_${entity.entityKey}"),
            )
            DropdownMenuItem(
                text = { Text("${entity.type.singularLabel} Details") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = {
                    dismiss()
                    onRowClick()
                },
            )
            if (showLocateAction) {
                DropdownMenuItem(
                    text = { Text("Locate in Full List") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.MyLocation,
                            contentDescription = null,
                            tint = studio.sky,
                        )
                    },
                    onClick = {
                        dismiss()
                        onLocateClick()
                    },
                )
            }
            if (!entity.inPlaylist) {
                DropdownMenuItem(
                    text = { Text("Add to Favorite Playlist") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            tint = studio.emerald,
                        )
                    },
                    enabled = !isMutating,
                    onClick = {
                        dismiss()
                        onAddCandidate()
                    },
                    modifier = Modifier.testTag("row_menu_add_entity_${entity.entityKey}"),
                )
            }
            DropdownMenuItem(
                text = {
                    Text(if (isAlbum) "Sync Singles & Edition" else "Scan Artist's Singles")
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        tint = studio.violet,
                    )
                },
                enabled = !isMutating,
                onClick = {
                    dismiss()
                    onSyncEntity()
                },
                modifier = Modifier.testTag("row_menu_sync_entity_${entity.entityKey}"),
            )
        },
        secondaryRowContent = {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = badgeBg,
            ) {
                Text(
                    text = playlistBadgeLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = badgeFg,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            if (!showSecondaryStats && showEntityScore) {
                Text(
                    text = "Elo ${entity.elo.roundToInt()}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    ),
                    color = studio.muted,
                    maxLines = 1,
                )
            }
            if (showSecondaryStats) {
                val metrics = row.scoreMetrics
                if (showEntityScore) {
                    SecondaryStatPill("Pure Elo ${entity.elo.roundToInt()}")
                } else if (metrics.hasLibrarySongs) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = studio.skyContainer,
                        modifier = Modifier.testTag("entity_row_score_pill_${entity.entityKey}"),
                    ) {
                        Text(
                            text = metrics.formatSecondaryPill(entity.type),
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = studio.sky,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                SecondaryStatPill("RD ${entity.ratingDeviation.roundToInt()}")
                SecondaryStatPill(formatMatchCountLabel(entity.matchCount))
                if (metrics.hasLibrarySongs) {
                    val avgDetail = if (isAlbum) {
                        "${metrics.formatAlbumPresenceLabel()} · avg ${metrics.roundedAvgSongElo}"
                    } else {
                        "${metrics.rankedSongCount} songs · avg ${metrics.roundedAvgSongElo}"
                    }
                    SecondaryStatPill(avgDetail)
                }
                if (entity.inPlaylist && !entity.representativeTrackTitle.isNullOrBlank()) {
                    SecondaryStatPill("Track: ${entity.representativeTrackTitle}")
                }
            }
        },
        modifier = modifier,
    )
}

@Composable
fun FavoriteEntityDetailBottomSheet(
    row: RankedEntityRow,
    recentForm: TrackRecentForm? = null,
    isMutating: Boolean,
    showLocateAction: Boolean,
    canRankEntity: Boolean,
    showRankAction: Boolean = true,
    showAddCandidateAction: Boolean = true,
    onRankEntityClick: () -> Unit,
    onLocateClick: () -> Unit,
    onAddCandidate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val entity = row.entity
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val statusLabel = if (entity.inPlaylist) {
        val pos = entity.playlistPosition?.let { " · Playlist #${it + 1}" } ?: " · In Playlist"
        "Rank #${row.globalRank}$pos"
    } else {
        "Rank #${row.globalRank} · Library Candidate"
    }

    LeaderboardDetailSheetShell(
        title = entity.displayName,
        subtitle = if (isAlbum) entity.subtitle.takeIf { it.isNotBlank() } else null,
        rankSummaryLabel = statusLabel,
        artwork = {
            FavoriteEntityArtwork(
                entity = entity,
                isAlbum = isAlbum,
                size = 56.dp,
                cornerRadius = if (isAlbum) 10.dp else 16.dp,
                placeholderIconSize = 26.dp,
                placeholderContentDescription = null,
            )
        },
        rankButtonLabel = "Rank This ${entity.type.singularLabel} (Binary Search)",
        rankButtonEnabled = canRankEntity,
        rankButtonTestTag = "detail_rank_entity_button",
        onRankClick = onRankEntityClick,
        showLocateAction = showLocateAction,
        showRankAction = showRankAction,
        locateButtonTestTag = "detail_locate_entity_button",
        onLocateClick = onLocateClick,
        onDismiss = onDismiss,
        extraFooterActions = if (showAddCandidateAction && !entity.inPlaylist) {
            {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onAddCandidate()
                    },
                    enabled = !isMutating,
                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("detail_add_entity_playlist_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Add to Favorite ${entity.type.pluralLabel} Playlist")
                }
            }
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Elo",
                value = "${entity.elo.roundToInt()}",
                accentColor = studio.emerald,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "RD",
                value = "${entity.ratingDeviation.roundToInt()}",
                accentColor = MaterialTheme.colorScheme.onSurface,
                infoTooltip = MetricDefinitions.ENTITY_RD,
                infoTitle = "Rating Deviation (RD)",
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Matches",
                value = "${entity.matchCount}",
                accentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }

        if (recentForm != null) {
            RecentFormDetailRow(recentForm = recentForm)
        }

        val metrics = row.scoreMetrics
        if (isAlbum) {
            val presenceValue = if (metrics.hasLibrarySongs) {
                metrics.formatAlbumPresenceLabel()
            } else {
                "—"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("detail_album_score_row"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Album Score",
                    value = if (metrics.hasLibrarySongs) "${metrics.roundedScore}" else "—",
                    accentColor = studio.sky,
                    infoTooltip = MetricDefinitions.ALBUM_SCORE,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Presence",
                    value = presenceValue,
                    accentColor = if (metrics.totalAlbumTracks != null) studio.sky else studio.amber,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = if (metrics.bonusTrackCount > 0) "Core Avg Elo" else "Avg Song Elo",
                    value = if (metrics.hasLibrarySongs) "${metrics.roundedAvgSongElo}" else "—",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Library Songs",
                    value = "${metrics.rankedSongCount}",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("detail_artist_score_row"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Artist Score",
                    value = if (metrics.hasLibrarySongs) "${metrics.roundedScore}" else "—",
                    accentColor = studio.sky,
                    infoTooltip = MetricDefinitions.ARTIST_SCORE,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Avg Song Elo",
                    value = if (metrics.hasLibrarySongs) "${metrics.roundedAvgSongElo}" else "—",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Library Songs",
                    value = "${metrics.rankedSongCount}",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (entity.inPlaylist && !entity.representativeTrackTitle.isNullOrBlank()) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = studio.emeraldContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "PINNED PLAYLIST TRACK",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = studio.emerald,
                    )
                    Text(
                        text = entity.representativeTrackTitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        if (row.topSongTitles.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "TOP RANKED SONGS IN LIBRARY",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                row.topSongTitles.forEachIndexed { idx, songTitle ->
                    Text(
                        text = "${idx + 1}. $songTitle",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
