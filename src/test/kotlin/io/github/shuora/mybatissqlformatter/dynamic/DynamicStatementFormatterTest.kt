package io.github.shuora.mybatissqlformatter.dynamic

import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 orchestration tests for issue #17 (dynamic statement islands, ADR-0016), issue #21
 * (`<include>` kept as an opaque reference) and issue #23 (CDATA kept as an opaque part). The platform
 * SQL formatter is hidden behind [SqlIslandEngine]; these cover the IDE-free splitter / assembler
 * contract without a Project, PSI or `CodeStyleSettings`:
 *
 *  * boundary tags each land on their own line at XML nesting depth;
 *  * every SQL island goes to the engine separately, and tag source (attributes included) never does;
 *  * `<where>` keeps its leading AND / OR in place;
 *  * `<include>` and its `<property>` children stay verbatim opaque parts: no SQL island is carved
 *    from them, the referenced `<sql>` fragment is never inlined, and an unresolved / bogus refid is
 *    kept byte-for-byte without any cross-file resolution;
 *  * a CDATA section is carved as an opaque part: its whole source slice stays verbatim and its
 *    interior never reaches the SQL engine, while the SQL islands outside it are reformed;
 *  * deferred families and XML comments leave the whole statement untouched and reach no engine call;
 *  * one failed island backfills aborts the whole statement — no half-reformatted island survives;
 *  * token inventory (placeholders, literals, attribute values, tag names, CDATA, comments,
 *    entities) is conserved, and a second pass is byte-for-byte stable.
 *
 * Real platform formatting fidelity and checked-in golden output live in
 * [DynamicStatementPlatformTest].
 */
class DynamicStatementFormatterTest {

    private val style = SqlCodeStyle()
    private val indentSize = 4

    private class RecordingEngine : SqlIslandEngine {
        val islands: MutableList<String> = mutableListOf()
        var secondIsland: String? = null

        override fun formatIsland(sql: String): SqlIslandOutcome {
            islands += sql
            return when {
                secondIsland != null && sql.contains(secondIsland!!) ->
                    SqlIslandOutcome.Available("select", "Generic")
                else -> SqlIslandOutcome.Available(canonical(sql), "Generic")
            }
        }

        private fun canonical(sql: String): String =
            Regex("\\s+").replace(sql.trim(), " ")
    }

