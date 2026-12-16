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
 * Issue #55 / ticket #56: the FROM / JOIN grid takes its indent unit from `Code Style | SQL`, not
 * from `Code Style | XML`. With the SQL unit at 2 and the XML unit at the platform default, every
 * level of a statement must move by 2 columns — an `on` line one unit below its join, a derived
 * table body one unit below its opener.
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
        assertEquals("from keeps the statement body column", 8, fromColumn)
        assertEquals("a join aligns with its level's from", fromColumn, columnOf(out, "left join oms_bank_ord r"))
        assertEquals("`on` sits one SQL unit below the join column", fromColumn + 2, columnOf(out, "on r.ins_sno"))
        assertEquals("a derived body sits one SQL unit below its opener", fromColumn + 2, columnOf(out, "from oms_out_sett_record"))
        assertEquals("the derived table's own `on` keeps the same column", fromColumn + 2, columnOf(out, "on a.ins_sno = o.ins_sno"))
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