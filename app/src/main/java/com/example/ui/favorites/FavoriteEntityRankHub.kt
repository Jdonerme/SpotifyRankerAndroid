package com.example.ui.favorites

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Leaderboard
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.db.FavoriteEntityType
import com.example.domain.EntityCompareScope
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

/**
 * Hub rendered inside Rank -> Albums or Rank -> Artists when the pairwise arena is not active.
 * Guides first-time seeding (without touching Song Elo) or launches scoped Quick Compare runs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FavoriteEntityRankHub(
    entityType: FavoriteEntityType,
    state: FavoriteEntitiesUiState,
    onSeedFavoritesOnly: () -> Unit,
    onSelectScope: (EntityCompareScope) -> Unit,
    onStartCompare: (EntityCompareScope) -> Unit,
    onOpenLeaderboard: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val isAlbum = entityType == FavoriteEntityType.ALBUM
    val entities = state.entitiesFor(entityType)
    val inPlaylistCount = entities.count { it.inPlaylist }
    val candidatesCount = entities.count { !it.inPlaylist }
    val comparisonsCount = state.comparisonsFor(entityType)
    val suggestionsCount = state.visibleSuggestionsFor(entityType).size
    val selectedScope = state.compareScopeFor(entityType)
    val config = state.settings.favoriteEntitiesConfig.sanitized()
    val minSongsThreshold = if (isAlbum) config.minSongsForAlbum else config.minSongsForArtist

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.seededSongCount == 0) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, studio.borderStrong),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Seed Songs First",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Favorite ${entityType.pluralLabel} use your ranked songs to find library candidates " +
                            "(at least $minSongsThreshold songs per ${entityType.singularLabel.lowercase()}) and seed their starting Elo. " +
                            "Seed your song database from the Leaderboard tab first.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onOpenLeaderboard,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("favorite_rank_go_seed_songs"),
                    ) {
                        Text("Open Leaderboard to Seed")
                    }
                }
            }
            return
        }

        if (entities.isEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = if (isAlbum) Icons.Outlined.Album else Icons.Outlined.Person,
                            contentDescription = null,
                            tint = studio.emerald,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = "Set Up Favorite ${entityType.pluralLabel}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        text = "Imports your Favorite Albums & Favorite Artists playlists and discovers library candidates " +
                            "with at least ${config.minSongsForAlbum} ranked songs per album and ${config.minSongsForArtist} per artist. " +
                            "Your existing Song Elo and comparison history remain completely untouched.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (state.isSeeding && !state.seedingStepText.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(vertical = 4.dp),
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

                    Button(
                        onClick = onSeedFavoritesOnly,
                        enabled = !state.isSeeding && !state.settings.freezeLocalDb,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("seed_favorites_only_cta"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (state.isSeeding) "Seeding…" else "Seed Albums & Artists (Keep Song Elo)")
                    }

                    OutlinedButton(
                        onClick = onNavigateToSettings,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("favorite_rank_configure_playlists"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Configure Playlists & Thresholds")
                    }
                }
            }
            return
        }

        // Seeded Stats Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricTile(
                label = "In Playlist",
                value = inPlaylistCount.toString(),
                accent = studio.emerald,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Candidates",
                value = candidatesCount.toString(),
                accent = studio.sky,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Matches",
                value = comparisonsCount.toString(),
                accent = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }

        // Quick Compare Launcher Card
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, studio.borderStrong),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CompareArrows,
                        contentDescription = null,
                        tint = studio.emerald,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Quick Compare ${entityType.pluralLabel}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Head-to-head matchups to refine Elo and surface Add/Remove playlist suggestions.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (scope in EntityCompareScope.entries) {
                        val isSelected = selectedScope == scope
                        val countLabel = when (scope) {
                            EntityCompareScope.ALL_ELIGIBLE -> "${entities.size}"
                            EntityCompareScope.IN_PLAYLIST_ONLY -> "$inPlaylistCount"
                            EntityCompareScope.CANDIDATES_VS_PLAYLIST -> "$candidatesCount vs $inPlaylistCount"
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = { onSelectScope(scope) },
                            label = {
                                Text(
                                    text = "${scope.label} ($countLabel)",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = studio.emeraldContainer,
                                selectedLabelColor = studio.emerald,
                                containerColor = studio.surfaceElevated,
                                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isSelected,
                                borderColor = studio.border,
                                selectedBorderColor = studio.emerald.copy(alpha = 0.5f),
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("favorite_scope_chip_${entityType.name.lowercase()}_${scope.name.lowercase()}"),
                        )
                    }
                }

                val canStart = when (selectedScope) {
                    EntityCompareScope.ALL_ELIGIBLE -> entities.size >= 2
                    EntityCompareScope.IN_PLAYLIST_ONLY -> inPlaylistCount >= 2
                    EntityCompareScope.CANDIDATES_VS_PLAYLIST -> inPlaylistCount >= 1 && candidatesCount >= 1
                }

                Button(
                    onClick = { onStartCompare(selectedScope) },
                    enabled = canStart && !state.isSeeding,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("start_entity_compare_${entityType.name.lowercase()}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CompareArrows,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Start ${entityType.singularLabel} Quick Compare")
                }

                if (!canStart) {
                    Text(
                        text = if (selectedScope == EntityCompareScope.CANDIDATES_VS_PLAYLIST) {
                            "Needs at least 1 in-playlist ${entityType.singularLabel.lowercase()} and 1 library candidate."
                        } else {
                            "Needs at least 2 ${entityType.pluralLabel.lowercase()} in this scope."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.amber,
                    )
                }
            }
        }

        // Leaderboard & Suggestions shortcut card
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${entityType.pluralLabel} Leaderboard & Sync",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (suggestionsCount > 0) {
                                "$suggestionsCount Add/Remove suggestion${if (suggestionsCount == 1) "" else "s"} ready · Drag-rank & LIS sort"
                            } else {
                                "View full list, drag-to-rank, Add/Remove suggestions, and in-place playlist sorting."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (suggestionsCount > 0) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onOpenLeaderboard,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("favorite_hub_open_leaderboard_${entityType.name.lowercase()}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Leaderboard,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Leaderboard")
                    }

                    OutlinedButton(
                        onClick = onSeedFavoritesOnly,
                        enabled = !state.isSeeding && !state.settings.freezeLocalDb,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("favorite_hub_reseed_${entityType.name.lowercase()}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (state.isSeeding) "Syncing…" else "Refresh Seed")
                    }
                }

                if (state.isSeeding && !state.seedingStepText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = state.seedingStepText,
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.emerald,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = value,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.titleLarge.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = accent,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
