package io.github.shuora.mybatissqlformatter.sql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for [BoundaryTagAligner] (issue #61, ADR-0025 §7): inside a statement laid out
 * on the SQL grid, a top-level container boundary tag lands on the level column of its paren depth
 * (the column of the `from` / `join` of its level) and its whole subtree shifts as one block, so
 * every relative column inside it is kept and a closing tag returns to its open tag's column. No
 * platform type appears here.
 */
class BoundaryTagAlignerTest {

    private val base = 8
    private val unit = 4

    private fun l(column: Int, text: String): String = " ".repeat(column) + text

    private fun bodyOf(vararg lines: String): String = lines.joinToString("\n", prefix = "\n", postfix = "\n")

    private fun align(body: String): String = BoundaryTagAligner.align(body, baseColumn = base, unit = unit, tabSize = 4)

    private fun columnOf(text: String, prefix: String): Int {
        val line = text.lines().firstOrNull { it.trimStart().startsWith(prefix) }
        checkNotNull(line) { "no line starts with `$prefix` in:\n$text" }
        return line.length - line.trimStart().length
    }

    @Test
    fun `container root in a derived table lands on the level column and its subtree shifts as one block`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(8, "<where>"),
            l(12, "<if test=\"x != null\">"),
            l(16, "and h.x = #{x}"),
            l(12, "</if>"),
            l(12, "<if test=\"ids != null\">"),
            l(16, "and h.id in"),
            l(16, "<foreach item=\"i\" collection=\"ids\" open=\"(\" separator=\",\" close=\")\">"),
            l(20, "#{i}"),
            l(16, "</foreach>"),
            l(12, "</if>"),
            l(8, "</where>"),
            l(12, "group by h.ins_sno) i"),
            l(12, "on a.ins_sno = i.ins_sno"),
        )

        val out = align(body)

        assertEquals(12, columnOf(out, "<where>"))
        assertEquals(16, columnOf(out, "<if "))
        assertEquals(20, columnOf(out, "and h.x = #{x}"))
        assertEquals(16, columnOf(out, "</if>"))
        assertEquals(20, columnOf(out, "<foreach "))
        assertEquals(24, columnOf(out, "#{i}"))
        assertEquals(20, columnOf(out, "</foreach>"))
        assertEquals(12, columnOf(out, "</where>"))
        assertEquals("the derived body keeps its grid column", 12, columnOf(out, "from oms_ins_head h"))
        assertEquals("the SQL after the subtree keeps its grid column", 12, columnOf(out, "on a.ins_sno"))
    }

    @Test
    fun `container at depth zero keeps its column and its subtree`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join oms_bank_ord r on r.ins_sno = a.ins_sno"),
            l(8, "<where>"),
            l(12, "<if test=\"status != null\">"),
            l(16, "and a.status = #{status}"),
            l(12, "</if>"),
            l(8, "</where>"),
            l(8, "order by a.ins_sno"),
        )

        assertEquals(body, align(body))
    }

    @Test
    fun `an inline body on the root tag line moves with the line and is not split`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(8, "<if test=\"x != null\">and h.x = #{x}</if>"),
            l(12, ") i on a.ins_sno = i.ins_sno"),
        )

        val out = align(body)

        val lines = out.lines().filter { it.contains("<if ") }
        assertEquals("an inline tag is not split onto its own line", 1, lines.size)
        assertEquals(12, columnOf(out, "<if "))
        assertTrue(lines.single().endsWith("<if test=\"x != null\">and h.x = #{x}</if>"))
    }

    @Test
    fun `a tag sharing its line with SQL stays inline and the line is not split`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "left join oms_instrstksum g <include refid=\"extra\"/>"),
            l(12, "on a.ins_sno = g.ins_sno"),
            l(8, "left join oms_bank_ord r on r.ins_sno = g.ins_sno"),
        )

        val out = align(body)

        assertEquals("a tag on a SQL line is not split onto its own line", body, out)
        assertEquals(1, out.lines().count { it.contains("<include ") })
    }

    @Test
    fun `a top-level comment stays while a comment inside the subtree moves with it`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(8, "<!-- top level -->"),
            l(8, "<where>"),
            l(12, "<!-- inside where -->"),
            l(12, "<if test=\"x != null\">"),
            l(16, "and h.x = #{x}"),
            l(12, "</if>"),
            l(8, "</where>"),
            l(12, ") i on a.ins_sno = i.ins_sno"),
        )

        val out = align(body)

        assertEquals("a top-level comment keeps the XML column", 8, columnOf(out, "<!-- top level -->"))
        assertEquals("a comment in the subtree moves with it", 16, columnOf(out, "<!-- inside where -->"))
        assertEquals(12, columnOf(out, "<where>"))
    }

    @Test
    fun `tags before the first from stay where the XML layer put them`() {
        val body = bodyOf(
            l(8, "select"),
            l(8, "<include refid=\"cols\"/>"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(8, "<where>"),
            l(12, "<if test=\"x != null\">"),
            l(16, "and h.x = #{x}"),
            l(12, "</if>"),
            l(8, "</where>"),
            l(12, "group by h.ins_sno) i"),
            l(12, "on a.ins_sno = i.ins_sno"),
        )

        val out = align(body)

        assertEquals("a tag in the select list keeps its XML column", 8, columnOf(out, "<include "))
        assertEquals("a tag after the first from follows the grid", 12, columnOf(out, "<where>"))
    }

    @Test
    fun `a tag in a second-level derived table lands on its own level column`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from ("),
            l(12, "select g.ins_sno"),
            l(12, "from oms_ins g"),
            l(12, "inner join ("),
            l(16, "select h.ins_sno"),
            l(16, "from oms_ins_head h"),
            l(12, "<where>"),
            l(16, "<if test=\"x != null\">"),
            l(20, "and h.x = #{x}"),
            l(16, "</if>"),
            l(12, "</where>"),
            l(16, ") i on g.ins_sno = i.ins_sno"),
            l(12, ") m"),
        )

        val out = align(body)

        assertEquals(16, columnOf(out, "<where>"))
        assertEquals(20, columnOf(out, "<if "))
        assertEquals(24, columnOf(out, "and h.x = #{x}"))
        assertEquals(16, columnOf(out, "</where>"))
    }

    @Test
    fun `alignment is idempotent`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(8, "<where>"),
            l(12, "<if test=\"x != null\">"),
            l(16, "and h.x = #{x}"),
            l(12, "</if>"),
            l(8, "</where>"),
            l(12, "group by h.ins_sno) i"),
            l(12, "on a.ins_sno = i.ins_sno"),
        )

        val once = align(body)

        assertEquals(once, align(once))
    }

    @Test
    fun `a leaf root lands on the previous SQL line column instead of the level column`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "left join oms_instrstksum g"),
            l(12, "on a.ins_sno = g.ins_sno"),
            l(12, "and a.ins_mod_sno = g.ins_mod_sno"),
            l(8, "<include refid=\"insAlgorRunStatusJoin\"/>"),
            l(8, "left join oms_bank_ord r on r.ins_sno = a.ins_sno"),
        )

        val out = align(body)

        assertEquals(12, columnOf(out, "<include "))
        assertEquals("the join after the leaf keeps the level column", 8, columnOf(out, "left join oms_bank_ord r"))
    }

    @Test
    fun `a top-level bind root follows the same continuation rule`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "left join oms_instrstksum g"),
            l(12, "on a.ins_sno = g.ins_sno"),
            l(12, "and a.ins_mod_sno = g.ins_mod_sno"),
            l(8, "<bind name=\"rowid\" value=\"'1'\"/>"),
            l(8, "left join oms_bank_ord r on r.ins_sno = a.ins_sno"),
        )

        val out = align(body)

        assertEquals(12, columnOf(out, "<bind "))
    }

    @Test
    fun `a leaf inside a derived table follows the shifted SQL line above it`() {
        val body = bodyOf(
            l(8, "select a.ins_sno"),
            l(8, "from oms_ins a"),
            l(8, "inner join ("),
            l(12, "select h.ins_sno"),
            l(12, "from oms_ins_head h"),
            l(16, "left join oms_claim c"),
            l(16, "on h.ins_sno = c.ins_sno"),
            l(16, "and h.ins_mod_sno = c.ins_mod_sno"),
            l(12, "<include refid=\"claimExtra\"/>"),
            l(16, ") i on a.ins_sno = i.ins_sno"),
        )

        val out = align(body)

        assertEquals(16, columnOf(out, "<include "))
    }

    @Test
    fun `a zero unit disables alignment`() {
        val body = bodyOf(l(8, "from oms_ins a"), l(8, "<where>"), l(8, "</where>"))

        assertEquals(body, BoundaryTagAligner.align(body, baseColumn = base, unit = 0, tabSize = 4))
    }
}