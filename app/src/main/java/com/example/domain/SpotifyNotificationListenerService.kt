package com.example.domain

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.SpotifyRankerApp
import com.example.data.db.PlayEventEntity
import com.example.data.db.TrackEloEntity
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class OfflineNotificationLoggerState(
    val isServiceConnected: Boolean = false,
    val isTrackingSpotifySession: Boolean = false,
    val lastObservedTrack: String? = null,
    val sessionPlaysLogged: Int = 0,
)

/**
 * Event-driven offline play logger backed by Android's [NotificationListenerService] and
 * Spotify's active [MediaSession].
 *
 * Battery profile:
 * - Zero polling loops and zero wake locks; sleeps until Android pushes a Spotify MediaSession
 *   or notification update.
 * - Immediately drops notifications from every non-Spotify package on the first check.
 *
 * Timestamp accuracy:
 * - Persists a play when crossing ≥30s (or 50% of a short track) so mid-song stops aren't lost.
 * - Finalizes `playedAt` to the exact finish/transition/stop timestamp when the song ends so it
 *   matches Spotify's `/recently-played` `played_at` within seconds for ±45s deduplication even
 *   hours later.
 */
class SpotifyNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val trackerMutex = Mutex()
    private val tracker = OfflinePlayMatcher.PlaybackSessionTracker()
    private var thresholdTimerJob: Job? = null
    private val persistenceChannel = Channel<TrackerStepResult>(Channel.UNLIMITED)

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var lastSavedSpinTrackId: String? = null
    private var lastSavedSpinPlayedAtMs: Long? = null
    private var settingsObserverJob: Job? = null

    @Volatile
    private var cachedLoggingEnabled: Boolean? = null

    init {
        serviceScope.launch {
            for (step in persistenceChannel) {
                processStepResult(step)
            }
        }
    }

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        attachToSpotifyController(controllers)
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val parsed = metadata?.toPlaybackMetadata() ?: return
            val nowMs = System.currentTimeMillis()
            serviceScope.launch {
                handleMetadata(parsed, nowMs)
            }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val safeState = state ?: return
            val nowMs = System.currentTimeMillis()
            val mappedPlaying = when (safeState.state) {
                PlaybackState.STATE_PLAYING -> true
                PlaybackState.STATE_PAUSED,
                PlaybackState.STATE_STOPPED,
                PlaybackState.STATE_NONE,
                PlaybackState.STATE_ERROR,
                -> false
                else -> return
            }
            val isHardStop = safeState.state == PlaybackState.STATE_STOPPED ||
                safeState.state == PlaybackState.STATE_NONE
            val positionMs = safeState.position.takeIf { it >= 0L }
            serviceScope.launch {
                handlePlaybackState(mappedPlaying, positionMs, isHardStop, nowMs)
            }
        }

        override fun onSessionDestroyed() {
            val nowMs = System.currentTimeMillis()
            detachController()
            serviceScope.launch {
                handleSessionStopped(nowMs)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _state.value = _state.value.copy(isServiceConnected = true)
        startSettingsObserver()
        registerSessionListener()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        stopSettingsObserver()
        unregisterSessionListener()
        detachController()
        _state.value = _state.value.copy(
            isServiceConnected = false,
            isTrackingSpotifySession = false,
        )
    }

    override fun onDestroy() {
        stopSettingsObserver()
        unregisterSessionListener()
        detachController()
        thresholdTimerJob?.cancel()
        persistenceChannel.close()
        serviceScope.cancel()
        _state.value = _state.value.copy(
            isServiceConnected = false,
            isTrackingSpotifySession = false,
        )
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val safeSbn = sbn ?: return
        if (safeSbn.packageName !in SPOTIFY_PACKAGES) return

        val token = extractMediaSessionToken(safeSbn.notification)
        if (token != null) {
            attachToSpotifyToken(token)
            return
        }

        // Fallback for notifications posted without a MediaSession token.
        val extras = safeSbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isEmpty() || artist.isEmpty()) return
        val metadata = PlaybackMetadata(
            title = title,
            artist = artist,
            album = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim(),
        )
        val nowMs = safeSbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        serviceScope.launch {
            handleMetadata(metadata, nowMs)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val safeSbn = sbn ?: return
        if (safeSbn.packageName !in SPOTIFY_PACKAGES) return
        val nowMs = System.currentTimeMillis()
        serviceScope.launch {
            handleSessionStopped(nowMs)
        }
    }

    private fun registerSessionListener() {
        val msm = getSystemService(MediaSessionManager::class.java) ?: return
        mediaSessionManager = msm
        val component = ComponentName(this, SpotifyNotificationListenerService::class.java)
        runCatching {
            msm.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            val current = msm.getActiveSessions(component)
            attachToSpotifyController(current)
        }
    }

    private fun unregisterSessionListener() {
        val msm = mediaSessionManager ?: return
        runCatching { msm.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
        mediaSessionManager = null
    }

    private fun attachToSpotifyController(controllers: List<MediaController>?) {
        val spotifyController = controllers.orEmpty().firstOrNull { it.packageName in SPOTIFY_PACKAGES }
        if (spotifyController == null) {
            if (activeController != null) {
                detachController()
                val nowMs = System.currentTimeMillis()
                serviceScope.launch { handleSessionStopped(nowMs) }
            }
            return
        }
        val currentToken = activeController?.sessionToken
        if (currentToken == spotifyController.sessionToken) return

        detachController()
        activeController = spotifyController
        spotifyController.registerCallback(controllerCallback)
        _state.value = _state.value.copy(isTrackingSpotifySession = true)

        val nowMs = System.currentTimeMillis()
        val initialMeta = spotifyController.metadata?.toPlaybackMetadata()
        val initialState = spotifyController.playbackState
        serviceScope.launch {
            if (initialMeta != null) {
                handleMetadata(initialMeta, nowMs)
            }
            if (initialState != null) {
                val playing = initialState.state == PlaybackState.STATE_PLAYING
                val hardStop = initialState.state == PlaybackState.STATE_STOPPED ||
                    initialState.state == PlaybackState.STATE_NONE
                val pos = initialState.position.takeIf { it >= 0L }
                handlePlaybackState(playing, pos, hardStop, nowMs)
            }
        }
    }

    private fun attachToSpotifyToken(token: MediaSession.Token) {
        if (activeController?.sessionToken == token) return
        val controller = runCatching { MediaController(this, token) }.getOrNull() ?: return
        if (controller.packageName !in SPOTIFY_PACKAGES) return
        attachToSpotifyController(listOf(controller))
    }

    private fun detachController() {
        activeController?.let { controller ->
            runCatching { controller.unregisterCallback(controllerCallback) }
        }
        activeController = null
        _state.value = _state.value.copy(isTrackingSpotifySession = false)
    }

    private fun startSettingsObserver() {
        val app = applicationContext as? SpotifyRankerApp ?: return
        settingsObserverJob?.cancel()
        settingsObserverJob = serviceScope.launch {
            runCatching {
                app.container.settingsStore.settingsFlow
                    .map { it.offlineNotificationLoggerEnabled }
                    .distinctUntilChanged()
                    .collect { enabled ->
                        cachedLoggingEnabled = enabled
                    }
            }
        }
    }

    private fun stopSettingsObserver() {
        settingsObserverJob?.cancel()
        settingsObserverJob = null
    }

    private suspend fun isLoggingEnabled(): Boolean {
        cachedLoggingEnabled?.let { return it }
        val app = applicationContext as? SpotifyRankerApp ?: return false
        val enabled = runCatching { app.container.settingsStore.current().offlineNotificationLoggerEnabled }
            .getOrDefault(true)
        cachedLoggingEnabled = enabled
        return enabled
    }

    private suspend fun handleMetadata(metadata: PlaybackMetadata, eventAtMs: Long) {
        if (!isLoggingEnabled()) {
            trackerMutex.withLock {
                thresholdTimerJob?.cancel()
                thresholdTimerJob = null
                tracker.reset()
            }
            return
        }
        trackerMutex.withLock {
            val result = tracker.onMetadataChanged(metadata, eventAtMs)
            rescheduleThresholdTimerLocked(eventAtMs)
            if (result.finalizedTimestamp != null || result.qualifiedPlay != null) {
                persistenceChannel.trySend(result)
            }
        }
        _state.value = _state.value.copy(lastObservedTrack = metadata.displayLabel)
    }

    private suspend fun handlePlaybackState(
        playing: Boolean,
        positionMs: Long?,
        isHardStop: Boolean,
        eventAtMs: Long,
    ) {
        if (!isLoggingEnabled()) {
            trackerMutex.withLock {
                thresholdTimerJob?.cancel()
                thresholdTimerJob = null
                tracker.reset()
            }
            return
        }
        trackerMutex.withLock {
            val result = if (isHardStop) {
                tracker.onStopped(eventAtMs)
            } else {
                tracker.onPlaybackStateChanged(playing, positionMs, eventAtMs)
            }
            rescheduleThresholdTimerLocked(eventAtMs)
            if (result.finalizedTimestamp != null || result.qualifiedPlay != null) {
                persistenceChannel.trySend(result)
            }
        }
    }

    private suspend fun handleSessionStopped(eventAtMs: Long) {
        trackerMutex.withLock {
            thresholdTimerJob?.cancel()
            thresholdTimerJob = null
            val result = tracker.onStopped(eventAtMs)
            if (result.finalizedTimestamp != null || result.qualifiedPlay != null) {
                persistenceChannel.trySend(result)
            }
        }
    }

    private fun rescheduleThresholdTimerLocked(nowMs: Long) {
        thresholdTimerJob?.cancel()
        thresholdTimerJob = null
        val remainingMs = tracker.remainingUntilQualifyMs(nowMs) ?: return
        thresholdTimerJob = serviceScope.launch {
            delay(remainingMs.coerceAtLeast(1_000L))
            if (!isLoggingEnabled()) return@launch
            trackerMutex.withLock {
                val qualified = tracker.flushNow(System.currentTimeMillis())
                if (qualified != null) {
                    persistenceChannel.trySend(TrackerStepResult(qualifiedPlay = qualified))
                }
            }
        }
    }

    private suspend fun processStepResult(step: TrackerStepResult) {
        step.finalizedTimestamp?.let { finalizePlayTimestamp(it) }
        step.qualifiedPlay?.let { persistQualifiedPlay(it) }
    }

    private suspend fun persistQualifiedPlay(qualified: QualifiedPlay) {
        val app = applicationContext as? SpotifyRankerApp ?: return
        val container = app.container
        val matched = resolveMatchedTrack(container, qualified.metadata) ?: return

        val saved = runCatching {
            container.listeningHistorySyncer.recordLocalPlayEvent(
                trackId = matched.trackId,
                playedAtMs = qualified.playedAtMs,
                source = PlayEventEntity.SOURCE_NOTIFICATION_LISTENER,
                nowMs = qualified.playedAtMs,
            )
        }.getOrDefault(false)

        if (saved) {
            lastSavedSpinTrackId = matched.trackId
            lastSavedSpinPlayedAtMs = qualified.playedAtMs
            val label = if (matched.artist.isNotBlank()) "${matched.title} — ${matched.artist}" else matched.title
            runCatching {
                container.settingsStore.recordOfflinePlayLogged(qualified.playedAtMs, label)
            }
            _state.value = _state.value.copy(
                sessionPlaysLogged = _state.value.sessionPlaysLogged + 1,
                lastObservedTrack = label,
            )
        } else {
            lastSavedSpinTrackId = null
            lastSavedSpinPlayedAtMs = null
        }
    }

    private suspend fun resolveMatchedTrack(
        container: com.example.AppContainer,
        metadata: PlaybackMetadata,
    ): TrackEloEntity? {
        val exactId = metadata.spotifyTrackId
        if (exactId != null) {
            val byId = runCatching { container.rankerDao.getTrackById(exactId) }.getOrNull()
            if (byId != null) return byId
        }

        val titlePattern = buildOfflineLikePattern(metadata.title)
        val artistPattern = buildOfflineLikePattern(metadata.artist)
        if (titlePattern.isNotEmpty() || artistPattern.isNotEmpty()) {
            val candidates = runCatching {
                container.rankerDao.findCandidateTracksForOfflineMatch(
                    titlePattern = titlePattern,
                    artistPattern = artistPattern,
                )
            }.getOrNull().orEmpty()
            if (candidates.isNotEmpty()) {
                OfflinePlayMatcher.matchTrack(metadata, candidates)?.let { return it }
            }
        }

        val catalog = runCatching { container.rankerDao.getAllTracksOnce() }.getOrNull().orEmpty()
        return OfflinePlayMatcher.matchTrack(metadata, catalog)
    }

    private suspend fun finalizePlayTimestamp(finalized: FinalizedPlayTimestamp) {
        val app = applicationContext as? SpotifyRankerApp ?: return
        val container = app.container
        val trackId = lastSavedSpinTrackId ?: return
        val prevTimestamp = lastSavedSpinPlayedAtMs ?: return
        if (prevTimestamp != finalized.originalPlayedAtMs) return

        val updated = runCatching {
            container.listeningHistorySyncer.updateLocalPlayTimestamp(
                trackId = trackId,
                source = PlayEventEntity.SOURCE_NOTIFICATION_LISTENER,
                oldPlayedAtMs = prevTimestamp,
                newPlayedAtMs = finalized.finishedAtMs,
            )
        }.getOrDefault(false)

        if (updated) {
            lastSavedSpinPlayedAtMs = finalized.finishedAtMs
            val matchedTitle = _state.value.lastObservedTrack ?: finalized.metadata.displayLabel
            runCatching {
                container.settingsStore.recordOfflinePlayLogged(finalized.finishedAtMs, matchedTitle)
            }
        }
    }

    private fun MediaMetadata.toPlaybackMetadata(): PlaybackMetadata? {
        val title = getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        if (title.isEmpty()) return null
        val artist = getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
            .ifEmpty { getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.trim().orEmpty() }
        val album = getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim()?.takeIf { it.isNotEmpty() }
        val durationMs = getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val rawId = getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()?.takeIf { it.isNotEmpty() }
        return PlaybackMetadata(
            rawId = rawId,
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
        )
    }

    @Suppress("DEPRECATION")
    private fun extractMediaSessionToken(notification: Notification): MediaSession.Token? {
        val extras = notification.extras ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        } else {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)
        }
    }

    companion object {
        private val SPOTIFY_PACKAGES = setOf(
            "com.spotify.music",
            "com.spotify.music.debug",
            "com.spotify.music.canary",
            "com.spotify.lite",
        )

        private val _state = MutableStateFlow(OfflineNotificationLoggerState())
        val state: StateFlow<OfflineNotificationLoggerState> = _state.asStateFlow()

        fun isNotificationAccessEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val targetPackage = context.packageName
            val targetClass = SpotifyNotificationListenerService::class.java.name
            return flat.split(':').any { entry ->
                val component = ComponentName.unflattenFromString(entry)
                component != null &&
                    component.packageName == targetPackage &&
                    component.className == targetClass
            }
        }

        internal fun buildOfflineLikePattern(raw: String): String {
            val cleaned = raw.trim()
                .lowercase(Locale.US)
                .replace("%", "")
                .replace("_", "")
            if (cleaned.isEmpty()) return ""
            val firstWord = cleaned.split(Regex("\\s+")).firstOrNull { it.length >= 2 } ?: cleaned
            return "%${firstWord.take(12)}%"
        }

        fun openNotificationAccessSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
