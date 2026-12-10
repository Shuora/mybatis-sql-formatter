package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.DedupingFailureReporter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.failure.RecordingFailureReporter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit tests binding the SQL Layer degradation paths to the failure seam (issue #29,
 * ADR-0014). The failure default is still "return the original body unchanged, no partial
 * write": the sink record accompanies a degradation that already kept the source bytes, and must
 * not change what the formatter returns.
 *
 * Dedup is asserted on the reporter side ([DedupingFailureReporterTest]); here the sink is raw:
 * one recorded event per degradation the layer observed.
 */
class SqlLayerFailureSinkTest {

    private val style = SqlCodeStyle()

    private class RecordingSink {
        val events = mutableListOf<Event>()

        fun sink(): FailureSink = FailureSink { category, detail ->
            synchronized(events) { events += Event(category, detail) }
        }

        fun single(): Event = events.single()

        data class Event(val category: FailureCategory, val detail: String?)
    }

    private class FixedEngine(var outcome: SqlIslandOutcome) : SqlIslandEngine {
        var calls = 0
        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            return outcome
        }
    }

    @Test
    fun `unavailable SQL support degrades to original and records SQL_UNAVAILABLE`() {
        val sink = RecordingSink()
        val engine = FixedEngine(
            SqlIslandOutcome.Unavailable("SQL_LANGUAGE_MISSING", "Database Tools and SQL plugin is absent."),
        )
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        assertEquals("environment-level degradation keeps every source byte", MAPPER_WITH_SELECT, output)
        val event = sink.single()
        assertEquals(FailureCategory.SQL_UNAVAILABLE, event.category)
        assertTrue("detail locates the unavailable cause", event.detail!!.contains("Database Tools"))
    }

    @Test
    fun `format failure reason maps to SQL_PARSE_FAILED`() {
        val sink = RecordingSink()
        val engine = FixedEngine(
            SqlIslandOutcome.Unavailable("FORMAT_FAILED", "CodeStyleManager.reformat failed: boom"),
        )
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        assertEquals(MAPPER_WITH_SELECT, output)
        assertEquals(FailureCategory.SQL_PARSE_FAILED, sink.single().category)
    }

    @Test
    fun `engine throw degrades to original and records SQL_PARSE_FAILED with throwable detail`() {
        val sink = RecordingSink()
        val boom = RuntimeException("boom from fake engine")
        val engine = SqlIslandEngine { throw boom }
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        assertEquals(MAPPER_WITH_SELECT, output)
        val event = sink.single()
        assertEquals(FailureCategory.SQL_PARSE_FAILED, event.category)
        assertTrue("detail carries throwable class and message, no stack", event.detail!!.startsWith("java.lang.RuntimeException: boom from fake engine"))
    }

    @Test
    fun `backfill anchor failure keeps original and records BACKFILL_MISMATCH`() {
        val sink = RecordingSink()
        // Formatted island drops every anchored token: token count mismatch -> Failure.
        val engine = FixedEngine(SqlIslandOutcome.Available("select", "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_SELECT, style)

        assertEquals("anchor failure must not apply any slice of the formatted fragment", MAPPER_WITH_SELECT, output)
        assertTrue("placeholder survives untouched", output.contains("#{id}"))
        assertTrue("string literal survives untouched", output.contains("'ACTIVE'"))
        val event = sink.single()
        assertEquals(FailureCategory.BACKFILL_MISMATCH, event.category)
        assertTrue("backfill reason message travels on the detail", event.detail!!.startsWith("Backfill anchor failed:"))
    }

    @Test
    fun `successful formatting records no failure`() {
        val sink = RecordingSink()
        val body = "select  id,  name from  users where id = #{id} and status = 'ACTIVE'"
        // The engine receives the placeholder-masked island (issue #20 / ADR-0015): the fake
        // canonicalizes whitespace on the masked text, and the expected result restores the
        // captured placeholder slices through the same PlaceholderGuard round-trip the formatter
        // uses. The assertion therefore does not depend on how the engine treats placeholders.
        val masked = PlaceholderGuard.mask(body)
        val formattedMasked = canonicalize(masked.masked)
        val backfill = TokenAnchoredBackfill.backfill(masked.masked, formattedMasked, BackfillPolicy.SQL_WORD_CASE)
            as BackfillResult.Success
        val expected = PlaceholderGuard.restore(backfill.text, masked.placeholders)!!
        val engine = FixedEngine(SqlIslandOutcome.Available(formattedMasked, "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val result = formatter.formatBody(body, style)

        assertEquals(expected, result)
        assertTrue("a successful layer records no sink event", sink.events.isEmpty())
    }

    @Test
    fun `deferred bind statement keeps body verbatim and reports DEFERRED_CONTENT with tag name and line`() {
        val sink = RecordingSink()
        val engine = FixedEngine(SqlIslandOutcome.Available("select 1", "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_BIND, style)

        assertEquals("deferred statement keeps every source byte", MAPPER_WITH_BIND, output)
        val event = sink.single()
        assertEquals(FailureCategory.DEFERRED_CONTENT, event.category)
        assertTrue("detail names the deferred tag", event.detail.orEmpty().contains("<bind>"))
        assertTrue("detail locates the statement by a 1-based line number", event.detail.orEmpty().matches(Regex(""".*line \d+.*""")))
    }

    @Test
    fun `two deferred statements on the same file reach the deduping reporter once`() {
        val recording = RecordingFailureReporter()
        val reporter = DedupingFailureReporter(recording)
        val sink = FailureSink { category, detail -> reporter.report("file:///UserMapper.xml", category, detail) }
        val engine = FixedEngine(SqlIslandOutcome.Available("select 1", "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink)

        val output = formatter.formatMapper(MAPPER_WITH_TWO_BINDS, style)

        assertEquals(MAPPER_WITH_TWO_BINDS, output)
        assertEquals("same file + deferred category is reported once", 1, recording.reportCount)
        assertEquals(FailureCategory.DEFERRED_CONTENT, recording.reports.single().category)
        assertEquals("file:///UserMapper.xml", recording.reports.single().fileKey)
    }

    @Test
    fun `nested selectKey body carrying bind aborts the parent and reports DEFERRED_CONTENT`() {
        val sink = RecordingSink()
        val engine = FixedEngine(SqlIslandOutcome.Available("select last_insert_id()", "Generic"))
        val formatter = PureSqlStatementFormatter(engine, sink.sink())

        val output = formatter.formatMapper(MAPPER_WITH_BIND_IN_SELECT_KEY, style)

        assertEquals("nested deferred abort keeps the whole parent statement", MAPPER_WITH_BIND_IN_SELECT_KEY, output)
        val event = sink.single()
        assertEquals(FailureCategory.DEFERRED_CONTENT, event.category)
        assertTrue("detail names the deferred tag", event.detail!!.contains("<bind>"))
    }

    @Test
    fun `placeholder restore round-trip failure keeps the island and reports BACKFILL_MISMATCH once`() {
        val sink = RecordingSink()
        val body = "select id, name from users where id = #{id}"
        val masked = PlaceholderGuard.mask(body)
        // Whitespace-only difference: the island is not byte-identical to the masked original, so
        // the pipeline reaches backfill and restore; the token anchor still matches one-to-one.
        val formattedMasked = canonicalize(masked.masked).replace(" ", "  ")
        val engine = FixedEngine(SqlIslandOutcome.Available(formattedMasked, "Generic"))

        val reformed = SqlIslandReformer.reform(
            engine = engine,
            raw = body,
            style = style,
            sink = sink.sink(),
            restore = { _, _ -> null },
        )

        assertEquals("restore failure fails safe to the original island", null, reformed)
        val event = sink.single()
        assertEquals(FailureCategory.BACKFILL_MISMATCH, event.category)
        assertTrue("detail locates the placeholder restore stage", event.detail!!.contains("placeholder", ignoreCase = true))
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

        val MAPPER_WITH_BIND = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectWithBind" resultType="com.example.User">
                    <bind name="pattern" value="'%' || name || '%'"/>
                    select id, name from users where name like #{pattern}
                </select>
            </mapper>
        """.trimIndent()

        val MAPPER_WITH_TWO_BINDS = """
            <mapper namespace="com.example.UserMapper">
                <select id="selectFirst" resultType="com.example.User">
                    <bind name="first" value="1"/>
                    select id from users where id = #{first}
                </select>
                <select id="selectSecond" resultType="com.example.User">
                    <bind name="second" value="2"/>
                    select name from users where id = #{second}
                </select>
            </mapper>
        """.trimIndent()

        val MAPPER_WITH_BIND_IN_SELECT_KEY = """
            <mapper namespace="com.example.UserMapper">
                <insert id="insertUser" parameterType="com.example.User">
                    <selectKey keyProperty="id" order="BEFORE" resultType="long">
                        <bind name="prefix" value="1"/>
                        select last_insert_id()
                    </selectKey>
                    insert into users (name) values (#{name})
                </insert>
            </mapper>
        """.trimIndent()
    }
}
