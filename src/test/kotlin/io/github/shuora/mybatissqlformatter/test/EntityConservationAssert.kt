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
 *  * [assertEntityLiteralsConserved] compares ordered entity references outside CDATA and checks
 *    each reference survives verbatim;
 *  * [assertNoDoubleEscapeIntroduced] locks the explicit negative: the formatter must not add a
 *    second escape (`&lt;` coming back as `&amp;lt;`).
 *
 * Conservation scope (same whitespace ownership as ADR-0012 §5 / #16): an entity reference's text
 * is preserved character-for-character, but gaps between anchored tokens inside an eligible SQL
 * island are SQL-layer whitespace and the SQL formatter may wrap there — including between an
 * `&amp;` entity and the plain `lt;` text that follows a source double-escape spelling. The
 * fragment-level, backfill-level double-escape contiguity (no collapse, no decode) stays locked
 * by the #7 `EntitiesCdataDoctype*` tests; this whole-document facility does not promise that a
 * source `&amp;lt;` stays on one SQL line.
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
     * XML entity references outside CDATA, in document order. A source double-escape spelling such
     * as `&amp;lt;` contributes its `&amp;` entity reference here; the trailing `lt;` is plain text
     * to the backfill tokenizer, not part of the entity reference (see class KDoc on gap scope).
     */
    fun entityLiterals(text: String): List<String> =
        ENTITY.findAll(stripCdata(text)).map { it.value }.toList()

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

    /** Entity references outside CDATA must be conserved in order and each survives verbatim. */
    fun assertEntityLiteralsConserved(label: String, input: String, output: String) {
        val before = entityLiterals(input)
        val after = entityLiterals(output)
        Assert.assertEquals("[$label] entity references outside CDATA must be conserved in order", before, after)
        for (literal in before) {
            Assert.assertTrue(
                "[$label] entity reference '$literal' must survive verbatim in the output",
                output.contains(literal),
            )
        }
    }

    /**
     * Negative lock: every double-escaped spelling present in the output must already have been
     * present in the source. A formatter that re-escapes a bare source entity (`&lt;` → `&amp;lt;`)
     * introduces a spelling the source did not have and fails here.
     */
    fun assertNoDoubleEscapeIntroduced(label: String, input: String, output: String) {
        val before = doubleEscapedLiterals(input).toSet()
        val introduced = doubleEscapedLiterals(output).filterNot { it in before }
        Assert.assertTrue(
            "[$label] formatter must not introduce a double escape (bare entity re-escaped as '&amp;entity;'): $introduced",
            introduced.isEmpty(),
        )
    }
}
