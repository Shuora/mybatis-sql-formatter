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
 * Issue #3 lands the seam as an empty implementation that returns the input unchanged. The golden
 * harness proves comparison and diffing work before any formatting exists.
 */
class MapperXmlFormatter {
    fun format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String = text
}
