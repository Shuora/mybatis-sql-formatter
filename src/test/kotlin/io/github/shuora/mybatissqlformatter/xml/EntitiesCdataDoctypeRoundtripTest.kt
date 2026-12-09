package io.github.shuora.mybatissqlformatter.xml

import com.intellij.lang.xml.XMLLanguage
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.xml.XmlFile
import io.github.shuora.mybatissqlformatter.backfill.BackfillResult
import io.github.shuora.mybatissqlformatter.backfill.TokenAnchoredBackfill
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import java.nio.file.Files
import java.nio.file.Path

/**
 * Platform seam for issue #7 (spec #1 "Boundary Rules", spike assumption 4): evidence
 * that XML entity references, CDATA sections and the DOCTYPE / internal subset survive
 * the original Mapper XML → synthetic `<root>` temp document → token-anchored backfill
 * chain without decoding, double-escaping or losing content.
 *
 * Pure backfill-layer invariants (failure-safe mismatch, protected-span order,
 * double-escape reconstruction) live in
 * `io.github.shuora.mybatissqlformatter.backfill.EntitiesCdataDoctypeBackfillTest`; this
 * class observes the PSI / platform XML formatter side that pure JUnit cannot reach.
 * Reports go to `build/reports/spike-entities-cdata-doctype/`.
 */
class EntitiesCdataDoctypeRoundtripTest : MybatisPlatformTestBase() {

    private data class Fixture(val id: String, val fragment: String)

    private companion object {
        val ENTITY_RE = Regex("&#\\d+;|&#x[0-9a-fA-F]+;|&[A-Za-z][A-Za-z0-9]*;")
        val CDATA_RE = Regex("<!\\[CDATA\\[.*?\\]\\]>", RegexOption.DOT_MATCHES_ALL)
        val PLACEHOLDER_RE = Regex("#\\{[^}]*}|\\$\\{[^}]*}")
        val ATTR_VALUE_RE = Regex("\"[^\"]*\"|'[^']*'")

        val FIXTURES: List<Fixture> = listOf(
            Fixture(
                "entities-in-text",
                """
                <select id="entityText" resultType="User">
                SELECT id FROM users WHERE a &lt; b AND c &gt; d AND e &amp; f AND g = &quot;q&quot; AND h = &apos;y&apos; AND nl = &#10; AND hex = &#x41; AND esc = &amp;lt; AND ref = &customEntity;
                </select>
                """.trimIndent(),
            ),
            Fixture(
                "entities-in-attr",
                """
                <select id="entityAttr">
                <if test="a &lt; b and c &gt; d and e &amp; f and q == &quot;x&quot; and s == &apos;y&apos; and nl = &#10; and hex = &#x41;">AND x = #{x}</if>
                </select>
                """.trimIndent(),
            ),
            Fixture(
                "cdata-mixed",
                """
                <select id="cdataMixed">
                <![CDATA[ SELECT * FROM t WHERE a < b AND c > d AND e & f AND note = ']]' ]]>
                AND #{other}
                </select>
                """.trimIndent(),
            ),
            Fixture(
                "cdata-entity-shaped",
                """
                <select id="cdataEntityShape">
                <![CDATA[ &lt; &amp; &quot; &#10; &#x41; ]]>
                </select>
                """.trimIndent(),
            ),
        )
    }

    // --- Fixtures through temp document + backfill ----------------------------

    fun testEntitiesInTextSurviveTempPsiAndBackfill() = roundTrip(FIXTURES[0], expectEntities = true)

    fun testEntitiesInAttributeValueSurviveTempPsiAndBackfill() = roundTrip(FIXTURES[1], expectAttrValues = true)

    fun testCdataSectionSurvivesWithSpecialCharsAndAdjacentPlaceholder() =
        roundTrip(FIXTURES[2], expectCdata = true, expectPlaceholders = true)

    fun testEntityShapedTextInsideCdataIsKeptLiteral() = roundTrip(FIXTURES[3], expectCdata = true)

    // --- DOCTYPE / internal subset --------------------------------------------

