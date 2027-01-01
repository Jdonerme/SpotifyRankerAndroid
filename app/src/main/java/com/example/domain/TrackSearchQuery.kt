package com.example.domain

import com.example.data.db.TrackEloEntity
import java.util.Locale

/**
 * Structured search parser & matcher for the Song Leaderboard.
 *
 * - Plain text matches across title, artist(s), and album (`albumName` / `resolvedAlbumName`).
 *   Multi-word plain queries match if either the full phrase appears in a field or every word
 *   appears in at least one searchable field.
 * - Field tags restrict matching to a specific attribute:
 *   `album:` (`alb:`), `artist:` (`art:`), `title:` (`song:`, `track:`), `genre:` (`g:`),
 *   `writer:` (`songwriter:`, `composer:`, `lyricist:`), `producer:` (`prod:`),
 *   `credit:` (`credits:`), `year:` (`yr:`, `decade:`).
 * - Tag values support both quoted phrases (`writer:"Max Martin" genre:pop`) and
 *   phone-friendly unquoted multi-word values up to the next tag (`album:Channel Orange artist:Frank`).
 */
data class TrackSearchQuery(
    val freeTextTerms: List<String>,
    val tagFilters: List<TagFilter>,
) {
    enum class Field {
        ALBUM,
        ARTIST,
        TITLE,
        GENRE,
        YEAR,
        WRITER,
        PRODUCER,
        CREDIT,
    }

    data class TagFilter(
        val field: Field,
        val value: String,
    )

    val isEmpty: Boolean
        get() = freeTextTerms.isEmpty() && tagFilters.isEmpty()

    fun matches(track: TrackEloEntity): Boolean {
        if (isEmpty) return true

        val titleLower = track.title.lowercase(Locale.US)
        val artistLower = track.artist.lowercase(Locale.US)
        val extraArtistsLower = track.artistNamesSerialized?.lowercase(Locale.US)
        val albumArtistLower = track.albumArtist?.lowercase(Locale.US)
        val resolvedAlbumArtistLower = track.resolvedAlbumArtist?.lowercase(Locale.US)
        val albumLower = track.albumName?.lowercase(Locale.US)
        val resolvedAlbumLower = track.resolvedAlbumName?.lowercase(Locale.US)
        val genresLower = track.genresSerialized?.lowercase(Locale.US)
        val writersLower = track.songwritersSerialized?.lowercase(Locale.US)
        val producersLower = track.producersSerialized?.lowercase(Locale.US)

        for (filter in tagFilters) {
            val matched = when (filter.field) {
                Field.ALBUM ->
                    (albumLower != null && albumLower.contains(filter.value)) ||
                        (resolvedAlbumLower != null && resolvedAlbumLower.contains(filter.value))
                Field.ARTIST ->
                    artistLower.contains(filter.value) ||
                        (extraArtistsLower != null && extraArtistsLower.contains(filter.value)) ||
                        (albumArtistLower != null && albumArtistLower.contains(filter.value)) ||
                        (resolvedAlbumArtistLower != null && resolvedAlbumArtistLower.contains(filter.value))
                Field.TITLE ->
                    titleLower.contains(filter.value)
                Field.GENRE ->
                    genresLower != null && genresLower.contains(filter.value)
                Field.YEAR ->
                    matchesYear(track.releaseYear, filter.value)
                Field.WRITER ->
                    writersLower != null && writersLower.contains(filter.value)
                Field.PRODUCER ->
                    producersLower != null && producersLower.contains(filter.value)
                Field.CREDIT ->
                    (writersLower != null && writersLower.contains(filter.value)) ||
                        (producersLower != null && producersLower.contains(filter.value))
            }
            if (!matched) return false
        }

        if (freeTextTerms.isNotEmpty()) {
            fun anyDefaultFieldContains(needle: String): Boolean =
                titleLower.contains(needle) ||
                    artistLower.contains(needle) ||
                    (extraArtistsLower != null && extraArtistsLower.contains(needle)) ||
                    (albumLower != null && albumLower.contains(needle)) ||
                    (resolvedAlbumLower != null && resolvedAlbumLower.contains(needle)) ||
                    (albumArtistLower != null && albumArtistLower.contains(needle)) ||
                    (resolvedAlbumArtistLower != null && resolvedAlbumArtistLower.contains(needle)) ||
                    (writersLower != null && writersLower.contains(needle)) ||
                    (producersLower != null && producersLower.contains(needle))

            for (term in freeTextTerms) {
                if (anyDefaultFieldContains(term)) continue
                val words = term.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                if (words.size <= 1 || !words.all { anyDefaultFieldContains(it) }) {
                    return false
                }
            }
        }

        return true
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val TAG_PREFIXES: Map<String, Field> = mapOf(
            "album" to Field.ALBUM,
            "alb" to Field.ALBUM,
            "artist" to Field.ARTIST,
            "art" to Field.ARTIST,
            "title" to Field.TITLE,
            "song" to Field.TITLE,
            "track" to Field.TITLE,
            "genre" to Field.GENRE,
            "g" to Field.GENRE,
            "year" to Field.YEAR,
            "yr" to Field.YEAR,
            "decade" to Field.YEAR,
            "writer" to Field.WRITER,
            "songwriter" to Field.WRITER,
            "written" to Field.WRITER,
            "composer" to Field.WRITER,
            "lyricist" to Field.WRITER,
            "producer" to Field.PRODUCER,
            "prod" to Field.PRODUCER,
            "credit" to Field.CREDIT,
            "credits" to Field.CREDIT,
        )

        fun parse(rawQuery: String): TrackSearchQuery {
            val trimmed = rawQuery.trim()
            if (trimmed.isEmpty()) {
                return TrackSearchQuery(emptyList(), emptyList())
            }

            val freeTerms = mutableListOf<String>()
            val tagFilters = mutableListOf<TagFilter>()

            val len = trimmed.length
            var idx = 0
            val freeBuffer = StringBuilder()

            fun flushFreeBuffer() {
                val text = freeBuffer.toString().trim().lowercase(Locale.US)
                if (text.isNotEmpty()) {
                    freeTerms.add(text)
                }
                freeBuffer.clear()
            }

            while (idx < len) {
                while (idx < len && trimmed[idx].isWhitespace()) {
                    idx++
                }
                if (idx >= len) break

                // Check if current position starts with a recognized `tag:` prefix
                val tagMatch = matchTagPrefixAt(trimmed, idx)
                if (tagMatch != null) {
                    flushFreeBuffer()
                    val (field, valueStart) = tagMatch
                    idx = valueStart

                    if (idx < len && trimmed[idx] == '"') {
                        // Quoted tag value: album:"Channel Orange"
                        idx++ // skip opening quote
                        val quoteEnd = trimmed.indexOf('"', startIndex = idx)
                        val rawVal = if (quoteEnd >= 0) {
                            val v = trimmed.substring(idx, quoteEnd)
                            idx = quoteEnd + 1
                            v
                        } else {
                            val v = trimmed.substring(idx)
                            idx = len
                            v
                        }
                        val cleanVal = rawVal.trim().lowercase(Locale.US)
                        if (cleanVal.isNotEmpty()) {
                            tagFilters.add(TagFilter(field, cleanVal))
                        }
                    } else {
                        // Unquoted tag value: consume until the next recognized `tag:` token or end
                        val valueBuilder = StringBuilder()
                        while (idx < len) {
                            if (trimmed[idx].isWhitespace()) {
                                var nextWordStart = idx
                                while (nextWordStart < len && trimmed[nextWordStart].isWhitespace()) {
                                    nextWordStart++
                                }
                                if (nextWordStart >= len || matchTagPrefixAt(trimmed, nextWordStart) != null) {
                                    idx = nextWordStart
                                    break
                                }
                                valueBuilder.append(' ')
                                idx = nextWordStart
                            } else {
                                valueBuilder.append(trimmed[idx])
                                idx++
                            }
                        }
                        val cleanVal = valueBuilder.toString().trim().lowercase(Locale.US)
                        if (cleanVal.isNotEmpty()) {
                            tagFilters.add(TagFilter(field, cleanVal))
                        }
                    }
                } else {
                    // Plain word or quoted phrase in free text
                    if (trimmed[idx] == '"') {
                        idx++
                        val quoteEnd = trimmed.indexOf('"', startIndex = idx)
                        val rawPhrase = if (quoteEnd >= 0) {
                            val p = trimmed.substring(idx, quoteEnd)
                            idx = quoteEnd + 1
                            p
                        } else {
                            val p = trimmed.substring(idx)
                            idx = len
                            p
                        }
                        flushFreeBuffer()
                        val cleanPhrase = rawPhrase.trim().lowercase(Locale.US)
                        if (cleanPhrase.isNotEmpty()) {
                            freeTerms.add(cleanPhrase)
                        }
                    } else {
                        val wordStart = idx
                        while (idx < len && !trimmed[idx].isWhitespace()) {
                            idx++
                        }
                        if (freeBuffer.isNotEmpty()) freeBuffer.append(' ')
                        freeBuffer.append(trimmed, wordStart, idx)
                    }
                }
            }

            flushFreeBuffer()
            return TrackSearchQuery(
                freeTextTerms = freeTerms,
                tagFilters = tagFilters,
            )
        }

        private fun matchTagPrefixAt(text: String, startIndex: Int): Pair<Field, Int>? {
            val colonIdx = text.indexOf(':', startIndex = startIndex)
            if (colonIdx <= startIndex) return null
            // Ensure no whitespace between startIndex and colon
            for (i in startIndex until colonIdx) {
                if (text[i].isWhitespace()) return null
            }
            val key = text.substring(startIndex, colonIdx).lowercase(Locale.US)
            val field = TAG_PREFIXES[key] ?: return null
            return field to (colonIdx + 1)
        }

        internal fun matchesYear(releaseYear: Int?, queryValue: String): Boolean {
            val year = releaseYear ?: return false
            val q = queryValue.trim().lowercase(Locale.US)
            if (q.isEmpty()) return true

            // Decade syntax: "1990s" or "90s" or "2000s"
            if (q.endsWith("s")) {
                val base = q.dropLast(1).toIntOrNull()
                if (base != null) {
                    val decadeStart = when {
                        base in 1900..2100 && base % 10 == 0 -> base
                        base in 0..99 && base % 10 == 0 -> if (base >= 30) 1900 + base else 2000 + base
                        else -> null
                    }
                    if (decadeStart != null) {
                        return year in decadeStart..(decadeStart + 9)
                    }
                }
            }

            return year.toString().startsWith(q)
        }
    }
}
