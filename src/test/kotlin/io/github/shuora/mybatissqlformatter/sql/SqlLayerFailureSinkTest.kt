package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.backfill.BackfillPolicy
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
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
