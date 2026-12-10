package io.github.shuora.mybatissqlformatter.style

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure snapshot tests for the XML code style carried across the formatting seam (#44, ADR-0023 §3):
 * the indent unit the SQL Layer uses for the Base Column shift is derived from the snapshot's
 * Use tab character / Indent values; Tab size is copied for snapshot fidelity without changing
 * the output bytes.
 */
class XmlCodeStyleTest {

    @Test
    fun `default snapshot uses spaces of the default indent size`() {
        val style = XmlCodeStyle()

        assertFalse("default XML style does not use tabs", style.useTab)
        assertEquals(4, style.indentSize)
        assertEquals("    ", style.indentUnit())
    }

    @Test
    fun `indent unit is spaces sized by indent size when tabs are disabled`() {
        val style = XmlCodeStyle(indentSize = 2, useTab = false)

        assertEquals("  ", style.indentUnit())
    }

    @Test
    fun `indent unit is a single tab when use tab character is enabled`() {
        val style = XmlCodeStyle(useTab = true, indentSize = 8, tabSize = 8)

        assertTrue("tab indent unit must be a tab", style.indentUnit() == "\t")
    }

    @Test
    fun `tab size is carried by the snapshot unchanged`() {
        val style = XmlCodeStyle(useTab = true, indentSize = 3, tabSize = 2)

        assertEquals(2, style.tabSize)
        assertEquals(3, style.indentSize)
    }
}
