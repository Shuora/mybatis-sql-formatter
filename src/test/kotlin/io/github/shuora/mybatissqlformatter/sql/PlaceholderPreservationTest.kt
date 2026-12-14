package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 orchestration coverage for issue #20 ("`#{}` / `${}` 原样保留"): placeholder byte
 * conservation through the SQL Layer, external SQL still laid out, and the `<foreach>` structural
 * segment pinned (ticket #45: tags are XML structure; only the segment's SQL text reaches the
 * engine, masked to an opaque sentinel).
 *
 * The fake SQL engine canonicalizes whitespace on its own (masked) input; it never sees a
 * placeholder. Assertions pin:
 *  * the ordered placeholder inventory — raw bytes, marker (`#` vs `$`), internal spaces,
 *    `jdbcType` / `javaType` / `mode` parameters and case — is identical before and after;
 *  * the engine input carries no placeholder syntax (the guard masks before the engine seam);
 *  * external whitespace still follows the formatted island;
 *  * a backfill/guard failure degrades to the original mapper with no partial write;
 *  * a second pass is byte-for-byte stable;
 *  * masking + restore overhead per island stays within a loose ceiling (numbers go to
 *    `SPIKE`-style system-out lines for the ticket notes).
 */
class PlaceholderPreservationTest {

    private val style = SqlCodeStyle()
    private val xmlStyle = XmlCodeStyle()

    private fun format(mapper: String, engine: SqlIslandEngine): String =
        MapperXmlFormatter(PureSqlStatementFormatter(engine), { it }).format(mapper, xmlStyle, style)

    @Test
    fun `placeholder slices are conserved and external SQL is laid out while the engine sees only sentinels`() {
        val mapper = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectById" resultType="com.example.User">select   id   from   users   where id = #{id} and name = #{ user.name }</select>
                <insert id="insertUser" parameterType="com.example.User">insert   into   users (name)   values (#{name,jdbcType=BIGINT,mode=IN})</insert>
                <select id="selectDollar">select ${'$'}{tableName} from users where id = #{id,javaType=long} and status = #{status,mode=IN}</select>
            </mapper>
        """.trimIndent()

        val islands = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            islands += sql
            SqlIslandOutcome.Available(canonicalize(sql), "Generic")
        }

        val output = format(mapper, engine)

        PlaceholderConservation.assertConserved("placeholder mapper", mapper, output)
        assertEquals("three eligible statements reach the SQL engine", 3, islands.size)
        for (island in islands) {
            assertFalse("engine island must not carry placeholder syntax", PlaceholderConservation.hasPlaceholderSyntax(island))
            assertTrue("engine island must carry the opaque sentinel", island.contains("_MsfPh"))
        }

        // External SQL whitespace follows the formatted island; placeholder internals are original.
        assertFalse("ragged external spacing in the select island", output.contains("select   id"))
        assertFalse("ragged external spacing in the insert island", output.contains("insert   into"))
        assertTrue(output.contains("where id = #{id} and name = #{ user.name }"))
        assertTrue(output.contains("values (#{name,jdbcType=BIGINT,mode=IN})"))
        assertTrue(output.contains("select ${'$'}{tableName} from users"))
        assertTrue(output.contains("#{id,javaType=long}"))
        assertTrue(output.contains("#{status,mode=IN}"))

        val second = format(output, engine)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `foreach placeholder survives the structural segment path and tag source stays verbatim`() {
        // #45 moved `<foreach>` off any whole-body skip: its carved segment goes through the shared
        // reform pipeline with placeholders masked to opaque sentinels (#20). The tag source —
        // collection, item, open, close, separator — is copied byte-for-byte, and the placeholder
        // slice is restored on the formatter side.
        val mapper = """
            <mapper namespace="com.example.OrderMapper">
                <select id="selectIn" resultType="map">
                    select id from users where id in
                    <foreach collection="ids" item="item" open="(" close=")" separator=", ">#{item.id}</foreach>
                </select>
            </mapper>
        """.trimIndent()

        val islands = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            // Issue #55: the engine receives the statement assembly; this test asserts about the
            // islands it carries, in document order.
            islands += SqlIslandReformer.splitStatementInput(sql)
            SqlIslandOutcome.Available(canonicalize(sql), "Generic")
        }

        val output = format(mapper, engine)

        assertEquals("two structural segments reach the SQL engine", 2, islands.size)
        assertTrue("every engine island is placeholder-free", islands.none { PlaceholderConservation.hasPlaceholderSyntax(it) })
        assertTrue("the placeholder segment reaches the engine as a sentinel", islands[1].contains("_MsfPh"))
        assertTrue(
            "foreach open tag and every attribute survive byte-for-byte",
            output.contains("""<foreach collection="ids" item="item" open="(" close=")" separator=", ">"""),
        )
        assertTrue(output.contains("</foreach>"))
        assertTrue("placeholder slice survives verbatim", output.contains("#{item.id}"))
        PlaceholderConservation.assertConserved("foreach segment-path mapper", mapper, output)

        val second = format(output, engine)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `backfill anchor failure degrades to the original mapper without touching placeholders`() {
        val mapper = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectById">select   id   from   users   where id = #{id} and name = #{ user.name }</select>
            </mapper>
        """.trimIndent()
        // The formatted island drops every anchored token: backfill fails safe, segment kept.
        val engine = SqlIslandEngine { SqlIslandOutcome.Available("select 1", "Generic") }

        val output = format(mapper, engine)

        assertEquals("anchor failure must keep the original mapper", mapper, output)
        PlaceholderConservation.assertConserved("failure-safe mapper", mapper, output)
    }

    @Test
    fun `mask and restore add bounded overhead per island`() {
        val raw = "select id, user_name, email from users where id = #{id} and name = #{ user.name } " +
            "and status = #{status,jdbcType=VARCHAR,mode=IN} order by id desc"
        val engine = SqlIslandEngine { SqlIslandOutcome.Available(canonicalize(it), "Generic") }
        val formatter = PureSqlStatementFormatter(engine)

        repeat(WARMUP_REPS) { formatter.formatBody(raw, style) }

        val start = System.nanoTime()
        repeat(MEASURE_REPS) { formatter.formatBody(raw, style) }
        val microsPerIsland = (System.nanoTime() - start) / 1_000.0 / MEASURE_REPS

        SpikeMetrics.record(
            "PLACEHOLDER-GUARD-PERF measureReps=$MEASURE_REPS warmupReps=$WARMUP_REPS " +
                "avgMicrosPerIsland=$microsPerIsland placeholders=3",
        )
        assertTrue("guard overhead per island too high: $microsPerIsland µs", microsPerIsland < OVERHEAD_CEILING_MICROS)

        val result = formatter.formatBody(raw, style)
        PlaceholderConservation.assertConserved("perf island", raw, result)
    }

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    private companion object {
        private const val WARMUP_REPS = 2_000
        private const val MEASURE_REPS = 20_000
        private const val OVERHEAD_CEILING_MICROS = 500.0
    }
}
