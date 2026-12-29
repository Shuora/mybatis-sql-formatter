package io.github.shuora.mybatissqlformatter.dynamic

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
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform coverage for issue #17 (dynamic statement islands, ADR-0016), issue #18 (set / trim
 * containers), issue #19 (choose / when / otherwise branches), issue #21 (`<include>` as an opaque
 * reference), issue #23 (CDATA as an opaque part) and issue #24 (`<selectKey>` nested statement),
 * extending [MybatisPlatformTestBase] like every other platform test (notes/14 §test seam).
 *
 * Split by platform, matching the SQL Layer baseline:
 *  * **IU (Database Tools present).** Each checked-in golden case is formatted through the
 *    production SQL adapter and production XML fragment host in one `MapperXmlFormatter.format`
 *    call. The checked-in `expected.xml` is the output of that real chain (regeneration procedure
 *    is recorded in `notes/17-dynamic-core.md`; it is never hand-written). Under the #45
 *    structural-island rule, every nonblank text node inside a statement or `<sql>` element is a
 *    SQL island, and each child element boundary is an island boundary. Open/close tag bytes and
 *    attributes survive byte-for-byte. `<include>` and its `<property>` children and a CDATA section
 *    stay verbatim opaque units (the referenced `<sql>` fragment is never inlined, and CDATA
 *    interior never reaches the engine), `<selectKey>` is a nested statement element on the same
 *    structural rule, the token inventory is conserved, and three consecutive passes are
    byte-for-byte stable.
 *  * **IC (no SQL support).** SQL degrades to pass-through; the chained output equals the XML-only
 *    composition, the inventory stays conserved, and no exception escapes.
 */
class DynamicStatementPlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testDynamicGoldenMatchesRealChain_isIdempotent_inventoryConserved() {
        for (case in CASES) {
            val dir = TestDataPaths.resolve("golden/$case")
            val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)

            val output = runInWriteCommand { chainedFormatter().format(input, xmlStyle, sqlStyle) }
            assertConserved("whole file '$case'", collect(input), collect(output))
            // Issue #22: ordered attribute inventory (name, quote, inner bytes) conserved on the
            // real SQL + XML chain — OGNL expressions and `${...}` substitutions never rewrite.
            AttributeConservation.assertConserved("whole file '$case'", input, output)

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
                val third = runInWriteCommand { chainedFormatter().format(second, xmlStyle, sqlStyle) }
                assertEquals("second format pass must be byte-for-byte stable ('$case')", output, second)
                assertEquals("third format pass must be byte-for-byte stable ('$case')", second, third)

