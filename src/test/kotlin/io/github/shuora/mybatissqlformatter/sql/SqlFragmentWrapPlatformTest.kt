package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform coverage for issue #25 ("`<sql>` 片段包裹格式化", ADR-0016 §12), extending
 * [MybatisPlatformTestBase] like every other platform test (notes/14-sql-layer.md §test seam).
 *
 *  * **IU (Database Tools present).** Each checked-in golden case is formatted through the production
 *    SQL adapter and production XML fragment host in one [MapperXmlFormatter.format] call. The
 *    checked-in `expected.xml` is the output of the #43 recording pipeline against the #44 XML-first
 *    segment route (it is never hand-written). The legacy synthetic `SELECT ... FROM dual` wrapper is
 *    still exercised by the direct old-orchestrator plain test, but the mapper output never contains
 *    the wrapper suffix or a wrapper SELECT keyword; the token inventory stays conserved, and a second
 *    pass is byte-for-byte stable. The fallback golden case (a WHERE slice) keeps its interior
 *    byte-for-byte untouched.
 *  * **IC (no SQL support).** SQL degrades to pass-through; the chained output equals the XML-only
 *    composition, the inventory stays conserved, and no exception escapes.
 *
 * Methods follow the JUnit3 `test*` naming used by the platform TestCase base; do not switch to
 * `@Test` backtick names, which the JUnit38 runner does not discover.
 */
class SqlFragmentWrapPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testFragmentGoldenMatchesRealChain_isIdempotent_withoutWrapperResidue() {
        for (case in CASES) {
            val dir = TestDataPaths.resolve("golden/$case")
            val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)

            val output = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
            assertConserved("whole file '$case'", collect(input), collect(output))

            if (TempSqlDocumentFormatter.isSqlSupportPresent()) {
                val expectedFile = dir.resolve("expected.xml")
                if (Files.exists(expectedFile)) {
                    assertEquals(
                        "golden '$case' matches the real platform chain",
                        Files.readString(expectedFile, StandardCharsets.UTF_8),
                        output,
                    )
                }
                val second = runInWriteCommand { chainedFormatter().format(output, xmlStyle, sqlStyle) }
                assertEquals("second format pass must be byte-for-byte stable ('$case')", output, second)

                val inputBody = bodyOf(input, SQL_IDS.getValue(case))
                if (case == "sql-fragment-column-list") {
                    assertFalse(
                        "wrapper suffix FROM dual must not reach the mapper ('$case')",
                        output.contains("FROM dual", ignoreCase = true),
                    )
                    assertFalse(
                        "wrapper SELECT keyword must not reach the mapper ('$case')",
                        WRAPPED_SELECT_WORD.containsMatchIn(output),
                    )
                } else {
                    assertTrue(
                        "fallback fragment interior must survive untouched ('$case')",
                        output.contains(inputBody.trim()),
                    )
                }
                writeReport(case, input, output)
            } else {
                val xmlOnly = runInWriteCommand {
                    MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
                        .format(input, xmlStyle, sqlStyle)
                }
                assertEquals("without SQL support the chain must equal the XML-only composition", xmlOnly, output)
                assertConserved("degraded '$case'", collect(input), collect(output))
            }
        }
    }

    // --- Helpers -----------------------------------------------------------------------------

    private fun chainedFormatter(): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun bodyOf(mapperText: String, id: String): String {
        val open = Regex("""<sql\b[^>]*\bid\s*=\s*"$id"[^>]*>""").find(mapperText)
            ?: error("open <sql> tag with id '$id' not found")
        val close = mapperText.indexOf("</sql>", open.range.last + 1)
        return mapperText.substring(open.range.last + 1, close)
    }


    private fun writeReport(case: String, input: String, output: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# SQL fragment wrap golden report: $case")
            appendLine()
            appendLine("## Input")
            appendLine(input)
            appendLine("## Output after one MapperXmlFormatter.format (real SQL + XML platform chain)")
            appendLine(output)
        }
        Files.writeString(dir.resolve("$case.xml"), report, StandardCharsets.UTF_8)
    }

    private companion object {
        const val REPORT_DIR = "build/reports/sql-fragment-wrap"

        val CASES = listOf(
            "sql-fragment-column-list",
            "sql-fragment-where-fallback",
        )

        val SQL_IDS = mapOf(
            "sql-fragment-column-list" to "userColumns",
            "sql-fragment-where-fallback" to "userFilter",
        )

        val WRAPPED_SELECT_WORD = Regex("""\bSELECT\b""", RegexOption.IGNORE_CASE)
    }
}
