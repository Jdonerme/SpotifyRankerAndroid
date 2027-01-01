package com.example.domain

import com.example.data.api.NormalizedTrack
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * 2-Pass Same-Recording Version Duplicate Detector matching docs/playlist-auditor-spec.md:
 * - Pass 1: Exact uppercase ISRC grouping (>= 2 distinct track IDs).
 * - Pass 2: Local-file / missing-ISRC heuristic with packaging-only suffix stripping,
 *           primary artist normalization, recording-variant signature separation,
 *           duration +/- 4000ms clustering, and distinct-ISRC exclusion guard.
 */
object VersionDuplicateDetector {
    private const val DURATION_TOLERANCE_MS = 4000L

    private val DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val PAREN_BLOCK_REGEX = Regex("""\s*[\(\[]([^\)\]]+)[\)\]]""")
    private val TRAILING_DASH_REGEX = Regex("""\s+[-–—]\s+([^-–—]+)$""")
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    // Keywords indicating a genuinely different musical recording (must never be stripped as packaging)
    private val DIFFERENT_RECORDING_KEYWORDS = Regex(
        """\b(live|concert|unplugged|tiny\s+desk|tour|acoustic|stripped|remix|mix|vip|dub|club|demo|sessions?|bbc|instrumental|karaoke|a\s*cappella|acapella|orchestral|symphonic|piano\s+version|extended|radio\s+edit|sped\s+up|slowed|reverb|chopped|alt(?:ernate)?\s+version|commentary|cover|tribute|re-?recorded|taylor['’]s\s+version|(?:chinese|mandarin|cantonese|japanese|korean|english|spanish|french)\s+ver(?:sion)?\.?)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Packaging-only descriptors safe to strip when normalizing base title
    private val PACKAGING_ONLY_REGEX = Regex(
        """\b(remaster(?:ed)?(?:\s+\d{4})?|\d{4}\s+remaster(?:ed)?|single\s+version|album\s+version|original(?:\s+(?:version|mix))?|explicit|clean|bonus\s+track|deluxe(?:\s+edition)?|anniversary(?:\s+edition)?|mono|stereo|(?:feat|ft)\.?\s+.+)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val VARIANT_RULES: List<Pair<String, Regex>> = listOf(
        "live" to Regex("""\blive\b|\bconcert\b|\bunplugged\b|\btiny\s+desk\b|\btour\b""", RegexOption.IGNORE_CASE),
        "acoustic" to Regex("""\bacoustic\b|\bstripped\b""", RegexOption.IGNORE_CASE),
        "remix" to Regex("""\bremix\b|\bmix\b|\bvip\b|\bdub\b|\bclub\b""", RegexOption.IGNORE_CASE),
        "demo" to Regex("""\bdemo\b|\bsessions?\b|\bbbc\b""", RegexOption.IGNORE_CASE),
        "instrumental" to Regex("""\binstrumental\b|\bkaraoke\b|\ba\s*cappella\b|\bacapella\b""", RegexOption.IGNORE_CASE),
        "orchestral" to Regex("""\borchestral\b|\bsymphonic\b|\bpiano\s+version\b""", RegexOption.IGNORE_CASE),
        "edit" to Regex("""\bextended\b|\bradio\s+edit\b|\bsped\s+up\b|\bslowed\b|\breverb\b|\bchopped\b""", RegexOption.IGNORE_CASE),
        "alternate" to Regex("""\balt(?:ernate)?\s+version\b|\bcommentary\b|\bcover\b|\btribute\b""", RegexOption.IGNORE_CASE),
        "rerecorded" to Regex("""\bre-?recorded\b|\btaylor['’]s\s+version\b""", RegexOption.IGNORE_CASE),
        "lang_zh" to Regex("""\b(?:chinese|mandarin|cantonese)\s+ver(?:sion)?\.?\b""", RegexOption.IGNORE_CASE),
        "lang_ja" to Regex("""\bjapanese\s+ver(?:sion)?\.?\b""", RegexOption.IGNORE_CASE),
        "lang_ko" to Regex("""\bkorean\s+ver(?:sion)?\.?\b""", RegexOption.IGNORE_CASE),
        "lang_en" to Regex("""\benglish\s+ver(?:sion)?\.?\b""", RegexOption.IGNORE_CASE),
        "lang_es" to Regex("""\bspanish\s+ver(?:sion)?\.?\b""", RegexOption.IGNORE_CASE),
    )

    private val ALBUM_LIVE_REGEX = Regex(
        """\blive\s+(?:at|from|in)\b|\bmtv\s+unplugged\b|\btiny\s+desk\b""",
        RegexOption.IGNORE_CASE,
    )

    private val ARTIST_FEAT_REGEX = Regex(
        """\s+(?:feat\.?|ft\.?|featuring)\s+.+$""",
        RegexOption.IGNORE_CASE,
    )

    data class TierTrackEntry(
        val tier: TierOption,
        val track: NormalizedTrack,
    )

    /**
     * Artist + base song title key used for matching a local file replacement against a
     * non-local Spotify track regardless of track duration differences.
     */
    data class LocalMirrorKey(
        val artistKey: String,
        val baseTitle: String,
    )

    fun isLocalTrack(track: NormalizedTrack): Boolean =
        track.isLocal || track.uri.startsWith("spotify:local:") || track.id.startsWith("local:")

    fun isLocalTrack(track: com.example.data.db.TrackEloEntity): Boolean =
        track.uri.startsWith("spotify:local:") ||
            track.trackId.startsWith("spotify:local:") ||
            track.trackId.startsWith("local:")

    fun buildLocalMirrorKeys(artists: String, title: String): List<LocalMirrorKey> {
        val baseTitle = normalizeBaseTitle(title)
        if (baseTitle.isEmpty()) return emptyList()
        val primaryArtist = normalizePrimaryArtist(artists)
        val fullArtist = normalizeFullArtists(artists)
        return buildList(2) {
            if (primaryArtist.isNotEmpty() && primaryArtist != "unknown artist") {
                add(LocalMirrorKey(artistKey = primaryArtist, baseTitle = baseTitle))
            }
            if (fullArtist.isNotEmpty() && fullArtist != "unknown artist" && fullArtist != primaryArtist) {
                add(LocalMirrorKey(artistKey = fullArtist, baseTitle = baseTitle))
            }
        }
    }

    fun buildLocalMirrorKeys(track: NormalizedTrack): List<LocalMirrorKey> =
        buildLocalMirrorKeys(track.artists, track.name)

    fun buildLocalMirrorKeys(track: com.example.data.db.TrackEloEntity): List<LocalMirrorKey> =
        buildLocalMirrorKeys(track.artist, track.title)

    fun collectNonLocalMirrorKeys(tracks: Iterable<NormalizedTrack>): Set<LocalMirrorKey> {
        val keys = HashSet<LocalMirrorKey>()
        for (track in tracks) {
            if (!isLocalTrack(track)) {
                keys.addAll(buildLocalMirrorKeys(track))
            }
        }
        return keys
    }

    fun isIgnoredLocalMirror(
        track: NormalizedTrack,
        nonLocalMirrorKeys: Set<LocalMirrorKey>,
    ): Boolean {
        if (!isLocalTrack(track) || nonLocalMirrorKeys.isEmpty()) return false
        return buildLocalMirrorKeys(track).any { it in nonLocalMirrorKeys }
    }

    fun detect(tierEntries: List<TierTrackEntry>): List<VersionDuplicateGroup> {
        if (tierEntries.size < 2) return emptyList()

        // Special duplicate rule: if a local file matches a non-local Spotify track by artist
        // and song title (even if duration differs), ignore the local file completely.
        val nonLocalMirrorKeys = collectNonLocalMirrorKeys(tierEntries.map { it.track })
        val effectiveEntries = if (nonLocalMirrorKeys.isEmpty()) {
            tierEntries
        } else {
            tierEntries.filterNot { isIgnoredLocalMirror(it.track, nonLocalMirrorKeys) }
        }
        if (effectiveEntries.size < 2) return emptyList()

        val groups = mutableListOf<VersionDuplicateGroup>()
        val claimedTrackIds = mutableSetOf<String>()

        // Pass 1: Exact ISRC match (>= 2 distinct track IDs)
        val byIsrc = linkedMapOf<String, MutableList<TierTrackEntry>>()
        for (entry in effectiveEntries) {
            val isrc = entry.track.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: continue
            byIsrc.getOrPut(isrc) { mutableListOf() }.add(entry)
        }

        for ((isrc, entries) in byIsrc) {
            val distinctIds = entries.map { it.track.id }.toSet()
            if (distinctIds.size < 2) continue
            claimedTrackIds.addAll(distinctIds)
            val occurrences = deduplicateOccurrences(entries)
            val primary = occurrences.first().track
            groups.add(
                VersionDuplicateGroup(
                    id = "isrc:$isrc",
                    reason = VersionMatchReason.ISRC,
                    reasonLabel = "Same recording · ISRC $isrc",
                    primaryTitle = primary.name,
                    primaryArtist = primary.artists,
                    occurrences = occurrences,
                ),
            )
        }

        // Pass 2: Local-file / missing-ISRC heuristic
        data class BucketKey(
            val primaryArtist: String,
            val baseTitle: String,
            val variantSignature: String,
        )

        val buckets = linkedMapOf<BucketKey, MutableList<TierTrackEntry>>()
        for (entry in effectiveEntries) {
            if (entry.track.id in claimedTrackIds) continue
            val artistKey = normalizePrimaryArtist(entry.track.artists)
            val titleKey = normalizeBaseTitle(entry.track.name)
            if (artistKey.isEmpty() || titleKey.isEmpty()) continue
            val variantSig = extractVariantSignature(entry.track.name, entry.track.albumName)
            buckets.getOrPut(BucketKey(artistKey, titleKey, variantSig)) { mutableListOf() }.add(entry)
        }

        var heuristicIdx = 0
        for ((bucketKey, bucketEntries) in buckets) {
            val distinctInBucket = bucketEntries.map { it.track.id }.toSet()
            if (distinctInBucket.size < 2) continue

            // Connected-component clustering respecting +/- 4000ms duration & non-conflicting ISRCs
            val clusters = mutableListOf<MutableList<TierTrackEntry>>()
            for (candidate in bucketEntries) {
                val matchingCluster = clusters.firstOrNull { cluster ->
                    cluster.all { member -> areCompatibleForHeuristic(member.track, candidate.track) }
                }
                if (matchingCluster != null) {
                    matchingCluster.add(candidate)
                } else {
                    clusters.add(mutableListOf(candidate))
                }
            }

            for (cluster in clusters) {
                val distinctIds = cluster.map { it.track.id }.toSet()
                if (distinctIds.size < 2) continue
                val hasLocalOrMissingIsrc = cluster.any { isLocalTrack(it.track) || it.track.isrc.isNullOrBlank() }
                if (!hasLocalOrMissingIsrc) continue

                val hasLocal = cluster.any { isLocalTrack(it.track) }
                val hasSpotify = cluster.any { !isLocalTrack(it.track) }
                val reason = if (hasLocal && hasSpotify) {
                    VersionMatchReason.LOCAL_MATCH
                } else {
                    VersionMatchReason.TITLE_DURATION
                }
                val reasonLabel = when (reason) {
                    VersionMatchReason.LOCAL_MATCH -> "Local file & Spotify track · same version & length"
                    VersionMatchReason.TITLE_DURATION -> "Same recording · matching title, artist & length"
                    VersionMatchReason.ISRC -> ""
                }
                val occurrences = deduplicateOccurrences(cluster)
                val primary = occurrences.firstOrNull { !isLocalTrack(it.track) }?.track
                    ?: occurrences.first().track
                heuristicIdx += 1
                groups.add(
                    VersionDuplicateGroup(
                        id = "heur:$heuristicIdx:${bucketKey.primaryArtist}:${bucketKey.baseTitle}",
                        reason = reason,
                        reasonLabel = reasonLabel,
                        primaryTitle = primary.name,
                        primaryArtist = primary.artists,
                        occurrences = occurrences,
                    ),
                )
            }
        }

        return groups.sortedWith(compareBy({ it.primaryArtist.lowercase(Locale.US) }, { it.primaryTitle.lowercase(Locale.US) }))
    }

    private fun areCompatibleForHeuristic(a: NormalizedTrack, b: NormalizedTrack): Boolean {
        val isrcA = a.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val isrcB = b.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        if (isrcA != null && isrcB != null && isrcA != isrcB) {
            return false
        }
        val durA = a.durationMs
        val durB = b.durationMs
        if (durA != null && durB != null && abs(durA - durB) > DURATION_TOLERANCE_MS) {
            return false
        }
        return true
    }

    private fun deduplicateOccurrences(entries: List<TierTrackEntry>): List<VersionDuplicateOccurrence> {
        val seen = linkedSetOf<String>()
        val result = mutableListOf<VersionDuplicateOccurrence>()
        for (entry in entries) {
            val key = "${entry.tier.key}:${entry.track.id}:${entry.track.uri}"
            if (seen.add(key)) {
                result.add(
                    VersionDuplicateOccurrence(
                        occurrenceId = key,
                        track = entry.track,
                        tier = entry.tier,
                    ),
                )
            }
        }
        return result.sortedBy { it.tier.key }
    }

    internal fun stripDiacritics(input: String): String {
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFKD)
        val stripped = DIACRITICS_REGEX.replace(normalized, "")
        return Normalizer.normalize(stripped, Normalizer.Form.NFC)
    }

