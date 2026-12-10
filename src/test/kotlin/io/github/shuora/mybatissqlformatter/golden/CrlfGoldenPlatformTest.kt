package io.github.shuora.mybatissqlformatter.golden

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.AttributeConservation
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
 * Platform coverage for issue #38 B3: checked-in CRLF golden cases under the `golden/crlf-` prefix.
 *
 * The real SQL + XML chain must (a) keep the inventory and every boundary attribute, (b) not mix
 * line endings in its output (no lone LF next to CRLF), and (c) reproduce the first pass byte-for-byte
 * on the second pass. The checked-in `expected.xml` is the real-chain output captured on IU — it is
 * never hand-written. On IC (SQL absent) only the degradation contract, inventory conservation and
 * second-pass stability are asserted; the expected comparison is skipped there.
 */
class CrlfGoldenPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testCrlfGolden_noMixedLineEndings_isIdempotent_expectedMatchesRealChain() {
        for (case in CASES) {
            val dir = TestDataPaths.resolve("golden/$case")
            val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)

            assertTrue("golden '$case' input must use CRLF", input.contains("\r\n"))
            assertFalse(
                "golden '$case' input must not mix in lone LF",
                input.replace("\r\n", "").contains("\n"),
            )

            val output = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
            assertConserved("whole file '$case'", collect(input), collect(output))
            AttributeConservation.assertConserved("whole file '$case'", input, output)
            assertNoMixedLineEndings(case, output)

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
                writeRawReport(case, output)
            } else {
                val xmlOnly = runInWriteCommand {
                    MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
                        .format(input, xmlStyle, sqlStyle)
                }
                assertEquals("without SQL support the chain equals the XML-only composition", xmlOnly, output)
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

    private fun assertNoMixedLineEndings(case: String, text: String) {
        val loneLf = text.replace("\r\n", "").count { it == '\n' }
        assertEquals("[$case] output mixes CRLF and lone LF line endings", 0, loneLf)
    }

    private fun writeRawReport(case: String, output: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$case.actual.xml"), output, StandardCharsets.UTF_8)
    }

    private companion object {
        const val REPORT_DIR = "build/reports/crlf-golden"
        val CASES = listOf("crlf-plain-select")
    }
}
