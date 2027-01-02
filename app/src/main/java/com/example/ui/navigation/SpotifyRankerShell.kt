package com.example.ui.navigation

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.Leaderboard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.example.AppContainer
import com.example.domain.guide.GuideTopicId
import com.example.ui.audit.AuditScreen
import com.example.ui.audit.AuditViewModel
import com.example.ui.components.GlobalEnrichmentStatusBanner
import com.example.ui.components.GlobalSpotifyStatusBanner
import com.example.ui.favorites.FavoriteEntitiesViewModel
import com.example.ui.favorites.RankingCategoryTab
import com.example.ui.guide.ContextualHelpSheet
import com.example.ui.guide.InAppGuideScreen
import com.example.ui.onboarding.OnboardingScreen
import com.example.ui.onboarding.OnboardingViewModel
import com.example.ui.rankings.RankingsScreen
import com.example.ui.rankings.RankingsViewModel
import com.example.ui.rankings.SuggestionsScreen
import com.example.ui.rankings.SuggestionsSection
import com.example.ui.sessions.ActiveRankingMode
import com.example.ui.sessions.SessionsScreen
import com.example.ui.sessions.SessionsViewModel
import com.example.ui.settings.DriveBackupGuardrailDialog
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.stats.StatsScreen
import com.example.ui.stats.StatsViewModel
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

const val ROUTE_SETTINGS = "settings"

