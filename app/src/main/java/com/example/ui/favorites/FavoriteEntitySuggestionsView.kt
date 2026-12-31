package com.example.ui.favorites

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.db.FavoriteEntityType
import com.example.domain.FavoriteEntitySuggestion
import com.example.domain.FavoriteSuggestionAction
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Full-screen Add & Remove suggestions view for Favorite Albums or Favorite Artists.
 * Surfaces cross-playlist duplicate-avoiding representative track picks and history-preserving removals.
 */
@Composable
fun FavoriteEntitySuggestionsView(
    entityType: FavoriteEntityType,
    state: FavoriteEntitiesUiState,
    onApplySuggestion: (FavoriteEntitySuggestion) -> Unit,
    onDismissSuggestion: (String) -> Unit,
    onRestoreDismissed: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val studio = LocalStudioColors.current
    val isAlbum = entityType == FavoriteEntityType.ALBUM
    val playlistLabel = if (isAlbum) "Favorite Albums" else "Favorite Artists"
    val allRaw = if (isAlbum) state.albumSuggestions else state.artistSuggestions
    val visible = state.visibleSuggestionsFor(entityType)
    val dismissedCount = (allRaw.size - visible.size).coerceAtLeast(0)
    val additions = visible.filter { it.action == FavoriteSuggestionAction.ADD_TO_PLAYLIST }
    val removals = visible.filter { it.action == FavoriteSuggestionAction.REMOVE_FROM_PLAYLIST }
    val stageEditsMode = state.settings.stageEditsEnabled && !state.settings.mockDevModeEnabled
    val config = state.settings.favoriteEntitiesConfig.sanitized()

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
            // Header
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
                        onClick = onBack,
                        modifier = Modifier.testTag("favorite_suggestions_back"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to ${entityType.pluralLabel} Leaderboard",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Column {
                        Text(
                            text = "$playlistLabel Suggestions",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Hysteresis: +${config.suggestionHysteresisElo.roundToInt()} Elo & ${config.minMatchesForSuggestion}+ matches",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (dismissedCount > 0) {
                    OutlinedButton(
                        onClick = onRestoreDismissed,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("favorite_suggestions_restore_dismissed"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Restore ($dismissedCount)")
                    }
                }
            }

            if (stageEditsMode) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.skyContainer,
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Bulk Staging is active: applying suggestions stages changes locally so you can review and commit them in batches from the Audit tab.",
                        style = MaterialTheme.typography.labelSmall,
                        color = studio.sky,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (visible.isEmpty()) {
                    item(key = "no_suggestions") {
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, studio.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "$playlistLabel is in sync with your Elo",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Complete more ${entityType.singularLabel.lowercase()} comparisons in Rank (at least ${config.minMatchesForSuggestion} matches per ${entityType.singularLabel.lowercase()}) to surface Add or Remove suggestions.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (additions.isNotEmpty()) {
                    item(key = "hdr_add") {
                        Text(
                            text = "SUGGESTED ADDITIONS (${additions.size})",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = studio.emerald,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    items(additions, key = { "add_${it.entity.entityKey}" }) { suggestion ->
                        SuggestionCard(
                            suggestion = suggestion,
                            playlistLabel = playlistLabel,
                            cacheMode = stageEditsMode,
                            isMutating = state.isMutatingSuggestion,
                            onApply = { onApplySuggestion(suggestion) },
                            onDismiss = { onDismissSuggestion(suggestion.entity.entityKey) },
                        )
                    }
                }

                if (removals.isNotEmpty()) {
                    item(key = "hdr_rem") {
                        Text(
                            text = "SUGGESTED REMOVALS (${removals.size})",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = studio.rose,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    items(removals, key = { "rem_${it.entity.entityKey}" }) { suggestion ->
                        SuggestionCard(
                            suggestion = suggestion,
                            playlistLabel = playlistLabel,
                            cacheMode = stageEditsMode,
                            isMutating = state.isMutatingSuggestion,
                            onApply = { onApplySuggestion(suggestion) },
                            onDismiss = { onDismissSuggestion(suggestion.entity.entityKey) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionCard(
    suggestion: FavoriteEntitySuggestion,
    playlistLabel: String,
    cacheMode: Boolean,
    isMutating: Boolean,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val entity = suggestion.entity
    val isAdd = suggestion.action == FavoriteSuggestionAction.ADD_TO_PLAYLIST
    val isAlbum = entity.type == FavoriteEntityType.ALBUM
    val artShape = if (isAlbum) RoundedCornerShape(8.dp) else RoundedCornerShape(16.dp)
    val accent = if (isAdd) studio.emerald else studio.rose
    val pick = suggestion.representativePick
    val canApply = !isMutating && (!isAdd || pick != null)

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                var loadFailed by remember(entity.artworkUrl) { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .size(50.dp)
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
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = entity.displayName,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isAlbum && entity.subtitle.isNotBlank()) {
                        Text(
                            text = entity.subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = suggestion.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = "${entity.elo.roundToInt()}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.titleMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = accent,
                )
            }

            // Representative track preview
            if (isAdd && pick != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "Representative song to add: \"${pick.track.title}\" (${pick.track.elo.roundToInt()} Elo)",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (pick.rankAmongEntitySongs > 1) {
                            Text(
                                text = "Selected #${pick.rankAmongEntitySongs} song — avoided duplicate already in Favorite Albums/Artists (${pick.skippedDuplicateTitles.joinToString(", ")})",
                                style = MaterialTheme.typography.labelSmall,
                                color = studio.amber,
                            )
                        } else {
                            Text(
                                text = "Pinned once added so playlist history (date added) stays intact even if another song passes it later.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else if (isAdd && suggestion.warningNote != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.amberContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = studio.amber,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = suggestion.warningNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.amber,
                        )
                    }
                }
            } else if (!isAdd) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = studio.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Will remove pinned track \"${entity.representativeTrackTitle ?: entity.displayName}\" from $playlistLabel.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onApply,
                    enabled = canApply,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent,
                        contentColor = if (isAdd) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier
                        .weight(1.4f)
                        .heightIn(min = 48.dp)
                        .testTag("apply_favorite_suggestion_${entity.entityKey}"),
                ) {
                    Icon(
                        imageVector = if (isAdd) Icons.Outlined.AddCircleOutline else Icons.Outlined.RemoveCircleOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = when {
                            isAdd && cacheMode -> "Stage Add"
                            isAdd -> "Add to Playlist"
                            cacheMode -> "Stage Remove"
                            else -> "Remove"
                        },
                        maxLines = 1,
                    )
                }

                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !isMutating,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("dismiss_favorite_suggestion_${entity.entityKey}"),
                ) {
                    Text("Dismiss")
                }
            }
        }
    }
}
