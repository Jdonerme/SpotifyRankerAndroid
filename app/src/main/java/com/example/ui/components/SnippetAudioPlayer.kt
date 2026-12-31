package com.example.ui.components

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import com.example.data.api.TrackPreviewResolver
import com.example.data.db.TrackEloEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SnippetPlaybackState(
    val activeTrackId: String? = null,
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    val progress: Float = 0f,
    val readyTrackIds: Set<String> = emptySet(),
    val unavailableTrackIds: Set<String> = emptySet(),
    val errorMessage: String? = null,
) {
    fun isTrackPlaying(trackId: String): Boolean = activeTrackId == trackId && isPlaying
    fun isTrackLoading(trackId: String): Boolean = activeTrackId == trackId && isLoading
    fun isTrackUnavailable(trackId: String): Boolean = trackId in unavailableTrackIds
    fun progressFor(trackId: String): Float = if (activeTrackId == trackId && isPlaying) progress else 0f
}

/**
 * Lightweight app-wide in-app 30-second audio snippet player backed by Android's [MediaPlayer].
 *
 * Uses transient audio focus so background music (like Spotify) pauses briefly during the snippet
 * and resumes automatically when the snippet finishes or is stopped. Preloading integrates with
 * the matchup lookahead queue so tapping Play starts almost instantaneously.
 */
