package com.example.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.TrackEloEntity
import com.example.domain.EraStatsRow
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.GenreMetadataResolver
import com.example.domain.GenreStatsRow
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.formatElo
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GenreDetailBottomSheet(
    genre: GenreStatsRow,
    onTrackClick: (TrackEloEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = genre.genreName,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${genre.songCount} ${if (genre.songCount == 1) "song" else "songs"} · ${String.format(Locale.US, "%.1f", genre.librarySharePct)}% of tagged library",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close genre details",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Genre Score",
                    value = "${genre.roundedScore}",
                    accentColor = studio.emerald,
                    infoTooltip = MetricDefinitions.GENRE_SCORE,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Avg Song Elo",
                    value = "${genre.roundedAvgElo}",
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Depth Bonus",
                    value = "+${genre.depthBonus.roundToInt()}",
                    accentColor = studio.violet,
                    modifier = Modifier.weight(1f),
                )
            }

            if (genre.topArtists.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    genre.topArtists.forEach { artist ->
                        Surface(
                            color = studio.surfaceElevated,
                            border = BorderStroke(1.dp, studio.border),
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = artist,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = studio.border)

            Text(
                text = "Top Songs in ${genre.genreName}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                itemsIndexed(
                    items = genre.topTracks.take(40),
                    key = { _, t -> t.trackId },
                ) { index, track ->
                    StatsCompactTrackRow(
                        rank = index + 1,
                        track = track,
                        trailingPrimary = formatElo(track.elo),
                        trailingSecondary = "T${track.currentTier}",
                        accentColor = studio.emerald,
                        onClick = { onTrackClick(track) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EraDetailBottomSheet(
    era: EraStatsRow,
    onTrackClick: (TrackEloEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${era.label} Music",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (era.isGoldenEra) {
                            Surface(
                                color = studio.emeraldContainer,
                                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.45f)),
                                shape = MaterialTheme.shapes.extraSmall,
                            ) {
                                Text(
                                    text = "Golden Era",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = studio.emerald,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = "${era.songCount} ${if (era.songCount == 1) "song" else "songs"} · ${String.format(Locale.US, "%.1f", era.librarySharePct)}% of dated library",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close era details",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Era Score",
                    value = "${era.roundedEraScore}",
                    accentColor = if (era.isGoldenEra) studio.emerald else studio.violet,
                    infoTooltip = MetricDefinitions.ERA_SCORE,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Avg Song Elo",
                    value = "${era.roundedAvgElo}",
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
            }

            HorizontalDivider(color = studio.border)

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                itemsIndexed(
                    items = era.topTracks.take(40),
                    key = { _, t -> t.trackId },
                ) { index, track ->
                    StatsCompactTrackRow(
                        rank = index + 1,
                        track = track,
                        trailingPrimary = formatElo(track.elo),
                        trailingSecondary = track.releaseYear?.toString() ?: era.label,
                        accentColor = if (era.isGoldenEra) studio.emerald else studio.violet,
                        onClick = { onTrackClick(track) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GenreEditorDialog(
    track: TrackEloEntity,
    suggestedGenres: List<String>,
    onSave: (genres: List<String>, applyToArtist: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val selected = remember(track.trackId) {
        mutableStateListOf<String>().apply { addAll(track.parsedGenres()) }
    }
    var customInput by remember { mutableStateOf("") }
    var applyToArtist by remember { mutableStateOf(false) }

    val primaryArtist = remember(track) {
        FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull() ?: track.artist
    }
    val allChipOptions = remember(suggestedGenres, selected.toList()) {
        (selected + suggestedGenres).distinctBy { it.lowercase(Locale.US) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Edit,
                    contentDescription = null,
                    tint = studio.emerald,
                    modifier = Modifier.size(20.dp),
                )
                Column {
                    Text(
                        text = "Edit Genres",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${track.title} · $primaryArtist",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = customInput,
                        onValueChange = { customInput = it },
                        label = { Text("Add custom genre") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("genre_editor_custom_input"),
                    )
                    Button(
                        onClick = {
                            val normalized = GenreMetadataResolver.normalizeGenreName(
                                customInput,
                                allowCustom = true,
                            )
                            if (normalized != null && selected.none { it.equals(normalized, ignoreCase = true) }) {
                                selected.add(normalized)
                            }
                            customInput = ""
                        },
                        enabled = customInput.trim().length >= 2,
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("genre_editor_add_button"),
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = "Add genre", modifier = Modifier.size(18.dp))
                    }
                }

                Text(
                    text = "Tap tags to toggle (manual edits lock against auto-overwrite):",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    allChipOptions.forEach { genre ->
                        val isChosen = selected.any { it.equals(genre, ignoreCase = true) }
                        FilterChip(
                            selected = isChosen,
                            onClick = {
                                if (isChosen) {
                                    selected.removeAll { it.equals(genre, ignoreCase = true) }
                                } else if (selected.size < 6) {
                                    selected.add(genre)
                                }
                            },
                            label = { Text(genre, style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = if (isChosen) {
                                {
                                    Icon(
                                        imageVector = Icons.Outlined.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = studio.emeraldContainer,
                                selectedLabelColor = studio.emerald,
                                selectedLeadingIconColor = studio.emerald,
                            ),
                        )
                    }
                }

                HorizontalDivider(color = studio.border)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { applyToArtist = !applyToArtist },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = applyToArtist,
                        onCheckedChange = { applyToArtist = it },
                        modifier = Modifier.testTag("genre_editor_apply_artist_checkbox"),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Apply these genres to all songs by $primaryArtist",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(selected.toList(), applyToArtist) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("genre_editor_save_button"),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp),
            ) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun MetadataEnrichDialog(
    untaggedCount: Int,
    totalCount: Int,
    onStart: (includeMusicBrainz: Boolean, forceRefreshUnlocked: Boolean) -> Unit,
    onClearAutoTagged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    var includeMusicBrainz by remember { mutableStateOf(false) }
    var forceRefreshUnlocked by remember { mutableStateOf(untaggedCount == 0) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = "Fetch Genres & Release Years",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Cross-references Deezer (by album ISRC) and iTunes Search in your device's language to tag genres and release years. Manually edited songs are always locked and preserved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Surface(
                    color = studio.surfaceElevated,
                    border = BorderStroke(1.dp, studio.border),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Include MusicBrainz sub-genres",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Adds deeper tags (shoegaze, synth-pop, post-punk) at 1 artist/sec.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = includeMusicBrainz,
                            onCheckedChange = { includeMusicBrainz = it },
                            colors = SwitchDefaults.colors(checkedTrackColor = studio.violet),
                            modifier = Modifier.testTag("enrich_musicbrainz_switch"),
                        )
                    }
                }

                if (untaggedCount < totalCount) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { forceRefreshUnlocked = !forceRefreshUnlocked },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = forceRefreshUnlocked,
                            onCheckedChange = { forceRefreshUnlocked = it },
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Replace all auto-tagged genres (keeps manual edits)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    OutlinedButton(
                        onClick = onClearAutoTagged,
                        border = BorderStroke(1.dp, studio.rose.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.rose),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("enrich_clear_auto_genres_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Clear Auto-Tagged Genres")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onStart(includeMusicBrainz, forceRefreshUnlocked) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("enrich_start_confirm_button"),
            ) {
                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Start Fetch")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp),
            ) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun StatsCompactTrackRow(
    rank: Int,
    track: TrackEloEntity,
    trailingPrimary: String,
    trailingSecondary: String,
    accentColor: androidx.compose.ui.graphics.Color,
    badgeText: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        onClick = onClick,
        color = studio.surfaceElevated.copy(alpha = 0.7f),
        border = BorderStroke(1.dp, studio.border),
        shape = MaterialTheme.shapes.small,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "#$rank",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = studio.muted,
                modifier = Modifier.width(30.dp),
            )
            AlbumArtworkThumbnail(
                imageUrl = track.albumArtUrl,
                contentDescription = "${track.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!badgeText.isNullOrBlank()) {
                        Surface(
                            color = accentColor.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.4f)),
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = accentColor,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = trailingPrimary,
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelLarge.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = accentColor,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    text = trailingSecondary,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
