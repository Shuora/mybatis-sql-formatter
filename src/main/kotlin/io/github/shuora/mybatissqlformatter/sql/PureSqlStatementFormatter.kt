package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle

/**
 * SQL Layer baseline for issue #14 ("Pure SQL Statement" SQL islands), see `docs/adr/0010-sql-layer.md`.
 *
 * A MyBatis statement element (`<select>`, `<insert>`, `<update>`, `<delete>`, `<sql>`) carries a
 * SQL island between its open and close tags. This formatter:
 *
 *  1. locates each statement element in the mapper text by tag name (no PSI, no Project);
 *  2. offers the element body to the injected [SqlIslandEngine], which delegates to the platform
 *     SQL formatter through a detached in-memory `.sql` document;
 *  3. backfills the reformatted whitespace onto the original body with [TokenAnchoredBackfill],
 *     keeping every anchored token's text — and therefore every `#{...}` / `${...}` placeholder,
 *     string literal, CDATA section, XML comment and entity reference — character-for-character
 *     unchanged;
 *  4. reassembles the mapper text, preserving the original open tag, close tag and every statement
 *     the baseline does not claim.
 *
 * Scope boundaries (explicitly deferred to later tickets, see `notes/14-sql-layer.md`):
 *  * `<selectKey>` (#24) and dynamic statements (`<if>`, `<where>`, `<set>`, `<trim>`,
 *    `<foreach>`, `<choose>`, `<when>`, `<otherwise>`, `<include>`, `<bind>`) are not split into
 *    per-island SQL yet; a statement whose body contains such content — or a CDATA section or XML
 *    comment — is left completely untouched.
 *  * Dialect resolution and SQL Code Style follow-through are ticket #15; [SqlCodeStyle.dialect]
 *    is accepted on the signature for that ticket but not read by the baseline.
 *
 * Failure contract (ADR-0006, "failure default is leave the original untouched"): an unavailable
 * engine outcome, an engine exception, or a token-anchor backfill failure all return the original
 * body unchanged. No slice of the formatted fragment is ever applied, and no exception escapes.
 * Each such degradation is also recorded on the injected [FailureSink] with a mapped
 * [FailureCategory]; the sink only observes a failure that already kept the original bytes, and
 * never changes the layer's return (issue #29, ADR-0014).
 *
 * This is the IDE-free orchestration seam: inputs and outputs are plain strings and immutable
 * style snapshots; the only collaborator is the injected engine, which the boundary layer
 * binds to the platform. Pure-JUnit tests exercise the orchestration with a fake engine.
 */
class PureSqlStatementFormatter(
    private val engine: SqlIslandEngine,
    private val failureSink: FailureSink = FailureSink.NONE,
) {

    /**
     * Reformats every baseline-eligible SQL island in [text], returning the reassembled mapper text.
     * Statements the baseline does not claim, and every failure path, keep their source bytes.
     */
    fun formatMapper(text: String, style: SqlCodeStyle): String {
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
            val bodyOut = if (containsDeferredContent(body)) body else formatBody(body, style)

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
     * Reformats one extracted statement [body]: placeholders are captured and masked by
     * [PlaceholderGuard], the masked island goes to the engine, the token-anchored backfill aligns
     * masked against formatted, and the captured placeholder slices are restored verbatim. On any
     * unavailable, engine, backfill or guard round-trip failure the original [body] is returned
     * unchanged; no slice of the formatted island is applied.
     */
    fun formatBody(body: String, style: SqlCodeStyle): String {
        val masked = PlaceholderGuard.mask(body)

        val outcome = try {
            engine.formatIsland(masked.masked)
        } catch (t: Throwable) {
            failureSink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return body
        }
        if (outcome is SqlIslandOutcome.Unavailable) {
            failureSink.onFailure(sqlCategory(outcome.reason), outcome.detail)
            return body
        }
        val formatted = (outcome as SqlIslandOutcome.Available).formattedText
        if (formatted == masked.masked) return body

        val backfill = TokenAnchoredBackfill.backfill(masked.masked, formatted, BackfillPolicy.SQL_WORD_CASE)
        val backfilledMasked = when (backfill) {
            is BackfillResult.Success -> backfill.text
            is BackfillResult.Failure -> {
                failureSink.onFailure(FailureCategory.BACKFILL_MISMATCH, backfill.message)
                return body
            }
        }

        return PlaceholderGuard.restore(backfilledMasked, masked.placeholders) ?: return body
    }

    /**
     * Collapses the plain `SqlIslandOutcome.Unavailable.reason` string onto the closed failure
     * category set. Environment-level preconditions are [FailureCategory.SQL_UNAVAILABLE];
     * PSI creation, reformat and detached-command faults are [FailureCategory.SQL_PARSE_FAILED].
     * An unrecognized forward-compat reason defaults to the format-fault category; the reason
     * itself still reaches the notice through the Unavailable detail.
     */
    private fun sqlCategory(reason: String): FailureCategory = when (reason) {
        "SQL_LANGUAGE_MISSING", "PROJECT_REQUIRED" -> FailureCategory.SQL_UNAVAILABLE
        "PSI_CREATION_FAILED", "FORMAT_FAILED", "COMMAND_FAILED" -> FailureCategory.SQL_PARSE_FAILED
        else -> FailureCategory.SQL_PARSE_FAILED
    }

    /**
     * Baseline keeps statements that belong to deferred tickets untouched: dynamic boundary tags,
     * `<selectKey>`, CDATA bodies and XML comments. Splitting their SQL islands arrives with
     * #17-#25; until then the SQL engine must not see content it cannot anchor back onto.
     */
    private fun containsDeferredContent(body: String): Boolean =
        DEFERRED_TAG.containsMatchIn(body) ||
            body.contains(CDATA_SECTION) ||
            body.contains(XML_COMMENT_START)

    private fun closeTagRegex(name: String): Regex =
        Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)

    private companion object {
        private val STATEMENT_OPEN = Regex(
            """<(select|insert|update|delete|sql)\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )

        private val DEFERRED_TAG = Regex(
            """<(if|where|set|trim|foreach|choose|when|otherwise|include|bind|selectKey)\b""",
            RegexOption.IGNORE_CASE,
        )

        private const val CDATA_SECTION = "<![CDATA["
        private const val XML_COMMENT_START = "<!--"
    }
}