                assertBoundaryTagBytesConserved(input, output, case)
                assertDynamicOpenTagVerbatim(case, output)
                assertIncludeVerbatim(case, output)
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
        // Production parity (ADR-0025 §6.3): the golden records what the delivered entry produces,
        // and the three-pass assertions below then describe the same configuration a user runs.
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project), convergeToFixedPoint = true)
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))

    private fun statementBody(mapper: String): String {
        val match = Regex("""<(select|insert|update|delete)\b[^>]*>([\s\S]*)</\1>""").find(mapper)
        requireNotNull(match) { "statement element not found in mapper" }
        return match.groupValues[2]
    }

    private fun assertBoundaryTagBytesConserved(source: String, output: String, case: String) {
        val boundaryTag = Regex("""</?(?:if|where|foreach|set|trim|include|property|choose|when|otherwise|selectKey)\b[^>]*>|</(?:if|where|foreach|set|trim|include|property|choose|when|otherwise|selectKey)>""")
        val sourceTags = boundaryTag.findAll(source).map { it.value }.toList()
        val outputTags = boundaryTag.findAll(output).map { it.value }.toList()
        assertEquals(
            "[$case] boundary open/close tag bytes must be conserved under the #44 reversal",
            sourceTags,
            outputTags,
        )
    }

    private fun assertDynamicOpenTagVerbatim(case: String, mapper: String) {
        val openTag = DYNAMIC_OPEN_TAGS[case] ?: BRANCH_OPEN_TAGS[case] ?: return
        assertTrue(
            "[$case] boundary open tag and every attribute value must survive byte-for-byte",
            mapper.contains(openTag),
        )
    }

    private fun assertIncludeVerbatim(case: String, mapper: String) {
        val openTag = INCLUDE_OPEN_TAGS[case]
        if (openTag != null) {
            assertTrue(
                "[$case] include tag and its refid must survive byte-for-byte",
                mapper.contains(openTag),
            )
        }
        val propertyTag = INCLUDE_PROPERTY_TAGS[case]
        if (propertyTag != null) {
            assertTrue(
                "[$case] include <property> name and value must survive byte-for-byte",
                mapper.contains(propertyTag),
            )
        }
    }

    private fun writeReport(case: String, input: String, output: String) {
        val dir = Path.of(REPORT_DIR).toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# Dynamic statement golden report: $case")
            appendLine()
            appendLine("## Input")
            appendLine(input)
            appendLine("## Output after one MapperXmlFormatter.format (real SQL + XML platform chain)")
            appendLine(output)
        }
        Files.writeString(dir.resolve("$case.xml"), report, StandardCharsets.UTF_8)
    }

    private companion object {
        const val REPORT_DIR = "build/reports/dynamic-golden"

        val CASES = listOf(
            "dynamic-nested-if-where-foreach",
            "dynamic-where-leading-and",
            "dynamic-where-leading-or",
            "dynamic-foreach-separator-comma",
            "dynamic-foreach-open-close",
            "dynamic-set-trailing-comma",
            "dynamic-set-empty",
            "dynamic-trim-basic",
            "dynamic-trim-prefix-overrides",
            "dynamic-include-property",
            "dynamic-include-self-close",
            "dynamic-include-middle",
            "dynamic-include-prefix-refid",
            "dynamic-choose-when-otherwise",
            "dynamic-choose-empty-otherwise",
            "dynamic-choose-when-nested-if",
            "dynamic-choose-surrounding-islands",
            "dynamic-selectkey-before",
            "dynamic-selectkey-after",
            "dynamic-selectkey-unsupported-nested",
            "dynamic-ognl-preserved",
            "dynamic-cdata-islands-around",
            "dynamic-cdata-inside-if",
            "dynamic-cdata-only",
            "dynamic-include-derived-table",
            "dynamic-include-leading-orderby",
            "dynamic-include-multiple",
            "dynamic-where-tail-derived-table",
            "where-tail-join-grid",
        )

        val DYNAMIC_OPEN_TAGS = mapOf(
            "dynamic-nested-if-where-foreach" to
                """<foreach collection="idList" item="uid" index="pos" separator="," open="AND id IN (" close=")">""",
            "dynamic-foreach-separator-comma" to
                """<foreach collection="ids" item="id" separator=",">""",
            "dynamic-foreach-open-close" to
                """<foreach collection="names" item="name" open="(" close=")" separator=",">""",
            "dynamic-trim-basic" to
                """<trim prefix="WHERE" suffixOverrides=",">""",
            "dynamic-trim-prefix-overrides" to
                """<trim prefix="WHERE" prefixOverrides="AND |OR " suffixOverrides="AND |OR ">""",
            "dynamic-selectkey-before" to
                """<selectKey keyProperty="id" order="BEFORE" resultType="long" keyColumn="id">""",
            "dynamic-selectkey-after" to
                """<selectKey keyProperty="id" order="AFTER" resultType="java.lang.Integer" databaseId="mysql">""",
            "dynamic-ognl-preserved" to
                """<foreach collection="${'$'}{prefix}List" item="${'$'}{prefix}Item" index="idx" separator="," open="(" close=")">""",
        )

        val BRANCH_OPEN_TAGS = mapOf(
            "dynamic-choose-when-otherwise" to
                """<when test="name != null &amp;&amp; age &gt; 18">""",
        )

        val INCLUDE_OPEN_TAGS = mapOf(
            "dynamic-include-property" to """<include refid="userColumns">""",
            "dynamic-include-self-close" to """<include refid="userColumns"/>""",
            "dynamic-include-middle" to """<include refid="userColumns"/>""",
            "dynamic-include-prefix-refid" to """<include refid="${'$'}{prefix}userColumns">""",
            "dynamic-ognl-preserved" to """<include refid="${'$'}{prefix}preservedColumns">""",
        )

        val INCLUDE_PROPERTY_TAGS = mapOf(
            "dynamic-include-property" to """<property name="prefix" value="u"/>""",
            "dynamic-include-prefix-refid" to """<property name="prefix" value="${'$'}{prefix}"/>""",
            "dynamic-ognl-preserved" to """<property name="prefix" value="${'$'}{prefix}"/>""",
        )
    }
}
