package io.github.shuora.mybatissqlformatter.combination

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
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
 * Pure-seam coverage for the #44 layer reversal (ADR-0023 §2) and the #45 structural segment rule:
 * the XML Layer runs first and owns the final tag layout; the SQL Layer then replaces only the opaque
 * SQL text segment on the XML-layer result and places it on the Base Column (parent element
 * indentation + one XML indent unit). Carving follows the XML structure only: every non-blank text
 * node is a segment, child element boundaries are segment boundaries, and no tag is classified by
 * name. Tags, attributes and blank lines are never touched by the SQL Layer.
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

        // This fixture shares the segment and its open tag on one line; the segment therefore keeps
        // the head's current column instead of moving onto the parent-plus-one Base Column.
        assertTrue(
            "inline reformatted SQL keeps the shared open-tag line",
            output.contains(""">select id, name from users where id = #{id}"""),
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
    fun `nested structural segments reach the engine in document order and keep tag and OGNL bytes`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_DYNAMIC, xmlStyle, sqlStyle)

        // The `<if>` text and the following top-level text are two structural segments, in
        // document order: carving follows the XML tree, not an old statement-level grouping.
        assertEquals(2, engine.islands.size)
        assertTrue("first segment is the <if> text", engine.islands[0].contains("AND"))
        assertTrue("second segment is the top-level SQL", engine.islands[1].contains("SELECT"))
        assertTrue("no tag markup reaches the engine", engine.islands.none { it.contains("<") })
        assertTrue("no OGNL attribute reaches the engine", engine.islands.none { it.contains("test=") })

        assertTrue(output.contains("""<if test="x != null">"""))
        assertTrue(output.contains("</if>"))
        assertTrue("placeholder inside the nested segment is restored", output.contains("AND x = #{x}"))
        PlaceholderConservation.assertConserved("structural segments", INPUT_DYNAMIC, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `three-level nesting shifts each segment to its own base column one level deeper per tag`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_NESTED_THREE_LEVEL, xmlStyle, sqlStyle)

        assertEquals(2, engine.islands.size)
        // select indent 4 + one unit = 8 for the top-level segment;
        // if indent 12 + one unit = 16 for the segment nested under <where>/<if>.
        assertTrue(output.contains("        SELECT id FROM t"))
        assertTrue(output.contains("                AND a = #{x}"))
        assertTrue(output.contains("""<if test="x != null">"""))
        PlaceholderConservation.assertConserved("three-level nesting", INPUT_NESTED_THREE_LEVEL, output)
    }

    @Test
    fun `where bare condition and if nested foreach carve as separate structural islands`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_MIXED_NESTED, xmlStyle, sqlStyle)

        assertEquals(4, engine.islands.size)
        assertTrue("top-level SQL island", engine.islands[0].contains("SELECT id FROM t"))
        assertTrue("bare where-condition island", engine.islands[1].contains("bare"))
        assertTrue("nested if island", engine.islands[2].contains("x"))
        assertTrue("foreach island inside if", engine.islands[3].contains("id"))
        assertTrue(output.contains("""<where>"""))
        assertTrue(output.contains("""<if test="x != null">"""))
        assertTrue(output.contains("""<foreach collection="ids" item="id">"""))
        PlaceholderConservation.assertConserved("mixed where/if/foreach", INPUT_MIXED_NESTED, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `nested if and foreach islands are stable across three formatting passes`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val first = formatter.format(INPUT_MIXED_NESTED, xmlStyle, sqlStyle)
        val second = formatter.format(first, xmlStyle, sqlStyle)
        val third = formatter.format(second, xmlStyle, sqlStyle)

        assertEquals("second pass must be byte-for-byte stable", first, second)
        assertEquals("third pass must be byte-for-byte stable", second, third)
        assertTrue(
            "every engine island must be independent of its XML Base Column: ${engine.islands}",
            // Since issue #55 an island is a slice of the assembled statement input, so it may carry
            // the boundary whitespace around it; what matters is that its head never starts inside
            // the XML Base Column.
            engine.islands.all { island ->
                val head = island.lines().firstOrNull { it.isNotBlank() }
                head != null && !head.startsWith(" ") && !head.startsWith("\t")
            },
        )
        PlaceholderConservation.assertConserved("three-pass nested if/foreach", INPUT_MIXED_NESTED, third)
    }

    @Test
    fun `blank text nodes do not prevent source target alignment on the first pass`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = PureSqlStatementFormatter(engine)

        val source = """
            <mapper namespace="com.example.Mapper"><select id="compact">SELECT id, name FROM users<where><if test="x != null">AND x = #{x}</if></where></select></mapper>
        """.trimIndent()
        val target = """
            <mapper namespace="com.example.Mapper">
                <select id="compact">
                    SELECT id, name FROM users
                    <where>
                        <if test="x != null">AND x = #{x}</if>
                    </where>
                </select>
            </mapper>
        """.trimIndent()

        val output = formatter.formatAfterXml(target, source, sqlStyle, xmlStyle, FormatProgress.NONE)

        assertEquals(2, engine.islands.size)
        assertTrue("top SQL island reaches the engine on the first pass", engine.islands[0].contains("SELECT"))
        assertTrue("nested if island reaches the engine on the first pass", engine.islands[1].contains("AND"))
        assertTrue(output.contains("SELECT id, name FROM users"))
        assertTrue(output.contains("AND x = #{x}"))
        PlaceholderConservation.assertConserved("blank-node alignment", source, output)
    }

    @Test
    fun `rebuilt inline-tail island keeps its closing tag on the shared source line`() {
        val engine = RecordingEngine { SqlIslandOutcome.Available("SELECT id, name\nFROM users u", "Generic") }
        val formatter = PureSqlStatementFormatter(engine)

        val source = """
            <mapper namespace="com.example.Mapper"><select id="closeInline">SELECT id, name FROM users u</select></mapper>
        """.trimIndent()
        val target = """
            <mapper namespace="com.example.Mapper">
                <select id="closeInline">
                    SELECT id, name FROM users u
                </select>
            </mapper>
        """.trimIndent()

        val first = formatter.formatAfterXml(target, source, sqlStyle, xmlStyle, FormatProgress.NONE)
        assertEquals(1, engine.islands.size)
        assertTrue("the closing tag must stay on the island's last shared line. Actual:\n$first", first.contains("FROM users u</select>"))
        assertTrue("the SQL layer must not move the closing tag to its own line", !first.contains("\n                </select>"))

        val second = formatter.formatAfterXml(first, first, sqlStyle, xmlStyle, FormatProgress.NONE)
        assertEquals("second pass must preserve the inline closing tag", first, second)
        PlaceholderConservation.assertConserved("inline closing tag", source, second)
    }

    @Test
    fun `rebuilt multi-line sql segment preserves the next sibling tag xml layer indent`() {
        val host = RecordingHost()
        val engine = RecordingEngine { masked ->
            if (masked.contains("x")) {
                SqlIslandOutcome.Available(masked, "Generic")
            } else {
                SqlIslandOutcome.Available("SELECT id\nFROM users", "Generic")
            }
        }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_SIBLING_INDENT, xmlStyle, sqlStyle)

        assertEquals(2, engine.islands.size)
        assertTrue(
            "the sibling <where> stays one indent deeper than <select>",
            output.contains("\n        <where>"),
        )
        assertTrue(
            "the nested <if> stays one indent deeper than <where>",
            output.contains("\n            <if test=\"x != null\">"),
        )
        PlaceholderConservation.assertConserved("sibling tag indent", INPUT_SIBLING_INDENT, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `text islands on both sides of an opaque include reach the engine in document order`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_INCLUDE_SIBLINGS, xmlStyle, sqlStyle)

        assertEquals(2, engine.islands.size)
        assertTrue("segment before <include> reaches the engine", engine.islands[0].contains("SELECT"))
        assertTrue("segment after <include> reaches the engine", engine.islands[1].contains("WHERE"))
        assertTrue("include markup never reaches the SQL engine", engine.islands.none { it.contains("<include") })
        assertTrue("before-include SQL is normalized by the engine", output.contains("SELECT a, b FROM t"))
        assertTrue("after-include SQL reaches the engine", output.contains("WHERE c = #{c}"))
        assertTrue(output.contains("""<include refid="cols"/>"""))
        PlaceholderConservation.assertConserved("islands around <include>", INPUT_INCLUDE_SIBLINGS, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `inline sql keeps the shared tag lines and aligns continuation to the head column`() {
        val host = RecordingHost()
        val engine = RecordingEngine {
            SqlIslandOutcome.Available("AND x\n= _MsfPh0000_", "Generic")
        }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_INLINE_SHARED_LINES, xmlStyle, sqlStyle)

        val expectedHeadPrefix = INPUT_INLINE_SHARED_LINES.substringBefore("AND x").substringAfterLast('\n')
        val continuation = output.lines().single { it.trimStart().startsWith("=") }
        assertEquals(
            "continuation must align to the segment head's current column",
            expectedHeadPrefix.length,
            continuation.takeWhile { it == ' ' }.length,
        )
        assertTrue("first SQL line stays after the shared <if> open tag", output.contains("""<if test="x != null">AND x"""))
        assertTrue("last SQL line stays before the shared closing tags", output.contains("= #{x}</if></select>"))
        PlaceholderConservation.assertConserved("inline shared line", INPUT_INLINE_SHARED_LINES, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `foreach set trim choose when otherwise and selectKey recurse as xml structure and conserve tags`() {
        val host = RecordingHost()
        val engine = RecordingEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = MapperXmlFormatter(PureSqlStatementFormatter(engine), host)

        val output = formatter.format(INPUT_STRUCTURED, xmlStyle, sqlStyle)

        // Nine text-node segments: select top, foreach, trim>if, choose>when, choose>otherwise,
        // update top, set>if, selectKey, insert top.
        assertEquals(9, engine.islands.size)
        assertTrue("selectKey SQL reaches the engine like any nested element", engine.islands.any { it.contains("nextval") })

        assertTrue(output.contains("""<foreach collection="ids" item="id">"""))
        assertTrue(output.contains("""<trim prefix="WHERE" prefixOverrides="AND">"""))
        assertTrue(output.contains("<choose>"))
        assertTrue(output.contains("<when test=\"h != null\">"))
        assertTrue(output.contains("<otherwise>"))
        assertTrue(output.contains("<set>"))
        assertTrue(output.contains("""<selectKey keyProperty="id" order="BEFORE" resultType="long">"""))
        assertTrue(output.contains("</selectKey>"))
        assertTrue(output.contains("#{id}"))
        assertTrue(output.contains("#{name}"))
        PlaceholderConservation.assertConserved("structured containers", INPUT_STRUCTURED, output)

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("second pass must be byte-for-byte stable", output, second)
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
        /**
         * Islands the engine saw, in document order. Since issue #55 a multi-island statement reaches
         * the engine as one assembled statement text, so the recorded inputs are split back at the
         * statement-boundary sentinels: these assertions are about islands, not about the envelope.
         */
        val islands: MutableList<String> = mutableListOf()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            islands += io.github.shuora.mybatissqlformatter.sql.SqlIslandReformer.splitStatementInput(sql)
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

        val INPUT_NESTED_THREE_LEVEL = """
            <mapper namespace="com.example.Mapper">
                <select id="nested">
                    SELECT id FROM t
                    <where>
                        <if test="x != null">
                            AND a = #{x}
                        </if>
                    </where>
                </select>
            </mapper>
        """.trimIndent()

        val INPUT_MIXED_NESTED = """
            <mapper namespace="com.example.Mapper">
                <select id="mixed">
                    SELECT id FROM t
                    <where>
                        AND bare = #{bare}
                        <if test="x != null">
                            AND x = #{x}
                            <foreach collection="ids" item="id">AND id = #{id}</foreach>
                        </if>
                    </where>
                </select>
            </mapper>
        """.trimIndent()

        val INPUT_INLINE_SHARED_LINES = """
            <mapper namespace="com.example.Mapper">
                <select id="inline"><if test="x != null">AND x = #{x}</if></select>
            </mapper>
        """.trimIndent()

        val INPUT_INCLUDE_SIBLINGS = """
            <mapper namespace="com.example.Mapper">
                <select id="includeIslands">SELECT   a,   b   FROM t <include refid="cols"/> WHERE c = #{c}</select>
            </mapper>
        """.trimIndent()

        val INPUT_SIBLING_INDENT = """
            <mapper namespace="com.example.Mapper">
                <select id="siblingIndent" resultType="map">
                    SELECT id
                    FROM users
                    <where>
                        <if test="x != null">AND x = #{x}</if>
                    </where>
                </select>
            </mapper>
        """.trimIndent()

        val INPUT_STRUCTURED = """
            <mapper namespace="com.example.Mapper">
                <select id="s">
                    SELECT id FROM t
                    <foreach collection="ids" item="id">AND id = #{id}</foreach>
                    <trim prefix="WHERE" prefixOverrides="AND">
                        <if test="g != null">AND g = #{g}</if>
                    </trim>
                    <choose>
                        <when test="h != null">AND h = #{h}</when>
                        <otherwise>AND i = 1</otherwise>
                    </choose>
                </select>
                <update id="u">
                    UPDATE t
                    <set><if test="j != null">name = #{j},</if></set>
                </update>
                <insert id="k">
                    <selectKey keyProperty="id" order="BEFORE" resultType="long">SELECT nextval('seq')</selectKey>
                    INSERT INTO t (name) VALUES (#{name})
                </insert>
            </mapper>
        """.trimIndent()
    }
}
