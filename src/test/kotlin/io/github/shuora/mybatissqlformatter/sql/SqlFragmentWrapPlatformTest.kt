package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.codeStyle.CodeStyleManager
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
 *    checked-in `expected.xml` is the output of that real chain (regeneration procedure recorded in
 *    `notes/25-sql-fragment.md`; it is never hand-written). The wrapped `SELECT ... FROM dual`
 *    document exists only inside the detached `.sql` adapter: the mapper output must not contain the
 *    wrapper suffix or a standalone SELECT keyword, the token inventory stays conserved, and a second
 *    pass is byte-for-byte stable. The column-list fragment's select-list lines match a direct
 *    `.sql` reformat of the same list inside a synthetic `SELECT ... FROM dual`. The fallback golden
 *    case (a WHERE slice) comes back with its interior byte-for-byte untouched.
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
                val outputBody = bodyOf(output, SQL_IDS.getValue(case))
                if (case == "sql-fragment-column-list") {
                    assertFalse(
                        "wrapper suffix FROM dual must not reach the mapper ('$case')",
                        output.contains("FROM dual", ignoreCase = true),
                    )
                    assertFalse(
                        "wrapper SELECT keyword must not reach the mapper ('$case')",
                        WRAPPED_SELECT_WORD.containsMatchIn(output),
                    )
                    assertSelectListMatchesDirectSql(inputBody, outputBody)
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

    /**
     * Fidelity reference (issue #25 acceptance 1): the fragment list is masked, wrapped in a
     * synthetic `SELECT ... FROM dual`, reformatted through a detached `.sql` document and extracted
     * again exactly as the production fragment reformer does. Non-blank line layout of this reference
     * list must match the fragment body reaching the mapper output.
     */
    private fun assertSelectListMatchesDirectSql(fragmentBody: String, outputBody: String) {
        val masked = PlaceholderGuard.mask(fragmentBody)
        val file = myFixture.configureByText("reference.sql", "SELECT ${masked.masked} FROM dual")
        runInWriteCommand { CodeStyleManager.getInstance(project).reformat(file) }
        val list = WRAPPED_SELECT.matchEntire(file.text.trim())?.groups?.get("list")?.value?.trim()
        val reference = if (list != null) {
            PlaceholderGuard.restore(list, masked.placeholders) ?: fragmentBody
        } else {
            fragmentBody
        }

        val refLines = reference.lines().filter { it.isNotBlank() }.map { collapse(it) }
        val actLines = outputBody.lines().filter { it.isNotBlank() }.map { collapse(it) }
        assertEquals(
            "column-list fragment lines differ from a direct .sql reformat of the same wrapped list\n" +
                "--- reference ---\n$refLines\n--- actual ---\n$actLines",
            refLines,
            actLines,
        )
    }

    private fun collapse(line: String): String = Regex("\\s+").replace(line.trim(), " ")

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

        val WRAPPED_SELECT = Regex(
            """^\s*SELECT\s+(?<list>[\s\S]+?)\s+FROM\s+dual\s*;?\s*$""",
            RegexOption.IGNORE_CASE,
        )
        val WRAPPED_SELECT_WORD = Regex("""\bSELECT\b""", RegexOption.IGNORE_CASE)
    }
}
