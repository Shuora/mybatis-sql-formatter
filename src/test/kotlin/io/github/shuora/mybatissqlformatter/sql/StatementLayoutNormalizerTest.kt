package io.github.shuora.mybatissqlformatter.sql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit4 tests for [StatementLayoutNormalizer] (issue #58, ADR-0025 §7). These pin the column
 * grid without the platform: the same rules the real-mapper probe asserts, on hand-written
 * statements of the same shape. No platform type appears here.
 */
class StatementLayoutNormalizerTest {

    private val unit = 4
    private val base = 8

    private fun normalize(text: String, margin: Int = 120): String =
        StatementLayoutNormalizer.normalize(listOf(text), base, unit, margin)!!.single()!!

    /** Columns of the lines whose trimmed text starts with [prefix]; the base is added back. */
    private fun columnsOf(text: String, prefix: String): List<Int> =
        text.split("\n")
            .filter { it.trimStart().startsWith(prefix) }
            .map { it.length - it.trimStart().length + base }

    private fun columns(text: String): List<Int> =
        text.split("\n").map { it.length - it.trimStart().length + base }

    @Test
    fun `join keyword lines land on base plus one unit`() {
        val input = """
            select a.ins_sno
            from oms_ins a
              left join oms_inq_ins_claim b on a.ins_sno = b.ins_sno
                 left join oms_bank_ord r
            on r.ins_sno = a.ins_sno and r.alr_cancel_flag = 'F'
            inner join oms_ib_up_quote s on s.quote_sno = -1
        """.trimIndent()

        val out = normalize(input)

        assertEquals(listOf(12, 12), columnsOf(out, "left join"))
        assertEquals(listOf(12), columnsOf(out, "inner join"))
    }

    @Test
    fun `on lines land on base plus two units`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            left join oms_bank_ord r
            on r.ins_sno = a.ins_sno
            left join oms_ib_up_quote s
                    on s.quote_sno = -1
        """.trimIndent()

        val out = normalize(input)

        assertEquals(listOf(16, 16), columnsOf(out, "on "))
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

        assertEquals(12, out[2]) // left join (
        assertEquals(16, out[3]) // select inside the derived table
        assertEquals(16, out[5]) // group by inside the derived table
        assertEquals(12, out[6]) // ) o returns to the join column
        assertEquals(16, out[7]) // on
    }

    @Test
    fun `long derived join folds after the paren and long join folds before on`() {
        val input = """
            select a.ins_sno
            from oms_ins a
            left join (select oomc.ins_sno, oomc.ins_mod_sno, oomc.ins_date, max(oomc.out_status) as out_status from oms_otc_match_confirm oomc where oomc.deal_status != '5' group by ins_sno, ins_mod_sno, ins_date) q on q.ins_sno = a.ins_sno and q.ins_date = a.ins_date
            left join oms_bank_match p on p.ord_sno = r.ord_sno and p.ord_date = r.ord_date and p.match_status != '4' and p.ins_sno = a.ins_sno
        """.trimIndent()

        val out = normalize(input)

        assertTrue(out.split("\n").any { it.trim() == "left join (" })
        assertTrue(out.split("\n").any { it.trimStart().startsWith("on p.ord_sno") })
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
              left join (select oomc.ins_sno, oomc.ins_mod_sno, oomc.ins_date, max (oomc.out_status) as out_status from oms_otc_match_confirm oomc where oomc.deal_status != '5' group by ins_sno, ins_mod_sno, ins_date) q on q.ins_sno = a.ins_sno
            left join oms_bank_ord r
            on r.ins_sno = a.ins_sno
        """.trimIndent()

        val once = normalize(input)

        assertEquals(once, normalize(once))
    }

    @Test
    fun `statement without a from clause is left alone`() {
        val input = "update oms_ins set status = 1 where ins_sno = #{insSno}"

        assertEquals(input, normalize(input))
    }
}