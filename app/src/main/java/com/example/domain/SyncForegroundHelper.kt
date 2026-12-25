package com.example.domain

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Shared foreground `dataSync` notification + network recovery helper for WorkManager jobs
 * (AuditWorker and LibrarySyncWorker). Running active Spotify multi-page fetches as a
 * foreground `dataSync` service prevents Android background network restrictions / Doze from
 * cutting DNS (`UnknownHostException: api.spotify.com`) when the user switches apps or locks
 * the screen.
 */
object SyncForegroundHelper {

    const val SYNC_CHANNEL_ID = "spotify_ranker_sync_channel"
    const val AUDIT_NOTIFICATION_ID = 4101
    const val LIBRARY_SYNC_NOTIFICATION_ID = 4102
    const val MODIFIER_RULE_NOTIFICATION_ID = 4103

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(SYNC_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    SYNC_CHANNEL_ID,
                    "Playlist Audit & Sync",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows progress while auditing or syncing your Spotify playlists in the background."
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    fun buildForegroundInfo(
        context: Context,
        notificationId: Int,
        title: String,
        contentText: String,
        progressCurrent: Int = 0,
        progressMax: Int = 0,
    ): ForegroundInfo {
        ensureNotificationChannel(context)

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(context, SYNC_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sync_notification)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (progressMax > 0) {
            builder.setProgress(progressMax, progressCurrent.coerceIn(0, progressMax), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        val notification = builder.build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    /**
     * Checks whether the device currently has an internet-capable network; if not (e.g., transient
     * Wi-Fi/cellular handoff or brief background restriction), suspends up to [timeoutMs] waiting
     * for ConnectivityManager to report an active internet-capable network.
     */
    suspend fun waitForInternetCapability(
        context: Context,
        timeoutMs: Long = 15_000L,
    ): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        if (hasInternetCapability(cm)) return true

        val awaited = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val caps = cm.getNetworkCapabilities(network)
                        if (caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            if (cont.isActive) cont.resume(true)
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            if (cont.isActive) cont.resume(true)
                        }
                    }
                }
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                try {
                    cm.registerNetworkCallback(request, callback)
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
                // Re-check immediately in case network became available while registering
                if (hasInternetCapability(cm) && cont.isActive) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                    cont.resume(true)
                }
            }
        }
        return awaited == true || hasInternetCapability(cm)
    }

    private fun hasInternetCapability(cm: ConnectivityManager): Boolean {
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
