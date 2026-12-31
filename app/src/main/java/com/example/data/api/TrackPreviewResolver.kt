package com.example.data.api

import com.example.data.db.TrackEloEntity
import com.example.domain.VersionDuplicateDetector
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Resolves 30-second HTTPS audio preview URLs for Spotify tracks without needing any API key,
 * Spotify Premium, or Spotify playback control:
 * 1. Primary: Deezer exact ISRC lookup (`https://api.deezer.com/track/isrc:{isrc}`)
 * 2. Fallback 1: iTunes Search API (`https://itunes.apple.com/search`) scored by title/artist/album/duration
 * 3. Fallback 2: Deezer Search API (`https://api.deezer.com/search`) scored by title/artist/duration
 *
 * Results are cached in memory with TTLs (short TTL for Deezer expiring tokens, longer for iTunes)
 * and concurrent lookups for the same trackId are coalesced to avoid duplicate network calls.
 */
class TrackPreviewResolver(
    baseClient: OkHttpClient,
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private data class CachedPreview(
        val url: String?,
        val expiresAtMs: Long,
    )

    private val cache = ConcurrentHashMap<String, CachedPreview>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val concurrencyLimit = Semaphore(permits = 3)

    fun isLocalTrack(track: TrackEloEntity): Boolean =
        track.uri.startsWith("spotify:local:", ignoreCase = true) ||
            track.trackId.startsWith("local:", ignoreCase = true)

    fun getCachedUrl(trackId: String, nowMs: Long = System.currentTimeMillis()): String? {
        val entry = cache[trackId] ?: return null
        return if (nowMs < entry.expiresAtMs) entry.url else null
    }

    fun isConfirmedUnavailable(trackId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entry = cache[trackId] ?: return false
        return nowMs < entry.expiresAtMs && entry.url == null
    }

    suspend fun resolvePreviewUrl(track: TrackEloEntity): String? {
        if (isLocalTrack(track)) return null

        val nowMs = System.currentTimeMillis()
        cache[track.trackId]?.let { cached ->
            if (nowMs < cached.expiresAtMs) {
                return cached.url
            }
        }

        val existing = inFlight[track.trackId]
        if (existing != null) {
            return existing.await()
        }

        val deferred = CompletableDeferred<String?>()
        val raced = inFlight.putIfAbsent(track.trackId, deferred)
        if (raced != null) {
            return raced.await()
        }

        return try {
            val resolved = withContext(Dispatchers.IO) {
                concurrencyLimit.withPermit {
                    lookupOnline(track)
                }
            }
            val ttlMs = when {
                resolved == null -> NEGATIVE_CACHE_TTL_MS
                resolved.contains("dzcdn.net", ignoreCase = true) -> DEEZER_URL_TTL_MS
                else -> ITUNES_URL_TTL_MS
            }
            evictCacheIfOversized()
            cache[track.trackId] = CachedPreview(
                url = resolved,
                expiresAtMs = System.currentTimeMillis() + ttlMs,
            )
            deferred.complete(resolved)
            resolved
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(track.trackId, deferred)
        }
    }

    private fun lookupOnline(track: TrackEloEntity): String? {
        // 1. Exact ISRC via Deezer
        val cleanIsrc = track.isrc?.trim()?.uppercase()?.takeIf { it.length in 10..15 }
        if (cleanIsrc != null) {
            val isrcBody = fetchJson("https://api.deezer.com/track/isrc:${urlEncode(cleanIsrc)}")
            val isrcPreview = isrcBody?.let(::parseDeezerIsrcPreviewUrl)
            if (isrcPreview != null) return isrcPreview
        }

        val primaryArtist = VersionDuplicateDetector.normalizePrimaryArtist(track.artist)
            .ifBlank { track.artist.trim() }
        val baseTitle = VersionDuplicateDetector.normalizeBaseTitle(track.title)
            .ifBlank { track.title.trim() }
        if (baseTitle.isBlank()) return null

        // 2. iTunes Search API (reliable HTTPS .m4a previews, long-lived URLs)
        val term = "$primaryArtist $baseTitle".trim()
        val itunesUrl = "https://itunes.apple.com/search?term=${urlEncode(term)}&media=music&entity=song&limit=6"
        val itunesBody = fetchJson(itunesUrl)
        val itunesPreview = itunesBody?.let {
            selectBestItunesPreviewUrl(
                json = it,
                targetTitle = track.title,
                targetArtist = track.artist,
                targetAlbum = track.albumName,
                targetDurationMs = track.durationMs,
            )
        }
        if (itunesPreview != null) return itunesPreview

        // 3. Deezer Search API fallback
        val deezerQuery = "artist:\"${primaryArtist.replace("\"", "")}\" track:\"${baseTitle.replace("\"", "")}\""
        val deezerUrl = "https://api.deezer.com/search?q=${urlEncode(deezerQuery)}&limit=5"
        val deezerBody = fetchJson(deezerUrl)
        return deezerBody?.let {
            selectBestDeezerSearchPreviewUrl(
                json = it,
                targetTitle = track.title,
                targetArtist = track.artist,
                targetDurationMs = track.durationMs,
            )
        }
    }

    private fun fetchJson(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "SpotifyRankerAndroid/1.0")
            .get()
            .build()
        return runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        }.getOrNull()
    }

    private fun evictCacheIfOversized() {
        if (cache.size <= MAX_CACHE_ENTRIES) return
        val nowMs = System.currentTimeMillis()
        cache.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (cache.size > MAX_CACHE_ENTRIES) {
            val keysToDrop = cache.keys.take(cache.size - (MAX_CACHE_ENTRIES * 3 / 4))
            keysToDrop.forEach { cache.remove(it) }
        }
    }

    companion object {
        private const val DEEZER_URL_TTL_MS = 12 * 60 * 1000L
        private const val ITUNES_URL_TTL_MS = 60 * 60 * 1000L
        private const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val MAX_CACHE_ENTRIES = 300
        private const val MIN_CONFIDENT_SCORE = 0.72

        private fun urlEncode(raw: String): String =
            URLEncoder.encode(raw, StandardCharsets.UTF_8.name())

        internal fun parseDeezerIsrcPreviewUrl(json: String): String? {
            return runCatching {
                val obj = JSONObject(json)
                if (obj.has("error")) return null
                val preview = obj.optString("preview", "").trim()
                preview.takeIf { it.startsWith("https://", ignoreCase = true) }
            }.getOrNull()
        }

        internal fun selectBestItunesPreviewUrl(
            json: String,
            targetTitle: String,
            targetArtist: String,
            targetAlbum: String? = null,
            targetDurationMs: Long? = null,
        ): String? {
            return runCatching {
                val root = JSONObject(json)
                val results = root.optJSONArray("results") ?: return null
                var bestUrl: String? = null
                var bestScore = 0.0
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val preview = item.optString("previewUrl", "").trim()
                    if (!preview.startsWith("https://", ignoreCase = true)) continue
                    val candTitle = item.optString("trackName", "")
                    val candArtist = item.optString("artistName", "")
                    val candAlbum = item.optString("collectionName", "").takeIf { it.isNotBlank() }
                    val candDurationMs = item.optLong("trackTimeMillis", 0L).takeIf { it > 0L }
                    val score = scoreCandidateMatch(
                        targetTitle = targetTitle,
                        targetArtist = targetArtist,
                        targetAlbum = targetAlbum,
                        targetDurationMs = targetDurationMs,
                        candidateTitle = candTitle,
                        candidateArtist = candArtist,
                        candidateAlbum = candAlbum,
                        candidateDurationMs = candDurationMs,
                    )
                    if (score > bestScore) {
                        bestScore = score
                        bestUrl = preview
                    }
                }
                if (bestScore >= MIN_CONFIDENT_SCORE) bestUrl else null
            }.getOrNull()
        }

        internal fun selectBestDeezerSearchPreviewUrl(
            json: String,
            targetTitle: String,
            targetArtist: String,
            targetDurationMs: Long? = null,
        ): String? {
            return runCatching {
                val root = JSONObject(json)
                val data = root.optJSONArray("data") ?: return null
                var bestUrl: String? = null
                var bestScore = 0.0
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val preview = item.optString("preview", "").trim()
                    if (!preview.startsWith("https://", ignoreCase = true)) continue
                    val candTitle = item.optString("title", "")
                    val candArtist = item.optJSONObject("artist")?.optString("name", "").orEmpty()
                    val candAlbum = item.optJSONObject("album")?.optString("title", "")?.takeIf { it.isNotBlank() }
                    val candDurationSec = item.optLong("duration", 0L)
                    val candDurationMs = if (candDurationSec > 0L) candDurationSec * 1000L else null
                    val score = scoreCandidateMatch(
                        targetTitle = targetTitle,
                        targetArtist = targetArtist,
                        targetAlbum = null,
                        targetDurationMs = targetDurationMs,
                        candidateTitle = candTitle,
                        candidateArtist = candArtist,
                        candidateAlbum = candAlbum,
                        candidateDurationMs = candDurationMs,
                    )
                    if (score > bestScore) {
                        bestScore = score
                        bestUrl = preview
                    }
                }
                if (bestScore >= MIN_CONFIDENT_SCORE) bestUrl else null
            }.getOrNull()
        }

        internal fun scoreCandidateMatch(
            targetTitle: String,
            targetArtist: String,
            targetAlbum: String?,
            targetDurationMs: Long?,
            candidateTitle: String,
            candidateArtist: String,
            candidateAlbum: String?,
            candidateDurationMs: Long?,
        ): Double {
            val normTargetTitle = VersionDuplicateDetector.normalizeBaseTitle(targetTitle)
            val normCandTitle = VersionDuplicateDetector.normalizeBaseTitle(candidateTitle)
            if (normTargetTitle.isBlank() || normCandTitle.isBlank()) return 0.0

            val titleScore = tokenSimilarity(normTargetTitle, normCandTitle)
            if (titleScore < 0.55) return 0.0

            val normTargetArtist = VersionDuplicateDetector.normalizePrimaryArtist(targetArtist)
            val normCandArtist = VersionDuplicateDetector.normalizePrimaryArtist(candidateArtist)
            val artistScore = if (normTargetArtist.isBlank() || normCandArtist.isBlank()) {
                0.5
            } else {
                tokenSimilarity(normTargetArtist, normCandArtist)
            }
            if (artistScore < 0.5) return 0.0

            var total = titleScore * 0.62 + artistScore * 0.38

            // Penalize mismatched live/acoustic/remix variants unless both share the variant
            val targetVariant = VersionDuplicateDetector.extractVariantSignature(targetTitle, targetAlbum.orEmpty())
            val candVariant = VersionDuplicateDetector.extractVariantSignature(candidateTitle, candidateAlbum.orEmpty())
            if (targetVariant != candVariant) {
                total -= 0.14
            }

            // Small bonus when duration aligns closely (within 8 seconds)
            if (targetDurationMs != null && targetDurationMs > 0L &&
                candidateDurationMs != null && candidateDurationMs > 0L
            ) {
                val diffMs = abs(targetDurationMs - candidateDurationMs)
                if (diffMs <= 8_000L) {
                    total += 0.05
                } else if (diffMs > 45_000L) {
                    total -= 0.10
                }
            }

            return total.coerceIn(0.0, 1.0)
        }

        private fun tokenSimilarity(a: String, b: String): Double {
            if (a == b) return 1.0
            if (a.contains(b) || b.contains(a)) {
                val minLen = minOf(a.length, b.length).toDouble()
                val maxLen = maxOf(a.length, b.length).toDouble()
                return (0.78 + 0.22 * (minLen / maxLen)).coerceAtMost(0.98)
            }
            val tokensA = a.split(' ').filter { it.isNotBlank() }.toSet()
            val tokensB = b.split(' ').filter { it.isNotBlank() }.toSet()
            if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
            val overlap = tokensA.intersect(tokensB).size.toDouble()
            val union = tokensA.union(tokensB).size.toDouble()
            return if (union > 0.0) overlap / union else 0.0
        }
    }
}
