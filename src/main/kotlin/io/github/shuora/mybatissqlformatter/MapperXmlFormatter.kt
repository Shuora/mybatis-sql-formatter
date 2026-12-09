package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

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
 * SQL Layer insertion point (issue #14, `docs/adr/0010-sql-layer.md`): after the detector gate,
 * the single optional [sqlStatementFormatter] collaborator reformats baseline-eligible Pure SQL
 * Statement islands; a `null` collaborator keeps the seam a pass-through, which is what the
 * default constructor and the pure-JUnit golden host use. The XML Layer (issue #13) will wrap
 * this same seam; the relative order and the single insertion point are recorded in
 * `docs/adr/0010-sql-layer.md` and `notes/14-sql-layer.md`.
 *
 * The class and [format] are `open` only as a test seam (ADR-0004 §1, ADR-0007): the headless
 * integration tests inject a recording fake subclass to observe that the ReformatCode entry
 * reached the formatter. Production depends on this concrete class; no other subclassing point is
 * intended.
 */
open class MapperXmlFormatter(
    private val sqlStatementFormatter: PureSqlStatementFormatter? = null,
) {
    open fun format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String =
        format(text, xmlStyle, sqlStyle, sqlStatementFormatter)

    /**
     * Four-arg overload kept open as the collaborator injection seam. The [sqlStatementFormatter]
     * is the boundary-supplied SQL Layer; passing `null` reproduces the original pass-through seam.
     */
    open fun format(
        text: String,
        xmlStyle: XmlCodeStyle,
        sqlStyle: SqlCodeStyle,
        sqlStatementFormatter: PureSqlStatementFormatter?,
    ): String {
        if (!MapperXmlDetector.isMapperXml(text)) return text
        if (sqlStatementFormatter == null) return text
        return sqlStatementFormatter.formatMapper(text, sqlStyle)
    }
}
