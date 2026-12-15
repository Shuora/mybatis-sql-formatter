package io.github.shuora.mybatissqlformatter.sql

/**
 * Statement-level layout normaliser for the FROM / JOIN region (issue #58, ADR-0025 §7).
 *
 * The platform SQL formatter lays a statement out only while it can parse it. On a real mapper with
 * tag-supplied punctuation it formats the head, then — from the first construct it cannot parse —
 * keeps the rest with whatever indentation the text happened to carry. Measured on
 * `selectOrdQueryDao` (`docs/research/issue-58-statement-layout.md` §2): the six `left join`s of one
 * statement came back at 23 / 23 / 23 / 14 / 18 / 18, its top-level `on`s at 34 / 33 / 33 / 14, and
 * `max (` kept its space. Sentinel and punctuation work only moves that recovery point, so the
 * *columns* are decided here instead.
 *
 * This object changes **whitespace only** — never a token. It flattens the statement's island texts
 * into one line stream (islands are contiguous pieces of the same statement, so the paren depth
 * carries across them), re-derives the leading run of every line at or after the statement's first
 * `from`, and regroups the lines per island.
 *
 * Only a statement that has a join is normalised at all; a single-table statement keeps the engine's
 * layout (see [normalize] for why). Within a statement that has one:
 *
 *  * a `from` line sits on the body column of its paren level: `base + 1 unit` at the statement's
 *    own level, one unit below the opening line at every nested level;
 *  * a join keyword line (`join` / `left` / `right` / `inner` / `outer` / `cross` / `full`) sits on
 *    the same column as the `from` of its level, so all joins of one select line up;
 *  * an `on` line sits one unit right of that join column; an inline `on` clause of a join line is
 *    split onto its own line first, so every top-level `on` really is one column;
 *  * a line that closes a paren returns to the opener's column;
 *  * a join line that crosses [margin] is folded — after the `(` of a `(select …` derived table;
 *  * a function name loses the gap before its `(` (`max (` → `max(`), outside string literals.
 *
 * Two kinds of line are deliberately left as the engine produced them: everything before the first
 * `from` (the select list owns its layout) and a predicate island's head line (`and …` / `or …`,
 * whose indentation belongs to the enclosing `<where>` / `<if>` tag, ADR-0023 §3).
 *
 * Every rule is a pure function of the line's text, the open-paren frames and the previous line's
 * column, so `f(f(x)) == f(x)` holds by construction.
 */
internal object StatementLayoutNormalizer {

    private val JOIN_START = Regex("""^(join|left|right|inner|outer|cross|full)\b""", RegexOption.IGNORE_CASE)
    private val FROM_START = Regex("""^from\b""", RegexOption.IGNORE_CASE)
    private val ON_START = Regex("""^on\b""", RegexOption.IGNORE_CASE)
    private val PREDICATE_START = Regex("""^(and|or|where)\b""", RegexOption.IGNORE_CASE)

