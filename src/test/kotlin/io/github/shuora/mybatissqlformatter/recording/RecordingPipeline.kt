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
 *  2. each Pure SQL segment is handed to the platform SQL formatter through a detached `.sql`
 *     document (`TempSqlDocumentFormatter`);
 *  3. the reformatted segment is equal-shifted to its Base Column, derived here from the
 *     XML-formatted text: parent element indentation + one XML indent unit;
 *  4. prolog, root open/close tag and trailing tail are preserved verbatim.
 *
 * What this pipeline must not touch: the production layout orchestrators
 * (`XmlLayerFormatter`, `PureSqlStatementFormatter`, `SqlIslandReformer`, `DynamicStatementFormatter`,
 * `TokenAnchoredBackfill`, `SqlFragmentReformer`, `DynamicStatementSplitter`). The temporary
 * detached-document formatters above are the boundary entries into the platform XML / SQL
 * formatters; they carry no layout policy of their own. Placeholder masking, segment carving and
 * Base Column derivation are independently implemented in this test source so the recorded truth
 * is not recomputed from the code it validates.
 *
 * Failure contract mirrors the future segment-isolated design: a segment the SQL formatter cannot
 * handle keeps its original source bytes; non-Pure bodies keep the XML formatter's layout and are
 * not split into islands by this baseline pipeline.
 */
object RecordingPipeline {

    private val STATEMENT_OPEN = Regex(
        """<(select|insert|update|delete|sql)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )

    private val BOUNDARY = Regex(
        """<(if|where|set|trim|foreach|choose|when|otherwise|include|bind|selectKey)\b|<!\[CDATA\[|<!--""",
        RegexOption.IGNORE_CASE,
    )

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

        val rebuilt = StringBuilder()
        var cursor = 0
        targetRegions.forEachIndexed { index, target ->
            rebuilt.append(formattedBody, cursor, target.openStart)
            rebuilt.append(formattedBody, target.openStart, target.bodyStart)

            val source = sourceRegions.getOrNull(index)
            val newBody = when {
                source == null -> target.body
                BOUNDARY.containsMatchIn(source.body) -> target.body
                else -> formatPureBody(project, source.body, target, formattedBody, xmlStyle, style)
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

    // --- Pure segment recording -------------------------------------------------------------

    private fun formatPureBody(
        project: Project?,
        rawBody: String,
        target: Region,
        formattedBody: String,
        xmlStyle: XmlCodeStyle,
        style: RecordingStyle,
    ): String {
        if (rawBody.isBlank()) return target.body

        val masked = RecordingPlaceholderMask.mask(rawBody)
        val engineSql = stripCommonIndent(masked.masked)
        if (engineSql.isBlank()) return target.body

        val outcome = runCommand(project) { TempSqlDocumentFormatter.format(project, engineSql) }
        val available = outcome as? TempSqlDocumentFormatter.Result.Available ?: return target.body
        val formatted = available.formattedText
        if (formatted.trim() == engineSql.trim()) return target.body

        val restored = RecordingPlaceholderMask.restore(formatted, masked.placeholders) ?: return target.body

        val parentIndent = RecordingBaseColumn.lineIndentBefore(formattedBody, target.openStart)
        val base = RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, style)
        val closeIndent = parentIndent

        val lines = restored
            .replace("\r\n", "\n")
            .split("\n")
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        val sql = lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else base + line.trimStart()
        }
        return "\n" + sql + "\n" + closeIndent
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

    private fun stripCommonIndent(text: String): String {
        val lines = text.replace("\r\n", "\n").split("\n")
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return text
        val common = nonBlank.minOf { leadingSpaces(it) }
        return lines.joinToString("\n") { line ->
            if (line.isBlank()) "" else line.drop(common.coerceAtMost(leadingSpaces(line)))
        }
    }

    private fun leadingSpaces(s: String): Int = s.takeWhile { it == ' ' }.length

    private fun normalizeEol(text: String, eol: RecordingEol): String {
        val lf = text.replace("\r\n", "\n").replace("\r", "\n")
        return if (eol == RecordingEol.CRLF) lf.replace("\n", "\r\n") else lf
    }
}
