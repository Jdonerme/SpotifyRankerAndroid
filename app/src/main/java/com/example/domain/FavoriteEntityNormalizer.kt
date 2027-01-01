package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.db.TrackEloEntity
import java.text.Normalizer
import java.util.Locale

/**
 * Pure deterministic normalization helpers for Favorite Albums & Favorite Artists:
 * - Merges Deluxe / Remastered / Expanded / Anniversary / Bonus editions into one canonical album key.
 * - Extracts all credited artists (including features) while protecting artists whose names contain
 *   commas (e.g., "Tyler, The Creator", "Earth, Wind & Fire").
 */
object FavoriteEntityNormalizer {

    const val ARTIST_DELIMITER = "\u001F"

    private val KNOWN_COMMA_ARTISTS: List<String> = listOf(
        "Tyler, The Creator",
        "Earth, Wind & Fire",
        "Crosby, Stills, Nash & Young",
        "Crosby, Stills & Nash",
        "Blood, Sweat & Tears",
        "Emerson, Lake & Palmer",
        "Peter, Paul and Mary",
        "Peter, Paul & Mary",
        "Now, Now",
        "Black Country, New Road",
        "Hello, Goodbye",
        "Me First and the Gimme Gimmes",
        "Lyle Lovett and His Large Band",
        "Sly & The Family Stone",
        "The Good, the Bad & the Queen",
        "A Boogie Wit da Hoodie",
    )

    private val EDITION_KEYWORDS = listOf(
        "deluxe",
        "remaster",
        "expanded",
        "anniversary",
        "special edition",
        "collector",
        "bonus",
        "complete",
        "super deluxe",
        "edition",
        "version",
        "explicit",
        "clean",
        "reissue",
        "legacy edition",
        "tour edition",
        "platinum",
        "digital",
        "standard",
        "intl",
        "international",
        "uk edition",
        "us edition",
        "japan",
        "mono",
        "stereo",
        "original motion picture",
        "soundtrack",
        "single",
        "ep",
    )

    private val EXPANDED_EDITION_KEYWORDS = listOf(
        "deluxe",
        "super deluxe",
        "expanded",
        "anniversary",
        "collector",
        "bonus",
        "complete",
        "legacy edition",
        "tour edition",
        "special edition",
        "platinum",
        "reissue",
        "extended",
        "ultimate",
        "archive",
        "box set",
        "taylor's version",
        "taylors version",
        "from the vault",
        "vault",
        "3am",
        "til dawn",
        "anthology",
        "director's cut",
        "directors cut",
    )

    private val TRAILING_BRACKET_REGEX = Regex("""\s*[\(\[（【]([^\(\)\[\]（）【】]+)[\)\]）】]\s*$""")
    private val TRAILING_DASH_SUFFIX_REGEX = Regex("""\s+[-–—]\s+([^-–—]+)$""")
    private val TRAILING_COLON_SUFFIX_REGEX = Regex("""\s*:\s+([^:]+)$""")
    private val COMBINING_DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val EXACT_WORD_KEYWORDS = setOf("ep", "single", "intl", "mono", "clean", "japan", "3am", "vault")
    private val EDITION_KEYWORD_REGEXES: List<Regex> = EDITION_KEYWORDS.map { kw ->
        val escaped = Regex.escape(kw)
        if (kw in EXACT_WORD_KEYWORDS) {
            Regex("""\b$escaped\b""", RegexOption.IGNORE_CASE)
        } else {
            Regex("""\b$escaped""", RegexOption.IGNORE_CASE)
        }
    }
    private val EXPANDED_EDITION_REGEXES: List<Regex> = EXPANDED_EDITION_KEYWORDS.map { kw ->
        val escaped = Regex.escape(kw)
        if (kw in EXACT_WORD_KEYWORDS) {
            Regex("""\b$escaped\b""", RegexOption.IGNORE_CASE)
        } else {
            Regex("""\b$escaped""", RegexOption.IGNORE_CASE)
        }
    }

