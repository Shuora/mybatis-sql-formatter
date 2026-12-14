package io.github.shuora.mybatissqlformatter.recording

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.MapperEnvelope
import io.github.shuora.mybatissqlformatter.xml.TempXmlFragmentFormatter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Test-side "recording" truth pipeline for golden expected output (spec #42, Testing Decisions).
 *
 * Given a Mapper XML text and the same XML / SQL style snapshots the production seam receives, it
 * produces what IntelliJ's own formatters ought to produce:
 *
 *  1. the platform XML formatter lays out tags, attributes, blank lines and comment placement on a
 *     synthetic non-`<mapper>` document (`TempXmlFragmentFormatter`);
 *  2. inside every Statement Element and every nested element, each non-blank text node is one SQL
 *     segment; child element boundaries are segment boundaries. Elements, comments and CDATA
 *     sections stay byte-for-byte and are recursed as XML structure;
 *  3. each segment is handed to the platform SQL formatter through a detached `.sql` document
 *     (`TempSqlDocumentFormatter`) and equal-shifted to its Base Column, derived here from the
 *     XML-formatted text: parent element indentation + one XML indent unit;
 *  4. prolog, root open/close tag and trailing tail are preserved verbatim.
 *
 * What this pipeline must not touch: the production layout orchestrators
 * (`XmlLayerFormatter`, `PureSqlStatementFormatter`, `SqlIslandReformer`, `TokenAnchoredBackfill`).
 * The temporary detached-document formatters above are the boundary entries
 * into the platform XML / SQL formatters; they carry no layout policy of their own. Placeholder
 * masking, structural carving and Base Column derivation are independently implemented in this
 * test source so the recorded truth is not recomputed from the code it validates.
 *
 * Failure contract mirrors the segment-isolated design: a segment the SQL formatter cannot handle
 * keeps the XML formatter's slice for that segment; sibling segments are still reformed.
 */
object RecordingPipeline {

    private val STATEMENT_OPEN = Regex(
        """<(select|insert|update|delete|sql)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )

    private val OPEN_TAG = Regex("""<([A-Za-z_][\w:.-]*)([^>]*?)(/?)>""", RegexOption.IGNORE_CASE)

    /** Records the mapper stored at [fixturePath]; see [record] for the contract. */
    fun recordPath(
        project: Project?,
        fixturePath: Path,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        style: RecordingStyle = RecordingStyle(),
    ): String {
        val text = Files.readString(fixturePath, StandardCharsets.UTF_8)
        return record(project, text, xmlStyle, sqlStyle, style)
    }

    /**
     * Produces the recorded expected mapper text for [mapperText]. Non-mapper input is returned
     * unchanged, byte for byte.
     */
    fun record(
        project: Project?,
        mapperText: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        style: RecordingStyle = RecordingStyle(),
    ): String {
        if (!MapperXmlDetector.isMapperXml(mapperText)) return mapperText
        val envelope = MapperEnvelope.parse(mapperText) as? MapperEnvelope.Present ?: return mapperText

        val formattedBody = formatXmlBody(project, envelope.body(mapperText))
        val sourceRegions = collectRegions(mapperText)
        val targetRegions = collectRegions(formattedBody)

        val plans = targetRegions.indices.map { index ->
            alignRegion(targetRegions[index], sourceRegions.getOrNull(index), formattedBody, mapperText)
        }

        val rebuilt = StringBuilder()
        var cursor = 0
        targetRegions.forEachIndexed { index, target ->
            rebuilt.append(formattedBody, cursor, target.openStart)
            rebuilt.append(formattedBody, target.openStart, target.bodyStart)

            val plan = plans[index]
            val newBody = when {
                plan.nodes == null -> target.body
                else -> rebuildBody(plan, project, formattedBody, xmlStyle, style)
            }
            rebuilt.append(newBody)
            rebuilt.append(formattedBody, target.bodyEnd, target.closeEnd)
            cursor = target.closeEnd
        }
        rebuilt.append(formattedBody, cursor, formattedBody.length)

        // The detached synthetic root contributes its own leading/trailing newline. Drop the blank
        // lines but keep the first child's own indentation (the XML formatter already laid it out);
        // the mapper skeleton keeps one EOL between the root open tag and the first child, and
        // between the last child and the root close tag.
        var body = rebuilt.toString()
        val firstNonBlank = body.indexOfFirst { !it.isWhitespace() }
        if (firstNonBlank >= 0) {
            val lineStart = body.lastIndexOf('\n', firstNonBlank - 1).let { if (it < 0) 0 else it + 1 }
            body = body.substring(lineStart).trimEnd { it.isWhitespace() }
        }
        val eol = style.eol.marker
        val assembled = envelope.prolog(mapperText) +
            envelope.openTag(mapperText) + eol + body + eol +
            (envelope.closeTag(mapperText) ?: "") + envelope.trailing(mapperText)
        return normalizeEol(assembled, style.eol)
    }

    // --- Structural plan (test-side independent implementation) ----------------------------

    private data class Segment(
        val tStart: Int,
        val tEnd: Int,
        val sourceRaw: String,
        val parentOpenT: Int,
        val ownerOpenT: Int,
        val followedBySibling: Boolean,
    )

    private sealed class PNode {
        data class Markup(val tStart: Int, val tEnd: Int) : PNode()
        data class Ref(val segmentIndex: Int) : PNode()
    }

    private class Plan(
        val target: Region,
        val segments: List<Segment>,
        val nodes: List<PNode>?,
    )

    private class Aligned(val nodes: List<PNode>, val segments: List<Segment>)

    private fun alignRegion(
        target: Region,
        source: Region?,
        formattedBody: String,
        mapperText: String,
    ): Plan {
        if (source == null) return Plan(target, emptyList(), null)
        val sourceTree = parseBody(source.body, source.bodyStart) ?: return Plan(target, emptyList(), null)
        val targetTree = parseBody(target.body, target.bodyStart) ?: return Plan(target, emptyList(), null)
        val aligned = alignNodes(sourceTree, targetTree, mapperText, formattedBody, target.openStart, target.openStart)
            ?: return Plan(target, emptyList(), null)
        return Plan(target, aligned.segments, aligned.nodes)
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
        val nodes = mutableListOf<PNode>()
        val segments = mutableListOf<Segment>()
        var semanticIndex = 0
        for (targetNode in targetNodes) {
            if (targetNode is SideNode.Text && !targetNode.nonblank) {
                nodes += PNode.Markup(targetNode.range.first, targetNode.range.last + 1)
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
                    nodes += PNode.Ref(segments.size - 1)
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
                    nodes += PNode.Markup(t.openFirst, t.openEnd)
                    nodes += children.nodes.map { node ->
                        if (node is PNode.Ref) PNode.Ref(childSegmentBase + node.segmentIndex) else node
                    }
                    nodes += PNode.Markup(t.closeFirst, t.closeEnd)
                }

                s is SideNode.Markup && t is SideNode.Markup -> {
                    nodes += PNode.Markup(t.range.first, t.range.last + 1)
                }

                else -> return null
            }
            semanticIndex++
        }
        return Aligned(nodes, segments)
    }

    private fun rebuildBody(
        plan: Plan,
        project: Project?,
        formattedBody: String,
        xmlStyle: XmlCodeStyle,
        style: RecordingStyle,
    ): String {
        val builder = StringBuilder()
        plan.nodes!!.forEach { node ->
            when (node) {
                is PNode.Markup -> builder.append(formattedBody, node.tStart, node.tEnd)
                is PNode.Ref -> {
                    val segment = plan.segments[node.segmentIndex]
                    builder.append(recordSegment(project, segment, formattedBody, xmlStyle, style))
                }
            }
        }
        return builder.toString()
    }

    private fun recordSegment(
        project: Project?,
        segment: Segment,
        formattedBody: String,
        xmlStyle: XmlCodeStyle,
        style: RecordingStyle,
    ): String {
        val targetSlice = formattedBody.substring(segment.tStart, segment.tEnd)
        val masked = RecordingPlaceholderMask.mask(segment.sourceRaw)
        val engineSql = stripCommonIndent(masked.masked).trim()
        if (engineSql.isBlank()) return targetSlice

        val outcome = runCommand(project) { TempSqlDocumentFormatter.format(project, engineSql) }
        val available = outcome as? TempSqlDocumentFormatter.Result.Available ?: return targetSlice
        val formatted = available.formattedText
        if (formatted.trim() == engineSql.trim()) return targetSlice

        val restored = RecordingPlaceholderMask.restore(formatted, masked.placeholders) ?: return targetSlice

        val parentIndent = RecordingBaseColumn.lineIndentBefore(formattedBody, segment.parentOpenT)
        val headInline = sharesLineAtHead(segment.sourceRaw)
        val tailInline = sharesLineAtTail(segment.sourceRaw)
        val base = if (headInline) {
            inlineBasePrefix(formattedBody, segment.tStart, parentIndent, xmlStyle, style)
        } else {
            RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, style)
        }

        val lines = restored
            .replace("\r\n", "\n")
            .split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        // Mirror the production equal-shift rule (spec #49 §4, ADR-0023 §3, issue #51): only the
        // head-inline first line is left-trimmed; continuation lines keep the SQL formatter's own
        // relative indentation on top of the equal Base Column prefix, instead of being trimmed to
        // the Base Column like the legacy per-line shift did.
        val sql = lines.mapIndexed { index, line ->
            when {
                line.isBlank() -> ""
                headInline && index == 0 -> line.trimStart()
                index == 0 -> base + line.trimStart()
                else -> base + line
            }
        }.joinToString("\n")
        val trailingIndent = if (segment.followedBySibling) {
            RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, style)
        } else {
            parentIndent
        }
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

    // --- Region carving (test-side plain-text scan; not the production splitter) -------------

    private data class Region(
        val openStart: Int,
        val bodyStart: Int,
        val bodyEnd: Int,
        val closeEnd: Int,
        val body: String,
    )

    private fun collectRegions(text: String): List<Region> {
        val regions = mutableListOf<Region>()
        var cursor = 0
        while (cursor < text.length) {
            val match = STATEMENT_OPEN.find(text, cursor) ?: break
            if (match.value.endsWith("/>")) {
                cursor = match.range.last + 1
                continue
            }
            val tagName = match.groupValues[1].lowercase()
            val close = Regex("</" + Regex.escape(tagName) + """\s*>""", RegexOption.IGNORE_CASE)
                .find(text, match.range.last + 1)
                ?: break
            val bodyStart = match.range.last + 1
            val bodyEnd = close.range.first
            regions += Region(
                openStart = match.range.first,
                bodyStart = bodyStart,
                bodyEnd = bodyEnd,
                closeEnd = close.range.last + 1,
                body = text.substring(bodyStart, bodyEnd),
            )
            cursor = close.range.last + 1
        }
        return regions
    }

    // --- Structural body parse (test-side, plain text) ------------------------------------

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

    // --- Platform boundary helpers -----------------------------------------------------------

    private fun formatXmlBody(project: Project?, fragment: String): String {
        if (project == null) return fragment
        return try {
            WriteCommandAction.runWriteCommandAction(project, Computable {
                TempXmlFragmentFormatter.format(project, fragment).innerText
            })
        } catch (_: Throwable) {
            fragment
        }
    }

    private fun <T> runCommand(project: Project?, block: () -> T): T? {
        if (project == null) return null
        return WriteCommandAction.runWriteCommandAction(project, Computable(block))
    }

    private fun lineStartOf(text: String, offset: Int): Int {
        val safeOffset = offset.coerceIn(0, text.length)
        return text.lastIndexOf('\n', (safeOffset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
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
        style: RecordingStyle,
    ): String {
        val lineStart = lineStartOf(text, offset)
        val headColumn = visualColumn(text.substring(lineStart, offset), xmlStyle.tabSize)
        val parentColumn = visualColumn(parentIndent, xmlStyle.tabSize)
        if (headColumn <= parentColumn) return RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, style)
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

    private fun stripCommonIndent(text: String): String {
        val lines = text.replace("\r\n", "\n").split("\n")
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return text
        val common = nonBlank.minOf { leadingSpaces(it) }
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else line.drop(common.coerceAtMost(leadingSpaces(line)))
        }
    }

    private fun leadingSpaces(s: String): Int = s.takeWhile { it == ' ' || it == '\t' }.length

    private fun normalizeEol(text: String, eol: RecordingEol): String {
        val lf = text.replace("\r\n", "\n").replace("\r", "\n")
        return if (eol == RecordingEol.CRLF) lf.replace("\n", "\r\n") else lf
    }
}
