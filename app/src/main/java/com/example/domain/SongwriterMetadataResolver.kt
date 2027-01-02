package com.example.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class CreditsEnrichmentState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val processedTracks: Int = 0,
    val totalTracks: Int = 0,
    val matchedTracks: Int = 0,
    val statusMessage: String? = null,
    val isError: Boolean = false,
    val finishedAtMs: Long? = null,
)

data class TrackCredits(
    val songwriters: List<String> = emptyList(),
    val producers: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = songwriters.isEmpty() && producers.isEmpty()

    fun mergeWith(other: TrackCredits): TrackCredits = TrackCredits(
        songwriters = (songwriters + other.songwriters).distinctBy { it.lowercase(Locale.US) },
        producers = (producers + other.producers).distinctBy { it.lowercase(Locale.US) },
    )
}

/**
 * Fetches songwriter (writer / composer / lyricist) and producer credits for the user's library
 * via the open, keyless MusicBrainz WS/2 API.
 *
 * Uses two-tier batching to stay fast while strictly respecting MusicBrainz's 1 req/sec rate limit:
 *  1. Album Release Batch Lookup: for albums with 2+ songs in the library, resolves a release MBID
 *     and fetches all recordings + work/artist relations on that album in 1-2 requests.
 *  2. Per-Track ISRC / Recording Lookup: for singles or any album track missing credits from the
 *     release response, looks up directly by ISRC (1 request) or recording title + artist search.
 *
 * MusicBrainz's canonical `artist.name` automatically unifies liner-note aliases (e.g.
 * "Karl Martin Sandberg" -> "Max Martin", "Daniel Nigro" -> "Dan Nigro").
 */
