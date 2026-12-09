package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 orchestration coverage for issue #20 ("`#{}` / `${}` 原样保留"): placeholder byte
 * conservation through the SQL Layer, external SQL still laid out, and the deferred `<foreach>`
 * path explicitly pinned.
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
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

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

        val second = formatter.formatMapper(output, style)
        assertEquals("second pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `foreach placeholder is preserved by the deferred whole-body skip, not by placeholder masking`() {
        // NOTE: the baseline SQL Layer (#14) leaves any statement carrying a dynamic boundary tag —
        // here `<foreach>` — completely untouched, so `#{item.id}` is preserved by that deferred
        // skip path. Once ticket #17 merges dynamic statements into per-island SQL formatting,
        // this assertion must be rechecked against the new dynamic-island path; the deferred skip
        // guarantee recorded here does not cover that future path.
        val mapper = """
            <mapper namespace="com.example.OrderMapper">
                <select id="selectIn" resultType="map">
                    select id from users where id in
                    <foreach collection="ids" item="item" open="(" close=")" separator=", ">#{item.id}</foreach>
                </select>
            </mapper>
        """.trimIndent()

        val calls = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            calls += sql
            SqlIslandOutcome.Available("select 1", "Generic")
        }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

        assertEquals("deferred <foreach> statement: SQL Layer keeps the source body verbatim", mapper, output)
        assertTrue("deferred statement must not reach the SQL engine", calls.isEmpty())
        PlaceholderConservation.assertConserved("deferred foreach mapper", mapper, output)
    }

    @Test
    fun `backfill anchor failure degrades to the original mapper without touching placeholders`() {
        val mapper = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectById">select   id   from   users   where id = #{id} and name = #{ user.name }</select>
            </mapper>
        """.trimIndent()
        // The formatted island drops every anchored token: backfill fails safe, whole body kept.
        val engine = SqlIslandEngine { SqlIslandOutcome.Available("select 1", "Generic") }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatMapper(mapper, style)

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
