package com.example.ui.components

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * Wraps a foreground-sync action (such as starting a Playlist Audit or Library Sync) so that
 * on Android 13+ (API 33+) we contextually request POST_NOTIFICATIONS once before enqueuing
 * the foreground WorkManager job. Whether granted or denied, [onStartSync] still executes
 * immediately afterward so notifications never block syncing.
 */
@Composable
fun rememberSyncActionWithNotificationPermission(
    onStartSync: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val latestAction by rememberUpdatedState(onStartSync)
    var askedOnce by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        latestAction()
    }

    return remember(context) {
        {
            val needsPrompt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !askedOnce &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED

            if (needsPrompt) {
                askedOnce = true
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                latestAction()
            }
        }
    }
}
