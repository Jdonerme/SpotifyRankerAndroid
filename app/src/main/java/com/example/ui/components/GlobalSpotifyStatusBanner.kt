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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LockReset
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiIssue
import com.example.data.api.SpotifyApiStatusState
import com.example.data.api.SpotifyEndpointGroup
import com.example.data.auth.SpotifyAuthState
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlinx.coroutines.delay

/**
 * Single unified top banner mounted in [com.example.ui.navigation.SpotifyRankerShell] above all tabs.
 *
 * Clearly distinguishes which specific Spotify endpoint(s) are paused or failing vs. which
 * endpoints are still working normally, so a block on one endpoint (e.g. Playlists or Search)
 * never obscures the rest of the app.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlobalSpotifyStatusBanner(
    statusState: SpotifyApiStatusState,
    authState: SpotifyAuthState,
    isMockMode: Boolean,
    onReconnectSpotify: () -> Unit,
    onDismissOrCollapse: () -> Unit,
    onDismissEndpointIssue: (SpotifyEndpointGroup) -> Unit,
    onExpand: () -> Unit,
    onClearRateLimitOverride: (SpotifyEndpointGroup?) -> Unit,
    onExpireRateLimit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (isMockMode) return

    val studio = LocalStudioColors.current
    val hasIssues = statusState.hasAnyIssue
    val showScopeFallback = !hasIssues && authState.needsScopeUpgrade
    var scopeOnlyCollapsed by remember(authState.needsScopeUpgrade, authState.missingScopes) {
        mutableStateOf(false)
    }

    val activeRateLimits = statusState.activeRateLimits
    val earliestDeadlineMs = activeRateLimits.minOfOrNull { it.retryUntilEpochMs }
    var nowMs by remember(earliestDeadlineMs) {
        mutableLongStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(earliestDeadlineMs, activeRateLimits.size) {
        val targetMs = earliestDeadlineMs ?: return@LaunchedEffect
        while (true) {
            val current = System.currentTimeMillis()
            nowMs = current
            val remainingMs = targetMs - current
            if (remainingMs <= 0L) {
                onExpireRateLimit()
                break
            }
            delay(if (remainingMs > 65_000L) 15_000L else 1_000L)
        }
    }

    val visible = hasIssues || showScopeFallback

    AnimatedVisibility(
        visible = visible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
        modifier = modifier.fillMaxWidth(),
    ) {
        when {
            hasIssues -> {
                val authExpired = statusState.authExpired
                val endpointIssues = statusState.orderedEndpointIssues
                val workingGroups = statusState.workingCoreGroups
                val isRoseTone = authExpired != null ||
                    (activeRateLimits.isEmpty() && endpointIssues.all { it is SpotifyApiIssue.EndpointError })
                val accentColor = if (isRoseTone) studio.rose else studio.amber
                val containerColor = if (isRoseTone) studio.roseContainer else studio.amberContainer

                if (statusState.isCollapsed) {
                    val collapsedText = buildCollapsedSummary(
                        authExpired = authExpired,
                        endpointIssues = endpointIssues,
                        hasWorkingOthers = workingGroups.isNotEmpty(),
                        nowMs = nowMs,
                    )
                    val collapsedIcon = when {
                        authExpired != null -> Icons.Rounded.LockReset
                        activeRateLimits.isNotEmpty() -> Icons.Rounded.HourglassTop
                        else -> Icons.Rounded.WarningAmber
                    }
                    CollapsedStatusStrip(
                        icon = collapsedIcon,
                        iconContentDescription = "Spotify endpoint status",
                        text = collapsedText,
                        accentColor = accentColor,
                        containerColor = containerColor,
                        onClick = onExpand,
                    )
                } else {
                    val headerTitle = buildHeaderTitle(
                        authExpired = authExpired,
                        endpointIssues = endpointIssues,
                        workingCount = workingGroups.size,
                    )
                    val headerIcon = when {
                        authExpired != null -> Icons.Rounded.LockReset
                        activeRateLimits.isNotEmpty() -> Icons.Rounded.HourglassTop
                        endpointIssues.any { it is SpotifyApiIssue.AccessDenied } -> Icons.Rounded.WarningAmber
                        endpointIssues.any { it is SpotifyApiIssue.EndpointError && it.isNetworkError } -> Icons.Rounded.CloudOff
                        else -> Icons.Rounded.ErrorOutline
                    }

                    Surface(
                        color = containerColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("global_spotify_status_banner"),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 10.dp),
                            ) {
                                // Header row
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = headerIcon,
                                        contentDescription = "Spotify API status",
                                        tint = accentColor,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = headerTitle,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(start = 10.dp),
                                    )
                                    IconButton(
                                        onClick = {
                                            if (authState.needsScopeUpgrade && !statusState.hasAnyBlockingIssue) {
                                                scopeOnlyCollapsed = true
                                            }
                                            onDismissOrCollapse()
                                        },
                                        modifier = Modifier.testTag("global_spotify_status_dismiss_button"),
                                    ) {
                                        Icon(
                                            imageVector = if (statusState.hasAnyBlockingIssue) {
                                                Icons.Rounded.KeyboardArrowUp
                                            } else {
                                                Icons.Rounded.Close
                                            },
                                            contentDescription = if (statusState.hasAnyBlockingIssue) {
                                                "Minimize Spotify status"
                                            } else {
                                                "Dismiss Spotify errors"
                                            },
                                            tint = accentColor,
                                        )
                                    }
                                }

                                // Account-wide auth expiration row
                                if (authExpired != null) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 28.dp, end = 12.dp, top = 2.dp),
                                    ) {
                                        Text(
                                            text = authExpired.detailMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                onClick = onReconnectSpotify,
                                                colors = ButtonDefaults.textButtonColors(contentColor = studio.rose),
                                                modifier = Modifier.testTag("scope_upgrade_reconnect_button"),
                                            ) {
                                                Text("Reconnect Spotify")
                                            }
                                        }
                                    }
                                }

                                // Per-endpoint affected rows
                                if (endpointIssues.isNotEmpty()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = 12.dp, top = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        endpointIssues.forEach { issue ->
                                            EndpointIssueRow(
                                                issue = issue,
                                                nowMs = nowMs,
                                                onTryNow = { onClearRateLimitOverride(issue.endpointGroup) },
                                                onReconnectSpotify = onReconnectSpotify,
                                                onDismiss = { onDismissEndpointIssue(issue.endpointGroup) },
                                            )
                                        }
                                    }
                                }

                                // "Still working" summary so the user immediately knows what ISN'T blocked
                                if (authExpired == null && workingGroups.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(end = 12.dp)
                                            .testTag("global_spotify_working_endpoints_row"),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.CheckCircle,
                                            contentDescription = "Working endpoints",
                                            tint = studio.emerald,
                                            modifier = Modifier
                                                .padding(top = 2.dp)
                                                .size(15.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "Still working",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = studio.emerald,
                                            )
                                            Spacer(modifier = Modifier.height(4.dp))
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                workingGroups.forEach { group ->
                                                    Surface(
                                                        color = studio.emeraldContainer,
                                                        shape = RoundedCornerShape(6.dp),
                                                        border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
                                                    ) {
                                                        Text(
                                                            text = group.displayName,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = studio.emerald,
                                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            HorizontalDivider(color = accentColor.copy(alpha = 0.4f))
                        }
                    }
                }
            }

            showScopeFallback -> {
                if (scopeOnlyCollapsed) {
                    CollapsedStatusStrip(
                        icon = Icons.Rounded.WarningAmber,
                        iconContentDescription = "Spotify permissions update needed",
                        text = "Spotify permissions update needed",
                        accentColor = studio.amber,
                        containerColor = studio.amberContainer,
                        onClick = { scopeOnlyCollapsed = false },
                    )
                } else {
                    val missingSummary = authState.missingScopes.joinToString(", ")
                    Surface(
                        color = studio.amberContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("global_spotify_status_banner"),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = "Scope update required",
                                        tint = studio.amber,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = "Reconnect Spotify to Update Permissions",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(start = 10.dp),
                                    )
                                    IconButton(
                                        onClick = { scopeOnlyCollapsed = true },
                                        modifier = Modifier.testTag("global_spotify_status_dismiss_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowUp,
                                            contentDescription = "Minimize permissions prompt",
                                            tint = studio.amber,
                                        )
                                    }
                                }
                                Text(
                                    text = "Spotify requires fresh authorization for $missingSummary to edit playlists and sync history.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 28.dp, end = 12.dp, top = 2.dp),
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 8.dp),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = onReconnectSpotify,
                                        colors = ButtonDefaults.textButtonColors(contentColor = studio.amber),
                                        modifier = Modifier.testTag("scope_upgrade_reconnect_button"),
                                    ) {
                                        Text("Reconnect Spotify to update permissions")
                                    }
                                }
                            }
                            HorizontalDivider(color = studio.amber.copy(alpha = 0.4f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EndpointIssueRow(
    issue: SpotifyApiIssue,
    nowMs: Long,
    onTryNow: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val accent = when (issue) {
        is SpotifyApiIssue.RateLimited, is SpotifyApiIssue.AccessDenied -> studio.amber
        is SpotifyApiIssue.EndpointError, is SpotifyApiIssue.AuthExpired -> studio.rose
    }
    val statusBadge = when (issue) {
        is SpotifyApiIssue.RateLimited -> {
            val rem = issue.remainingSeconds(nowMs)
            val label = SpotifyApiClient.formatRetryAfterDuration(rem.coerceAtLeast(1L))
            if (issue.isQuotaExceeded) "Quota · $label" else "Paused · $label"
        }
        is SpotifyApiIssue.AccessDenied ->
            if (issue.isWriteOnly) "Writes blocked (403)" else "Denied (403)"
        is SpotifyApiIssue.EndpointError ->
            when {
                issue.isNetworkError -> "Offline / Network"
                issue.status != null -> "HTTP ${issue.status}"
                else -> "Error"
            }
        is SpotifyApiIssue.AuthExpired -> "Session expired"
    }
    val subtitle = when (issue) {
        is SpotifyApiIssue.RateLimited -> {
            val rem = issue.remainingSeconds(nowMs).coerceAtLeast(1L)
            val resetClock = SpotifyApiClient.formatResetClockTime(rem, nowMs)
            "Only ${issue.endpointGroup.displayName} calls are paused · resets around $resetClock."
        }
        is SpotifyApiIssue.AccessDenied -> issue.detailMessage
        is SpotifyApiIssue.EndpointError -> issue.detailMessage
        is SpotifyApiIssue.AuthExpired -> issue.detailMessage
    }

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("global_spotify_issue_${issue.endpointGroup.name.lowercase()}"),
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
                        text = issue.endpointGroup.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Surface(
                        color = accent.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = statusBadge,
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = accent,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            when (issue) {
                is SpotifyApiIssue.RateLimited -> {
                    TextButton(
                        onClick = onTryNow,
                        colors = ButtonDefaults.textButtonColors(contentColor = accent),
                        modifier = Modifier.testTag("global_spotify_clear_rate_limit_button"),
                    ) {
                        Text("Try Now")
                    }
                }
                is SpotifyApiIssue.AccessDenied -> {
                    TextButton(
                        onClick = onReconnectSpotify,
                        colors = ButtonDefaults.textButtonColors(contentColor = accent),
                        modifier = Modifier.testTag("scope_upgrade_reconnect_button"),
                    ) {
                        Text("Reconnect")
                    }
                }
                is SpotifyApiIssue.EndpointError -> {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("dismiss_endpoint_issue_${issue.endpointGroup.name.lowercase()}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss ${issue.endpointGroup.displayName} error",
                            tint = accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                is SpotifyApiIssue.AuthExpired -> Unit
            }
        }
    }
}

@Composable
private fun CollapsedStatusStrip(
    icon: ImageVector,
    iconContentDescription: String,
    text: String,
    accentColor: Color,
    containerColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .testTag("global_spotify_status_collapsed_strip"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = iconContentDescription,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = text,
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Status",
                        style = MaterialTheme.typography.labelMedium,
                        color = accentColor,
                    )
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Expand Spotify endpoint status",
                        tint = accentColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            HorizontalDivider(color = accentColor.copy(alpha = 0.4f))
        }
    }
}

private fun buildHeaderTitle(
    authExpired: SpotifyApiIssue.AuthExpired?,
    endpointIssues: List<SpotifyApiIssue>,
    workingCount: Int,
): String {
    if (authExpired != null) return "Spotify Session Expired"
    val rateLimited = endpointIssues.filterIsInstance<SpotifyApiIssue.RateLimited>()
    return when {
        rateLimited.size == 1 && endpointIssues.size == 1 -> {
            val name = rateLimited.first().endpointGroup.displayName
            if (workingCount > 0) "$name Paused · Others Working" else "$name Paused"
        }
        rateLimited.size >= 2 -> {
            if (workingCount > 0) "${rateLimited.size} Endpoints Paused · Others Working" else "Spotify Endpoints Paused"
        }
        endpointIssues.size == 1 -> {
            val single = endpointIssues.first()
            when (single) {
                is SpotifyApiIssue.AccessDenied ->
                    if (single.isWriteOnly) "${single.endpointGroup.displayName} Edits Blocked" else "${single.endpointGroup.displayName} Access Denied"
                is SpotifyApiIssue.EndpointError ->
                    if (single.isNetworkError) "Spotify Connection Issue" else "${single.endpointGroup.displayName} Error"
                else -> "${single.endpointGroup.displayName} Issue"
            }
        }
        else -> "Spotify Endpoint Status (${endpointIssues.size} issues)"
    }
}

private fun buildCollapsedSummary(
    authExpired: SpotifyApiIssue.AuthExpired?,
    endpointIssues: List<SpotifyApiIssue>,
    hasWorkingOthers: Boolean,
    nowMs: Long,
): String {
    if (authExpired != null) return "Spotify session expired · Reconnect needed"
    val rateLimited = endpointIssues.filterIsInstance<SpotifyApiIssue.RateLimited>()
    val othersTag = if (hasWorkingOthers) " · Others OK" else ""
    if (rateLimited.size == 1) {
        val rl = rateLimited.first()
        val rem = SpotifyApiClient.formatRetryAfterDuration(rl.remainingSeconds(nowMs).coerceAtLeast(1L))
        return "${rl.endpointGroup.displayName} paused ($rem)$othersTag"
    }
    if (rateLimited.size >= 2) {
        val names = rateLimited.joinToString(", ") { it.endpointGroup.displayName }
        return "${rateLimited.size} paused ($names)$othersTag"
    }
    val names = endpointIssues.joinToString(", ") { it.endpointGroup.displayName }
    return "$names issue$othersTag"
}
