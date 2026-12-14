package io.github.shuora.mybatissqlformatter.entities

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.sql.EntityGuard
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.sql.SqlIslandReformer
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JUnit seam for issue #52 ("实体解码回写：Oracle 639→641 锚定失败与方言保护", spec #49 §5).
 *
 * The SQL engine must never see a raw `&lt;` / `&gt;` / bare `&amp;` entity: the Entity Guard
 * decodes those to `<` / `>` / `&` before the engine, records the original entity spelling per
 * anchored token, and the token-anchored backfill rebuilds the original spelling while whitespace
 * still comes from the formatter. External behavior pinned here:
 *
 *  * the recorded engine island carries decoded operators, not raw entity spellings;
 *  * the formatter output still carries `&lt;&gt;` / `&gt;=` / `&lt;=` / bare-`&amp;` spelling;
 *  * a double-escaped spelling (`&amp;lt;`, `&amp;amp;`) is neither decoded nor collapsed;
 *  * an entity inside a SQL string literal is not decoded; `&quot;` / `&apos;` / numeric entities
 *    are kept raw without failing the island;
 *  * the Guard does not branch on dialect: the same spellings round-trip through every dialect
 *    name the snapshot can carry;
 *  * a backfill mismatch on one island keeps that island only; its sibling is still reformed;
 *  * a second pass on the output is byte-for-byte stable.
 *
 * Real platform formatter evidence (Oracle / Oracle NetSuite / MariaDB / SQL Server / Sybase on IU)
 * lives in [EntityGuardPlatformTest]; this class has no Project, PSI or platform formatter.
 */
class EntityGuardPureTest {

    private val xmlStyle = XmlCodeStyle()

    private data class Report(val category: FailureCategory, val detail: String?)

    private fun recordSink(reports: MutableList<Report>): FailureSink =
        FailureSink { category, detail -> reports += Report(category, detail) }

