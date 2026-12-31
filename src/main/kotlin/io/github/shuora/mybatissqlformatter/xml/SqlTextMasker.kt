package io.github.shuora.mybatissqlformatter.xml

/**
 * WholeFile SQL-island text masker for issue #53 (spec #49 §7, "Whole-file SQL 文本遮罩（B）";
 * recorded alongside the Formatting Scope and entity decisions in ADR-0024 by ticket #54).
 *
 * **Why a mask.** The platform XML formatter parses and reformats the WholeFile body, and its cost
 * on a dense Mapper is dominated by the long SQL text leaves (spec #49 §Problem Statement: the
 * 988-line Oracle Mapper spent 2.1–3.3 s in the XML Layer). Before the XML host sees the body, each
 * eligible multi-line SQL island's *interior* is replaced by a short opaque sentinel; after the
 * host laid out the tags, the captured interiors are restored verbatim. Tags, attributes, comments,
 * CDATA sections, `#{...}` / `${...}` placeholders and entity references outside an island interior
 * are never touched. Single-line islands (inline or own-line) are deliberately left verbatim (see the
 * narrowing note on [walkBody]); this is the spec #49 §7 sanctioned scope reduction, recorded for
 * ADR-0024 / ticket #54 after the gate showed a sentinel cannot reproduce the host's leaf-width
 * margin wrap or its incidental text-leaf whitespace collapse.
 *
 * **Boundary whitespace is preserved.** Only the island interior is masked. The island's leading and
 * trailing boundary whitespace stays in place, so the same gap decides inline vs. own-line layout
 * before and after masking; the mask must not move an island onto another line (spec #49 §7
 * "保留岛边界前后的空白（决定 inline 还是 own-line）").
 *
 * **Island localization mirrors the SQL Layer** (`PureSqlStatementFormatter`): inside every Statement
 * Element (`<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>`) each non-blank plain text node
 * is one SQL island; child element boundaries, XML comments and CDATA sections are boundaries and are
 * recursed as XML structure. Plain text outside Statement Elements (e.g. a `resultMap` body) is not
 * an island and stays verbatim.
 *
 * **Collision safety.** The sentinel shape `_MsfSql0000_` … is deliberately disjoint from the
 * [io.github.shuora.mybatissqlformatter.sql.PlaceholderGuard] placeholder sentinel `_MsfPh0000_` …
 * and from any identifier a real SQL island could carry. If the source already contains either
 * sentinel shape, [mask] returns `null` and the caller skips masking: the unmasked WholeFile path is
 * unchanged, rather than risking a sentinel collision in the anchored backfill.
 *
 * **Restore contract.** [restore] returns `null` when the sentinel inventory does not round-trip
 * (missing, duplicated or renumbered slot, or a sentinel left after substitution). The XML Layer then
 * lets the token-anchored backfill fail safe against the original fragment; there is no half-restored
 * write. This object holds no Project, PSI, `CodeStyleSettings` or platform formatter; inputs and
 * outputs are plain strings.
 *
 * [signature] is the layout-neutrality projection used by the issue #53 neutrality test: every island
 * interior is replaced by one fixed marker while boundary whitespace, tag sequence, attribute line
 * breaks and inter-tag blank lines are kept verbatim. Comparing two signatures ignores SQL text by
 * construction (spec #49 Testing Decisions, "Masker seam").
 */
internal object SqlTextMasker {

    /** Boundary whitespace preserved around one masked island, in document order. */
    data class IslandBoundary(val leading: String, val trailing: String)

    /** Result of [mask]: the masked body, captured island interiors and their preserved boundaries. */
    data class MaskedDocument(
        val masked: String,
        val islands: List<String>,
        val boundaries: List<IslandBoundary> = emptyList(),
    )

    private const val SENTINEL_PREFIX = "_MsfSql"
    private const val SENTINEL_SUFFIX = "_"

    /** Matches a substituted island sentinel; group 1 is the zero-based island slot. */
    private val SENTINEL = Regex("""_msfsql(\d+)_""", RegexOption.IGNORE_CASE)

    /** PlaceholderGuard sentinel shape; an island interior could theoretically carry one, so refuse masking. */
    private val PLACEHOLDER_SENTINEL = Regex("""_msfph\d+_""", RegexOption.IGNORE_CASE)

    /** Fixed interior marker for [signature]; never enters the XML host or the backfill. */
    private const val ISLAND_MARKER = "«SQL_ISLAND»"

