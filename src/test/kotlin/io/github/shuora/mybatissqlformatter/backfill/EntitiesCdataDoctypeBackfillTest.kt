package io.github.shuora.mybatissqlformatter.backfill

import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Failure
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult.Success
import io.github.shuora.mybatissqlformatter.backfill.FailureReason.PROTECTED_SPAN_MISMATCH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit seam for issue #7 (spec #1 "Boundary Rules": XML entities and CDATA must
 * survive the original → formatted-fragment → backfill chain without decoding or
 * double-escaping; a rewritten protected span fails safe and keeps the original text).
 *
 * This class covers the backfill layer only (IDE-free plain strings). PSI / platform XML
 * formatter round-trip evidence lives in
 * `io.github.shuora.mybatissqlformatter.xml.EntitiesCdataDoctypeRoundtripTest`; DOCTYPE /
 * internal-subset preservation is enforced there because the prolog never enters this
 * backfill tool.
 */
class EntitiesCdataDoctypeBackfillTest {

    private companion object {
        val ENTITY_RE = Regex("&#\\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;")
        val CDATA_RE = Regex("<!\\[CDATA\\[.*?\\]\\]>", RegexOption.DOT_MATCHES_ALL)
        val PLACEHOLDER_RE = Regex("#\\{[^}]*}|\\$\\{[^}]*}")
        val ATTR_VALUE_RE = Regex("\"[^\"]*\"|'[^']*'")
    }

    private fun backfill(original: String, formatted: String): BackfillResult =
        TokenAnchoredBackfill.backfill(original, formatted)

    private fun cdataSections(text: String): List<String> =
        CDATA_RE.findAll(text).map { it.value }.toList()

    private fun entitiesOutsideCdata(text: String): List<String> =
        ENTITY_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun placeholdersOutsideCdata(text: String): List<String> =
        PLACEHOLDER_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun attrValuesOutsideCdata(text: String): List<String> =
        ATTR_VALUE_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun assertSuccessPreservesProtectedSpans(original: String, formatted: String) {
        val result = backfill(original, formatted)
        assertTrue("expected Success, was $result", result is Success)
        val output = (result as Success).text

        assertEquals("CDATA sections must be preserved verbatim, in order", cdataSections(original), cdataSections(output))
        assertEquals("entity references must be preserved verbatim, in order", entitiesOutsideCdata(original), entitiesOutsideCdata(output))
        assertEquals("placeholders must be preserved verbatim, in order", placeholdersOutsideCdata(original), placeholdersOutsideCdata(output))
        assertEquals("quoted attribute values must be preserved verbatim, in order", attrValuesOutsideCdata(original), attrValuesOutsideCdata(output))

        // No double-escaping introduced by reconstruction: a bare entity must not become &amp;entity;.
        for (entity in entitiesOutsideCdata(original)) {
            if (entity.startsWith("&amp;")) continue
            assertTrue("output must not double-escape '$entity' as '&amp;$entity'", !output.contains("&amp;$entity"))
        }
    }

    // --- Entity references -----------------------------------------------------

    @Test
    fun `predefined and numeric entities in SQL text survive whitespace-only backfill`() {
        val original = """
            <select id="entityText">
            SELECT id FROM users WHERE a &lt; b AND c &gt; d AND e &amp; f AND g = &quot;q&quot; AND h = &apos;y&apos; AND nl = &#10; AND hex = &#x41;
            </select>
        """.trimIndent()
        val formatted = """
            <select id="entityText">
                SELECT id FROM users
                WHERE a &lt; b
                AND c &gt; d
                AND e &amp; f
                AND g = &quot;q&quot;
                AND h = &apos;y&apos;
                AND nl = &#10;
                AND hex = &#x41;
            </select>
        """.trimIndent()

        assertSuccessPreservesProtectedSpans(original, formatted)
    }

    @Test
    fun `double-escaped entity is preserved without collapsing or decoding`() {
        val original = """
            <select id="doubleEscape">
            SELECT id FROM t WHERE esc = &amp;lt; AND again = &amp;amp; AND flag = 1
            </select>
        """.trimIndent()
        val formatted = """
            <select id="doubleEscape">
                SELECT id FROM t
                WHERE esc = &amp;lt;
                AND again = &amp;amp;
                AND flag = 1
            </select>
        """.trimIndent()

        val result = backfill(original, formatted)
        assertTrue(result is Success)
        val output = (result as Success).text

        assertTrue("'&amp;lt;' must survive as a raw double-escaped literal", output.contains("&amp;lt;"))
        assertTrue("'&amp;amp;' must survive as a raw double-escaped literal", output.contains("&amp;amp;"))
        // The decoded forms must not appear where the source kept the escaped literals.
        assertTrue("reconstruction must not decode '&amp;lt;' into a bare '&lt;'", !output.contains("= &lt;"))
    }

    @Test
    fun `entities inside an OGNL attribute value are preserved verbatim`() {
        val original = """
            <select id="entityAttr">
            <if test="a &lt; b and c &gt; d and e &amp; f and q == &quot;x&quot; and s == &apos;y&apos; and nl = &#10; and hex = &#x41;">AND x = #{x}</if>
            </select>
        """.trimIndent()
        val formatted = """
            <select id="entityAttr">
                <if test="a &lt; b and c &gt; d and e &amp; f and q == &quot;x&quot; and s == &apos;y&apos; and nl = &#10; and hex = &#x41;">
                    AND x = #{x}
                </if>
            </select>
        """.trimIndent()

        assertSuccessPreservesProtectedSpans(original, formatted)
        assertTrue(
            "the full OGNL value must be copied from the original token text",
            (backfill(original, formatted) as Success).text.contains(
                """test="a &lt; b and c &gt; d and e &amp; f and q == &quot;x&quot; and s == &apos;y&apos; and nl = &#10; and hex = &#x41;"""",
            ),
        )
    }

