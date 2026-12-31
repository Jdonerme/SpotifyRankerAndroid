package com.example.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.ui.theme.LocalStudioColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun StudioCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    borderColor: Color = LocalStudioColors.current.border,
    contentPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

@Composable
fun AlbumArtworkThumbnail(
    imageUrl: String?,
    contentDescription: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    var loadFailed by remember(imageUrl) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(8.dp))
            .background(studio.surfaceElevated),
        contentAlignment = Alignment.Center,
    ) {
        if (!imageUrl.isNullOrBlank()) {
            AsyncImage(
                model = imageUrl,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onSuccess = { loadFailed = false },
                onError = { loadFailed = true },
                modifier = Modifier.size(size),
            )
        }
        if (imageUrl.isNullOrBlank() || loadFailed) {
            Icon(
                imageVector = Icons.Outlined.MusicNote,
                contentDescription = if (imageUrl.isNullOrBlank()) contentDescription else null,
                tint = studio.muted,
                modifier = Modifier.size(size * 0.5f),
            )
        }
    }
}

@Composable
fun ScopeUpgradeBanner(
    missingScopes: List<String>,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    StudioCard(
        modifier = modifier,
        containerColor = studio.amberContainer,
        borderColor = studio.amber.copy(alpha = 0.35f),
        contentPadding = 14.dp,
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = "Scope update required",
                tint = studio.amber,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Reconnect Spotify to Update Permissions",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Spotify requires fresh authorization for ${missingScopes.joinToString(", ")} to edit or delete playlist items and sync history.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(6.dp))
                TextButton(
                    onClick = onReconnect,
                    colors = ButtonDefaults.textButtonColors(contentColor = studio.amber),
                    modifier = Modifier.testTag("scope_upgrade_reconnect_button"),
                ) {
                    Text("Reconnect Spotify to update permissions")
                }
            }
        }
    }
}

fun formatDurationMs(durationMs: Long?): String {
    if (durationMs == null || durationMs <= 0L) return "—:—"
    val totalSec = durationMs / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}

fun formatTimestamp(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "Never"
    return SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(epochMs))
}

fun formatElo(elo: Double): String = elo.roundToInt().toString()

fun formatSignedDelta(delta: Double): String {
    val rounded = delta.roundToInt()
    return when {
        rounded > 0 -> "+$rounded"
        rounded < 0 -> "$rounded"
        else -> "0"
    }
}

/**
 * Safely opens a Spotify track link after validating the scheme/origin.
 */
fun openSpotifyExternalUrl(context: Context, url: String?) {
    val clean = url?.trim() ?: return
    val isAllowed = clean.startsWith("https://open.spotify.com/") || clean.startsWith("spotify:track:")
    if (!isAllowed) return
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
