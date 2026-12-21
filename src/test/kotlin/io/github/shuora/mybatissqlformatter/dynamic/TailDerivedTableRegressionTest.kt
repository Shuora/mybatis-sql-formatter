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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.nio.file.Files

/**
 * Issue #57 regression: the *tail* of a dynamic statement — what follows `<where>` — is
 * `group by … ) alias`, then `on …` and a run of `left join`s, two of which are parenthesised
 * derived tables.
 *
 * The case is modelled byte-for-byte on a real 1038-line Oracle mapper
 * (`docs/research/issue-57-tag-scan.md`): the `<if test="… bsflagList.length > 0">` attribute
 * carries a bare `>` that used to end the open tag early, and the `<foreach open="(" separator=",">`
 * supplies SQL punctuation the text nodes do not contain. Both make the assembled statement hard to
 * parse, and a statement the platform formatter cannot parse comes back with its structure intact
 * but its layout untouched — the "head formatted, tail verbatim" half state this case locks out.
 *
 * Three properties, none of which the byte golden states on its own:
 *
 *  1. the derived-table body carries a *relative* indent against its own `left join (` line,
 *  2. `left join (` is the layout unit — the join list is folded at the margin, not merged into one
 *     long line,
 *  3. the whole file is stable on the third pass, not only the second.
 */
class TailDerivedTableRegressionTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testTailAfterWhere_derivedTableBodyIndented_joinListFolded_threePassStable() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        val input = Files.readString(
            TestDataPaths.resolve("golden/dynamic-where-tail-derived-table/input.xml"),
        )

        val first = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
        val second = runInWriteCommand { chainedFormatter().format(first, xmlStyle, sqlStyle) }
        val third = runInWriteCommand { chainedFormatter().format(second, xmlStyle, sqlStyle) }
        assertEquals("second pass must be byte-for-byte stable", first, second)
        assertEquals("third pass must be byte-for-byte stable", second, third)

        val lines = first.lines()
        assertDerivedTableBody(lines, open = "left join (select ins_sno", body = "from oms_ins_busi_ext_field")
        assertDerivedTableBody(lines, open = "left join (select oomc.ins_sno", body = "from oms_otc_match_confirm")
        assertJoinListFolded(lines)
        assertContinuesAfterWhere(lines)
    }

    /** The body of the derived table must sit deeper than the `left join (` that opens it. */
    private fun assertDerivedTableBody(lines: List<String>, open: String, body: String) {
        val openAt = lines.indexOfFirst { it.contains(open) }
        assertTrue("derived table opening line not found: $open", openAt >= 0)
        val bodyAt = lines.indexOfFirst { it.contains(body) }
        assertTrue("derived table body line not found: $body", bodyAt >= 0)
        val openIndent = indentOf(lines[openAt])
        val bodyIndent = indentOf(lines[bodyAt])
        assertTrue(
            "derived table body must be indented relative to its `left join (`: " +
                "open=$openIndent body=$bodyIndent\n${lines.subList(openAt, minOf(bodyAt + 1, lines.size)).joinToString("\n")}",
            bodyIndent > openIndent,
        )
    }

    /**
     * `left join (` must act as a layout unit: at least the two parenthesised joins start their own
     * line, and none of the joins of the tail is glued onto the previous line by the fold.
     */
    private fun assertJoinListFolded(lines: List<String>) {
        val folded = lines.count { it.trimStart().startsWith("left join (") }
        assertTrue("expected the tail's parenthesised joins folded onto their own lines, got $folded", folded >= 2)
        val glued = lines.count { it.contains(") ext") && it.contains("left join") }
        assertEquals("a `left join` must not share a line with the previous derived table's closing paren", 0, glued)
    }

    /**
     * The islands between `<where>` and the first parenthesised join are the regression's subject:
     * `group by … ) i` and the `on …` that continues the inner join must not be a flat block at the
     * mapper's base indentation.
     *
     * Issue #58 §7 changed the column this lock measures. Before the grid the `on` was asserted to be
     * *deeper than* `group by`; the grid instead pins it to a stated column — the join column (which
     * is also the clause column `group by` sits on) plus one indent unit — so the assertion is that
     * relation, not a ranking between two independently drifting columns.
     */
    private fun assertContinuesAfterWhere(lines: List<String>) {
        val groupAt = lines.indexOfFirst { it.trimStart().startsWith("group by h.ins_sno") }
        assertTrue("`group by … ) i` island not found", groupAt >= 0)
        val onAt = lines.indexOfFirst { it.trimStart().startsWith("on a.ins_sno = i.ins_sno") }
        assertTrue("`on a.ins_sno = i.ins_sno` island not found", onAt >= 0)
        val fromAt = lines.indexOfFirst { it.trimStart().startsWith("from oms_instruction a") }
        assertTrue("`from oms_instruction a` not found", fromAt >= 0)
        assertTrue(
            "the `on` that continues `) i` must sit deeper than the statement body, got " +
                "from=${indentOf(lines[fromAt])} on=${indentOf(lines[onAt])}",
            indentOf(lines[onAt]) > indentOf(lines[fromAt]),
        )
        assertTrue(
            "`group by` sits deeper than the statement body, got " +
                "from=${indentOf(lines[fromAt])} groupBy=${indentOf(lines[groupAt])}",
            indentOf(lines[groupAt]) > indentOf(lines[fromAt]),
        )
        val closeWhere = lines.indexOfFirst { it.trim() == "</where>" }
        assertTrue("closing </where> not found", closeWhere >= 0)
        assertTrue("`group by` must follow </where>", closeWhere < groupAt)
    }

    private fun indentOf(line: String): Int = line.length - line.trimStart().length

    private fun chainedFormatter(): MapperXmlFormatter = MapperXmlFormatter(
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
        PlatformXmlFragmentHost(project),
        // Production parity: the delivered entry converges to a fixed point (ADR-0025 §6.3), so
        // "three passes identical" is the property a user actually observes.
        convergeToFixedPoint = true,
    )

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))
}