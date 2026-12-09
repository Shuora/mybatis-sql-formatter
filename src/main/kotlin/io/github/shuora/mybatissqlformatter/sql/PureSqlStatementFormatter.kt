package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.dynamic.BoundaryTagPart
import io.github.shuora.mybatissqlformatter.dynamic.OpaquePart
import io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementFormatter
import io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementSplitter
import io.github.shuora.mybatissqlformatter.dynamic.NestedStatementPart
import io.github.shuora.mybatissqlformatter.dynamic.SplitResult
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * SQL Layer for issue #14 ("Pure SQL Statement" SQL islands, `docs/adr/0010-sql-layer.md`) and
 * issue #17 (dynamic statement islands, `docs/adr/0016-dynamic-statement-islands.md`).
 *
 * A MyBatis statement element (`<select>`, `<insert>`, `<update>`, `<delete>`, `<sql>`) carries a
 * SQL island between its open and close tags. This formatter:
 *
 *  1. locates each statement element in the mapper text by tag name (no PSI, no Project);
 *  2. splits the body into SQL islands and boundary tags through the IDE-free
 *     [io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementSplitter];
 *  3. offers every island to the injected [SqlIslandEngine], which delegates to the platform SQL
 *     formatter through a detached in-memory `.sql` document; placeholders are masked by
 *     [PlaceholderGuard] before the engine sees the island and restored verbatim after backfill;
 *  4. backfills the reformatted whitespace onto the original island with [TokenAnchoredBackfill],
 *     keeping every anchored token's text — and therefore every `#{...}` / `${...}` placeholder,
 *     string literal, CDATA section, XML comment and entity reference — character-for-character
 *     unchanged;
 *  5. reassembles the mapper text, preserving the original open tag, close tag and every statement
 *     the Layer does not claim.
 *
 * Scope boundaries (explicitly deferred to later tickets, see `notes/17-dynamic-core.md`):
 *  * `<include>` (issue #21) is kept as an opaque reference: the tag, its `<property>` children and
 *    every attribute value stay verbatim and never become SQL islands; the referenced `<sql>` fragment
 *    is neither resolved nor inlined, and no other mapper file is read. `<selectKey>` (SQL-bearing
 *    element, #24) is claimed: its interior is an independent nested statement with its own split,
 *    islands and failure-safe abort. Deferred families — `<choose>`/`<when>/<otherwise>` (#19),
 *    `<bind>` (follow-up) — and bodies carrying a CDATA section (#23) or an XML comment stay
 *    completely untouched, as does anything the splitter rejects as malformed. Tag eligibility is
 *    table-driven by [io.github.shuora.mybatissqlformatter.dynamic.DynamicTagRegistry].
 *
 * Failure contract (ADR-0006, "failure default is leave the original untouched"): an unavailable
 * engine outcome, an engine exception, a token-anchor backfill failure or a placeholder round-trip
 * failure returns the original statement body unchanged. For a dynamic statement that owns several
 * islands, one failed island aborts the whole statement: no slice of one reformatted island is ever
 * applied, and no exception escapes. Each degradation is also recorded on the injected
 * [FailureSink] with a mapped [io.github.shuora.mybatissqlformatter.failure.FailureCategory]; the
 * sink only observes a failure that already kept the original bytes, and never changes the layer's
 * return (issue #29, ADR-0014).
 *
 * This is the IDE-free orchestration seam: inputs and outputs are plain strings and immutable
 * style snapshots; the only collaborator is the injected engine, which the boundary layer binds
 * to the platform. Pure-JUnit tests exercise the orchestration with a fake engine.
 */
class PureSqlStatementFormatter(
    private val engine: SqlIslandEngine,
    private val failureSink: FailureSink = FailureSink.NONE,
) {

    private val dynamicFormatter = DynamicStatementFormatter(
        { raw, style -> reformIsland(raw, style) },
        { body, style, indentSize -> formatStatementBodyStrict(body, style, indentSize) },
    )

    /**
     * Reformats every claimed SQL island in [text], returning the reassembled mapper text.
     * Statements the Layer does not claim, and every failure path, keep their source bytes.
     */
    fun formatMapper(text: String, style: SqlCodeStyle): String =
        formatMapper(text, style, DEFAULT_INDENT_SIZE)

    /**
     * [indentSize] is the XML indent size passed down for boundary-tag layout; tag whitespace
     * follows XML nesting (ADR-0016 §"Boundary layout"), SQL island whitespace follows the SQL style.
     */
    fun formatMapper(text: String, style: SqlCodeStyle, indentSize: Int): String {
        val builder = StringBuilder(text.length)
        var cursor = 0

        while (cursor < text.length) {
            val match = STATEMENT_OPEN.find(text, cursor) ?: break
            val openTag = match.value

            // Self-closing element (`<select .../>`) carries no SQL body; leave it alone, but
            // still copy the untouched source prefix up to the skipped element.
            if (openTag.endsWith("/>")) {
                val next = match.range.last + 1
                builder.append(text, cursor, next)
                cursor = next
                continue
            }

            val closeTag = closeTagRegex(match.groupValues[1]).find(text, match.range.last + 1) ?: break
            val bodyStart = match.range.last + 1
            val body = text.substring(bodyStart, closeTag.range.first)
            val bodyOut = formatStatementBody(body, style, indentSize)

            builder.append(text, cursor, match.range.first)
            builder.append(openTag)
            builder.append(bodyOut)
            builder.append(closeTag.value)
            cursor = closeTag.range.last + 1
        }

        builder.append(text, cursor, text.length)
        return builder.toString()
    }

    /**
     * Reformats one extracted Pure SQL [body]: shared one-island reform pipeline
     * ([SqlIslandReformer]); on any unavailable or failed path the original [body] is returned
     * unchanged. Dynamic statement bodies are routed through [DynamicStatementFormatter] by
     * [formatMapper]; this public entry stays the #14 Pure SQL baseline seam.
     */
    fun formatBody(body: String, style: SqlCodeStyle): String =
        SqlIslandReformer.reform(engine, body, style, failureSink) ?: body

    /** Shared island pipeline exposed to the dynamic statement formatter; `null` = fail safe. */
    internal fun reformIsland(raw: String, style: SqlCodeStyle): String? =
        SqlIslandReformer.reform(engine, raw, style, failureSink)

    private fun formatStatementBody(body: String, style: SqlCodeStyle, indentSize: Int): String =
        formatStatementBodyStrict(body, style, indentSize) ?: body

    /**
     * Strict body pipeline: returns `null` on any rejected split, unavailable or failed island,
     * or failed nested SQL-bearing statement, instead of the original body. Shared by the public
     * statement path and by the nested-statement closure supplied to [DynamicStatementFormatter].
     */
    private fun formatStatementBodyStrict(body: String, style: SqlCodeStyle, indentSize: Int): String? {
        val split = DynamicStatementSplitter.split(body)
        if (split is SplitResult.Rejected) return null
        val parts = (split as SplitResult.Parts).parts
        val hasClaimedMarkup = parts.any {
            it is BoundaryTagPart || it is OpaquePart || it is NestedStatementPart
        }
        if (!hasClaimedMarkup) {
            return SqlIslandReformer.reform(engine, body, style, failureSink)
        }
        return dynamicFormatter.formatBodyOrNull(body, style, indentSize)
    }

    private fun closeTagRegex(name: String): Regex =
        Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)

    private companion object {
        const val DEFAULT_INDENT_SIZE = 4

        private val STATEMENT_OPEN = Regex(
            """<(select|insert|update|delete|sql)\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )
    }
}
