package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.dynamic.BoundaryTagPart
import io.github.shuora.mybatissqlformatter.dynamic.OpaquePart
import io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementFormatter
import io.github.shuora.mybatissqlformatter.dynamic.DynamicStatementSplitter
import io.github.shuora.mybatissqlformatter.dynamic.NestedStatementPart
import io.github.shuora.mybatissqlformatter.dynamic.RejectReason
import io.github.shuora.mybatissqlformatter.dynamic.SplitResult
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * SQL Layer for issue #14 ("Pure SQL Statement" SQL islands, `docs/adr/0010-sql-layer.md`),
 * issue #17 (dynamic statement islands, ADR-0016), issue #25 (`<sql>` fragment wrap) and issue #30
 * (progress, cancellation and chunk performance).
 *
 * A MyBatis statement element (`<select>`, `<insert>`, `<update>`, `<delete>`, `<sql>`) carries a
 * SQL island between its open and close tags. This formatter:
 *
 *  1. locates each statement element in the mapper text by tag name (no PSI, no Project);
 *  2. splits the body into SQL islands and boundary tags through the IDE-free
 *     [DynamicStatementSplitter];
 *  3. routes rejected bodies untouched, bodies containing a supported boundary tag through
 *     [DynamicStatementFormatter], plain statement islands through the shared [SqlIslandReformer]
 *     engine/guard/backfill pipeline, and a plain `<sql>` fragment body through the
 *     [SqlFragmentReformer] synthetic `SELECT ... FROM dual` wrap/extract pipeline (issue #25);
 *  4. groups eligible pure statement islands in chunks for the batch-capable engine seam, placing a
 *     cooperative cancellation checkpoint before each chunk and reporting island-level fraction;
 *  5. reassembles the mapper text, preserving the original open tag, close tag and every statement
 *     the Layer does not claim.
 *
 * Batch eligibility is deliberate: a body routed to the dynamic formatter is carved into several
 * islands by the splitter, so it does not enter the fixed-size pure-island batch. Supported
 * `<set>` / `<trim>` bodies (#18) follow that same dynamic route. A wrapped `<sql>` fragment is
 * reformed per fragment rather than batched: its synthetic wrapper exists only inside that one
 * detached engine call.
 *
 * Scope boundaries (explicitly deferred to later tickets, see `notes/17-dynamic-core.md`):
 *  * `<include>` (issue #21) is kept as an opaque reference: the tag, its `<property>` children and
 *    every attribute value stay verbatim and never become SQL islands; the referenced `<sql>` fragment
 *    is neither resolved nor inlined, and no other mapper file is read. A body holding an opaque
 *    markup part is routed to the dynamic formatter, never to the pure-island batch.
 *  * A CDATA section (issue #23) is carved as an opaque part the same way: its whole source slice —
 *    boundaries and interior — stays byte-for-byte and never reaches the SQL engine; SQL islands
 *    outside the CDATA follow the normal island pipeline.
 *  * `<selectKey>` (SQL-bearing element, #24) is claimed: its interior is an independent nested
 *    statement with its own split, islands and failure-safe abort. Deferred families — `<bind>`
 *    (follow-up) — and bodies carrying an XML comment stay completely untouched, as does anything
 *    the splitter rejects as malformed. Tag eligibility is table-driven by
 *    [io.github.shuora.mybatissqlformatter.dynamic.DynamicTagRegistry].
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
 * Cancellation travels through the plain [FormatProgress] interface, not a platform indicator. The
 * real Document is never written in this plan phase; canceling before a chunk, inside a detached
 * island command, or before dynamic reassembly leaves the source bytes and undo stack unchanged.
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

    /** Reformats every claimed SQL island in [text] with the default XML indent size and no progress. */
    fun formatMapper(text: String, style: SqlCodeStyle): String =
        formatMapper(text, style, DEFAULT_INDENT_SIZE, FormatProgress.NONE)

    /**
     * [indentSize] is the XML indent size passed down for boundary-tag layout; tag whitespace
     * follows XML nesting (ADR-0016 §"Boundary layout"), SQL island whitespace follows the SQL style.
     */
    fun formatMapper(text: String, style: SqlCodeStyle, indentSize: Int): String =
        formatMapper(text, style, indentSize, FormatProgress.NONE)

    /** Progress-only overload for #30 tests; SQL island layout uses the default XML indent size. */
    fun formatMapper(text: String, style: SqlCodeStyle, progress: FormatProgress): String =
        formatMapper(text, style, DEFAULT_INDENT_SIZE, progress)

    /**
     * Reformats every claimed SQL island in [text], returning the reassembled mapper text.
     * Statements the Layer does not claim, and every failure path, keep their source bytes.
     */
    fun formatMapper(
        text: String,
        style: SqlCodeStyle,
        indentSize: Int,
        progress: FormatProgress,
    ): String {
        val (regions, splits, kinds) = FormatPerfTracer.measure("SQL_SCAN") {
            val collected = collectRegions(text)
            val split = collected.map { DynamicStatementSplitter.split(it.body) }
            Triple(collected, split, split.map { classify(it) })
        }
        val pure = regions.indices.filter { !regions[it].selfClosing && kinds[it] == BodyKind.Pure }
        val islandRegions = pure.filter { regions[it].tagName != "sql" }
        val fragmentRegions = pure.filter { regions[it].tagName == "sql" }
        val reformed = arrayOfNulls<String>(regions.size)

        progress.setPhase(PHASE_SQL_ISLANDS)
        progress.checkCancelled()
        reformPureIslands(regions, islandRegions, reformed, style, progress)
        if (fragmentRegions.isNotEmpty()) {
            fragmentRegions.forEachIndexed { k, index ->
                progress.checkCancelled()
                reformed[index] = SqlFragmentReformer.reform(engine, regions[index].body, failureSink)
                progress.update(islandRegions.size + k + 1, pure.size)
            }
        }

        return FormatPerfTracer.measure("SQL_REASSEMBLY") {
            val builder = StringBuilder(text.length)
            var cursor = 0
            regions.forEachIndexed { index, region ->
                builder.append(text, cursor, region.openStart)
                builder.append(text, region.openStart, region.bodyStart)

                val bodyOut = when {
                    region.selfClosing -> ""
                    kinds[index] == BodyKind.Rejected -> {
                        val rejected = splits[index] as SplitResult.Rejected
                        if (rejected.reason == RejectReason.DEFERRED_TAG) {
                            failureSink.onFailure(
                                FailureCategory.DEFERRED_CONTENT,
                                deferredDetail(text, regions[index].bodyStart, rejected),
                            )
                        }
                        region.body
                    }
                    kinds[index] == BodyKind.Dynamic -> {
                        progress.checkCancelled()
                        FormatPerfTracer.measure("DYNAMIC_BODY") {
                            dynamicFormatter.formatBody(region.body, style, indentSize)
                        }
                    }
                    else -> reformed[index] ?: region.body
                }

                builder.append(bodyOut)
                builder.append(region.closeValue)
                cursor = region.closeEnd
            }
            builder.append(text, cursor, text.length)
            builder.toString()
        }
    }

    /**
     * XML-first SQL segment step (#44, ADR-0023 §2): runs on the XML Layer's final tag layout
     * ([xmlText]) and replaces only the opaque SQL text segment of eligible Pure statements.
     *
     * Tag nodes, attributes and inter-element blank lines stay the XML Layer's bytes; this step
     * never opens, closes or moves a tag. A Pure segment is reformatted through the shared island
     * pipeline and then equal-shifted to its Base Column: the parent element's line indentation in
     * the XML-layer result plus one XML indent unit from [xmlStyle]. Every non-blank line of the
     * reformatted segment receives the same Base Column prefix; the step does not recompute
     * per-line indentation.
     *
     * Statements carrying a boundary tag, an opaque part or a nested statement keep the XML Layer
     * body verbatim: the old statement-level Boundary Layout is not reapplied on this path. The
     * dynamic assembly itself stays in place for #45 to delete; it is simply no longer reached by
     * the XML-first seam.
     *
     * @param xmlText mapper text after the XML Layer laid out the tags.
     * @param sourceText original mapper text the XML Layer ran on; the SQL segment reform reads
     *   the source island so a failed shift never rewrites a token.
     */
    fun formatAfterXml(
        xmlText: String,
        sourceText: String,
        style: SqlCodeStyle,
        xmlStyle: XmlCodeStyle,
        progress: FormatProgress,
    ): String {
        val sourceRegions = FormatPerfTracer.measure("SQL_SCAN") { collectRegions(sourceText) }
        val targetRegions = collectRegions(xmlText)

        data class Aligned(val target: Region, val source: Region?, val split: SplitResult)
        val aligned = targetRegions.indices.map { index ->
            val target = targetRegions[index]
            val source = sourceRegions.getOrNull(index)
            Aligned(target, source, DynamicStatementSplitter.split(source?.body ?: target.body))
        }
        val kinds = aligned.map { classify(it.split) }

        aligned.forEachIndexed { index, entry ->
            if (entry.split is SplitResult.Rejected &&
                entry.split.reason == RejectReason.DEFERRED_TAG && entry.source != null
            ) {
                failureSink.onFailure(
                    FailureCategory.DEFERRED_CONTENT,
                    deferredDetail(sourceText, entry.source.bodyStart, entry.split),
                )
            }
        }

        val eligible = aligned.indices.filter {
            !aligned[it].target.selfClosing && kinds[it] == BodyKind.Pure
        }
        val raws = eligible.associateWith { index -> aligned[index].source?.body ?: aligned[index].target.body }
        val reformed = arrayOfNulls<String?>(targetRegions.size)

        progress.setPhase(PHASE_SQL_ISLANDS)
        progress.checkCancelled()
        reformSegments(eligible, raws, reformed, style, progress)

        return FormatPerfTracer.measure("SQL_REASSEMBLY") {
            val builder = StringBuilder(xmlText.length)
            var cursor = 0
            aligned.forEachIndexed { index, entry ->
                builder.append(xmlText, cursor, entry.target.openStart)
                builder.append(xmlText, entry.target.openStart, entry.target.bodyStart)

                val raw = raws[index] ?: entry.target.body
                val newBody = when {
                    entry.target.selfClosing -> ""
                    kinds[index] != BodyKind.Pure -> entry.target.body
                    raw.isBlank() -> entry.target.body
                    else -> {
                        val reformedIsland = reformed[index]
                        when {
                            reformedIsland == null -> entry.target.body
                            sqlUnchanged(raw, reformedIsland) -> entry.target.body
                            else -> shiftToBase(reformedIsland, entry.target, xmlText, xmlStyle)
                        }
                    }
                }

                builder.append(newBody)
                builder.append(xmlText, entry.target.bodyEnd, entry.target.closeEnd)
                cursor = entry.target.closeEnd
            }
            builder.append(xmlText, cursor, xmlText.length)
            // The reformed segment is rebuilt on LF; the mapper keeps the document's own dominant
            // EOL (ADR-0012 §"EOL preservation"), so normalize the assembled text back to it.
            val eol = if (sourceText.contains("\r\n")) "\r\n" else "\n"
            builder.toString().replace("\r\n", "\n").replace("\n", eol)
        }
    }

    /**
     * Reform the eligible Pure segments, aligned to their source island raw text in [raws]. The
     * #44 XML-first segment route sends every eligible tag through the shared island reform; the
     * legacy synthetic `SELECT ... FROM dual` fragment wrapper survives only on the old direct
     * orchestrator and is not reached by this reversal path.
     */
    private fun reformSegments(
        eligible: List<Int>,
        raws: Map<Int, String>,
        reformed: Array<String?>,
        style: SqlCodeStyle,
        progress: FormatProgress,
    ) {
        if (eligible.isEmpty()) return
        when (engine) {
            is BatchedSqlIslandEngine -> {
                eligible.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                    progress.checkCancelled()
                    val chunkRaws = chunk.map { raws.getValue(it) }
                    val chunkReformed = SqlIslandReformer.reformBatch(engine, chunkRaws, style, failureSink)
                    check(chunkReformed.size == chunk.size) {
                        "batch returned ${chunkReformed.size} reforms for ${chunk.size} islands"
                    }
                    chunk.forEachIndexed { k, index -> reformed[index] = chunkReformed[k] }
                    progress.update(eligible.size, eligible.size)
                }
            }

            else -> eligible.forEachIndexed { k, index ->
                progress.checkCancelled()
                reformed[index] = SqlIslandReformer.reform(engine, raws.getValue(index), style, failureSink)
                progress.update(eligible.size, eligible.size)
            }
        }
    }

    /**
     * Equal-shift one reformatted segment to its Base Column: parent element indentation in
     * [xmlText] plus one XML indent unit. Blank lines stay blank; every non-blank line keeps the
     * segment's own text after its source leading gap is dropped, then receives the Base Column.
     */
    private fun shiftToBase(reformed: String, target: Region, xmlText: String, xmlStyle: XmlCodeStyle): String {
        val parentIndent = lineIndentBefore(xmlText, target.openStart)
        val base = parentIndent + xmlStyle.indentUnit()
        val lines = reformed.replace("\r\n", "\n").split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        val sql = lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else base + line.trimStart()
        }
        return "\n" + sql + "\n" + parentIndent
    }

    /**
     * True when the island differs only in its shared leading indentation (and edge blank lines):
     * the SQL formatter left the statement itself unchanged, so the segment keeps the source body
     * rather than being re-indented onto the Base Column. This mirrors the recording truth's
     * unchanged-island decision (ADR-0023 §3, recording pipeline `formatPureBody`).
     */
    private fun sqlUnchanged(raw: String, reformed: String): Boolean {
        val normalize: (String) -> String = { text ->
            stripCommonIndent(text.replace("\r\n", "\n")).trim()
        }
        return normalize(raw) == normalize(reformed)
    }

    private fun stripCommonIndent(text: String): String {
        val lines = text.split("\n")
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return text
        val common = nonBlank.minOf { leadingSpaces(it) }
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else line.drop(common.coerceAtMost(leadingSpaces(line)))
        }
    }

    private fun leadingSpaces(s: String): Int = s.takeWhile { it == ' ' }.length

    private fun lineIndentBefore(text: String, offset: Int): String {
        val safeOffset = offset.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', (safeOffset - 1).coerceAtLeast(0)).let {
            if (it < 0) 0 else it + 1
        }
        val lineEnd = text.indexOf('\n', safeOffset).let { if (it < 0) text.length else it }
        return text.substring(lineStart, lineEnd).takeWhile { it == ' ' || it == '\t' }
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

    /**
     * Strict body pipeline: returns `null` on any rejected split, unavailable or failed island,
     * or failed nested SQL-bearing statement, instead of the original body. Shared by the
     * nested-statement closure supplied to [DynamicStatementFormatter].
     */
    private fun formatStatementBodyStrict(body: String, style: SqlCodeStyle, indentSize: Int): String? {
        val split = DynamicStatementSplitter.split(body)
        if (split is SplitResult.Rejected) {
            if (split.reason == RejectReason.DEFERRED_TAG) {
                failureSink.onFailure(
                    FailureCategory.DEFERRED_CONTENT,
                    nestedDeferredDetail(split),
                )
            }
            return null
        }
        val parts = (split as SplitResult.Parts).parts
        val hasClaimedMarkup = parts.any {
            it is BoundaryTagPart || it is OpaquePart || it is NestedStatementPart
        }
        if (!hasClaimedMarkup) {
            return SqlIslandReformer.reform(engine, body, style, failureSink)
        }
        return dynamicFormatter.formatBodyOrNull(body, style, indentSize)
    }

    private fun reformPureIslands(
        regions: List<Region>,
        eligible: List<Int>,
        reformed: Array<String?>,
        style: SqlCodeStyle,
        progress: FormatProgress,
    ) {
        if (eligible.isEmpty()) return

        when (engine) {
            is BatchedSqlIslandEngine -> {
                var done = 0
                eligible.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                    progress.checkCancelled()
                    val raws = chunk.map { regions[it].body }
                    val chunkReformed = SqlIslandReformer.reformBatch(engine, raws, style, failureSink)
                    check(chunkReformed.size == chunk.size) {
                        "batch returned ${chunkReformed.size} reforms for ${chunk.size} islands"
                    }
                    chunk.forEachIndexed { k, regionIndex ->
                        reformed[regionIndex] = chunkReformed[k]
                    }
                    done += chunk.size
                    progress.update(done, eligible.size)
                }
            }

            else -> eligible.forEachIndexed { k, regionIndex ->
                progress.checkCancelled()
                reformed[regionIndex] =
                    SqlIslandReformer.reform(engine, regions[regionIndex].body, style, failureSink)
                progress.update(k + 1, eligible.size)
            }
        }
    }

    private fun classify(split: SplitResult): BodyKind = when (split) {
        is SplitResult.Rejected -> BodyKind.Rejected
        is SplitResult.Parts ->
            if (split.parts.any {
                    it is BoundaryTagPart || it is OpaquePart || it is NestedStatementPart
                }
            ) BodyKind.Dynamic
            else BodyKind.Pure
    }

    /**
     * Detail for a top-level deferred statement: tag name + 1-based mapper line derived from the
     * region body start and the splitter's body-relative tag offset.
     */
    private fun deferredDetail(text: String, bodyStart: Int, rejected: SplitResult.Rejected): String {
        val tag = rejected.tagName?.let { "<$it>" } ?: "deferred markup"
        val loc = if (rejected.offset >= 0) {
            val offset = (bodyStart + rejected.offset).coerceIn(0, text.length)
            val line = text.substring(0, offset).count { it == '\n' } + 1
            " at mapper line $line"
        } else {
            ""
        }
        return "unsupported deferred dynamic content $tag$loc; the statement was left unchanged."
    }

    /** Detail for a deferred nested statement: the nested body has no mapper-level line, so the offset locates it. */
    private fun nestedDeferredDetail(rejected: SplitResult.Rejected): String {
        val tag = rejected.tagName?.let { "<$it>" } ?: "deferred markup"
        val loc = if (rejected.offset >= 0) " at nested statement offset ${rejected.offset}" else ""
        return "unsupported deferred dynamic content $tag$loc; the nested statement was left unchanged."
    }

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
                    selfClosing = true,
                    tagName = match.groupValues[1].lowercase(),
                )
                cursor = next
                continue
            }

            val tagName = match.groupValues[1].lowercase()
            val closeTag = closeTagRegex(tagName).find(text, match.range.last + 1) ?: break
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
                selfClosing = false,
                tagName = tagName,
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
        val selfClosing: Boolean,
        val tagName: String,
    )

    private enum class BodyKind { Pure, Dynamic, Rejected }

    private fun closeTagRegex(name: String): Regex =
        CLOSE_TAG_REGEXES[name]
            ?: Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)

    private companion object {
        const val DEFAULT_INDENT_SIZE = 4
        private const val BATCH_CHUNK_SIZE = 8
        private const val PHASE_SQL_ISLANDS = "Formatting SQL islands"

        private val STATEMENT_OPEN = Regex(
            """<(select|insert|update|delete|sql)\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )

        private val CLOSE_TAG_REGEXES: Map<String, Regex> =
            listOf("select", "insert", "update", "delete", "sql").associateWith { tag ->
                Regex("</$tag\\s*>", RegexOption.IGNORE_CASE)
            }
    }
}
