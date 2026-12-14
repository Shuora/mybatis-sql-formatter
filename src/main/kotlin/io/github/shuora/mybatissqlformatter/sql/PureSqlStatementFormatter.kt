package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * SQL Layer after the XML Layer laid out the final tag layout (ADR-0023 §2, spec #42 §"切分只按 XML 结构").
 *
 * The seam runs on the XML Layer's result and replaces only opaque SQL text segments; it never
 * opens, closes or moves a tag, and never classifies a tag by name. Inside every Statement
 * Element (`<select>` / `<insert>` / `<update>` / `<delete>` / `<sql>`) and every nested element
 * (including `<selectKey>` and any dynamic tag), carving is purely structural:
 *
 *  * each non-blank text node is one SQL island; child element boundaries are island boundaries;
 *  * elements, XML comments and CDATA sections are recursed as XML structure, their slices stay
 *    byte-for-byte; CDATA interior and comment text never reach the SQL engine;
 *  * the island's Base Column is the parent element's line indentation plus one XML indent unit;
 *    when the island's head shares the open tag's line, its current head column is the base
 *    instead (spec #42 §"列规则"). The reformed island keeps its own relative indentation and is
 *    equal-shifted as a block; per-line indentation is never recomputed.
 *
 * Failure stays isolated to one segment: an unavailable engine, an engine throwable, a token-anchor
 * backfill failure or a placeholder round-trip failure leaves that segment's XML Layer slice
 * untouched; the sibling segments of the same statement are still reformed. Each degradation is
 * recorded on the injected [FailureSink] without changing the layer's return.
 *
 * The only collaborator is the injected engine; inputs and outputs are plain strings and immutable
 * style snapshots. The shared one-island [formatBody] seam covers the Pure SQL baseline tests;
 * the XML-first mapper entry is [formatAfterXml].
 */
class PureSqlStatementFormatter(
    private val engine: SqlIslandEngine,
    private val failureSink: FailureSink = FailureSink.NONE,
) {

    /** Reform one extracted Pure SQL [body] through the shared island pipeline; the caller keeps any `null`. */
    fun formatBody(body: String, style: SqlCodeStyle): String =
        SqlIslandReformer.reform(engine, body, style, failureSink) ?: body

    /**
     * XML-first SQL segment step over the whole Document (the legacy WholeFile delegation).
     *
     * @see formatAfterXml
     */
    fun formatAfterXml(
        xmlText: String,
        sourceText: String,
        style: SqlCodeStyle,
        xmlStyle: XmlCodeStyle,
        progress: FormatProgress,
    ): String = formatAfterXml(xmlText, sourceText, style, xmlStyle, progress, FormattingScope.WholeFile)

    /**
     * XML-first SQL segment step: runs on the XML Layer's final tag layout ([xmlText]) and replaces
     * only the opaque SQL text segment of eligible statements. Tag nodes, attributes and
     * inter-element blank lines stay the XML Layer's bytes.
     *
     * Under a [FormattingScope.Regions] scope (issue #50, spec #49 §3) each statement region is
     * attributed to its owning top-level element by stable [io.github.shuora.mybatissqlformatter.selection.ElementKey],
     * re-resolved against [xmlText] after the XML Layer changed offsets — original offsets are never
     * reused for filtering. Islands owned by an out-of-scope element are copied verbatim; only
     * in-scope islands reach the engine. The Base Column is still derived from the parent element's
     * line indentation in [xmlText] plus one XML indent unit.
     *
     * @param xmlText mapper text after the XML Layer laid out the tags.
     * @param sourceText original mapper text the XML Layer ran on; the segment reform reads the
     *   source island so a failed shift never rewrites a token.
     * @param scope shared Formatting Scope resolved before any formatter ran.
     */
    internal fun formatAfterXml(
        xmlText: String,
        sourceText: String,
        style: SqlCodeStyle,
        xmlStyle: XmlCodeStyle,
        progress: FormatProgress,
        scope: FormattingScope,
    ): String {
        val sourceRegions = FormatPerfTracer.measure("SQL_SCAN") { collectRegions(sourceText) }
        val targetRegions = collectRegions(xmlText)
        val scopeRanges = FormatPerfTracer.measure("SQL_SCOPE_FILTER") { resolveScopeRanges(xmlText, scope) }

        var segmentOffset = 0
        val plans = targetRegions.indices.map { index ->
            val target = targetRegions[index]
            val plan = if (inScope(target, scope, scopeRanges)) {
                alignRegion(
                    target = target,
                    source = sourceRegions.getOrNull(index),
                    xmlText = xmlText,
                    sourceText = sourceText,
                    segmentOffset = segmentOffset,
                )
            } else {
                // Out-of-scope statement: keep the XML Layer's body verbatim and offer no island
                // to the engine. Source-region alignment by index is still positional across plans.
                RegionPlan(target, emptyList(), null, segmentOffset)
            }
            segmentOffset += plan.segments.size
            plan
        }
        val segments = plans.flatMap { it.segments }
        val raws = segments.map { it.sourceRaw }
        val reformed = arrayOfNulls<String?>(segments.size)

        progress.setPhase(PHASE_SQL_ISLANDS)
        progress.checkCancelled()
        reformSegments(plans, segments, reformed, style, progress)

        return FormatPerfTracer.measure("SQL_REASSEMBLY") {
            val builder = StringBuilder(xmlText.length)
            var cursor = 0
            plans.forEachIndexed { index, plan ->
                val target = plan.target
                builder.append(xmlText, cursor, target.openStart)
                builder.append(xmlText, target.openStart, target.bodyStart)

                val bodyOut = when {
                    target.selfClosing -> ""
                    plan.nodes == null -> target.body
                    else -> rebuildBody(plan, segments, reformed, xmlText, xmlStyle)
                }

                builder.append(bodyOut)
                builder.append(xmlText, target.bodyEnd, target.closeEnd)
                cursor = target.closeEnd
            }
            builder.append(xmlText, cursor, xmlText.length)
            // The reformed segment is rebuilt on LF; the mapper keeps the document's own dominant
            // EOL (ADR-0012 §"EOL preservation"), so normalize the assembled text back to it.
            val eol = if (sourceText.contains("\r\n")) "\r\n" else "\n"
            builder.toString().replace("\r\n", "\n").replace("\n", eol)
        }
    }

    /**
     * Resolves the post-XML ranges of the selected top-level elements by stable key. The XML Layer
     * changes indentation and offsets, so filtering on original offsets is forbidden (spec #49 §3);
     * an element that cannot be re-located is reported and its islands are kept verbatim.
     */
    private fun resolveScopeRanges(xmlText: String, scope: FormattingScope): List<IntRange> {
        if (scope !is FormattingScope.Regions) return emptyList()
        val postElements = MapperTopLevelElements.parse(xmlText) ?: return emptyList()
        return scope.elements.mapNotNull { selected ->
            val match = MapperTopLevelElements.findByKey(postElements, selected.key)
            if (match == null) {
                failureSink.onFailure(
                    FailureCategory.BACKFILL_MISMATCH,
                    "selection element '${selected.key.name}' id='${selected.key.id ?: "-"}' could not be " +
                        "re-located after the XML Layer; its SQL islands are kept verbatim.",
                )
                null
            } else {
                match.openStart until match.end
            }
        }
    }

    private fun inScope(target: Region, scope: FormattingScope, ranges: List<IntRange>): Boolean =
        scope is FormattingScope.WholeFile || ranges.any { it.contains(target.openStart) }

    // --- Structural plan ---------------------------------------------------------------

    private data class Segment(
        val tStart: Int,
        val tEnd: Int,
        val sourceRaw: String,
        val parentOpenT: Int,
        val ownerOpenT: Int,
        val followedBySibling: Boolean,
    )

    private sealed class PlanNode {
        data class Markup(val tStart: Int, val tEnd: Int) : PlanNode()
        data class Ref(val segmentIndex: Int) : PlanNode()
    }

    private class RegionPlan(
        val target: Region,
        val segments: List<Segment>,
        val nodes: List<PlanNode>?,
        val segmentOffset: Int,
    )

    private class Aligned(val nodes: List<PlanNode>, val segments: List<Segment>)

    private fun alignRegion(
        target: Region,
        source: Region?,
        xmlText: String,
        sourceText: String,
        segmentOffset: Int,
    ): RegionPlan {
        if (source == null) return RegionPlan(target, emptyList(), null, segmentOffset)
        val sourceTree = parseBody(source.body, source.bodyStart) ?: return RegionPlan(target, emptyList(), null, segmentOffset)
        val targetTree = parseBody(target.body, target.bodyStart) ?: return RegionPlan(target, emptyList(), null, segmentOffset)
        val aligned = alignNodes(
            sourceTree,
            targetTree,
            sourceText,
            xmlText,
            target.openStart,
            target.openStart,
        ) ?: return RegionPlan(target, emptyList(), null, segmentOffset)
        return RegionPlan(target, aligned.segments, aligned.nodes, segmentOffset)
    }

    private fun alignNodes(
        sourceNodes: List<SideNode>,
        targetNodes: List<SideNode>,
        sourceText: String,
        targetText: String,
        parentOpenT: Int,
        ownerOpenT: Int,
    ): Aligned? {
        val sourceSemantic = sourceNodes.filterNot { it is SideNode.Text && !it.nonblank }
        val targetSemantic = targetNodes.filterNot { it is SideNode.Text && !it.nonblank }
        if (sourceSemantic.size != targetSemantic.size) return null
        val nodes = mutableListOf<PlanNode>()
        val segments = mutableListOf<Segment>()
        var semanticIndex = 0
        for (targetNode in targetNodes) {
            if (targetNode is SideNode.Text && !targetNode.nonblank) {
                nodes += PlanNode.Markup(targetNode.range.first, targetNode.range.last + 1)
                continue
            }
            val s = sourceSemantic[semanticIndex]
            val t = targetSemantic[semanticIndex]
            when {
                s is SideNode.Text && t is SideNode.Text -> {
                    if (!t.nonblank) return null
                    val raw = sourceText.substring(s.range.first, s.range.last + 1)
                    val segment = Segment(
                        tStart = t.range.first,
                        tEnd = t.range.last + 1,
                        sourceRaw = raw,
                        parentOpenT = parentOpenT,
                        ownerOpenT = ownerOpenT,
                        followedBySibling = semanticIndex + 1 < sourceSemantic.size,
                    )
                    segments += segment
                    nodes += PlanNode.Ref(segments.size - 1)
                }

                s is SideNode.Elem && t is SideNode.Elem -> {
                    if (!s.name.equals(t.name, ignoreCase = true)) return null
                    val children = alignNodes(
                        s.children ?: emptyList(),
                        t.children ?: emptyList(),
                        sourceText,
                        targetText,
                        t.openFirst,
                        t.openFirst,
                    ) ?: return null
                    val childSegmentBase = segments.size
                    segments += children.segments
                    nodes += PlanNode.Markup(t.openFirst, t.openEnd)
                    nodes += children.nodes.map { node ->
                        if (node is PlanNode.Ref) PlanNode.Ref(childSegmentBase + node.segmentIndex) else node
                    }
                    nodes += PlanNode.Markup(t.closeFirst, t.closeEnd)
                }

                s is SideNode.Markup && t is SideNode.Markup -> {
                    nodes += PlanNode.Markup(t.range.first, t.range.last + 1)
                }

                else -> return null
            }
            semanticIndex++
        }
        return Aligned(nodes, segments)
    }

    private fun rebuildBody(
        plan: RegionPlan,
        segments: List<Segment>,
        reformed: Array<String?>,
        xmlText: String,
        xmlStyle: XmlCodeStyle,
    ): String {
        val builder = StringBuilder()
        plan.nodes!!.forEach { node ->
            when (node) {
                is PlanNode.Markup -> builder.append(xmlText, node.tStart, node.tEnd)
                is PlanNode.Ref -> {
                    val globalIndex = plan.segmentOffset + node.segmentIndex
                    val segment = segments[globalIndex]
                    val reformedIsland = reformed[globalIndex]
                    val targetSlice = xmlText.substring(segment.tStart, segment.tEnd)
                    val replacement = when {
                        reformedIsland == null -> targetSlice
                        // An island the engine left semantically untouched keeps the XML Layer's
                        // boundary placement (open/close tag and inline-tail ownership, per #44),
                        // but its continuation lines must keep the SQL Layer's relative indentation
                        // instead of the XML text-node layout: deferring the whole slice would
                        // flatten that indent on the second pass and break f(f(x)) == f(x) for an
                        // island that was reformed on the first pass (issue #51, ADR-0023 §3).
                        isEngineUntouched(segment.sourceRaw, reformedIsland) ->
                            preserveXmlBoundariesWithRelativeContinuation(targetSlice, segment.sourceRaw)
                        else -> shiftSegment(
                            SqlIslandReformer.normalizeIslandForEngine(reformedIsland),
                            segment,
                            xmlText,
                            xmlStyle,
                        )
                    }
                    builder.append(replacement)
                }
            }
        }
        return builder.toString()
    }

    // --- Island reform batch -----------------------------------------------------------

    /**
     * Splits one statement element's ordered segments into statement units. A segment that opens a
     * SQL statement starts a new unit: structural carving keeps a nested statement element's text
     * inside the enclosing element's segment list, and handing two statements to the engine as one
     * input would make the formatter parse them as a single statement (issue #55).
     */
    private fun statementGroups(indexes: List<Int>, segments: List<Segment>): List<List<Int>> {
        if (indexes.isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<Int>>()
        indexes.forEach { index ->
            if (groups.isEmpty() || SqlIslandReformer.startsStatement(segments[index].sourceRaw)) {
                groups += mutableListOf(index)
            } else {
                groups.last() += index
            }
        }
        return groups
    }

    /**
     * Reform every in-scope statement in document order (issue #30 chunking, issue #55 statement
     * context). The statement — not the island — is the unit handed to the engine: a statement body
     * split by boundary tags (`<include/>` in the select list, `<if>` inside the FROM clause) only
     * gives the formatter fragments, and the platform formatter leaves a fragment byte-identical.
     * [SqlIslandReformer.reformStatements] assembles the islands back into statement text and splits
     * the result per island, so one engine input still produces one reform per island.
     */
    private fun reformSegments(
        plans: List<RegionPlan>,
        segments: List<Segment>,
        reformed: Array<String?>,
        style: SqlCodeStyle,
        progress: FormatProgress,
    ) {
        val statements = plans.flatMap { plan ->
            statementGroups(plan.segments.indices.map { plan.segmentOffset + it }, segments)
        }
        if (statements.isEmpty()) return
        val statementRaws = statements.map { indexes -> indexes.map { segments[it].sourceRaw } }
        val results = SqlIslandReformer.reformStatements(
            engine = engine,
            statements = statementRaws,
            style = style,
            sink = failureSink,
            checkpoint = { progress.checkCancelled() },
        )
        var done = 0
        statements.forEachIndexed { index, indexes ->
            // Issue #55: the statement is the engine unit, so cancellation is observed once per
            // statement after its engine call — the platform batch inside the call cannot be
            // interrupted, and the checkpoint keeps a cancel-during-format run from writing.
            progress.checkCancelled()
            val statementResults = results[index]
            check(statementResults.size == indexes.size) {
                "reformer returned ${statementResults.size} islands for a ${indexes.size}-island statement"
            }
            indexes.forEachIndexed { k, segmentIndex -> reformed[segmentIndex] = statementResults[k] }
            done += indexes.size
            progress.update(done, segments.size)
        }
    }

    /**
     * Equal-shift one reformatted segment to its Base Column (ADR-0023 §3, spec #49 §4, issue #51).
     * The segment is translated as one block: the first line lands on the Base Column, and every
     * non-blank continuation line keeps the relative indentation the SQL formatter itself emitted.
     * The old per-line `trimStart` flattened the subquery / `CASE` nesting onto the Base Column;
     * continuation leading gaps are now copied verbatim on top of the equal Base Column prefix.
     *
     * First-line ownership is unchanged: a segment that shares the open tag's line keeps that
     * shared leading context on its first line, and that head-inline first line receives the single
     * left-trim that lets it follow the open tag / preceding content; an own-line first line keeps
     * the old Base Column placement. Blank lines stay blank. The trailing gap belongs to the
     * following sibling tag: a sibling keeps the XML Layer's one-level-deep indent, while the
     * closing tag keeps the parent indent. Inline-only tail whitespace is copied from the target
     * slice. The Base Column indent unit comes from the [XmlCodeStyle] snapshot; continuation gaps
     * are the SQL formatter's own bytes and are not converted from tab to space or back.
     */
    private fun shiftSegment(reformed: String, segment: Segment, xmlText: String, xmlStyle: XmlCodeStyle): String {
        val parentIndent = lineIndentBefore(xmlText, segment.parentOpenT)
        val headInline = sharesLineAtHead(segment.sourceRaw)
        val tailInline = sharesLineAtTail(segment.sourceRaw)
        val base = if (headInline) {
            inlineBasePrefix(xmlText, segment.tStart, parentIndent, xmlStyle)
        } else {
            parentIndent + xmlStyle.indentUnit()
        }
        val lines = reformed.replace("\r\n", "\n").split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        val sql = lines.mapIndexed { index, line ->
            when {
                line.isBlank() -> ""
                headInline && index == 0 -> line.trimStart()
                index == 0 -> base + line.trimStart()
                else -> base + line
            }
        }.joinToString("\n")
        val targetSlice = xmlText.substring(segment.tStart, segment.tEnd)
        val trailingIndent = if (segment.followedBySibling) parentIndent + xmlStyle.indentUnit() else parentIndent
        val trailingGap = when {
            !tailInline -> "\n$trailingIndent"
            segment.followedBySibling -> trailingWhitespace(targetSlice)
            else -> trailingWhitespace(segment.sourceRaw).filterNot { it == '\n' || it == '\r' }
        }
        return buildString {
            if (!headInline) append("\n")
            append(sql)
            append(trailingGap)
        }
    }

    /**
     * True when the engine left the island byte-for-byte untouched. [SqlIslandReformer.reformOutcome]
     * returns the raw island verbatim when its outcome equals the masked source, so this exact
     * equality identifies that no-op pass. A segment on that pass still keeps the XML Layer
     * boundary ownership, but its already-emitted continuation relative indentation is preserved
     * instead of being flattened by the XML text-node layout (issue #51, ADR-0023 §3).
     */
    private fun isEngineUntouched(raw: String, reformed: String): Boolean = reformed == raw

    /**
     * Rebuild an engine-unchanged island body from the XML Layer target slice: the head line, its
     * Base Column placement and the trailing gap keep the XML Layer ownership established by #44
     * (open-tag sibling indent, closing-tag parent indent, inline tail copied from the target
     * slice). The non-blank continuation lines, however, do not adopt the XML text-node indent;
     * they keep the relative indentation of the SQL text on top of the head's Base Column, so a
     * segment reformed on the first pass and left untouched on the second keeps the same nesting
     * bytes and `f(f(x)) == f(x)` still holds (issue #51, spec #49 §4, ADR-0023 §3).
     */
    private fun preserveXmlBoundariesWithRelativeContinuation(slice: String, raw: String): String {
        val sliceLines = slice.replace("\r\n", "\n").split("\n")
        val rawLines = raw.replace("\r\n", "\n").split("\n")
        val rawRelative = SqlIslandReformer.normalizeIslandForEngine(raw)
            .replace("\r\n", "\n")
            .split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        if (rawRelative.size <= 1) return slice
        val headIndex = sliceLines.indexOfFirst { it.isNotBlank() }
        if (headIndex < 0) return slice
        val baseColumn = sliceLines[headIndex].takeWhile { it == ' ' || it == '\t' }
        val rawContent = rawLines.filter { it.isNotBlank() }.drop(1)
        val continuationRel = rawRelative.drop(1)
            .filter { it.isNotBlank() }
            .map { leadingRun(it) }
        val sliceContinuationCount = sliceLines.count { it.isNotBlank() } - 1
        var relCursor = 0
        var fallbackReported = false
        val rebuilt = sliceLines.mapIndexed { index, line ->
            when {
                line.isBlank() -> line
                index == headIndex -> line
                relCursor >= continuationRel.size || relCursor >= rawContent.size -> {
                    // The XML host swallowed or added a blank/non-blank continuation line, so the
                    // slice and the SQL island no longer align line-by-line. Keep the XML slice line
                    // verbatim (the conservative degrade must not change the output contract), but
                    // expose the count mismatch as an observable diagnostic instead of leaving the
                    // drift invisible (issue #51, N5).
                    if (!fallbackReported) {
                        fallbackReported = true
                        EqualShiftDiagnostics.record(
                            "MSF-EQUAL-SHIFT fallback=continuation-count-mismatch " +
                                "sliceContinuation=$sliceContinuationCount " +
                                "rawContinuation=${continuationRel.size}",
                        )
                    }
                    line
                }
                else -> {
                    val rel = continuationRel[relCursor]
                    val content = rawContent[relCursor].trimStart()
                    relCursor += 1
                    baseColumn + rel + content
                }
            }
        }
        return rebuilt.joinToString("\n")
    }

    private fun leadingRun(text: String): String =
        text.takeWhile { it == ' ' || it == '\t' }

    private fun sharesLineAtHead(raw: String): Boolean =
        raw.takeWhile { it.isWhitespace() }.none { it == '\n' || it == '\r' }

    private fun sharesLineAtTail(raw: String): Boolean =
        raw.reversed().takeWhile { it.isWhitespace() }.none { it == '\n' || it == '\r' }

    private fun trailingWhitespace(text: String): String {
        val lastNonBlank = text.indexOfLast { !it.isWhitespace() }
        return if (lastNonBlank < 0) text else text.substring(lastNonBlank + 1)
    }

    private fun inlineBasePrefix(
        text: String,
        offset: Int,
        parentIndent: String,
        xmlStyle: XmlCodeStyle,
    ): String {
        val lineStart = lineStartOf(text, offset)
        val headColumn = visualColumn(text.substring(lineStart, offset), xmlStyle.tabSize)
        val parentColumn = visualColumn(parentIndent, xmlStyle.tabSize)
        if (headColumn <= parentColumn) return parentIndent + xmlStyle.indentUnit()
        return parentIndent + " ".repeat(headColumn - parentColumn)
    }

    private fun visualColumn(text: String, tabSize: Int): Int {
        val width = tabSize.coerceAtLeast(1)
        var column = 0
        text.forEach { char ->
            column = if (char == '\t') ((column / width) + 1) * width else column + 1
        }
        return column
    }

    private fun lineIndentBefore(text: String, offset: Int): String {
        val safeOffset = offset.coerceIn(0, text.length)
        val lineStart = lineStartOf(text, safeOffset)
        val lineEnd = text.indexOf('\n', safeOffset).let { if (it < 0) text.length else it }
        return text.substring(lineStart, lineEnd).takeWhile { it == ' ' || it == '\t' }
    }

    private fun lineStartOf(text: String, offset: Int): Int {
        val safeOffset = offset.coerceIn(0, text.length)
        return text.lastIndexOf('\n', (safeOffset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
    }

    // --- Plain-text region scan --------------------------------------------------------

    private fun collectRegions(text: String): List<Region> {
        val regions = mutableListOf<Region>()
        var cursor = 0
        while (cursor < text.length) {
            val match = STATEMENT_OPEN.find(text, cursor) ?: break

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

    // --- Structural body parse (IDE-free, plain text) -----------------------------------

    private sealed class SideNode {
        data class Text(val range: IntRange, val nonblank: Boolean) : SideNode()
        data class Elem(
            val name: String,
            val openFirst: Int,
            val openEnd: Int,
            val closeFirst: Int,
            val closeEnd: Int,
            val children: List<SideNode>?,
        ) : SideNode()
        data class Markup(val range: IntRange) : SideNode()
    }

    private fun parseBody(body: String, bodyBase: Int): List<SideNode>? =
        parseSide(body, bodyBase) { rel -> bodyBase + rel }

    private fun parseSide(body: String, base: Int, abs: (Int) -> Int): List<SideNode>? {
        val nodes = mutableListOf<SideNode>()
        var i = 0
        while (i < body.length) {
            when {
                body.startsWith("<!--", i) -> {
                    val end = body.indexOf("-->", i)
                    if (end < 0) return null
                    nodes += SideNode.Markup(IntRange(abs(i), abs(end + 3 - 1)))
                    i = end + 3
                }

                body.startsWith("<![CDATA[", i) -> {
                    val end = body.indexOf("]]>", i)
                    if (end < 0) return null
                    nodes += SideNode.Markup(IntRange(abs(i), abs(end + 3 - 1)))
                    i = end + 3
                }

                body.startsWith("</", i) -> {
                    val gt = body.indexOf('>', i)
                    if (gt < 0) return null
                    nodes += SideNode.Markup(IntRange(abs(i), abs(gt)))
                    i = gt + 1
                }

                body.startsWith("<", i) -> {
                    val match = OPEN_TAG.find(body, i) ?: return null
                    if (match.range.first != i) return null
                    val tagName = match.groupValues[1]
                    val openEndRel = match.range.last + 1
                    if (match.value.endsWith("/>")) {
                        nodes += SideNode.Markup(IntRange(abs(i), abs(match.range.last)))
                        i = openEndRel
                        continue
                    }
                    val close = matchClose(body, tagName, openEndRel) ?: return null
                    val childrenBody = body.substring(openEndRel, close.first)
                    val children = parseSide(childrenBody, base + openEndRel) { rel -> base + openEndRel + rel }
                        ?: return null
                    nodes += SideNode.Elem(
                        name = tagName,
                        openFirst = abs(i),
                        openEnd = abs(openEndRel),
                        closeFirst = abs(close.first),
                        closeEnd = abs(close.second + 1),
                        children = children,
                    )
                    i = close.second + 1
                }

                else -> {
                    val lt = body.indexOf('<', i)
                    val end = if (lt < 0) body.length else lt
                    val slice = body.substring(i, end)
                    nodes += SideNode.Text(
                        range = IntRange(abs(i), abs(end - 1)),
                        nonblank = slice.isNotBlank(),
                    )
                    i = end
                }
            }
        }
        return nodes
    }

    private fun matchClose(body: String, tagName: String, from: Int): Pair<Int, Int>? {
        var depth = 1
        var cursor = from
        val closeRegex = Regex("</" + Regex.escape(tagName) + """\s*>""", RegexOption.IGNORE_CASE)
        val openRegex = Regex("<" + Regex.escape(tagName) + """\b[^>]*>""", RegexOption.IGNORE_CASE)
        while (cursor < body.length) {
            val close = closeRegex.find(body, cursor) ?: return null
            val open = openRegex.find(body, cursor)
            if (open == null || close.range.first < open.range.first) {
                depth--
                if (depth == 0) return close.range.first to close.range.last
                cursor = close.range.last + 1
            } else {
                depth++
                cursor = open.range.last + 1
            }
        }
        return null
    }

    private companion object {
        private const val PHASE_SQL_ISLANDS = "Formatting SQL islands"

        private val STATEMENT_OPEN = Regex(
            """<(select|insert|update|delete|sql)\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )

        private val OPEN_TAG = Regex("""<([A-Za-z_][\w:.-]*)([^>]*?)(/?)>""", RegexOption.IGNORE_CASE)

        private fun closeTagRegex(name: String): Regex =
            Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)
    }
}
