package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink

/**
 * Wrapped-fragment reform pipeline for issue #25 ("`<sql>` 片段包裹格式化", ADR-0016 §12).
 *
 * A MyBatis `<sql>` element body is a reusable fragment, not a standalone statement: it may be a
 * column list (`id, user_name, email`), a WHERE fragment (`WHERE a = 1`), or any other reusable SQL
 * slice. The platform SQL formatter has no grammar for a bare fragment, so a plain column list is
 * offered to the engine inside a temporary synthetic document:
 *
 * ```
 * SELECT <fragment> FROM dual
 * ```
 *
 * The wrapper prefix (`SELECT `) and suffix (` FROM dual`) exist only in that temporary document.
 * They are removed again by anchored edge extraction (the leading `SELECT` and the trailing
 * `FROM dual` of the whole synthetic document), never by a global string replace: the fragment
 * itself may legitimately contain the word `dual` (a column, an alias or a literal), and such a
 * token stays anchored and verbatim through the token-anchored backfill.
 *
 * ## "Column-list fragment" judgment (IDE-free, plain text)
 *
 * The seam has no PSI or SQL parser (ADR-0004), so the verdict is a conservative plain-text rule
 * applied to the engine's reformatted synthetic document:
 *
 *  1. the whole reformatted document must match one anchored shape
 *     `SELECT <select-list> FROM dual` (optional trailing `;`); anything else — the engine dropped
 *     the wrapper, rewrote it, or produced more than one statement — is not a recognized fragment;
 *  2. the extracted select-list must not contain a top-level (parenthesis-depth zero, outside
 *     string/backtick quotes and comments) SQL clause keyword (`FROM`, `WHERE`, `GROUP`, `ORDER`,
 *     `HAVING`, `LIMIT`, `UNION`, `JOIN`, ...). A fragment that wraps as a full statement or a
 *     WHERE / ORDER / LIMIT slice fails this check;
 *  3. the anchored token sequence of the original masked fragment must match the extracted
 *     select-list one-to-one through [TokenAnchoredBackfill] (same count, kind and text; ordinary
 *     WORD tokens may differ by case under [BackfillPolicy.SQL_WORD_CASE], as in the shared island
 *     pipeline). This is the "every fragment token lies inside the select-list interval" check: a
 *     token added, dropped, reordered or rewritten by the engine fails the anchor.
 *
 * Any failed check keeps the whole original fragment body unchanged, exactly like the shared
 * [SqlIslandReformer] failure contract: no slice of the reformatted fragment is ever applied, and
 * no exception escapes. The degradation is recorded on the injected [FailureSink] with a mapped
 * [FailureCategory]; the record accompanies — but never changes — the untouched return.
 *
 * Placeholders (`#{...}` / `${...}`) are masked by [PlaceholderGuard] before the synthetic document
 * reaches the engine and restored verbatim after backfill, reusing the #20 guard unchanged. A
 * `<sql>` body carrying a supported dynamic tag (`<if>`, `<where>`, `<foreach>`, `<include>`, ...)
 * never reaches this object: the caller routes it to the dynamic statement island path first.
 */
internal object SqlFragmentReformer {

    /** Synthetic wrapper prefix, present only in the temporary `.sql` document. */
    private const val WRAP_PREFIX = "SELECT "

    /** Synthetic wrapper suffix, present only in the temporary `.sql` document. */
    private const val WRAP_SUFFIX = " FROM dual"

