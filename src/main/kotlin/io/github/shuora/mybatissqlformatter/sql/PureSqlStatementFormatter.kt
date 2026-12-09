package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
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
 *
 * Cancellation and progress (issue #30): eligible islands are collected before formatting, then
 * sent to the engine in chunks. A [FormatProgress] checkpoint runs before each chunk and before the
 * XML Layer takes over; chunking bounds the work between cooperative-cancellation checkpoints and
 * lets the background task report island-level fraction. The engine seam itself stays IDE-free:
 * cancellation travels through the plain [FormatProgress] interface, not a platform indicator.
 *
 * This is the IDE-free orchestration seam: inputs and outputs are plain strings and immutable
 * style snapshots; the only collaborator is the injected engine, which the boundary layer binds to
 * the platform. Pure-JUnit tests exercise the orchestration with a fake engine.
 */
class PureSqlStatementFormatter(
    private val engine: SqlIslandEngine,
) {

    /**
     * Reformats every baseline-eligible SQL island in [text], returning the reassembled mapper text.
     * Statements the baseline does not claim, and every failure path, keep their source bytes.
     */
    fun formatMapper(
        text: String,
        style: SqlCodeStyle,
        progress: FormatProgress = FormatProgress.NONE,
    ): String {
        val regions = collectRegions(text)
        val eligible = regions.indices.filter { !regions[it].deferred && !regions[it].selfClosing }

        progress.setPhase(PHASE_SQL_ISLANDS)
        progress.checkCancelled()

        val outcomes = outcomes(regions, eligible, progress)

        val builder = StringBuilder(text.length)
        var cursor = 0
        regions.forEachIndexed { index, region ->
            builder.append(text, cursor, region.openStart)
            builder.append(text, region.openStart, region.bodyStart)
            val bodyOut = when {
                region.selfClosing -> ""
                region.deferred -> region.body
                else -> applyBody(region.body, style, outcomes[index])
            }
            builder.append(bodyOut)
            builder.append(region.closeValue)
            cursor = region.closeEnd
        }
        builder.append(text, cursor, text.length)
        return builder.toString()
    }

    /**
     * Reformats one extracted statement [body]: engine format, then token-anchored backfill. On any
     * unavailable or failed path the original [body] is returned unchanged.
     */
    fun formatBody(body: String, style: SqlCodeStyle): String {
        val outcome = try {
            engine.formatIsland(body)
        } catch (_: Throwable) {
            return body
        }
        return applyBody(body, style, outcome)
    }

    private fun outcomes(
        regions: List<Region>,
        eligible: List<Int>,
        progress: FormatProgress,
    ): List<SqlIslandOutcome?> {
        val slots = arrayOfNulls<SqlIslandOutcome>(regions.size)
        if (eligible.isEmpty()) return slots.toList()

        when (engine) {
            is BatchedSqlIslandEngine -> {
                var done = 0
                eligible.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                    progress.checkCancelled()
                    val chunkOutcomes = engine.formatBatch(chunk.map { regions[it].body })
                    check(chunkOutcomes.size == chunk.size) {
                        "batch outcome count ${chunkOutcomes.size} != island count ${chunk.size}"
                    }
                    chunk.forEachIndexed { k, regionIndex -> slots[regionIndex] = chunkOutcomes[k] }
                    done += chunk.size
                    progress.update(done, eligible.size)
                }
            }
            else -> eligible.forEachIndexed { k, regionIndex ->
                progress.checkCancelled()
                slots[regionIndex] = try {
                    engine.formatIsland(regions[regionIndex].body)
                } catch (_: Throwable) {
                    null
                }
                progress.update(k + 1, eligible.size)
            }
        }
        return slots.toList()
    }

    private fun applyBody(body: String, style: SqlCodeStyle, outcome: SqlIslandOutcome?): String {
        val formatted = (outcome as? SqlIslandOutcome.Available)?.formattedText ?: return body
        if (formatted == body) return body

        return when (val backfill = TokenAnchoredBackfill.backfill(body, formatted, BackfillPolicy.SQL_WORD_CASE)) {
            is BackfillResult.Success -> backfill.text
            is BackfillResult.Failure -> body
        }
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

    private fun collectRegions(text: String): List<Region> {
        val regions = mutableListOf<Region>()
        var cursor = 0
        while (cursor < text.length) {
            val match = STATEMENT_OPEN.find(text, cursor) ?: break

            // Self-closing element (`<select .../>`) carries no SQL body; leave it alone, but
            // still copy the untouched source prefix up to the skipped element.
            if (match.value.endsWith("/>")) {
                val next = match.range.last + 1
                regions += Region(
                    openStart = match.range.first,
                    bodyStart = next,
                    bodyEnd = next,
                    closeValue = "",
                    closeEnd = next,
                    body = "",
                    deferred = false,
                    selfClosing = true,
                )
                cursor = next
                continue
            }

            val closeTag = closeTagRegex(match.groupValues[1]).find(text, match.range.last + 1) ?: break
            val bodyStart = match.range.last + 1
            val bodyEnd = closeTag.range.first
            val body = text.substring(bodyStart, bodyEnd)
            regions += Region(
                openStart = match.range.first,
                bodyStart = bodyStart,
                bodyEnd = bodyEnd,
                closeValue = closeTag.value,
                closeEnd = closeTag.range.last + 1,
                body = body,
                deferred = containsDeferredContent(body),
                selfClosing = false,
            )
            cursor = closeTag.range.last + 1
        }
        return regions
    }

    private data class Region(
        val openStart: Int,
        val bodyStart: Int,
        val bodyEnd: Int,
        val closeValue: String,
        val closeEnd: Int,
        val body: String,
        val deferred: Boolean,
        val selfClosing: Boolean,
    )

    private fun closeTagRegex(name: String): Regex =
        CLOSE_TAG_REGEXES[name.lowercase()]
            ?: Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)

    private companion object {
        private const val BATCH_CHUNK_SIZE = 8
        private const val PHASE_SQL_ISLANDS = "Formatting SQL islands"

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

        private val CLOSE_TAG_REGEXES: Map<String, Regex> =
            listOf("select", "insert", "update", "delete", "sql").associateWith { tag ->
                Regex("</$tag\\s*>", RegexOption.IGNORE_CASE)
            }
    }
}
