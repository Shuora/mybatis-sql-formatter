package io.github.shuora.mybatissqlformatter.recording

import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle

/**
 * Base Column derivation for the recording pipeline (GLOSSARY: Base Column): the parent element's
 * line indentation in the XML-formatted text plus one XML indent unit.
 *
 * This helper is deliberately part of the test-side truth pipeline, not the production formatter:
 * it derives the column from the XML-formatted text itself and never reuses an indentation value
 * computed by the production layout code.
 */
internal object RecordingBaseColumn {

    /** One XML indent unit, read from the style snapshot width and the recording tab option. */
    fun indentUnit(xmlStyle: XmlCodeStyle, style: RecordingStyle): String =
        if (style.useTab) "\t" else " ".repeat(xmlStyle.indentSize.coerceAtLeast(0))

    /**
     * Leading whitespace of the line that contains [offset] in [text]. The offset belongs to the
     * parent element's open tag; the returned prefix is that element's current indentation as laid
     * out by the platform XML formatter.
     */
    fun lineIndentBefore(text: String, offset: Int): String {
        val safeOffset = offset.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', (safeOffset - 1).coerceAtLeast(0)).let {
            if (it < 0) 0 else it + 1
        }
        val lineEnd = text.indexOf('\n', safeOffset).let { if (it < 0) text.length else it }
        val line = text.substring(lineStart, lineEnd)
        return line.takeWhile { it == ' ' || it == '\t' }
    }

    /** Base Column indentation: [parentIndent] plus one XML indent unit. */
    fun baseIndent(parentIndent: String, xmlStyle: XmlCodeStyle, style: RecordingStyle): String =
        parentIndent + indentUnit(xmlStyle, style)
}