    /** Engine that only normalizes whitespace; records every island it receives. */
    private class EchoEngine(private val inputs: MutableList<String>) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome {
            inputs += sql
            return SqlIslandOutcome.Available(EntityGuardPureTest.canonicalize(sql), "Generic")
        }
    }

    /**
     * Scripted splitter mimicking the real Oracle / NetSuite behavior on an un-decoded entity:
     * the `&`, the entity name and the `;` reach the SQL parser as separate tokens, so the formatted
     * island no longer anchors onto the original ENTITY token (the 639→641 / 650→652 mismatch).
     * On decoded SQL there is no entity left to split; the island anchors on ordinary operator tokens.
     */
    private class SplittingEngine(private val inputs: MutableList<String>) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome {
            inputs += sql
            val splintered = OPERATOR_ENTITY.replace(sql) { match ->
                val body = match.value.removePrefix("&").removeSuffix(";")
                "& $body ;"
            }
            return SqlIslandOutcome.Available(EntityGuardPureTest.canonicalize(splintered), "Oracle")
        }

        companion object {
            private val OPERATOR_ENTITY = Regex("&(lt|gt|amp);", RegexOption.IGNORE_CASE)
        }
    }

    @Test
    fun `engine receives decoded operators and backfill restores the original entity spellings`() {
        val island =
            "select max(case when d &lt;&gt; 0 then 1 else 0 end) as flag, count(*) as cnt " +
                "from orders o where o.amount &gt;= #{min} and o.status &lt;= 9 and o.flag &amp; 1 = 1 " +
                "group by o.dispatcher"
        val inputs = mutableListOf<String>()
        val reports = mutableListOf<Report>()
        val formatter = PureSqlStatementFormatter(EchoEngine(inputs), recordSink(reports))

        val output = formatter.formatBody(island, SqlCodeStyle())

        assertEquals("one island reached the engine", 1, inputs.size)
        val engineIsland = inputs.single()
        assertFalse("engine island must not carry a raw '&lt;' entity", engineIsland.contains("&lt;"))
        assertFalse("engine island must not carry a raw '&gt;' entity", engineIsland.contains("&gt;"))
        assertFalse("engine island must not carry a raw bare '&amp;' entity", containsBareAmpEntity(engineIsland))
        assertTrue("engine island must carry the decoded '<>' operator", engineIsland.contains("<>"))
        assertTrue("engine island must carry the decoded '>=' operator", engineIsland.contains(">="))
        assertTrue("engine island must carry the decoded '<=' operator", engineIsland.contains("<="))
        assertTrue("engine island must carry the decoded '&' operator", Regex("& 1 = 1").containsMatchIn(engineIsland))
        assertTrue("placeholder sentinel still masks before the Guard", engineIsland.contains("_MsfPh"))
        assertTrue("no Guard / backfill failure may be recorded", reports.isEmpty())

        assertTrue("output must restore the '&lt;&gt;' spelling", output.contains("&lt;&gt;"))
        assertTrue("output must restore the '&gt;=' spelling", output.contains("&gt;="))
        assertTrue("output must restore the '&lt;=' spelling", output.contains("&lt;="))
        assertTrue("output must restore the bare '&amp;' spelling", output.contains("&amp; 1"))
        assertTrue("placeholder slice survives verbatim", output.contains("#{min}"))

        val second = formatter.formatBody(output, SqlCodeStyle())
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `splitting engine anchors on decoded operator tokens and restores the original spellings`() {
        val island =
            "select id from orders where d &lt;&gt; 0 and amount &gt;= #{lo} and status &lt;= 9 and flag &amp; 2 = 0"
        val inputs = mutableListOf<String>()
        val reports = mutableListOf<Report>()
        val formatter = PureSqlStatementFormatter(SplittingEngine(inputs), recordSink(reports))

        val output = formatter.formatBody(island, SqlCodeStyle())

        assertEquals("one island reached the engine", 1, inputs.size)
        assertFalse("the Guard must have removed raw operator entities before the splitter", inputs.single().contains("&lt;"))
        assertFalse("the Guard must have removed raw operator entities before the splitter", inputs.single().contains("&gt;"))
        assertTrue("no anchor failure may be recorded for the decoded island", reports.isEmpty())
        assertTrue("output restores '&lt;&gt;'", output.contains("&lt;&gt;"))
        assertTrue("output restores '&gt;='", output.contains("&gt;="))
        assertTrue("output restores '&lt;='", output.contains("&lt;="))
        assertTrue("output restores bare '&amp;'", output.contains("&amp; 2"))

        val second = formatter.formatBody(output, SqlCodeStyle())
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `double-escaped spelling is kept raw and is neither decoded nor collapsed`() {
        val island = "select id from t where esc = &amp;lt; and again = &amp;amp; and flag = 1"
        val inputs = mutableListOf<String>()
        val reports = mutableListOf<Report>()
        val formatter = PureSqlStatementFormatter(EchoEngine(inputs), recordSink(reports))

        val output = formatter.formatBody(island, SqlCodeStyle())

        assertTrue("the double escape stays a raw entity for the engine", inputs.single().contains("&amp;lt;"))
        assertTrue("output keeps '&amp;lt;' verbatim", output.contains("&amp;lt;"))
        assertTrue("output keeps '&amp;amp;' verbatim", output.contains("&amp;amp;"))
        assertFalse("the '&amp;lt;' spelling must not collapse to a bare '&lt;'", output.contains("esc = &lt;"))
        assertFalse("the '&amp;amp;' spelling must not collapse to a bare '&amp;'", output.contains("again = &amp; "))
        assertTrue("no Guard / backfill failure may be recorded", reports.isEmpty())

        val second = formatter.formatBody(output, SqlCodeStyle())
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `entity inside a SQL string literal is not decoded`() {
        val island = "select id from t where note = 'a &lt; b and c &gt; d' and name = #{name}"
        val inputs = mutableListOf<String>()
        val reports = mutableListOf<Report>()
        val formatter = PureSqlStatementFormatter(EchoEngine(inputs), recordSink(reports))

        val output = formatter.formatBody(island, SqlCodeStyle())

        assertTrue("engine keeps the literal's entity spelling inside quotes", inputs.single().contains("'a &lt; b and c &gt; d'"))
        assertTrue("output keeps the literal's entity spelling verbatim", output.contains("'a &lt; b and c &gt; d'"))
        assertTrue("no Guard / backfill failure may be recorded", reports.isEmpty())

        val second = formatter.formatBody(output, SqlCodeStyle())
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `fallback entities are preserved raw without failing the island`() {
        val island =
            "select id from t where q = &quot;x&quot; and h = &apos;y&apos; and nl = &#10; and hex = &#x41; and custom = &customEntity;"
        val inputs = mutableListOf<String>()
        val reports = mutableListOf<Report>()
        val formatter = PureSqlStatementFormatter(EchoEngine(inputs), recordSink(reports))

        val output = formatter.formatBody(island, SqlCodeStyle())

        for (entity in listOf("&quot;", "&apos;", "&#10;", "&#x41;", "&customEntity;")) {
            assertTrue("engine keeps '$entity' raw", inputs.single().contains(entity))
            assertTrue("output preserves '$entity' verbatim", output.contains(entity))
        }
        assertTrue("no Guard / backfill failure may be recorded", reports.isEmpty())

        val second = formatter.formatBody(output, SqlCodeStyle())
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `guard behaves the same under every dialect name carried by the snapshot`() {
        val dialects = listOf(
            "Generic", "MySQL", "PostgreSQL", "MariaDB", "SQL Server", "Sybase", "Oracle", "Oracle NetSuite",
        )
        val island =
            "select id from users where a &lt;&gt; 0 and b &gt;= #{lo} and c &lt;= #{hi} and d &amp; 2 = 0"

        for (dialect in dialects) {
            val inputs = mutableListOf<String>()
            val reports = mutableListOf<Report>()
            val formatter = PureSqlStatementFormatter(EchoEngine(inputs), recordSink(reports))

            val output = formatter.formatBody(island, SqlCodeStyle(dialect = dialect))

            assertTrue("[$dialect] no Guard / backfill failure may be recorded", reports.isEmpty())
            assertTrue("[$dialect] output restores '&lt;&gt;'", output.contains("&lt;&gt;"))
            assertTrue("[$dialect] output restores '&gt;='", output.contains("&gt;="))
            assertTrue("[$dialect] output restores '&lt;='", output.contains("&lt;="))
            assertTrue("[$dialect] output restores bare '&amp;'", output.contains("&amp; 2"))
            assertTrue("[$dialect] engine saw the decoded '<>'", inputs.single().contains("<>"))

            val second = formatter.formatBody(output, SqlCodeStyle(dialect))
            assertEquals("[$dialect] second pass must be byte-for-byte stable", output, second)
        }
    }

    @Test
    fun `one island backfill failure keeps that island without collateral on its sibling`() {
        val mapper = """
            <mapper namespace="com.example.IsolationMapper">
                <select id="ok">select   id   from   users   where a &lt; b</select>
                <select id="bad">select   id   from   users   where c &gt; d</select>
            </mapper>
        """.trimIndent()

        var islandIndex = 0
        val reports = mutableListOf<Report>()
        val engine = SqlIslandEngine { sql ->
            val current = islandIndex++
            if (current == 1) {
                // Token count / text mismatch on purpose: the second island fails safe.
                SqlIslandOutcome.Available("select 1", "Generic")
            } else {
                SqlIslandOutcome.Available(EntityGuardPureTest.canonicalize(sql), "Generic")
            }
        }
        val formatter = PureSqlStatementFormatter(engine, recordSink(reports))
        val output = MapperXmlFormatter(formatter, { it }, recordSink(reports))
            .format(mapper, xmlStyle, SqlCodeStyle())

        assertEquals("exactly one backfill mismatch is reported", 1, reports.size)
        assertEquals(FailureCategory.BACKFILL_MISMATCH, reports.single().category)
        assertTrue("the failed island keeps its original '&gt;' spelling", output.contains("c &gt; d"))
        assertTrue("the failed island keeps its original ragged source spacing", output.contains("select   id   from   users   where c &gt; d"))
        assertFalse("the sibling island is still reformatted", output.contains("select   id   from   users   where a &lt; b"))
        assertTrue("the sibling island keeps its entity spelling", output.contains("a &lt; b"))
    }

    @Test
    fun `guard tokenizer failure keeps that island without collateral on its sibling`() {
        val raws = listOf(
            "select   id   from   users   where a &lt; b",
            "select   id   from   users   where c &gt; d",
        )
        val reports = mutableListOf<Report>()
        val engineInputs = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            engineInputs += sql
            SqlIslandOutcome.Available(EntityGuardPureTest.canonicalize(sql), "Generic")
        }
        val guard: (String) -> EntityGuard.GuardedIsland = { masked ->
            if (masked.contains("&gt;")) throw IllegalStateException("anchor tokenizer failed")
            EntityGuard.decode(masked)
        }

        val results = SqlIslandReformer.reformBatch(
            engine,
            raws,
            SqlCodeStyle(),
            recordSink(reports),
            guard = guard,
        )

        assertEquals(2, results.size)
        assertNotNull("the sibling island is still reformed", results[0])
        assertEquals("the Guard-failed island is kept as a null reform", null, results[1])
        assertEquals(1, reports.size)
        assertEquals(FailureCategory.ENTITY_GUARD_FAILED, reports.single().category)
        assertTrue("no session-level INTERNAL_ERROR may escape", reports.none { it.category == FailureCategory.INTERNAL_ERROR })
        assertEquals(1, engineInputs.size)
        assertTrue("the engine only saw the surviving sibling", engineInputs.single().contains("<"))
        assertTrue("the sibling keeps its entity spelling", results[0]!!.contains("a &lt; b"))
    }

    @Test
    fun `backfill-level entity protection contract is unchanged for raw-entity inputs`() {
        // The standalone backfill still anchors an untouched ENTITY token verbatim: the Guard only
        // sits in front of the engine seam, it does not relax protected-span anchoring.
        val original = "SELECT id FROM t WHERE a &lt; b AND c &gt; d AND e &amp; f"
        val formatted = "SELECT id\nFROM t\nWHERE a &lt; b\nAND c &gt; d\nAND e &amp; f"
        val result = TokenAnchoredBackfill.backfill(original, formatted)
        assertTrue("expected a backfill Success, was $result", result is BackfillResult.Success)
        val text = (result as BackfillResult.Success).text
        assertTrue(text.contains("&lt;"))
        assertTrue(text.contains("&gt;"))
        assertTrue(text.contains("&amp;"))
    }

    private fun containsBareAmpEntity(text: String): Boolean =
        Regex("&amp;(?!lt;|gt;|amp;|quot;|apos;)").containsMatchIn(text)

    private companion object {
        fun canonicalize(sql: String): String =
            Regex("\\s+").replace(sql.trim(), " ")
    }
}
