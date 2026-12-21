package io.github.shuora.mybatissqlformatter.entry

import com.intellij.lang.Language
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost

/**
 * Since 0.5.0 the primary path (whole-statement platform layout, spec #64) takes every column from
 * `Code Style | SQL`; the 0.4.x FROM / JOIN grid and Boundary Tag aligner remain only as the
 * fallback when the platform formatter is unavailable or its output cannot be welded, and that
 * fallback grid still takes its indent unit from `Code Style | SQL`, not from `Code Style | XML`
 * (issue #55 / ticket #56).
 */
class SqlIndentUnitPlatformTest : MybatisPlatformTestBase() {

    private var savedSqlIndent: Int? = null

    override fun tearDown() {
        try {
            savedSqlIndent?.let { restoreSqlIndent(it) }
        } finally {
            super.tearDown()
        }
    }

    fun testSqlIndentUnitReachesTheSnapshot() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        setSqlIndent(2)

        val snapshots = DefaultCodeStyleSnapshotProvider.snapshots(project, null)

        assertEquals("the snapshot must carry the SQL indent unit", 2, snapshots.sql.indentSize)
    }

    fun testGridColumnsFollowTheSqlIndentUnit() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        setSqlIndent(2)
        val snapshots = DefaultCodeStyleSnapshotProvider.snapshots(project, null)

        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.mapper.IndentDao">
                <select id="selectIndent" resultType="map">
                    select a.ins_sno
                    from oms_ins a
                    left join oms_bank_ord r
                    on r.ins_sno = a.ins_sno
                    left join (
                    select ins_sno, max(sett_status) sett_status
                    from oms_out_sett_record
                    group by ins_sno
                    ) o
                    on a.ins_sno = o.ins_sno
                </select>
            </mapper>
        """.trimIndent()

        val out = runInWriteCommand {
            MapperXmlFormatter(
                PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
                PlatformXmlFragmentHost(project),
                convergeToFixedPoint = true,
            ).format(input, snapshots.xml, snapshots.sql)
        }

        val fromColumn = columnOf(out, "from oms_ins a")
        val joinColumn = columnOf(out, "left join oms_bank_ord r")
        assertEquals("the statement body keeps the XML base column", 8, fromColumn)
        assertEquals("the platform lays the join out from the SQL indent snapshot", 15, joinColumn)
        assertEquals("`on` follows the platform join continuation column", 25, columnOf(out, "on r.ins_sno"))
        assertEquals("the derived body follows the platform aligned column", 26, columnOf(out, "from oms_out_sett_record"))
        assertEquals("the derived table's own `on` keeps that platform column", 25, columnOf(out, "on a.ins_sno = o.ins_sno"))
    }

    /**
     * Issue #61: in a derived table the container boundary tag takes its level's SQL column (the
     * column of the derived `from`), and its subtree steps by the XML indent unit from there.
     */
    fun testDerivedTableBoundaryTagsFollowTheSqlGrid() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        setSqlIndent(2)
        val snapshots = DefaultCodeStyleSnapshotProvider.snapshots(project, null)
        val xmlUnit = snapshots.xml.indentSize

        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.mapper.IndentTagDao">
                <select id="selectIndentTags" resultType="map">
                    select a.ins_sno
                    from oms_ins a
                    inner join (
                    select h.ins_sno
                    from oms_ins_head h
                    <where>
                        <if test="x != null">
                            and h.x = #{x}
                        </if>
                    </where>
                    group by h.ins_sno) i
                    on a.ins_sno = i.ins_sno
                </select>
            </mapper>
        """.trimIndent()

        val out = runInWriteCommand {
            MapperXmlFormatter(
                PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
                PlatformXmlFragmentHost(project),
                convergeToFixedPoint = true,
            ).format(input, snapshots.xml, snapshots.sql)
        }

        val fromColumn = columnOf(out, "from oms_ins a")
        val derivedColumn = columnOf(out, "from oms_ins_head h")
        assertEquals("the statement body keeps the XML base column", 8, fromColumn)
        assertEquals("the platform puts the derived body under its join", 27, derivedColumn)
        assertEquals("the derived table's <where> lands on its derived `from` column", derivedColumn, columnOf(out, "<where>"))
        assertEquals("its <if> sits one XML unit deeper", derivedColumn + xmlUnit, columnOf(out, "<if "))
        assertEquals("</if> returns to its open tag's column", derivedColumn + xmlUnit, columnOf(out, "</if>"))
        assertEquals("</where> returns to its open tag's column", derivedColumn, columnOf(out, "</where>"))
    }

    /**
     * Issue #62: a leaf boundary tag (`<include/>` / `<bind/>`) past the first `from` sits on the
     * previous SQL line's column (the continuation column), not on the level column.
     */
    fun testLeafBoundaryTagUsesPlatformChosenColumn() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        setSqlIndent(2)
        val snapshots = DefaultCodeStyleSnapshotProvider.snapshots(project, null)

        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.mapper.IncludeLeafDao">
                <select id="selectIncludeLeaf" resultType="map">
                    select a.ins_sno
                    from oms_ins a
                    inner join oms_instrstksum g
                    on a.ins_sno = g.ins_sno
                    and a.ins_mod_sno = g.ins_mod_sno
                    <include refid="insAlgorRunStatusJoin"/>
                    left join oms_bank_ord r on r.ins_sno = a.ins_sno
                </select>
            </mapper>
        """.trimIndent()

        val out = runInWriteCommand {
            MapperXmlFormatter(
                PureSqlStatementFormatter(TempSqlSqlIslandEngine(project)),
                PlatformXmlFragmentHost(project),
                convergeToFixedPoint = true,
            ).format(input, snapshots.xml, snapshots.sql)
        }

        val fromColumn = columnOf(out, "from oms_ins a")
        val joinColumn = columnOf(out, "inner join oms_instrstksum g")
        assertEquals("the statement body keeps the XML base column", 8, fromColumn)
        assertEquals("the platform lays the inner join out from the SQL indent snapshot", 15, joinColumn)
        assertEquals("`on` follows the platform join continuation column", 26, columnOf(out, "on a.ins_sno = g.ins_sno"))
        assertEquals("the continuation line follows that `on` column", 28, columnOf(out, "and a.ins_mod_sno"))
        assertEquals("the leaf tag sits on the platform comment marker column", 10, columnOf(out, "<include "))
        assertEquals("the join after the leaf keeps the platform join column", joinColumn, columnOf(out, "left join oms_bank_ord r"))
    }

    private fun columnOf(text: String, prefix: String): Int {
        val line = text.lines().firstOrNull { it.trimStart().startsWith(prefix) }
        checkNotNull(line) { "no line starts with `$prefix` in:\n$text" }
        return line.length - line.trimStart().length
    }

    private fun sqlIndentOptions() = CodeStyleSettingsManager.getInstance(project).currentSettings
        .getCommonSettings(Language.findLanguageByID("SQL")!!)
        .indentOptions!!

    private fun setSqlIndent(size: Int) {
        val options = sqlIndentOptions()
        savedSqlIndent = options.INDENT_SIZE
        options.INDENT_SIZE = size
        options.CONTINUATION_INDENT_SIZE = size
    }

    private fun restoreSqlIndent(size: Int) {
        sqlIndentOptions().INDENT_SIZE = size
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))
}