package com.example.ui.stats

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.TrackEloEntity
import com.example.domain.CreditRoleFilter
import com.example.domain.CreditSortMode
import com.example.domain.CreditStatsRow
import com.example.domain.CreditsEnrichmentState
import com.example.domain.LibraryStatsSnapshot
import com.example.domain.SongwriterMetadataResolver
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.InlineInfoTooltipIcon
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
internal fun CreditsEnrichCard(
    snapshot: LibraryStatsSnapshot,
    enrichment: CreditsEnrichmentState,
    onOpenDialog: () -> Unit,
    onCancel: () -> Unit,
    onResume: () -> Unit,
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
                    text = "Songwriter & Producer Credits",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${snapshot.creditsTaggedTracksCount}/${snapshot.totalTracks} credited · ${snapshot.creditsCheckedTracksCount}/${snapshot.totalTracks} checked via MusicBrainz",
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
                        onClick = onCancel,
                        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_cancel_credits_button"),
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Pause")
                    }
                }
                enrichment.isPaused -> {
                    Button(
                        onClick = onResume,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_resume_credits_button"),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Resume")
                    }
                }
                else -> {
                    Button(
                        onClick = onOpenDialog,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("stats_fetch_credits_button"),
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (snapshot.creditsCheckedTracksCount == 0) "Fetch Credits" else "Enrich")
                    }
                }
            }
        }

        if (enrichment.isRunning) {
            Spacer(modifier = Modifier.height(10.dp))
            val frac = if (enrichment.totalTracks > 0) {
                (enrichment.processedTracks.toFloat() / enrichment.totalTracks.toFloat()).coerceIn(0f, 1f)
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
                    onClick = onOpenDialog,
                    modifier = Modifier.testTag("stats_credits_options_button"),
                ) {
                    Text("Options / Clear…", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
internal fun TopCreditsLeaderboardCard(
    snapshot: LibraryStatsSnapshot,
    roleFilter: CreditRoleFilter,
    sortMode: CreditSortMode,
    behindTheScenesOnly: Boolean,
    onSelectRoleFilter: (CreditRoleFilter) -> Unit,
    onSelectSortMode: (CreditSortMode) -> Unit,
    onToggleBehindTheScenes: (Boolean) -> Unit,
    onSelectCredit: (CreditStatsRow) -> Unit,
) {
    val studio = LocalStudioColors.current
    val baseRows = remember(snapshot, roleFilter, behindTheScenesOnly) {
        when (roleFilter) {
            CreditRoleFilter.SONGWRITERS ->
                if (behindTheScenesOnly) snapshot.behindTheScenesSongwriterRows else snapshot.songwriterRows
            CreditRoleFilter.PRODUCERS ->
                if (behindTheScenesOnly) snapshot.behindTheScenesProducerRows else snapshot.producerRows
            CreditRoleFilter.ALL_CREDITS ->
                if (behindTheScenesOnly) snapshot.behindTheScenesAllCreditRows else snapshot.allCreditRows
        }
    }
    val allRowsForRole = remember(snapshot, roleFilter) {
        when (roleFilter) {
            CreditRoleFilter.SONGWRITERS -> snapshot.songwriterRows
            CreditRoleFilter.PRODUCERS -> snapshot.producerRows
            CreditRoleFilter.ALL_CREDITS -> snapshot.allCreditRows
        }
    }
    val sortedRows = remember(baseRows, sortMode) {
        when (sortMode) {
            CreditSortMode.CREDIT_SCORE -> baseRows.sortedWith(
                compareByDescending<CreditStatsRow> { it.creditScore }.thenByDescending { it.songCount },
            )
            CreditSortMode.AVG_ELO -> baseRows.sortedWith(
                compareByDescending<CreditStatsRow> { it.avgElo }.thenByDescending { it.songCount },
            )
            CreditSortMode.SONG_COUNT -> baseRows.sortedWith(
                compareByDescending<CreditStatsRow> { it.songCount }.thenByDescending { it.avgElo },
            )
            CreditSortMode.ARTIST_REACH -> baseRows.sortedWith(
                compareByDescending<CreditStatsRow> { it.distinctArtistCount }
                    .thenByDescending { it.songCount }
                    .thenByDescending { it.avgElo },
            )
        }
    }
    val maxScore = remember(sortedRows) {
        sortedRows.maxOfOrNull { it.creditScore }?.coerceAtLeast(1200.0) ?: 1800.0
    }

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Top Songwriters & Producers",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Tap any person to inspect their credited songs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            InlineInfoTooltipIcon(
                title = "Writer Score",
                description = MetricDefinitions.CREDIT_SCORE,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Role filter + Behind the scenes toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CreditRoleFilter.entries.forEach { role ->
                FilterChip(
                    selected = roleFilter == role,
                    onClick = { onSelectRoleFilter(role) },
                    label = { Text(role.label, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.emeraldContainer,
                        selectedLabelColor = studio.emerald,
                    ),
                    modifier = Modifier.testTag("stats_credit_role_${role.name.lowercase()}"),
                )
            }
            FilterChip(
                selected = behindTheScenesOnly,
                onClick = { onToggleBehindTheScenes(!behindTheScenesOnly) },
                label = { Text("Behind the Scenes", style = MaterialTheme.typography.labelMedium) },
                leadingIcon = if (behindTheScenesOnly) {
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
                    selectedContainerColor = studio.violetContainer,
                    selectedLabelColor = studio.violet,
                    selectedLeadingIconColor = studio.violet,
                ),
                modifier = Modifier.testTag("stats_credit_bts_toggle"),
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Sort mode row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CreditSortMode.entries.forEach { mode ->
                FilterChip(
                    selected = sortMode == mode,
                    onClick = { onSelectSortMode(mode) },
                    label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.skyContainer,
                        selectedLabelColor = studio.sky,
                    ),
                    modifier = Modifier.testTag("stats_credit_sort_${mode.name.lowercase()}"),
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (sortedRows.isEmpty()) {
            if (behindTheScenesOnly && allRowsForRole.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Only artist-performed credits found so far. Turn off Behind the Scenes to view self-written songs too.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { onToggleBehindTheScenes(false) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Show All ${roleFilter.label}", color = studio.emerald)
                    }
                }
            } else {
                Text(
                    text = "Tap Fetch Credits above to pull songwriter & producer credits from MusicBrainz (free, no login required).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                sortedRows.take(25).forEachIndexed { idx, row ->
                    val fillFrac = ((row.creditScore - 1000.0) / (maxScore - 1000.0).coerceAtLeast(100.0))
                        .toFloat()
                        .coerceIn(0.12f, 1f)
                    val accent = if (idx == 0) studio.emerald else studio.amber
                    Surface(
                        onClick = { onSelectCredit(row) },
                        color = studio.surfaceElevated.copy(alpha = 0.7f),
                        border = BorderStroke(
                            1.dp,
                            if (idx == 0) studio.emerald.copy(alpha = 0.45f) else studio.border,
                        ),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("stats_credit_row_${idx + 1}"),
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
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = row.personName,
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Surface(
                                                color = studio.violetContainer.copy(alpha = 0.7f),
                                                shape = MaterialTheme.shapes.extraSmall,
                                            ) {
                                                Text(
                                                    text = row.rolesLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = studio.violet,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                        val songWord = if (row.songCount == 1) "song" else "songs"
                                        val artistWord = if (row.distinctArtistCount == 1) "artist" else "artists"
                                        Text(
                                            text = "${row.songCount} $songWord · ${row.distinctArtistCount} $artistWord · avg ${row.roundedAvgElo} Elo",
                                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        if (row.collaboratorArtists.isNotEmpty()) {
                                            Text(
                                                text = row.collaboratorArtists.joinToString(" · "),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = studio.muted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = when (sortMode) {
                                            CreditSortMode.CREDIT_SCORE -> "${row.roundedScore}"
                                            CreditSortMode.AVG_ELO -> "${row.roundedAvgElo}"
                                            CreditSortMode.SONG_COUNT -> "${row.songCount}"
                                            CreditSortMode.ARTIST_REACH -> "${row.distinctArtistCount}"
                                        },
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.titleSmall.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = accent,
                                    )
                                    Text(
                                        text = when (sortMode) {
                                            CreditSortMode.CREDIT_SCORE -> "Writer Score"
                                            CreditSortMode.AVG_ELO -> "Avg Elo"
                                            CreditSortMode.SONG_COUNT -> "Songs"
                                            CreditSortMode.ARTIST_REACH -> "Artists"
                                        },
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
                                        .background(accent),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CreditDetailBottomSheet(
    credit: CreditStatsRow,
    onTrackClick: (TrackEloEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val personNorm = remember(credit.personName) {
        SongwriterMetadataResolver.normalizeForMatch(credit.personName)
    }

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
                        text = credit.personName,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val songWord = if (credit.songCount == 1) "song" else "songs"
                    val artistWord = if (credit.distinctArtistCount == 1) "artist" else "artists"
                    Text(
                        text = "${credit.rolesLabel} · ${credit.songCount} $songWord across ${credit.distinctArtistCount} $artistWord",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close songwriter details",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Writer Score",
                    value = "${credit.roundedScore}",
                    accentColor = studio.emerald,
                    infoTooltip = MetricDefinitions.CREDIT_SCORE,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Avg Song Elo",
                    value = "${credit.roundedAvgElo}",
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Artists",
                    value = "${credit.distinctArtistCount}",
                    accentColor = studio.amber,
                    modifier = Modifier.weight(1f),
                )
            }

            if (credit.collaboratorArtists.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    credit.collaboratorArtists.forEach { artist ->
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
                text = "Credited Songs in Your Library",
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
                    items = credit.topTracks.take(50),
                    key = { _, t -> t.trackId },
                ) { index, track ->
                    val isWriter = track.parsedSongwriters().any {
                        SongwriterMetadataResolver.normalizeForMatch(it) == personNorm
                    }
                    val isProducer = track.parsedProducers().any {
                        SongwriterMetadataResolver.normalizeForMatch(it) == personNorm
                    }
                    val roleBadge = when {
                        isWriter && isProducer -> "Writer · Prod"
                        isWriter -> "Writer"
                        isProducer -> "Producer"
                        else -> null
                    }
                    StatsCompactTrackRow(
                        rank = index + 1,
                        track = track,
                        trailingPrimary = formatElo(track.elo),
                        trailingSecondary = "T${track.currentTier}",
                        accentColor = studio.emerald,
                        badgeText = roleBadge,
                        onClick = { onTrackClick(track) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CreditsEnrichDialog(
    uncheckedCount: Int,
    checkedCount: Int,
    onStart: (forceRefresh: Boolean) -> Unit,
    onClearCredits: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    var forceRefresh by remember { mutableStateOf(uncheckedCount == 0) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = "Fetch Songwriter & Producer Credits",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Uses MusicBrainz's free open credits database (grouped by album release & ISRC at 1 request/sec) to look up songwriters, composers, lyricists, and producers. You can pause anytime and resume later.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (checkedCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { forceRefresh = !forceRefresh },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = forceRefresh,
                            onCheckedChange = { forceRefresh = it },
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Re-check all songs (including already checked)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    OutlinedButton(
                        onClick = onClearCredits,
                        border = BorderStroke(1.dp, studio.rose.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.rose),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("credits_clear_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Clear Fetched Credits")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onStart(forceRefresh) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("credits_start_confirm_button"),
            ) {
                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (uncheckedCount > 0 && !forceRefresh) "Fetch ($uncheckedCount)" else "Start Fetch")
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