    /**
     * Reform one plain `<sql>` fragment as a wrapped column list.
     *
     * @return the reformatted fragment body (original leading / trailing whitespace preserved by
     *   the backfill), or `null` when the fragment must fail safe: the engine is unavailable or
     *   throws, the wrapped document is not a single `SELECT ... FROM dual`, the select-list still
     *   carries a top-level clause, the token anchor does not match, or the placeholder inventory
     *   does not round-trip.
     */
    fun reform(
        engine: SqlIslandEngine,
        raw: String,
        sink: FailureSink,
        restore: (maskedText: String, placeholders: List<String>) -> String? = PlaceholderGuard::restore,
    ): String? {
        if (raw.isBlank()) return ""

        val masked = PlaceholderGuard.mask(raw)
        val wrapped = WRAP_PREFIX + masked.masked + WRAP_SUFFIX

        val outcome = try {
            engine.formatIsland(wrapped)
        } catch (t: Throwable) {
            sink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return null
        }
        if (outcome is SqlIslandOutcome.Unavailable) {
            sink.onFailure(SqlIslandReformer.categoryFor(outcome.reason), outcome.detail)
            return null
        }
        val formatted = (outcome as SqlIslandOutcome.Available).formattedText

        val list = selectList(formatted) ?: run {
            sink.onFailure(
                FailureCategory.SQL_PARSE_FAILED,
                "wrapped <sql> fragment did not reformat as a single SELECT ... FROM dual; kept verbatim.",
            )
            return null
        }
        if (hasTopLevelClauseKeyword(list)) {
            sink.onFailure(
                FailureCategory.SQL_PARSE_FAILED,
                "wrapped <sql> fragment still contains a top-level SQL clause outside the select list; kept verbatim.",
            )
            return null
        }

        val backfill = TokenAnchoredBackfill.backfill(masked.masked, list, BackfillPolicy.SQL_WORD_CASE)
        val backfilledMasked = when (backfill) {
            is BackfillResult.Success -> backfill.text
            is BackfillResult.Failure -> {
                sink.onFailure(FailureCategory.BACKFILL_MISMATCH, backfill.message)
                return null
            }
        }

        // A restore round-trip failure keeps the original fragment, the same fail-safe contract as
        // the shared island pipeline; the degradation is recorded once on the sink under
        // BACKFILL_MISMATCH (protected-span / anchor mismatch, ADR-0021).
        val restored = restore(backfilledMasked, masked.placeholders)
        if (restored == null) {
            sink.onFailure(
                FailureCategory.BACKFILL_MISMATCH,
                "placeholder sentinel inventory did not round-trip after backfill; the fragment was kept unchanged.",
            )
        }
        return restored
    }

    /**
     * Extracts the select-list text between the anchored leading `SELECT` and the anchored trailing
     * `FROM dual` of the whole synthetic document, or `null` when the reformatted document is not
     * that single wrapped shape. Edge anchors only: no `SELECT` / `dual` substring inside the
     * fragment is ever removed here.
     */
    private fun selectList(formatted: String): String? {
        val match = WRAPPED_SELECT.matchEntire(formatted) ?: return null
        return match.groups["list"]?.value?.trim()?.ifBlank { null }
    }

    /**
     * Top-level clause-keyword scan, ignoring parentheses, string / backtick quotes and line / block
     * comments. A keyword inside a parenthesized subquery, expression or quoted identifier is not a
     * clause of the outer select list.
     */
    private fun hasTopLevelClauseKeyword(text: String): Boolean {
        var i = 0
        val n = text.length
        var depth = 0
        var quote: Char? = null
        var lineComment = false
        var blockComment = false

        while (i < n) {
            val c = text[i]
            when {
                lineComment -> {
                    if (c == '\n') lineComment = false
                    i++
                }

                blockComment -> {
                    if (c == '*' && text.getOrNull(i + 1) == '/') {
                        blockComment = false
                        i += 2
                    } else {
                        i++
                    }
                }

                quote != null -> {
                    if (c == quote) quote = null
                    i++
                }

                c == '\'' || c == '"' || c == '`' -> {
                    quote = c
                    i++
                }

                c == '-' && text.getOrNull(i + 1) == '-' -> {
                    lineComment = true
                    i += 2
                }

                c == '/' && text.getOrNull(i + 1) == '*' -> {
                    blockComment = true
                    i += 2
                }

                c == '(' -> {
                    depth++
                    i++
                }

                c == ')' -> {
                    depth--
                    i++
                }

                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < n && (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == '.')) i++
                    val word = text.substring(start, i).lowercase()
                    if (depth == 0 && word in CLAUSE_KEYWORDS) return true
                }

                else -> i++
            }
        }
        return false
    }

    private val WRAPPED_SELECT = Regex(
        """^\s*SELECT\s+(?<list>[\s\S]+?)\s+FROM\s+dual\s*;?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Clause introducers that cannot appear in a plain select list at parenthesis depth zero.
     * `AND` / `OR` are deliberately absent: a boolean expression in the select list is legal in
     * some dialects; the token anchor check rejects the fragment when its tokens do not line up.
     */
    private val CLAUSE_KEYWORDS = setOf(
        "select", "from", "where", "group", "order", "having", "limit", "union", "except",
        "intersect", "join", "on", "into", "values", "insert", "update", "delete", "set",
        "using", "lateral", "cross", "natural", "for", "window",
    )
}
