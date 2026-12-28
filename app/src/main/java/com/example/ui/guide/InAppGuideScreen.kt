package com.example.ui.guide

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.guide.GuideCategory
import com.example.domain.guide.GuideRegistry
import com.example.domain.guide.GuideTopic
import com.example.domain.guide.GuideTopicId
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

/**
 * Reusable accessible 48dp `(?)` help button linking directly to a compile-time [GuideTopicId].
 */
@Composable
fun InlineHelpButton(
    topicId: GuideTopicId,
    onOpenHelp: (GuideTopicId) -> Unit,
    contentDescription: String = "Explain this feature",
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    IconButton(
        onClick = { onOpenHelp(topicId) },
        modifier = modifier.testTag("inline_help_${topicId.name.lowercase()}"),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
            contentDescription = contentDescription,
            tint = studio.sky,
            modifier = Modifier.size(19.dp),
        )
    }
}

/**
 * Lightweight contextual bottom sheet triggered by any [InlineHelpButton],
 * displaying What / Why / Example + live default summary with a jump into the full Guide.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContextualHelpSheet(
    topicId: GuideTopicId,
    onDismiss: () -> Unit,
    onOpenFullGuide: (GuideTopicId) -> Unit,
) {
    val studio = LocalStudioColors.current
    val topic = remember(topicId) { GuideRegistry.topicById(topicId) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 20.dp)
                .testTag("contextual_help_sheet_${topicId.name.lowercase()}"),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    color = studio.skyContainer,
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.45f)),
                    shape = MaterialTheme.shapes.extraSmall,
                ) {
                    Text(
                        text = topic.category.label.uppercase(),
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = studio.sky,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = topic.title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = topic.whatItDoes,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(12.dp))
            WhyUseCallout(whyUseIt = topic.whyUseIt)

            topic.examples.firstOrNull()?.let { ex ->
                Spacer(modifier = Modifier.height(10.dp))
                ExampleCallout(title = ex.title, body = ex.body)
            }

            if (!topic.liveDefaultSummary.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                LiveDefaultPill(text = topic.liveDefaultSummary)
            }

            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("contextual_help_close_button"),
                ) {
                    Text("Got It", style = MaterialTheme.typography.labelLarge)
                }
                Button(
                    onClick = {
                        onDismiss()
                        onOpenFullGuide(topic.id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.sky,
                        contentColor = MaterialTheme.colorScheme.onSecondary,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("contextual_help_open_full_guide_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Read in Full Guide", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/**
 * Full-screen Anki-inspired searchable User Guide & Manual, accessible from Settings or any `(?)` sheet.
 */