    fun testPrologAndInternalSubsetRemainOutsideAnchoredRegion() {
        val full = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd" [
            <!ENTITY customEntity "literal">
            ]>
            <mapper namespace="com.example.Mapper">
            <select id="s">SELECT 1 FROM t WHERE a &lt; b</select>
            </mapper>
        """.trimIndent()
        val (prolog, body) = splitProlog(full)
        val openTag = Regex("<mapper\\b[^>]*>").find(body)!!.value
        val fragment = body.removePrefix(openTag).removeSuffix("</mapper>")

        val result = WriteCommandAction.runWriteCommandAction(
            project,
            Computable { TempXmlFragmentFormatter.format(project, fragment) },
        )
        val backfill = TokenAnchoredBackfill.backfill(fragment, result.innerText)
        assertTrue("expected backfill Success, was $backfill", backfill is BackfillResult.Success)
        val reassembled = prolog + openTag + (backfill as BackfillResult.Success).text + "</mapper>"

        assertTrue(
            "prolog (DOCTYPE + internal subset) must stay byte-identical outside the anchored region",
            reassembled.startsWith(prolog),
        )
        assertEquals(
            "DOCTYPE declaration line and internal subset declaration must survive reassembly",
            prolog,
            reassembled.substring(0, prolog.length),
        )

        val check = PsiFileFactory.getInstance(project)
            .createFileFromText("reassembled.xml", XMLLanguage.INSTANCE, reassembled) as XmlFile
        assertEquals("mapper", check.rootTag?.name)
        assertTrue("reassembled document keeps the DOCTYPE", check.text.contains("<!DOCTYPE mapper"))
        assertTrue("reassembled document keeps the internal subset declaration", check.text.contains("<!ENTITY customEntity"))

        writeReport(
            "doctype-prolog-isolation",
            original = full,
            tempDocument = result.documentText,
            innerText = result.innerText,
            backfill = backfill,
            extra = listOf("PROLOG BEFORE" to prolog, "REASSEMBLED" to reassembled),
        )
    }

    fun testWholeFilePlatformReformatPreservesDoctypeIdsButMayReindentInternalSubset() {
        val fixture = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd" [
            <!ENTITY customEntity "literal">
            ]>
            <mapper namespace="com.example.Mapper">
            <select id="s">SELECT 1</select>
            </mapper>
        """.trimIndent()
        val realFile = myFixture.configureByText("Mapper.xml", fixture) as PsiFile
        val before = realFile.text
        WriteCommandAction.runWriteCommandAction(project) {
            CodeStyleManager.getInstance(project).reformat(realFile)
        }
        val after = realFile.text

        // Baseline platform behavior our pipeline avoids: the public/system identifiers
        // and the subset declaration survive, but subset indentation is a platform-owned
        // whitespace change; see docs/research/spike-entities-cdata-doctype.md §3.
        assertTrue("public identifier must survive whole-file reformat", after.contains("-//mybatis.org//DTD Mapper 3.0//EN"))
        assertTrue("system identifier must survive whole-file reformat", after.contains("http://mybatis.org/dtd/mybatis-3-mapper.dtd"))
        assertTrue("internal subset declaration must survive whole-file reformat", after.contains("<!ENTITY customEntity"))
        assertEquals(doctypeHead(before), doctypeHead(after))

