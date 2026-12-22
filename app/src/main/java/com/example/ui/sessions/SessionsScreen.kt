package com.example.ui.sessions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoGraph
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.auth.SpotifyAuthState
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
fun SessionsScreen(
    authState: SpotifyAuthState,
    seededTrackCount: Int,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("sessions_placeholder_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column {
                    Text(
                        text = "Listening Sessions",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Coming in Phase 2 · Beli-style pairwise comparison engine",
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.emerald,
                    )
                }
            }

            item {
                StudioCard(contentPadding = 18.dp) {
                    Text(
                        text = "COMING IN PHASE 2",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = studio.emerald,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Passive Listening History & Pairwise Matchups",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Your 5-table Room database schema (TrackElo + RD, PlayEvent, RankingSession, ComparisonLog + isTie, PlaylistSnapshot) and Spotify OAuth scopes are already wired up. Phase 2 activates this tab with zero migrations.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = studio.border)
                    Spacer(modifier = Modifier.height(14.dp))

                    RoadmapPreviewRow(
                        icon = Icons.Outlined.History,
                        title = "45-Minute Listening Sessions & Quick Compare",
                        subtitle = "Periodic WorkManager /recently-played sync plus Free-Play Quick Compare matchups for any tier.",
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    RoadmapPreviewRow(
                        icon = Icons.Outlined.CompareArrows,
                        title = "Blended Pairwise Matchups (5–8 Bursts + Ties)",
                        subtitle = "Pairs close in-session tracks (±150 Elo), nearby library anchors, Too Close to Call (0.5 tie), and Undo.",
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    RoadmapPreviewRow(
                        icon = Icons.Outlined.AutoGraph,
                        title = "Dynamic Chess K-Factors & Rating Deviation",
                        subtitle = "K = 40 (<10 matches), K = 24 (10–25), K = 16 (>25) with RD convergence — taste stays decoupled from momentum.",
                    )
                }
            }

            item {
                StudioCard(contentPadding = 16.dp) {
                    Text(
                        text = "Phase 2 Readiness",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    ReadinessRow(
                        label = "Room SQLite schema v2 (TrackElo + RD, PlayEvent, RankingSession, ComparisonLog, PlaylistSnapshot)",
                        ready = true,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    ReadinessRow(
                        label = "Spotify user-read-recently-played scope authorized",
                        ready = authState.hasRecentlyPlayedScope,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    ReadinessRow(
                        label = "Initial Elo database seeded ($seededTrackCount tracks)",
                        ready = seededTrackCount > 0,
                    )
                }
            }
        }
    }
}

@Composable
private fun RoadmapPreviewRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
    val studio = LocalStudioColors.current
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = studio.emerald,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReadinessRow(
    label: String,
    ready: Boolean,
) {
    val studio = LocalStudioColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (ready) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = if (ready) "Ready" else "Pending",
            tint = if (ready) studio.emerald else studio.muted,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
