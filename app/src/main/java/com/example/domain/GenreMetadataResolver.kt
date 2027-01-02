package com.example.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
import org.json.JSONObject

data class MetadataEnrichmentState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val processedBuckets: Int = 0,
    val totalBuckets: Int = 0,
    val taggedTracksInRun: Int = 0,
    val releaseYearsFoundInRun: Int = 0,
    val includeMusicBrainz: Boolean = false,
    val statusMessage: String? = null,
    val isError: Boolean = false,
)

/**
 * Resolves song/album genres and release years without relying on Spotify's restricted
 * Development Mode artist-genre endpoint:
 * 1. **Deezer Public API** (`track/isrc:{isrc}` → `album/{id}` genres + `release_date`),
 *    deduplicated per album bucket so an entire LP takes 1–2 lightweight requests.
 * 2. **iTunes Search API** (`primaryGenreName` + `releaseDate`), cleanly paced as a
 *    cross-reference / fallback whenever Deezer misses or only returns generic categories.
 * 3. **MusicBrainz WS/2** (opt-in toggle): community-voted artist sub-genres at 1 req/sec
 *    with a proper User-Agent header, cached per unique primary artist.
 * 4. **Canonical Taxonomy Normalization + Manual Override Lock**: merges vendor synonyms
 *    (e.g. "Rap/Hip Hop" & "Hip-Hop/Rap" → "Hip-Hop / Rap") and never overwrites tracks
 *    where `genresManualOverride == true`.
 */