        writeReport(
            "doctype-whole-file-baseline",
            original = before,
            tempDocument = "(whole real mapper reformatted by CodeStyleManager)",
            innerText = after,
            backfill = null,
            extra = listOf("DOCTYPE HEAD BEFORE" to doctypeHead(before), "DOCTYPE HEAD AFTER" to doctypeHead(after)),
        )
    }

    // --- Guard: a fragment must never carry the prolog --------------------------

    fun testFormatRejectsFragmentCarryingDoctype() {
        val fragment = """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <select id="s">SELECT 1</select>
        """.trimIndent()
        assertRejectsProlog(fragment)
    }

    fun testFormatRejectsFragmentCarryingXmlDeclaration() {
        val fragment = """
            <?xml version="1.0" encoding="UTF-8"?>
            <select id="s">SELECT 1</select>
        """.trimIndent()
        assertRejectsProlog(fragment)
    }

    // --- Helpers ---------------------------------------------------------------

    private fun roundTrip(
        fixture: Fixture,
        expectEntities: Boolean = false,
        expectAttrValues: Boolean = false,
        expectCdata: Boolean = false,
        expectPlaceholders: Boolean = false,
    ) {
        val result = WriteCommandAction.runWriteCommandAction(
            project,
            Computable { TempXmlFragmentFormatter.format(project, fixture.fragment) },
        )
        assertEquals("root", result.rootTagName)
        assertEquals("XML", result.languageId)

        val inner = result.innerText
        if (expectEntities) {
            assertEquals("entity references must reach the temp PSI text raw", entitiesOutsideCdata(fixture.fragment), entitiesOutsideCdata(inner))
        }
        if (expectAttrValues) {
            assertEquals("attribute values must reach the temp PSI text raw", attrValuesOutsideCdata(fixture.fragment), attrValuesOutsideCdata(inner))
        }
        if (expectCdata) {
            assertEquals("CDATA sections must reach the temp PSI text verbatim", cdataSections(fixture.fragment), cdataSections(inner))
        }
        if (expectPlaceholders) {
            assertEquals("placeholders must reach the temp PSI text verbatim", placeholdersOutsideCdata(fixture.fragment), placeholdersOutsideCdata(inner))
        }

        val backfill = TokenAnchoredBackfill.backfill(fixture.fragment, inner)
        assertTrue("expected backfill Success for ${fixture.id}, was $backfill", backfill is BackfillResult.Success)
        val text = (backfill as BackfillResult.Success).text

        assertEquals("backfilled entity references must equal the source", entitiesOutsideCdata(fixture.fragment), entitiesOutsideCdata(text))
        assertEquals("backfilled CDATA sections must equal the source", cdataSections(fixture.fragment), cdataSections(text))
        assertEquals("backfilled placeholders must equal the source", placeholdersOutsideCdata(fixture.fragment), placeholdersOutsideCdata(text))

        // Idempotence: backfilling the result against the same formatted text must not move content.
        val second = TokenAnchoredBackfill.backfill(text, inner)
        assertTrue(second is BackfillResult.Success)
        assertEquals(text, (second as BackfillResult.Success).text)

        // No double escaping: a bare source entity must not come back as &amp;entity;.
        for (entity in entitiesOutsideCdata(fixture.fragment)) {
            if (entity.startsWith("&amp;")) continue
            assertTrue("no double escape for '$entity'", !text.contains("&amp;$entity"))
        }

        writeReport(fixture.id, fixture.fragment, result.documentText, inner, backfill)
    }

    private fun assertRejectsProlog(fragment: String) {
        val failure = try {
            WriteCommandAction.runWriteCommandAction(project, Computable { TempXmlFragmentFormatter.format(project, fragment) })
            null
        } catch (t: Throwable) {
            t
        }
        assertTrue("expected IllegalArgumentException for a fragment carrying the prolog, got $failure", failure is IllegalArgumentException)
    }

    private fun cdataSections(text: String): List<String> =
        CDATA_RE.findAll(text).map { it.value }.toList()

    private fun entitiesOutsideCdata(text: String): List<String> =
        ENTITY_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun placeholdersOutsideCdata(text: String): List<String> =
        PLACEHOLDER_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun attrValuesOutsideCdata(text: String): List<String> =
        ATTR_VALUE_RE.findAll(CDATA_RE.replace(text) { "[CDATA]" }).map { it.value }.toList()

    private fun splitProlog(doc: String): Pair<String, String> {
        val xmlDecl = Regex("<\\?xml\\b.*?\\?>", RegexOption.DOT_MATCHES_ALL).find(doc)
        val doctype = Regex("<!DOCTYPE\\b", RegexOption.IGNORE_CASE).find(doc)
        var end = xmlDecl?.range?.last ?: -1
        if (doctype != null) {
            val subsetClose = doc.indexOf("]>", doctype.range.first)
            val doctypeEnd = if (subsetClose >= 0) subsetClose + 1 else doc.indexOf('>', doctype.range.first)
            end = maxOf(end, doctypeEnd)
        }
        if (end < 0) return "" to doc
        var after = end + 1
        if (doc.getOrNull(after) == '\r') after++
        if (doc.getOrNull(after) == '\n') after++
        return doc.substring(0, after) to doc.substring(after)
    }

    private fun doctypeHead(text: String): String {
        val start = text.indexOf("<!DOCTYPE")
        if (start < 0) return ""
        val bracket = text.indexOf('[', start)
        val close = text.indexOf('>', start)
        return if (bracket >= 0 && (close < 0 || bracket < close)) text.substring(start, bracket).trimEnd()
        else text.substring(start, close + 1)
    }

    private fun writeReport(
        id: String,
        original: String,
        tempDocument: String,
        innerText: String,
        backfill: BackfillResult?,
        extra: List<Pair<String, String>> = emptyList(),
    ) {
        val dir = Path.of("build", "reports", "spike-entities-cdata-doctype").toAbsolutePath()
        Files.createDirectories(dir)
        val report = buildString {
            appendLine("# Spike entities/CDATA/DOCTYPE report: $id")
            appendLine()
            appendLine("## Original source")
            appendLine(original)
            appendLine("## Temp synthetic document after reformat")
            appendLine(tempDocument)
            appendLine("## Temp inner region")
            appendLine(innerText)
            appendLine(
                "## Backfill: " + when (backfill) {
                    is BackfillResult.Success -> "SUCCESS"
                    is BackfillResult.Failure -> "FAILURE ${backfill.reason}"
                    null -> "n/a"
                },
            )
            appendLine(
                when (backfill) {
                    is BackfillResult.Success -> backfill.text
                    is BackfillResult.Failure -> backfill.originalText + " :: " + backfill.message
                    null -> ""
                },
            )
            for ((title, body) in extra) {
                appendLine("## $title")
                appendLine(body)
            }
        }
        Files.writeString(dir.resolve("$id.txt"), report)
    }
}
