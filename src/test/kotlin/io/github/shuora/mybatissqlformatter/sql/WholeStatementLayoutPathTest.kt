package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for the ticket #67 whole-statement fallback / preservation contract in
 * [PureSqlStatementFormatter] (spec #64): the three fallback triggers (engine unavailable, broken
 * marker inventory, output unchanged) fall back to the own-rule path, a restore failure keeps the
 * XML slice verbatim without entering the fallback, and the outcome sink distinguishes main path,
 * fallback and preserved statements.
 */
class WholeStatementLayoutPathTest {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    private class PlainEngine(
        private val transform: (String) -> String,
        private val unavailable: String? = null,
    ) : SqlIslandEngine {
        var calls = 0

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            val reason = unavailable
            if (reason != null) return SqlIslandOutcome.Unavailable(reason, "fake")
            return SqlIslandOutcome.Available(transform(sql), "Fake")
        }
    }

    private class WholeEngine(
        private val transform: (String) -> String = { it },
        private val unavailable: String? = null,
    ) : WholeStatementSqlEngine {
        var calls = 0

        override fun formatIsland(sql: String): SqlIslandOutcome {
            calls++
            val reason = unavailable
            if (reason != null) return SqlIslandOutcome.Unavailable(reason, "fake")
            return SqlIslandOutcome.Available(transform(sql), "Fake")
        }
    }

    private fun format(
        engine: SqlIslandEngine,
        mapper: String,
        sink: FailureSink = FailureSink.NONE,
        outcomes: MutableList<PureSqlStatementFormatter.StatementLayoutOutcome> = mutableListOf(),
    ): String {
        val formatter = PureSqlStatementFormatter(engine, sink) { outcomes += it }
        return formatter.formatAfterXml(mapper, mapper, sqlStyle, xmlStyle, FormatProgress.NONE)
    }

    private fun mapper(vararg statements: String): String = buildString {
        append("<mapper>\n")
        statements.forEachIndexed { index, body ->
            append("    <select id=\"s$index\">\n")
            append(body.trimIndent().prependIndent("        ")).append('\n')
            append("    </select>\n")
        }
        append("</mapper>")
    }

    private fun ifBody(): String =
        """
        |select * from t
        |<if test="x != null">
        |    and x = 1
        |</if>
        """.trimMargin()

    private fun markerBreakingTransform(sql: String): String =
        if (Regex("""/\*__MSFTAG_\d+__\*/""").findAll(sql).count() >= 2) {
            sql.replaceFirst(Regex("""/\*__MSFTAG_\d+__\*/"""), "")
        } else {
            sql.replace("\n", "\n  ")
        }

    @Test
    fun `unavailable whole-statement engine falls back to the own-rule path with its reason`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val plain = PlainEngine({ it }, unavailable = "SQL_LANGUAGE_MISSING")
        val whole = WholeEngine(unavailable = "SQL_LANGUAGE_MISSING")
        val plainOut = format(plain, mapper(ifBody()))
        val wholeOut = format(whole, mapper(ifBody()), outcomes = outcomes)

        assertEquals(plainOut, wholeOut)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "SQL_LANGUAGE_MISSING",
            )),
            outcomes,
        )
        assertTrue("fallback path still calls the island engine", whole.calls >= 2)
    }

    @Test
    fun `broken marker inventory falls back to the own-rule path`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val whole = WholeEngine(::markerBreakingTransform)
        val wholeOut = format(whole, mapper(ifBody()), outcomes = outcomes)
        val plainOut = format(PlainEngine(::markerBreakingTransform), mapper(ifBody()))

        assertEquals(plainOut, wholeOut)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "MARKER_INVENTORY",
            )),
            outcomes,
        )
    }

    @Test
    fun `unchanged formatter output falls back to the own-rule path`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val wholeOut = format(WholeEngine(), mapper(ifBody()), outcomes = outcomes)
        val plainOut = format(PlainEngine({ it }), mapper(ifBody()))

        assertEquals(plainOut, wholeOut)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK,
                "OUTPUT_UNCHANGED",
            )),
            outcomes,
        )
    }

    @Test
    fun `a broken sibling statement does not drag the next statement off the main path`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val out = format(
            WholeEngine(::markerBreakingTransform),
            mapper(ifBody(), "select 2\nfrom t2"),
            outcomes = outcomes,
        )

        assertEquals(2, outcomes.size)
        assertEquals(PureSqlStatementFormatter.StatementLayoutPath.OWN_RULE_FALLBACK, outcomes[0].path)
        assertEquals("MARKER_INVENTORY", outcomes[0].fallbackReason)
        assertEquals(PureSqlStatementFormatter.StatementLayoutPath.PLATFORM_WHOLE_STATEMENT, outcomes[1].path)
        assertEquals(null, outcomes[1].fallbackReason)
        assertTrue(out.contains("<select id=\"s1\">"))
    }

    @Test
    fun `placeholder restore failure preserves the XML slice without entering the own-rule fallback`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val failures = mutableListOf<Pair<FailureCategory, String?>>()
        val engine = WholeEngine(transform = { sql ->
            Regex("_MsfPh\\d+_", RegexOption.IGNORE_CASE).replace(sql, "0")
        })
        val input = mapper("select * from t where a = #{a}")
        val out = format(
            engine,
            input,
            sink = FailureSink { category, detail -> failures += category to detail },
            outcomes = outcomes,
        )

        assertEquals("preserved XML slice stays byte-identical", input, out)
        assertEquals("whole call only; old-rule island pipeline never runs", 1, engine.calls)
        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.ISLAND_PRESERVED,
                "PLACEHOLDER_ROUNDTRIP",
            )),
            outcomes,
        )
        assertEquals(1, failures.size)
        assertEquals(FailureCategory.BACKFILL_MISMATCH, failures.single().first)
    }

    @Test
    fun `pure whole-statement adoption reports the main path`() {
        val outcomes = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val engine = WholeEngine(transform = { sql -> sql.replace("\n", "\n  ") })
        val out = format(engine, mapper("select *\nfrom t"), outcomes = outcomes)

        assertEquals(
            listOf(PureSqlStatementFormatter.StatementLayoutOutcome(
                PureSqlStatementFormatter.StatementLayoutPath.PLATFORM_WHOLE_STATEMENT,
            )),
            outcomes,
        )
        assertEquals(1, engine.calls)
        assertTrue(out.contains("select *"))
        assertTrue(out.contains("from t"))
    }
}