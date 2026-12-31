package com.example.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.guide.GuideTopicId
import com.example.ui.theme.LocalStudioColors
import kotlinx.coroutines.launch

private data class WelcomeSlideData(
    val eyebrow: String,
    val title: String,
    val body: String,
    val icon: ImageVector,
    val bullets: List<Pair<String, String>>,
    val accentKind: SlideAccent,
)

private enum class SlideAccent {
    EMERALD,
    SKY,
    AMBER,
    VIOLET,
}

private val WELCOME_SLIDES = listOf(
    WelcomeSlideData(
        eyebrow = "ELO MUSIC RANKING",
        title = "Discover your true song rankings",
        body = "Instead of guessing where a song belongs out of hundreds, compare songs in quick bursts or head-to-head matchups and let an Elo + Rating Deviation engine settle the exact order.",
        icon = Icons.Outlined.TrendingUp,
        bullets = listOf(
            "Pure Elo" to "Your honest head-to-head preference rating.",
            "Rating Deviation (RD)" to "High for new songs so they climb fast, lower once proven.",
            "Non-destructive" to "Ratings live locally until you choose to sync to Spotify.",
        ),
        accentKind = SlideAccent.EMERALD,
    ),
    WelcomeSlideData(
        eyebrow = "1 TO 4 TIERS",
        title = "Start with 1 playlist or build a tier ladder",
        body = "Begin with a single playlist or split your library into 2–4 Spotify tier playlists. We can auto-create fresh playlists for you and import your Liked Songs or an existing playlist.",
        icon = Icons.Outlined.Layers,
        bullets = listOf(
            "1 Tier (Single Playlist)" to "Zero setup overhead — rank one favorite playlist.",
            "2–4 Tiers" to "Favorites at the top, Great/Good/Archive underneath.",
            "Smart promotions" to "Songs that climb in Elo automatically suggest moving up a tier.",
        ),
        accentKind = SlideAccent.SKY,
    ),
    WelcomeSlideData(
        eyebrow = "THREE WAYS TO RANK",
        title = "Rank the way you actually listen",
        body = "Whether you have 20 seconds or an hour-long commute, pick the ranking flow that fits your mood.",
        icon = Icons.Outlined.Bolt,
        bullets = listOf(
            "Listening Sessions" to "Queue 10–30 songs, listen naturally, then rank the burst.",
            "Quick Compare" to "Rapid A vs. B cards with live Spotify playback.",
            "Binary Search" to "Drop a single new song into its exact spot in ~7 taps.",
        ),
        accentKind = SlideAccent.AMBER,
    ),
    WelcomeSlideData(
        eyebrow = "SPOTIFY TOOLKIT",
        title = "Keep playlists clean and always fresh",
        body = "Built-in maintenance tools keep your Spotify playlists tidy and prevent your top songs from getting stale.",
        icon = Icons.Outlined.FactCheck,
        bullets = listOf(
            "Audit Engine" to "Catches cross-tier duplicates, missing likes, and un-synced changes.",
            "Single → Album Upgrade" to "Replaces single releases with full album editions cleanly.",
            "Hot Factor" to "Boosts songs you're replaying right now so your current rotation stays fresh.",
        ),
        accentKind = SlideAccent.VIOLET,
    ),
)

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    startAtWizard: Boolean,
    onClose: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenHelpTopic: (GuideTopicId) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(startAtWizard) {
        viewModel.prepareSession(startAtWizard = startAtWizard)
    }

    val pagerState = rememberPagerState(pageCount = { WELCOME_SLIDES.size })
    val scope = rememberCoroutineScope()

    BackHandler(enabled = !state.isRunning) {
        when (state.phase) {
            OnboardingPhase.WELCOME_SLIDES -> {
                if (pagerState.currentPage > 0) {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                } else {
                    viewModel.markOnboardingCompleted()
                    onClose()
                }
            }
            OnboardingPhase.SETUP_WIZARD -> {
                if (state.completionReport != null) {
                    onClose()
                } else if (!viewModel.goBackWizardStep()) {
                    if (!startAtWizard) {
                        viewModel.prepareSession(startAtWizard = false)
                    } else {
                        onClose()
                    }
                }
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            OnboardingTopBar(
                phase = state.phase,
                wizardStep = state.wizardStep,
                isRunning = state.isRunning,
                isComplete = state.completionReport != null,
                canGoBack = when (state.phase) {
                    OnboardingPhase.WELCOME_SLIDES -> pagerState.currentPage > 0
                    OnboardingPhase.SETUP_WIZARD -> state.completionReport == null &&
                        (state.wizardStep.index > 0 || !startAtWizard)
                },
                onBack = {
                    when (state.phase) {
                        OnboardingPhase.WELCOME_SLIDES -> {
                            scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                        }
                        OnboardingPhase.SETUP_WIZARD -> {
                            if (!viewModel.goBackWizardStep() && !startAtWizard) {
                                viewModel.prepareSession(startAtWizard = false)
                            }
                        }
                    }
                },
                onSkip = {
                    viewModel.markOnboardingCompleted()
                    onClose()
                },
            )
        },
        bottomBar = {
            OnboardingBottomBar(
                state = state,
                currentSlide = pagerState.currentPage,
                totalSlides = WELCOME_SLIDES.size,
                onNextSlide = {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                },
                onStartWizard = { viewModel.enterSetupWizard() },
                onExploreApp = {
                    viewModel.markOnboardingCompleted()
                    onClose()
                },
                onOpenGuide = {
                    viewModel.markOnboardingCompleted()
                    onOpenGuide()
                },
                onNextWizardStep = { viewModel.goNextWizardStep() },
                onLaunchSetup = { viewModel.runSetup() },
                onFinish = onClose,
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            when (state.phase) {
                OnboardingPhase.WELCOME_SLIDES -> {
                    WelcomeSlidesBody(
                        pagerState = pagerState,
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 620.dp),
                    )
                }
                OnboardingPhase.SETUP_WIZARD -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 620.dp),
                    ) {
                        if (state.completionReport == null) {
                            WizardStepIndicator(
                                currentStep = state.wizardStep,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            when {
                                state.completionReport != null -> {
                                    OnboardingCompletionCard(
                                        report = state.completionReport!!,
                                        onOpenGuide = onOpenGuide,
                                    )
                                }
                                state.isRunning && state.executionProgress != null -> {
                                    OnboardingProgressCard(progress = state.executionProgress!!)
                                }
                                else -> {
                                    when (state.wizardStep) {
                                        WizardStep.CONNECT_SPOTIFY -> {
                                            WizardStepConnectSpotify(
                                                state = state,
                                                onConnectClick = { viewModel.connectSpotify(context) },
                                                onToggleAdvanced = viewModel::toggleAdvancedClientId,
                                                onCustomClientIdChange = viewModel::setCustomClientIdInput,
                                            )
                                        }
                                        WizardStep.CHOOSE_TIERS -> {
                                            WizardStepChooseTiers(
                                                selectedTierCount = state.selectedTierCount,
                                                onSelectTierCount = viewModel::selectTierCount,
                                                onOpenHelpTopic = onOpenHelpTopic,
                                            )
                                        }
                                        WizardStep.CONFIGURE_PLAYLISTS -> {
                                            WizardStepConfigurePlaylists(
                                                state = state,
                                                onSlotModeChange = viewModel::updateSlotMode,
                                                onSlotNewNameChange = viewModel::updateSlotNewName,
                                                onSlotExistingChange = viewModel::updateSlotExistingInput,
                                                onToggleCumulative = viewModel::setCreateCumulativePlaylists,
                                                onCum12NameChange = viewModel::setCumulative12Name,
                                                onCum13NameChange = viewModel::setCumulative13Name,
                                                onOpenHelpTopic = onOpenHelpTopic,
                                            )
                                        }
                                        WizardStep.IMPORT_AND_LAUNCH -> {
                                            WizardStepImportAndLaunch(
                                                state = state,
                                                onImportSourceChange = viewModel::setImportSource,
                                                onSourcePlaylistChange = viewModel::setSourcePlaylistInput,
                                                onTargetTierChange = viewModel::setTargetImportTier,
                                                onSingleSeedStyleChange = viewModel::setSinglePlaylistSeedStyle,
                                                onOpenHelpTopic = onOpenHelpTopic,
                                            )
                                        }
                                    }
                                }
                            }

                            state.errorMessage?.let { err ->
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(14.dp),
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingTopBar(
    phase: OnboardingPhase,
    wizardStep: WizardStep,
    isRunning: Boolean,
    isComplete: Boolean,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onSkip: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canGoBack && !isRunning) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("onboarding_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        } else {
            Spacer(modifier = Modifier.width(48.dp))
        }

        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = when (phase) {
                    OnboardingPhase.WELCOME_SLIDES -> "Spotify Ranker"
                    OnboardingPhase.SETUP_WIZARD -> if (isComplete) {
                        "Setup Complete"
                    } else {
                        "Guided Setup · ${wizardStep.index + 1}/${WizardStep.entries.size}"
                    }
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        if (!isRunning && !isComplete) {
            TextButton(
                onClick = onSkip,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("onboarding_skip_button"),
            ) {
                Text(
                    text = "Skip",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Spacer(modifier = Modifier.width(48.dp))
        }
    }
}

@Composable
private fun WelcomeSlidesBody(
    pagerState: androidx.compose.foundation.pager.PagerState,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) { page ->
            val slide = WELCOME_SLIDES[page]
            val accent = when (slide.accentKind) {
                SlideAccent.EMERALD -> studio.emerald
                SlideAccent.SKY -> studio.sky
                SlideAccent.AMBER -> studio.amber
                SlideAccent.VIOLET -> studio.violet
            }
            val accentContainer = when (slide.accentKind) {
                SlideAccent.EMERALD -> studio.emeraldContainer
                SlideAccent.SKY -> studio.skyContainer
                SlideAccent.AMBER -> studio.amberContainer
                SlideAccent.VIOLET -> studio.violetContainer
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // Hero Visual Card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    accentContainer,
                                    MaterialTheme.colorScheme.surfaceVariant,
                                ),
                            ),
                        )
                        .padding(24.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Surface(
                            color = accent.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                        ) {
                            Icon(
                                imageVector = slide.icon,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier
                                    .padding(14.dp)
                                    .size(32.dp),
                            )
                        }
                        Text(
                            text = slide.eyebrow,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = accent,
                        )
                        Text(
                            text = slide.title,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = slide.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Key takeaways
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
                        slide.bullets.forEach { (heading, desc) ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .size(18.dp),
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = heading,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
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
            }
        }

        // Spring-animated page dots
        Row(
            modifier = Modifier.padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(WELCOME_SLIDES.size) { idx ->
                val selected = idx == pagerState.currentPage
                val width by animateDpAsState(
                    targetValue = if (selected) 26.dp else 8.dp,
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "dot_width",
                )
                val color by animateColorAsState(
                    targetValue = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                    label = "dot_color",
                )
                Box(
                    modifier = Modifier
                        .height(8.dp)
                        .width(width)
                        .clip(CircleShape)
                        .background(color),
                )
            }
        }
    }
}

@Composable
private fun WizardStepIndicator(
    currentStep: WizardStep,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WizardStep.entries.forEach { step ->
            val isActive = step == currentStep
            val isCompleted = step.index < currentStep.index
            val barColor = when {
                isActive -> MaterialTheme.colorScheme.primary
                isCompleted -> studio.emerald.copy(alpha = 0.65f)
                else -> studio.borderStrong
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(barColor),
                )
                Text(
                    text = step.shortTitle,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                    color = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun OnboardingBottomBar(
    state: OnboardingUiState,
    currentSlide: Int,
    totalSlides: Int,
    onNextSlide: () -> Unit,
    onStartWizard: () -> Unit,
    onExploreApp: () -> Unit,
    onOpenGuide: () -> Unit,
    onNextWizardStep: () -> Unit,
    onLaunchSetup: () -> Unit,
    onFinish: () -> Unit,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, studio.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 620.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (state.phase) {
                    OnboardingPhase.WELCOME_SLIDES -> {
                        val isLast = currentSlide >= totalSlides - 1
                        if (!isLast) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = onStartWizard,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("onboarding_jump_wizard_button"),
                                ) {
                                    Text("Setup Now")
                                }
                                Button(
                                    onClick = onNextSlide,
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .heightIn(min = 48.dp)
                                        .testTag("onboarding_next_slide_button"),
                                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                                ) {
                                    Text("Next", fontWeight = FontWeight.SemiBold)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        } else {
                            Button(
                                onClick = onStartWizard,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 50.dp)
                                    .testTag("onboarding_start_wizard_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Start Guided Setup", fontWeight = FontWeight.Bold)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                TextButton(
                                    onClick = onExploreApp,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("onboarding_explore_first_button"),
                                ) {
                                    Text("Explore App First")
                                }
                                TextButton(
                                    onClick = onOpenGuide,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("onboarding_open_guide_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Read User Guide")
                                }
                            }
                        }
                    }

                    OnboardingPhase.SETUP_WIZARD -> {
                        when {
                            state.completionReport != null -> {
                                Button(
                                    onClick = onFinish,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .testTag("onboarding_finish_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.RocketLaunch,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Start Ranking", fontWeight = FontWeight.Bold)
                                }
                            }
                            state.isRunning -> {
                                Button(
                                    onClick = {},
                                    enabled = false,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 50.dp),
                                ) {
                                    Text("Setting up your library…")
                                }
                            }
                            state.wizardStep == WizardStep.IMPORT_AND_LAUNCH -> {
                                Button(
                                    onClick = onLaunchSetup,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 52.dp)
                                        .testTag("onboarding_launch_setup_button"),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary,
                                    ),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.RocketLaunch,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Create Playlists & Seed Library", fontWeight = FontWeight.Bold)
                                }
                            }
                            else -> {
                                val nextEnabled = state.wizardStep != WizardStep.CONNECT_SPOTIFY ||
                                    state.canProceedFromConnect
                                Button(
                                    onClick = onNextWizardStep,
                                    enabled = nextEnabled,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 50.dp)
                                        .testTag("onboarding_wizard_next_button"),
                                ) {
                                    Text("Continue", fontWeight = FontWeight.SemiBold)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
