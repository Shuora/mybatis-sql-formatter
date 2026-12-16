package io.github.shuora.mybatissqlformatter.sql

import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-seam coverage for issue #51 (spec #49 §4 "SQL 段等量平移，保留相对缩进"; ADR-0023 §3
 * "整段等量平移，不逐行重算").
 *
 * The SQL Layer shifts a reformatted SQL Island to its Base Column as one block: the first line
 * lands on the Base Column, and every non-blank continuation line keeps the relative indentation
 * the SQL formatter itself emitted. The old per-line `trimStart` flattened the subquery / `CASE`
 * nesting onto one column; these tests pin that continuation relative indentation through the
 * shared [PureSqlStatementFormatter.formatAfterXml] seam.
 *
 * Only external behavior is observed: the leading column of each SQL line, the Base Column indent
 * unit read from the [XmlCodeStyle] snapshot, and second-pass byte stability. No private helper or
 * backfill internals are asserted. The platform XML / SQL formatters are replaced by a scripted
 * engine that returns a fixed reformatted island with nested continuation indentation.
 */
class SqlEqualShiftTest {

    private val sqlStyle = SqlCodeStyle()
    private val spaceStyle = XmlCodeStyle()

    @Test
    fun `continuation lines keep the formatter relative indentation instead of being trimmed to the base column`() {
        val islands = mutableListOf<String>()
        val engine = SqlIslandEngine { sql ->
            islands += sql
            SqlIslandOutcome.Available(
                """
                    select u.id, u.name
                    from users
                        inner join (
                            select d.id
                            from dept
                        ) x on x.id = u.id
                    where u.id = 1
                """.trimIndent(),
                "Generic",
            )
        }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatAfterXml(TARGET_SPACES, SOURCE_MAPPER, sqlStyle, spaceStyle, FormatProgress.NONE)
        assertTrue("engine must receive the island once: $islands", islands.isNotEmpty())

        // Parent <select> indent 4 spaces + one 4-space XML unit = Base Column 8 spaces, and the
        // statement has a join, so the FROM / JOIN grid decides the columns (issue #55 §7): every
        // level is `base + unit × paren depth`, so `from` and every join keyword of the statement
        // level sit on the Base Column (8), a derived-table body one unit deeper (12), the closing
        // `)` back on the level of its opener (8), and the inline `on` of `) x on …` stays on that
        // line instead of being split off. ADR-0025 §7 replaced the old per-line verbatim
        // continuation with this grid.
        assertLeading("        select u.id, u.name", output)
        assertLeading("        from users", output)
        assertLeading("        inner join (", output)
        assertLeading("            select d.id", output)
        assertLeading("            from dept", output)
        assertLeading("        ) x on x.id = u.id", output)
        assertLeading("        where u.id = 1", output)

        val second = formatter.formatAfterXml(output, output, sqlStyle, spaceStyle, FormatProgress.NONE)
        assertEquals("second format pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `tab base column unit comes from the xml style snapshot while continuation relative indent is kept verbatim`() {
        val engine = SqlIslandEngine {
            SqlIslandOutcome.Available(
                """
                    select u.id
                        from users
                """.trimIndent(),
                "Generic",
            )
        }
        val formatter = PureSqlStatementFormatter(engine)
        val tabStyle = XmlCodeStyle(useTab = true, indentSize = 4, tabSize = 4)

        val output = formatter.formatAfterXml(TARGET_TAB, SOURCE_TAB_MAPPER, sqlStyle, tabStyle, FormatProgress.NONE)

        // The Base Column prefix is one tab (Use tab character from Code Style | XML); the
        // continuation's four-space relative indent is copied verbatim after that tab, not converted
        // to spaces or dropped.
        assertTrue(
            "head SQL line must sit on the tab Base Column, actual:\n$output",
            output.lines().single { it.trimStart().startsWith("select u.id") }.startsWith("\t"),
        )
        val continuation = output.lines().single { it.trimStart().startsWith("from users") }
        assertTrue(
            "continuation must keep its four-space relative indent after the tab unit, actual lead: '${
                continuation.takeWhile { it.isWhitespace() }
            }'",
            continuation.startsWith("\t    "),
        )

        val second = formatter.formatAfterXml(output, output, sqlStyle, tabStyle, FormatProgress.NONE)
        assertEquals("second format pass must be byte-for-byte stable", output, second)
    }

    @Test
    fun `continuation count mismatch records an equal-shift fallback diagnostic while degrading conservatively`() {
        EqualShiftDiagnostics.reset()
        // The engine echoes the masked island back, so the reformed island is byte-for-byte the
        // source island and reaches the engine-untouched preservation branch. The target XML slice
        // carries one extra non-blank continuation line that the source island does not have; the
        // helper must fall back to the XML slice line verbatim and record the count mismatch.
        val engine = SqlIslandEngine { masked ->
            SqlIslandOutcome.Available(masked, "Generic")
        }
        val formatter = PureSqlStatementFormatter(engine)

        val output = formatter.formatAfterXml(
            TARGET_COUNT_MISMATCH,
            SOURCE_COUNT_MISMATCH,
            sqlStyle,
            XmlCodeStyle(),
            FormatProgress.NONE,
        )

        // Conservative degradation: the unmatched slice continuation stays in the output.
        assertTrue("degraded output must keep the unmatched XML slice line:\n$output", output.contains("AND active = 1"))
        val records = EqualShiftDiagnostics.snapshot()
        assertTrue(
            "expected a continuation-count-mismatch fallback diagnostic, records=$records",
            records.any { it.startsWith("MSF-EQUAL-SHIFT fallback=continuation-count-mismatch") },
        )

        val second = formatter.formatAfterXml(output, output, sqlStyle, XmlCodeStyle(), FormatProgress.NONE)
        assertEquals("second format pass must remain byte-for-byte stable", output, second)
    }

    private fun assertLeading(expectedPrefix: String, output: String) {
        val match = output.lines().singleOrNull { it == expectedPrefix || it.startsWith("$expectedPrefix ") }
        assertTrue("expected a SQL line on '$expectedPrefix' in output:\n$output", match != null)
    }

    private companion object {
        val SOURCE_MAPPER = """
            <mapper namespace="com.example.Mapper">
                <select id="eqShift">
                    select u.id, u.name from users inner join ( select d.id from dept ) x on x.id = u.id where u.id = 1
                </select>
            </mapper>
        """.trimIndent()

        val TARGET_SPACES = """
            <mapper namespace="com.example.Mapper">
                <select id="eqShift">
                    select u.id, u.name from users inner join ( select d.id from dept ) x on x.id = u.id where u.id = 1
                </select>
            </mapper>
        """.trimIndent()

        val SOURCE_TAB_MAPPER = """
            <mapper namespace="com.example.Mapper">
                <select id="eqShiftTab">
                    select u.id from users
                </select>
            </mapper>
        """.trimIndent()

        val TARGET_TAB = """
            <mapper namespace="com.example.Mapper">
            <select id="eqShiftTab">
            	select u.id from users
            </select>
            </mapper>
        """.trimIndent()

        val SOURCE_COUNT_MISMATCH = """
            <mapper namespace="com.example.Mapper">
                <select id="countMismatch">
                    SELECT id
                    FROM users
                </select>
            </mapper>
        """.trimIndent()

        val TARGET_COUNT_MISMATCH = """
            <mapper namespace="com.example.Mapper">
                <select id="countMismatch">
                    SELECT id
                    FROM users
                    AND active = 1
                </select>
            </mapper>
        """.trimIndent()
    }
}
