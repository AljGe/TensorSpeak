package com.github.aljge.tensorspeak

/**
 * Kotlin port of `split_text` and `boundary_pause_seconds` from
 * [frontend.py](../../../../../../../src/inflect_sandbox/frontend.py).
 *
 * Splitting is sentence-first, then on internal punctuation, then on whitespace. Cuts avoid
 * the interior of `"…"`, `«…»`, and `()[]{}` (including private-use brackets left by
 * [TextNormalizer.normalizeForChunking]). Oversized spans may still break on interior
 * commas/spaces rather than mid-word.
 */
internal object TextChunker {

    /** Longest subsequent chunk handed to the graphs, in characters. `split_text(limit=280)`. */
    const val LIMIT = 280

    /**
     * Cap on the first synthesis chunk. Decode cost scales with utterance length, and the
     * first chunk gates TTFA, so it stays shorter than [LIMIT]. Later chunks keep the larger
     * limit because playback slack is already ample once audio has started.
     */
    const val FIRST_CHUNK_LIMIT = 96

    /** Pause inserted after a chunk, keyed by its final punctuation mark (seconds). */
    private val BOUNDARY_PAUSES = mapOf(
        '?' to 0.20f,
        '!' to 0.18f,
        '.' to 0.15f,
        ';' to 0.12f,
        ':' to 0.10f,
        ',' to 0.07f,
    )

    private const val DEFAULT_PAUSE = 0.06f
    private const val PROTECTED_DOT = '\uF000'

    private val BRACKET_OPEN = charArrayOf('(', '[', '{', '\uF001', '\uF003', '\uF005')
    private val BRACKET_CLOSE = charArrayOf(')', ']', '}', '\uF002', '\uF004', '\uF006')
    private val CLOSER_CHARS = charArrayOf(')', ']', '}', '"', '»', '\uF002', '\uF004', '\uF006')

    private val PROTECTED_SENTENCE = mapOf(
        '.' to '\uF020',
        '!' to '\uF021',
        '?' to '\uF022',
        ';' to '\uF023',
        ':' to '\uF024',
    )
    private val RESTORE_SENTENCE = PROTECTED_SENTENCE.entries.associate { (k, v) -> v to k }

    /** Python's `\s`, spelled out; see [TextNormalizer]. */
    private const val WS = "[ \\t\\n\\u000B\\u000C\\r\\u001C-\\u001F\\u0085\\u00A0\\u1680" +
        "\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]"

    private val WHITESPACE_RUN = Regex("$WS+")

    /** `(?<=[.!?;:])\s+` - split after sentence-ending punctuation. */
    private val SENTENCE_SPLIT = Regex("(?<=[.!?;:])$WS+")
    private val ABBREVIATION_DOT = Regex(
        "\\b(?:dr|mr|mrs|ms|prof|st|vs|etc|e\\.g|i\\.e)\\.",
        RegexOption.IGNORE_CASE,
    )
    private val INITIALISM_DOT = Regex("\\b(?:[A-Za-z]\\.){2,}")

    /**
     * `" ".join(text.split())` - collapse every whitespace run to a single space and trim.
     */
    fun collapseWhitespace(text: String): String =
        WHITESPACE_RUN.replace(text, " ").trim()

