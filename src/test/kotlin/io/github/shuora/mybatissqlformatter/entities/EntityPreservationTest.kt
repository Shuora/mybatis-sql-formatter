package io.github.shuora.mybatissqlformatter.entities

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertEntityLiteralsConserved
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertNoDoubleEscapeIntroduced
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertWellFormed
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.doubleEscapedLiterals
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Pure-JUnit regression lock for issue #26 ("XML 实体引用保留"). This ticket does not add a
 * feature: it fixes the conservation + legality invariants the #7 spike and #16 combination chain
 * already rely on, at the whole-document formatter seam (`MapperXmlFormatter` with the SQL step
 * and XML step composed):
 *
 *  * predefined and numeric entities in SQL body and inside an OGNL attribute value survive
 *    formatting byte-for-byte (whitespace is the only free-to-change gap);
 *  * the formatted output parses as well-formed XML;
 *  * the formatter never introduces a second escape (`&lt;` must not come back as `&amp;lt;`), and a
 *    source that was already double-escaped keeps that spelling without collapsing or decoding;
 *  * entity-shaped text inside CDATA stays literal and does not conflict with entity preservation
 *    (CDATA ownership itself belongs to ticket #23);
 *  * a second pass on the output is byte-for-byte stable.
 *
 * Entity inventorying reuses the #16 [TokenInventoryCollector]; the XML legality parse, whole
 * entity-literal comparison and double-escape negative live in [EntityConservationAssert], which
 * the #28 failure-dedup ticket can reuse as well. Real platform formatter fidelity (the detached
 * `.sql` document and `<root>` fragment round-trip) lives in
 * [io.github.shuora.mybatissqlformatter.entities.EntityPreservationPlatformTest].
 */
class EntityPreservationTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private val input: String =
        TestDataPaths.resolve("fixtures/entities-mapper.xml")
            .toFile().readText(StandardCharsets.UTF_8)

    @Test
    fun `entities in SQL body and OGNL attribute value are conserved and the output is well-formed XML`() {
        val formatter = MapperXmlFormatter(
            PureSqlStatementFormatter(RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }),
            RecordingHost(),
        )

        val output = formatter.format(input, xmlStyle, sqlStyle)

        val root = assertWellFormed("entities mapper", output)
        assertEquals("mapper", root?.localName)
        assertConserved("whole file", collect(input), collect(output))
        assertEntityLiteralsConserved("whole file", input, output)
        assertNoDoubleEscapeIntroduced("whole file", input, output)

        assertEquals(
            "prolog (XML declaration + leading comment) must stay byte-identical",
            MapperFixtureSupport.prolog(input),
            MapperFixtureSupport.prolog(output),
        )

        val inputStatements = MapperFixtureSupport.statements(input).associateBy { it.id }
        val outputStatements = MapperFixtureSupport.statements(output).associateBy { it.id }
        assertEquals("statement ids must be preserved", inputStatements.keys, outputStatements.keys)

        // Supported dynamic statement (#17): boundary tag source and its OGNL attribute value stay
        // verbatim; the SQL island inside <if> follows the SQL style. The full quoted attribute
        // value carrying entities is copied from the original tag token text.
        val ognl = inputStatements.getValue("selectWithOgnlEntityValue")
        assertTrue("dynamic statement id must be preserved", outputStatements.containsKey(ognl.id))
        assertTrue(output.contains("<where>") && output.contains("</where>") && output.contains("</if>"))
        assertTrue(output.contains("AND x = #{x}"))
        assertTrue(
            "OGNL attribute value with entities must survive byte-for-byte",
            output.contains(
                """test="a &lt; b and c &amp;&amp; d and q == &quot;x&quot; and s == &apos;y&apos; and nl = &#10; and hex = &#x41;""",
            ),
        )

        // CDATA section with entity-shaped text: the section stays verbatim and its interior is
        // not interpreted as entities (non-conflict lock; CDATA ownership is ticket #23).
        val cdata = collect(input).cdata.single()
        assertTrue("CDATA section with entity-shaped text must survive verbatim", output.contains(cdata))
        assertEquals("CDATA inventory must be conserved", collect(input).cdata, collect(output).cdata)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second combination pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `double-escaped source entity is preserved without collapsing or decoding`() {
        val formatter = MapperXmlFormatter(
            PureSqlStatementFormatter(RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }),
            RecordingHost(),
        )

        val output = formatter.format(input, xmlStyle, sqlStyle)

        // The escaped ampersand entity reference and the spelling's own characters are preserved;
        // the SQL Layer owns gaps inside an eligible island, so whole-spelling contiguity across a
        // SQL line wrap is not asserted here (see EntityConservationAssert KDoc). What must not
        // happen is decode: the source `&amp;lt;` must not come back as the bare entity `&lt;` at
        // its source spot, and the output must stay well-formed XML.
        assertTrue(
            "the double escape must not decode back to a bare '&lt;' at its source spot",
            !output.contains("esc = &lt;"),
        )
        assertConserved("double-escape mapper", collect(input), collect(output))
        assertEntityLiteralsConserved("double-escape mapper", input, output)
        assertNoDoubleEscapeIntroduced("double-escape mapper", input, output)
        assertWellFormed("double-escape mapper", output)
    }

    @Test
    fun `bare entities must not be double-escaped by the formatter`() {
        val bare = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.mapper.BareEntityMapper">
                <select id="bareOperators" resultType="User">
                    SELECT id FROM users WHERE a &lt; b AND c &gt; d AND e &amp; f AND g = &quot;q&quot; AND h = &apos;y&apos; AND nl = &#10; AND hex = &#x41;
                </select>
            </mapper>
        """.trimIndent()

        val formatter = MapperXmlFormatter(
            PureSqlStatementFormatter(RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }),
            RecordingHost(),
        )

        val output = formatter.format(bare, xmlStyle, sqlStyle)

        assertWellFormed("bare entity mapper", output)
        assertConserved("bare entity mapper", collect(bare), collect(output))
        assertEquals("no double-escaped spelling may appear in the output", emptyList<String>(), doubleEscapedLiterals(output))
        assertTrue("output must not introduce '&amp;lt;'", !output.contains("&amp;lt;"))
        assertTrue("output must not introduce '&amp;gt;'", !output.contains("&amp;gt;"))
        assertTrue("output must not introduce '&amp;amp;'", !output.contains("&amp;amp;"))
        assertTrue("output must not introduce '&amp;quot;'", !output.contains("&amp;quot;"))
        assertTrue("output must not introduce '&amp;apos;'", !output.contains("&amp;apos;"))
    }

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    private class RecordingEngine(
        private val outcome: (String) -> SqlIslandOutcome,
    ) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome = outcome(sql)
    }

    private class RecordingHost : XmlFragmentHost {
        override fun formatFragment(fragment: String): String? = fragment
    }
}
