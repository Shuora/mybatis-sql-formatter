package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.sql.PlatformStatementLayout.WeldResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for [PlatformStatementLayout] (spec #64, tickets #65 / #66 / #67).
 * No platform type is involved: the engine text is built and welded directly so every rejection /
 * restore-failure reason and every marker-column rule can be pinned independently of the SQL
 * formatter's exact whitespace choices.
 */
class PlatformStatementLayoutTest {

    private fun build(body: String): PlatformStatementLayout.StatementModel =
        assertNotNull("expected a supported statement body", PlatformStatementLayout.build(body))
            .let { PlatformStatementLayout.build(body)!! }

    private fun adopted(
        model: PlatformStatementLayout.StatementModel,
        formatted: String,
        tabSize: Int = 4,
        baseIndent: String = "",
    ): String {
        val result = PlatformStatementLayout.weld(model, formatted, tabSize, baseIndent)
        assertTrue("expected Adopted, got $result", result is WeldResult.Adopted)
        return (result as WeldResult.Adopted).body
    }

    @Test
    fun `markers are numbered once and retreat from a colliding source comment namespace`() {
        val body = "select /*__MSFTAG_1__*/ 1 from t\n<if test=\"a != null\">\n    and a = 1\n</if>"
        val model = build(body)

        assertEquals("/*__MSFTAG1_", model.syntax.head)
        val markers = model.markers
        assertTrue(markers.isNotEmpty())
        assertEquals((1..markers.size).toList(), markers.map { it.id })
        val matches = model.syntax.regex.findAll(model.engineText).toList()
        assertEquals(markers.size, matches.size)
        assertEquals((1..markers.size).toList(), matches.map { it.groupValues[1].toInt() })
        assertTrue("original colliding comment stays in the engine text", model.engineText.contains("/*__MSFTAG_1__*/"))
        assertFalse(model.syntax.regex.containsMatchIn("/*__MSFTAG_1__*/"))

        val both = "select /*__MSFTAG_1__*/ /*__MSFTAG1_2__*/ 1 from t"
        assertEquals("/*__MSFTAG2_", build(both).syntax.head)
    }

    @Test
    fun `weld rejects unchanged output, lost duplicated or reordered markers`() {
        val model = build("select * from t\n<if test=\"a != null\">\n    where a = 1\n</if>")
        val first = model.syntax.marker(1)
        val second = model.syntax.marker(2)

        assertEquals(WeldResult.Rejected("OUTPUT_UNCHANGED"), PlatformStatementLayout.weld(model, model.engineText, 4))
        assertEquals(
            WeldResult.Rejected("MARKER_INVENTORY"),
            PlatformStatementLayout.weld(model, model.engineText.replace(first, "") + "\n", 4),
        )
        assertEquals(
            WeldResult.Rejected("MARKER_INVENTORY"),
            PlatformStatementLayout.weld(model, model.engineText.replace(second, first) + "\n", 4),
        )
        val reordered = model.engineText.replace(first, "@@").replace(second, first).replace("@@", second) + "\n"
        assertEquals(WeldResult.Rejected("MARKER_INVENTORY"), PlatformStatementLayout.weld(model, reordered, 4))
    }

    @Test
    fun `ghost tokens exist only for clause-bearing containers`() {
        val body = """
            select * from t
            <where><if test="a != null">and a = 1</if></where>
            <set><if test="b != null">b = 2,</if></set>
            <trim prefix="(" suffix=")" prefixOverrides="or">
                <if test="c != null">or c = 3</if>
            </trim>
            <foreach item="x" collection="xs" open="(" separator="," close=")">
                #{x}
            </foreach>
            <choose><when test="d != null">d = 4</when><otherwise>e = 5</otherwise></choose>
            <include refid="frag"/>
            <bind name="n" value="'x'"/>
        """.trimIndent()
        val model = build(body)

        fun ghosts(name: String, kind: PlatformStatementLayout.Marker.Kind): List<List<String>> =
            model.markers.filter { it.name == name && it.kind == kind }.map { it.ghostTokens }

        assertEquals(listOf(listOf("where")), ghosts("where", PlatformStatementLayout.Marker.Kind.OPEN))
        assertEquals(listOf(emptyList<String>()), ghosts("where", PlatformStatementLayout.Marker.Kind.CLOSE))
        assertEquals(listOf(listOf("set")), ghosts("set", PlatformStatementLayout.Marker.Kind.OPEN))
        assertEquals(listOf(emptyList<String>()), ghosts("set", PlatformStatementLayout.Marker.Kind.CLOSE))
        assertEquals(listOf(listOf("(")), ghosts("trim", PlatformStatementLayout.Marker.Kind.OPEN))
        assertEquals(listOf(listOf(")")), ghosts("trim", PlatformStatementLayout.Marker.Kind.CLOSE))
        assertEquals(listOf(listOf("(")), ghosts("foreach", PlatformStatementLayout.Marker.Kind.OPEN))
        assertEquals(listOf(listOf(")")), ghosts("foreach", PlatformStatementLayout.Marker.Kind.CLOSE))
        for (name in listOf("choose", "if", "when", "otherwise")) {
            assertTrue("'$name' contributes no ghost", ghosts(name, PlatformStatementLayout.Marker.Kind.OPEN).all { it.isEmpty() })
            assertTrue("'$name' close contributes no ghost", ghosts(name, PlatformStatementLayout.Marker.Kind.CLOSE).all { it.isEmpty() })
        }
        assertEquals(listOf(emptyList<String>()), ghosts("include", PlatformStatementLayout.Marker.Kind.LEAF))
        assertEquals(listOf(emptyList<String>()), ghosts("bind", PlatformStatementLayout.Marker.Kind.LEAF))
    }

    @Test
    fun `trim and foreach without clause attributes contribute no ghost tokens`() {
        val body = "<trim><if test=\"a != null\">a = 1</if></trim>\n<foreach collection=\"xs\">#{x}</foreach>"
        val model = build(body)

        for (name in listOf("trim", "foreach")) {
            for (kind in listOf(PlatformStatementLayout.Marker.Kind.OPEN, PlatformStatementLayout.Marker.Kind.CLOSE)) {
                val marker = model.markers.single { it.name == name && it.kind == kind }
                assertTrue("$name $kind has no ghost", marker.ghostTokens.isEmpty())
            }
        }
    }

    @Test
    fun `a missing ghost token rejects the weld instead of silently dropping the clause`() {
        val model = build("<where>and a = 1</where>")
        assertEquals(listOf("where"), model.markers[0].ghostTokens)

        val formatted = model.engineText.replace("where", "") + "\n"
        assertEquals(WeldResult.Rejected("GHOST_TOKEN_LOST"), PlatformStatementLayout.weld(model, formatted, 4))
    }

    @Test
    fun `prefix override is stripped for the engine and reinserted before the first content`() {
        val model = build("select * from t\n<where>\n    and a = 1\n</where>")
        assertEquals(listOf("and"), model.reinserts.map { it.token })
        assertFalse("engine text must not carry a dangling and after where", model.engineText.contains("where and"))

        val formatted = model.engineText.replace("\n", "\n  ") + "\n"
        val body = adopted(model, formatted)
        assertTrue(body.contains("<where>"))
        assertTrue(body.lines().any { it.trim() == "and a = 1" })
        assertTrue(body.contains("</where>"))
        assertFalse("keyword is reinserted once", body.contains("and and"))
    }

    @Test
    fun `trim prefixOverrides list is stripped case-insensitively`() {
        val model = build("<trim prefix=\"(\" suffix=\")\" prefixOverrides=\"or | and \">\n    OR a = 1\n</trim>")
        assertEquals(listOf("OR"), model.reinserts.map { it.token })
        assertFalse(model.engineText.contains("OR a = 1"))

        val formatted = model.engineText.replace("\n", "\n  ") + "\n"
        val body = adopted(model, formatted)
        assertTrue(body.lines().any { it.trim() == "OR a = 1" })
        assertTrue(body.contains("<trim prefix=\"(\" suffix=\")\" prefixOverrides=\"or | and \">"))
    }

    @Test
    fun `a prefix override that cannot be reinserted is a restore failure`() {
        val model = build("<where>and a = 1</where>")
        val syn = model.syntax
        val formatted = "  ${syn.marker(1)} where\n  ${syn.marker(2)}\n"
        assertEquals(
            WeldResult.RestoreFailed("PREFIX_OVERRIDE_REINSERT"),
            PlatformStatementLayout.weld(model, formatted, 4),
        )
    }

    @Test
    fun `opaque markup keeps its bytes while marker-only tags follow the platform columns and nesting`() {
        val model = build(
            """
            <where>
                <if test="a != null">
                    a = 1
                </if>
            </where>
            """.trimIndent(),
        )
        val syn = model.syntax
        val formatted = buildString {
            append("      ${syn.marker(1)} where\n")
            append("          ${syn.marker(2)}\n")
            append("              a = 1\n")
            append("          ${syn.marker(3)}\n")
            append("      ${syn.marker(4)}\n")
        }

        val body = adopted(model, formatted)
        assertEquals(
            listOf(
                "      <where>",
                "          <if test=\"a != null\">",
                "              a = 1",
                "          </if>",
                "      </where>",
            ),
            body.split("\n"),
        )
    }

    @Test
    fun `an inline marker stays on its SQL line without adding a break`() {
        val model = build("select *\nfrom t where <if test=\"a != null\">a = 1</if>")
        val syn = model.syntax
        val formatted = """
            |    select *
            |    from t
            |    where ${syn.marker(1)} a = 1 ${syn.marker(2)}
        """.trimMargin()

        val body = adopted(model, formatted)
        assertEquals(
            listOf(
                "    select *",
                "    from t",
                "    where <if test=\"a != null\"> a = 1 </if>",
            ),
            body.split("\n"),
        )
    }

    @Test
    fun `CDATA and XML comment continuations are verbatim and never take the base indent`() {
        val model = build(
            """
            select *
            from t
            <!-- keep
                inner comment -->
            <![CDATA[
                a < b
            ]]>
            """.trimIndent(),
        )
        val syn = model.syntax
        val formatted = buildString {
            append("    select *\n")
            append("    from t\n")
            append("      ${syn.marker(1)}\n")
            append("      ${syn.marker(2)}\n")
        }

        val body = adopted(model, formatted, baseIndent = "        ")
        assertTrue(body.contains("<!-- keep\n    inner comment -->"))
        assertTrue(body.contains("<![CDATA[\n    a < b\n]]>"))
        val lines = body.split("\n")
        val commentContinuation = lines.single { it.contains("inner comment -->") }
        assertFalse("comment continuation must not take base indent", commentContinuation.startsWith("        "))
        val cdataInner = lines.single { it.contains("a < b") }
        assertFalse("CDATA interior must not take base indent", cdataInner.startsWith("        "))
        assertTrue("SQL lines still take the base indent", lines.first().startsWith("            select *"))
    }

    @Test
    fun `placeholders entities and chained entities round-trip byte-for-byte`() {
        val model = build("select * from t where a &lt;= #{a} and b &gt;= '\${b}' and c &amp; 1 and d = '&amp;&lt;'")
        assertEquals(2, model.placeholders.size)
        assertEquals(listOf("&amp;&lt;"), model.entityChains)

        val formatted = model.engineText.replace("\n", "\n  ") + "\n"
        val body = adopted(model, formatted)
        assertTrue(body.contains("a &lt;= #{a}"))
        assertTrue(body.contains("b &gt;= '\${b}'"))
        assertTrue(body.contains("c &amp; 1"))
        assertTrue(body.contains("d = '&amp;&lt;'"))
    }

    @Test
    fun `placeholder entity and chained entity round-trip failures are restore failures`() {
        val placeholderModel = build("select * from t where a = #{a}")
        val placeholderBad = Regex("_MsfPh\\d+_", RegexOption.IGNORE_CASE)
            .replace(placeholderModel.engineText, "0") + "\n"
        assertEquals(
            WeldResult.RestoreFailed("PLACEHOLDER_ROUNDTRIP"),
            PlatformStatementLayout.weld(placeholderModel, placeholderBad, 4),
        )

        val entityModel = build("select * from t where a &lt; 1")
        val entityBad = entityModel.engineText.replace("<", ">") + "\n"
        assertEquals(
            WeldResult.RestoreFailed("ENTITY_ROUNDTRIP"),
            PlatformStatementLayout.weld(entityModel, entityBad, 4),
        )

        val chainModel = build("select '&amp;&lt;' from t")
        val chainBad = Regex("_MsfXe\\d+_").replace(chainModel.engineText, "x") + "\n"
        assertEquals(
            WeldResult.RestoreFailed("ENTITY_CHAIN_ROUNDTRIP"),
            PlatformStatementLayout.weld(chainModel, chainBad, 4),
        )
    }

    @Test
    fun `selectKey is an opaque nested statement marker while unknown elements are unsupported`() {
        val selectKey = build("select 1\n<selectKey order=\"BEFORE\">select 2</selectKey>")
        val marker = selectKey.markers.single()
        assertEquals("selectkey", marker.name)
        assertEquals(PlatformStatementLayout.Marker.Kind.LEAF, marker.kind)
        assertEquals("<selectKey order=\"BEFORE\">select 2</selectKey>", marker.tagText)
        assertTrue(marker.ghostTokens.isEmpty())
        val insert = build("insert into t (id) values (#{id})\n<selectKey keyProperty=\"id\" order=\"AFTER\">select 1</selectKey>")
        assertEquals(listOf("selectkey"), insert.markers.map { it.name })

        assertNull(PlatformStatementLayout.build("<property name=\"a\" value=\"b\"/>"))
        assertNull(PlatformStatementLayout.build("<futureTag>select 1</futureTag>"))
        assertNull(PlatformStatementLayout.build("<where>select 1"))
        assertNull(PlatformStatementLayout.build(""))
    }

    @Test
    fun `engine text canonicalises line bases outside string literals only`() {
        val model = build("select *\n  from t\n    where x = 'a\n   b'")
        val lines = model.engineText.split("\n")
        assertEquals("    select *", lines[0])
        assertEquals("    from t", lines[1])
        assertEquals("    where x = 'a", lines[2])
        assertEquals("   b'", lines[3])
    }

    private val includeXml = """
        <mapper namespace="demo">
            <sql id="versionDetailColumns">
                select v.report_id, v.version_no from rpt_version v
            </sql>
        </mapper>
    """.trimIndent()

    private fun buildWithIncludes(body: String, xml: String = includeXml): PlatformStatementLayout.StatementModel =
        PlatformStatementLayout.build(body, SqlIncludeIndex.scan(xml))
            ?: error("expected a supported statement body")

    @Test
    fun `own-line local include expands into the engine text with a paired end marker`() {
        val body = "<include refid=\"versionDetailColumns\"/>\nwhere v.report_id = 1\norder by v.version_no desc"
        val model = buildWithIncludes(body)
        val (start, end) = model.markers
        assertEquals(PlatformStatementLayout.Marker.Kind.LEAF, start.kind)
        assertEquals("include", start.name)
        assertEquals(2, start.expandEndId)
        assertEquals(PlatformStatementLayout.Marker.Kind.END, end.kind)
        assertEquals(1, end.openId)
        assertTrue(model.engineText.contains("select v.report_id, v.version_no from rpt_version v"))
        assertTrue(model.engineText.indexOf(model.syntax.marker(1)) < model.engineText.indexOf(model.syntax.marker(2)))
    }

    @Test
    fun `weld collapses the expanded span back to the original include at the marker column`() {
        val body = "<include refid=\"versionDetailColumns\"/>\nwhere v.report_id = 1\norder by v.version_no desc"
        val model = buildWithIncludes(body)
        val result = PlatformStatementLayout.weld(model, model.engineText + "\n", 4)
        assertTrue("expected Adopted, got $result", result is WeldResult.Adopted)
        val lines = (result as WeldResult.Adopted).body.split("\n")
        assertEquals("    <include refid=\"versionDetailColumns\"/>", lines[0])
        assertEquals("    where v.report_id = 1", lines[1])
        assertEquals("    order by v.version_no desc", lines[2])
        assertEquals(lines[1].takeWhile { it == ' ' }.length, lines[2].takeWhile { it == ' ' }.length)
    }

    @Test
    fun `paired include tag expands and restores its original bytes including the closing tag`() {
        val body = "<include refid=\"versionDetailColumns\"></include>\nwhere v.report_id = 1\norder by v.version_no desc"
        val model = buildWithIncludes(body)
        assertEquals(2, model.markers.size)
        assertEquals("<include refid=\"versionDetailColumns\"></include>", model.markers[0].tagText)
        val result = PlatformStatementLayout.weld(model, model.engineText + "\n", 4) as WeldResult.Adopted
        assertEquals(
            "    <include refid=\"versionDetailColumns\"></include>\n    where v.report_id = 1\n    order by v.version_no desc",
            result.body,
        )
    }

    @Test
    fun `inline dynamic cross-namespace ambiguous and impure includes stay leaf markers`() {
        val inline = buildWithIncludes("select u.id, <include refid=\"versionDetailColumns\"/> from users u")
        assertEquals(listOf(PlatformStatementLayout.Marker.Kind.LEAF), inline.markers.map { it.kind })
        assertEquals(0, inline.markers.single().expandEndId)
        assertFalse(inline.engineText.contains("rpt_version v\n"))

        val dynamic = buildWithIncludes("<include refid=\"\${table}Columns\"/>\nwhere a = 1")
        assertFalse(dynamic.engineText.contains("rpt_version v"))
        assertEquals(1, dynamic.markers.size)

        val cross = buildWithIncludes("<include refid=\"other.versionDetailColumns\"/>\nwhere a = 1")
        assertEquals(1, cross.markers.size)

        val ambiguousXml = "<mapper><sql id=\"cols\">select 1</sql><sql id=\"cols\">select 2</sql></mapper>"
        val ambiguous = buildWithIncludes("<include refid=\"cols\"/>\nwhere a = 1", ambiguousXml)
        assertEquals(1, ambiguous.markers.size)

        val impureXml = "<mapper><sql id=\"cols\">select <if test=\"a\">1</if></sql></mapper>"
        val impure = buildWithIncludes("<include refid=\"cols\"/>\nwhere a = 1", impureXml)
        assertEquals(1, impure.markers.size)

        val property = buildWithIncludes("<include refid=\"cols\">\n<property name=\"a\" value=\"b\"/>\n</include>\nwhere a = 1")
        assertEquals(1, property.markers.size)
    }

    @Test
    fun `concatenating a second top-level statement keyword drops every expansion`() {
        val xml = "<mapper><sql id=\"cols\">select id from users</sql></mapper>"
        val body = "select u.id\n<include refid=\"cols\"/>\nfrom users u\nwhere u.status = 'ACTIVE'"
        val model = PlatformStatementLayout.build(body, SqlIncludeIndex.scan(xml))!!
        assertEquals(1, model.markers.size)
        assertEquals(0, model.markers.single().expandEndId)
        assertEquals(0, Regex("select id from users").findAll(model.engineText).count())
    }

    @Test
    fun `multiple includes expand independently with their own paired end markers`() {
        val xml = """
            <mapper>
                <sql id="cols">select a, b from t</sql>
                <sql id="tail">order by a desc</sql>
            </mapper>
        """.trimIndent()
        val body = "<include refid=\"cols\"/>\nwhere a = 1\n<include refid=\"tail\"/>"
        val model = PlatformStatementLayout.build(body, SqlIncludeIndex.scan(xml))!!
        assertEquals(4, model.markers.size)
        assertEquals(listOf(2, 0, 4, 0), model.markers.map { it.expandEndId })
        val result = PlatformStatementLayout.weld(model, model.engineText + "\n", 4) as WeldResult.Adopted
        val lines = result.body.split("\n")
        assertEquals("    <include refid=\"cols\"/>", lines[0])
        assertEquals("    where a = 1", lines[1])
        assertEquals("    <include refid=\"tail\"/>", lines[2])
    }
}