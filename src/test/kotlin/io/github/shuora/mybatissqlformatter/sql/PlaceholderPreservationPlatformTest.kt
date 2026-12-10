package io.github.shuora.mybatissqlformatter.sql

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Platform integration coverage for issue #20 ("`#{}` / `${}` 原样保留"), extending
 * [MybatisPlatformTestBase] like every other platform test (notes/14-sql-layer.md §test seam).
 *
 *  * On IU (Database Tools present), each placeholder-bearing island is formatted through the
 *    production detached `.sql` adapter; the ordered placeholder inventory — raw bytes, marker,
 *    internal spaces and `jdbcType` / `javaType` / `mode` parameters — must survive verbatim, and a
 *    second pass must be byte-for-byte stable.
 *  * On IC (no SQL support), the production adapter degrades to `Unavailable` and the whole mapper
 *    comes back byte-for-byte unchanged, placeholders included.
 *  * The `<foreach>` statement is a supported dynamic statement after ticket #17: its carved
 *    islands go through the shared reform pipeline, placeholders are masked to sentinels before
 *    the engine, the tag source stays verbatim, and the placeholder slice is restored on the
 *    formatter side.
 *
 * Methods follow the JUnit3 `test*` naming used by the platform TestCase base; do not switch to
 * `@Test` backtick names, which the JUnit38 runner does not discover.
 */
class PlaceholderPreservationPlatformTest : MybatisPlatformTestBase() {

    private data class Sample(
        val id: String,
        val rawBody: String,
        val protectedSpans: List<String>,
    )

    private val samples = listOf(
        Sample(
            "hash-internal-space-and-params",
            "select #{ user.name }, email from users where id = #{id,jdbcType=BIGINT,mode=IN} and status = 'ACTIVE'",
            listOf("#{ user.name }", "#{id,jdbcType=BIGINT,mode=IN}"),
        ),
        Sample(
            "dollar-and-parameter-placeholders",
            "select ${'$'}{tableName} from ${'$'}{schemaName} where name = #{name,javaType=String,mode=OUT} and deleted = false",
            listOf("${'$'}{tableName}", "${'$'}{schemaName}", "#{name,javaType=String,mode=OUT}"),
        ),
    )

    private val sqlStyle = SqlCodeStyle()
    private val xmlStyle = XmlCodeStyle()

    fun testPlaceholderBytesConservedOnRealSqlFormatterAndIdempotent() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        for (sample in samples) {
            val bodyOut = runInWriteCommand { formatter().formatBody(sample.rawBody, sqlStyle) }
            PlaceholderConservation.assertConserved("${sample.id}-body", sample.rawBody, bodyOut)

            val mapperOut = runInWriteCommand {
                MapperXmlFormatter(formatter()).format(mapperXml(sample), xmlStyle, sqlStyle)
            }
            PlaceholderConservation.assertConserved("${sample.id}-mapper", mapperXml(sample), mapperOut)

            for (span in sample.protectedSpans) {
                assertTrue("protected placeholder '$span' must survive verbatim", mapperOut.contains(span))
            }

            val second = runInWriteCommand {
                MapperXmlFormatter(formatter()).format(mapperOut, xmlStyle, sqlStyle)
            }
            assertEquals("second format run must be byte-for-byte stable", mapperOut, second)

            writeReport(sample.id, sample.rawBody, bodyOut, mapperOut)
        }
    }

    fun testForeachPlaceholderSurvivesIslandPathAndTagVerbatim() {
        // #17 moved `<foreach>` off the whole-body deferred skip: the carved islands go through the
        // production detached `.sql` adapter with placeholders masked to opaque sentinels. The
        // dynamic assembler copies the tag source verbatim, and the placeholder slice is restored
        // before the mapper is handed back; a second pass stays byte-for-byte stable.
        val mapper = """
            <mapper namespace="com.example.OrderMapper">
                <select id="selectIn" resultType="map">
                    select id from users where id in
                    <foreach collection="ids" item="item" open="(" close=")" separator=", ">#{item.id}</foreach>
                </select>
            </mapper>
        """.trimIndent()

        val output = runInWriteCommand {
            MapperXmlFormatter(formatter()).format(mapper, xmlStyle, sqlStyle)
        }

        assertTrue(
            "foreach open tag and every attribute survive byte-for-byte",
            output.contains("""<foreach collection="ids" item="item" open="(" close=")" separator=", ">"""),
        )
        assertTrue(output.contains("</foreach>"))
        assertTrue("placeholder slice survives verbatim", output.contains("#{item.id}"))
        PlaceholderConservation.assertConserved("foreach island-path mapper", mapper, output)

        val second = runInWriteCommand {
            MapperXmlFormatter(formatter()).format(output, xmlStyle, sqlStyle)
        }
        assertEquals("second format run must be byte-for-byte stable", output, second)
    }

    fun testMissingSqlSupportKeepsMapperAndPlaceholders() {
        if (TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val mapper = mapperXml(samples[0])
        val output = runInWriteCommand {
            MapperXmlFormatter(formatter()).format(mapper, xmlStyle, sqlStyle)
        }

        assertEquals("without SQL support the mapper must pass through unchanged", mapper, output)
        PlaceholderConservation.assertConserved("IC degraded mapper", mapper, output)
    }

    // --- Helpers -------------------------------------------------------------------------------

    private fun formatter(): PureSqlStatementFormatter =
        PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun mapperXml(sample: Sample): String = """
        <mapper namespace="com.example.UserMapper">
            ${openTag(sample.id)}
${sample.rawBody}
            </select>
        </mapper>
    """.trimIndent()

    private fun openTag(id: String): String =
        """<select id="$id" resultType="com.example.User">"""

    private fun writeReport(id: String, rawBody: String, bodyOut: String, mapperOut: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# Placeholder preservation report: $id")
            appendLine()
            appendLine("## Raw island")
            appendLine(rawBody)
            appendLine("## Island after PureSqlStatementFormatter.formatBody")
            appendLine(bodyOut)
            appendLine("## Mapper after MapperXmlFormatter.format")
            appendLine(mapperOut)
        }
        Files.writeString(dir.resolve("$id.txt"), report)
    }

    private companion object {
        const val REPORT_DIR = "build/reports/placeholder-preservation"
    }
}
