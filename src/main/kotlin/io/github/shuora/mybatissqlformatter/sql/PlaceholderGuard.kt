package io.github.shuora.mybatissqlformatter.sql

/**
 * Opaque-sentinel guard for MyBatis `#{...}` / `${...}` placeholders inside the SQL Layer
 * (issue #20, "`#{}` / `${}` 原样保留"; ADR-0015 `docs/adr/0015-placeholder-preservation.md`).
 *
 * **Why a guard.** The platform SQL formatter receives a detached `.sql` document and has no
 * MyBatis grammar; it may split, relayout or rewrite the `#`/`$` placeholder syntax when it parses
 * the island as broken SQL. The token-anchored backfill (`TokenAnchoredBackfill`) already fails
 * safe on any protected-span rewrite, but a failure keeps the *whole* original island — so external
 * SQL whitespace is not laid out either. This guard removes placeholders from the island the
 * engine ever sees, and restores the captured original slices verbatim once formatting is done.
 *
 * **Contract (IDE-free, plain strings, no Project / PSI / platform formatter):**
 *  * [mask] captures every `#{...}` / `${...}` placeholder in document order and replaces each with
 *    a stable opaque SQL-identifier sentinel (`_MsfPh0000_`, `_MsfPh0001_`, ...). The engine
 *    therefore anchors on ordinary identifier tokens; it never observes MyBatis placeholder
 *    syntax, internal whitespace, `jdbcType` / `javaType` / `mode` parameters or `#`/`$` typing.
 *  * [restore] substitutes the captured original slices back at the sentinel positions, in slot
 *    order. It returns `null` when the sentinel inventory does not round-trip — missing, duplicated
 *    or renumbered sentinel, or a restored placeholder inventory that differs from the captured
 *    one. The SQL Layer then keeps the original island unchanged; there is no partial restore.
 *
 * Losslessness is verified twice: the sentinel slot set must match the captured placeholder count,
 * and the placeholder inventory extracted from the restored text must equal the captured list
 * byte-for-byte. The guard never escapes or re-encodes a placeholder: restored bytes are the raw
 * source slices, unchanged.
 */
public object PlaceholderGuard {

    /**
     * Result of [mask]: the [masked] island offered to the SQL engine, the captured [placeholders]
     * in source order, and the [sentinels] substituted at those same positions (parallel lists).
     */
    public data class MaskedIsland(
        public val masked: String,
        public val placeholders: List<String>,
        public val sentinels: List<String>,
    ) {
        /** `true` when the island carried at least one placeholder. */
        public val hasPlaceholders: Boolean
            get() = placeholders.isNotEmpty()
    }

    private const val SENTINEL_PREFIX = "_MsfPh"

    /** Matches a substituted sentinel; the group is the zero-based placeholder slot. */
    private val SENTINEL = Regex("""_msfph(\d+)_""", RegexOption.IGNORE_CASE)

    /**
     * Captures every placeholder in [sql], replacing each with an opaque sentinel identifier.
     * Placeholder slices are captured with the same brace-balanced scan as the backfill tokenizer.
     */
    public fun mask(sql: String): MaskedIsland {
        val placeholders = mutableListOf<String>()
        val sentinels = mutableListOf<String>()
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
                sentinels += sentinel(slot)
                builder.append(sentinels[slot])
            } else {
                builder.append(c)
                i++
            }
        }

        return MaskedIsland(builder.toString(), placeholders.toList(), sentinels.toList())
    }

    /**
     * Restores captured [placeholders] into [maskedText] at their sentinel positions.
     *
     * @return the island with original placeholder slices substituted back, or `null` when the
     *   sentinel inventory does not round-trip or the restored placeholder inventory differs from
     *   the captured one; the caller keeps the original island in that case.
     */
    public fun restore(maskedText: String, placeholders: List<String>): String? {
        if (placeholders.isEmpty()) return maskedText

        val matches = SENTINEL.findAll(maskedText).toList()
        if (matches.size != placeholders.size) return null

        val slots = matches.map { it.groupValues[1].toIntOrNull() ?: return null }
        if (slots.distinct().size != slots.size) return null
        if (slots.sorted() != placeholders.indices.toList()) return null

        var placeholdersLength = 0
        for (placeholder in placeholders) placeholdersLength += placeholder.length
        val builder = StringBuilder(
            maskedText.length + placeholdersLength - placeholders.size,
        )
        var cursor = 0
        for (matchIndex in matches.indices) {
            val match = matches[matchIndex]
            builder.append(maskedText, cursor, match.range.first)
            builder.append(placeholders[slots[matchIndex]])
            cursor = match.range.last + 1
        }
        builder.append(maskedText, cursor, maskedText.length)

        val restored = builder.toString()
        if (extractRaw(restored) != placeholders) return null
        return restored
    }

    /** Raw placeholder slices in document order (brace-balanced scan), used for round-trip proof. */
    internal fun extractRaw(text: String): List<String> {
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

    private fun sentinel(slot: Int): String =
        SENTINEL_PREFIX + slot.toString().padStart(4, '0') + "_"
}