    /**
     * Split into synthesis chunks: sentence-first, then on punctuation, then whitespace.
     *
     * The first emitted chunk uses [firstChunkLimit]; later chunks use [limit].
     */
    fun split(
        text: String,
        limit: Int = LIMIT,
        firstChunkLimit: Int = FIRST_CHUNK_LIMIT,
    ): List<String> {
        val normalized = collapseWhitespace(text)
        if (normalized.isEmpty()) return emptyList()

        var protected = protectSentenceDots(normalized)
        protected = protectSpanTerminators(protected)
        val sentences = SENTENCE_SPLIT.split(protected)
            .map { restoreSpanTerminators(restoreSentenceDots(it)) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val chunks = mutableListOf<String>()
        for (sentence in sentences.ifEmpty { listOf(normalized) }) {
            var remaining = sentence
            while (remaining.isNotEmpty()) {
                val currentLimit = if (chunks.isEmpty()) firstChunkLimit else limit
                if (remaining.length <= currentLimit) {
                    chunks.add(remaining)
                    break
                }
                var splitAt = findSplitAt(remaining, currentLimit)
                if (splitAt < currentLimit / 2) {
                    splitAt = minOf(currentLimit, remaining.length)
                }
                chunks.add(remaining.substring(0, splitAt).trim())
                remaining = remaining.substring(splitAt).trim()
            }
        }
        return chunks
    }

    private fun nobreakIntervals(text: String): List<IntRange> {
        val intervals = mutableListOf<IntRange>()

        fun pairs(open: Char, close: Char) {
            var depth = 0
            var start = -1
            for (index in text.indices) {
                when (text[index]) {
                    open -> {
                        if (depth == 0) start = index
                        depth++
                    }
                    close -> if (depth > 0) {
                        depth--
                        if (depth == 0 && start >= 0) {
                            intervals.add(start until (index + 1))
                            start = -1
                        }
                    }
                }
            }
        }

        for (i in BRACKET_OPEN.indices) pairs(BRACKET_OPEN[i], BRACKET_CLOSE[i])

        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '"' -> {
                    val close = text.indexOf('"', i + 1)
                    if (close < 0) break
                    intervals.add(i until (close + 1))
                    i = close + 1
                }
                '«' -> {
                    val close = text.indexOf('»', i + 1)
                    if (close < 0) break
                    intervals.add(i until (close + 1))
                    i = close + 1
                }
                else -> i++
            }
        }
        return intervals
    }

    private fun insideNobreak(index: Int, intervals: List<IntRange>): Boolean =
        // Match Python `start < index < end` with end exclusive after the closer.
        intervals.any { index > it.first && index <= it.last }

    private fun findSplitAt(remaining: String, currentLimit: Int): Int {
        val windowEnd = minOf(remaining.length, currentLimit + 1)
        val search = remaining.substring(0, windowEnd)
        val intervals = nobreakIntervals(remaining)
        val half = currentLimit / 2

        fun lastMark(marks: CharArray, allowInterior: Boolean): Int {
            var best = -1
            for (mark in marks) {
                var pos = search.lastIndexOf(mark)
                while (pos >= half) {
                    val cut = if (mark == ' ') pos else pos + 1
                    val interior = insideNobreak(cut, intervals) ||
                        (mark != ' ' && insideNobreak(pos, intervals))
                    if (allowInterior || !interior) {
                        best = maxOf(best, if (mark == ' ') pos else cut)
                        break
                    }
                    pos = search.lastIndexOf(mark, pos - 1)
                }
            }
            return best
        }

        val bestPunct = lastMark(charArrayOf(',', ';', ':'), allowInterior = false)
        if (bestPunct >= half) return bestPunct

        var bestClose = -1
        for (index in half until minOf(search.length, currentLimit + 1)) {
            if (search[index] in CLOSER_CHARS && !insideNobreak(index + 1, intervals)) {
                bestClose = index
            }
        }
        if (bestClose >= half) return bestClose + 1

        val space = lastMark(charArrayOf(' '), allowInterior = false)
        if (space >= half) return space

        val interiorPunct = lastMark(charArrayOf(',', ';', ':'), allowInterior = true)
        if (interiorPunct >= half) return interiorPunct
        val interiorSpace = lastMark(charArrayOf(' '), allowInterior = true)
        if (interiorSpace >= half) return interiorSpace

        for (index in minOf(currentLimit, remaining.length) downTo half) {
            if (!insideNobreak(index, intervals)) return index
        }
        return minOf(currentLimit, remaining.length)
    }

    private fun protectSentenceDots(text: String): String {
        var protected = ABBREVIATION_DOT.replace(text) { match ->
            match.value.replace('.', PROTECTED_DOT)
        }
        protected = INITIALISM_DOT.replace(protected) { match ->
            match.value.replace('.', PROTECTED_DOT)
        }
        return protected
    }

    private fun restoreSentenceDots(text: String): String =
        text.replace(PROTECTED_DOT, '.')

    private fun protectSpanTerminators(text: String): String {
        val intervals = nobreakIntervals(text)
        if (intervals.isEmpty()) return text
        val chars = text.toCharArray()
        for (interval in intervals) {
            for (index in (interval.first + 1) until interval.last) {
                val replacement = PROTECTED_SENTENCE[chars[index]]
                if (replacement != null) chars[index] = replacement
            }
        }
        return String(chars)
    }

    private fun restoreSpanTerminators(text: String): String {
        var result = text
        for ((mark, original) in RESTORE_SENTENCE) {
            result = result.replace(mark, original)
        }
        return result
    }

    /** Seconds of silence to insert after [chunk], from the mark it ends with. */
    fun boundaryPauseSeconds(chunk: String): Float {
        val ending = chunk.trimEnd().lastOrNull() ?: return DEFAULT_PAUSE
        return BOUNDARY_PAUSES[ending] ?: DEFAULT_PAUSE
    }
}