    @Test
    fun `unresolved custom entity reference is kept opaque`() {
        val original = """
            <select id="customEntity">
            SELECT id FROM t WHERE ref = &customEntity;
            </select>
        """.trimIndent()
        val formatted = """
            <select id="customEntity">
                SELECT id FROM t
                WHERE ref = &customEntity;
            </select>
        """.trimIndent()

        assertSuccessPreservesProtectedSpans(original, formatted)
        assertTrue((backfill(original, formatted) as Success).text.contains("&customEntity;"))
    }

    @Test
    fun `entity decoded on the formatted side fails safe and keeps the original value`() {
        val original = """<if test="a &lt; b and e &amp; f">AND x = #{x}</if>"""
        // The formatted side lost the entity and emitted the raw character inside the value.
        val formatted = """<if test="a < b and e & f">AND x = #{x}</if>"""

        val result = backfill(original, formatted)
        assertTrue("expected a Failure, got $result", result is Failure)
        val failure = result as Failure
        assertEquals(PROTECTED_SPAN_MISMATCH, failure.reason)
        assertEquals("failure must expose the untouched original text", original, failure.originalText)
        assertTrue("no decoded character may be written back", !failure.originalText.contains("test=\"a < b"))
    }

    // --- CDATA -----------------------------------------------------------------

    @Test
    fun `CDATA body with angle brackets ampersand and adjacent bracket survives backfill`() {
        val original = """
            <select id="cdataMixed">
            <![CDATA[ SELECT * FROM t WHERE a < b AND c > d AND e & f AND note = ']]' ]]>
            AND #{other}
            </select>
        """.trimIndent()
        val formatted = """
            <select id="cdataMixed">
                <![CDATA[ SELECT * FROM t WHERE a < b AND c > d AND e & f AND note = ']]' ]]>
                AND #{other}
            </select>
        """.trimIndent()

        assertSuccessPreservesProtectedSpans(original, formatted)
    }

    @Test
    fun `entity-shaped text inside CDATA is not interpreted as an entity`() {
        val original = """
            <select id="cdataEntityShape">
            <![CDATA[ &lt; &amp; &quot; &#10; &#x41; ]]>
            </select>
        """.trimIndent()
        val formatted = """
            <select id="cdataEntityShape">
                <![CDATA[ &lt; &amp; &quot; &#10; &#x41; ]]>
            </select>
        """.trimIndent()

        val result = backfill(original, formatted)
        assertTrue(result is Success)
        val output = (result as Success).text
        assertEquals(cdataSections(original), cdataSections(output))
        assertEquals(
            "<![CDATA[ &lt; &amp; &quot; &#10; &#x41; ]]>",
            cdataSections(output).single(),
        )
    }

    @Test
    fun `CDATA adjacent without whitespace to placeholders is preserved`() {
        val original = "<select id=\"adjacent\"><![CDATA[ x ]]>#{first}${'$'}{second}<![CDATA[ y ]]></select>"
        val formatted = "<select id=\"adjacent\">\n<![CDATA[ x ]]>#{first}${'$'}{second}<![CDATA[ y ]]>\n</select>"

        assertSuccessPreservesProtectedSpans(original, formatted)
    }

    @Test
    fun `rewritten CDATA body fails safe and keeps the original CDATA section`() {
        val original = "<![CDATA[ AND name < 'a' ]]>"
        val formatted = "<![CDATA[ AND name > 'a' ]]>"

        val result = backfill(original, formatted)
        assertTrue(result is Failure)
        val failure = result as Failure
        assertEquals(PROTECTED_SPAN_MISMATCH, failure.reason)
        assertEquals(original, failure.originalText)
    }

    // --- Prolog isolation invariant -------------------------------------------

    @Test
    fun `prolog and DOCTYPE stay outside the backfilled fragment region`() {
        // Mirrors the future extraction contract: the prolog (XML declaration + DOCTYPE,
        // internal subset included) is an opaque prefix; only the inner fragment goes to
        // the formatter and backfill. Reassembling prolog + backfilled fragment must leave
        // the prolog bytes untouched.
        val prolog = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd" [
            <!ENTITY mybatis.dtd "mybatis-3-mapper.dtd">
            ]>
        """.trimIndent()
        val openTag = "<mapper namespace=\"com.example.Mapper\">"
        val closeTag = "</mapper>"
        val fragment = """
            <select id="s">
            SELECT 1 FROM t WHERE a &lt; b
            </select>
        """.trimIndent()
        val formattedFragment = """
            <select id="s">
                SELECT 1
                FROM t
                WHERE a &lt; b
            </select>
        """.trimIndent()

        val backfill = backfill(fragment, formattedFragment)
        assertTrue(backfill is Success)
        val reassembled = prolog + "\n" + openTag + (backfill as Success).text + closeTag

        assertTrue("reassembled document must keep the prolog byte-identical", reassembled.startsWith(prolog))
        val originalFull = prolog + "\n" + openTag + fragment + closeTag
        assertEquals(
            "the prolog slice must be byte-identical to the source prolog",
            originalFull.substring(0, prolog.length),
            reassembled.substring(0, prolog.length),
        )
        assertTrue("DOCTYPE internal subset declaration must survive reassembly", reassembled.contains("<!ENTITY mybatis.dtd \"mybatis-3-mapper.dtd\">"))
    }
}
