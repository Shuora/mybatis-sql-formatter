package io.github.shuora.mybatissqlformatter.test

import org.junit.Assert

/**
 * Test-only byte-conservation facility for MyBatis placeholders `#{...}` / `${...}`
 * (issue #20, "`#{}` / `${}` 原样保留"; reused by the idempotence ticket #28).
 *
 * Placeholders are extracted in document order as verbatim source slices with a brace-balanced
 * scan, mirroring the grammar used by `TokenAnchoredBackfill` and the SQL Layer `PlaceholderGuard`:
 * a placeholder starts at `#` or `$` followed by `{}` and ends at the matching `}`; nested braces
 * are counted, so a body like `#{id,jdbcType=BIGINT,mode=IN}` is captured as one opaque slice.
 *
 * The conservation claim is deliberately narrower than a SQL/XML token parse: the raw slice bytes
 * — internal whitespace, letter case, `jdbcType`, `javaType`, `mode` and every other parameter —
 * must survive character-for-character, and the leading marker (`#` vs `$`) must not change. Only
 * whitespace outside placeholders is free to change.
 */
object PlaceholderConservation {

    /** Which marker opened the placeholder: `#{...}` or `${...}`. */
    enum class Marker {
        HASH,
        DOLLAR,
        ;

        companion object {
            fun of(c: Char): Marker = if (c == '#') HASH else DOLLAR
        }
    }

    /** One captured placeholder: the protected [raw] slice (marker included) and its [marker]. */
    data class PlaceholderSlice(val marker: Marker, val raw: String)

    /** Placeholder slices of [text] in document order; an empty list when none occur. */
    fun extract(text: String): List<PlaceholderSlice> {
        val slices = mutableListOf<PlaceholderSlice>()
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
                slices += PlaceholderSlice(Marker.of(c), text.substring(start, i))
            } else {
                i++
            }
        }
        return slices
    }

    /** `true` when [text] carries any placeholder marker start (`#{` or `${`). */
    fun hasPlaceholderSyntax(text: String): Boolean {
        for (i in 0 until text.length - 1) {
            if ((text[i] == '#' || text[i] == '$') && text[i + 1] == '{') return true
        }
        return false
    }

    /**
     * Asserts the ordered placeholder inventory of [before] and [after] is identical: same count,
     * same marker and same raw bytes at every position; formatting must not add, remove, reorder,
     * retype or escape a placeholder. Fails with an index-level diff listing the first mismatches.
     */
    fun assertConserved(label: String, before: String, after: String) {
        val beforeSlices = extract(before)
        val afterSlices = extract(after)
        val problems = mutableListOf<String>()

        if (beforeSlices.size != afterSlices.size) {
            problems += "placeholder count differs: before=${beforeSlices.size}, after=${afterSlices.size} " +
                "(a placeholder was added or removed)"
        }

        for (index in 0 until minOf(beforeSlices.size, afterSlices.size)) {
            val b = beforeSlices[index]
            val a = afterSlices[index]
            if (b.marker != a.marker || b.raw != a.raw) {
                problems += "position $index: before=${describe(b)} after=${describe(a)}"
            }
        }

        if (containsEscapedMarker(after)) {
            problems += "after introduces a backslash-escaped placeholder marker (`\\#` or `\\$`); " +
                "formatting must not add escaping"
        }

        Assert.assertTrue(
            "[$label] placeholders are not conserved:\n" + problems.joinToString("\n"),
            problems.isEmpty(),
        )
    }

    private fun describe(slice: PlaceholderSlice): String =
        "${slice.marker} '${slice.raw}'"

    private fun containsEscapedMarker(text: String): Boolean {
        for (i in 0 until text.length - 2) {
            if (text[i] == '\\' && (text[i + 1] == '#' || text[i + 1] == '$') && text[i + 2] == '{') {
                return true
            }
        }
        return false
    }
}