enum class AppTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
) {
    SESSIONS("sessions", "Rank", Icons.Filled.CompareArrows, Icons.Outlined.CompareArrows, "nav_tab_sessions"),
    AUDIT("audit", "Audit", Icons.Filled.FactCheck, Icons.Outlined.FactCheck, "nav_tab_audit"),
    RANKINGS("rankings", "Leaderboard", Icons.Filled.Leaderboard, Icons.Outlined.Leaderboard, "nav_tab_rankings"),
    SUGGESTIONS("suggestions", "Suggestions", Icons.Filled.AutoAwesome, Icons.Outlined.AutoAwesome, "nav_tab_suggestions"),
    STATS("stats", "Stats", Icons.Filled.BarChart, Icons.Outlined.BarChart, "nav_tab_stats"),
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun SpotifyRankerShell(
    container: AppContainer,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val studio = LocalStudioColors.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val auditViewModel: AuditViewModel = viewModel(
        factory = AuditViewModel.Factory(context.applicationContext, container),
    )
    val sessionsViewModel: SessionsViewModel = viewModel(
        factory = SessionsViewModel.Factory(context.applicationContext, container),
    )
    val rankingsViewModel: RankingsViewModel = viewModel(
        factory = RankingsViewModel.Factory(container),
    )
    val favoriteEntitiesViewModel: FavoriteEntitiesViewModel = viewModel(
        factory = FavoriteEntitiesViewModel.Factory(container),
    )
    val settingsViewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.Factory(container),
    )
    val statsViewModel: StatsViewModel = viewModel(
        factory = StatsViewModel.Factory(container),
    )
    val onboardingViewModel: OnboardingViewModel = viewModel(
        factory = OnboardingViewModel.factory(container),
    )

    val settings by container.settingsStore.settingsFlow.collectAsStateWithLifecycle(
        initialValue = com.example.data.store.AppSettings(),
    )
    val drivePromptState by settingsViewModel.drivePromptState.collectAsStateWithLifecycle()
    val apiStatusState by container.spotifyApiStatusTracker.state.collectAsStateWithLifecycle()
    val authState by container.authManager.authState.collectAsStateWithLifecycle()
    val isAnyEnrichmentRunning by remember(container) {
        combine(
            container.genreMetadataResolver.state.map { it.isRunning }.distinctUntilChanged(),
            container.songwriterMetadataResolver.state.map { it.isRunning }.distinctUntilChanged(),
        ) { genreRunning, creditsRunning -> genreRunning || creditsRunning }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val isSessionReorderEditorActive by remember(sessionsViewModel) {
        sessionsViewModel.activeArenaState
            .map { it.mode == ActiveRankingMode.SESSION_REORDER && it.completionSummary == null }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val isOnSettingsScreen = currentDestination?.route == ROUTE_SETTINGS
    val hideBottomNavForFocusedEditor = isOnSettingsScreen || (
        currentDestination?.hierarchy?.any { it.route == AppTab.SESSIONS.route } == true &&
            isSessionReorderEditorActive
        )

    // In-App User Guide, Contextual (?) Help Sheet, and First-Launch Onboarding overlay states
    var selectedLeaderboardCategory by rememberSaveable { mutableStateOf(RankingCategoryTab.SONGS) }
    var activeHelpTopic by remember { mutableStateOf<GuideTopicId?>(null) }
    var isGuideOpen by remember { mutableStateOf(false) }
    var guideInitialTopic by remember { mutableStateOf<GuideTopicId?>(null) }
    var onboardingStartAtWizard by remember { mutableStateOf<Boolean?>(null) }

    // Non-destructive first-launch check: wait for real DataStore + Room values so existing
    // users never see a flash of onboarding.
    LaunchedEffect(container) {
        val initialSettings = container.settingsStore.settingsFlow.first()
        val initialTrackCount = container.rankerDao.getTrackCountOnce()
        if (!initialSettings.hasCompletedOnboarding &&
            !initialSettings.hasAnyConfiguredPlaylist &&
            initialTrackCount == 0
        ) {
            onboardingStartAtWizard = false
        }
    }

    val driveConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        settingsViewModel.onDriveConsentResult(context, result.resultCode, result.data)
    }

    LaunchedEffect(drivePromptState.pendingConsentIntent) {
        val intentSender = drivePromptState.pendingConsentIntent ?: return@LaunchedEffect
        runCatching {
            driveConsentLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
        }.onFailure {
            settingsViewModel.onDriveConsentResult(context, Activity.RESULT_CANCELED, null)
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settingsViewModel.checkAppOpenAutoBackup(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val pendingGuardrail = drivePromptState.pendingGuardrailBackup
    if (pendingGuardrail != null) {
        DriveBackupGuardrailDialog(
            staged = pendingGuardrail,
            onBackupAnyway = { settingsViewModel.confirmPendingDriveBackup(context) },
            onSkipOrWait = { settingsViewModel.dismissPendingDriveBackupForToday() },
        )
    }

    val isOnLeaderboard = currentDestination?.route == AppTab.RANKINGS.route
    val leaderboardResetEpoch by container.leaderboardRefreshTracker.resetToTopEpoch.collectAsStateWithLifecycle()

    LaunchedEffect(isOnLeaderboard) {
        container.leaderboardRefreshTracker.setOnLeaderboard(isOnLeaderboard)
    }

    // Automatically detect mutations made while on any non-Leaderboard tab so returning
    // to Leaderboard reinitializes it cleanly to the top. Unsubscribes immediately while
    // on Leaderboard or once a mutation has already been armed to avoid per-vote SQL scans.
    LaunchedEffect(container) {
        launch {
            container.leaderboardRefreshTracker.needsMutationWatch
                .flatMapLatest { needsWatch ->
                    if (needsWatch) {
                        container.rankerDao.observeDataMutationFingerprint()
                            .distinctUntilChanged()
                            .drop(1)
                    } else {
                        emptyFlow()
                    }
                }
                .collect { container.leaderboardRefreshTracker.recordExternalAction() }
        }
        launch {
            container.settingsStore.settingsFlow
                .map { s ->
                    s.copy(
                        activeRankingSessionId = null,
                        recentlyPlayedAfterCursorMs = null,
                        lastHistorySyncMs = null,
                        lastOfflinePlayLoggedMs = null,
                        lastOfflinePlayTitle = null,
                        driveBackupConfig = com.example.data.store.DriveBackupConfig(),
                        prunedSongComparisonsCount = 0,
                        prunedAlbumComparisonsCount = 0,
                        prunedArtistComparisonsCount = 0,
                    )
                }
                .distinctUntilChanged()
                .drop(1)
                .collect { container.leaderboardRefreshTracker.recordExternalAction() }
        }
        launch {
            container.auditResultStore.snapshot
                .drop(1)
                .collect { container.leaderboardRefreshTracker.recordExternalAction() }
        }
        launch {
            container.stagedAuditCommitStore.actions
                .drop(1)
                .collect { container.leaderboardRefreshTracker.recordExternalAction() }
        }
        launch {
            container.cacheStore.summary
                .drop(1)
                .collect { container.leaderboardRefreshTracker.recordExternalAction() }
        }
    }

    fun navigateToTab(tab: AppTab) {
        container.leaderboardRefreshTracker.setOnLeaderboard(tab == AppTab.RANKINGS)
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun openSettings() {
        container.leaderboardRefreshTracker.setOnLeaderboard(false)
        navController.navigate(ROUTE_SETTINGS) {
            launchSingleTop = true
        }
    }

    fun closeSettings() {
        if (!navController.popBackStack()) {
            navigateToTab(AppTab.SESSIONS)
        }
    }

    fun navigateToLeaderboard(category: RankingCategoryTab) {
        selectedLeaderboardCategory = category
        rankingsViewModel.closeSubView()
        favoriteEntitiesViewModel.closeLeaderboardSubView()
        navigateToTab(AppTab.RANKINGS)
    }

    val reconnectAction: () -> Unit = {
        val effectiveId = settings.effectiveClientId
        if (effectiveId.isBlank()) {
            openSettings()
        } else {
            settingsViewModel.connectSpotify(context, effectiveId)
        }
    }

    val openHelpTopic: (GuideTopicId) -> Unit = { topic ->
        activeHelpTopic = topic
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 840.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail && !hideBottomNavForFocusedEditor) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                    ) {
                        for (tab in AppTab.entries) {
                            val selected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTab(tab) },
                                icon = {
                                    if (tab == AppTab.STATS && isAnyEnrichmentRunning) {
                                        BadgedBox(
                                            badge = { Badge(containerColor = studio.sky) },
                                        ) {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = "${tab.label} (enrichment running)",
                                            )
                                        }
                                    } else {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label,
                                        )
                                    }
                                },
                                label = {
                                    Text(
                                        text = tab.label,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = studio.emerald,
                                    selectedTextColor = studio.emerald,
                                    indicatorColor = studio.emeraldContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                    ) {
                        for (tab in AppTab.entries) {
                            val selected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTab(tab) },
                                icon = {
                                    if (tab == AppTab.STATS && isAnyEnrichmentRunning) {
                                        BadgedBox(
                                            badge = { Badge(containerColor = studio.sky) },
                                        ) {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = "${tab.label} (enrichment running)",
                                            )
                                        }
                                    } else {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label,
                                        )
                                    }
                                },
                                label = {
                                    Text(
                                        text = tab.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = studio.emerald,
                                    selectedTextColor = studio.emerald,
                                    indicatorColor = studio.emeraldContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                        NavigationRailItem(
                            selected = isOnSettingsScreen,
                            onClick = { openSettings() },
                            icon = {
                                Icon(
                                    imageVector = if (isOnSettingsScreen) Icons.Filled.Settings else Icons.Outlined.Settings,
                                    contentDescription = "Settings",
                                )
                            },
                            label = {
                                Text(
                                    text = "Settings",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = studio.emerald,
                                selectedTextColor = studio.emerald,
                                indicatorColor = studio.emeraldContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                            modifier = Modifier.testTag("nav_rail_settings"),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxSize()) {
                    if (settings.mockDevModeEnabled || settings.freezeLocalDb) {
                        val bannerTitle = when {
                            settings.mockDevModeEnabled && settings.freezeLocalDb ->
                                "OFFLINE MOCK DEV MODE · 0 API CALLS · DB FROZEN"
                            settings.mockDevModeEnabled ->
                                "OFFLINE MOCK DEV MODE · 0 API CALLS"
                            else ->
                                "LOCAL ROOM DB FROZEN · RE-SEEDING LOCKED"
                        }
                        Surface(
                            color = studio.amberContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { openSettings() }
                                .testTag("dev_mode_persistent_banner"),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = bannerTitle,
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = studio.amber,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = "Settings",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = studio.amber,
                                    )
                                }
                                HorizontalDivider(color = studio.amber.copy(alpha = 0.4f))
                            }
                        }
                    }

                    GlobalSpotifyStatusBanner(
                        statusState = apiStatusState,
                        authState = authState,
                        isMockMode = settings.mockDevModeEnabled,
                        onReconnectSpotify = reconnectAction,
                        onDismissOrCollapse = { container.spotifyApiStatusTracker.dismissOrCollapse() },
                        onDismissEndpointIssue = { group -> container.spotifyApiStatusTracker.dismissEndpointIssue(group) },
                        onExpand = { container.spotifyApiStatusTracker.expand() },
                        onClearRateLimitOverride = { group -> container.spotifyApiStatusTracker.clearRateLimitOverride(group) },
                        onExpireRateLimit = { container.spotifyApiStatusTracker.expireIfElapsed() },
                    )

                    GlobalEnrichmentBannerHost(
                        container = container,
                        isOnStatsTab = currentDestination?.route == AppTab.STATS.route,
                        onOpenStats = { navigateToTab(AppTab.STATS) },
                    )

                    Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                        NavHost(
                            navController = navController,
                            startDestination = AppTab.SESSIONS.route,
                        ) {
                            composable(AppTab.AUDIT.route) {
                                AuditScreen(
                                    viewModel = auditViewModel,
                                    onNavigateToSettings = { openSettings() },
                                    onReconnectSpotify = reconnectAction,
                                    onOpenHelp = openHelpTopic,
                                )
                            }
                            composable(AppTab.SESSIONS.route) {
                                SessionsScreen(
                                    viewModel = sessionsViewModel,
                                    favoriteEntitiesViewModel = favoriteEntitiesViewModel,
                                    onNavigateToRankings = { category -> navigateToLeaderboard(category) },
                                    onNavigateToSettings = { openSettings() },
                                    onReconnectSpotify = reconnectAction,
                                    onOpenHelp = openHelpTopic,
                                )
                            }
                            composable(AppTab.RANKINGS.route) {
                                RankingsScreen(
                                    viewModel = rankingsViewModel,
                                    favoriteEntitiesViewModel = favoriteEntitiesViewModel,
                                    selectedCategory = selectedLeaderboardCategory,
                                    onSelectCategory = { selectedLeaderboardCategory = it },
                                    resetToTopEpoch = leaderboardResetEpoch,
                                    onNavigateToAudit = { navigateToTab(AppTab.AUDIT) },
                                    onOpenTierMoveSuggestions = {
                                        rankingsViewModel.selectSuggestionsSection(SuggestionsSection.TIER_MOVES)
                                        navigateToTab(AppTab.SUGGESTIONS)
                                    },
                                    onNavigateToSettings = { openSettings() },
                                    onReconnectSpotify = reconnectAction,
                                )
                            }
                            composable(AppTab.STATS.route) {
                                StatsScreen(
                                    viewModel = statsViewModel,
                                    onNavigateToSettings = { openSettings() },
                                )
                            }
                            composable(AppTab.SUGGESTIONS.route) {
                                SuggestionsScreen(
                                    viewModel = rankingsViewModel,
                                    onNavigateToRankings = { navigateToLeaderboard(RankingCategoryTab.SONGS) },
                                    onNavigateToSettings = { openSettings() },
                                    onReconnectSpotify = reconnectAction,
                                    onOpenHelp = openHelpTopic,
                                )
                            }
                            composable(ROUTE_SETTINGS) {
                                SettingsScreen(
                                    viewModel = settingsViewModel,
                                    onSeedDatabaseRequested = { wipeHistory, alsoSeedFavorites ->
                                        container.leaderboardRefreshTracker.requestResetToTop()
                                        navigateToLeaderboard(RankingCategoryTab.SONGS)
                                        rankingsViewModel.seedEloDatabase(
                                            wipeHistory = wipeHistory,
                                            alsoSeedFavorites = alsoSeedFavorites,
                                        )
                                    },
                                    onSeedFavoritesOnlyRequested = { targetType ->
                                        container.leaderboardRefreshTracker.requestResetToTop()
                                        favoriteEntitiesViewModel.seedFavoritesOnly(
                                            wipeEntityLogs = false,
                                            targetType = targetType,
                                        )
                                        val targetCategory = when (targetType) {
                                            com.example.data.db.FavoriteEntityType.ALBUM -> RankingCategoryTab.ALBUMS
                                            com.example.data.db.FavoriteEntityType.ARTIST -> RankingCategoryTab.ARTISTS
                                            null -> if (selectedLeaderboardCategory == RankingCategoryTab.SONGS) {
                                                RankingCategoryTab.ALBUMS
                                            } else {
                                                selectedLeaderboardCategory
                                            }
                                        }
                                        navigateToLeaderboard(targetCategory)
                                    },
                                    onOpenGuide = {
                                        guideInitialTopic = null
                                        isGuideOpen = true
                                    },
                                    onReplayWelcomeSlides = {
                                        onboardingStartAtWizard = false
                                    },
                                    onOpenSetupWizard = {
                                        onboardingStartAtWizard = true
                                    },
                                    onOpenHelp = openHelpTopic,
                                    onNavigateBack = { closeSettings() },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Full-screen User Guide overlay
        if (isGuideOpen) {
            InAppGuideScreen(
                initialTopicId = guideInitialTopic,
                onClose = {
                    isGuideOpen = false
                    guideInitialTopic = null
                },
                onReplayWelcomeSlides = {
                    isGuideOpen = false
                    guideInitialTopic = null
                    onboardingStartAtWizard = false
                },
                onOpenSetupWizard = {
                    isGuideOpen = false
                    guideInitialTopic = null
                    onboardingStartAtWizard = true
                },
            )
        }

        // Full-screen First-Launch Welcome Slides & Guided Setup Wizard overlay
        onboardingStartAtWizard?.let { startWizard ->
            OnboardingScreen(
                viewModel = onboardingViewModel,
                startAtWizard = startWizard,
                onClose = { onboardingStartAtWizard = null },
                onOpenGuide = {
                    onboardingStartAtWizard = null
                    guideInitialTopic = null
                    isGuideOpen = true
                },
                onOpenHelpTopic = { topic ->
                    activeHelpTopic = topic
                },
            )
        }

        // Contextual (?) Help Bottom Sheet (works over main tabs & onboarding)
        activeHelpTopic?.let { topic ->
            ContextualHelpSheet(
                topicId = topic,
                onDismiss = { activeHelpTopic = null },
                onOpenFullGuide = { jumpTopic ->
                    activeHelpTopic = null
                    onboardingStartAtWizard = null
                    guideInitialTopic = jumpTopic
                    isGuideOpen = true
                },
            )
        }
    }
}

/**
 * Isolates enrichment StateFlow collection to the top banner's own recomposition scope so
 * background enrichment progress updates never trigger recomposition of the shell or NavHost.
 */
@Composable
private fun GlobalEnrichmentBannerHost(
    container: AppContainer,
    isOnStatsTab: Boolean,
    onOpenStats: () -> Unit,
) {
    val genreState by container.genreMetadataResolver.state.collectAsStateWithLifecycle()
    val creditsState by container.songwriterMetadataResolver.state.collectAsStateWithLifecycle()

    GlobalEnrichmentStatusBanner(
        genreState = genreState,
        creditsState = creditsState,
        isOnStatsTab = isOnStatsTab,
        onPauseGenres = { container.genreMetadataResolver.cancelEnrichment() },
        onPauseCredits = { container.songwriterMetadataResolver.cancelEnrichment() },
        onResumeGenres = { container.genreMetadataResolver.resumeEnrichment() },
        onResumeCredits = { container.songwriterMetadataResolver.resumeEnrichment() },
        onDismissPaused = {
            container.genreMetadataResolver.dismissPausedState()
            container.songwriterMetadataResolver.dismissPausedState()
        },
        onOpenStats = onOpenStats,
    )
}
