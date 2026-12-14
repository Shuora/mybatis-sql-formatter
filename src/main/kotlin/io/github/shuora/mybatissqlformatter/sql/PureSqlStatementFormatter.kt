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
        reformSegments(segments.indices.toList(), raws, reformed, style, progress)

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
        val byId = postElements.filter { it.id != null }.groupBy { it.name to it.id!! }
        val unnamed = postElements.filter { it.id == null }.groupBy { it.name }
        return scope.elements.mapNotNull { selected ->
            val match = selected.key.id?.let { byId[selected.key.name to it]?.firstOrNull() }
                ?: unnamed[selected.key.name]?.getOrNull(selected.key.unnamedOrdinal - 1)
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
                    val replacement = when {
                        reformedIsland == null -> xmlText.substring(segment.tStart, segment.tEnd)
                        sqlUnchanged(segment.sourceRaw, reformedIsland) ->
                            xmlText.substring(segment.tStart, segment.tEnd)
                        else -> shiftSegment(reformedIsland, segment, xmlText, xmlStyle)
                    }
                    builder.append(replacement)
                }
            }
        }
        return builder.toString()
    }

    // --- Island reform batch -----------------------------------------------------------

    private fun reformSegments(
        indexes: List<Int>,
        raws: List<String>,
        reformed: Array<String?>,
        style: SqlCodeStyle,
        progress: FormatProgress,
    ) {
        if (indexes.isEmpty()) return
        when (engine) {
            is BatchedSqlIslandEngine -> {
                indexes.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                    progress.checkCancelled()
                    val chunkRaws = chunk.map { raws[it] }
                    val chunkReformed = SqlIslandReformer.reformBatch(engine, chunkRaws, style, failureSink)
                    check(chunkReformed.size == chunk.size) {
                        "batch returned ${chunkReformed.size} reforms for ${chunk.size} islands"
                    }
                    chunk.forEachIndexed { k, index -> reformed[index] = chunkReformed[k] }
                    progress.update(indexes.size, indexes.size)
                }
            }

            else -> indexes.forEachIndexed { k, index ->
                progress.checkCancelled()
                reformed[index] = SqlIslandReformer.reform(engine, raws[index], style, failureSink)
                progress.update(k + 1, indexes.size)
            }
        }
    }

    /**
     * Equal-shift one reformatted segment to its Base Column. Blank lines stay blank; every
     * non-blank line keeps the segment's own text after its leading gap is dropped, then receives
     * the Base Column prefix. A segment that shares the open tag's line keeps that shared leading
     * context on its first line; continuation lines are aligned to the segment head's current
     * column instead of parent indentation plus one unit. The trailing gap belongs to the following
     * sibling tag: a sibling keeps the XML Layer's one-level-deep indent, while the closing tag
     * keeps the parent indent. Inline-only tail whitespace is copied from the target slice.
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
                else -> base + line.trimStart()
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

    /** True when the island differs only in its shared leading indentation (and edge blank lines). */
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

    private fun leadingSpaces(s: String): Int = s.takeWhile { it == ' ' || it == '\t' }.length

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
        private const val BATCH_CHUNK_SIZE = 8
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
