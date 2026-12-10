package io.github.shuora.mybatissqlformatter.recording

/**
 * Independent, test-side placeholder guard for the recording pipeline.
 *
 * MyBatis `#{...}` / `${...}` slices must reach the recorded mapper byte-for-byte, but the platform
 * SQL formatter has no MyBatis grammar and may split or rewrite that syntax. This guard masks each
 * placeholder as an opaque SQL-identifier sentinel before the detached `.sql` document sees it and
 * restores the captured slice verbatim afterwards.
 *
 * The grammar and round-trip contract mirror the production guard (ADR-0015), but the implementation
 * lives in the test source on purpose: the recording pipeline is an independent truth source and
 * must not compute its answer from the production classes it validates.
 */
internal object RecordingPlaceholderMask {

    data class Masked(val masked: String, val placeholders: List<String>)

    private const val SENTINEL_PREFIX = "_MsfRecPh"
    private val SENTINEL = Regex("""_MsfRecPh(\d+)_""", RegexOption.IGNORE_CASE)

    /** Captures every `#{...}` / `${...}` placeholder in [sql], replacing it with a sentinel slot. */
    fun mask(sql: String): Masked {
        val placeholders = mutableListOf<String>()
        val builder = StringBuilder(sql.length)
        var i = 0
        val n = sql.length

        while (i < n) {
            val c = sql[i]
            if ((c == '#' || c == '$') && sql.getOrNull(i + 1) == '{') {
                val start = i
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    when (sql[i]) {
                        '{' -> depth++
                        '}' -> depth--
                    }
                    i++
                }
                val slot = placeholders.size
                placeholders += sql.substring(start, i)
                builder.append(SENTINEL_PREFIX).append(slot.toString().padStart(4, '0')).append('_')
            } else {
                builder.append(c)
                i++
            }
        }

        return Masked(builder.toString(), placeholders.toList())
    }

    /**
     * Restores captured placeholders at their sentinel slots. Returns `null` when the sentinel
     * inventory does not round-trip (missing, duplicated, renumbered, or restored inventory differs),
     * so the caller keeps the original segment instead of a half-restored one.
     */
    fun restore(maskedText: String, placeholders: List<String>): String? {
        if (placeholders.isEmpty()) return maskedText

        val matches = SENTINEL.findAll(maskedText).toList()
        if (matches.size != placeholders.size) return null

        val slots = matches.map { it.groupValues[1].toIntOrNull() ?: return null }
        if (slots.distinct().size != slots.size) return null
        if (slots.sorted() != placeholders.indices.toList()) return null

        val builder = StringBuilder(maskedText.length + placeholders.sumOf { it.length } - placeholders.size)
        var cursor = 0
        matches.forEachIndexed { matchIndex, match ->
            builder.append(maskedText, cursor, match.range.first)
            builder.append(placeholders[slots[matchIndex]])
            cursor = match.range.last + 1
        }
        builder.append(maskedText, cursor, maskedText.length)

        val restored = builder.toString()
        if (extract(restored) != placeholders) return null
        return restored
    }

    /** Raw `#{...}` / `${...}` slices in document order (brace-balanced scan), for round-trip proof. */
    fun extract(text: String): List<String> {
        val slices = mutableListOf<String>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if ((c == '#' || c == '$') && text.getOrNull(i + 1) == '{') {
                val start = i
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    when (text[i]) {
                        '{' -> depth++
                        '}' -> depth--
                    }
                    i++
                }
                slices += text.substring(start, i)
            } else {
                i++
            }
        }
        return slices
    }
}
