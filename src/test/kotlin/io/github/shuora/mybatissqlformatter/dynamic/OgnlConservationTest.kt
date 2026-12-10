package io.github.shuora.mybatissqlformatter.dynamic

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.AttributeConservation
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 coverage for issue #22 ("OGNL 表达式不改写", ADR-0016 §8): every attribute value
 * carried by a MyBatis dynamic tag — an OGNL `test` expression, a `${...}` substitution in
 * `collection` / `item` / `refid` / `value`, a trim override string, a foreach separator — survives
 * byte-for-byte through the SQL Layer and the XML Layer:
 *
 *  * `and` / `or` / `!=` / `==` / `''` / nested `()` / `.length()` / `@Class@method()` / ternary /
 *    mixed single-double quotes / `&amp;&amp;` and `&lt;` entity forms are not decoded or reordered;
 *  * an OGNL token shaped like a SQL keyword (`and`, `in`, `like`, `order`, `group`) is not
 *    re-cased by the SQL formatter's keyword case rule — attribute values never become a SQL island;
 *  * the attribute quote style (single vs double) is not switched;
 *  * the `BackfillPolicy.SQL_WORD_CASE` case-only relaxation cannot cross into an attribute value:
 *    the value is a protected span under both policies.
 *
 * Real platform fidelity and the checked-in OGNL golden live in [DynamicStatementPlatformTest];
 * this file hides the platform SQL / XML formatters behind the recording engine and a pass-through
 * XML host.
 */
class OgnlConservationTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()
    private val indentSize = 4

    private class RecordingEngine : SqlIslandEngine {
        val islands: MutableList<String> = mutableListOf()

        override fun formatIsland(sql: String): SqlIslandOutcome {
            islands += sql
            return SqlIslandOutcome.Available(Regex("\\s+").replace(sql.trim(), " "), "Generic")
        }
    }

    @Test
    fun `every OGNL expression and attribute substitution survives byte-for-byte`() {
        val engine = RecordingEngine()
        val sqlFormatter = PureSqlStatementFormatter(engine)
        val host = XmlFragmentHost { fragment -> fragment }
        val formatter = MapperXmlFormatter(sqlFormatter, host)

        val mapper = mapper(
            """
            <select id="ognlPreservation" resultType="com.example.Row">
            SELECT id, name FROM users
            <where>
            <if test="age != null and age &gt; 18">AND age = #{age}</if>
            <if test='role != "admin"'>AND role = #{role}</if>
            <if test="role != 'manager'">AND role2 = #{role}</if>
            <if test="items != null and items.size() &gt; 0 and items.length() &gt; 2">AND item = #{items}</if>
            <if test="@com.example.OgnlGuard@isValid(user)">AND guard = 1</if>
            <if test="type == 1 ? 'active' : 'inactive'">AND type = #{type}</if>
            <if test="status in list and role like 'admin' and order != null and group != null">AND status = #{status}</if>
            <if test="a &amp;&amp; b and c &lt; d and e &gt; f">AND flag = #{flag}</if>
            <trim prefixOverrides="AND |OR " suffixOverrides=",">
            <foreach collection="${'$'}{prefix}List" item="${'$'}{prefix}Item" index="idx" separator="," open="(" close=")">AND id IN (#{id})</foreach>
            </trim>
            <include refid="${'$'}{prefix}columns">
            <property name="prefix" value="${'$'}{prefix}"/>
            </include>
            </where>
            </select>
            """.trimIndent(),
        )

        val output = formatter.format(mapper, xmlStyle, sqlStyle)

        // Ordered attribute inventory: name, quote and inner bytes conserved, in source order.
        AttributeConservation.assertConserved("ognl preservation", mapper, output)
        // `${...}` substitutions keep marker and inner bytes; the #16 token inventory stays conserved.
        PlaceholderConservation.assertConserved("ognl preservation", mapper, output)
        assertConserved("ognl preservation", collect(mapper), collect(output))

        // Keyword-shaped OGNL tokens stay lowercase: no SQL keyword-case rewrite crosses into the
        // test attribute. The SQL island's own `IN` keyword is a different, legitimate SQL token.
        assertTrue(
            "OGNL keyword-shaped tokens must survive byte-for-byte",
            output.contains(
                """test="status in list and role like 'admin' and order != null and group != null"""",
            ),
        )
        assertTrue(
            "mixed-quote OGNL expression must survive with its quote style",
            output.contains("""test='role != "admin"'"""),
        )
        assertTrue(
            "single-quoted OGNL literal inside a double-quoted attribute must survive",
            output.contains("""test="role != 'manager'""""),
        )
        assertTrue(
            "entity-form OGNL operators must not be decoded",
            output.contains("""test="a &amp;&amp; b and c &lt; d and e &gt; f""""),
        )
        assertTrue(
            """`${'$'}{...}` substitution in collection / item must survive verbatim""",
            output.contains("""collection="${'$'}{prefix}List" item="${'$'}{prefix}Item"""),
        )
        assertTrue(
            """`${'$'}{...}` substitution in include refid and property value must survive verbatim""",
            output.contains("""refid="${'$'}{prefix}columns"""") &&
                output.contains("""<property name="prefix" value="${'$'}{prefix}"/>"""),
        )
        assertTrue(
            "trim override attribute bytes (including the trailing space and pipe) must survive",
            output.contains("""prefixOverrides="AND |OR " suffixOverrides=","""),
        )

        // Any Pure SQL island that reaches the engine carries no tag, attribute, OGNL expression,
        // placeholder substitution or entity form. On this ticket boundary-laden statements stay
        // on the XML Layer and reach no engine island at all; segment carving through
        // <where>/<if>/<foreach>/<include> resumes in #45.
        assertTrue(engine.islands.none { it.contains("<") })
        assertTrue(engine.islands.none { it.contains("test=") || it.contains("collection=") || it.contains("prefixOverrides") })
        assertTrue(engine.islands.none { it.contains(".length()") || it.contains("@com.example") || it.contains("?") })
        assertTrue(engine.islands.none { it.contains("&amp;") || it.contains("&lt;") || it.contains("&gt;") })
        assertTrue(engine.islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })

        val second = formatter.format(output, xmlStyle, sqlStyle)
        assertEquals("OGNL preservation output must be byte-for-byte idempotent", output, second)
    }

    @Test
    fun `SQL_WORD_CASE cannot relax the case-only rewrite into an OGNL attribute value`() {
        val original = """<if test="status in list and role like 'admin'">AND 1 = 1</if>"""
        // A formatter that re-cased OGNL words the way it re-cases SQL keywords.
        val formatted = """<if test="STATUS IN LIST AND ROLE LIKE 'admin'">AND 1 = 1</if>"""

        val result = TokenAnchoredBackfill.backfill(original, formatted, BackfillPolicy.SQL_WORD_CASE)

        assertTrue("an OGNL attribute value is a protected span under SQL_WORD_CASE", result is BackfillResult.Failure)
        assertEquals("any anchor failure keeps the original fragment untouched", original, (result as BackfillResult.Failure).originalText)
    }

    @Test
    fun `attribute inventory keeps quote, name and inner bytes, skipping comments and CDATA`() {
        val xml = """
            <mapper namespace="com.example.OgnlMapper">
            <!-- test="comment in == not an attribute" -->
            <if test='single != "x"'>AND a = #{a}</if>
            <if test="double != 'y'">AND b = #{b}</if>
            <![CDATA[ test="cdata in == not an attribute" ]]>
            </mapper>
        """.trimIndent()

        val slices = AttributeConservation.extract(xml).filter { it.name == "test" }

        assertEquals("only the two real test attribute assignments are inventoried", 2, slices.size)
        assertEquals("test", slices[0].name)
        assertEquals('\'', slices[0].quote)
        assertEquals("""single != "x"""", slices[0].value)
        assertEquals("test", slices[1].name)
        assertEquals('"', slices[1].quote)
        assertEquals("""double != 'y'""", slices[1].value)

        AttributeConservation.assertConserved("inventory round-trip", xml, xml)
    }

    private companion object {
        private fun mapper(statements: String): String =
            """<mapper namespace="com.example.mapper.OgnlMapper">
$statements
</mapper>"""
    }
}