    internal fun normalizePrimaryArtist(artists: String): String {
        val firstCommaSafe = FavoriteEntityNormalizer.splitLegacyArtistString(artists).firstOrNull()
            ?: artists.substringBefore(',')
        val first = firstCommaSafe
            .substringBefore(';')
            .substringBefore(" / ")
            .replace(ARTIST_FEAT_REGEX, "")
            .trim()
        var clean = stripDiacritics(first).lowercase(Locale.US).trim()
        if (clean.startsWith("the ")) {
            clean = clean.removePrefix("the ").trim()
        }
        clean = NON_ALNUM_REGEX.replace(clean, " ")
        return MULTI_SPACE_REGEX.replace(clean, " ").trim()
    }

    internal fun normalizeFullArtists(artists: String): String {
        val strippedFeat = artists.replace(ARTIST_FEAT_REGEX, " ").trim()
        var clean = stripDiacritics(strippedFeat).lowercase(Locale.US).trim()
        if (clean.startsWith("the ")) {
            clean = clean.removePrefix("the ").trim()
        }
        clean = NON_ALNUM_REGEX.replace(clean, " ")
        return MULTI_SPACE_REGEX.replace(clean, " ").trim()
    }

    internal fun normalizeBaseTitle(title: String): String {
        var working = stripDiacritics(title).trim()

        // Strip packaging-only parentheticals/brackets if they don't contain different-recording keywords
        working = PAREN_BLOCK_REGEX.replace(working) { match ->
            val inside = match.groupValues[1]
            if (!DIFFERENT_RECORDING_KEYWORDS.containsMatchIn(inside) &&
                PACKAGING_ONLY_REGEX.containsMatchIn(inside)
            ) {
                ""
            } else {
                match.value
            }
        }

        // Iteratively strip trailing " - <packaging>" suffixes
        while (true) {
            val dashMatch = TRAILING_DASH_REGEX.find(working) ?: break
            val suffix = dashMatch.groupValues[1]
            if (!DIFFERENT_RECORDING_KEYWORDS.containsMatchIn(suffix) &&
                PACKAGING_ONLY_REGEX.containsMatchIn(suffix)
            ) {
                working = working.substring(0, dashMatch.range.first).trim()
            } else {
                break
            }
        }

        val lower = working.lowercase(Locale.US)
        val cleaned = NON_ALNUM_REGEX.replace(lower, " ")
        return MULTI_SPACE_REGEX.replace(cleaned, " ").trim()
    }