class SongwriterMetadataResolver(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val rankerDao: RankerDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(CreditsEnrichmentState())
    val state: StateFlow<CreditsEnrichmentState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null
    private val activeRunId = AtomicLong(0L)

    @Volatile
    private var lastMusicBrainzCallMs: Long = 0L

    fun startEnrichment(forceRefresh: Boolean = false) {
        if (activeJob?.isActive == true && _state.value.isRunning) return
        val previousJob = activeJob
        val runId = activeRunId.incrementAndGet()
        _state.update { it.copy(isRunning = true, isPaused = false, isError = false) }
        activeJob = scope.launch {
            previousJob?.cancelAndJoin()
            runEnrichment(runId = runId, forceRefresh = forceRefresh)
        }
    }

    fun resumeEnrichment() {
        startEnrichment(forceRefresh = false)
    }

    fun cancelEnrichment() {
        activeRunId.incrementAndGet()
        activeJob?.cancel()
        _state.update { prev ->
            if (prev.isRunning) {
                val progressNote = if (prev.totalTracks > 0) {
                    "at ${prev.processedTracks}/${prev.totalTracks} songs"
                } else {
                    "in progress"
                }
                prev.copy(
                    isRunning = false,
                    isPaused = true,
                    statusMessage = "Paused $progressNote (${prev.matchedTracks} credited). Progress saved.",
                    isError = false,
                )
            } else {
                prev
            }
        }
    }

    fun dismissPausedState() {
        _state.update { prev ->
            if (!prev.isRunning && prev.isPaused) prev.copy(isPaused = false) else prev
        }
    }

    suspend fun clearCredits(): Int = withContext(Dispatchers.IO) {
        activeRunId.incrementAndGet()
        activeJob?.cancelAndJoin()
        activeJob = null
        val cleared = rankerDao.clearSongCredits()
        _state.value = CreditsEnrichmentState(
            isRunning = false,
            isPaused = false,
            statusMessage = "Cleared songwriter & producer credits.",
            finishedAtMs = System.currentTimeMillis(),
        )
        cleared
    }

    private fun updateStateIfCurrent(
        runId: Long,
        transform: (CreditsEnrichmentState) -> CreditsEnrichmentState,
    ) {
        if (activeRunId.get() != runId) return
        _state.update { current ->
            if (activeRunId.get() == runId) transform(current) else current
        }
    }

    private suspend fun runEnrichment(runId: Long, forceRefresh: Boolean) {
        if (!hasInternetConnection()) {
            updateStateIfCurrent(runId) {
                CreditsEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    statusMessage = "No internet connection — connect to fetch MusicBrainz songwriter credits.",
                    isError = true,
                )
            }
            return
        }

        val allTracks = rankerDao.getAllTracksOnce()
        currentCoroutineContext().ensureActive()
        if (allTracks.isEmpty()) {
            updateStateIfCurrent(runId) {
                CreditsEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    statusMessage = "Seed your library first to fetch songwriter credits.",
                    isError = false,
                )
            }
            return
        }

        val targets = allTracks.filter { track ->
            forceRefresh || track.creditsEnrichedAt == null
        }

        if (targets.isEmpty()) {
            val credited = allTracks.count { it.parsedAllCredits().isNotEmpty() }
            updateStateIfCurrent(runId) {
                CreditsEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    processedTracks = allTracks.size,
                    totalTracks = allTracks.size,
                    matchedTracks = credited,
                    statusMessage = "All ${allTracks.size} songs already checked ($credited with songwriter/producer credits).",
                    isError = false,
                    finishedAtMs = System.currentTimeMillis(),
                )
            }
            return
        }

        updateStateIfCurrent(runId) {
            CreditsEnrichmentState(
                isRunning = true,
                isPaused = false,
                processedTracks = 0,
                totalTracks = targets.size,
                matchedTracks = 0,
                statusMessage = "Grouping ${targets.size} songs into albums for fast MusicBrainz lookup…",
                isError = false,
            )
        }

        // Group tracks into album buckets so multi-track albums resolve in 1-2 requests
        val albumBuckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
        val singleTracks = ArrayList<TrackEloEntity>()
        for (track in targets) {
            val albumName = (track.resolvedAlbumName ?: track.albumName)?.trim().orEmpty()
            val primaryArtist = primaryArtistFor(track)
            if (albumName.isNotBlank() && primaryArtist.isNotBlank()) {
                val key = "${normalizeForMatch(primaryArtist)}::${normalizeForMatch(albumName)}"
                albumBuckets.getOrPut(key) { mutableListOf() }.add(track)
            } else {
                singleTracks.add(track)
            }
        }

        val multiTrackAlbums = ArrayList<List<TrackEloEntity>>()
        for (bucket in albumBuckets.values) {
            if (bucket.size >= 2) {
                multiTrackAlbums.add(bucket)
            } else {
                singleTracks.addAll(bucket)
            }
        }
        // Prioritize highest-Elo albums & tracks first so top songs get credits immediately
        multiTrackAlbums.sortByDescending { bucket -> bucket.maxOf { it.elo } }
        singleTracks.sortByDescending { it.elo }

        var processedCount = 0
        var matchedCount = 0
        val pendingUpdates = ArrayList<TrackEloEntity>(24)

        suspend fun flushPending() {
            if (pendingUpdates.isNotEmpty()) {
                rankerDao.upsertTracks(pendingUpdates.toList())
                pendingUpdates.clear()
            }
        }

        try {
            // 1. Multi-track albums: batch lookup release recordings + work/artist rels
            for (bucket in multiTrackAlbums) {
                currentCoroutineContext().ensureActive()
                val sample = bucket.first()
                val albumTitle = (sample.resolvedAlbumName ?: sample.albumName).orEmpty().trim()
                val primaryArtist = primaryArtistFor(sample)

                updateStateIfCurrent(runId) {
                    it.copy(
                        statusMessage = "Album lookup: $albumTitle · $primaryArtist (${bucket.size} songs)…",
                    )
                }

                val releaseCreditsByNormTitle = fetchAlbumReleaseCredits(
                    albumTitle = albumTitle,
                    primaryArtist = primaryArtist,
                    bucket = bucket,
                )
                // Never stamp tracks as checked if the user paused during this album's HTTP call.
                currentCoroutineContext().ensureActive()

                val nowMs = System.currentTimeMillis()
                val unresolvedInBucket = ArrayList<TrackEloEntity>()
                for (track in bucket) {
                    val releaseHit = matchTrackInReleaseMap(track, releaseCreditsByNormTitle)
                    if (releaseHit != null && !releaseHit.isEmpty) {
                        matchedCount++
                        processedCount++
                        pendingUpdates.add(applyCreditsToTrack(track, releaseHit, nowMs))
                    } else {
                        unresolvedInBucket.add(track)
                    }
                }
                if (pendingUpdates.size >= DB_FLUSH_BATCH_SIZE) flushPending()

                updateStateIfCurrent(runId) {
                    it.copy(
                        processedTracks = processedCount,
                        matchedTracks = matchedCount,
                    )
                }

                // Fall back to per-track ISRC / recording lookup for tracks missing from release
                for (track in unresolvedInBucket) {
                    currentCoroutineContext().ensureActive()
                    val credits = fetchSingleTrackCredits(track)
                    currentCoroutineContext().ensureActive()
                    if (!credits.isEmpty) matchedCount++
                    processedCount++
                    pendingUpdates.add(applyCreditsToTrack(track, credits, System.currentTimeMillis()))
                    if (pendingUpdates.size >= DB_FLUSH_BATCH_SIZE) flushPending()
                    updateStateIfCurrent(runId) {
                        it.copy(
                            processedTracks = processedCount,
                            matchedTracks = matchedCount,
                            statusMessage = "Checking ${track.title} · $primaryArtist ($processedCount/${targets.size})…",
                        )
                    }
                }
            }

            // 2. Standalone / single tracks
            for (track in singleTracks) {
                currentCoroutineContext().ensureActive()
                val primaryArtist = primaryArtistFor(track)
                updateStateIfCurrent(runId) {
                    it.copy(
                        statusMessage = "Checking ${track.title} · $primaryArtist (${processedCount + 1}/${targets.size})…",
                    )
                }
                val credits = fetchSingleTrackCredits(track)
                currentCoroutineContext().ensureActive()
                if (!credits.isEmpty) matchedCount++
                processedCount++
                pendingUpdates.add(applyCreditsToTrack(track, credits, System.currentTimeMillis()))
                if (pendingUpdates.size >= DB_FLUSH_BATCH_SIZE) flushPending()
                updateStateIfCurrent(runId) {
                    it.copy(
                        processedTracks = processedCount,
                        matchedTracks = matchedCount,
                    )
                }
            }

            flushPending()

            updateStateIfCurrent(runId) {
                CreditsEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    processedTracks = processedCount,
                    totalTracks = targets.size,
                    matchedTracks = matchedCount,
                    statusMessage = "Done! Found songwriter/producer credits for $matchedCount of $processedCount checked songs.",
                    isError = false,
                    finishedAtMs = System.currentTimeMillis(),
                )
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching { flushPending() }
            }
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { flushPending() }
            }
            updateStateIfCurrent(runId) {
                it.copy(
                    isRunning = false,
                    isPaused = false,
                    processedTracks = processedCount,
                    matchedTracks = matchedCount,
                    statusMessage = "Credits fetch interrupted: ${t.message ?: "network error"} ($matchedCount credited so far).",
                    isError = true,
                )
            }
        }
    }

    private fun applyCreditsToTrack(
        track: TrackEloEntity,
        credits: TrackCredits,
        nowMs: Long,
    ): TrackEloEntity = track.copy(
        songwritersSerialized = TrackEloEntity.encodeCredits(credits.songwriters),
        producersSerialized = TrackEloEntity.encodeCredits(credits.producers),
        creditsEnrichedAt = nowMs,
    )

    private suspend fun fetchAlbumReleaseCredits(
        albumTitle: String,
        primaryArtist: String,
        bucket: List<TrackEloEntity>,
    ): Map<String, TrackCredits> {
        // Step A: Try locating release MBID via a representative track's ISRC first (higher accuracy)
        var releaseMbid: String? = null
        val repIsrc = bucket.firstNotNullOfOrNull { it.isrc?.trim()?.takeIf { s -> s.isNotEmpty() } }
        if (repIsrc != null) {
            val encodedIsrc = URLEncoder.encode(repIsrc, "UTF-8")
            val isrcJson = executeMusicBrainzGet(
                "https://musicbrainz.org/ws/2/isrc/$encodedIsrc?fmt=json&inc=releases",
            )
            if (isrcJson != null) {
                releaseMbid = extractBestReleaseMbidFromIsrcJson(isrcJson, albumTitle)
            }
        }

        // Step B: Fallback to MusicBrainz release search by album + artist
        if (releaseMbid == null) {
            val cleanAlbum = cleanQueryLiteral(albumTitle)
            val cleanArtist = cleanQueryLiteral(primaryArtist)
            if (cleanAlbum.isNotBlank() && cleanArtist.isNotBlank()) {
                val lucene = "release:\"$cleanAlbum\" AND artist:\"$cleanArtist\""
                val encoded = URLEncoder.encode(lucene, "UTF-8")
                val searchJson = executeMusicBrainzGet(
                    "https://musicbrainz.org/ws/2/release/?query=$encoded&fmt=json&limit=4",
                )
                if (searchJson != null) {
                    releaseMbid = extractBestReleaseMbidFromSearchJson(searchJson, albumTitle)
                }
            }
        }

        val mbid = releaseMbid ?: return emptyMap()

        // Step C: Fetch full release with recordings + work-rels + work-level-rels + recording-level-rels + artist-rels
        val releaseJson = executeMusicBrainzGet(
            "https://musicbrainz.org/ws/2/release/$mbid?fmt=json&inc=recordings+work-rels+work-level-rels+recording-level-rels+artist-rels",
        ) ?: return emptyMap()

        return parseReleaseCreditsJson(releaseJson)
    }

    private suspend fun fetchSingleTrackCredits(track: TrackEloEntity): TrackCredits {
        val cleanIsrc = track.isrc?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanIsrc != null) {
            val encodedIsrc = URLEncoder.encode(cleanIsrc, "UTF-8")
            val isrcJson = executeMusicBrainzGet(
                "https://musicbrainz.org/ws/2/isrc/$encodedIsrc?fmt=json&inc=recordings+work-rels+work-level-rels+recording-level-rels+artist-rels",
            )
            if (isrcJson != null) {
                val parsed = parseIsrcCreditsJson(isrcJson, expectedTitle = track.title)
                if (!parsed.isEmpty) return parsed
            }
        }

        val cleanTitle = cleanQueryLiteral(stripVersionParentheticals(track.title))
        val cleanArtist = cleanQueryLiteral(primaryArtistFor(track))
        if (cleanTitle.isBlank() || cleanArtist.isBlank()) return TrackCredits()

        val lucene = "recording:\"$cleanTitle\" AND artist:\"$cleanArtist\""
        val encoded = URLEncoder.encode(lucene, "UTF-8")
        val searchJson = executeMusicBrainzGet(
            "https://musicbrainz.org/ws/2/recording/?query=$encoded&fmt=json&limit=4",
        ) ?: return TrackCredits()

        val recordingMbid = extractBestRecordingMbidFromSearchJson(searchJson, track.title) ?: return TrackCredits()
        val recJson = executeMusicBrainzGet(
            "https://musicbrainz.org/ws/2/recording/$recordingMbid?fmt=json&inc=work-rels+work-level-rels+recording-level-rels+artist-rels",
        ) ?: return TrackCredits()

        return parseRecordingCreditsJson(recJson)
    }

    private suspend fun executeMusicBrainzGet(url: String): String? {
        var attempt = 0
        while (attempt < 2) {
            currentCoroutineContext().ensureActive()
            attempt++
            val now = System.currentTimeMillis()
            val waitMs = MUSICBRAINZ_MIN_INTERVAL_MS - (now - lastMusicBrainzCallMs)
            if (waitMs > 0L) delay(waitMs)
            currentCoroutineContext().ensureActive()
            lastMusicBrainzCallMs = System.currentTimeMillis()

            val result = withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", MUSICBRAINZ_USER_AGENT)
                    .header("Accept", "application/json")
                    .build()
                try {
                    okHttpClient.newCall(request).executeCancellable().use { resp ->
                        when (resp.code) {
                            in 200..299 -> HttpResult.Success(resp.body?.string())
                            429, 503 -> HttpResult.RateLimited
                            else -> HttpResult.NotFound
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    HttpResult.NotFound
                }
            }

            when (result) {
                is HttpResult.Success -> return result.body
                HttpResult.NotFound -> return null
                HttpResult.RateLimited -> {
                    if (attempt < 2) delay(2_500L * attempt)
                }
            }
        }
        return null
    }

    private sealed interface HttpResult {
        data class Success(val body: String?) : HttpResult
        data object RateLimited : HttpResult
        data object NotFound : HttpResult
    }

    private fun hasInternetConnection(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun primaryArtistFor(track: TrackEloEntity): String {
        val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
        return credited.firstOrNull()?.takeIf { it.isNotBlank() } ?: track.artist
    }

    companion object {
        private const val MUSICBRAINZ_USER_AGENT = "SpotifyEloRanker/1.0 (Android; personal-library-stats)"
        private const val MUSICBRAINZ_MIN_INTERVAL_MS = 1_100L
        private const val DB_FLUSH_BATCH_SIZE = 20

        private val WRITER_REL_TYPES = setOf(
            "writer",
            "composer",
            "lyricist",
        )
        private val PRODUCER_REL_TYPES = setOf(
            "producer",
            "co-producer",
        )
        private val IGNORED_CREDIT_NAMES = setOf(
            "[unknown]",
            "[anonymous]",
            "unknown",
            "traditional",
            "various artists",
            "none",
        )

        fun parseIsrcCreditsJson(json: String, expectedTitle: String? = null): TrackCredits {
            return runCatching {
                val root = JSONObject(json)
                val recordings = root.optJSONArray("recordings") ?: return TrackCredits()
                if (recordings.length() == 0) return TrackCredits()

                val expectedNorm = expectedTitle?.let { normalizeForMatch(stripVersionParentheticals(it)) }
                val matching = ArrayList<TrackCredits>()
                val fallback = ArrayList<TrackCredits>()

                for (i in 0 until recordings.length()) {
                    val rec = recordings.optJSONObject(i) ?: continue
                    val credits = extractCreditsFromRecordingObject(rec)
                    if (credits.isEmpty) continue
                    val recTitle = normalizeForMatch(stripVersionParentheticals(rec.optString("title", "")))
                    if (expectedNorm.isNullOrBlank() || recTitle == expectedNorm ||
                        recTitle.contains(expectedNorm) || expectedNorm.contains(recTitle)
                    ) {
                        matching.add(credits)
                    } else {
                        fallback.add(credits)
                    }
                }

                val pool = if (matching.isNotEmpty()) matching else fallback
                pool.fold(TrackCredits()) { acc, item -> acc.mergeWith(item) }
            }.getOrElse { TrackCredits() }
        }

        fun parseRecordingCreditsJson(json: String): TrackCredits {
            return runCatching {
                val root = JSONObject(json)
                extractCreditsFromRecordingObject(root)
            }.getOrElse { TrackCredits() }
        }

        /**
         * Parses a MusicBrainz release JSON payload (with `inc=recordings+work-rels+work-level-rels+recording-level-rels+artist-rels`)
         * into a map from normalized track title -> [TrackCredits].
         */
        fun parseReleaseCreditsJson(json: String): Map<String, TrackCredits> {
            return runCatching {
                val root = JSONObject(json)
                val media = root.optJSONArray("media") ?: return emptyMap()
                val result = LinkedHashMap<String, TrackCredits>()
                for (m in 0 until media.length()) {
                    val medium = media.optJSONObject(m) ?: continue
                    val tracks = medium.optJSONArray("tracks") ?: continue
                    for (t in 0 until tracks.length()) {
                        val tr = tracks.optJSONObject(t) ?: continue
                        val rec = tr.optJSONObject("recording") ?: continue
                        val credits = extractCreditsFromRecordingObject(rec)
                        if (credits.isEmpty) continue
                        val trackTitle = tr.optString("title", "").ifBlank { rec.optString("title", "") }
                        val recTitle = rec.optString("title", "")
                        for (candidateTitle in listOf(trackTitle, recTitle).distinct()) {
                            val normFull = normalizeForMatch(candidateTitle)
                            val normStripped = normalizeForMatch(stripVersionParentheticals(candidateTitle))
                            if (normFull.isNotBlank()) {
                                result[normFull] = result[normFull]?.mergeWith(credits) ?: credits
                            }
                            if (normStripped.isNotBlank() && normStripped != normFull) {
                                result[normStripped] = result[normStripped]?.mergeWith(credits) ?: credits
                            }
                        }
                    }
                }
                result
            }.getOrElse { emptyMap() }
        }

        fun matchTrackInReleaseMap(
            track: TrackEloEntity,
            releaseMap: Map<String, TrackCredits>,
        ): TrackCredits? {
            if (releaseMap.isEmpty()) return null
            val normFull = normalizeForMatch(track.title)
            releaseMap[normFull]?.let { return it }
            val normStripped = normalizeForMatch(stripVersionParentheticals(track.title))
            if (normStripped.isNotBlank()) {
                releaseMap[normStripped]?.let { return it }
            }
            return null
        }

        internal fun extractCreditsFromRecordingObject(recording: JSONObject): TrackCredits {
            val writers = LinkedHashSet<String>()
            val producers = LinkedHashSet<String>()
            val relations = recording.optJSONArray("relations") ?: return TrackCredits()

            for (i in 0 until relations.length()) {
                val rel = relations.optJSONObject(i) ?: continue
                val targetType = rel.optString("target-type", "").lowercase(Locale.US)
                val relType = rel.optString("type", "").lowercase(Locale.US)

                when (targetType) {
                    "artist" -> {
                        val artistObj = rel.optJSONObject("artist") ?: continue
                        val name = cleanCreditName(artistObj.optString("name", "")) ?: continue
                        if (relType in PRODUCER_REL_TYPES) {
                            producers.add(name)
                        } else if (relType in WRITER_REL_TYPES) {
                            writers.add(name)
                        }
                    }

                    "work" -> {
                        val workObj = rel.optJSONObject("work") ?: continue
                        val workRels = workObj.optJSONArray("relations") ?: continue
                        extractWritersFromWorkRelations(workRels, writers)
                    }
                }
            }

            return TrackCredits(
                songwriters = writers.toList(),
                producers = producers.toList(),
            )
        }

        private fun extractWritersFromWorkRelations(workRels: JSONArray, outWriters: MutableSet<String>) {
            for (j in 0 until workRels.length()) {
                val wRel = workRels.optJSONObject(j) ?: continue
                val targetType = wRel.optString("target-type", "").lowercase(Locale.US)
                if (targetType != "artist") continue
                val relType = wRel.optString("type", "").lowercase(Locale.US)
                if (relType !in WRITER_REL_TYPES) continue
                val artistObj = wRel.optJSONObject("artist") ?: continue
                val name = cleanCreditName(artistObj.optString("name", "")) ?: continue
                outWriters.add(name)
            }
        }

        internal fun extractBestReleaseMbidFromIsrcJson(json: String, targetAlbumTitle: String): String? {
            return runCatching {
                val root = JSONObject(json)
                val recordings = root.optJSONArray("recordings") ?: return null
                val targetNorm = normalizeForMatch(stripVersionParentheticals(targetAlbumTitle))
                var bestId: String? = null
                var bestScore = Int.MIN_VALUE
                for (i in 0 until recordings.length()) {
                    val rec = recordings.optJSONObject(i) ?: continue
                    val releases = rec.optJSONArray("releases") ?: continue
                    for (r in 0 until releases.length()) {
                        val rel = releases.optJSONObject(r) ?: continue
                        val id = rel.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                        val title = rel.optString("title", "")
                        val status = rel.optString("status", "")
                        val score = scoreReleaseCandidate(title, status, targetNorm)
                        if (score > bestScore) {
                            bestScore = score
                            bestId = id
                        }
                    }
                }
                if (bestScore > 0) bestId else null
            }.getOrNull()
        }

        internal fun extractBestReleaseMbidFromSearchJson(json: String, targetAlbumTitle: String): String? {
            return runCatching {
                val root = JSONObject(json)
                val releases = root.optJSONArray("releases") ?: return null
                val targetNorm = normalizeForMatch(stripVersionParentheticals(targetAlbumTitle))
                var bestId: String? = null
                var bestScore = Int.MIN_VALUE
                for (r in 0 until releases.length()) {
                    val rel = releases.optJSONObject(r) ?: continue
                    val id = rel.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                    val title = rel.optString("title", "")
                    val status = rel.optString("status", "")
                    val mbScore = rel.optInt("score", 0)
                    val score = scoreReleaseCandidate(title, status, targetNorm) + (mbScore / 10)
                    if (score > bestScore) {
                        bestScore = score
                        bestId = id
                    }
                }
                if (bestScore > 10) bestId else null
            }.getOrNull()
        }

        internal fun extractBestRecordingMbidFromSearchJson(json: String, targetTitle: String): String? {
            return runCatching {
                val root = JSONObject(json)
                val recordings = root.optJSONArray("recordings") ?: return null
                val targetNorm = normalizeForMatch(stripVersionParentheticals(targetTitle))
                var bestId: String? = null
                var bestScore = Int.MIN_VALUE
                for (i in 0 until recordings.length()) {
                    val rec = recordings.optJSONObject(i) ?: continue
                    val id = rec.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                    val mbScore = rec.optInt("score", 0)
                    if (mbScore < 70) continue
                    val recNorm = normalizeForMatch(stripVersionParentheticals(rec.optString("title", "")))
                    var score = mbScore
                    if (recNorm == targetNorm) score += 40
                    else if (recNorm.contains(targetNorm) || targetNorm.contains(recNorm)) score += 15
                    if (score > bestScore) {
                        bestScore = score
                        bestId = id
                    }
                }
                bestId
            }.getOrNull()
        }

        private fun scoreReleaseCandidate(title: String, status: String, targetNorm: String): Int {
            val candNorm = normalizeForMatch(stripVersionParentheticals(title))
            var score = 0
            when {
                candNorm == targetNorm -> score += 100
                candNorm.isNotBlank() && targetNorm.isNotBlank() &&
                    (candNorm.contains(targetNorm) || targetNorm.contains(candNorm)) -> score += 55
                else -> return -10
            }
            if (status.equals("Official", ignoreCase = true)) score += 20
            return score
        }

        internal fun cleanCreditName(raw: String): String? {
            val trimmed = raw.trim().replace(Regex("\\s+"), " ")
            if (trimmed.length < 2) return null
            if (trimmed.lowercase(Locale.US) in IGNORED_CREDIT_NAMES) return null
            return trimmed
        }

        private fun cleanQueryLiteral(raw: String): String =
            raw.replace("\"", " ")
                .replace(Regex("[\\\\+\\-!():^\\[\\]{}~*?]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

        internal fun stripVersionParentheticals(raw: String): String {
            var s = raw.trim()
            // Remove trailing " - Remastered...", " - Radio Edit", etc.
            s = s.replace(Regex("\\s+-\\s+.*$"), "")
            // Remove parentheticals like (feat. ...), (Deluxe), (Remastered 2012)
            s = s.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), "")
            return s.trim().ifBlank { raw.trim() }
        }

        internal fun normalizeForMatch(raw: String): String =
            raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\p{L}]"), "")
    }
}
