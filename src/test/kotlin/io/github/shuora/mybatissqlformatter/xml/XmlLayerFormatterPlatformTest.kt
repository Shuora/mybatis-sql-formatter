package io.github.shuora.mybatissqlformatter.xml

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CodeStyleManager
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Platform seam for issue #13: the XML Layer wired to the real [PlatformXmlFragmentHost] and the
 * headless project's live `Code Style | XML` settings. Assertions read formatted text only
 * (ADR-0004 §3); PSI block structure, temporary document paths and backfill internals are out of
 * scope.
 *
 * Coverage:
 *  - each checked-in XML golden case matches its `expected.xml` (reference output produced once by
 *    the real platform XML formatter, never hand-written);
 *  - a second XML Layer pass leaves the output unchanged (idempotence through the real host);
 *  - SQL Island text inside a statement element reaches the output byte-for-byte: the XML Layer
 *    must not flatten, re-indent or rewrite SQL token text (SQL casing / comma placement belong
 *    to the SQL Layer, issue #14);
 *  - the whole seam output matches an independent whole-Mapper `CodeStyleManager.reformat`
 *    reference, the same comparison spike #5 ran at fragment level.
 */
class XmlLayerFormatterPlatformTest : MybatisPlatformTestBase() {

    fun testRealHostOutputMatchesEachCheckedInXmlGoldenExpectedFile() {
        for (case in XML_GOLDEN_CASES) {
            val (input, expected) = load(case)
            val actual = formatReal(input)
            assertEquals("golden case '$case' output", expected, actual)
        }
    }

    fun testXmlLayerIsIdempotentAgainstRealPlatformHost() {
        val (input, _) = load("xml-nested-dynamic-tags")

        val first = formatReal(input)
        val second = formatReal(first)

        assertEquals("second XML Layer pass must not move content", first, second)
    }

    fun testSqlIslandTokenTextReachesOutputWithoutFlattening() {
        val input = """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.mapper.IslandMapper">
                <select id="selectById" resultType="User">
                    SELECT id, name, email
                    FROM users
                    WHERE id = #{id}
                      AND status = 'ACTIVE'
                </select>
            </mapper>
        """.trimIndent()

        val actual = formatReal(input)

        // The XML Layer must not rewrite SQL token text or flatten the island onto one line.
        // Island line leading whitespace follows the XML formatter's text-body indentation
        // (ADR-0009 §3); what must stay verbatim is each SQL line's non-whitespace content,
        // the placeholder and the SQL string literal.
        val before = islandLines(input)
        val after = islandLines(actual)
        assertEquals("SQL island line count must be preserved", before.size, after.size)
        before.forEachIndexed { index, line ->
            assertEquals("SQL island line $index token text", line.trim(), after[index].trim())
        }
        assertTrue("placeholder #{id} must be verbatim", actual.contains("#{id}"))
        assertTrue("SQL string literal 'ACTIVE' must be verbatim", actual.contains("'ACTIVE'"))
    }

    private fun islandLines(text: String): List<String> {
        val open = Regex("<select\\b[^>]*>").find(text) ?: return emptyList()
        val close = text.indexOf("</select>", open.range.last)
        if (close < 0) return emptyList()
        return text.substring(open.range.last + 1, close).lines().filter { it.isNotBlank() }
    }

    fun testWholeSeamOutputMatchesIndependentWholeMapperPlatformReformat() {
        val (input, _) = load("xml-resultmap-cache")

        val referenceFile = myFixture.configureByText("ReferenceMapper.xml", input) as PsiFile
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(referenceFile)
        }
        val reference = referenceFile.text

        val actual = formatReal(input)
        assertEquals("XML Layer output must match the independent platform reformat reference", reference, actual)
    }

    private fun formatReal(text: String): String =
        WriteCommandAction.runWriteCommandAction(project, Computable {
            // Pre-#53 fidelity contract: XML Layer output must match the independent platform
            // reformat of the source byte-for-byte; issue #53 masking is layout-neutral on tag,
            // attribute and blank-line layout only, and is covered by SqlTextMaskLayoutNeutralityPlatformTest.
            MapperXmlFormatter(xmlHost = PlatformXmlFragmentHost(project), maskSqlText = false)
                .format(text, XmlCodeStyle(), SqlCodeStyle())
        })

    private fun load(case: String): Pair<String, String> {
        val dir = TestDataPaths.resolve("golden/$case")
        val input = Files.readString(dir.resolve("input.xml"), StandardCharsets.UTF_8)
        val expected = Files.readString(dir.resolve("expected.xml"), StandardCharsets.UTF_8)
        return input to expected
    }

    private companion object {
        val XML_GOLDEN_CASES = listOf(
            "xml-resultmap-cache",
            "xml-blank-lines",
            "xml-attributes-wrap",
            "xml-comment-placement",
            "xml-nested-dynamic-tags",
            "xml-sql-island-preserved",
        )
    }
}
