package io.github.shuora.mybatissqlformatter.sql
import io.github.shuora.mybatissqlformatter.compat.mapIndexedCompat

/**
 * Statement-level layout normaliser for the FROM / JOIN region (issue #55, ADR-0025 §7).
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
 * layout (see [normalize] for why). Within a statement that has one, the one rule is
 * `level column = base + unit × paren depth`, where `unit` is the **SQL** indent unit (issue #55):
 *
 *  * a `from` line and every join keyword line of its level (`join` / `left` / `right` / `inner` /
 *    `outer` / `cross` / `full`) sit on the level column — `from` is *not* pushed one unit deeper;
 *  * an `on` line sits one unit right of its level column;
 *  * a line that closes a paren returns to the level of the line that opened it;
 *  * an inline `on` clause stays on its join line, and a long join line is not folded: whatever
 *    breakpoints exist are the engine's, the grid only re-columns whole lines it was given;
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

    /** Line heads that start a new clause: they take the level column, never a hanging indent. */
    private val CLAUSE_START = Regex(
        """^(select|from|join|left|right|inner|outer|cross|full|on|where|group|order|having|limit|union|set|values)\b""",
        RegexOption.IGNORE_CASE,
    )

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
     * @param unit indent width in columns: the `Code Style | SQL` unit (issue #55); `<= 0` disables
     *   normalisation.
     */
    fun normalize(islands: List<String?>, baseColumn: Int, unit: Int): List<String?> {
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

        val rendered = layout(records, fromIndex, statementDepth, baseColumn, unit)
        return islands.mapIndexedCompat { index, text ->
            if (text == null) null else rendered[index]?.joinToString("\n") ?: text
        }
    }

    /**
     * True when [normalize] lays these islands out on the FROM / JOIN grid: the statement has a join
     * and a `from` (the same scope test [normalize] applies). Used to decide whether the boundary
     * tags of the statement follow the grid too (issue #61).
     */
    fun hasGrid(islands: List<String?>): Boolean {
        if (islands.none { it != null }) return false
        val records = flatten(islands)
        if (records.none { ANY_JOIN.containsMatchIn(it.trimmed) }) return false
        return records.any { FROM_START.containsMatchIn(it.trimmed) }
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
        for (index in islands.indices) {
            val text = islands[index] ?: continue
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
    ): Map<Int, MutableList<String>> {
        val out = mutableMapOf<Int, MutableList<String>>()
        fun emit(island: Int, line: String) {
            out.getOrPut(island) { mutableListOf() }.add(line)
        }

        var previous: Int? = null
        var previousDepth = -1

        for (index in records.indices) {
            val rec = records[index]
            if (index < fromIndex) {
                emit(rec.island, rec.text)
                continue
            }
            if (rec.trimmed.isEmpty()) {
                emit(rec.island, "")
                continue
            }
            // A predicate island's head line is placed by its XML tag, not by this grid: the tag's
            // own Base Column *is* its column, so the line carries no relative indent. It must be
            // pinned to zero rather than copied verbatim — copying keeps whatever the engine left
            // there, which differs between the first and the second pass and breaks f(f(x)) == f(x).
            if (rec.first && PREDICATE_START.containsMatchIn(rec.trimmed)) {
                emit(rec.island, tighten(rec.trimmed))
                previous = baseColumn
                previousDepth = (rec.depth - statementDepth).coerceAtLeast(0)
                continue
            }

            val depth = (rec.depth - statementDepth).coerceAtLeast(0)
            val levelColumn = baseColumn + unit * depth
            val leadingCloses = countLeadingCloses(rec.trimmed)

            // Issue #55: every level is `base + unit × depth`, and `from` is a level line like a
            // join — the +1 that used to be added here is what pushed the whole grid one unit right
            // of what the user's Code Style | SQL produced.
            val indent: Int = when {
                // A line that closes a paren returns to the level of the line that opened it.
                leadingCloses > 0 -> baseColumn + unit * (depth - leadingCloses).coerceAtLeast(0)
                FROM_START.containsMatchIn(rec.trimmed) -> levelColumn
                JOIN_START.containsMatchIn(rec.trimmed) -> levelColumn
                ON_START.containsMatchIn(rec.trimmed) -> levelColumn + unit
                CLAUSE_START.containsMatchIn(rec.trimmed) -> levelColumn
                previous != null && previousDepth == depth -> previous!!
                else -> levelColumn
            }

            emit(rec.island, pad(indent, baseColumn) + tighten(rec.trimmed))
            previous = indent
            previousDepth = depth
        }

        return out
    }

    private fun pad(column: Int, baseColumn: Int): String = " ".repeat((column - baseColumn).coerceAtLeast(0))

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