package io.github.shuora.mybatissqlformatter.spike

import com.intellij.lang.xml.XMLLanguage
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.xml.XmlFile
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.xml.MapperDocument

/**
 * Issue #36 isolation probe: bisects why `CodeStyleManager.reformat` on the detached XML file costs
 * ~1.3 s on the SQL-layer output body but ~40 ms on the original body. Synthetic bodies vary one
 * structural aspect at a time: inline island, flush-left multiline island, block-nested `<if>`
 * element, and a sentinel body with no SQL-looking text at all. Skips on IC.
 */
class DetachedPlatformCostProbeTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testProbeXmlHostOnAfterSqlBody() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return
        val project = myFixture.project
        val original = MapperFixtureSupport.benchmarkMapper(STATEMENTS)

        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project), FailureSink.NONE)
        val afterSql = runInCommand(project) {
            sqlFormatter.formatAfterXml(original, original, sqlStyle, xmlStyle, FormatProgress.NONE)
        }
        val afterDoc = MapperDocument.parse(afterSql) ?: error("after-SQL mapper did not parse")
        val origDoc = MapperDocument.parse(original) ?: error("original mapper did not parse")

        val reportsDir = java.io.File("build/reports/perf-iu-2000")
        reportsDir.mkdirs()
        java.io.File(reportsDir, "original.xml").writeText(original)
        java.io.File(reportsDir, "after-sql.xml").writeText(afterSql)

        val factory = PsiFileFactory.getInstance(project)
        val codeStyle = CodeStyleManager.getInstance(project)

        val bodies = linkedMapOf(
            "afterSql" to afterDoc.body,
            "original" to origDoc.body,
            "inlineIsland" to inlineIslandBody(),
            "flushMultiline" to flushMultilineBody(),
            "nestedBlock" to nestedBlockBody(),
            "sentinel" to sentinelBody(),
            "placeholderInline" to placeholderInlineBody(),
            "placeholderMultiline" to placeholderMultilineBody(),
        )

        bodies.forEach { (_, body) -> repeat(WARMUP_REPS) { timeWhole(factory, codeStyle, project, body) } }
        val timings = bodies.mapValues { (_, body) ->
            List(REPS) { timeWhole(factory, codeStyle, project, body) }
        }

        SpikeMetrics.record(
            "MSF-PROBE-DETACH statements=$STATEMENTS originalLen=${original.length} afterSqlLen=${afterSql.length} " +
                timings.entries.joinToString(" ") { "${it.key}Ms=${it.value}" },
        )
    }

    private fun timeWhole(factory: PsiFileFactory, codeStyle: CodeStyleManager, project: Project, body: String): Long =
        runInCommand(project) {
            val start = System.nanoTime()
            val file = factory.createFileFromText("mybatis-fragment.xml", XMLLanguage.INSTANCE,
                "<root>\n$body\n</root>") as XmlFile
            codeStyle.reformat(file)
            (System.nanoTime() - start) / 1_000_000
        }

    private fun inlineIslandBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <select id=\"select_$i\" resultType=\"map\">")
            append("SELECT id, name FROM perf_$i WHERE id = #{id_$i} ORDER BY created_at DESC")
            append("</select>\n")
        }
    }

    private fun flushMultilineBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <select id=\"select_$i\" resultType=\"map\">\n")
            append("SELECT id, name\n")
            append("FROM perf_$i\n")
            append("WHERE id = #{id_$i}\n")
            append("ORDER BY created_at DESC\n")
            append("    </select>\n")
        }
    }

    private fun nestedBlockBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <select id=\"dynamic_$i\" resultType=\"map\">\n")
            append("SELECT id, name\nFROM perf_$i\nWHERE 1 = 1\n")
            append("<if test=\"name != null\">\n    AND name = #{name_$i}\n</if>\n")
            append("<foreach collection=\"ids\" item=\"id\">\n    AND id = #{id}\n</foreach>\n")
            append("    </select>\n")
        }
    }

    private fun placeholderInlineBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <select id=\"select_$i\" resultType=\"map\">__MSF_PH_${i}__</select>\n")
        }
    }

    private fun placeholderMultilineBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <select id=\"select_$i\" resultType=\"map\">\n")
            append("__MSF_PH_${i}__\n")
            append("    </select>\n")
        }
    }

    private fun sentinelBody(): String = buildString {
        repeat(STATEMENTS) { i ->
            append("    <resultMap id=\"map_$i\" type=\"com.example.User\">\n")
            append("        <id property=\"id\" column=\"id\"/>\n")
            append("        <result property=\"name\" column=\"name\"/>\n")
            append("    </resultMap>\n")
        }
    }

    private fun <T> runInCommand(project: Project, block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable { block() })

    private companion object {
        const val WARMUP_REPS = 2
        const val REPS = 5
        const val STATEMENTS = 430
    }
}
