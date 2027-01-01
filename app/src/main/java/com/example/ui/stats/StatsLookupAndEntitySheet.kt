package com.example.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.EntityStatsHistoryBuilder
import com.example.domain.TrackSearchQuery
import com.example.domain.formatCappedPlayCount
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.favorites.FavoriteEntityArtwork
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.LeaderboardDetailSheetShell
import com.example.ui.rankings.LeaderboardSearchTagSets
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.rankings.RecentFormDetailRow
import com.example.ui.rankings.SearchTagsInfoButton
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class StatsLookupCategory(val label: String, val testTag: String) {
    ALL("All", "stats_lookup_filter_all"),
    SONGS("Songs", "stats_lookup_filter_songs"),
    ALBUMS("Albums", "stats_lookup_filter_albums"),
    ARTISTS("Artists", "stats_lookup_filter_artists"),
}

private const val BROWSE_ALL_PREVIEW_LIMIT = 5
private const val SINGLE_CATEGORY_LIMIT = 100
private const val SEARCH_RESULTS_PER_GROUP_LIMIT = 40

internal fun LazyListScope.statsLookupItems(
    catalog: StatsLookupCatalog,
    query: String,
    category: StatsLookupCategory,
    onQueryChange: (String) -> Unit,
    onCategoryChange: (StatsLookupCategory) -> Unit,
    onTrackClick: (TrackEloEntity) -> Unit,
    onEntityClick: (FavoriteEntityElo) -> Unit,
) {
    val trimmedQuery = query.trim()
    val parsedTrackQuery = TrackSearchQuery.parse(trimmedQuery)

    val matchingTracks = if (parsedTrackQuery.isEmpty) {
        catalog.tracks
    } else {
        catalog.tracks.filter { parsedTrackQuery.matches(it.track) }
    }
    val matchingAlbums = if (trimmedQuery.isEmpty()) {
        catalog.albums
    } else {
        catalog.albums.filter { item ->
            EntityStatsHistoryBuilder.matchesEntityQuery(
                entity = item.entity,
                rawQuery = trimmedQuery,
                entityGenres = item.topGenres,
                entityWriters = item.topWriters,
                entityProducers = item.topProducers,
                entityYears = item.releaseYears,
            )
        }
    }
    val matchingArtists = if (trimmedQuery.isEmpty()) {
        catalog.artists
    } else {
        catalog.artists.filter { item ->
            EntityStatsHistoryBuilder.matchesEntityQuery(
                entity = item.entity,
                rawQuery = trimmedQuery,
                entityGenres = item.topGenres,
                entityWriters = item.topWriters,
                entityProducers = item.topProducers,
                entityYears = item.releaseYears,
            )
        }
    }

    item(key = "stats_lookup_controls") {
        StatsLookupControlsCard(
            query = query,
            category = category,
            songsCount = matchingTracks.size,
            albumsCount = matchingAlbums.size,
            artistsCount = matchingArtists.size,
            onQueryChange = onQueryChange,
            onCategoryChange = onCategoryChange,
        )
    }

    val showSongs = category == StatsLookupCategory.ALL || category == StatsLookupCategory.SONGS
    val showAlbums = category == StatsLookupCategory.ALL || category == StatsLookupCategory.ALBUMS
    val showArtists = category == StatsLookupCategory.ALL || category == StatsLookupCategory.ARTISTS

    val songLimit = when {
        category == StatsLookupCategory.ALL && trimmedQuery.isEmpty() -> BROWSE_ALL_PREVIEW_LIMIT
        category == StatsLookupCategory.ALL -> SEARCH_RESULTS_PER_GROUP_LIMIT
        else -> SINGLE_CATEGORY_LIMIT
    }
    val entityLimit = when {
        category == StatsLookupCategory.ALL && trimmedQuery.isEmpty() -> BROWSE_ALL_PREVIEW_LIMIT
        category == StatsLookupCategory.ALL -> SEARCH_RESULTS_PER_GROUP_LIMIT
        else -> SINGLE_CATEGORY_LIMIT
    }

    val visibleSongs = if (showSongs) matchingTracks.take(songLimit) else emptyList()
    val visibleAlbums = if (showAlbums) matchingAlbums.take(entityLimit) else emptyList()
    val visibleArtists = if (showArtists) matchingArtists.take(entityLimit) else emptyList()

    val hasAnyVisible = visibleSongs.isNotEmpty() || visibleAlbums.isNotEmpty() || visibleArtists.isNotEmpty()

    if (!hasAnyVisible) {
        item(key = "stats_lookup_empty") {
            StudioCard(contentPadding = 18.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (trimmedQuery.isEmpty()) {
                            "Nothing to inspect in this category yet."
                        } else {
                            "No songs, albums, or artists match \"$trimmedQuery\"."
                        },
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (trimmedQuery.isEmpty()) {
                            "Seed your library or Favorite Albums / Artists in Settings to inspect their career stats."
                        } else {
                            "Try another name or use tags like genre:pop, writer:\"Max Martin\", album:Hush, or artist:Weezer."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        return
    }

    if (visibleSongs.isNotEmpty()) {
        item(key = "stats_lookup_songs_header") {
            StatsLookupSectionHeader(
                title = if (trimmedQuery.isEmpty()) "TOP SONGS" else "SONGS",
                totalCount = matchingTracks.size,
                shownCount = visibleSongs.size,
                showSeeAll = category == StatsLookupCategory.ALL && matchingTracks.size > visibleSongs.size,
                onSeeAll = { onCategoryChange(StatsLookupCategory.SONGS) },
            )
        }
        items(
            items = visibleSongs,
            key = { "lookup_song_${it.track.trackId}" },
            contentType = { "lookup_song" },
        ) { item ->
            StatsLookupTrackRow(
                item = item,
                onClick = { onTrackClick(item.track) },
            )
        }
        if (category == StatsLookupCategory.SONGS && matchingTracks.size > visibleSongs.size) {
            item(key = "stats_lookup_songs_truncation") {
                StatsLookupTruncationNote(shown = visibleSongs.size, total = matchingTracks.size, noun = "songs")
            }
        }
    }

    if (visibleAlbums.isNotEmpty()) {
        item(key = "stats_lookup_albums_header") {
            StatsLookupSectionHeader(
                title = if (trimmedQuery.isEmpty()) "TOP ALBUMS" else "ALBUMS",
                totalCount = matchingAlbums.size,
                shownCount = visibleAlbums.size,
                showSeeAll = category == StatsLookupCategory.ALL && matchingAlbums.size > visibleAlbums.size,
                onSeeAll = { onCategoryChange(StatsLookupCategory.ALBUMS) },
            )
        }
        items(
            items = visibleAlbums,
            key = { "lookup_album_${it.entity.entityKey}" },
            contentType = { "lookup_album" },
        ) { item ->
            StatsLookupEntityRow(
                item = item,
                onClick = { onEntityClick(item.entity) },
            )
        }
        if (category == StatsLookupCategory.ALBUMS && matchingAlbums.size > visibleAlbums.size) {
            item(key = "stats_lookup_albums_truncation") {
                StatsLookupTruncationNote(shown = visibleAlbums.size, total = matchingAlbums.size, noun = "albums")
            }
        }
    }

    if (visibleArtists.isNotEmpty()) {
        item(key = "stats_lookup_artists_header") {
            StatsLookupSectionHeader(
                title = if (trimmedQuery.isEmpty()) "TOP ARTISTS" else "ARTISTS",
                totalCount = matchingArtists.size,
                shownCount = visibleArtists.size,
                showSeeAll = category == StatsLookupCategory.ALL && matchingArtists.size > visibleArtists.size,
                onSeeAll = { onCategoryChange(StatsLookupCategory.ARTISTS) },
            )
        }
        items(
            items = visibleArtists,
            key = { "lookup_artist_${it.entity.entityKey}" },
            contentType = { "lookup_artist" },
        ) { item ->
            StatsLookupEntityRow(
                item = item,
                onClick = { onEntityClick(item.entity) },
            )
        }
        if (category == StatsLookupCategory.ARTISTS && matchingArtists.size > visibleArtists.size) {
            item(key = "stats_lookup_artists_truncation") {
                StatsLookupTruncationNote(shown = visibleArtists.size, total = matchingArtists.size, noun = "artists")
            }
        }
    }
}

@Composable
private fun StatsLookupControlsCard(
    query: String,
    category: StatsLookupCategory,
    songsCount: Int,
    albumsCount: Int,
    artistsCount: Int,
    onQueryChange: (String) -> Unit,
    onCategoryChange: (StatsLookupCategory) -> Unit,
) {
    val studio = LocalStudioColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Stats Card Lookup",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Open full career peaks, Elo trajectory graphs, genres, and form for any song, album, or artist.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = {
                    Text(
                        text = "Search song, album, artist, genre:, writer:…",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = "Search stats cards",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(
                            onClick = { onQueryChange("") },
                            modifier = Modifier.testTag("stats_lookup_clear_search"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Clear stats search",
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
                    .testTag("stats_lookup_search_input"),
            )
            SearchTagsInfoButton(
                title = "Lookup Search Tags",
                subtitle = "Type freely or combine tags to narrow songs, albums, and artists.",
                entries = LeaderboardSearchTagSets.STATS_LOOKUP,
                onInsertTag = { prefix ->
                    val trimmed = query.trimEnd()
                    onQueryChange(if (trimmed.isEmpty()) prefix else "$trimmed $prefix")
                },
                contentDescription = "Stats lookup search tag tips",
                testTag = "stats_lookup_search_info_button",
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val allCount = songsCount + albumsCount + artistsCount
            StatsLookupCategory.entries.forEach { option ->
                val count = when (option) {
                    StatsLookupCategory.ALL -> allCount
                    StatsLookupCategory.SONGS -> songsCount
                    StatsLookupCategory.ALBUMS -> albumsCount
                    StatsLookupCategory.ARTISTS -> artistsCount
                }
                FilterChip(
                    selected = category == option,
                    onClick = { onCategoryChange(option) },
                    label = {
                        Text(
                            text = "${option.label} · $count",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.emeraldContainer,
                        selectedLabelColor = studio.emerald,
                    ),
                    modifier = Modifier.testTag(option.testTag),
                )
            }
        }
    }
}

@Composable
private fun StatsLookupSectionHeader(
    title: String,
    totalCount: Int,
    shownCount: Int,
    showSeeAll: Boolean,
    onSeeAll: () -> Unit,
) {
    val studio = LocalStudioColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "$title ($totalCount)",
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                fontWeight = FontWeight.Bold,
            ),
            color = studio.muted,
        )
        if (showSeeAll) {
            TextButton(
                onClick = onSeeAll,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = "See all $totalCount",
                    style = MaterialTheme.typography.labelMedium,
                    color = studio.emerald,
                )
            }
        } else if (shownCount < totalCount) {
            Text(
                text = "Showing $shownCount",
                style = MaterialTheme.typography.labelSmall,
                color = studio.muted,
            )
        }
    }
}

@Composable
private fun StatsLookupTruncationNote(
    shown: Int,
    total: Int,
    noun: String,
) {
    val studio = LocalStudioColors.current
    Text(
        text = "Showing top $shown of $total $noun — type in the search bar to filter the full catalog.",
        style = MaterialTheme.typography.bodySmall,
        color = studio.muted,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

@Composable
private fun StatsLookupTrackRow(
    item: StatsLookupTrackItem,
    onClick: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val track = item.track
    val effectivePeak = track.effectivePeakElo
    val albumSubtitle = (track.resolvedAlbumName ?: track.albumName)?.takeIf { it.isNotBlank() }
    val subtitleText = if (albumSubtitle != null) "${track.artist} · $albumSubtitle" else track.artist

    Surface(
        onClick = onClick,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("stats_lookup_song_${track.trackId}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AlbumArtworkThumbnail(
                imageUrl = track.albumArtUrl,
                contentDescription = "${track.title} artwork",
                size = 44.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LookupTypeBadge(
                        icon = Icons.Outlined.MusicNote,
                        label = "SONG #${item.globalRank}",
                        accentColor = studio.emerald,
                        containerColor = studio.emeraldContainer,
                    )
                    track.releaseYear?.let { yr ->
                        Text(
                            text = "$yr",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = studio.muted,
                        )
                    }
                }
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = formatElo(track.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.titleSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = studio.emerald,
                )
                Text(
                    text = "Peak ${formatElo(effectivePeak)}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.amber,
                )
            }
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = "Inspect song stats",
                tint = studio.muted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun StatsLookupEntityRow(
    item: StatsLookupEntityItem,
    onClick: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val entity = item.entity
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val metrics = item.scoreMetrics
    val scoreText = if (metrics.hasLibrarySongs) {
        if (isAlbum) "Score ${metrics.roundedScore}" else "Score ${metrics.roundedScore}"
    } else {
        "${entity.matchCount} matches"
    }
    val subtitle = when {
        isAlbum && entity.subtitle.isNotBlank() -> entity.subtitle
        metrics.hasLibrarySongs -> {
            if (isAlbum) {
                metrics.formatAlbumPresenceLabel()
            } else {
                "${metrics.rankedSongCount} library ${if (metrics.rankedSongCount == 1) "song" else "songs"}"
            }
        }
        else -> if (entity.inPlaylist) "In Playlist" else "Library Candidate"
    }

    Surface(
        onClick = onClick,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("stats_lookup_entity_${entity.entityKey}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FavoriteEntityArtwork(
                entity = entity,
                isAlbum = isAlbum,
                size = 44.dp,
                cornerRadius = if (isAlbum) 8.dp else 14.dp,
                placeholderIconSize = 22.dp,
                placeholderContentDescription = null,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                LookupTypeBadge(
                    icon = if (isAlbum) Icons.Outlined.Album else Icons.Outlined.Person,
                    label = if (isAlbum) "ALBUM #${item.globalRank}" else "ARTIST #${item.globalRank}",
                    accentColor = if (isAlbum) studio.sky else studio.violet,
                    containerColor = if (isAlbum) studio.skyContainer else studio.violetContainer,
                )
                Text(
                    text = entity.displayName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = formatElo(entity.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.titleSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = studio.emerald,
                )
                Text(
                    text = scoreText,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = if (isAlbum) studio.sky else studio.violet,
                )
            }
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = "Inspect ${entity.type.singularLabel.lowercase()} stats",
                tint = studio.muted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun LookupTypeBadge(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    accentColor: Color,
    containerColor: Color,
) {
    Surface(
        color = containerColor.copy(alpha = 0.7f),
        shape = MaterialTheme.shapes.extraSmall,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(11.dp),
            )
            Text(
                text = label,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = accentColor,
            )
        }
    }
}

/**
 * Full Stats-only detail bottom sheet for any Favorite Album or Favorite Artist.
 * Displays Peak Elo, Career Elo Trajectory graph, aggregated Genres, Recent Form,
 * Album/Artist Score metrics, and all library songs (tappable to drill into Song Stats).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EntityStatsDetailBottomSheet(
    snapshot: EntityStatsDetailSnapshot,
    onTrackClick: (TrackEloEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val entity = snapshot.entity
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val metrics = snapshot.scoreMetrics
    val history = snapshot.history
    var showAllTracks by remember(entity.entityKey) { mutableStateOf(false) }

    val statusLabel = buildString {
        append("Rank #${snapshot.globalRank}")
        if (entity.inPlaylist) {
            val pos = entity.playlistPosition?.let { " · Playlist #${it + 1}" } ?: " · In Playlist"
            append(pos)
        } else {
            append(" · Candidate")
        }
        snapshot.releaseYearLabel?.let { append(" · $it") }
    }

    val peakDateLabel = remember(history.peakEloAt) {
        val ts = history.peakEloAt ?: return@remember null
        SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(ts))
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
        rankButtonLabel = "",
        rankButtonEnabled = false,
        rankButtonTestTag = "stats_entity_unused_rank_button",
        onRankClick = {},
        showLocateAction = false,
        showRankAction = false,
        onLocateClick = {},
        onDismiss = onDismiss,
    ) {
        // Row 1: Elo · RD (i) · Matches
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = "Elo",
                value = formatElo(entity.elo),
                accentColor = studio.emerald,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "RD",
                value = entity.ratingDeviation.roundToInt().toString(),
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

        // Row 2: Album Score or Artist Score breakdown
        if (isAlbum) {
            val presenceValue = if (metrics.hasLibrarySongs) metrics.formatAlbumPresenceLabel() else "—"
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                DetailMetricTile(
                    label = if (metrics.bonusTrackCount > 0) "Core Avg" else "Avg Elo",
                    value = if (metrics.hasLibrarySongs) "${metrics.roundedAvgSongElo}" else "—",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            val depthLabel = metrics.depthBonus?.let { "+${it.roundToInt()}" } ?: "—"
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                    label = "Depth Bonus",
                    value = depthLabel,
                    accentColor = studio.violet,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Row 3 (Stats Exclusive): Peak Elo · Total Plays · Library Songs / Era
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetricTile(
                label = if (peakDateLabel != null) "Peak Elo ($peakDateLabel)" else "Peak Elo",
                value = formatElo(history.peakElo),
                accentColor = studio.amber,
                modifier = Modifier.weight(1f),
            )
            DetailMetricTile(
                label = "Total Plays",
                value = formatCappedPlayCount(snapshot.totalPlays),
                accentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            val songsLabel = if (snapshot.showTierBadges && snapshot.tier1TrackCount > 0) {
                "${snapshot.libraryTracks.size} (${snapshot.tier1TrackCount} T1)"
            } else {
                "${snapshot.libraryTracks.size}"
            }
            DetailMetricTile(
                label = "Library Songs",
                value = songsLabel,
                accentColor = studio.violet,
                modifier = Modifier.weight(1f),
            )
        }

        // Career Elo Trajectory Graph
        Surface(
            color = studio.surfaceElevated,
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("stats_entity_trajectory_card"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "CAREER ELO TRAJECTORY",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = studio.muted,
                    )
                    val dropFromPeak = (history.peakElo - entity.elo).roundToInt()
                    Text(
                        text = if (dropFromPeak <= 0) "At All-Time High" else "−$dropFromPeak from peak",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (dropFromPeak <= 0) studio.emerald else studio.amber,
                    )
                }
                EloSparklineChart(
                    points = history.points,
                    peakElo = history.peakElo,
                    currentElo = entity.elo,
                    height = 68.dp,
                )
                if (history.points.size <= 1) {
                    Text(
                        text = "Complete head-to-head ${entity.type.singularLabel.lowercase()} comparisons to chart Elo movement.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Aggregated Genres Card
        Surface(
            color = studio.surfaceElevated,
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "GENRES",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = studio.muted,
                )
                if (snapshot.topGenres.isEmpty()) {
                    Text(
                        text = "No genres tagged on this ${entity.type.singularLabel.lowercase()}'s library songs yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        snapshot.topGenres.forEach { genre ->
                            Surface(
                                color = studio.violetContainer.copy(alpha = 0.7f),
                                shape = MaterialTheme.shapes.extraSmall,
                                border = BorderStroke(1.dp, studio.violet.copy(alpha = 0.35f)),
                            ) {
                                Text(
                                    text = genre,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                    color = studio.violet,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Aggregated Songwriters & Producers Card (when credits have been fetched)
        if (snapshot.topWriters.isNotEmpty() || snapshot.topProducers.isNotEmpty()) {
            Surface(
                color = studio.surfaceElevated,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (snapshot.topWriters.isNotEmpty()) {
                        Text(
                            text = "TOP SONGWRITERS",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = studio.muted,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            snapshot.topWriters.forEach { writer ->
                                Surface(
                                    color = studio.amberContainer.copy(alpha = 0.7f),
                                    shape = MaterialTheme.shapes.extraSmall,
                                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.35f)),
                                ) {
                                    Text(
                                        text = writer,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = studio.amber,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (snapshot.topProducers.isNotEmpty()) {
                        Text(
                            text = "TOP PRODUCERS",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = studio.muted,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            snapshot.topProducers.forEach { producer ->
                                Surface(
                                    color = studio.skyContainer.copy(alpha = 0.7f),
                                    shape = MaterialTheme.shapes.extraSmall,
                                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.35f)),
                                ) {
                                    Text(
                                        text = producer,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = studio.sky,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Recent Form
        RecentFormDetailRow(
            recentForm = snapshot.recentForm,
            showInfoTooltip = true,
        )

        // Library Songs Breakdown (tappable to drill into Song Stats card)
        if (snapshot.libraryTracks.isNotEmpty()) {
            val visibleTracks = if (showAllTracks) {
                snapshot.libraryTracks
            } else {
                snapshot.libraryTracks.take(12)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "SONGS IN LIBRARY (${snapshot.libraryTracks.size})",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = studio.muted,
                    )
                    Text(
                        text = "Tap for Song Stats",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.emerald,
                    )
                }
                visibleTracks.forEachIndexed { idx, track ->
                    StatsCompactTrackRow(
                        rank = idx + 1,
                        track = track,
                        trailingPrimary = formatElo(track.elo),
                        trailingSecondary = "Peak ${formatElo(track.effectivePeakElo)}",
                        accentColor = studio.emerald,
                        badgeText = if (snapshot.showTierBadges) "T${track.currentTier}" else null,
                        onClick = { onTrackClick(track) },
                    )
                }
                if (snapshot.libraryTracks.size > 12 && !showAllTracks) {
                    TextButton(
                        onClick = { showAllTracks = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("stats_entity_show_all_songs"),
                    ) {
                        Text(
                            text = "Show all ${snapshot.libraryTracks.size} songs",
                            color = studio.emerald,
                        )
                    }
                }
            }
        }
    }
}