    /**
     * Replaces every eligible island interior in [text] with a slot sentinel.
     *
     * @param minIslandLength islands whose trimmed interior is shorter than this are kept verbatim.
     *   Spec #49 §7 allows narrowing the mask to long islands when full masking were not layout
     *   neutral; `0` masks every non-blank island.
     * @return the [MaskedDocument], or `null` when the source already carries a sentinel shape or the
     *   structural carve cannot balance an element; the caller then skips masking entirely.
     */
    fun mask(text: String, minIslandLength: Int = 0): MaskedDocument? {
        if (SENTINEL.containsMatchIn(text) || PLACEHOLDER_SENTINEL.containsMatchIn(text)) return null
        val islands = mutableListOf<String>()
        val boundaries = mutableListOf<IslandBoundary>()
        var slot = 0
        val masked = transform(text, minIslandLength, requireMultiLine = true) { leading, interior, trailing ->
            val mySlot = slot++
            islands += interior
            boundaries += IslandBoundary(leading, trailing)
            leading + sentinel(mySlot) + trailing
        } ?: return null
        return MaskedDocument(masked, islands.toList(), boundaries.toList())
    }

    /**
     * Restores captured [islands] into [maskedText] at their sentinel slots, in slot order.
     *
     * @return the text with original island interiors substituted back, or `null` when the sentinel
     *   inventory does not round-trip; the caller keeps the original fragment in that case.
     */
    fun restore(maskedText: String, islands: List<String>): String? {
        if (islands.isEmpty()) return maskedText
        val matches = SENTINEL.findAll(maskedText).toList()
        if (matches.size != islands.size) return null
        val slots = matches.map { it.groupValues[1].toIntOrNull() ?: return null }
        if (slots.distinct().size != slots.size) return null
        if (slots.sorted() != islands.indices.toList()) return null

        var islandsLength = 0
        for (island in islands) islandsLength += island.length
        val builder = StringBuilder(maskedText.length + islandsLength - islands.size)
        var cursor = 0
        for (matchIndex in matches.indices) {
            val match = matches[matchIndex]
            builder.append(maskedText, cursor, match.range.first)
            builder.append(islands[slots[matchIndex]])
            cursor = match.range.last + 1
        }
        builder.append(maskedText, cursor, maskedText.length)
        val restored = builder.toString()
        if (SENTINEL.containsMatchIn(restored)) return null
        return restored
    }

    /**
     * Layout-neutrality projection: island interiors become [ISLAND_MARKER], everything else —
     * boundary whitespace, tags, attributes, comments, CDATA, placeholders, entities and blank
     * inter-tag lines — stays verbatim.
     *
     * @return the projection, or `null` when the structural carve cannot balance an element.
     *   Callers must treat `null` as an explicit gate failure: silently falling back to the
     *   original text would compare original against original and hide a carve failure as a green
     *   neutrality result.
     */
    fun signature(text: String): String? =
        transform(text, 0, requireMultiLine = false) { leading, _, trailing ->
            leading + ISLAND_MARKER + trailing
        }

    private fun sentinel(slot: Int): String =
        SENTINEL_PREFIX + slot.toString().padStart(SENTINEL_WIDTH, '0') + SENTINEL_SUFFIX

    // --- Structural carve (mirrors PureSqlStatementFormatter) ------------------------------

    private fun transform(
        text: String,
        minIslandLength: Int,
        requireMultiLine: Boolean,
        replacer: (leading: String, interior: String, trailing: String) -> String?,
    ): String? {
        val builder = StringBuilder(text.length)
        var cursor = 0
        while (cursor < text.length) {
            val open = XmlTagScan.findStatementOpen(text, cursor) ?: break
            if (open.selfClosing) {
                cursor = open.endExclusive
                continue
            }
            val tag = open.name.lowercase()
            val close = matchClose(text, tag, open.endExclusive) ?: return null
            builder.append(text, cursor, open.start)
            builder.append(text, open.start, open.endExclusive)
            val body = text.substring(open.endExclusive, close.first)
            builder.append(walkBody(body, minIslandLength, requireMultiLine, replacer) ?: return null)
            builder.append(text, close.first, close.second + 1)
            cursor = close.second + 1
        }
        builder.append(text, cursor, text.length)
        return builder.toString()
    }

