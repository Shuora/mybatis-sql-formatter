package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import org.junit.Assert
import org.junit.Test

/**
 * Pure JUnit4 orchestration tests for issue #14 (SQL Layer: Pure SQL Statement baseline), extended
 * for issue #20 (placeholder preservation): the engine receives a placeholder-masked island, and
 * the captured placeholder slices are restored verbatim after backfill.
 *
 * The platform SQL formatter is hidden behind [SqlIslandEngine]; a recording / canned fake stands in
 * for [TempSqlSqlIslandEngine], so the extraction, degradation and backfill-delegation rules run
 * without a Project, PSI or `CodeStyleSettings` (ADR-0004 §1). Real platform formatting and the
 * character-for-character match against a direct `.sql` file are exercised by
 * [PureSqlStatementFormatterPlatformTest] on the Ultimate platform.
 *
 * Failure contract under test: an unavailable SQL island, an engine that throws, or a token-anchor
 * backfill failure all leave the original statement body untouched, with no partial write.
 */
class PureSqlStatementFormatterTest {

    private val style = SqlCodeStyle()

    private class RecordingEngine(var outcome: SqlIslandOutcome) : SqlIslandEngine {
        val calls = mutableListOf<String>()
        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls += sql
            return outcome
        }
    }

    @Test
    fun `unavailable engine leaves every statement body untouched and does not throw`() {
        val engine = RecordingEngine(
            SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "test-only: SQL support absent"),
        )
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        Assert.assertEquals("unavailable SQL support must degrade to the original mapper text", MAPPER_WITH_SELECT, output)
        Assert.assertEquals("each statement island is offered to the engine once", 1, engine.calls.size)
    }

    @Test
    fun `engine throwing is degraded to the original body`() {
        val engine = SqlIslandEngine { throw RuntimeException("boom from fake engine") }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        Assert.assertEquals(MAPPER_WITH_SELECT, output)
    }

    @Test
    fun `backfill anchor failure keeps the original body and its protected spans`() {
        // The formatted island drops every anchored token: token count mismatch -> Failure.
        val engine = RecordingEngine(SqlIslandOutcome.Available("select", "Generic"))
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        Assert.assertEquals("anchor failure must not apply any slice of the formatted fragment", MAPPER_WITH_SELECT, output)
        Assert.assertTrue("placeholder must survive untouched", output.contains("#{id}"))
        Assert.assertTrue("string literal must survive untouched", output.contains("'ACTIVE'"))
    }

    @Test
    fun `available island delegates whitespace adoption to the token-anchored backfill`() {
        val body = "select  id,  name from  users where id = #{id} and status = 'ACTIVE'"
        val masked = PlaceholderGuard.mask(body)
        val formattedMasked = canonicalize(masked.masked)
        val backfill = TokenAnchoredBackfill.backfill(masked.masked, formattedMasked, BackfillPolicy.SQL_WORD_CASE)
                as BackfillResult.Success
        val expected = PlaceholderGuard.restore(backfill.text, masked.placeholders)!!
        val engine = SqlIslandEngine { SqlIslandOutcome.Available(formattedMasked, "Generic") }
        val formatter = PureSqlStatementFormatter(engine)

        val result = formatter.formatBody(body, style)

        Assert.assertEquals(expected, result)
        PlaceholderConservation.assertConserved("delegated body", body, result)
        Assert.assertTrue("placeholder text is taken from the original island", result.contains("#{id}"))
        Assert.assertTrue("literal text is taken from the original island", result.contains("'ACTIVE'"))
    }

    @Test
    fun `format mapper processes each statement and preserves tags, attributes and protected spans`() {
        val mapper = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectAll" resultType="com.example.User">select  id,  name from  users</select>
                <insert id="insertUser">insert  into  t (id) values (#{id})</insert>
                <update id="updateUser">update  t set name = 'x' where id = #{id}</update>
                <delete id="deleteUser">delete  from  t where id = #{id}</delete>
                <sql id="columns">select  id from  t</sql>
            </mapper>
        """.trimIndent()

        val calls = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            calls += sql
            SqlIslandOutcome.Available(canonicalize(sql), "Generic")
        }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

        Assert.assertEquals("one island per statement element", 5, calls.size)
        Assert.assertTrue(output.contains("<select id=\"selectAll\" resultType=\"com.example.User\">"))
        Assert.assertTrue(output.contains("<insert id=\"insertUser\">"))
        Assert.assertTrue(output.contains("<update id=\"updateUser\">"))
        Assert.assertTrue(output.contains("<delete id=\"deleteUser\">"))
        Assert.assertTrue(output.contains("<sql id=\"columns\">"))
        Assert.assertTrue(output.contains("</select>"))
        Assert.assertTrue(output.contains("select id, name from users"))
        Assert.assertTrue(output.contains("insert into t (id) values (#{id})"))
        Assert.assertTrue(output.contains("'x'"))
        PlaceholderConservation.assertConserved("format mapper", mapper, output)
    }

    @Test
    fun `deferred tag families, CDATA bodies and XML comments are left untouched and reach no engine call`() {
        val mapper = """
            <mapper namespace="com.example.UserMapper">
                <select id="withSet"><set>name = #{name}</set></select>
                <select id="withChoose"><choose><when test="x != null">and a = #{a}</when></choose></select>
                <insert id="withCdata"><![CDATA[delete from t where id < #{id}]]></insert>
                <update id="withComment"><!-- audit comment -->update t set a = 1</update>
            </mapper>
        """.trimIndent()

        val engine = RecordingEngine(SqlIslandOutcome.Available("select 1", "Generic"))
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

        Assert.assertEquals(
            "deferred families (#18/#19/#21/#24), CDATA bodies (#23) and XML comments stay untouched; no island reaches the engine",
            mapper,
            output,
        )
        Assert.assertTrue("deferred statements must not reach the SQL engine", engine.calls.isEmpty())
    }

    @Test
    fun `self-closing statement element is ignored`() {
        val mapper = "<mapper namespace=\"com.example.UserMapper\"><select id=\"noBody\"/></mapper>"
        val engine = RecordingEngine(SqlIslandOutcome.Available("select 1", "Generic"))
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

        Assert.assertEquals(mapper, output)
        Assert.assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `second format run on the result is stable`() {
        val mapper = "<mapper namespace=\"com.example.UserMapper\"><select id=\"a\">select  id,  name from  users where id = #{id}</select></mapper>"
        val engine = SqlIslandEngine { sql ->
            SqlIslandOutcome.Available(canonicalize(sql), "Generic")
        }
        val formatter = PureSqlStatementFormatter(engine)

        val first = formatter.formatMapper(mapper, style)
        val second = formatter.formatMapper(first, style)

        Assert.assertEquals(first, second)
        PlaceholderConservation.assertConserved("idempotent mapper", mapper, second)
    }

    @Test
    fun `body leading and trailing whitespace is preserved from the original island`() {
        val body = "\n        select id from users\n    "
        val engine = SqlIslandEngine { SqlIslandOutcome.Available("select id from users", "Generic") }

        val result = PureSqlStatementFormatter(engine).formatBody(body, style)

        Assert.assertTrue("leading gap belongs to the surrounding document and is kept", result.startsWith("\n        "))
        Assert.assertTrue("trailing gap belongs to the surrounding document and is kept", result.endsWith("\n    "))
    }

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    private companion object {
        val MAPPER_WITH_SELECT = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">
                    select id, name from users where id = #{id} and status = 'ACTIVE'
                </select>
            </mapper>
        """.trimIndent()
    }
}
