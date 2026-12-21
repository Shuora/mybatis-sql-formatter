package io.github.shuora.mybatissqlformatter.dynamic

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.sql.PlatformStatementLayout
import io.github.shuora.mybatissqlformatter.sql.PlatformStatementLayout.WeldResult
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.AttributeConservation
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Ticket #68 fixture: the real `selectOrdQueryDaoExt` statement formatted end-to-end through the
 * production chain. The expected XML is generated at runtime from the XML-only Layer plus the
 * platform SQL formatter's direct output welded back through [PlatformStatementLayout]; no expected
 * XML is hand-written. The fixture must be a complete mapper document, stay token/attribute
 * conserved, take the whole-statement main path and be byte-stable over repeated passes.
 */
class SelectOrdQueryDaoExtFixturePlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testFixtureMatchesRuntimePlatformWeldingAndIsIdempotent() {
        val input = Files.readString(
            TestDataPaths.resolve("fixtures/select-ord-query-dao-ext/input.xml"),
            StandardCharsets.UTF_8,
        )
        val outcomeList = mutableListOf<PureSqlStatementFormatter.StatementLayoutOutcome>()
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project), statementOutcomeSink = { outcomeList += it })
        val formatter = MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project), convergeToFixedPoint = true)

        val actual = runInWriteCommand { formatter.format(input, xmlStyle, sqlStyle) }
        assertConserved("selectOrdQueryDaoExt fixture", collect(input), collect(actual))
        AttributeConservation.assertConserved("selectOrdQueryDaoExt fixture", input, actual)

        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) {
            val xmlOnly = runInWriteCommand {
                MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project)).format(input, xmlStyle, sqlStyle)
            }
            assertEquals("without SQL support the fixture equals XML-only composition", xmlOnly, actual)
            return
        }

        assertTrue("the fixture must take the whole-statement platform path on every pass", outcomeList.isNotEmpty())
        assertTrue(
            "the fixture must take the whole-statement platform path, not fall back: $outcomeList",
            outcomeList.all { it.path == PureSqlStatementFormatter.StatementLayoutPath.PLATFORM_WHOLE_STATEMENT },
        )

        val expected = runInWriteCommand { runtimeExpected(input) }
        assertEquals("fixture output equals runtime platform welding (byte-for-byte)", expected, actual)

        val second = runInWriteCommand { formatter.format(actual, xmlStyle, sqlStyle) }
        val third = runInWriteCommand { formatter.format(second, xmlStyle, sqlStyle) }
        assertEquals("second format pass must be byte-for-byte stable", actual, second)
        assertEquals("third format pass must be byte-for-byte stable", second, third)

        assertTrue("fixture output is a complete mapper XML", actual.startsWith("<?xml") && actual.trimEnd().endsWith("</mapper>"))
        assertTrue("fixture statement keeps its original id", actual.contains("id=\"selectOrdQueryDaoExt\""))
        for (tag in listOf("<where", "<if ", "<trim ", "<foreach ", "<bind ", "<include ")) {
            assertTrue("fixture output keeps dynamic tag $tag", actual.contains(tag))
        }
    }

    /**
     * XML-only Layer lays out the document (the statement SQL is a multi-line island, so the masker
     * keeps those bytes unchanged), then the same statement SQL is formatted directly by the
     * platform and welded back with the platform columns. Fails loudly if the weld rejects.
     */
    private fun runtimeExpected(input: String): String {
        val xmlOnly = MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project))
        var candidate = input
        var iterations = 0
        while (iterations < 5) {
            val next = oneDirectChainPass(xmlOnly, candidate)
            if (next == candidate) return candidate
            candidate = next
            iterations++
        }
        throw AssertionError("runtime platform welding did not converge after $iterations passes")
    }

    /** One XML Layer pass followed by one direct platform SQL format and tag weld. */
    private fun oneDirectChainPass(xmlOnly: MapperXmlFormatter, text: String): String {
        val xmlLayer = xmlOnly.format(text, xmlStyle, sqlStyle)
        val open = Regex("""<select\b[^>]*id\s*=\s*"selectOrdQueryDaoExt"[^>]*>""").find(xmlLayer)
        assertNotNull("fixture statement open tag missing after XML Layer", open)
        val openMatch = open!!
        val closeStart = xmlLayer.indexOf("</select>", openMatch.range.last + 1)
        assertTrue("fixture statement close tag missing", closeStart >= 0)
        val bodyStart = openMatch.range.last + 1
        val body = xmlLayer.substring(bodyStart, closeStart)

        val model = PlatformStatementLayout.build(body)
        assertNotNull("fixture statement body must be supported by PlatformStatementLayout", model)
        val platformResult = TempSqlDocumentFormatter.format(project, model!!.engineText)
        assertTrue(
            "fixture statement SQL must be formattable by the platform, got $platformResult",
            platformResult is TempSqlDocumentFormatter.Result.Available,
        )
        val formatted = (platformResult as TempSqlDocumentFormatter.Result.Available).formattedText

        val lineStart = xmlLayer.lastIndexOf('\n', openMatch.range.first - 1) + 1
        val parentIndent = xmlLayer.substring(lineStart, openMatch.range.first).takeWhile { it == ' ' || it == '\t' }
        val baseIndent = parentIndent + xmlStyle.indentUnit()
        val welded = when (val result = PlatformStatementLayout.weld(model, formatted, xmlStyle.tabSize, baseIndent)) {
            is WeldResult.Adopted -> result.body
            else -> throw AssertionError("fixture runtime welding did not adopt: $result")
        }
        return xmlLayer.substring(0, bodyStart) + "\n" + welded + "\n" + parentIndent + xmlLayer.substring(closeStart)
    }

    private fun <T> runInWriteCommand(block: () -> T): T =
        WriteCommandAction.runWriteCommandAction(project, Computable(block))
}