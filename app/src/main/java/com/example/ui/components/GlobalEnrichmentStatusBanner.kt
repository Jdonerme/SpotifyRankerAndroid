package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.CreditsEnrichmentState
import com.example.domain.MetadataEnrichmentState
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

internal data class GlobalEnrichmentBannerModel(
    val isVisible: Boolean,
    val hasActive: Boolean,
    val hasPaused: Boolean,
    val activeJobCount: Int,
    val headline: String,
    val subtitle: String?,
    val progressFraction: Float?,
)

internal fun buildGlobalEnrichmentBannerModel(
    genreState: MetadataEnrichmentState,
    creditsState: CreditsEnrichmentState,
): GlobalEnrichmentBannerModel {
    val genreRunning = genreState.isRunning
    val creditsRunning = creditsState.isRunning
    val activeCount = (if (genreRunning) 1 else 0) + (if (creditsRunning) 1 else 0)

    if (activeCount > 0) {
        val headline = when {
            genreRunning && creditsRunning -> "Enriching Genres & Credits"
            genreRunning && genreState.totalBuckets > 0 ->
                "Enriching Genres · ${genreState.processedBuckets}/${genreState.totalBuckets} albums"
            genreRunning -> "Enriching Genres…"
            creditsRunning && creditsState.totalTracks > 0 ->
                "Enriching Credits · ${creditsState.processedTracks}/${creditsState.totalTracks} songs"
            else -> "Enriching Credits…"
        }

        val subtitle = when {
            genreRunning && creditsRunning ->
                "2 background tasks running · Tap for details"
            genreRunning ->
                genreState.statusMessage?.takeIf { it.isNotBlank() } ?: "Running in background · Tap for details"
            else ->
                creditsState.statusMessage?.takeIf { it.isNotBlank() } ?: "Running in background · Tap for details"
        }

        val fractions = buildList {
            if (genreRunning && genreState.totalBuckets > 0) {
                add((genreState.processedBuckets.toFloat() / genreState.totalBuckets.toFloat()).coerceIn(0f, 1f))
            }
            if (creditsRunning && creditsState.totalTracks > 0) {
                add((creditsState.processedTracks.toFloat() / creditsState.totalTracks.toFloat()).coerceIn(0f, 1f))
            }
        }
        val progress = if (fractions.isNotEmpty()) fractions.average().toFloat().coerceIn(0f, 1f) else null

        return GlobalEnrichmentBannerModel(
            isVisible = true,
            hasActive = true,
            hasPaused = false,
            activeJobCount = activeCount,
            headline = headline,
            subtitle = subtitle,
            progressFraction = progress,
        )
    }

    val genrePaused = genreState.isPaused
    val creditsPaused = creditsState.isPaused
    if (genrePaused || creditsPaused) {
        val headline = when {
            genrePaused && creditsPaused -> "Enrichment paused · Progress saved"
            genrePaused -> "Genre enrichment paused · Progress saved"
            else -> "Credits enrichment paused · Progress saved"
        }
        val subtitle = when {
            genrePaused && creditsPaused -> "Resume anytime to continue where you left off."
            genrePaused -> genreState.statusMessage
            else -> creditsState.statusMessage
        }
        return GlobalEnrichmentBannerModel(
            isVisible = true,
            hasActive = false,
            hasPaused = true,
            activeJobCount = 0,
            headline = headline,
            subtitle = subtitle,
            progressFraction = null,
        )
    }

    return GlobalEnrichmentBannerModel(
        isVisible = false,
        hasActive = false,
        hasPaused = false,
        activeJobCount = 0,
        headline = "",
        subtitle = null,
        progressFraction = null,
    )
}

/**
 * Persistent top indicator mounted in [com.example.ui.navigation.SpotifyRankerShell] so users always
 * know when Genre or Songwriter Credits enrichment is actively fetching in the background and can
 * pause or resume with a single tap from any screen.
 */
