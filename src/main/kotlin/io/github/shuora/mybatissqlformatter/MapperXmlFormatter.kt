package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.XmlLayerFormatter

/**
 * Core formatting seam (spec #1, Seam 1): a pure function from input text and style snapshots to
 * output text.
 *
 * Contract for every later ticket:
 *  * no Project, PSI, `CodeStyleSettings`, platform formatter or service lookup inside this class;
 *  * inputs and outputs are plain strings; style inputs are immutable snapshots;
 *  * implementations must be idempotent on already-formatted text (verified by the idempotence ticket).
 *
 * Non-Mapper guarantee (issue #9): when [MapperXmlDetector] does not recognize the input as a
 * MyBatis Mapper XML, [format] returns the input text unchanged — same characters, whitespace and
 * line endings, no exception, no normalization. The plugin stays a zero-side-effect pass-through
 * for ordinary XML, configuration XML and non-XML files (spec #1 stories 24-25).
 *
 * Layer composition (ADR-0010 §5, ADR-0009 §1.5): after the detector gate the optional SQL
 * collaborator reformats baseline-eligible Pure SQL Statement islands first; the XML Layer then
 * lays out the whole mapper skeleton on the SQL-step output through the injected [xmlHost]. Each
 * collaborator being `null` keeps that layer out; both `null` reproduces the original pass-through
 * seam, which is what the default constructor and the pure-JUnit golden host use. The four-arg
 * overload is the collaborator injection seam; the three-arg [format] shape and the detector gate
 * are unchanged.
 *
 * The class and [format] are `open` only as a test seam (ADR-0004 §1, ADR-0007): the headless
 * integration tests inject a recording fake subclass to observe that the ReformatCode entry
 * reached the formatter. Production depends on this concrete class; no other subclassing point is
 * intended.
 *
 * @param sqlStatementFormatter boundary-supplied SQL Layer (issue #14); `null` skips the SQL step.
 * @param xmlHost boundary-supplied XML fragment formatter (issue #13); `null` skips the XML step.
 *   The production entry supplies a [PlatformXmlFragmentHost] bound to the current Project; pure
 *   JUnit tests inject a scripted fake.
 */
open class MapperXmlFormatter(
    private val sqlStatementFormatter: PureSqlStatementFormatter? = null,
    private val xmlHost: XmlFragmentHost? = null,
    private val failureSink: FailureSink = FailureSink.NONE,
) {
    open fun format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String =
        format(text, xmlStyle, sqlStyle, sqlStatementFormatter)

    /**
     * Four-arg overload kept open as the collaborator injection seam. The [sqlStatementFormatter]
     * is the boundary-supplied SQL Layer; passing `null` skips the SQL step.
     */
    open fun format(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
    ): String {
        if (!MapperXmlDetector.isMapperXml(text)) return text
        // SQL step first (ADR-0010 §5), XML step second; the XML layer preserves SQL island token
        // text and owns only tag/attribute/blank-line/comment layout. The XML indent size is
        // passed to the SQL Layer only for dynamic boundary-tag indentation (ADR-0016 boundary
        // layout); island interior whitespace stays owned by the SQL style.
        val afterSql = if (sqlStatementFormatter == null) {
            text
        } else {
            sqlStatementFormatter.formatMapper(text, sqlStyle, xmlStyle.indentSize)
        }
        return XmlLayerFormatter(xmlHost, failureSink).format(afterSql)
    }
}
