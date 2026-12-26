package com.example.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.store.EloModifierRule
import com.example.data.store.sanitizePlaylistId
import com.example.domain.ModifierRuleProgress
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun ModifierRulesCard(
    rules: List<EloModifierRule>,
    onUpsertRule: (EloModifierRule) -> Unit,
    onDeleteRule: (String) -> Unit,
    onResetDefaults: () -> Unit,
    triggeringRuleId: String? = null,
    triggeringRuleProgress: ModifierRuleProgress? = null,
    isAnyBusy: Boolean = false,
    hasSeededTracks: Boolean = true,
    isDbFrozen: Boolean = false,
    onTriggerRule: (EloModifierRule) -> Unit = {},
    expanded: Boolean = false,
    onToggleExpanded: () -> Unit = {},
) {
    val studio = LocalStudioColors.current
    val sortedRules = remember(rules) { EloModifierRule.sortByEloDelta(rules) }
    var editingRule by remember { mutableStateOf<EloModifierRule?>(null) }
    var isAddingNew by remember { mutableStateOf(false) }
    var confirmTriggerRule by remember { mutableStateOf<EloModifierRule?>(null) }

    if (isAddingNew || editingRule != null) {
        ModifierRuleEditorDialog(
            initial = editingRule,
            onDismiss = {
                isAddingNew = false
                editingRule = null
            },
            onSave = { saved ->
                onUpsertRule(saved)
                isAddingNew = false
                editingRule = null
            },
        )
    }

    val pendingTrigger = confirmTriggerRule
    if (pendingTrigger != null) {
        val deltaRounded = pendingTrigger.eloDelta.roundToInt()
        val deltaLabel = if (deltaRounded >= 0) "+$deltaRounded Elo" else "$deltaRounded Elo"
        val accent = if (deltaRounded >= 0) studio.emerald else studio.amber
        AlertDialog(
            onDismissRequest = { confirmTriggerRule = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = "Trigger \"${pendingTrigger.name}\" Now?",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Text(
                    text = buildString {
                        append("This will fetch playlist ${pendingTrigger.playlistId} and apply $deltaLabel ")
                        append("to every matching song already in your Elo database without re-seeding globally or resetting match history.")
                        if (pendingTrigger.excludeTier1) {
                            append("\n\nTier 1 songs will be skipped (Exclude Tier 1 is enabled).")
                        }
                        append("\n\nLarge playlists continue safely in the background with a progress notification. Running a rule more than once applies $deltaLabel again on top of current Elo.")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val ruleToRun = pendingTrigger
                        confirmTriggerRule = null
                        onTriggerRule(ruleToRun)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("confirm_trigger_modifier_rule_${pendingTrigger.id}"),
                ) {
                    Text("Apply $deltaLabel")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmTriggerRule = null },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    CollapsibleSettingsCard(
        title = "Elo Seeding Modifier Rules",
        summary = when {
            sortedRules.isEmpty() -> "No rules configured"
            sortedRules.size == 1 -> "1 rule configured"
            else -> "${sortedRules.size} rules configured"
        },
        expanded = expanded,
        onToggleExpanded = onToggleExpanded,
        testTag = "settings_section_header_modifier_rules",
    ) {
        Text(
            text = "Optional playlists sorted by Elo adjustment (highest boost to largest penalty). Trigger any rule on demand to adjust matching songs without re-seeding globally.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(12.dp))

        if (sortedRules.isEmpty()) {
            Text(
                text = "No modifier rules configured. Add a playlist rule below or restore the defaults.",
                style = MaterialTheme.typography.bodySmall,
                color = studio.muted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                sortedRules.forEachIndexed { idx, rule ->
                    if (idx > 0) {
                        HorizontalDivider(color = studio.border)
                    }
                    val deltaRounded = rule.eloDelta.roundToInt()
                    val deltaLabel = if (deltaRounded >= 0) "+$deltaRounded Elo" else "$deltaRounded Elo"
                    val accent = if (deltaRounded >= 0) studio.emerald else studio.amber
                    val isThisTriggering = triggeringRuleId == rule.id
                    val canTriggerThis = !isAnyBusy &&
                        triggeringRuleId == null &&
                        hasSeededTracks &&
                        !isDbFrozen &&
                        rule.playlistId.isNotBlank()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = rule.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = deltaLabel,
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = accent,
                                    )
                                }
                                Text(
                                    text = buildString {
                                        append(rule.playlistId.ifBlank { "No playlist ID" })
                                        if (rule.excludeTier1) append(" · Excludes Tier 1")
                                    },
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = studio.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { editingRule = rule },
                                enabled = triggeringRuleId == null,
                                modifier = Modifier.testTag("edit_modifier_rule_${rule.id}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Edit,
                                    contentDescription = "Edit ${rule.name}",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            IconButton(
                                onClick = { onDeleteRule(rule.id) },
                                enabled = triggeringRuleId == null,
                                modifier = Modifier.testTag("delete_modifier_rule_${rule.id}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = "Delete ${rule.name}",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = { confirmTriggerRule = rule },
                            enabled = canTriggerThis,
                            border = BorderStroke(
                                1.dp,
                                if (canTriggerThis) accent.copy(alpha = 0.55f) else studio.border,
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = accent),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("trigger_modifier_rule_${rule.id}"),
                        ) {
                            if (isThisTriggering) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = accent,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Applying $deltaLabel…", style = MaterialTheme.typography.labelMedium)
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Trigger Rule Now", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        val activeProgress = triggeringRuleProgress?.takeIf {
                            isThisTriggering && it.ruleId == rule.id && it.isMultiCall
                        }
                        AnimatedVisibility(
                            visible = activeProgress != null,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically(),
                        ) {
                            activeProgress?.let { progress ->
                                val barColor = if (progress.isRateLimited) studio.amber else accent
                                val targetFraction = progress.fraction
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp)
                                        .testTag("modifier_rule_progress_${rule.id}"),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (targetFraction != null) {
                                        val animatedFraction by animateFloatAsState(
                                            targetValue = targetFraction,
                                            label = "modifier_rule_progress_fraction",
                                        )
                                        LinearProgressIndicator(
                                            progress = { animatedFraction },
                                            color = barColor,
                                            trackColor = studio.surfaceElevated,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                        )
                                    } else {
                                        LinearProgressIndicator(
                                            color = barColor,
                                            trackColor = studio.surfaceElevated,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = progress.message,
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            ),
                                            color = if (progress.isRateLimited) studio.amber else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        val rightLabel = progress.percent?.let { "$it%" }
                                            ?: if (progress.isRateLimited) "Waiting" else "Syncing"
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = rightLabel,
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = barColor,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { isAddingNew = true },
                enabled = triggeringRuleId == null,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("add_modifier_rule_button"),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Add Rule", style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = onResetDefaults,
                enabled = triggeringRuleId == null,
                border = BorderStroke(1.dp, studio.borderStrong),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("reset_modifiers_button"),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Defaults", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun ModifierRuleEditorDialog(
    initial: EloModifierRule?,
    onDismiss: () -> Unit,
    onSave: (EloModifierRule) -> Unit,
) {
    val studio = LocalStudioColors.current
    var nameInput by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var playlistIdInput by remember(initial) { mutableStateOf(initial?.playlistId.orEmpty()) }
    var isPositive by remember(initial) { mutableStateOf((initial?.eloDelta ?: 50.0) >= 0.0) }
    var pointsInput by remember(initial) {
        mutableStateOf(abs(initial?.eloDelta ?: 50.0).roundToInt().toString())
    }
    var excludeTier1 by remember(initial) { mutableStateOf(initial?.excludeTier1 ?: false) }

    val cleanId = sanitizePlaylistId(playlistIdInput)
    val parsedPoints = pointsInput.toDoubleOrNull()?.coerceIn(1.0, 500.0)
    val canSave = nameInput.isNotBlank() && cleanId.isNotBlank() && parsedPoints != null

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = if (initial == null) "Add Modifier Rule" else "Edit Modifier Rule",
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("Rule Name", style = MaterialTheme.typography.labelMedium) },
                    placeholder = { Text("e.g. Promote? or Replay Favorites", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.small,
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = studio.borderStrong,
                        focusedBorderColor = studio.emerald,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("modifier_dialog_name_input"),
                )

                OutlinedTextField(
                    value = playlistIdInput,
                    onValueChange = { playlistIdInput = it },
                    label = { Text("Spotify Playlist ID or Share Link", style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                    ),
                    shape = MaterialTheme.shapes.small,
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = studio.borderStrong,
                        focusedBorderColor = studio.emerald,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("modifier_dialog_playlist_input"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = isPositive,
                        onClick = { isPositive = true },
                        label = { Text("+ Boost", style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.emeraldContainer,
                            selectedLabelColor = studio.emerald,
                        ),
                        modifier = Modifier.testTag("modifier_dialog_boost_chip"),
                    )
                    FilterChip(
                        selected = !isPositive,
                        onClick = { isPositive = false },
                        label = { Text("− Penalty", style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.amberContainer,
                            selectedLabelColor = studio.amber,
                        ),
                        modifier = Modifier.testTag("modifier_dialog_penalty_chip"),
                    )
                }

                OutlinedTextField(
                    value = pointsInput,
                    onValueChange = { raw -> pointsInput = raw.filter { it.isDigit() } },
                    label = { Text("Elo Adjustment (points)", style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.small,
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = studio.borderStrong,
                        focusedBorderColor = studio.emerald,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("modifier_dialog_points_input"),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Checkbox(
                        checked = excludeTier1,
                        onCheckedChange = { excludeTier1 = it },
                        modifier = Modifier.testTag("modifier_dialog_exclude_t1_checkbox"),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Exclude Tier 1 songs from this rule",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val signedDelta = if (isPositive) parsedPoints!! else -parsedPoints!!
                    onSave(
                        EloModifierRule(
                            id = initial?.id ?: "custom_${System.currentTimeMillis()}",
                            name = nameInput.trim(),
                            playlistId = cleanId,
                            eloDelta = signedDelta,
                            excludeTier1 = excludeTier1,
                        ),
                    )
                },
                enabled = canSave,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("modifier_dialog_save_button"),
            ) {
                Text("Save Rule")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