class SnippetAudioPlayer(
    appContext: Context,
    private val previewResolver: TrackPreviewResolver,
) {
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(SnippetPlaybackState())
    val state: StateFlow<SnippetPlaybackState> = _state.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var playbackJob: Job? = null
    private var progressJob: Job? = null
    private var playbackToken: Long = 0L

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            stop()
        }
    }

    fun preloadTracks(tracks: List<TrackEloEntity>) {
        if (tracks.isEmpty()) return
        val distinct = tracks.distinctBy { it.trackId }
        for (track in distinct) {
            if (previewResolver.isLocalTrack(track)) {
                markUnavailable(track.trackId)
                continue
            }
            if (previewResolver.getCachedUrl(track.trackId) != null) {
                markReady(track.trackId)
                continue
            }
            if (previewResolver.isConfirmedUnavailable(track.trackId)) {
                markUnavailable(track.trackId)
                continue
            }
            scope.launch(Dispatchers.IO) {
                val url = previewResolver.resolvePreviewUrl(track)
                if (url != null) {
                    markReady(track.trackId)
                } else {
                    markUnavailable(track.trackId)
                }
            }
        }
    }

    fun toggleTrack(track: TrackEloEntity) {
        val current = _state.value
        if (current.activeTrackId == track.trackId && (current.isPlaying || current.isLoading)) {
            stop()
            return
        }
        playTrack(track)
    }

    fun playTrack(track: TrackEloEntity) {
        if (previewResolver.isLocalTrack(track)) {
            stop()
            markUnavailable(track.trackId)
            return
        }

        stopInternal(clearError = true)
        val token = ++playbackToken
        _state.value = _state.value.copy(
            activeTrackId = track.trackId,
            isLoading = true,
            isPlaying = false,
            progress = 0f,
            errorMessage = null,
        )

        playbackJob = scope.launch {
            val url = previewResolver.resolvePreviewUrl(track)
            if (token != playbackToken) return@launch
            if (url.isNullOrBlank()) {
                markUnavailable(track.trackId)
                _state.value = _state.value.copy(
                    activeTrackId = null,
                    isLoading = false,
                    isPlaying = false,
                    progress = 0f,
                    errorMessage = "No 30s preview available for \"${track.title}\"",
                )
                return@launch
            }
            markReady(track.trackId)
            startMediaPlayer(trackId = track.trackId, trackTitle = track.title, url = url, token = token)
        }
    }

    fun stop() {
        stopInternal(clearError = true)
    }

    fun clearError() {
        if (_state.value.errorMessage != null) {
            _state.value = _state.value.copy(errorMessage = null)
        }
    }

    private fun startMediaPlayer(
        trackId: String,
        trackTitle: String,
        url: String,
        token: Long,
    ) {
        releasePlayerOnly()
        requestTransientAudioFocus()

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val player = MediaPlayer()
        mediaPlayer = player
        try {
            player.setAudioAttributes(attrs)
            player.setDataSource(url)
            player.setOnPreparedListener { prepared ->
                if (token != playbackToken) {
                    runCatching { prepared.release() }
                    return@setOnPreparedListener
                }
                runCatching {
                    prepared.start()
                    _state.value = _state.value.copy(
                        activeTrackId = trackId,
                        isLoading = false,
                        isPlaying = true,
                        progress = 0f,
                        errorMessage = null,
                    )
                    startProgressTicker(trackId = trackId, token = token)
                }.onFailure {
                    stopInternal(clearError = false)
                    _state.value = _state.value.copy(
                        errorMessage = "Couldn't play preview for \"$trackTitle\"",
                    )
                }
            }
            player.setOnCompletionListener {
                if (token == playbackToken) {
                    stopInternal(clearError = true)
                }
            }
            player.setOnErrorListener { _, _, _ ->
                if (token == playbackToken) {
                    stopInternal(clearError = false)
                    _state.value = _state.value.copy(
                        errorMessage = "Couldn't stream preview for \"$trackTitle\"",
                    )
                }
                true
            }
            player.prepareAsync()
        } catch (_: Throwable) {
            if (token == playbackToken) {
                stopInternal(clearError = false)
                _state.value = _state.value.copy(
                    errorMessage = "Couldn't load preview for \"$trackTitle\"",
                )
            }
        }
    }

    private fun startProgressTicker(trackId: String, token: Long) {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive && token == playbackToken) {
                val p = mediaPlayer ?: break
                val fraction = runCatching {
                    if (!p.isPlaying) return@runCatching null
                    val dur = p.duration
                    if (dur > 0) (p.currentPosition.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                }.getOrNull() ?: break
                val cur = _state.value
                if (cur.activeTrackId == trackId && cur.isPlaying) {
                    _state.value = cur.copy(progress = fraction)
                }
                delay(120L)
            }
        }
    }

    private fun stopInternal(clearError: Boolean) {
        playbackToken += 1L
        playbackJob?.cancel()
        playbackJob = null
        progressJob?.cancel()
        progressJob = null
        releasePlayerOnly()
        abandonAudioFocus()
        val cur = _state.value
        if (cur.activeTrackId != null || cur.isLoading || cur.isPlaying || cur.progress != 0f || (clearError && cur.errorMessage != null)) {
            _state.value = cur.copy(
                activeTrackId = null,
                isLoading = false,
                isPlaying = false,
                progress = 0f,
                errorMessage = if (clearError) null else cur.errorMessage,
            )
        }
    }

    private fun releasePlayerOnly() {
        val existing = mediaPlayer
        mediaPlayer = null
        if (existing != null) {
            runCatching {
                existing.setOnPreparedListener(null)
                existing.setOnCompletionListener(null)
                existing.setOnErrorListener(null)
                if (existing.isPlaying) existing.stop()
                existing.reset()
                existing.release()
            }
        }
    }

    private fun requestTransientAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                )
            }
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        }
    }

    private fun markReady(trackId: String) {
        scope.launch {
            val cur = _state.value
            if (trackId in cur.readyTrackIds && trackId !in cur.unavailableTrackIds) return@launch
            val nextReady = boundedAdd(cur.readyTrackIds, trackId)
            val nextUnavailable = cur.unavailableTrackIds - trackId
            _state.value = cur.copy(
                readyTrackIds = nextReady,
                unavailableTrackIds = nextUnavailable,
            )
        }
    }

    private fun markUnavailable(trackId: String) {
        scope.launch {
            val cur = _state.value
            if (trackId in cur.unavailableTrackIds) return@launch
            val nextUnavailable = boundedAdd(cur.unavailableTrackIds, trackId)
            val nextReady = cur.readyTrackIds - trackId
            _state.value = cur.copy(
                readyTrackIds = nextReady,
                unavailableTrackIds = nextUnavailable,
            )
        }
    }

    private fun boundedAdd(set: Set<String>, value: String): Set<String> {
        if (value in set) return set
        if (set.size < MAX_TRACKED_STATUS_IDS) return set + value
        return set.drop(set.size - (MAX_TRACKED_STATUS_IDS * 3 / 4)).toSet() + value
    }

    companion object {
        private const val MAX_TRACKED_STATUS_IDS = 240
    }
}