    private fun walkBody(
        body: String,
        minIslandLength: Int,
        requireMultiLine: Boolean,
        replacer: (leading: String, interior: String, trailing: String) -> String?,
    ): String? {
        val builder = StringBuilder()
        var i = 0
        while (i < body.length) {
            when {
                body.startsWith("<!--", i) -> {
                    val end = body.indexOf("-->", i)
                    if (end < 0) return null
                    builder.append(body, i, end + 3)
                    i = end + 3
                }

                body.startsWith("<![CDATA[", i) -> {
                    val end = body.indexOf("]]>", i)
                    if (end < 0) return null
                    builder.append(body, i, end + 3)
                    i = end + 3
                }

                body.startsWith("</", i) -> {
                    val gt = body.indexOf('>', i)
                    if (gt < 0) return null
                    builder.append(body, i, gt + 1)
                    i = gt + 1
                }

                body.startsWith("<", i) -> {
                    // Issue #57: quote-aware — `test="…length > 0"` must not end the tag at the `>`.
                    val tag = XmlTagScan.openTagAt(body, i) ?: return null
                    if (tag.selfClosing) {
                        builder.append(body, i, tag.endExclusive)
                        i = tag.endExclusive
                        continue
                    }
                    val close = matchClose(body, tag.name, tag.endExclusive) ?: return null
                    val children = walkBody(
                        body.substring(tag.endExclusive, close.first),
                        minIslandLength,
                        requireMultiLine,
                        replacer,
                    ) ?: return null
                    builder.append(body, i, tag.endExclusive)
                    builder.append(children)
                    builder.append(body, close.first, close.second + 1)
                    i = close.second + 1
                }

                else -> {
                    val lt = body.indexOf('<', i)
                    val end = if (lt < 0) body.length else lt
                    val slice = body.substring(i, end)
                    if (slice.isBlank()) {
                        builder.append(slice)
                    } else {
                        val leadLength = slice.takeWhile { it.isWhitespace() }.length
                        val trailLength = slice.length - slice.trimEnd().length
                        val interior = slice.substring(leadLength, slice.length - trailLength)
                        // Narrowing rule (spec #49 §7, recorded for ADR-0024 / ticket #54): only an
                        // island whose interior already spans a line break (a true multi-line island)
                        // is masked. Single-line islands — whether inline or own-line — stay
                        // verbatim. Two host-driven decisions cannot be reproduced by a short
                        // sentinel: the host's leaf-width margin wrap, and the incidental whitespace
                        // collapse it applies to a text leaf. When the SQL engine considers a
                        // single-line island already canonical it leaves the island text untouched,
                        // and rebuilding from the masked target slice would otherwise keep the
                        // original multi-space spacing instead of the host-collapsed spacing an
                        // unmasked WholeFile run produces. Keeping single-line leaves byte-identical
                        // reproduces both decisions exactly (issue #53 acceptance 2, layout
                        // neutrality).
                        val eligible = interior.length >= minIslandLength &&
                            (!requireMultiLine || interior.contains('\n'))
                        if (!eligible) {
                            builder.append(slice)
                        } else {
                            val leading = slice.substring(0, leadLength)
                            val trailing = slice.substring(slice.length - trailLength)
                            builder.append(replacer(leading, interior, trailing) ?: return null)
                        }
                    }
                    i = end
                }
            }
        }
        return builder.toString()
    }

    /** Depth-aware close match, same policy as `PureSqlStatementFormatter.matchClose`. */
    private fun matchClose(text: String, tagName: String, from: Int): Pair<Int, Int>? {
        var depth = 1
        var cursor = from
        val closeRegex = closeTagRegex(tagName)
        while (cursor < text.length) {
            val close = closeRegex.find(text, cursor) ?: return null
            // Issue #57: the nested open of the same name is recognised with the quote rule too.
            val openEnd = XmlTagScan.nextOpenEnd(text, tagName, cursor)
            if (openEnd == null || close.range.first < openEnd) {
                depth--
                if (depth == 0) return close.range.first to close.range.last
                cursor = close.range.last + 1
            } else {
                depth++
                cursor = openEnd
            }
        }
        return null
    }

    private val CLOSE_TAG_REGEXES = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    private fun closeTagRegex(name: String): Regex =
        CLOSE_TAG_REGEXES.computeIfAbsent(name.lowercase()) {
            Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)
        }

    private const val SENTINEL_WIDTH = 4
}