    /** Line heads that start a new clause: they take the body column, never a hanging indent. */
    private val CLAUSE_START = Regex(
        """^(select|from|join|left|right|inner|outer|cross|full|on|where|group|order|having|limit|union|set|values)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DERIVED_SELECT = Regex("""\(\s*select\b""", RegexOption.IGNORE_CASE)

    /** A derived table's closing paren, optionally followed by its alias: `)`, `) i`. */
    private val CLOSE_WITH_ALIAS = Regex("""\)\s*(?:[A-Za-z_][A-Za-z0-9_$]*)?\s*$""")

    /** Presence check for the normaliser's scope: the statement has a join region at all. */
    private val ANY_JOIN = Regex("""\bjoin\b""", RegexOption.IGNORE_CASE)

    /** Keywords that are *not* functions even when followed by `(`. */
    private val NOT_FUNCTION = setOf(
        "in", "not", "exists", "values", "and", "or", "on", "where", "select", "from", "union",
        "all", "any", "some", "then", "when", "case", "else", "end", "by", "as", "using", "over",
        "with", "having", "group", "order", "limit", "offset", "set", "into", "insert", "update",
        "delete", "join", "left", "right", "inner", "outer", "cross", "full", "distinct", "between",
        "like", "is", "null", "asc", "desc", "partition",
    )

    private val FUNCTION_CALL = Regex("([A-Za-z_][A-Za-z0-9_$]*)[ \\t]+\\(")

    /** A table reference right before the paren: `INSERT INTO users (… `, `from t (…` — not a call. */
    private val TABLE_REFERENCE = Regex(
        """(?i)\b(from|join|into|update|table|merge|using)\s*$""",
    )

    /**
     * Normalises one statement.
     *
     * @param islands reformed island texts in statement order; `null` means "this island was not
     *   reformed" and is passed through untouched.
     * @param baseColumn absolute column (0-based) of the statement's Base Column; the returned texts
     *   carry indentation **relative to it**, which is what the equal shift prepends.
     * @param unit indent width in spaces; `<= 0` disables normalisation.
     * @param margin right margin column; a join line longer than it is folded.
     */
    fun normalize(islands: List<String?>, baseColumn: Int, unit: Int, margin: Int): List<String?> {
        if (unit <= 0) return islands
        if (islands.none { it != null }) return islands

        val records = flatten(islands)
        // Scope (ADR-0025 §7): the grid owns the FROM / JOIN *region*. A statement with no join has
        // no region to align, and pushing its plain `from` / `where` one unit deeper is not free: on
        // the next pass the XML Layer then joins the statement's first line onto the open tag, the
        // grid origin below it moves, and the two layers two-cycle instead of reaching a fixed point
        // (`MapperCoexistencePlatformTest`, `IdempotencyPlatformTest`). Such a statement therefore
        // keeps exactly the layout the engine produced.
        // Outside the join grid the one rule that still applies is the token-adjacent function gap:
        // it is pure whitespace next to a token the engine already placed, it needs no column, and it
        // is idempotent on its own.
        if (records.none { ANY_JOIN.containsMatchIn(it.trimmed) }) return tightenFunctionGaps(islands)
        val fromIndex = records.indexOfFirst { FROM_START.containsMatchIn(it.trimmed) }
        if (fromIndex < 0) return islands
        val statementDepth = records.minOf { it.depth }

        val rendered = layout(records, fromIndex, statementDepth, baseColumn, unit, margin)
        return islands.mapIndexed { index, text ->
            if (text == null) null else rendered[index]?.joinToString("\n") ?: text
        }
    }

    /** Applies only the `max (` → `max(` rule, keeping every line's own leading run. */
    private fun tightenFunctionGaps(islands: List<String?>): List<String?> = islands.map { text ->
        if (text == null) {
            null
        } else {
            text.split("\n").joinToString("\n") { line ->
                val indent = line.takeWhile { it == ' ' || it == '\t' }
                indent + tighten(line.drop(indent.length))
            }
        }
    }

    // --- Flatten ------------------------------------------------------------------------

    private class Rec(
        val island: Int,
        val first: Boolean,
        val text: String,
        val trimmed: String,
        val depth: Int,
    )

    private fun flatten(islands: List<String?>): List<Rec> {
        val records = mutableListOf<Rec>()
        var running = 0
        islands.forEachIndexed { index, text ->
            if (text == null) return@forEachIndexed
            var from = 0
            var ordinal = 0
            while (true) {
                val newline = text.indexOf('\n', from)
                val end = if (newline < 0) text.length else newline
                val raw = text.substring(from, end)
                records += Rec(index, ordinal == 0, raw, raw.trim(), running)
                running += parenBalance(raw)
                ordinal++
                if (newline < 0) break
                from = newline + 1
            }
        }
        return records
    }

    // --- Layout -------------------------------------------------------------------------

    private fun layout(
        records: List<Rec>,
        fromIndex: Int,
        statementDepth: Int,
        baseColumn: Int,
        unit: Int,
        margin: Int,
    ): Map<Int, MutableList<String>> {
        val out = mutableMapOf<Int, MutableList<String>>()
        fun emit(island: Int, line: String) {
            out.getOrPut(island) { mutableListOf() }.add(line)
        }

        var previous: Int? = null
        var previousDepth = -1

        records.forEachIndexed { index, rec ->
            if (index < fromIndex) {
                emit(rec.island, rec.text)
                return@forEachIndexed
            }
            if (rec.trimmed.isEmpty()) {
                emit(rec.island, "")
                return@forEachIndexed
            }
            // A predicate island's head line is placed by its XML tag, not by this grid: the tag's
            // own Base Column *is* its column, so the line carries no relative indent. It must be
            // pinned to zero rather than copied verbatim — copying keeps whatever the engine left
            // there, which differs between the first and the second pass and breaks f(f(x)) == f(x).
            if (rec.first && PREDICATE_START.containsMatchIn(rec.trimmed)) {
                emit(rec.island, tighten(rec.trimmed))
                previous = baseColumn
                previousDepth = (rec.depth - statementDepth).coerceAtLeast(0)
                return@forEachIndexed
            }

            val depth = (rec.depth - statementDepth).coerceAtLeast(0)
            val bodyColumn = baseColumn + unit * (depth + 1)
            val leadingCloses = countLeadingCloses(rec.trimmed)

            val indent: Int = when {
                // A line that closes a paren returns to the column of the line that opened it.
                leadingCloses > 0 -> baseColumn + unit * depth
                FROM_START.containsMatchIn(rec.trimmed) -> bodyColumn
                JOIN_START.containsMatchIn(rec.trimmed) -> bodyColumn
                ON_START.containsMatchIn(rec.trimmed) -> bodyColumn + unit
                CLAUSE_START.containsMatchIn(rec.trimmed) -> bodyColumn
                previous != null && previousDepth == depth -> previous!!
                else -> bodyColumn
            }

            val (head, inlineOn) = splitInlineOn(rec.trimmed)
            // The `on` column is the column of the join list it belongs to plus one unit. A line may
            // close a derived table before its `on` (`) i on …`, `group by …) i on …`), so the level
            // the `on` belongs to is the line's depth minus the parens its head closed; using the
            // line's own (inner) level put those `on`s a unit deeper than the plain ones.
            val closesBeforeOn = (-parenBalance(head)).coerceAtLeast(0)
            val onDepth = (depth - closesBeforeOn).coerceAtLeast(0)
            val onColumn = baseColumn + unit * (onDepth + 2)

            val headLines = fold(head, indent, unit, margin)
            headLines.forEach { line -> emit(rec.island, pad(line.first, baseColumn) + line.second) }
            val headColumn = headLines.last().first
            if (inlineOn != null) emit(rec.island, pad(onColumn, baseColumn) + inlineOn)

            previous = if (inlineOn != null) onColumn else headColumn
            previousDepth = depth
        }

        return out
    }

    private fun pad(column: Int, baseColumn: Int): String = " ".repeat((column - baseColumn).coerceAtLeast(0))

    /**
     * Splits an inline `on` clause off its join head, so every top-level `on` lands on one column.
     * The head must be a join line (`left join t on …`) or end with a closing paren (`) q on …`,
     * `group by …) i on …`); anything else is left alone.
     */
    private fun splitInlineOn(text: String): Pair<String, String?> {
        val at = topLevelOn(text) ?: return text to null
        val head = text.substring(0, at).trimEnd()
        if (!JOIN_START.containsMatchIn(head) && !CLOSE_WITH_ALIAS.containsMatchIn(head)) return text to null
        val tail = tighten(text.substring(at).trim())
        if (head.isEmpty() || tail.isEmpty()) return text to null
        return head to tail
    }

    /** Index of the first `on` keyword at paren depth 0, outside string literals. */
    private fun topLevelOn(text: String): Int? {
        var depth = 0
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char == '\'' || char == '"' -> index = closingQuote(text, index, char)
                char == '(' -> {
                    depth++
                    index++
                }

                char == ')' -> {
                    depth--
                    index++
                }

                depth <= 0 && (char == 'o' || char == 'O') &&
                    (index == 0 || text[index - 1].isWhitespace()) &&
                    text.regionMatches(index, "on", 0, 2, ignoreCase = true) &&
                    (index + 2 == text.length || text[index + 2].isWhitespace()) -> return index

                else -> index++
            }
        }
        return null
    }

    /** Folds a join line that would cross [margin], after the `(` of a `(select …` derived table. */
    private fun fold(
        text: String,
        indent: Int,
        unit: Int,
        margin: Int,
    ): List<Pair<Int, String>> {
        val tightened = tighten(text)
        if (indent + tightened.length <= margin) return listOf(indent to tightened)
        if (!JOIN_START.containsMatchIn(tightened)) return listOf(indent to tightened)
        val selectAt = DERIVED_SELECT.find(tightened) ?: return listOf(indent to tightened)
        val cut = tightened.indexOf('(', selectAt.range.first)
        if (cut < 0) return listOf(indent to tightened)
        val head = tightened.substring(0, cut + 1).trimEnd()
        val tail = tightened.substring(cut + 1).trim()
        if (tail.isEmpty()) return listOf(indent to tightened)
        return listOf(indent to head, indent + unit to tighten(tail))
    }

    /** `max (` → `max(` outside string literals, never for keywords followed by `(`. */
    private fun tighten(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == '\'' || char == '"') {
                val end = closingQuote(text, index, char)
                out.append(text, index, end)
                index = end
                continue
            }
            val start = index
            while (index < text.length && text[index] != '\'' && text[index] != '"') index++
            val chunk = text.substring(start, index)
            out.append(
                FUNCTION_CALL.replace(chunk) { match ->
                    val name = match.groupValues[1]
                    val prefix = out.toString() + chunk.substring(0, match.range.first)
                    if (name.lowercase() in NOT_FUNCTION || TABLE_REFERENCE.containsMatchIn(prefix)) {
                        match.value
                    } else {
                        "$name("
                    }
                },
            )
        }
        return out.toString()
    }

    // --- Scan ---------------------------------------------------------------------------

    /** Net paren delta of one line, skipping string literals and `--` comments. */
    private fun parenBalance(text: String): Int {
        var depth = 0
        var index = 0
        while (index < text.length) {
            when {
                text.startsWith("--", index) -> return depth
                text[index] == '\'' || text[index] == '"' -> index = closingQuote(text, index, text[index])
                text[index] == '(' -> {
                    depth++
                    index++
                }

                text[index] == ')' -> {
                    depth--
                    index++
                }

                else -> index++
            }
        }
        return depth
    }

    private fun countLeadingCloses(text: String): Int {
        var count = 0
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == ')') {
                count++
                index++
            } else if (char == ',' || char == ';' || char.isWhitespace()) {
                index++
            } else {
                break
            }
        }
        return count
    }

    private fun closingQuote(text: String, start: Int, quote: Char): Int {
        var index = start + 1
        while (index < text.length) {
            if (text[index] == quote) {
                if (index + 1 < text.length && text[index + 1] == quote) {
                    index += 2
                    continue
                }
                return index + 1
            }
            index++
        }
        return text.length
    }
}