@Composable
fun InAppGuideScreen(
    initialTopicId: GuideTopicId? = null,
    onClose: () -> Unit,
    onReplayWelcomeSlides: () -> Unit,
    onOpenSetupWizard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<GuideCategory?>(null) }
    var expandedTopicIds by remember(initialTopicId) {
        mutableStateOf(
            if (initialTopicId != null) setOf(initialTopicId)
            else setOf(GuideTopicId.TIERS_AND_MODES, GuideTopicId.WORKFLOW_NEW_USER_FIRST_WEEK),
        )
    }

    val filteredTopics = remember(searchQuery, selectedCategory) {
        GuideRegistry.search(searchQuery, selectedCategory)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(initialTopicId) {
        if (initialTopicId != null) {
            selectedCategory = null
            searchQuery = ""
            expandedTopicIds = expandedTopicIds + initialTopicId
            val targetIdx = GuideRegistry.allTopics.indexOfFirst { it.id == initialTopicId }
            if (targetIdx >= 0) {
                // +1 offset accounts for the quick-actions card at index 0
                listState.animateScrollToItem(targetIdx + 1)
            }
        }
    }

    BackHandler(onBack = onClose)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("in_app_guide_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("guide_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Close User Guide",
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "User Guide & Manual",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "${GuideRegistry.allTopics.size} topics · explanations, trade-offs & workflows",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Search bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        text = "Search Elo, Audit, anchors, album swap, workflows…",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = studio.sky,
                    unfocusedBorderColor = studio.borderStrong,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .testTag("guide_search_input"),
            )

            // Category filter chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "cat_all") {
                    GuideFilterChip(
                        label = "All",
                        selected = selectedCategory == null,
                        onClick = { selectedCategory = null },
                        testTag = "guide_filter_all",
                    )
                }
                items(GuideCategory.entries, key = { it.name }) { cat ->
                    GuideFilterChip(
                        label = cat.label,
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                        testTag = "guide_filter_${cat.name.lowercase()}",
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (searchQuery.isBlank() && selectedCategory == null) {
                    item(key = "guide_quick_actions") {
                        StudioCard(
                            containerColor = studio.surfaceElevated,
                            borderColor = studio.emerald.copy(alpha = 0.35f),
                            contentPadding = 14.dp,
                        ) {
                            Text(
                                text = "INTERACTIVE WALKTHROUGHS",
                                style = MaterialTheme.typography.labelSmall,
                                color = studio.emerald,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Revisit the quick visual overview or launch the guided playlist setup wizard anytime.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onReplayWelcomeSlides,
                                    border = BorderStroke(1.dp, studio.borderStrong),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("guide_replay_slides_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.PlayCircleOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Intro Slides", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Button(
                                    onClick = onOpenSetupWizard,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = studio.emerald,
                                        contentColor = MaterialTheme.colorScheme.onPrimary,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("guide_open_wizard_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.RocketLaunch,
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Setup Wizard", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }

                if (filteredTopics.isEmpty()) {
                    item(key = "guide_empty") {
                        StudioCard(contentPadding = 20.dp) {
                            Text(
                                text = "No matching guide topics",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Try searching for Elo, Audit, anchors, album upgrade, cumulative, or workflows.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(filteredTopics, key = { it.id.name }) { topic ->
                        val isExpanded = topic.id in expandedTopicIds || searchQuery.isNotBlank()
                        GuideTopicCard(
                            topic = topic,
                            expanded = isExpanded,
                            onToggle = {
                                expandedTopicIds = if (topic.id in expandedTopicIds) {
                                    expandedTopicIds - topic.id
                                } else {
                                    expandedTopicIds + topic.id
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    val studio = LocalStudioColors.current
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (selected) studio.skyContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) studio.sky else studio.borderStrong,
        ),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag(testTag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                color = if (selected) studio.sky else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun GuideTopicCard(
    topic: GuideTopic,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val categoryAccent = when (topic.category) {
        GuideCategory.GETTING_STARTED -> studio.emerald
        GuideCategory.RANKING_ELO -> studio.sky
        GuideCategory.AUDIT_ALBUMS -> studio.violet
        GuideCategory.SUGGESTIONS -> studio.amber
        GuideCategory.SETTINGS_REFERENCE -> studio.sky
        GuideCategory.WORKFLOWS -> studio.emerald
    }

    StudioCard(
        borderColor = if (expanded) categoryAccent.copy(alpha = 0.45f) else studio.border,
        contentPadding = 0.dp,
        modifier = Modifier.testTag("guide_topic_card_${topic.id.name.lowercase()}"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = topic.category.label.uppercase(),
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = categoryAccent,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = topic.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = topic.shortSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (expanded) 4 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse ${topic.title}" else "Expand ${topic.title}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = studio.border)

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "WHAT IT DOES",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = topic.whatItDoes,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    WhyUseCallout(whyUseIt = topic.whyUseIt)

                    for (example in topic.examples) {
                        ExampleCallout(title = example.title, body = example.body)
                    }

                    if (!topic.liveDefaultSummary.isNullOrBlank()) {
                        LiveDefaultPill(text = topic.liveDefaultSummary)
                    }
                }
            }
        }
    }
}

@Composable
private fun WhyUseCallout(whyUseIt: String) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.amberContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.35f)),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.Lightbulb,
                contentDescription = null,
                tint = studio.amber,
                modifier = Modifier.size(18.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "WHY & WHEN TO USE IT",
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.amber,
                )
                Text(
                    text = whyUseIt,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun ExampleCallout(title: String, body: String) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.borderStrong),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = studio.emerald,
                modifier = Modifier.size(17.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "EXAMPLE · $title",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = studio.emerald,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LiveDefaultPill(text: String) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.skyContainer.copy(alpha = 0.4f),
        border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.35f)),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                fontWeight = FontWeight.Medium,
            ),
            color = studio.sky,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}
