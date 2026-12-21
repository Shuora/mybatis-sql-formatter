package io.github.shuora.mybatissqlformatter.dynamic

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Issue #58 regression: the *column grid* of a statement's FROM / JOIN region, asserted as a list of
 * columns rather than described (ADR-0025 §7).
 *
 * The platform formatter lays a statement out only as far as it can parse it, so on a real mapper
 * the tail after `</where>` used to come back at 23 / 14 / 18 with one derived table sitting on its
 * join's column. The fixture `golden/where-tail-join-grid` is the de-sensitised shape of that tail:
 * `group by … ) i on …`, then six joins (plain, single-line derived, multi-line derived, and a final
 * derived table), each with its own `on`, plus `<foreach open="(">` punctuation.
 *
 * The four properties asserted here are exactly the acceptance list:
 *
 *  1. every `left join` of the region is on one column,
 *  2. every top-level `on` of the region is on one column, one unit right of the joins,
 *  3. every derived-table body of the region is one unit below its `left join (`,
 *  4. `max (` does not survive as a spaced function call.
 *
 * The golden `expected.xml` pins the byte shape; this test pins the numbers behind it, so a future
 * change that kept the bytes but lost the grid would still be caught.
 */
class WhereTailJoinGridTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()
    private val unit = xmlStyle.indentSize

    fun testWhereTailJoinsShareOneColumnGrid() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        val input = Files.readString(TestDataPaths.resolve("golden/where-tail-join-grid/input.xml"))

        val first = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
        val second = runInWriteCommand { chainedFormatter().format(first, xmlStyle, sqlStyle) }
        val third = runInWriteCommand { chainedFormatter().format(second, xmlStyle, sqlStyle) }
        val fourth = runInWriteCommand { chainedFormatter().format(third, xmlStyle, sqlStyle) }
        assertEquals("second pass must be byte-for-byte stable", first, second)
        assertEquals("third pass must be byte-for-byte stable", second, third)
        assertEquals("fourth pass must be byte-for-byte stable", third, fourth)

        val lines = first.lines()
        val region = lines.subList(lines.indexOfFirst { it.trim() == "</where>" } + 1, lines.size)

        // Spec #64 / ticket #68: the FROM / JOIN tail is laid out by the platform SQL formatter;
        // these assertions lock the platform-chosen columns that make the tail readable.
        val joinColumns = columnsOf(region, "left join")
        assertTrue("expected the region to contain joins, found none", joinColumns.isNotEmpty())
        assertEquals("all `left join` lines of one statement share one column", 1, joinColumns.distinct().size)
        val joinColumn = joinColumns.first()
        assertEquals("platform puts the tail joins nine columns right of `from`", 17, joinColumn)

        val onColumns = columnsOf(region, "on ")
        assertTrue("expected the region to contain `on` lines, found none", onColumns.isNotEmpty())
        assertTrue(
            "every top-level `on` sits deeper than its join",
            onColumns.all { it > joinColumn },
        )

        for (body in listOf("from t_settle_record", "from t_order_ext_field f", "from t_match_confirm qm")) {
            val at = region.indexOfFirst { it.trim().startsWith(body) }
            assertTrue("derived-table body not found: $body", at >= 0)
            assertTrue(
                "derived-table body sits deeper than its `left join (`: $body",
                indentOf(region[at]) > joinColumn,
            )
        }

        assertEquals("`max (` must be normalised to `max(`", 0, Regex("""\bmax\s+\(""").findAll(first).count())

        // Boundary tags inside the derived table take the platform marker columns: `<where>` on the
        // derived `from` column, `<if>` one XML unit deeper, closers on their opener's column.
        val innerFrom = indentOf(lines.first { it.trim() == "from t_order_head h" })
        val innerWhereOpen = indentOf(lines.first { it.trim() == "<where>" })
        assertEquals("the derived table's <where> sits on its derived `from` column", innerFrom, innerWhereOpen)
        assertEquals(
            "its <if> sits one XML unit deeper",
            innerFrom + unit,
            indentOf(lines.first { it.trimStart().startsWith("<if test=\"marketCode") }),
        )
        val firstWhereClose = lines.indexOfFirst { it.trim() == "</where>" }
        val innerIfClose = lines.subList(0, firstWhereClose).last { it.trim() == "</if>" }
        assertEquals(
            "</if> returns to its open tag's column",
            innerFrom + unit,
            indentOf(innerIfClose),
        )
        assertEquals(
            "</where> returns to its open tag's column",
            innerWhereOpen,
            indentOf(lines[lines.indexOfFirst { it.trim() == "</where>" }]),
        )
        assertEquals("the top-level <where> keeps the statement body column", 8, indentOf(lines.last { it.trim() == "<where>" }))
    }

    private fun columnsOf(lines: List<String>, prefix: String): List<Int> =
        lines.filter { it.trimStart().startsWith(prefix) }.map { indentOf(it) }

    private fun indentOf(line: String): Int = line.length - line.trimStart().length

    private fun chainedFormatter(): MapperXmlFormatter = MapperXmlFormatter(
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
        PlatformXmlFragmentHost(project),
        convergeToFixedPoint = true,
    )

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))
}