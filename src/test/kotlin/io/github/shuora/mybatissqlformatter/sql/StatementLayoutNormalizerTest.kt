package io.github.shuora.mybatissqlformatter.sql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for [StatementLayoutNormalizer] (issue #55, ADR-0025 §7). These pin the column
 * relations without the platform: every level is `Base Column + unit × paren depth`, a level's
 * `from` and its joins share one column, `on` sits one unit deeper, and a closing paren returns to
 * the column of the line that opened it. No platform type appears here.
 */
class StatementLayoutNormalizerTest {

    private val unit = 4
    private val base = 8

    private fun normalize(text: String): String =
        StatementLayoutNormalizer.normalize(listOf(text), base, unit)!!.single()!!

    /** Columns of the lines whose trimmed text starts with [prefix]; the base is added back. */
    private fun columnsOf(text: String, prefix: String): List<Int> =
        text.split("\n")
            .filter { it.trimStart().startsWith(prefix) }
            .map { it.length - it.trimStart().length + base }

    private fun columns(text: String): List<Int> =
        text.split("\n").map { it.length - it.trimStart().length + base }

    @Test
    fun `join keyword lines land on the column of their level`() {
        val input = """
            select a.ins_sno
            from oms_ins a
              left join oms_inq_ins_claim b on a.ins_sno = b.ins_sno
                 left join oms_bank_ord r
            on r.ins_sno = a.ins_sno and r.alr_cancel_flag = 'F'
            inner join oms_ib_up_quote s on s.quote_sno = -1
        """.trimIndent()

        val out = normalize(input)

        assertEquals("from sits on the statement body column", listOf(base), columnsOf(out, "from "))
        assertEquals("all joins align with their level's from", listOf(base, base), columnsOf(out, "left join"))
        assertEquals(listOf(base), columnsOf(out, "inner join"))
    }

    @Test
    fun `on lines land one unit below the join column`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            left join oms_bank_ord r
            on r.ins_sno = a.ins_sno
            left join oms_ib_up_quote s
                    on s.quote_sno = -1
        """.trimIndent()

        val out = normalize(input)

        assertEquals(listOf(base + unit, base + unit), columnsOf(out, "on "))
    }

    @Test
    fun `derived table body is one unit below its join and the close returns to the join`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            left join (
            select ins_sno, max(sett_status) sett_status
            from oms_out_sett_record
            group by ins_sno
            ) o
            on a.ins_sno = o.ins_sno
        """.trimIndent()

        val out = columns(normalize(input))

        assertEquals(base, out[2]) // left join, on the statement body column
        assertEquals(base + unit, out[3]) // select inside the derived table
        assertEquals(base + unit, out[4]) // its from
        assertEquals(base + unit, out[5]) // group by inside the derived table
        assertEquals(base, out[6]) // ) o returns to the join column
        assertEquals(base + unit, out[7]) // on
    }

    @Test
    fun `second level derived table adds exactly one unit per level`() {
        val input = """
            select a.ins_sno
            from (
            select g.ins_sno
            from oms_ins g
            inner join (
            select h.ins_sno
            from oms_instructstock h
            ) i on g.ins_sno = i.ins_sno
            ) m
            order by m.ins_sno
        """.trimIndent()

        val out = columns(normalize(input))

        assertEquals(base, out[1]) // from (
        assertEquals(base + unit, out[2]) // select of level 1
        assertEquals(base + unit, out[4]) // inner join of level 1
        assertEquals(base + 2 * unit, out[5]) // select of level 2
        assertEquals(base + 2 * unit, out[6]) // its from
        assertEquals(base + unit, out[7]) // ) i returns one level
        assertEquals(base, out[8]) // ) m returns to the statement level
    }

    @Test
    fun `inline on clauses stay on their join line`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            inner join oms_ib_up_quote s on s.quote_sno = -1 and s.flag = 'F'
            left join (
            select oomc.ins_sno, max(oomc.out_status) as out_status
            from oms_otc_match_confirm oomc
            group by oomc.ins_sno
            ) q on q.ins_sno = a.ins_sno and q.ins_date = a.ins_date
        """.trimIndent()

        val out = normalize(input)

        val lines = out.split("\n")
        assertEquals("an inline `on` must not be split onto its own line", 1, lines.count { it.contains("inner join oms_ib_up_quote") })
        assertTrue(lines.any { it.trimStart().startsWith("inner join oms_ib_up_quote s on s.quote_sno = -1") })
        assertTrue(lines.any { it.trimStart().startsWith(") q on q.ins_sno = a.ins_sno") })
        assertFalse(lines.any { it.trimStart().startsWith("on q.") })
    }

    @Test
    fun `a long join line is not folded at any margin`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            left join (select oomc.ins_sno, oomc.ins_mod_sno, oomc.ins_date, max(oomc.out_status) as out_status from oms_otc_match_confirm oomc where oomc.deal_status != '5' group by ins_sno, ins_mod_sno, ins_date) q on q.ins_sno = a.ins_sno and q.ins_date = a.ins_date
        """.trimIndent()

        val out = normalize(input)

        val joinLines = out.split("\n").filter { it.trimStart().startsWith("left join") }
        assertEquals(1, joinLines.size)
        assertTrue(joinLines.single().contains("left join (select oomc.ins_sno"))
        assertTrue(joinLines.single().endsWith("q.ins_date = a.ins_date"))
    }

    @Test
    fun `function name loses the gap before its paren but keywords keep it`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            where a.flag in ('1','2') and max (a.qty) > 0 and DB_IF_NULL (a.x, 0) = 0
        """.trimIndent()

        val out = normalize(input)

        assertTrue(out.contains("max(a.qty)"))
        assertTrue(out.contains("DB_IF_NULL(a.x, 0)"))
        assertTrue(out.contains("in ('1','2')"))
        assertFalse(out.contains("max ("))
    }

    @Test
    fun `normalisation is idempotent`() {
        val input = """
            select a.ins_sno
            from oms_ins a
              left join (select oomc.ins_sno, oomc.ins_mod_sno, max (oomc.out_status) as out_status from oms_otc_match_confirm oomc group by ins_sno, ins_mod_sno) q on q.ins_sno = a.ins_sno
            left join oms_bank_ord r
            on r.ins_sno = a.ins_sno
        """.trimIndent()

        val once = normalize(input)

        assertEquals(once, normalize(once))
    }

    @Test
    fun `statement without a join keeps the engine layout`() {
        val input = "update oms_ins set status = 1 where ins_sno = #{insSno}"

        assertEquals(input, normalize(input))
    }
}