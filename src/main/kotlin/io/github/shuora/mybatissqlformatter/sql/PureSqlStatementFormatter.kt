package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.compat.countCompat
import io.github.shuora.mybatissqlformatter.compat.mapIndexedCompat
import io.github.shuora.mybatissqlformatter.compat.flatMapIndexedCompat
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureDescriptions
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlTagScan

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
    /**
     * Ticket #67 observability: called once per in-scope Statement Element with the layout path
     * actually taken — [StatementLayoutPath.PLATFORM_WHOLE_STATEMENT] or the own-rule fallback
     * with its reason. Defaults to a no-op; tests and debug hooks inject a collector.
     */
    private val statementOutcomeSink: (StatementLayoutOutcome) -> Unit = {},
) {

    /** Which path laid out one Statement Element body (spec #64 / ticket #67). */
    sealed class StatementLayoutPath {
        object PLATFORM_WHOLE_STATEMENT : StatementLayoutPath()
        object OWN_RULE_FALLBACK : StatementLayoutPath()
        object ISLAND_PRESERVED : StatementLayoutPath()
    }

    data class StatementLayoutOutcome(
        val path: StatementLayoutPath,
        /** Why the statement fell back; `null` on the main path. */
        val fallbackReason: String? = null,
    )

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
        val targetRegions = FormatPerfTracer.measure("SQL_SCAN_TARGET") { collectRegions(xmlText) }
        val scopeRanges = FormatPerfTracer.measure("SQL_SCOPE_FILTER") { resolveScopeRanges(xmlText, scope) }

        progress.setPhase(PHASE_SQL_ISLANDS)
        progress.checkCancelled()
        var segmentOffset = 0
        var includeIndex: SqlIncludeIndex? = null
        val plans = targetRegions.indices.map { index ->
            val target = targetRegions[index]
            val plan = if (!inScope(target, scope, scopeRanges) || target.selfClosing) {
                // Out-of-scope statement: keep the XML Layer's body verbatim and offer no island
                // to the engine. Source-region alignment by index is still positional across plans.
                RegionPlan(target, emptyList(), null, segmentOffset)
            } else {
                // Spec #64 / ticket #65: the main path hands the whole statement to the platform
                // SQL formatter between boundary-tag markers and welds the tags back at the columns
                // the platform chose. A `null` here falls through to the 0.4.x own-rule path below.
                val source = sourceRegions.getOrNull(index)
                val whole = if (engine is WholeStatementSqlEngine) {
                    val fragments = includeIndex ?: SqlIncludeIndex.scan(xmlText).also { includeIndex = it }
                    formatWholeStatement(target, source, xmlText, sourceText, xmlStyle, progress, fragments)
                } else {
                    WholeStatementResult(null, "ENGINE_NOT_WHOLE_STATEMENT")
                }
                if (whole.body != null) {
                    val path = if (whole.preserved) {
                        StatementLayoutPath.ISLAND_PRESERVED
                    } else {
                        StatementLayoutPath.PLATFORM_WHOLE_STATEMENT
                    }
                    statementOutcomeSink(StatementLayoutOutcome(path, whole.reason))
                    RegionPlan(target, emptyList(), null, segmentOffset, wholeBody = whole.body)
                } else {
                    statementOutcomeSink(
                        StatementLayoutOutcome(StatementLayoutPath.OWN_RULE_FALLBACK, whole.reason),
                    )
                    alignRegion(
                        target = target,
                        source = source,
                        xmlText = xmlText,
                        sourceText = sourceText,
                        segmentOffset = segmentOffset,
                    )
                }
            }
            segmentOffset += plan.segments.size
            plan
        }
        val segments = plans.flatMap { it.segments }
        val raws = segments.map { it.sourceRaw }
        val reformed = arrayOfNulls<String?>(segments.size)

        // Issue #58 §7: the Base Column of each statement is resolved *before* the engine call,
        // because the statement layout normaliser needs it as the origin for the column grid.
        val bases = statementBases(plans, segments, xmlText, xmlStyle)
        // Issue #61: per-region grid axis (Base Column + SQL unit) of the statements that were
        // actually laid out on the FROM / JOIN grid; null means the region keeps the XML columns.
        val regionGrids = arrayOfNulls<GridAxis>(plans.size)
        reformSegments(plans, segments, reformed, style, progress, xmlStyle, bases, regionGrids)

        return FormatPerfTracer.measure("SQL_REASSEMBLY") {
            val builder = StringBuilder(xmlText.length)
            var cursor = 0
            for (index in plans.indices) {
                val plan = plans[index]
                val target = plan.target
                builder.append(xmlText, cursor, target.openStart)
                builder.append(xmlText, target.openStart, target.bodyStart)

                val bodyOut = when {
                    target.selfClosing -> ""
                    plan.wholeBody != null -> plan.wholeBody
                    plan.nodes == null -> target.body
                    else -> {
                        val rebuilt = rebuildBody(plan, segments, reformed, xmlText, xmlStyle, bases)
                        val grid = regionGrids[index]
                        if (grid == null) {
                            rebuilt
                        } else {
                            BoundaryTagAligner.align(rebuilt, grid.baseColumn, grid.unit, xmlStyle.tabSize)
                        }
                    }
                }

                builder.append(bodyOut)
                builder.append(xmlText, target.bodyEnd, target.closeEnd)
                cursor = target.closeEnd
            }
            builder.append(xmlText, cursor, xmlText.length)
            // The reformed segment is rebuilt on LF; the mapper keeps the document's own dominant
            // EOL (ADR-0012 §"EOL preservation"), so normalize the assembled text back to it.
            val eol = if (sourceText.contains("\r\n")) "\r\n" else "\n"
            FormatPerfTracer.measure("SQL_EOL_NORMALIZE") {
                val assembled = builder.toString()
                if (eol == "\n" && !assembled.contains("\r\n")) {
                    assembled
                } else {
                    assembled.replace("\r\n", "\n").replace("\n", eol)
                }
            }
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
        /** Punctuation the container tag supplies before this island at run time (issue #58 §C). */
        val punctPrefix: String = "",
        /** Punctuation the container tag supplies after this island at run time. */
        val punctSuffix: String = "",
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
        /** Ticket #65: body already laid out by the platform whole-statement path; segments stay empty. */
        val wholeBody: String? = null,
    )

    /**
     * Spec #64 / ticket #65 main path: hand the whole statement body to the platform SQL formatter
     * with every boundary tag replaced by a comment marker, then weld the tags back at the columns
     * and line breaks the platform chose. Returns the rebuilt body (absolute columns, XML Layer
     * boundaries), or `null` when the statement must take the 0.4.x own-rule fallback: unsupported
     * body structure, formatter unavailable / threw, marker inventory broken, output unchanged, or
     * an entity round-trip mismatch.
     */
    private class WholeStatementResult(
        val body: String?,
        val reason: String? = null,
        /** True when the body is the untouched XML slice after a placeholder/entity restore failure. */
        val preserved: Boolean = false,
    )

    private fun formatWholeStatement(
        target: Region,
        source: Region?,
        xmlText: String,
        sourceText: String,
        xmlStyle: XmlCodeStyle,
        progress: FormatProgress,
        fragments: SqlIncludeIndex,
    ): WholeStatementResult {
        // Tag layout (own line vs inline, blank gaps) comes from the XML Layer's result; SQL text
        // content comes from the statement's source body, because the XML Layer may wrap a long
        // single-line SQL leaf at its margin. Merging the two keeps marker placement faithful to
        // the XML layout without feeding the XML wrap artifact to the SQL formatter.
        val layoutBody = source?.let { composeLayoutBody(it, target, sourceText, xmlText) } ?: target.body
        val model = FormatPerfTracer.measure("SQL_LAYOUT_BUILD") {
            PlatformStatementLayout.build(layoutBody, fragments)
        } ?: return WholeStatementResult(null, "UNSUPPORTED_BODY")
        progress.checkCancelled()
        val outcome = try {
            engine.formatIsland(model.engineText)
        } catch (t: Throwable) {
            failureSink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return WholeStatementResult(null, "ENGINE_THREW")
        }
        if (outcome !is SqlIslandOutcome.Available) {
            val reason = (outcome as? SqlIslandOutcome.Unavailable)?.reason ?: "ENGINE_UNAVAILABLE"
            return WholeStatementResult(null, reason)
        }
        val parentIndent = lineIndentBefore(xmlText, target.openStart)
        val baseIndent = parentIndent + xmlStyle.indentUnit()
        val welded = when (
            val result = FormatPerfTracer.measure("SQL_LAYOUT_WELD") {
                PlatformStatementLayout.weld(model, outcome.formattedText, xmlStyle.tabSize, baseIndent)
            }
        ) {
            is PlatformStatementLayout.WeldResult.Adopted -> result.body
            is PlatformStatementLayout.WeldResult.Rejected -> return WholeStatementResult(null, result.reason)
            is PlatformStatementLayout.WeldResult.RestoreFailed -> {
                // Spec #64 / ticket #67: placeholder / entity round-trip failure keeps the island's
                // XML slice untouched and does not drag the statement into the own-rule fallback.
                failureSink.onFailure(
                    FailureCategory.BACKFILL_MISMATCH,
                    "whole-statement layout restore failed (${result.reason}); the statement is kept verbatim.",
                )
                return WholeStatementResult(target.body, result.reason, preserved = true)
            }
        }
        return WholeStatementResult("\n" + formatNestedSelectKeys(welded, xmlStyle, progress) + "\n" + parentIndent)
    }

    /**
     * Ticket #67: `<selectKey>` is a nested Statement Element. The outer statement carries the
     * whole element as one opaque marker so the platform never sees two semicolon-less statements
     * in one fragment; after the outer weld its inner SQL is laid out through the same
     * whole-statement platform path with the final `<selectKey>` column as its parent indent.
     */
    private fun formatNestedSelectKeys(body: String, xmlStyle: XmlCodeStyle, progress: FormatProgress): String {
        val out = StringBuilder(body.length + 32)
        var cursor = 0
        while (true) {
            val open = SELECT_KEY_OPEN.find(body, cursor) ?: break
            val tag = XmlTagScan.openTagAt(body, open.range.first) ?: break
            val close = closeTagRegex(tag.name).find(body, tag.endExclusive) ?: break
            val inner = body.substring(tag.endExclusive, close.range.first)
            val replacement = formatNestedSelectKeyBody(body, open.range.first, inner, xmlStyle, progress)
            out.append(body, cursor, tag.endExclusive)
            if (replacement != null) {
                out.append(replacement)
            } else {
                out.append(inner)
            }
            out.append(body, close.range.first, close.range.last + 1)
            cursor = close.range.last + 1
        }
        if (cursor == 0) return body
        out.append(body, cursor, body.length)
        return out.toString()
    }

    private fun formatNestedSelectKeyBody(
        body: String,
        openStart: Int,
        inner: String,
        xmlStyle: XmlCodeStyle,
        progress: FormatProgress,
    ): String? {
        val model = FormatPerfTracer.measure("SQL_LAYOUT_BUILD") {
            PlatformStatementLayout.build(inner)
        } ?: return null
        progress.checkCancelled()
        val outcome = try {
            engine.formatIsland(model.engineText)
        } catch (t: Throwable) {
            failureSink.onFailure(FailureCategory.SQL_PARSE_FAILED, FailureDescriptions.describe(t))
            return null
        }
        if (outcome !is SqlIslandOutcome.Available) return null
        val lineStart = body.lastIndexOf('\n', openStart - 1).let { if (it < 0) 0 else it + 1 }
        val tagIndent = body.substring(lineStart, openStart).takeWhile { it == ' ' || it == '\t' }
        val nestedBase = tagIndent + xmlStyle.indentUnit()
        return when (
            val result = FormatPerfTracer.measure("SQL_LAYOUT_WELD") {
                PlatformStatementLayout.weld(model, outcome.formattedText, xmlStyle.tabSize, nestedBase)
            }
        ) {
            is PlatformStatementLayout.WeldResult.Adopted -> "\n" + result.body + "\n" + tagIndent
            else -> null
        }
    }

    private class Aligned(val nodes: List<PlanNode>, val segments: List<Segment>)

    /**
     * Builds the Statement Element body that feeds the whole-statement layout: the XML Layer's
     * target layout supplies every tag and blank gap, while each non-blank SQL text node takes its
     * bytes from the source body. Returns `null` when the two trees do not align structurally (the
     * caller then falls back to the target body as-is).
     */
    private fun composeLayoutBody(
        source: Region,
        target: Region,
        sourceText: String,
        xmlText: String,
    ): String? {
        val sourceTree = parseBody(source.body, source.bodyStart) ?: return null
        val targetTree = parseBody(target.body, target.bodyStart) ?: return null
        val out = StringBuilder(target.body.length + 32)
        return if (composeNodes(sourceTree, targetTree, sourceText, xmlText, out)) out.toString() else null
    }

    private fun composeNodes(
        sourceNodes: List<SideNode>,
        targetNodes: List<SideNode>,
        sourceText: String,
        xmlText: String,
        out: StringBuilder,
    ): Boolean {
        val sourceSemantic = sourceNodes.filterNot { it is SideNode.Text && !it.nonblank }
        val targetSemantic = targetNodes.filterNot { it is SideNode.Text && !it.nonblank }
        if (sourceSemantic.size != targetSemantic.size) return false
        var semanticIndex = 0
        for (targetNode in targetNodes) {
            if (targetNode is SideNode.Text && !targetNode.nonblank) {
                out.append(xmlText, targetNode.range.first, targetNode.range.last + 1)
                continue
            }
            val s = sourceSemantic[semanticIndex]
            val t = targetSemantic[semanticIndex]
            when {
                s is SideNode.Text && t is SideNode.Text -> {
                    if (!t.nonblank) return false
                    val sourceSlice = sourceText.substring(s.range.first, s.range.last + 1)
                    val targetSlice = xmlText.substring(t.range.first, t.range.last + 1)
                    val sourceLastNewline = sourceSlice.lastIndexOf('\n')
                    val targetLastNewline = targetSlice.lastIndexOf('\n')
                    if (sourceLastNewline >= 0 && targetLastNewline >= 0) {
                        val sourceTail = sourceSlice.substring(sourceLastNewline + 1)
                        val targetTail = targetSlice.substring(targetLastNewline + 1)
                        if (sourceTail.all { it == ' ' || it == '\t' } && targetTail.all { it == ' ' || it == '\t' }) {
                            // The XML Layer owns the tag indentation on the next line; the source
                            // text tail before it must agree with the target tag layout, otherwise
                            // a wrapped multi-line tag would keep a mixed relative continuation
                            // indent and move on the next pass (fixture ticket #68).
                            out.append(sourceSlice, 0, sourceLastNewline + 1).append(targetTail)
                            semanticIndex++
                            continue
                        }
                    }
                    out.append(sourceSlice)
                }

                s is SideNode.Elem && t is SideNode.Elem -> {
                    if (!s.name.equals(t.name, ignoreCase = true)) return false
                    out.append(xmlText, t.openFirst, t.openEnd)
                    if (!composeNodes(s.children ?: emptyList(), t.children ?: emptyList(), sourceText, xmlText, out)) {
                        return false
                    }
                    out.append(xmlText, t.closeFirst, t.closeEnd)
                }

                s is SideNode.Markup && t is SideNode.Markup -> {
                    out.append(xmlText, t.range.first, t.range.last + 1)
                }

                else -> return false
            }
            semanticIndex++
        }
        return true
    }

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
                    // Issue #58 §C: a container tag can supply SQL punctuation that the text node
                    // does not contain (`<foreach open="(" close=")">` around an `in` list,
                    // `<trim prefix="(" suffix=")">`). Hand it to the first / last child island so
                    // the assembled statement parses; it is stripped again before backfill.
                    val punct = containerPunctuation(targetText, t.openFirst, t.openEnd)
                    if (punct != null && children.segments.isNotEmpty()) {
                        val first = childSegmentBase
                        val last = childSegmentBase + children.segments.size - 1
                        if (punct.first.isNotEmpty()) {
                            segments[first] = segments[first].copy(punctPrefix = punct.first)
                        }
                        if (punct.second.isNotEmpty()) {
                            segments[last] = segments[last].copy(punctSuffix = punct.second)
                        }
                    }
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
        statementBases: Array<String?> = arrayOfNulls(segments.size),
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
                        // Issue #58 §7: the statement layout normaliser already de-indented the
                        // island and rebuilt its leading run against the statement Base Column, so
                        // the shift must not de-indent it again — that would move the whole grid
                        // left by the smallest column in the island (the tail joins went 16 → 8).
                        else -> shiftSegment(
                            reformedIsland,
                            segment,
                            xmlText,
                            xmlStyle,
                            baseRelativeLayout = statementBases[globalIndex] != null,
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
     * Issue #58 §C: the SQL punctuation a container tag supplies at run time but the text node does
     * not contain. Only pure-punctuation `open` / `close` / `prefix` / `suffix` attribute values are
     * used (`<foreach open="(" close=")">`, `<trim prefix="(" suffix=")">`); a value carrying words
     * would change the token stream, which the backfill contract forbids.
     */
    private fun containerPunctuation(targetText: String, openFirst: Int, openEnd: Int): Pair<String, String>? {
        if (openFirst < 0 || openEnd > targetText.length || openEnd <= openFirst) return null
        val tag = targetText.substring(openFirst, openEnd)
        if (tag.endsWith("/>")) return null
        val attributes = ATTRIBUTE.findAll(tag).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
        val prefix = (attributes["open"] ?: attributes["prefix"])?.let { purePunctuation(it) }
        val suffix = (attributes["close"] ?: attributes["suffix"])?.let { purePunctuation(it) }
        if (prefix.isNullOrEmpty() && suffix.isNullOrEmpty()) return null
        return (prefix ?: "") to (suffix ?: "")
    }

    private fun purePunctuation(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isLetterOrDigit() || it == '"' || it == '\'' || it == '_' }) return null
        return trimmed
    }

    /**
     * Issue #58 §B: one origin per statement. Every island of a statement unit is shifted against
     * the Base Column of that unit's head island, so the engine's own relative indentation (which is
     * one coordinate system for the whole assembled statement) lands on one grid. Before this each
     * island re-derived a base from its own inline head column, which is why the joins of one
     * statement ended up at 23 / 14 / 18.
     */
    private fun statementBases(
        plans: List<RegionPlan>,
        segments: List<Segment>,
        xmlText: String,
        xmlStyle: XmlCodeStyle,
    ): Array<String?> {
        val bases = arrayOfNulls<String>(segments.size)
        plans.forEach { plan ->
            statementGroups(plan.segments.indices.map { plan.segmentOffset + it }, segments).forEach { group ->
                val base = baseFor(segments[group.first()], xmlText, xmlStyle)
                group.forEach { index -> bases[index] = base }
            }
        }
        return bases
    }

    private fun baseFor(segment: Segment, xmlText: String, xmlStyle: XmlCodeStyle): String {
        val parentIndent = lineIndentBefore(xmlText, segment.parentOpenT)
        return if (sharesLineAtHead(segment.sourceRaw)) {
            inlineBasePrefix(xmlText, segment.tStart, parentIndent, xmlStyle)
        } else {
            parentIndent + xmlStyle.indentUnit()
        }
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
        xmlStyle: XmlCodeStyle,
        bases: Array<String?>,
        regionGrids: Array<GridAxis?>,
    ) {
        val statements = plans.flatMapIndexedCompat { planIndex, plan ->
            statementGroups(plan.segments.indices.map { plan.segmentOffset + it }, segments)
                .map { planIndex to it }
        }
        if (statements.isEmpty()) return
        val statementRaws = statements.map { (_, indexes) ->
            indexes.map { index ->
                val segment = segments[index]
                SqlIslandReformer.IslandInput(
                    raw = segment.sourceRaw,
                    prefix = segment.punctPrefix,
                    suffix = segment.punctSuffix,
                )
            }
        }
        val results = SqlIslandReformer.reformStatements(
            engine = engine,
            statements = statementRaws,
            style = style,
            sink = failureSink,
            checkpoint = { progress.checkCancelled() },
        )
        var done = 0
        for (index in statements.indices) {
            val (planIndex, indexes) = statements[index]
            // Issue #55: the statement is the engine unit, so cancellation is observed once per
            // statement after its engine call — the platform batch inside the call cannot be
            // interrupted, and the checkpoint keeps a cancel-during-format run from writing.
            progress.checkCancelled()
            val statementResults = results[index]
            check(statementResults.size == indexes.size) {
                "reformer returned ${statementResults.size} islands for a ${indexes.size}-island statement"
            }
            // Issue #58 §7: statement-level layout normalisation. The engine decided where the
            // line breaks go, but on a statement it could only partly parse it drifts the columns
            // of the tail (`left join` 15/15/15/6/10, one derived table on its join's column).
            // The normaliser re-derives the leading run of every line in the FROM / JOIN region from
            // its paren depth and the statement's single Base Column, whitespace only, so the
            // columns become assertable and the result is idempotent by construction.
            val laidOut = layOutStatement(statementResults, bases[indexes.first()], xmlStyle, style)
            for (k in indexes.indices) {
                val segmentIndex = indexes[k]
                reformed[segmentIndex] = laidOut.islands[k]
            }
            if (laidOut.grid != null && regionGrids[planIndex] == null) regionGrids[planIndex] = laidOut.grid
            done += indexes.size
            progress.update(done, segments.size)
        }
    }

    /**
     * Issue #55 §7: normalise one statement's island texts against its single Base Column.
     *
     * [StatementLayoutNormalizer] returns indentation relative to the Base Column (that is what
     * [shiftSegment] prepends), so the Base Column width is measured here with the same tab rule the
     * shift uses. The indent unit is the one `Code Style | SQL` gives for this project: the grid
     * moves by the SQL unit, so `on` and every nested level step by it. When the boundary could not
     * resolve that unit ([SqlCodeStyle.DEFAULT_INDENT_SIZE]) the XML unit is the fallback.
     */
    /** Column axis of one grid-laid-out statement: Base Column and the SQL indent unit (issue #61). */
    private data class GridAxis(val baseColumn: Int, val unit: Int)

    private class StatementLayout(val islands: List<String?>, val grid: GridAxis?)

    private fun layOutStatement(
        islands: List<String?>,
        baseText: String?,
        xmlStyle: XmlCodeStyle,
        style: SqlCodeStyle,
    ): StatementLayout {
        val normalized = islands.map { text -> text?.let { SqlIslandReformer.normalizeIslandForEngine(it) } }
        val baseColumn = baseText?.let { visualColumn(it, xmlStyle.tabSize) } ?: 0
        val xmlUnit = if (xmlStyle.useTab) xmlStyle.tabSize else xmlStyle.indentSize
        val unit = style.indentSize.takeIf { it > 0 } ?: xmlUnit
        val grid = if (unit > 0 && StatementLayoutNormalizer.hasGrid(normalized)) GridAxis(baseColumn, unit) else null
        val laidOut = StatementLayoutNormalizer.normalize(normalized, baseColumn, unit)
        // An island the normaliser did not touch is handed back exactly as it arrived: the equal
        // shift then still recognises an engine no-op and keeps the XML Layer's own boundaries (the
        // conservative degrade of #51), instead of treating the de-indented copy as a reform.
        val result = laidOut.mapIndexedCompat { index, text -> if (text == normalized[index]) islands[index] else text }
        return StatementLayout(result, grid)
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
    private fun shiftSegment(
        reformed: String,
        segment: Segment,
        xmlText: String,
        xmlStyle: XmlCodeStyle,
        baseRelativeLayout: Boolean = false,
    ): String {
        val parentIndent = lineIndentBefore(xmlText, segment.parentOpenT)
        val headInline = sharesLineAtHead(segment.sourceRaw)
        val tailInline = sharesLineAtTail(segment.sourceRaw)
        // Issue #58 §B: every island of one statement sits on one grid, and that grid's origin is
        // the column the XML Layer put the island's first line on — the head's own column for an
        // island that shares the open tag's line (#51), the text node's slot for an own-line island.
        // Both are read back from [xmlText], so the flat sibling islands of a `<select>` all land on
        // one column (23 / 14 / 18 before this) and a later pass starts from the same origin, which
        // an inline / own-line boundary used to break (`f(f(x)) == f(x)`, issue #58 §7).
        val base = when {
            headInline -> inlineBasePrefix(xmlText, segment.tStart, parentIndent, xmlStyle)
            else -> ownLineBase(xmlText, segment, parentIndent, xmlStyle)
        }
        val lines = reformed.replace("\r\n", "\n").split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        val sql = lines.mapIndexedCompat { index, line ->
            when {
                line.isBlank() -> ""
                headInline && index == 0 -> line.trimStart()
                // An island of a normalised statement already carries its leading runs *relative to the Base
                // Column*, so it must not be trimmed or re-based here.
                baseRelativeLayout -> base + line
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
        val sliceContinuationCount = sliceLines.countCompat { it.isNotBlank() } - 1
        var relCursor = 0
        var fallbackReported = false
        val rebuilt = sliceLines.mapIndexedCompat { index, line ->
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

    /**
     * Grid origin of an island that sits on its own line (issue #58 §7): one XML unit below its tag,
     * unless the XML Layer already put the text node deeper than that. The unit comes from the
     * snapshot (so `Use tab character` reaches the SQL segment), and the XML Layer's own slot is
     * honoured when it is deeper — both are read from [xmlText], so a later pass starts where the
     * first one did instead of drifting across an inline / own-line boundary.
     */
    private fun ownLineBase(
        xmlText: String,
        segment: Segment,
        parentIndent: String,
        xmlStyle: XmlCodeStyle,
    ): String {
        val slot = firstLineIndent(xmlText.substring(segment.tStart, segment.tEnd))
        val unit = parentIndent + xmlStyle.indentUnit()
        val deeper = visualColumn(slot, xmlStyle.tabSize) > visualColumn(unit, xmlStyle.tabSize)
        return if (deeper) asIndent(slot, xmlStyle) else unit
    }

    /**
     * Renders a measured leading run in the snapshot's indent style: when `Use tab character` is on,
     * a spaces-only run becomes the same visual column in tabs (`    ` → `\t` at tabSize 4), so the
     * XML snapshot reaches the SQL segment even when the XML Layer kept the source's space indent.
     */
    private fun asIndent(leading: String, xmlStyle: XmlCodeStyle): String {
        if (!xmlStyle.useTab || leading.contains('\t')) return leading
        val width = visualColumn(leading, xmlStyle.tabSize)
        val tabSize = xmlStyle.tabSize.coerceAtLeast(1)
        return "\t".repeat(width / tabSize) + " ".repeat(width % tabSize)
    }

    /** Leading run of the first non-blank line of a text-node slice: the column the XML Layer put an
     * own-line island's first line on. Read back from the layer's own output so a first pass and a
     * later pass start from the same grid origin (issue #58 §7).
     */
    private fun firstLineIndent(slice: String): String =
        slice.replace("\r\n", "\n").split("\n").firstOrNull { it.isNotBlank() }
            ?.takeWhile { it == ' ' || it == '\t' }
            ?: ""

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
            // Issue #57: quote-aware scan — a raw `>` inside `test="…length > 0"` must not end the tag.
            val open = XmlTagScan.findStatementOpen(text, cursor) ?: break

            if (open.selfClosing) {
                regions += Region(
                    openStart = open.start,
                    bodyStart = open.endExclusive,
                    bodyEnd = open.endExclusive,
                    closeValue = "",
                    closeEnd = open.endExclusive,
                    body = "",
                    selfClosing = true,
                    tagName = open.name.lowercase(),
                )
                cursor = open.endExclusive
                continue
            }

            val tagName = open.name.lowercase()
            val closeTag = closeTagRegex(tagName).find(text, open.endExclusive) ?: break
            val bodyStart = open.endExclusive
            val bodyEnd = closeTag.range.first
            val body = text.substring(bodyStart, bodyEnd)
            regions += Region(
                openStart = open.start,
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
                    // Issue #57: quote-aware — `test="…length > 0"` must not end the tag at the `>`.
                    val tag = XmlTagScan.openTagAt(body, i) ?: return null
                    val tagName = tag.name
                    val openEndRel = tag.endExclusive
                    if (tag.selfClosing) {
                        nodes += SideNode.Markup(IntRange(abs(i), abs(openEndRel - 1)))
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
        val closeRegex = closeTagRegex(tagName)
        while (cursor < body.length) {
            val close = closeRegex.find(body, cursor) ?: return null
            // Issue #57: the nested open of the same name is recognised with the quote rule too.
            val openEnd = XmlTagScan.nextOpenEnd(body, tagName, cursor)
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

    private companion object {
        private const val PHASE_SQL_ISLANDS = "Formatting SQL islands"

        /** Attribute name/value pairs of one open tag; values may contain `>` (issue #57). */
        private val ATTRIBUTE = Regex("""([A-Za-z_:][\w:.-]*)\s*=\s*"([^"]*)"""")

        private val SELECT_KEY_OPEN = Regex("""<selectKey\b""", RegexOption.IGNORE_CASE)

        private val CLOSE_TAG_REGEXES = java.util.concurrent.ConcurrentHashMap<String, Regex>()

        private fun closeTagRegex(name: String): Regex =
            CLOSE_TAG_REGEXES.computeIfAbsent(name.lowercase()) {
                Regex("</" + Regex.escape(name) + """\s*>""", RegexOption.IGNORE_CASE)
            }
    }
}