    @Test
    fun `boundary tags on their own lines at nesting depth, islands reformatted, tag bytes verbatim`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="q" resultType="User">
            SELECT id, user_name FROM users
            <where>
            <if test="name != null">AND user_name = #{name}</if>
            <foreach collection="ids" item="id" index="i" separator="," open="(" close=")">AND id IN (#{id})</foreach>
            </where>
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "q")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            "boundary tags and islands must alternate one per line",
            listOf(
                "SELECT id, user_name FROM users",
                "<where>",
                "    <if test=\"name != null\">",
                "        AND user_name = #{name}",
                "    </if>",
                "    <foreach collection=\"ids\" item=\"id\" index=\"i\" separator=\",\" open=\"(\" close=\")\">",
                "        AND id IN (#{id})",
                "    </foreach>",
                "</where>",
            ),
            lines,
        )

        // The SQL engine receives carved, placeholder-masked islands only: no tag, no attribute,
        // no separator value, and no MyBatis placeholder syntax (the #20 guard masks before the
        // engine seam; placeholder slices are restored on the formatter side).
        assertEquals(3, engine.islands.size)
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { it.contains("separator") || it.contains("open=") || it.contains("close=") })
        assertTrue(output.contains("#{name}") && output.contains("#{id}"))

        assertTrue(
            "foreach open tag (every attribute and value) must survive byte-for-byte",
            output.contains(
                """<foreach collection="ids" item="id" index="i" separator="," open="(" close=")">""",
            ),
        )
        assertConserved("dynamic statement", collect(mapper), collect(output))
    }

    @Test
    fun `leading AND and OR stay in place inside where`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="andCase"><where>AND a = #{a}</where></select>
            <select id="orCase"><where>OR b = #{b}</where></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        val andLines = bodyOf(output, "andCase").lines().filter { it.isNotBlank() }
        assertEquals("<where>", andLines[0].trim())
        assertEquals("AND a = #{a}", andLines[1].trim())
        assertTrue("AND must stay ahead of its condition", andLines[1].indexOf("AND") < andLines[1].indexOf("a ="))

        val orLines = bodyOf(output, "orCase").lines().filter { it.isNotBlank() }
        assertEquals("<where>", orLines[0].trim())
        assertEquals("OR b = #{b}", orLines[1].trim())
        assertTrue("OR must stay ahead of its condition", orLines[1].indexOf("OR") < orLines[1].indexOf("b ="))

        assertConserved("where conjunction statements", collect(mapper), collect(output))
    }

    @Test
    fun `include and its property children stay verbatim opaque, surrounding islands reformatted, referenced fragment never inlined`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <sql id="cols">SELECT u.id, u.name FROM users u</sql>
            <select id="q" resultType="User">
            SELECT a
            <include refid="cols">
            <property name="prefix" value="u"/>
            </include>
            FROM b
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val lines = bodyOf(output, "q").lines().filter { it.isNotBlank() }

        assertEquals(
            "include open tag, property child and close tag are opaque layout lines; only SQL goes to islands",
            listOf(
                "SELECT a",
                """<include refid="cols">""",
                """    <property name="prefix" value="u"/>""",
                "</include>",
                "FROM b",
            ),
            lines,
        )

        // The include element and its property child never reach the SQL engine: no tag byte, no
        // refid / property attribute, and the referenced <sql> fragment is not injected here.
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { it.contains("refid") || it.contains("property") })

        val fragment = "u.name FROM users u"
        assertEquals(
            "the referenced <sql> fragment stays in its own statement; it is not inlined at the include",
            1,
            countOccurrences(output, fragment),
        )
        assertTrue(output.contains("""<sql id="cols">"""))
        assertTrue(output.contains("""<include refid="cols">"""))
        assertTrue(output.contains("""<property name="prefix" value="u"/>"""))
        assertTrue(output.contains("</include>"))

        assertConserved("include opaque statement", collect(mapper), collect(output))
        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("include opaque statement is idempotent", output, second)
    }

    @Test
    fun `self-closing include keeps its shape and an unresolved refid is kept verbatim without resolution`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="glued">SELECT a FROM t WHERE id = #{id} <include refid="nonexistent.Missing"/></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertTrue(
            "self-closing include tag survives byte-for-byte",
            output.contains("""<include refid="nonexistent.Missing"/>"""),
        )
        assertFalse(
            "self-closing include must not be expanded into an open/close pair",
            output.contains("""<include refid="nonexistent.Missing">"""),
        )
        assertFalse("no synthetic close tag is emitted for a self-closing include", output.contains("</include>"))
        assertEquals("the carved SQL island is the only thing offered to the engine", 1, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") || it.contains("refid") })

        assertConserved("self-closing include", collect(mapper), collect(output))
        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("self-closing include is idempotent", output, second)
    }

    @Test
    fun `include refid and property name and value keep placeholder slices byte-for-byte`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="prefixed">
            SELECT a FROM t
            <include refid="${'$'}{prefix}cols">
            <property name="prefix" value="${'$'}{prefix}"/>
            </include>
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val lines = bodyOf(output, "prefixed").lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "SELECT a FROM t",
                """<include refid="${'$'}{prefix}cols">""",
                """    <property name="prefix" value="${'$'}{prefix}"/>""",
                "</include>",
            ),
            lines,
        )
        assertTrue(output.contains("""refid="${'$'}{prefix}cols""""))
        assertTrue(output.contains("""value="${'$'}{prefix}""""))
        assertConserved("placeholder slices in include attributes", collect(mapper), collect(output))
        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("placeholder-bearing include is idempotent", output, second)
    }

    @Test
    fun `cdata section is an opaque part, bytes verbatim, outside islands reformed, cdata bytes never reach the engine`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="q" resultType="User">
            SELECT   id,   user_name   FROM   users
            <![CDATA[WHERE a < #{a} AND b > 2 AND c & 1]]>
            ORDER BY   id   DESC
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val lines = bodyOf(output, "q").lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "SELECT id, user_name FROM users",
                "<![CDATA[WHERE a < #{a} AND b > 2 AND c & 1]]>",
                "ORDER BY id DESC",
            ),
            lines,
        )

        assertEquals(2, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { it.contains("CDATA") })
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue(engine.islands.none { it.contains("WHERE a") || it.contains("AND b") || it.contains("c & 1") })
        assertEquals("SELECT id, user_name FROM users", collapse(engine.islands[0]))
        assertEquals("ORDER BY id DESC", collapse(engine.islands[1]))

        assertTrue(output.contains("<![CDATA[WHERE a < #{a} AND b > 2 AND c & 1]]>"))
        assertTrue(output.contains("#{a}"))
        assertConserved("cdata statement", collect(mapper), collect(output))
    }

    @Test
    fun `cdata boundary shapes, bracket-close inside, newline and placeholder inside, closing glued to following SQL`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="brackets"><![CDATA[ a ]] b ]]></select>
            <select id="multiline"><![CDATA[
            AND x = #{x}
            ]]></select>
            <select id="glued"><![CDATA[a < b]]> AND status = #{status}</select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertTrue(output.contains("<![CDATA[ a ]] b ]]>"))
        assertTrue(output.contains("<![CDATA[\nAND x = #{x}\n]]>"))
        assertTrue(output.contains("<![CDATA[a < b]]>"))
        assertTrue(output.contains("#{x}") && output.contains("#{status}"))

        assertEquals(1, engine.islands.size)
        val island = engine.islands.single()
        assertFalse(island.contains("<") || island.contains("CDATA") || PlaceholderConservation.hasPlaceholderSyntax(island))
        assertFalse(island.contains("a < b") || island.contains("AND x"))
        assertTrue(collapse(island).startsWith("AND status ="))
    }

    @Test
    fun `one failed outside island aborts the whole statement carrying cdata`() {
        val engine = RecordingEngine().apply { secondIsland = "second_col" }
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="f">
                SELECT   a   FROM   t
                <![CDATA[x < y]]>
                AND second_col = #{second}
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals("any island failure keeps the whole statement body original", mapper, output)
        assertEquals("both outside islands were attempted before the abort", 2, engine.islands.size)
        assertTrue(output.contains("SELECT   a   FROM   t"))
        assertTrue(output.contains("<![CDATA[x < y]]>"))
    }

    @Test
    fun `unclosed cdata leaves the statement untouched and reaches no engine call`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="unclosed"><![CDATA[WHERE a < 1 AND b > 2</select>
            <select id="closeSpaced"><![CDATA[a ]] > b</select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals(mapper, output)
        assertTrue(engine.islands.isEmpty())
    }

    @Test
    fun `cdata nested in a boundary tag keeps its xml depth indent, only outside islands reach the engine`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="q">
            SELECT id FROM users
            <where><if test="x != null"><![CDATA[AND a < #{a}]]></if><if test="status != null">AND status = #{status}</if></where>
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val lines = bodyOf(output, "q").lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "SELECT id FROM users",
                "<where>",
                "    <if test=\"x != null\">",
                "        <![CDATA[AND a < #{a}]]>",
                "    </if>",
                "    <if test=\"status != null\">",
                "        AND status = #{status}",
                "    </if>",
                "</where>",
            ),
            lines,
        )

        assertEquals(2, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") || it.contains("CDATA") || PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue(engine.islands.none { it.contains("AND a") })
        assertTrue(output.contains("<![CDATA[AND a < #{a}]]>"))
        assertConserved("cdata nested in tag", collect(mapper), collect(output))
    }

    @Test
    fun `deferred families and XML comments leave the statement untouched and reach no engine call`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="bindCase"><bind name="orderColumn" value="name"/></select>
            <update id="commentCase"><!-- audit query -->update t set a = 1</update>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals("deferred statements must reach the SQL Layer untouched", mapper, output)
        assertTrue("deferred statements must not reach the SQL engine", engine.islands.isEmpty())
    }

    @Test
    fun `set keeps leading and trailing commas anchored in place and adds no comma`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="setCase">
            UPDATE users
            <set>
            name = #{name},
            age = #{age},
            , status = #{status}
            </set>
            WHERE id = #{id}
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "setCase")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "UPDATE users",
                "<set>",
                "    name = #{name}, age = #{age}, , status = #{status}",
                "</set>",
                "WHERE id = #{id}",
            ),
            lines,
        )

        // Commas are anchored punctuation, not MyBatis runtime suffixOverrides work: the formatter
        // neither strips the trailing comma after the last SET assignment nor moves it elsewhere,
        // and it never adds a comma the source did not carry.
        assertEquals("comma count must be conserved", mapper.countOccurrence(','), output.countOccurrence(','))
        assertTrue(
            "trailing comma after the last SET assignment stays in place",
            output.contains("age = #{age},"),
        )
        assertTrue(
            "leading comma of the kept assignment stays ahead of its column",
            output.contains(", status = #{status}"),
        )
        assertEquals("three carved islands reach the SQL engine", 3, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertConserved("set comma statements", collect(mapper), collect(output))
    }

    @Test
    fun `empty paired and self-closing set tags are retained, not deleted, and own no island`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="emptyPaired"><set></set></select>
            <select id="emptySelfClose"><set/></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertTrue("paired empty <set> open and close tags must survive", output.contains("<set>") && output.contains("</set>"))
        assertTrue("self-closing empty <set/> must survive byte-for-byte", output.contains("<set/>"))
        assertTrue("an empty <set> carries no SQL island", engine.islands.isEmpty())
        assertConserved("empty set statements", collect(mapper), collect(output))

        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("empty set output must be idempotent", output, second)
    }

    @Test
    fun `trim tag source and override attribute values stay byte-identical, nested island carved`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val trimOpen = "<trim prefix=\"WHERE\" prefixOverrides=\"AND |OR \" suffixOverrides=\",\">"
        val mapper = mapper(
            """
            <select id="trimCase">
            SELECT id FROM users
            $trimOpen
            <if test="name != null">AND name = #{name}</if>
            </trim>
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "trimCase")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "SELECT id FROM users",
                trimOpen,
                "    <if test=\"name != null\">",
                "        AND name = #{name}",
                "    </if>",
                "</trim>",
            ),
            lines,
        )

        // prefix / suffix / prefixOverrides / suffixOverrides attribute bytes — including the
        // trailing space and pipe inside prefixOverrides — are copied verbatim; the SQL engine
        // never sees an attribute value.
        assertTrue("trim open tag and every attribute value survive byte-for-byte", output.contains(trimOpen))
        assertTrue(output.contains("</trim>"))
        assertEquals("two carved islands reach the SQL engine", 2, engine.islands.size)
        assertTrue(engine.islands.none {
            it.contains("prefixOverrides") || it.contains("suffixOverrides") || it.contains("prefix=")
        })
        assertConserved("trim statements", collect(mapper), collect(output))
    }

    @Test
    fun `selectKey BEFORE keeps nested statement and parent statement as separate islands and attributes verbatim`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val selectKeyOpen =
            """<selectKey keyProperty="id" order="BEFORE" resultType="long" statementType="PREPARED" databaseId="mysql" keyColumn="id">"""
        val mapper = mapper(
            """
            <insert id="insertWithSelectKeyBefore" parameterType="com.example.User">
            $selectKeyOpen
            SELECT #{seqName}.nextval FROM dual
            </selectKey>
            INSERT INTO users (user_name, email) VALUES (#{userName}, #{email})
            </insert>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "insertWithSelectKeyBefore")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                selectKeyOpen,
                "    SELECT #{seqName}.nextval FROM dual",
                "</selectKey>",
                "INSERT INTO users (user_name, email) VALUES (#{userName}, #{email})",
            ),
            lines,
        )

        // The nested selectKey statement and the parent insert statement reach the engine as two
        // independent islands in source order: the nested statement owns its own mask, engine call
        // and backfill, and never shares one with the parent statement.
        assertEquals("two independent statement islands reach the SQL engine", 2, engine.islands.size)
        assertTrue(engine.islands[0].contains("nextval"))
        assertTrue(engine.islands[1].contains("INSERT INTO users"))
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue(
            "selectKey attribute bytes (keyProperty/order/resultType/statementType/databaseId/keyColumn) stay verbatim",
            output.contains(selectKeyOpen),
        )
        assertTrue(
            "no selectKey attribute reaches the SQL engine",
            engine.islands.none {
                it.contains("keyProperty") || it.contains("order=") || it.contains("resultType") ||
                    it.contains("statementType") || it.contains("databaseId") || it.contains("keyColumn")
            },
        )
        assertConserved("selectKey BEFORE statement", collect(mapper), collect(output))

        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("selectKey BEFORE output must be idempotent", output, second)
    }

    @Test
    fun `selectKey AFTER keeps parent statement island before the nested selectKey island in source order`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val selectKeyOpen =
            """<selectKey keyProperty="id" order="AFTER" resultType="java.lang.Integer" databaseId="mysql">"""
        val mapper = mapper(
            """
            <update id="updateWithSelectKeyAfter">
            UPDATE users SET user_name = #{userName}, email = #{email} WHERE id = #{id}
            $selectKeyOpen
            SELECT LAST_INSERT_ID()
            </selectKey>
            </update>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "updateWithSelectKeyAfter")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "UPDATE users SET user_name = #{userName}, email = #{email} WHERE id = #{id}",
                selectKeyOpen,
                "    SELECT LAST_INSERT_ID()",
                "</selectKey>",
            ),
            lines,
        )

        assertEquals("two independent statement islands reach the SQL engine", 2, engine.islands.size)
        assertTrue(engine.islands[0].contains("UPDATE users"))
        assertTrue(engine.islands[1].contains("LAST_INSERT_ID"))
        assertTrue(output.contains(selectKeyOpen))
        assertConserved("selectKey AFTER statement", collect(mapper), collect(output))
    }

    @Test
    fun `selectKey interior carrying an unsupported tag leaves the whole statement untouched and reaches no engine call`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <insert id="selectKeyWithUnsupportedNested">
            <selectKey keyProperty="id" order="AFTER" resultType="long">
            <futureTag>SELECT nextval('users_seq')</futureTag>
            </selectKey>
            INSERT INTO deferred_table (id) VALUES (#{id})
            </insert>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals("unsupported nested markup inside selectKey aborts the whole statement", mapper, output)
        assertTrue("the deferred statement must not reach the SQL engine", engine.islands.isEmpty())
        assertConserved("selectKey conservative statement", collect(mapper), collect(output))
    }

    private fun String.countOccurrence(c: Char): Int = count { it == c }

    private fun collapse(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    @Test
    fun `one failed island aborts the whole statement with no half reformatted island`() {
        val engine = RecordingEngine().apply { secondIsland = "second_col" }
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="f">
                SELECT   a   FROM   t
                <where><if test="x != null">AND second_col = #{second}</if></where>
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals("any island failure keeps the whole statement body original", mapper, output)
        assertTrue(
            "the sibling island must not have been reformatted either",
            output.contains("SELECT   a   FROM   t"),
        )
        assertEquals("both islands were attempted before the anchor failure aborted the statement", 2, engine.islands.size)
    }

    @Test
    fun `unbalanced, mismatched or unregistered tags leave the body untouched`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="closeOnly">x = 1 </where></select>
            <select id="mismatched"><if test="x">AND a = #{a}</foreach></if></select>
            <select id="unknown"><foo>AND a = #{a}</foo></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        assertEquals(mapper, output)
        assertTrue(engine.islands.isEmpty())
    }

    @Test
    fun `second format pass is byte-for-byte stable`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)
        val mapper = mapper(
            """
            <select id="q" resultType="User">
            SELECT id FROM users
            <where><if test="name != null">AND name = #{name}</if></where>
            </select>
            """.trimIndent(),
        )

        val first = formatter.formatMapper(mapper, style, indentSize)
        val second = formatter.formatMapper(first, style, indentSize)

        assertEquals("dynamic statement output must be idempotent", first, second)
        assertConserved("idempotent second pass", collect(mapper), collect(second))
    }

    @Test
    fun `tag glued to SQL on one line and whitespace-only gaps are segmented without empty island lines`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="glued"><where><if test="x != null">AND a = #{a}</if></where></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val lines = bodyOf(output, "glued").lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "<where>",
                "    <if test=\"x != null\">",
                "        AND a = #{a}",
                "    </if>",
                "</where>",
            ),
            lines,
        )
        assertTrue("no line mixes a boundary tag with SQL", lines.none { it.contains("<if") && it.contains("AND a") })
    }

    @Test
    fun `choose branches each own a line, branch order and test attributes stay byte-identical`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val whenFirst = """<when test="name != null &amp;&amp; age &gt; 18">"""
        val whenSecond = """<when test="(status == 'ACTIVE') and age &lt; 65">"""
        val mapper = mapper(
            """
            <select id="branchCase" resultType="User">
            SELECT id, name FROM users
            <choose>$whenFirst AND name = #{name}</when>$whenSecond AND age = #{age}</when><otherwise>AND deleted = false</otherwise></choose>
            ORDER BY id
            </select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "branchCase")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "SELECT id, name FROM users",
                "<choose>",
                "    " + whenFirst,
                "        AND name = #{name}",
                "    </when>",
                "    " + whenSecond,
                "        AND age = #{age}",
                "    </when>",
                "    <otherwise>",
                "        AND deleted = false",
                "    </otherwise>",
                "</choose>",
                "ORDER BY id",
            ),
            lines,
        )

        // Branch order follows the source: first when, second when, otherwise; no branch moves.
        assertTrue(output.indexOf(whenFirst) < output.indexOf(whenSecond))
        assertTrue(output.indexOf(whenSecond) < output.indexOf("<otherwise>"))

        assertEquals("five carved islands reach the SQL engine", 5, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { it.contains("test=") })
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue(output.contains("#{name}") && output.contains("#{age}"))
        assertConserved("choose branch statement", collect(mapper), collect(output))

        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("choose branch output must be idempotent", output, second)
    }

    @Test
    fun `empty otherwise keeps its markup form, self-closing is not expanded and paired is not collapsed`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="selfClosing"><choose><when test="x != null">AND a = #{a}</when><otherwise/></choose></select>
            <select id="emptyPair"><choose><when test="x != null">AND a = #{a}</when><otherwise></otherwise></choose></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)

        val selfBody = bodyOf(output, "selfClosing")
        val pairBody = bodyOf(output, "emptyPair")

        // The self-closing slice survives verbatim and is never expanded to an open/close pair.
        assertTrue("self-closing <otherwise/> survives byte-for-byte", selfBody.contains("<otherwise/>"))
        assertFalse(selfBody.contains("<otherwise></otherwise>"))
        assertFalse(selfBody.contains("<otherwise>"))

        // The empty paired slice survives as two tags and is never collapsed to a self-close.
        assertTrue("empty paired <otherwise> open tag survives", pairBody.contains("<otherwise>"))
        assertTrue("empty paired </otherwise> close tag survives", pairBody.contains("</otherwise>"))
        assertFalse(pairBody.contains("<otherwise/>"))

        assertEquals(
            listOf(
                "<choose>",
                "    <when test=\"x != null\">",
                "        AND a = #{a}",
                "    </when>",
                "    <otherwise/>",
                "</choose>",
            ),
            selfBody.lines().filter { it.isNotBlank() },
        )
        assertEquals(
            listOf(
                "<choose>",
                "    <when test=\"x != null\">",
                "        AND a = #{a}",
                "    </when>",
                "    <otherwise>",
                "    </otherwise>",
                "</choose>",
            ),
            pairBody.lines().filter { it.isNotBlank() },
        )

        assertEquals("one when island per branch statement reaches the engine", 2, engine.islands.size)
        assertConserved("empty otherwise statements", collect(mapper), collect(output))

        val second = formatter.formatMapper(output, style, indentSize)
        assertEquals("empty otherwise output must be idempotent", output, second)
    }

    @Test
    fun `when nested if keeps branch and conditional depth with no empty island between tags`() {
        val engine = RecordingEngine()
        val formatter = PureSqlStatementFormatter(engine)

        val mapper = mapper(
            """
            <select id="nestedBranch"><choose><when test="x != null"><if test="y != null">AND a = #{a}</if></when><otherwise>AND b = #{b}</otherwise></choose></select>
            """.trimIndent(),
        )

        val output = formatter.formatMapper(mapper, style, indentSize)
        val body = bodyOf(output, "nestedBranch")
        val lines = body.lines().filter { it.isNotBlank() }

        assertEquals(
            listOf(
                "<choose>",
                "    <when test=\"x != null\">",
                "        <if test=\"y != null\">",
                "            AND a = #{a}",
                "        </if>",
                "    </when>",
                "    <otherwise>",
                "        AND b = #{b}",
                "    </otherwise>",
                "</choose>",
            ),
            lines,
        )

        assertEquals("nested if island and otherwise island reach the engine", 2, engine.islands.size)
        assertTrue(engine.islands.none { it.contains("<") })
        assertConserved("nested branch statement", collect(mapper), collect(output))
    }

    private companion object {
        private fun mapper(statements: String): String =
            """<mapper namespace="com.example.mapper.DynamicMapper">
$statements
</mapper>"""

        private fun bodyOf(mapper: String, id: String): String {
            val open = Regex("""<(select|insert|update|delete)\b[^>]*\bid="$id"[^>]*>""").find(mapper)
                ?: error("statement '$id' not found")
            val close = Regex("</${Regex.escape(open.groupValues[1])}\\s*>", RegexOption.IGNORE_CASE)
                .find(mapper, open.range.last + 1) ?: error("close tag for '$id' not found")
            return mapper.substring(open.range.last + 1, close.range.first)
        }

        private fun countOccurrences(text: String, sub: String): Int {
            var count = 0
            var index = 0
            while (true) {
                index = text.indexOf(sub, index)
                if (index < 0) return count
                count++
                index += sub.length
            }
        }
    }
}