@Composable
fun GlobalEnrichmentStatusBanner(
    genreState: MetadataEnrichmentState,
    creditsState: CreditsEnrichmentState,
    isOnStatsTab: Boolean,
    onPauseGenres: () -> Unit,
    onPauseCredits: () -> Unit,
    onResumeGenres: () -> Unit,
    onResumeCredits: () -> Unit,
    onDismissPaused: () -> Unit,
    onOpenStats: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = remember(genreState, creditsState) {
        buildGlobalEnrichmentBannerModel(genreState, creditsState)
    }
    var expanded by remember { mutableStateOf(false) }

    LaunchedEffect(model.hasActive) {
        if (!model.hasActive) {
            expanded = false
        }
    }

    val studio = LocalStudioColors.current

    AnimatedVisibility(
        visible = model.isVisible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
        modifier = modifier.fillMaxWidth(),
    ) {
        if (model.hasActive) {
            Surface(
                color = studio.skyContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("global_enrichment_active_banner"),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { expanded = !expanded }
                            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            color = studio.sky,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = model.headline,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = studio.sky,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (expanded) {
                                    "Running in background"
                                } else {
                                    model.subtitle ?: "Running in background"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (genreState.isRunning) onPauseGenres()
                                if (creditsState.isRunning) onPauseCredits()
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = studio.sky),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("global_enrichment_pause_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (model.activeJobCount > 1) "Pause All" else "Pause",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.testTag("global_enrichment_expand_button"),
                        ) {
                            Icon(
                                imageVector = if (expanded) {
                                    Icons.Rounded.KeyboardArrowUp
                                } else {
                                    Icons.Rounded.KeyboardArrowDown
                                },
                                contentDescription = if (expanded) {
                                    "Collapse background enrichment details"
                                } else {
                                    "Expand background enrichment details"
                                },
                                tint = studio.sky,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (genreState.isRunning) {
                                EnrichmentJobDetailRow(
                                    title = "Genres & Release Years",
                                    counterLabel = if (genreState.totalBuckets > 0) {
                                        "${genreState.processedBuckets}/${genreState.totalBuckets} albums"
                                    } else {
                                        "Starting…"
                                    },
                                    detail = genreState.statusMessage ?: "Fetching genres in background…",
                                    onPause = onPauseGenres,
                                    pauseButtonTag = "global_enrichment_pause_genres_button",
                                )
                            }
                            if (creditsState.isRunning) {
                                EnrichmentJobDetailRow(
                                    title = "Songwriter & Producer Credits",
                                    counterLabel = if (creditsState.totalTracks > 0) {
                                        "${creditsState.processedTracks}/${creditsState.totalTracks} songs"
                                    } else {
                                        "Starting…"
                                    },
                                    detail = creditsState.statusMessage ?: "Fetching credits via MusicBrainz…",
                                    onPause = onPauseCredits,
                                    pauseButtonTag = "global_enrichment_pause_credits_button",
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Pausing saves progress so you can resume anytime.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!isOnStatsTab) {
                                    TextButton(
                                        onClick = {
                                            expanded = false
                                            onOpenStats()
                                        },
                                        colors = ButtonDefaults.textButtonColors(contentColor = studio.sky),
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("global_enrichment_open_stats_button"),
                                    ) {
                                        Text("Open Stats", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }

                    val progress = model.progressFraction
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress },
                            color = studio.sky,
                            trackColor = studio.sky.copy(alpha = 0.2f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.5.dp),
                        )
                    } else {
                        LinearProgressIndicator(
                            color = studio.sky,
                            trackColor = studio.sky.copy(alpha = 0.2f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.5.dp),
                        )
                    }
                }
            }
        } else if (model.hasPaused) {
            Surface(
                color = studio.amberContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("global_enrichment_paused_banner"),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PauseCircleOutline,
                            contentDescription = "Background enrichment paused",
                            tint = studio.amber,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = model.headline,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = studio.amber,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!model.subtitle.isNullOrBlank()) {
                                Text(
                                    text = model.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                if (genreState.isPaused) onResumeGenres()
                                if (creditsState.isPaused) onResumeCredits()
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = studio.amber),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("global_enrichment_resume_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(2.dp))
                            Text("Resume", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                        IconButton(
                            onClick = onDismissPaused,
                            modifier = Modifier.testTag("global_enrichment_dismiss_paused_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss paused enrichment notice",
                                tint = studio.amber,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    HorizontalDivider(color = studio.amber.copy(alpha = 0.4f))
                }
            }
        }
    }
}

@Composable
private fun EnrichmentJobDetailRow(
    title: String,
    counterLabel: String,
    detail: String,
    onPause: () -> Unit,
    pauseButtonTag: String,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Surface(
                        color = studio.sky.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = counterLabel,
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = studio.sky,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = onPause,
                colors = ButtonDefaults.textButtonColors(contentColor = studio.sky),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag(pauseButtonTag),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Pause", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
