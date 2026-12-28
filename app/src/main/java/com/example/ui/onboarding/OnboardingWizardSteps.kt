package com.example.ui.onboarding

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PlaylistAdd
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.store.AppSettings
import com.example.domain.OnboardingCompletionReport
import com.example.domain.OnboardingExecutionProgress
import com.example.domain.OnboardingImportSource
import com.example.domain.OnboardingSlotMode
import com.example.domain.OnboardingStepState
import com.example.domain.guide.GuideTopicId
import com.example.ui.guide.InlineHelpButton
import com.example.ui.theme.LocalStudioColors

@Composable
fun WizardStepConnectSpotify(
    state: OnboardingUiState,
    onConnectClick: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onCustomClientIdChange: (String) -> Unit,
) {
    val studio = LocalStudioColors.current

    Text(
        text = "Connect your Spotify account",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Text(
        text = "Sign in securely with Spotify so the app can read your Liked Songs or playlists, create your tier playlists, and sync rankings when you choose.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (state.authState.isConnected) {
        Surface(
            color = studio.emeraldContainer,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = "Connected",
                    tint = studio.emerald,
                    modifier = Modifier.size(28.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Connected to Spotify",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = studio.emerald,
                    )
                    Text(
                        text = state.authState.userDisplayName?.let { "Signed in as $it" }
                            ?: "Ready to configure your playlists.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    } else if (state.settings.mockDevModeEnabled) {
        Surface(
            color = studio.amberContainer,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Offline Mock Dev Mode active",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = studio.amber,
                )
                Text(
                    text = "You can continue directly through the wizard using the bundled demo library.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    } else {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(26.dp),
                    )
                    Column {
                        Text(
                            text = "One-tap PKCE sign-in",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "No passwords stored · revoke anytime in Spotify",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Button(
                    onClick = onConnectClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .testTag("onboarding_connect_spotify_button"),
                ) {
                    Text("Connect with Spotify", fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    // Client ID is hidden by default — tucked behind an optional collapsed Advanced disclosure
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, studio.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClick = onToggleAdvanced)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Advanced · Custom Spotify Client ID",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    imageVector = if (state.showAdvancedClientId) {
                        Icons.Outlined.ExpandLess
                    } else {
                        Icons.Outlined.ExpandMore
                    },
                    contentDescription = if (state.showAdvancedClientId) "Hide" else "Show",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = state.showAdvancedClientId) {
                Column(
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (state.settings.hasBuiltInClientId) {
                            "A default Client ID is already built into this app. Only enter a custom 32-character Client ID if you host your own Spotify Developer app."
                        } else {
                            "Self-hosted build without a bundled Client ID: paste your 32-character Spotify Developer Client ID below."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = state.customClientIdInput,
                        onValueChange = onCustomClientIdChange,
                        singleLine = true,
                        label = { Text("Custom Spotify Client ID (optional)") },
                        placeholder = { Text("32-character hex ID") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("onboarding_custom_client_id_input"),
                    )
                }
            }
        }
    }
}

@Composable
fun WizardStepChooseTiers(
    selectedTierCount: Int,
    onSelectTierCount: (Int) -> Unit,
    onOpenHelpTopic: (GuideTopicId) -> Unit,
) {
    val studio = LocalStudioColors.current

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "How many tiers do you want?",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        InlineHelpButton(
            topicId = GuideTopicId.TIERS_AND_MODES,
            onOpenHelp = onOpenHelpTopic,
            contentDescription = "Learn about 1 to 4 tier modes",
        )
    }

    Text(
        text = "You can always change this later in Settings. More tiers give you separate playlists for favorites vs. casual listens.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    val options = listOf(
        Triple(
            1,
            "1 Tier · Single Ranked Playlist",
            "Simplest start. Rank one playlist head-to-head without managing separate tier playlists.",
        ),
        Triple(
            2,
            "2 Tiers · Favorites + Library",
            "Great for a clean split: your top-shelf favorites in Tier 1 and everything else in Tier 2.",
        ),
        Triple(
            3,
            "3 Tiers · Favorites, Great & Good (Recommended)",
            "Sweet spot for most libraries — clear top shelf, strong rotation, and casual backlog.",
        ),
        Triple(
            4,
            "4 Tiers · Full Ladder + Archive",
            "Best for large collections (500+ songs) with an Archive vault for deep cuts.",
        ),
    )

    options.forEach { (count, title, desc) ->
        val selected = selectedTierCount == count
        Surface(
            color = if (selected) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) studio.emerald else studio.border,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSelectTierCount(count) }
                .testTag("onboarding_tier_option_$count"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { onSelectTierCount(count) },
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) studio.emerald else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun WizardStepConfigurePlaylists(
    state: OnboardingUiState,
    onSlotModeChange: (Int, OnboardingSlotMode) -> Unit,
    onSlotNewNameChange: (Int, String) -> Unit,
    onSlotExistingChange: (Int, String) -> Unit,
    onToggleCumulative: (Boolean) -> Unit,
    onCum12NameChange: (String) -> Unit,
    onCum13NameChange: (String) -> Unit,
    onOpenHelpTopic: (GuideTopicId) -> Unit,
) {
    val studio = LocalStudioColors.current

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "Set up your playlists",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        InlineHelpButton(
            topicId = GuideTopicId.CUMULATIVE_AUTO_POPULATE,
            onOpenHelp = onOpenHelpTopic,
            contentDescription = "Learn about tier and cumulative playlists",
        )
    }

    Text(
        text = "Let us create private playlists on Spotify with editable names, or link playlists you already maintain.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    state.tierSlots.forEach { slot ->
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = slot.roleLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = slot.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = slot.mode == OnboardingSlotMode.CREATE_NEW,
                        onClick = { onSlotModeChange(slot.tierNumber, OnboardingSlotMode.CREATE_NEW) },
                        label = { Text("Create New") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.PlaylistAdd,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("onboarding_slot_${slot.tierNumber}_create"),
                    )
                    FilterChip(
                        selected = slot.mode == OnboardingSlotMode.LINK_EXISTING,
                        onClick = { onSlotModeChange(slot.tierNumber, OnboardingSlotMode.LINK_EXISTING) },
                        label = { Text("Link Existing") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.LibraryMusic,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("onboarding_slot_${slot.tierNumber}_link"),
                    )
                }

                if (slot.mode == OnboardingSlotMode.CREATE_NEW) {
                    OutlinedTextField(
                        value = slot.newPlaylistName,
                        onValueChange = { onSlotNewNameChange(slot.tierNumber, it) },
                        singleLine = true,
                        label = { Text("New Spotify playlist name") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("onboarding_slot_${slot.tierNumber}_name_input"),
                    )
                    if (!slot.createdPlaylistId.isNullOrBlank()) {
                        Text(
                            text = "Already created on Spotify (${slot.createdPlaylistId}) — will reuse on retry.",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.emerald,
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = slot.existingPlaylistInput,
                        onValueChange = { onSlotExistingChange(slot.tierNumber, it) },
                        singleLine = true,
                        label = { Text("Spotify playlist link or ID") },
                        placeholder = { Text("https://open.spotify.com/playlist/...") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("onboarding_slot_${slot.tierNumber}_existing_input"),
                    )
                }
            }
        }
    }

    if (state.selectedTierCount >= 3) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Also create Cumulative playlists",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (state.selectedTierCount == 3) {
                                "Optional Tiers 1–2 playlist for shuffling all your favorites & greats together."
                            } else {
                                "Optional Tiers 1–2 and Tiers 1–3 playlists for broader shuffle listening."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = state.createCumulativePlaylists,
                        onCheckedChange = onToggleCumulative,
                        modifier = Modifier.testTag("onboarding_cumulative_switch"),
                    )
                }

                AnimatedVisibility(visible = state.createCumulativePlaylists) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.cumulative12Name,
                            onValueChange = onCum12NameChange,
                            singleLine = true,
                            label = { Text("Cumulative Tiers 1–2 name") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (state.selectedTierCount >= 4) {
                            OutlinedTextField(
                                value = state.cumulative13Name,
                                onValueChange = onCum13NameChange,
                                singleLine = true,
                                label = { Text("Cumulative Tiers 1–3 name") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WizardStepImportAndLaunch(
    state: OnboardingUiState,
    onImportSourceChange: (OnboardingImportSource) -> Unit,
    onSourcePlaylistChange: (String) -> Unit,
    onTargetTierChange: (Int) -> Unit,
    onSingleSeedStyleChange: (String) -> Unit,
    onOpenHelpTopic: (GuideTopicId) -> Unit,
) {
    val studio = LocalStudioColors.current

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "Bring in your starting songs",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        InlineHelpButton(
            topicId = GuideTopicId.GETTING_STARTED_IMPORT,
            onOpenHelp = onOpenHelpTopic,
            contentDescription = "Learn about importing starting songs",
        )
    }

    Text(
        text = "Choose where to pull your initial songs from. Nothing is ever deleted from your Liked Songs or source playlist.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    ImportSourceCard(
        selected = state.importSource == OnboardingImportSource.LIKED_SONGS,
        icon = Icons.Outlined.FavoriteBorder,
        title = "Spotify Liked Songs",
        subtitle = "Copies your saved Liked Songs into your chosen starting tier.",
        testTag = "onboarding_import_liked",
        onClick = { onImportSourceChange(OnboardingImportSource.LIKED_SONGS) },
    )

    ImportSourceCard(
        selected = state.importSource == OnboardingImportSource.EXISTING_PLAYLIST,
        icon = Icons.Outlined.LibraryMusic,
        title = "Import from an Existing Playlist",
        subtitle = "Paste any Spotify playlist link or ID to copy its tracks in.",
        testTag = "onboarding_import_playlist",
        onClick = { onImportSourceChange(OnboardingImportSource.EXISTING_PLAYLIST) },
    )

    AnimatedVisibility(visible = state.importSource == OnboardingImportSource.EXISTING_PLAYLIST) {
        OutlinedTextField(
            value = state.sourcePlaylistInput,
            onValueChange = onSourcePlaylistChange,
            singleLine = true,
            label = { Text("Source Spotify playlist link or ID") },
            placeholder = { Text("https://open.spotify.com/playlist/...") },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("onboarding_import_source_input"),
        )
    }

    ImportSourceCard(
        selected = state.importSource == OnboardingImportSource.NONE,
        icon = Icons.Outlined.SkipNext,
        title = "Skip Import (Playlists already populated)",
        subtitle = "Just save my tier setup and seed directly from the linked playlists.",
        testTag = "onboarding_import_none",
        onClick = { onImportSourceChange(OnboardingImportSource.NONE) },
    )

    if (state.importSource != OnboardingImportSource.NONE && state.selectedTierCount >= 2) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Which tier should receive imported songs?",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (1..state.selectedTierCount).forEach { tier ->
                        FilterChip(
                            selected = state.targetImportTier == tier,
                            onClick = { onTargetTierChange(tier) },
                            label = { Text("Tier $tier") },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("onboarding_target_tier_$tier"),
                        )
                    }
                }
                Text(
                    text = "Why Tier 2 is recommended: starting in a middle tier gives every song room to climb into Tier 1 favorites or settle lower as you rank.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (state.selectedTierCount == 1) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, studio.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Starting Elo Style",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.singlePlaylistSeedStyle != AppSettings.SEED_STYLE_PLAYLIST_ORDER,
                        onClick = { onSingleSeedStyleChange(AppSettings.SEED_STYLE_NEUTRAL_1500) },
                        label = { Text("Neutral 1500") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    FilterChip(
                        selected = state.singlePlaylistSeedStyle == AppSettings.SEED_STYLE_PLAYLIST_ORDER,
                        onClick = { onSingleSeedStyleChange(AppSettings.SEED_STYLE_PLAYLIST_ORDER) },
                        label = { Text("Playlist Order") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
                Text(
                    text = "Neutral 1500 gives every song an equal fresh start. Playlist Order respects your current top-to-bottom order (2000 → 1600).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ImportSourceCard(
    selected: Boolean,
    icon: ImageVector,
    title: String,
    subtitle: String,
    testTag: String,
    onClick: () -> Unit,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = if (selected) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) studio.emerald else studio.border,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) studio.emerald else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RadioButton(selected = selected, onClick = onClick)
        }
    }
}

@Composable
fun OnboardingProgressCard(
    progress: OnboardingExecutionProgress,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, studio.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.5.dp,
                )
                Text(
                    text = progress.headline,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            progress.rateLimitNote?.let { note ->
                Surface(
                    color = studio.amberContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.amber,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            HorizontalDivider(color = studio.border)

            progress.rows.forEach { row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    when (row.state) {
                        OnboardingStepState.DONE -> Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = "Done",
                            tint = studio.emerald,
                            modifier = Modifier.size(20.dp),
                        )
                        OnboardingStepState.RUNNING -> CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        OnboardingStepState.FAILED -> Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = "Failed",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp),
                        )
                        OnboardingStepState.SKIPPED, OnboardingStepState.PENDING -> Icon(
                            imageVector = Icons.Outlined.RadioButtonUnchecked,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = row.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        row.detail?.let { detail ->
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun OnboardingCompletionCard(
    report: OnboardingCompletionReport,
    onOpenGuide: () -> Unit,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.emeraldContainer,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = "Setup complete",
                tint = studio.emerald,
                modifier = Modifier.size(38.dp),
            )
            Text(
                text = "Your ranking library is ready!",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = buildString {
                    append("${report.seededTrackCount} songs seeded across ${report.tierCount} ")
                    append(if (report.tierCount == 1) "playlist" else "tiers")
                    if (report.importedTrackCount > 0 && report.targetImportTier != null) {
                        append(" (${report.importedTrackCount} imported into Tier ${report.targetImportTier})")
                    }
                    append(".")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (report.createdPlaylists.isNotEmpty()) {
                HorizontalDivider(color = studio.emerald.copy(alpha = 0.25f))
                Text(
                    text = "Created on Spotify",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = studio.emerald,
                )
                report.createdPlaylists.forEach { (name, _) ->
                    Text(
                        text = "• $name",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            if (report.skippedLocalFilesCount > 0) {
                Text(
                    text = "Note: ${report.skippedLocalFilesCount} local audio file(s) were skipped during Spotify playlist copy because Spotify's API only copies streaming tracks.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = onOpenGuide,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("onboarding_complete_open_guide"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Browse User Guide & Workflows")
            }
        }
    }
}
