package io.github.shuora.mybatissqlformatter.test

import org.junit.Assert
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reusable whole-document XML legality + entity conservation assertions for issue #26
 * ("XML 实体引用保留"), shared again by the #28 failure-dedup work.
 *
 * Entity inventorying is deliberately **not** re-implemented here: [#TokenInventoryCollector]
 * from #16 already counts and orders entity references as one of its seven conserved span
 * classes. This facility adds the whole-document guarantees the inventory alone cannot express:
 *
 *  * [assertWellFormed] parses the formatted output with the JDK DOM parser (external DTD fetch
 *    disabled), so a formatter that produced syntactically broken XML fails here instead of in the
 *    editor;
 *  * [entityLiterals] / [assertEntityLiteralsConserved] compare the ordered entity-shaped literals
 *    outside CDATA sections, keeping whole double-escaped spellings such as `&amp;lt;` intact
 *    instead of splitting them on the inner `&amp;`;
 *  * [doubleEscapedLiterals] / [assertNoDoubleEscapeIntroduced] lock the explicit negative: the
 *    formatter must neither introduce a second escape (`&lt;` coming back as `&amp;lt;`) nor
 *    collapse an existing one.
 *
 * CDATA is excluded from entity scans by contract: inside `<![CDATA[ ... ]]>` an `&lt;` shape is
 * literal text, not an entity reference. CDATA section ownership itself belongs to ticket #23;
 * here only the non-conflict (entity-shaped text inside CDATA stays literal) is asserted through
 * the CDATA inventory class in [#TokenInventoryCollector].
 */
object EntityConservationAssert {

    private val CDATA = Regex("""<!\[CDATA\[[\s\S]*?\]\]>""")

    /** A whole double-escaped spelling: `&amp;` wrapping a predefined / numeric / named entity. */
    private val DOUBLE_ESCAPED = Regex(
        """&amp;(?:lt|gt|amp|quot|apos|[A-Za-z][A-Za-z0-9]*|#\d+|#x[0-9a-fA-F]+);""",
        RegexOption.IGNORE_CASE,
    )

    private val ENTITY = Regex("""&#\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;""")

    /** Strips CDATA sections before an entity scan: their interior is literal text, not XML. */
    private fun stripCdata(text: String): String = CDATA.replace(text) { "[CDATA]" }

    /**
     * Entity-shaped literals outside CDATA, in document order. A double-escaped spelling such as
     * `&amp;lt;` is returned whole; bare predefined / numeric / named entities are returned as-is.
     */
    fun entityLiterals(text: String): List<String> {
        val stripped = stripCdata(text)
        val matches = mutableListOf<String>()
        var cursor = 0
        while (cursor < stripped.length) {
            val double = DOUBLE_ESCAPED.find(stripped, cursor)
            val plain = ENTITY.find(stripped, cursor)
            val match = when {
                double == null -> plain
                plain == null -> double
                double.range.first <= plain.range.first -> double
                else -> plain
            } ?: break
            matches += match.value
            cursor = match.range.last + 1
        }
        return matches
    }

    /** Double-escaped spellings (`&amp;lt;`, `&amp;amp;`, ...) outside CDATA, in document order. */
    fun doubleEscapedLiterals(text: String): List<String> =
        DOUBLE_ESCAPED.findAll(stripCdata(text)).map { it.value }.toList()

    /**
     * Parses [xml] as XML and returns its root element, or fails the test with the parser message
     * and the offending output. External DTD loading is disabled so the check stays offline.
     */
    fun assertWellFormed(label: String, xml: String): Element? {
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isValidating = false
            factory.isNamespaceAware = true
            runCatching {
                factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            factory.newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)))
                .documentElement
        } catch (t: Throwable) {
            Assert.fail("[$label] formatted output is not well-formed XML: ${t.message}\n--- output ---\n$xml")
            null
        }
    }

    /** Entity literals outside CDATA must be conserved in order and each must survive verbatim. */
    fun assertEntityLiteralsConserved(label: String, input: String, output: String) {
        val before = entityLiterals(input)
        val after = entityLiterals(output)
        Assert.assertEquals("[$label] entity literals outside CDATA must be conserved in order", before, after)
        for (literal in before) {
            Assert.assertTrue(
                "[$label] entity literal '$literal' must survive verbatim in the output",
                output.contains(literal),
            )
        }
    }

    /**
     * Negative lock: the ordered list of double-escaped spellings must be identical in input and
     * output. An introduced second escape (`&lt;` → `&amp;lt;`) or a collapse (`&amp;lt;` → `&lt;`)
     * both change this list and fail the assertion.
     */
    fun assertNoDoubleEscapeIntroduced(label: String, input: String, output: String) {
        Assert.assertEquals(
            "[$label] double-escaped spellings must not be introduced or collapsed; " +
                "check that no bare entity was re-escaped as '&amp;entity;'",
            doubleEscapedLiterals(input),
            doubleEscapedLiterals(output),
        )
    }
}
