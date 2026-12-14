package io.github.shuora.mybatissqlformatter.xml

import junit.framework.TestCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * Issue #57: an open tag's `>` may legally sit inside an attribute value, so a tag scan that stops
 * at the first `>` truncates it and leaks the remainder into the SQL text. These tests lock the
 * quote rule the carve depends on.
 */
class XmlTagScanTest : TestCase() {

    fun testBareGreaterThanInsideDoubleQuotedOgnlTest_doesNotEndTheTag() {
        val text = """<if test="bsflagList != null and bsflagList.length > 0">and h.bsflag in</if>"""
        val tag = XmlTagScan.openTagAt(text, 0)
        assertTrue(tag != null)
        assertEquals("if", tag!!.name)
        assertFalse(tag.selfClosing)
        assertEquals("""<if test="bsflagList != null and bsflagList.length > 0">""", text.substring(tag.start, tag.endExclusive))
    }

    fun testBareGreaterThanInsideSingleQuotedAttribute_isAlsoIgnored() {
        val text = "<trim prefix='a > b'>x</trim>"
        val tag = XmlTagScan.openTagAt(text, 0)
        assertEquals("<trim prefix='a > b'>", text.substring(tag!!.start, tag.endExclusive))
    }

    fun testSelfClosingTag_isReportedAsSuch() {
        val text = """<include refid="Base_Column_List"/>"""
        val tag = XmlTagScan.openTagAt(text, 0)
        assertTrue(tag!!.selfClosing)
        assertEquals(text, text.substring(tag.start, tag.endExclusive))
    }

    fun testRemainderAfterBareGreaterThan_isNotASecondTag() {
        // ` 0">` was the leak: after a truncated tag the carve saw plain text; it must not be
        // mistaken for a tag either.
        val text = """ 0">and h.bsflag in"""
        assertNull(XmlTagScan.openTagAt(text, text.indexOf('<')))
    }

    fun testFindStatementOpen_skipsNonStatementTagsAndComments() {
        val text = """<!-- comment --><sql id="x">select 1</sql><select id="y">select 2</select>"""
        val first = XmlTagScan.findStatementOpen(text, 0)
        assertEquals("sql", first!!.name)
        val second = XmlTagScan.findStatementOpen(text, first.endExclusive)
        assertEquals("select", second!!.name)
    }

    fun testFindStatementOpen_returnsNullForNonStatementTags() {
        val text = """<mapper namespace="x"><if test="a > b">t</if></mapper>"""
        assertNull(XmlTagScan.findStatementOpen(text, 0))
    }

    fun testNextOpenEnd_matchesNestedTagWithBareGreaterThan() {
        val text = """<if test="a > b">x</if><if test="c > d">y</if>"""
        val firstEnd = XmlTagScan.nextOpenEnd(text, "if", 0)
        val secondEnd = XmlTagScan.nextOpenEnd(text, "if", firstEnd!!)
        assertEquals(text.indexOf(">x"), firstEnd - 1)
        assertTrue(text.substring(0, secondEnd!!).endsWith(">"))
        assertTrue(text.substring(secondEnd - 20, secondEnd).contains("c > d"))
    }

    fun testOpenTagAt_rejectsCommentAndCdata() {
        val text = "<!-- x --><![CDATA[select 1]]>"
        assertNull(XmlTagScan.openTagAt(text, 0))
        assertNull(XmlTagScan.openTagAt(text, text.indexOf("<![CDATA[")))
    }

    fun testOpenTagAt_nullWhenTagNeverCloses() {
        assertNull(XmlTagScan.openTagAt("""<if test="a > b"""", 0))
    }
}