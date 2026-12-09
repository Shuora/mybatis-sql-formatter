package io.github.shuora.mybatissqlformatter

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
 * Issue #3 landed the seam as an empty implementation that returns the input unchanged. The
 * detector gate above is the only behavior issue #9 adds; real XML / SQL formatting arrives with
 * the later formatting tickets.
 *
 * The class and [format] are `open` only as a test seam (ADR-0004 §1, ADR-0007): the headless
 * integration tests inject a recording fake subclass to observe that the ReformatCode entry
 * reached the formatter. Production depends on this concrete class; no other subclassing point is
 * intended.
 */
open class MapperXmlFormatter {
    open fun format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String {
        if (!MapperXmlDetector.isMapperXml(text)) return text
        return text
    }
}