    /**
     * Checks whether two track titles refer to the same base song, including bilingual dual-script
     * parentheticals common in K-pop/J-pop/C-pop catalogs (e.g. `"Touch"` matching `"Touch (터치)"`
     * or `"터치 (Touch)"`), while strictly keeping distinct language versions (`Chinese Ver.`) and
     * recording variants (`Remix`, `Live`, `Acoustic`) separate.
     */
    internal fun titlesMatch(titleA: String, titleB: String): Boolean {
        val baseA = normalizeBaseTitle(titleA)
        val baseB = normalizeBaseTitle(titleB)
        if (baseA.isEmpty() || baseB.isEmpty()) return false
        if (baseA == baseB) return true
        val aliasesA = extractBilingualTitleAliases(titleA, baseA)
        val aliasesB = extractBilingualTitleAliases(titleB, baseB)
        return aliasesA.any { it in aliasesB }
    }

    internal fun extractBilingualTitleAliases(title: String, baseNorm: String = normalizeBaseTitle(title)): Set<String> {
        val aliases = LinkedHashSet<String>(3)
        if (baseNorm.isNotEmpty()) aliases.add(baseNorm)
        val stripped = stripDiacritics(title).trim()
        val match = PAREN_BLOCK_REGEX.find(stripped) ?: return aliases
        val inside = match.groupValues[1].trim()
        if (inside.isEmpty() || DIFFERENT_RECORDING_KEYWORDS.containsMatchIn(inside)) return aliases
        val outside = (stripped.substring(0, match.range.first) + " " + stripped.substring(match.range.last + 1)).trim()
        if (outside.isEmpty()) return aliases

        val outsideHasLatin = outside.any { it in 'a'..'z' || it in 'A'..'Z' }
        val outsideHasNonLatin = outside.any { Character.isLetter(it) && it !in 'a'..'z' && it !in 'A'..'Z' }
        val insideHasLatin = inside.any { it in 'a'..'z' || it in 'A'..'Z' }
        val insideHasNonLatin = inside.any { Character.isLetter(it) && it !in 'a'..'z' && it !in 'A'..'Z' }

        val isCrossScriptPair = (outsideHasLatin && !outsideHasNonLatin && insideHasNonLatin && !insideHasLatin) ||
            (outsideHasNonLatin && !outsideHasLatin && insideHasLatin && !insideHasNonLatin)
        if (isCrossScriptPair) {
            val normOut = normalizeBaseTitle(outside)
            val normIn = normalizeBaseTitle(inside)
            if (normOut.isNotEmpty()) aliases.add(normOut)
            if (normIn.isNotEmpty()) aliases.add(normIn)
        }
        return aliases
    }

    internal fun extractVariantSignature(title: String, albumName: String): String {
        val normTitle = stripDiacritics(title)
        val normAlbum = stripDiacritics(albumName)
        val tags = mutableSetOf<String>()

        for ((tag, regex) in VARIANT_RULES) {
            if (regex.containsMatchIn(normTitle)) {
                tags.add(tag)
            }
        }
        if (ALBUM_LIVE_REGEX.containsMatchIn(normAlbum)) {
            tags.add("live")
        }
        if (tags.isEmpty()) return "studio"
        return tags.sorted().joinToString("+")
    }
}
