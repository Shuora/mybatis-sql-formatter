package io.github.shuora.mybatissqlformatter.combination

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.sql.PlaceholderGuard
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-seam coverage for the #44 layer reversal (ADR-0023 §2): the XML Layer runs first and owns
 * the final tag layout; the SQL Layer then replaces only the opaque SQL text segment on the
 * XML-layer result and places it on the Base Column (parent element indentation + one XML indent
 * unit). Tags, attributes and blank lines are never touched by the SQL Layer.
 *
 * The platform XML and SQL formatters are replaced by recording fakes; real formatter fidelity
 * lives in the platform legs.
 */
class XmlFirstSegmentFormattingTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    @Test
    fun `xml layer runs first and the sql segment is replaced on the xml-layer result`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_SINGLE_LINE, xmlStyle, sqlStyle)

        // The XML host receives the raw source fragment: the SQL Layer did not run before it.
        assertEquals(1, host.fragments.size)
        assertTrue(
            "XML host must receive the source fragment before any SQL reform",
            host.fragments[0].contains("select  id"),
        )

        // The eligible pure statement reaches the SQL engine once, as the masked source island.
        assertEquals(1, engine.islands.size)
        assertEquals(
            PlaceholderGuard.mask(SOURCE_BODY_SINGLE_LINE).masked.trim(),
            engine.islands[0].trim(),
        )

        // SQL segment sits on the Base Column: parent indentation (4 spaces) + one indent unit.
        assertTrue(
            "reformatted SQL segment must sit on the Base Column",
            output.contains("        select id, name from users where id = #{id}"),
        )
        // Tags are the XML Layer's bytes; the SQL Layer only replaced the text segment.
        assertTrue(output.contains("""<select id="selectById" resultType="map">"""))
        assertTrue(output.contains("</select>"))
        PlaceholderConservation.assertConserved("xml-first segment", INPUT_SINGLE_LINE, output)
    }

    @Test
    fun `every reformatted sql line shares the same base column and is shifted as a block`() {
        val host = RecordingHost()
        val engine = RecordingEngine { masked ->
            SqlIslandOutcome.Available(
                masked.replace("\r\n", "\n").split("\n").joinToString("\n") { it.trim() },
                "Generic",
            )
        }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_MULTI_LINE, xmlStyle, sqlStyle)

        // Parent indent 4 spaces + one 4-space unit = 8 spaces on every non-blank SQL line.
        val sqlLines = output.lines().filter { it.trimStart().startsWith("SELECT") || it.trimStart().startsWith("FROM") || it.trimStart().startsWith("WHERE") }
        assertEquals(3, sqlLines.size)
        sqlLines.forEach { line ->
            assertTrue("line '$line' must carry the Base Column indentation", line.startsWith("        "))
            assertTrue("no SQL line may keep its own deeper indent", !line.startsWith("         SELECT") && !line.startsWith("         FROM") && !line.startsWith("         WHERE"))
        }
        assertTrue(output.contains("        WHERE id = #{id}"))
    }

    @Test
    fun `statement carrying a boundary tag keeps the xml-layer body and reaches no sql engine`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available("select 1", "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_DYNAMIC, xmlStyle, sqlStyle)

        assertTrue("boundary statement must not reach the SQL engine", engine.islands.isEmpty())
        assertTrue("boundary tag and source SQL text keep the XML Layer result", output.contains("<if test=\"x != null\">AND x = #{x}</if>"))
        assertTrue(output.contains("SELECT 1"))
    }

    @Test
    fun `unavailable sql support keeps the xml-only composition`() {
        val host = RecordingHost()
        val unavailable = RecordingEngine {
            SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "test degradation")
        }
        val chained = MapperXmlFormatter(PureSqlStatementFormatter(unavailable), host)
            .format(INPUT_SINGLE_LINE, xmlStyle, sqlStyle)
        val xmlOnly = MapperXmlFormatter(xmlHost = RecordingHost())
            .format(INPUT_SINGLE_LINE, xmlStyle, sqlStyle)

        assertEquals("without SQL support the chain must equal the XML-only composition", xmlOnly, chained)
    }

    @Test
    fun `second format pass leaves the xml-first output unchanged`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val first = formatter.format(INPUT_MULTI_LINE, xmlStyle, sqlStyle)
        val second = formatter.format(first, xmlStyle, sqlStyle)

        assertEquals("second pass must be byte-for-byte stable", first, second)
        PlaceholderConservation.assertConserved("idempotent xml-first", INPUT_MULTI_LINE, second)
    }

    @Test
    fun `sql layer leaves the tag bytes produced by the xml layer untouched`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val xmlOnlyHost = RecordingHost()
        val chainedHost = RecordingHost()

        val xmlOnly = MapperXmlFormatter(xmlHost = xmlOnlyHost).format(INPUT_SINGLE_LINE, xmlStyle, sqlStyle)
        val chained = MapperXmlFormatter(PureSqlStatementFormatter(engine), chainedHost)
            .format(INPUT_SINGLE_LINE, xmlStyle, sqlStyle)

        val openXml = xmlOnly.substringAfter("<select").substringBefore('>')
        val openChained = chained.substringAfter("<select").substringBefore('>')
        assertEquals("open tag attributes must be the XML Layer's bytes", openXml, openChained)
        assertTrue("close tag preserved", chained.contains("</select>"))
    }

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    private class RecordingEngine(
        private val outcome: (String) -> SqlIslandOutcome,
    ) : SqlIslandEngine {
        val islands: MutableList<String> = mutableListOf()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            islands += sql
            return outcome(sql)
        }
    }

    private class RecordingHost : XmlFragmentHost {
        val fragments: MutableList<String> = mutableListOf()

        override fun formatFragment(fragment: String): String? {
            fragments += fragment
            return fragment
        }
    }

    private companion object {
        const val SOURCE_BODY_SINGLE_LINE = "select  id,  name from  users where id = #{id}"

        val INPUT_SINGLE_LINE = """
            <mapper namespace="com.example.Mapper">
                <select id="selectById" resultType="map">select  id,  name from  users where id = #{id}</select>
            </mapper>
        """.trimIndent()

        val INPUT_MULTI_LINE = """
            <mapper namespace="com.example.Mapper">
                <select id="selectById" resultType="map">
                    SELECT id, name
                    FROM users
                    WHERE id = #{id}
                </select>
            </mapper>
        """.trimIndent()

        val INPUT_DYNAMIC = """
            <mapper namespace="com.example.Mapper">
                <select id="dynamic"><if test="x != null">AND x = #{x}</if>SELECT 1</select>
            </mapper>
        """.trimIndent()
    }
}
