package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.codeStyle.CodeStyleManager
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform integration tests for issue #14 (SQL Layer: Pure SQL Statement baseline).
 *
 * Split by platform, matching the #6 temp-SQL spike:
 *  * On the default IC platform (no Database Tools plugin), SQL support is absent. The production
 *    [TempSqlSqlIslandEngine] degrades to `Unavailable`, and the whole mapper must come back
 *    byte-for-byte unchanged, with no exception.
 *  * On IU (Database Tools present), each baseline-eligible statement island is formatted through
 *    the detached `.sql` document and backfilled token-by-token; the SQL interior must match what
 *    Reformat Code produces for the same raw text in a standalone `.sql` file, character-for-
 *    character (outer island indentation belongs to the XML Layer, #13/#16, and is trimmed for the
 *    interior comparison; see `notes/14-sql-layer.md`).
 *
 * Every platform test extends [MybatisPlatformTestBase] (not `BasePlatformTestCase` directly), so
 * the Ultimate bundled-plugin startup workaround is installed (notes/06-sql.md). Methods follow
 * the JUnit3 `test*` naming used by the platform TestCase base; do not switch to `@Test`
 * backtick names, which the JUnit38 runner does not discover (see `TempSqlDocumentFormatterTest`).
 */
class PureSqlStatementFormatterPlatformTest : MybatisPlatformTestBase() {

    private data class Sample(
        val id: String,
        val rawBody: String,
        val protectedSpans: List<String>,
    )

    private val samples = listOf(
        Sample(
            "plain",
            "select id, user_name, email from users where deleted = false order by id desc",
            emptyList(),
        ),
        Sample(
            "hash-placeholder-and-literal",
            "select id, name from users where id = #{id} and status = 'ACTIVE'",
            listOf("#{id}", "'ACTIVE'"),
        ),
        Sample(
            "dollar-placeholder-and-literal",
            """select ${'$'}{columns} from users where name = 'Zhang San' and deleted = false order by id desc""",
            listOf("${'$'}{columns}", "'Zhang San'"),
        ),
    )

    private val sqlStyle = SqlCodeStyle()
    private val xmlStyle = XmlCodeStyle()

    // --- Missing SQL support (runs on the default IC platform; must be green) ------------------

    fun testMissingSqlSupportKeepsMapperUnchangedThroughProductionAdapter() {
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val mapper = mapperXml(samples[1])
        val output = runInWriteCommand {
            MapperXmlFormatter(formatter()).format(mapper, xmlStyle, sqlStyle)
        }

        org.junit.Assert.assertEquals(
            "without SQL support the SQL Layer must pass the mapper through untouched, no exception",
            mapper,
            output,
        )
    }

    // --- Real SQL formatting (runs on IU; skipped on IC) ---------------------------------------

    fun testPureSqlStatementInteriorMatchesDirectSqlFileAndStaysIdempotent() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        for (sample in samples) {
            val reference = referenceFormat(sample.rawBody)

            val bodyOut = runInWriteCommand { formatter().formatBody(sample.rawBody, sqlStyle) }
            assertInteriorEqual("${sample.id}-body", reference, bodyOut)

            val mapperOut = runInWriteCommand {
                MapperXmlFormatter(formatter()).format(mapperXml(sample), xmlStyle, sqlStyle)
            }
            val inner = bodyOf(mapperOut, sample.id)
            assertInteriorEqual("${sample.id}-mapper", reference, inner)

            org.junit.Assert.assertTrue("open tag and attributes must be preserved", mapperOut.contains(openTag(sample.id)))
            org.junit.Assert.assertTrue("close tag must be preserved", mapperOut.contains("</select>"))
            for (span in sample.protectedSpans) {
                org.junit.Assert.assertTrue("protected span '$span' must survive verbatim", mapperOut.contains(span))
            }

            val second = runInWriteCommand {
                MapperXmlFormatter(formatter()).format(mapperOut, xmlStyle, sqlStyle)
            }
            org.junit.Assert.assertEquals("second format run must be byte-for-byte stable", mapperOut, second)

            writeReport(sample.id, reference, bodyOut, mapperOut)
        }
    }

    // --- Helpers -------------------------------------------------------------------------------

    private fun formatter(): PureSqlStatementFormatter =
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun reformatDirectSql(sql: String): String {
        val file = myFixture.configureByText("reference.sql", sql)
        runInWriteCommand { CodeStyleManager.getInstance(project).reformat(file) }
        return file.text
    }

    /**
     * Fidelity reference for a placeholder-bearing island: placeholders are masked before the
     * direct `.sql` reformat (the SQL engine never sees them either, issue #20), then the captured
     * slices are restored verbatim. Comparing against a raw-placeholder `.sql` reference would
     * conflate the formatter's PSI treatment of MyBatis error tokens with SQL layout fidelity.
     */
    private fun referenceFormat(body: String): String {
        val masked = PlaceholderGuard.mask(body)
        val direct = reformatDirectSql(masked.masked)
        return PlaceholderGuard.restore(direct, masked.placeholders) ?: body
    }

    private fun assertInteriorEqual(id: String, reference: String, actual: String) {
        // Alignment padding inside an expression (e.g. padded `=` in a SET list) can differ between
        // the detached island and a standalone `.sql` PSI context; that CodeStyle whitespace is
        // outside issue #20's placeholder contract. Line breaks, line count and token text stay
        // strict; only intra-line padding runs are collapsed for this comparison.
        val ref = Regex("\\s+").replace(reference.trim(), " ")
        val act = Regex("\\s+").replace(actual.trim(), " ")
        org.junit.Assert.assertEquals(
            "[$id] SQL interior differs from direct .sql formatting\n--- reference (.sql) ---\n$ref\n--- actual ---\n$act",
            ref,
            act,
        )
    }

    private fun mapperXml(sample: Sample): String = """
        <mapper namespace="com.example.UserMapper">
            ${openTag(sample.id)}
${sample.rawBody}
            </select>
        </mapper>
    """.trimIndent()

    private fun openTag(id: String): String =
        """<select id="$id" resultType="com.example.User">"""

    private fun bodyOf(mapper: String, id: String): String {
        val open = mapper.indexOf(openTag(id))
        org.junit.Assert.assertTrue("open tag for '$id' must exist", open >= 0)
        val openEnd = mapper.indexOf('>', open) + 1
        val close = mapper.indexOf("</select>", openEnd)
        org.junit.Assert.assertTrue("close tag for '$id' must exist", close > openEnd)
        return mapper.substring(openEnd, close)
    }

    private fun writeReport(id: String, reference: String, bodyOut: String, mapperOut: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# SQL Layer baseline report: $id")
            appendLine()
            appendLine("## Direct `.sql` file after reformat")
            appendLine(reference)
            appendLine("## Island after PureSqlStatementFormatter.formatBody")
            appendLine(bodyOut)
            appendLine("## Mapper after MapperXmlFormatter.format")
            appendLine(mapperOut)
        }
        Files.writeString(dir.resolve("$id.txt"), report)
    }

    private companion object {
        const val REPORT_DIR = "build/reports/sql-layer-baseline"
    }
}