class GenreMetadataResolver(
    private val appContext: Context,
    baseClient: OkHttpClient,
    private val rankerDao: RankerDao,
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var activeJob: Job? = null
    private val activeRunId = AtomicLong(0L)

    private val _state = MutableStateFlow(MetadataEnrichmentState())
    val state: StateFlow<MetadataEnrichmentState> = _state.asStateFlow()

    private val deezerAlbumGenresCache = ConcurrentHashMap<Long, List<String>>()
    private val artistMusicBrainzCache = ConcurrentHashMap<String, List<String>>()

    @Volatile
    private var lastItunesCallMs: Long = 0L

    @Volatile
    private var lastMusicBrainzCallMs: Long = 0L

    fun startEnrichment(
        includeMusicBrainz: Boolean = false,
        forceRefreshUnlocked: Boolean = false,
    ) {
        if (activeJob?.isActive == true && _state.value.isRunning) return
        val previousJob = activeJob
        val runId = activeRunId.incrementAndGet()
        _state.update {
            it.copy(
                isRunning = true,
                isPaused = false,
                includeMusicBrainz = includeMusicBrainz,
                isError = false,
            )
        }
        activeJob = scope.launch {
            previousJob?.cancelAndJoin()
            runEnrichment(
                runId = runId,
                includeMusicBrainz = includeMusicBrainz,
                forceRefreshUnlocked = forceRefreshUnlocked,
            )
        }
    }

    fun resumeEnrichment() {
        startEnrichment(
            includeMusicBrainz = _state.value.includeMusicBrainz,
            forceRefreshUnlocked = false,
        )
    }

    fun cancelEnrichment() {
        activeRunId.incrementAndGet()
        activeJob?.cancel()
        _state.update {
            if (it.isRunning) {
                val progressNote = if (it.totalBuckets > 0) {
                    "at ${it.processedBuckets}/${it.totalBuckets} albums"
                } else {
                    "in progress"
                }
                it.copy(
                    isRunning = false,
                    isPaused = true,
                    statusMessage = "Paused $progressNote (${it.taggedTracksInRun} songs tagged). Progress saved.",
                    isError = false,
                )
            } else {
                it
            }
        }
    }

    fun dismissPausedState() {
        _state.update { if (!it.isRunning && it.isPaused) it.copy(isPaused = false) else it }
    }

    suspend fun clearAutoTaggedGenres(): Int = withContext(Dispatchers.IO) {
        activeRunId.incrementAndGet()
        activeJob?.cancelAndJoin()
        activeJob = null
        deezerAlbumGenresCache.clear()
        artistMusicBrainzCache.clear()
        val cleared = rankerDao.clearAutoTaggedGenres()
        _state.value = MetadataEnrichmentState(
            isRunning = false,
            isPaused = false,
            statusMessage = if (cleared > 0) {
                "Cleared auto-tagged genres on $cleared song${if (cleared == 1) "" else "s"} (manual edits kept)."
            } else {
                "No auto-tagged genres to clear."
            },
            isError = false,
        )
        cleared
    }

    suspend fun saveManualGenres(
        trackId: String,
        genres: List<String>,
        applyToArtist: Boolean,
    ): Int = withContext(Dispatchers.IO) {
        val target = rankerDao.getTrackById(trackId) ?: return@withContext 0
        val normalized = normalizeGenreList(genres, allowCustom = true)
        val encoded = TrackEloEntity.encodeGenres(normalized)
        val nowMs = System.currentTimeMillis()
        if (!applyToArtist) {
            rankerDao.updateTrackManualGenres(
                trackId = trackId,
                genresSerialized = encoded,
                manualOverride = true,
                enrichedAt = nowMs,
            )
            1
        } else {
            val targetPrimary = FavoriteEntityNormalizer.extractCreditedArtists(target)
                .firstOrNull()
                ?.let { FavoriteEntityNormalizer.canonicalArtistKey(it) }
                ?: FavoriteEntityNormalizer.canonicalArtistKey(target.artist)
            val allTracks = rankerDao.getAllTracksOnce()
            val matchingIds = allTracks
                .filter { candidate ->
                    val candidatePrimary = FavoriteEntityNormalizer.extractCreditedArtists(candidate)
                        .firstOrNull()
                        ?.let { FavoriteEntityNormalizer.canonicalArtistKey(it) }
                        ?: FavoriteEntityNormalizer.canonicalArtistKey(candidate.artist)
                    candidatePrimary == targetPrimary
                }
                .map { it.trackId }
            if (matchingIds.isEmpty()) return@withContext 0
            rankerDao.updateTracksManualGenresChunked(
                trackIds = matchingIds,
                genresSerialized = encoded,
                manualOverride = true,
                enrichedAt = nowMs,
            )
            matchingIds.size
        }
    }

    private fun updateStateIfCurrent(
        runId: Long,
        transform: (MetadataEnrichmentState) -> MetadataEnrichmentState,
    ) {
        if (activeRunId.get() != runId) return
        _state.update { current ->
            if (activeRunId.get() == runId) transform(current) else current
        }
    }

    private suspend fun runEnrichment(
        runId: Long,
        includeMusicBrainz: Boolean,
        forceRefreshUnlocked: Boolean,
    ) {
        if (!hasInternetConnection(appContext)) {
            updateStateIfCurrent(runId) {
                MetadataEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    includeMusicBrainz = includeMusicBrainz,
                    statusMessage = "Offline — connect to the internet to fetch genres and release years.",
                    isError = true,
                )
            }
            return
        }

        if (forceRefreshUnlocked) {
            deezerAlbumGenresCache.clear()
            artistMusicBrainzCache.clear()
        }

        val locale = deviceLocale()
        val allTracks = runCatching { rankerDao.getAllTracksOnce() }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()
        val eligible = allTracks.filter { track ->
            val needsGenres = !track.genresManualOverride &&
                (forceRefreshUnlocked || (track.parsedGenres().isEmpty() && track.genreEnrichedAt == null))
            val needsYear = track.releaseYear == null && (forceRefreshUnlocked || track.genreEnrichedAt == null)
            needsGenres || needsYear
        }

        if (eligible.isEmpty()) {
            updateStateIfCurrent(runId) {
                MetadataEnrichmentState(
                    isRunning = false,
                    isPaused = false,
                    includeMusicBrainz = includeMusicBrainz,
                    statusMessage = "All library songs are already checked for genres and release years.",
                    isError = false,
                )
            }
            return
        }

        // Deduplicate by album bucket (or trackId if album metadata is missing) so multi-track
        // albums only need 1–2 API calls instead of querying every track individually.
        val buckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
        for (track in eligible) {
            val albumKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)
                ?: "track:${track.trackId}"
            buckets.getOrPut(albumKey) { mutableListOf() }.add(track)
        }

        val bucketList = buckets.values.toList()
        val totalBuckets = bucketList.size
        var processed = 0
        var taggedTracks = 0
        var yearsFound = 0

        updateStateIfCurrent(runId) {
            MetadataEnrichmentState(
                isRunning = true,
                isPaused = false,
                processedBuckets = 0,
                totalBuckets = totalBuckets,
                taggedTracksInRun = 0,
                releaseYearsFoundInRun = 0,
                includeMusicBrainz = includeMusicBrainz,
                statusMessage = "Fetching genres & release years for $totalBuckets albums…",
                isError = false,
            )
        }

        val pendingUpdates = ArrayList<TrackEloEntity>()
        suspend fun flushPending() {
            if (pendingUpdates.isNotEmpty()) {
                val batch = pendingUpdates.toList()
                pendingUpdates.clear()
                runCatching { rankerDao.upsertTracks(batch) }
            }
        }

        try {
            for (group in bucketList) {
                currentCoroutineContext().ensureActive()
                val rep = group.firstOrNull { !it.isrc.isNullOrBlank() } ?: group.first()
                val lookup = resolveBucketMetadata(
                    rep = rep,
                    includeMusicBrainz = includeMusicBrainz,
                    locale = locale,
                )
                // Never stamp a bucket as enriched if the user paused during its HTTP lookup.
                currentCoroutineContext().ensureActive()
                val nowMs = System.currentTimeMillis()

                for (track in group) {
                    val existingGenres = track.parsedGenres()
                    val mergedGenres = when {
                        track.genresManualOverride -> existingGenres
                        forceRefreshUnlocked -> normalizeGenreList(
                            rawGenres = lookup.genres,
                            allowCustom = false,
                            locale = locale,
                        )
                        lookup.genres.isNotEmpty() -> normalizeGenreList(
                            rawGenres = lookup.genres + existingGenres,
                            allowCustom = false,
                            locale = locale,
                        )
                        else -> existingGenres
                    }
                    val nextYear = track.releaseYear ?: lookup.releaseYear
                    if (!track.genresManualOverride && mergedGenres.isNotEmpty() && (forceRefreshUnlocked || mergedGenres != existingGenres)) {
                        taggedTracks++
                    }
                    if (track.releaseYear == null && nextYear != null) {
                        yearsFound++
                    }
                    pendingUpdates.add(
                        track.copy(
                            genresSerialized = TrackEloEntity.encodeGenres(mergedGenres),
                            genreEnrichedAt = nowMs,
                            releaseYear = nextYear,
                        ),
                    )
                }

                processed++
                if (pendingUpdates.size >= 32 || processed == totalBuckets) {
                    flushPending()
                }

                updateStateIfCurrent(runId) {
                    it.copy(
                        processedBuckets = processed,
                        totalBuckets = totalBuckets,
                        taggedTracksInRun = taggedTracks,
                        releaseYearsFoundInRun = yearsFound,
                        statusMessage = "Processed $processed/$totalBuckets albums ($taggedTracks songs tagged)…",
                    )
                }
            }

            flushPending()

            updateStateIfCurrent(runId) {
                it.copy(
                    isRunning = false,
                    isPaused = false,
                    processedBuckets = processed,
                    totalBuckets = totalBuckets,
                    taggedTracksInRun = taggedTracks,
                    releaseYearsFoundInRun = yearsFound,
                    statusMessage = "Done! Tagged $taggedTracks song${if (taggedTracks == 1) "" else "s"} & $yearsFound release year${if (yearsFound == 1) "" else "s"}.",
                    isError = false,
                )
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                flushPending()
            }
            throw ce
        } catch (err: Exception) {
            withContext(NonCancellable) {
                flushPending()
            }
            updateStateIfCurrent(runId) {
                it.copy(
                    isRunning = false,
                    isPaused = false,
                    statusMessage = err.message ?: "Metadata fetch interrupted after $processed/$totalBuckets albums.",
                    isError = true,
                )
            }
        }
    }

    private data class BucketMetadataResult(
        val genres: List<String>,
        val releaseYear: Int?,
    )

    private suspend fun resolveBucketMetadata(
        rep: TrackEloEntity,
        includeMusicBrainz: Boolean,
        locale: Locale,
    ): BucketMetadataResult {
        val collectedGenres = LinkedHashSet<String>()
        var year: Int? = rep.releaseYear

        // 1. Deezer exact ISRC lookup → album genres + release_date
        val cleanIsrc = rep.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.length in 10..15 }
        var deezerAlbumId: Long? = null
        if (cleanIsrc != null) {
            val trackJson = fetchJson("https://api.deezer.com/track/isrc:${urlEncode(cleanIsrc)}", locale = locale)
            if (trackJson != null) {
                if (year == null) {
                    year = TrackEloEntity.parseReleaseYear(trackJson.optString("release_date"))
                }
                deezerAlbumId = trackJson.optJSONObject("album")?.optLong("id", 0L)?.takeIf { it > 0L }
            }
        }

        // Fallback to Deezer search when ISRC is absent/unmatched
        if (deezerAlbumId == null) {
            val primaryArtist = VersionDuplicateDetector.normalizePrimaryArtist(rep.artist)
                .ifBlank { rep.artist.trim() }
            val baseTitle = VersionDuplicateDetector.normalizeBaseTitle(rep.title)
                .ifBlank { rep.title.trim() }
            if (primaryArtist.isNotBlank() && baseTitle.isNotBlank()) {
                val query = urlEncode("artist:\"$primaryArtist\" track:\"$baseTitle\"")
                val searchJson = fetchJson("https://api.deezer.com/search?q=$query&limit=3", locale = locale)
                val data = searchJson?.optJSONArray("data")
                if (data != null && data.length() > 0) {
                    val first = data.optJSONObject(0)
                    deezerAlbumId = first?.optJSONObject("album")?.optLong("id", 0L)?.takeIf { it > 0L }
                }
            }
        }

        if (deezerAlbumId != null) {
            val cached = deezerAlbumGenresCache[deezerAlbumId]
            if (cached != null) {
                collectedGenres.addAll(cached)
            } else {
                val albumJson = fetchJson("https://api.deezer.com/album/$deezerAlbumId", locale = locale)
                if (albumJson != null) {
                    if (year == null) {
                        year = TrackEloEntity.parseReleaseYear(albumJson.optString("release_date"))
                    }
                    val parsed = parseDeezerAlbumGenres(albumJson, locale = locale)
                    deezerAlbumGenresCache[deezerAlbumId] = parsed
                    collectedGenres.addAll(parsed)
                }
            }
        }

        // 2. iTunes Search cross-reference whenever Deezer found no usable genre or no year
        if (collectedGenres.isEmpty() || year == null) {
            val itunes = fetchItunesMetadata(rep, locale = locale)
            if (itunes != null) {
                collectedGenres.addAll(itunes.genres)
                if (year == null) year = itunes.releaseYear
            }
        }

        // 3. Optional MusicBrainz community sub-genres (1 req/sec, cached per primary artist)
        if (includeMusicBrainz) {
            val primaryArtist = FavoriteEntityNormalizer.extractCreditedArtists(rep)
                .firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: rep.artist.trim()
            if (primaryArtist.isNotEmpty()) {
                val artistKey = FavoriteEntityNormalizer.canonicalArtistKey(primaryArtist)
                val cachedMb = artistMusicBrainzCache[artistKey]
                if (cachedMb != null) {
                    collectedGenres.addAll(cachedMb)
                } else {
                    val mbGenres = fetchMusicBrainzArtistGenres(primaryArtist, locale = locale)
                    artistMusicBrainzCache[artistKey] = mbGenres
                    collectedGenres.addAll(mbGenres)
                }
            }
        }

        return BucketMetadataResult(
            genres = normalizeGenreList(collectedGenres, allowCustom = false, locale = locale),
            releaseYear = year,
        )
    }

    private fun parseDeezerAlbumGenres(albumJson: JSONObject, locale: Locale): List<String> {
        val raw = mutableListOf<String>()
        val genresObj = albumJson.optJSONObject("genres")
        val arr = genresObj?.optJSONArray("data")
        val preferCanonicalEnglish = locale.language.equals("en", ignoreCase = true)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                if (id in DEEZER_IGNORED_GENRE_IDS) continue
                // Deezer edge servers can still localize genre names by caller IP even when
                // Accept-Language is provided; map language-independent genre IDs on English devices.
                if (preferCanonicalEnglish) {
                    val english = mapDeezerGenreIdToEnglish(id)
                    if (english != null) {
                        raw.add(english)
                        continue
                    }
                }
                val name = obj.optString("name").trim()
                if (name.isNotEmpty()) raw.add(name)
            }
        }
        return normalizeGenreList(raw, allowCustom = false, locale = locale)
    }

    private suspend fun fetchItunesMetadata(track: TrackEloEntity, locale: Locale): BucketMetadataResult? {
        val primaryArtist = VersionDuplicateDetector.normalizePrimaryArtist(track.artist)
            .ifBlank { track.artist.trim() }
        val baseTitle = VersionDuplicateDetector.normalizeBaseTitle(track.title)
            .ifBlank { track.title.trim() }
        if (primaryArtist.isBlank() || baseTitle.isBlank()) return null

        // Respect Apple's ~20 req/min guideline (min 3.05s between iTunes calls)
        val now = System.currentTimeMillis()
        val waitMs = (lastItunesCallMs + ITUNES_MIN_INTERVAL_MS) - now
        if (waitMs > 0L) delay(waitMs)
        lastItunesCallMs = System.currentTimeMillis()

        val term = urlEncode("$primaryArtist $baseTitle")
        val (country, lang) = buildItunesLocaleParams(locale)
        val langQuery = if (lang != null) "&lang=$lang" else ""
        val json = fetchJson(
            url = "https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=5&country=$country$langQuery",
            locale = locale,
        ) ?: return null
        val results = json.optJSONArray("results") ?: return null
        if (results.length() == 0) return null

        val targetArtistNorm = primaryArtist.lowercase(Locale.US)
        var best: JSONObject? = null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val artist = item.optString("artistName").lowercase(Locale.US)
            if (artist.contains(targetArtistNorm) || targetArtistNorm.contains(artist)) {
                best = item
                break
            }
        }
        val picked = best ?: results.optJSONObject(0) ?: return null
        val genre = picked.optString("primaryGenreName").trim()
        val year = TrackEloEntity.parseReleaseYear(picked.optString("releaseDate"))
        val normalized = normalizeGenreList(listOf(genre), allowCustom = false, locale = locale)
        return BucketMetadataResult(genres = normalized, releaseYear = year)
    }

    private suspend fun fetchMusicBrainzArtistGenres(artistName: String, locale: Locale): List<String> {
        val now = System.currentTimeMillis()
        val waitMs = (lastMusicBrainzCallMs + MUSICBRAINZ_MIN_INTERVAL_MS) - now
        if (waitMs > 0L) delay(waitMs)
        lastMusicBrainzCallMs = System.currentTimeMillis()

        val query = urlEncode("artist:\"$artistName\"")
        val json = fetchJson(
            url = "https://musicbrainz.org/ws/2/artist/?query=$query&fmt=json&limit=2",
            userAgent = MUSICBRAINZ_USER_AGENT,
            locale = locale,
        ) ?: return emptyList()

        val artists = json.optJSONArray("artists") ?: return emptyList()
        if (artists.length() == 0) return emptyList()
        val first = artists.optJSONObject(0) ?: return emptyList()
        val tags = first.optJSONArray("tags") ?: return emptyList()

        val rankedTags = ArrayList<Pair<String, Int>>()
        for (i in 0 until tags.length()) {
            val tagObj = tags.optJSONObject(i) ?: continue
            val name = tagObj.optString("name").trim()
            val count = tagObj.optInt("count", 0)
            if (name.isNotEmpty() && count > 0) {
                rankedTags.add(name to count)
            }
        }
        val topNames = rankedTags
            .sortedByDescending { it.second }
            .map { it.first }
            .take(5)
        return normalizeGenreList(topNames, allowCustom = false, locale = locale).take(3)
    }

    private suspend fun fetchJson(
        url: String,
        userAgent: String? = null,
        locale: Locale = deviceLocale(),
    ): JSONObject? {
        currentCoroutineContext().ensureActive()
        return try {
            val builder = Request.Builder()
                .url(url)
                .header("Accept-Language", buildAcceptLanguageHeader(locale))
                .get()
            if (!userAgent.isNullOrBlank()) {
                builder.header("User-Agent", userAgent)
            }
            httpClient.newCall(builder.build()).executeCancellable().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string()?.takeIf { it.isNotBlank() } ?: return@use null
                JSONObject(body)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private fun deviceLocale(): Locale = runCatching {
        appContext.resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)
    }.getOrNull() ?: Locale.getDefault()

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun hasInternetConnection(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching true
            val network = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    companion object {
        private const val ITUNES_MIN_INTERVAL_MS = 3_050L
        private const val MUSICBRAINZ_MIN_INTERVAL_MS = 1_100L
        private const val MUSICBRAINZ_USER_AGENT = "SpotifyEloRanker/1.0 (Android; personal-library-stats)"

        private val IGNORED_RAW_GENRES = setOf(
            "all",
            "music",
            "unknown",
            "misc",
            "miscellaneous",
            "various",
            "other",
            "seen live",
            "favorites",
            "favourite",
            "usa",
            "uk",
            "american",
            "british",
            "english",
            "male vocalists",
            "female vocalists",
        )

        private val CANONICAL_GENRE_MAP = mapOf(
            "rap/hip hop" to "Hip-Hop / Rap",
            "hip-hop/rap" to "Hip-Hop / Rap",
            "hip hop/rap" to "Hip-Hop / Rap",
            "hip hop" to "Hip-Hop / Rap",
            "hip-hop" to "Hip-Hop / Rap",
            "rap" to "Hip-Hop / Rap",
            "r&b/soul" to "R&B / Soul",
            "r&b" to "R&B / Soul",
            "contemporary r&b" to "R&B / Soul",
            "rhythm & blues" to "R&B / Soul",
            "soul" to "R&B / Soul",
            "neo-soul" to "Neo-Soul",
            "neo soul" to "Neo-Soul",
            "electro" to "Electronic",
            "electronic" to "Electronic",
            "electronica" to "Electronic",
            "dance/electronic" to "Electronic",
            "edm" to "Electronic",
            "dance" to "Dance / Club",
            "house" to "House",
            "techno" to "Techno",
            "drum and bass" to "Drum & Bass",
            "drum & bass" to "Drum & Bass",
            "dnb" to "Drum & Bass",
            "alt rock" to "Alternative",
            "alternative rock" to "Alternative",
            "alternative" to "Alternative",
            "indie" to "Indie",
            "indie rock" to "Indie Rock",
            "indie pop" to "Indie Pop",
            "pop" to "Pop",
            "synth-pop" to "Synth-Pop",
            "synthpop" to "Synth-Pop",
            "k-pop" to "K-Pop",
            "kpop" to "K-Pop",
            "j-pop" to "J-Pop",
            "jpop" to "J-Pop",
            "rock" to "Rock",
            "classic rock" to "Classic Rock",
            "hard rock" to "Hard Rock",
            "punk" to "Punk",
            "punk rock" to "Punk",
            "pop punk" to "Pop Punk",
            "post-punk" to "Post-Punk",
            "metal" to "Metal",
            "heavy metal" to "Metal",
            "folk" to "Folk",
            "singer/songwriter" to "Singer-Songwriter",
            "singer-songwriter" to "Singer-Songwriter",
            "country" to "Country",
            "jazz" to "Jazz",
            "blues" to "Blues",
            "classical" to "Classical",
            "soundtrack" to "Soundtrack",
            "films/games" to "Soundtrack",
            "film soundtrack" to "Soundtrack",
            "latin" to "Latin",
            "reggae" to "Reggae",
            "reggaeton" to "Reggaeton",
            "afrobeats" to "Afrobeats",
            "ambient" to "Ambient",
            "shoegaze" to "Shoegaze",
            "dream pop" to "Dream Pop",
            "psychedelic rock" to "Psychedelic",
            "lo-fi" to "Lo-Fi",
            "lofi" to "Lo-Fi",
            "funk" to "Funk",
            "disco" to "Disco",
            "gospel" to "Gospel",
            "hyperpop" to "Hyperpop",
            "trap" to "Trap",
            "emo" to "Emo",
        )

        private val DEEZER_IGNORED_GENRE_IDS = setOf(0, 457, 459)

        private val DEEZER_ENGLISH_GENRE_ID_MAP = mapOf(
            2 to "African",
            12 to "Arabic",
            16 to "Asian",
            52 to "French Chanson",
            75 to "Brazilian",
            81 to "Indian",
            84 to "Country",
            85 to "Alternative",
            95 to "Kids",
            98 to "Classical",
            106 to "Electronic",
            113 to "Dance / Club",
            116 to "Hip-Hop / Rap",
            129 to "Jazz",
            132 to "Pop",
            144 to "Reggae",
            152 to "Rock",
            153 to "Blues",
            165 to "R&B / Soul",
            169 to "R&B / Soul",
            173 to "Soundtrack",
            186 to "Christian",
            197 to "Latin",
            464 to "Metal",
            466 to "Folk",
        )

        private val ENGLISH_ITUNES_COUNTRIES = setOf("US", "GB", "CA", "AU", "NZ", "IE")

        private val DEFAULT_COUNTRY_BY_LANGUAGE = mapOf(
            "en" to "US",
            "ja" to "JP",
            "de" to "DE",
            "fr" to "FR",
            "es" to "ES",
            "it" to "IT",
            "pt" to "BR",
            "ko" to "KR",
            "tr" to "TR",
            "nl" to "NL",
            "sv" to "SE",
            "pl" to "PL",
        )

        fun mapDeezerGenreIdToEnglish(genreId: Int): String? = DEEZER_ENGLISH_GENRE_ID_MAP[genreId]

        fun buildAcceptLanguageHeader(locale: Locale): String {
            val lang = locale.language.lowercase(Locale.US).ifBlank { "en" }
            val country = locale.country.uppercase(Locale.US)
            return if (lang == "en" && country.isNotBlank() && country !in ENGLISH_ITUNES_COUNTRIES) {
                "en-US,en;q=0.9"
            } else if (country.length == 2) {
                "$lang-$country,$lang;q=0.9"
            } else {
                lang
            }
        }

        fun buildItunesLocaleParams(locale: Locale): Pair<String, String?> {
            val lang = locale.language.lowercase(Locale.US).ifBlank { "en" }
            val country = locale.country.uppercase(Locale.US)
            return when (lang) {
                "en" -> {
                    val safeCountry = if (country in ENGLISH_ITUNES_COUNTRIES) country else "US"
                    safeCountry to "en_us"
                }
                "ja" -> {
                    val safeCountry = if (country.length == 2) country else "JP"
                    safeCountry to "ja_jp"
                }
                else -> {
                    val safeCountry = country.takeIf { it.length == 2 }
                        ?: DEFAULT_COUNTRY_BY_LANGUAGE[lang]
                        ?: "US"
                    safeCountry to null
                }
            }
        }

        fun normalizeGenreName(
            raw: String?,
            allowCustom: Boolean = false,
            locale: Locale = Locale.US,
        ): String? {
            val cleaned = raw
                ?.trim()
                ?.replace(Regex("\\s+"), " ")
                .orEmpty()
            if (cleaned.length < 2 || cleaned.length > 36) return null
            val lowerAscii = cleaned.lowercase(Locale.US)
            if (!allowCustom && lowerAscii in IGNORED_RAW_GENRES) return null
            CANONICAL_GENRE_MAP[lowerAscii]?.let { return it }
            // Avoid noisy non-genre numeric/decade community tags from MusicBrainz unless custom
            if (!allowCustom && lowerAscii.matches(Regex("^\\d{4}s?$"))) return null
            return cleaned.split(' ').joinToString(" ") { word ->
                if (word.any { it.isUpperCase() } && word.length <= 4) {
                    word
                } else {
                    word.replaceFirstChar { ch ->
                        if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString()
                    }
                }
            }
        }

        fun normalizeGenreList(
            rawGenres: Iterable<String?>,
            allowCustom: Boolean = false,
            locale: Locale = Locale.US,
        ): List<String> {
            val seen = LinkedHashMap<String, String>()
            for (raw in rawGenres) {
                val normalized = normalizeGenreName(raw, allowCustom = allowCustom, locale = locale) ?: continue
                val key = normalized.lowercase(locale)
                if (key !in seen) {
                    seen[key] = normalized
                }
            }
            return seen.values.take(6).toList()
        }
    }
}