    fun serializeArtistNames(names: List<String>): String? {
        val cleaned = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) null else cleaned.joinToString(ARTIST_DELIMITER)
    }

    fun deserializeArtistNames(serialized: String?): List<String> {
        if (serialized.isNullOrBlank()) return emptyList()
        return serialized.split(ARTIST_DELIMITER)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun extractCreditedArtists(track: NormalizedTrack): List<String> {
        if (track.artistNames.isNotEmpty()) {
            return track.artistNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        return splitLegacyArtistString(track.artists)
    }

    fun extractCreditedArtists(track: TrackEloEntity): List<String> {
        val structured = deserializeArtistNames(track.artistNamesSerialized)
        if (structured.isNotEmpty()) return structured
        return splitLegacyArtistString(track.artist)
    }

    /**
     * Comma-safe splitter for legacy comma-joined artist strings.
     * Temporarily masks known comma-containing artist names before splitting on ", ".
     */
    fun splitLegacyArtistString(rawArtists: String): List<String> {
        val trimmed = rawArtists.trim()
        if (trimmed.isEmpty()) return emptyList()

        var working = trimmed
        val placeholders = LinkedHashMap<String, String>()
        for ((idx, known) in KNOWN_COMMA_ARTISTS.withIndex()) {
            val regex = Regex(Regex.escape(known), RegexOption.IGNORE_CASE)
            if (regex.containsMatchIn(working)) {
                val token = "__COMMA_ARTIST_${idx}__"
                val matchedActual = regex.find(working)?.value ?: known
                placeholders[token] = matchedActual
                working = regex.replace(working, token)
            }
        }

        return working.split(",")
            .map { part ->
                var restored = part.trim()
                for ((token, actual) in placeholders) {
                    restored = restored.replace(token, actual)
                }
                restored.trim()
            }
            .filter { it.isNotEmpty() && !it.equals("Unknown Artist", ignoreCase = true) }
            .distinctBy { normalizeToken(it) }
    }

    /**
     * Strips trailing edition suffixes such as "(Deluxe Edition)", "(2011 Remaster)",
     * "[Expanded Edition]", "- Single", "- EP", etc., while keeping the core album title clean.
     */
    fun stripEditionSuffixes(rawTitle: String): String {
        var current = rawTitle.trim()
        if (current.isEmpty()) return ""

        var changed = true
        var guard = 0
        while (changed && guard < 6) {
            changed = false
            guard++

            val bracketMatch = TRAILING_BRACKET_REGEX.find(current)
            if (bracketMatch != null) {
                val inner = bracketMatch.groupValues[1].trim()
                if (looksLikeEditionTag(inner)) {
                    val stripped = current.removeRange(bracketMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        current = stripped
                        changed = true
                        continue
                    }
                }
            }

            val dashMatch = TRAILING_DASH_SUFFIX_REGEX.find(current)
            if (dashMatch != null) {
                val suffix = dashMatch.groupValues[1].trim()
                if (looksLikeEditionTag(suffix)) {
                    val stripped = current.removeRange(dashMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        current = stripped
                        changed = true
                        continue
                    }
                }
            }

            val colonMatch = TRAILING_COLON_SUFFIX_REGEX.find(current)
            if (colonMatch != null) {
                val suffix = colonMatch.groupValues[1].trim()
                if (looksLikeEditionTag(suffix, allowBareYear = false)) {
                    val stripped = current.removeRange(colonMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        current = stripped
                        changed = true
                    }
                }
            }
        }
        return MULTI_SPACE_REGEX.replace(current, " ").trim()
    }

    private fun looksLikeEditionTag(tag: String, allowBareYear: Boolean = true): Boolean {
        val lower = tag.lowercase(Locale.US).trim()
        if (lower.isEmpty()) return false
        if (allowBareYear && Regex("""^\d{4}(\s+remaster(ed)?)?$""").matches(lower)) return true
        return EDITION_KEYWORD_REGEXES.any { it.containsMatchIn(lower) }
    }

    private fun extractTrailingEditionTags(rawTitle: String?): List<String> {
        var current = rawTitle?.trim().orEmpty()
        if (current.isEmpty()) return emptyList()
        val tags = mutableListOf<String>()
        var changed = true
        var guard = 0
        while (changed && guard < 6) {
            changed = false
            guard++

            val bracketMatch = TRAILING_BRACKET_REGEX.find(current)
            if (bracketMatch != null) {
                val inner = bracketMatch.groupValues[1].trim()
                if (looksLikeEditionTag(inner)) {
                    val stripped = current.removeRange(bracketMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        tags.add(inner.lowercase(Locale.US))
                        current = stripped
                        changed = true
                        continue
                    }
                }
            }

            val dashMatch = TRAILING_DASH_SUFFIX_REGEX.find(current)
            if (dashMatch != null) {
                val suffix = dashMatch.groupValues[1].trim()
                if (looksLikeEditionTag(suffix)) {
                    val stripped = current.removeRange(dashMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        tags.add(suffix.lowercase(Locale.US))
                        current = stripped
                        changed = true
                        continue
                    }
                }
            }

            val colonMatch = TRAILING_COLON_SUFFIX_REGEX.find(current)
            if (colonMatch != null) {
                val suffix = colonMatch.groupValues[1].trim()
                if (looksLikeEditionTag(suffix, allowBareYear = false)) {
                    val stripped = current.removeRange(colonMatch.range).trim()
                    if (stripped.isNotEmpty()) {
                        tags.add(suffix.lowercase(Locale.US))
                        current = stripped
                        changed = true
                    }
                }
            }
        }
        return tags
    }

    /**
     * Returns true when the raw album title carries an expanded/deluxe edition tag (e.g.
     * "(Deluxe Edition)", ": 10th Anniversary Edition", "[Super Deluxe]"). Plain remasters or
     * explicit/clean releases return false because they preserve the standard LP track count.
     */
    fun isExpandedEditionTitle(rawAlbumTitle: String?): Boolean {
        val tags = extractTrailingEditionTags(rawAlbumTitle)
        if (tags.isEmpty()) return false
        return tags.any { tag ->
            EXPANDED_EDITION_REGEXES.any { it.containsMatchIn(tag) }
        }
    }

    /**
     * Returns true when the raw album title explicitly carries a trailing "- Single" / "(EP)" tag.
     */
    fun isSingleOrEpTitle(rawAlbumTitle: String?): Boolean {
        val tags = extractTrailingEditionTags(rawAlbumTitle)
        if (tags.isEmpty()) return false
        return tags.any { tag -> tag == "single" || tag == "ep" }
    }

    /**
     * Normalizes a track title for cross-edition deduplication (e.g., merging Standard and
     * Remastered/Deluxe copies of the same studio track while keeping Live/Demo/Acoustic distinct).
     */
    fun normalizeTrackTitleKey(rawTitle: String): String {
        val clean = stripEditionSuffixes(rawTitle)
        val norm = normalizeToken(clean.ifEmpty { rawTitle })
        return norm.ifEmpty { rawTitle.trim().lowercase(Locale.US) }
    }

    fun normalizeToken(raw: String): String {
        val strippedLatinMarks = COMBINING_DIACRITICS_REGEX.replace(
            Normalizer.normalize(raw.trim(), Normalizer.Form.NFKD),
            "",
        )
        val recomposed = Normalizer.normalize(strippedLatinMarks, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
        return NON_ALNUM_REGEX.replace(recomposed, " ").trim()
    }

    fun canonicalArtistKey(artistName: String): String {
        val norm = normalizeToken(artistName)
        return "artist:${norm.ifEmpty { "unknown" }}"
    }

    fun canonicalAlbumKey(albumArtist: String, rawAlbumTitle: String): String {
        val cleanTitle = stripEditionSuffixes(rawAlbumTitle)
        val normArtist = normalizeToken(albumArtist)
        val normTitle = normalizeToken(cleanTitle.ifEmpty { rawAlbumTitle })
        return "album:${normArtist.ifEmpty { "various" }}::${normTitle.ifEmpty { "untitled" }}"
    }

    /**
     * Effective album helpers prefer non-destructive `resolvedAlbum*` parent LP metadata
     * (populated when a saved single matches a full studio album) and fall back to Spotify's
     * saved album metadata.
     */
    fun effectiveAlbumId(track: TrackEloEntity): String? =
        track.resolvedAlbumId?.trim()?.takeIf { it.isNotEmpty() }
            ?: track.albumId?.trim()?.takeIf { it.isNotEmpty() }

    fun effectiveAlbumName(track: TrackEloEntity): String? =
        track.resolvedAlbumName?.trim()?.takeIf { it.isNotEmpty() }
            ?: track.albumName?.trim()?.takeIf { it.isNotEmpty() }

    fun effectiveAlbumTotalTracks(track: TrackEloEntity): Int? =
        track.resolvedAlbumTotalTracks?.takeIf { it > 0 }
            ?: track.albumTotalTracks?.takeIf { it > 0 }

    fun effectiveAlbumArtUrl(track: TrackEloEntity): String? =
        track.resolvedAlbumArtUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: track.albumArtUrl?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Resolves the album artist used for grouping tracks into merged albums:
     * prefers `resolvedAlbumArtist` (parent LP override), then explicit `albumArtist`, then falls
     * back to the first credited track artist.
     */
    fun resolveAlbumArtist(track: TrackEloEntity): String {
        val resolved = track.resolvedAlbumArtist?.trim()?.takeIf { it.isNotEmpty() }
        if (resolved != null) return resolved
        val explicit = track.albumArtist?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        return extractCreditedArtists(track).firstOrNull() ?: track.artist.trim()
    }

    fun resolveAlbumArtist(track: NormalizedTrack): String {
        val explicit = track.albumArtist.trim().takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        return extractCreditedArtists(track).firstOrNull() ?: track.artists.trim()
    }

    fun canonicalAlbumKeyForTrack(track: TrackEloEntity): String? {
        val albumName = effectiveAlbumName(track) ?: return null
        return canonicalAlbumKey(resolveAlbumArtist(track), albumName)
    }

    fun canonicalAlbumKeyForTrack(track: NormalizedTrack): String? {
        val albumName = track.albumName.trim().takeIf { it.isNotEmpty() } ?: return null
        return canonicalAlbumKey(resolveAlbumArtist(track), albumName)
    }
}
