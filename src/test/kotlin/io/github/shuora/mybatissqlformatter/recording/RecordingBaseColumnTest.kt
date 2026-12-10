package io.github.shuora.mybatissqlformatter.recording

import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure JUnit checks for the test-side Base Column derivation and placeholder round trip. No Project,
 * PSI or platform formatter is involved: these pin the recording pipeline's own arithmetic.
 */
class RecordingBaseColumnTest {

    private val xmlStyle = XmlCodeStyle(indentSize = 4)

    @Test
    fun `base column is parent indent plus one space indent unit`() {
        val parentIndent = "    "
        val base = RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, RecordingStyle(useTab = false))
        assertEquals("        ", base)
    }

    @Test
    fun `base column is parent indent plus one tab unit when the XML style uses tabs`() {
        val parentIndent = "    "
        val base = RecordingBaseColumn.baseIndent(parentIndent, xmlStyle, RecordingStyle(useTab = true))
        assertEquals("    \t", base)
    }

    @Test
    fun `line indent before an offset reads the parent open tag line prefix`() {
        val text = "    <select id=\"a\">\n        select 1\n    </select>"
        val offset = text.indexOf("<select")
        assertEquals("    ", RecordingBaseColumn.lineIndentBefore(text, offset))
    }

    @Test
    fun `placeholder mask and restore round-trips byte for byte`() {
        val sql = "SELECT id FROM users WHERE id = #{id} AND name = #{ user.name } ORDER BY \${orderByColumn}"
        val masked = RecordingPlaceholderMask.mask(sql)

        assertEquals(
            listOf("#{id}", "#{ user.name }", "\${orderByColumn}"),
            masked.placeholders,
        )
        assertEquals(emptyList<String>(), RecordingPlaceholderMask.extract(masked.masked))

        val restored = RecordingPlaceholderMask.restore(masked.masked, masked.placeholders)
        assertEquals(sql, restored)
    }

    @Test
    fun `restore rejects a sentinel inventory that did not round-trip`() {
        val sql = "SELECT #{a}, #{b} FROM t"
        val masked = RecordingPlaceholderMask.mask(sql)
        val tampered = masked.masked.replace("_MsfRecPh0001_", "_MsfRecPh0002_")
        assertNull(RecordingPlaceholderMask.restore(tampered, masked.placeholders))
    }
}
