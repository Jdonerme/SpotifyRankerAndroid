package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MusicOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.LocalStudioColors

/**
 * Compact 30-second snippet Play / Loading / Stop button with animated circular playback ring.
 *
 * Uses a standard unsized [IconButton] to preserve the full 48.dp minimum accessible touch target
 * while sizing only the inner visual circle to 30.dp so it aligns cleanly beside Open-in-Spotify.
 */
@Composable
fun SnippetPlayIconButton(
    trackTitle: String,
    isPlaying: Boolean,
    isLoading: Boolean,
    isUnavailable: Boolean,
    progress: Float,
    accentColor: Color = LocalStudioColors.current.emerald,
    accentContainerColor: Color = LocalStudioColors.current.emeraldContainer,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current

    IconButton(
        onClick = onClick,
        enabled = !isUnavailable,
        modifier = modifier.testTag(testTag),
    ) {
        when {
            isLoading -> {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(accentContainerColor),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = accentColor,
                    )
                }
            }
            isPlaying -> {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(accentContainerColor),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier.size(30.dp),
                        strokeWidth = 2.dp,
                        color = accentColor,
                        trackColor = accentColor.copy(alpha = 0.22f),
                    )
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = "Stop preview of $trackTitle",
                        tint = accentColor,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            isUnavailable -> {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(studio.surfaceElevated.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "No preview available for $trackTitle",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.30f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            else -> {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(accentContainerColor.copy(alpha = 0.85f))
                        .border(1.dp, accentColor.copy(alpha = 0.4f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Play 30 second preview of $trackTitle",
                        tint = accentColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun SnippetErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.amberContainer,
        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("snippet_error_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.MusicOff,
                contentDescription = "Preview unavailable",
                tint = studio.amber,
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.labelSmall,
                color = studio.amber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
