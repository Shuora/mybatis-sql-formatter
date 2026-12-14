package io.github.shuora.mybatissqlformatter.xml

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Issue #53 layout-neutrality gate over the whole golden corpus (spec #49 §7: "遮罩必须布局中性";
 * Testing Decisions: "布局中性在 XML host seam 上用结构签名对比（标签序列 + 属性换行 + 标签间空行），
 * 不比较 SQL 文本").
 *
 * For every golden directory the XML Layer runs twice on the same input: once with SQL-island masking
 * disabled and once enabled. The two outputs are projected through [SqlTextMasker.signature], which
 * keeps tag sequence, attribute line breaks, boundary gaps and inter-tag blank lines verbatim and
 * canonicalizes only island interiors. The signatures must be byte-for-byte equal: a difference
 * would mean masking moved a tag, wrapped an attribute differently, or dropped/added an inter-tag
 * blank line — silent layout drift that the plain SQL-text comparison would miss.
 *
 * The test also proves no sentinel leaks into the formatted output and that the protected inventory
 * (placeholders, literals, attribute values, tag names, CDATA, comments, entities) is conserved
 * between the input and the masked-layer result. The Regions subtree path is exercised by the issue
 * #50 selection tests; this gate covers WholeFile only, as spec #49 §7 requires.
 */
class SqlTextMaskLayoutNeutralityPlatformTest : MybatisPlatformTestBase() {

    @Test
    fun testMaskAndUnmaskProduceEqualLayoutSignatureAcrossGoldenCorpus() {
        // Every golden directory, including the platform-only cases: the signature comparison only
        // needs the injected XML host and never runs the SQL island engine, so the platform-only
        // exclusion used by the pure-JUnit GoldenFormatTest does not apply here.
        val goldenRoot = TestDataPaths.resolve("golden")
        val inputs = Files.list(goldenRoot).use { stream ->
            stream.filter { Files.isDirectory(it) }
                .map { it.resolve("input.xml") }
                .filter { Files.exists(it) }
                .toList()
                .sortedBy { it.parent.fileName.toString() }
        }
        assertTrue("no golden inputs discovered under $goldenRoot", inputs.isNotEmpty())
        val caseNames = inputs.map { it.parent.fileName.toString() }
        assertTrue(
            "the nested dynamic-label regression case must be covered by the layout-neutrality gate",
            caseNames.contains("dynamic-nested-if-where-foreach"),
        )

        val mismatches = mutableListOf<String>()
        inputs.forEach { inputFile ->
            val caseName = inputFile.parent.fileName.toString()
            val input = Files.readString(inputFile)
            myFixture.configureByText("$caseName.xml", input)
            val project = myFixture.project

            val unmasked = XmlLayerFormatter(PlatformXmlFragmentHost(project), maskSqlText = false)
                .format(input, FormattingScope.WholeFile)
            val masked = XmlLayerFormatter(PlatformXmlFragmentHost(project), maskSqlText = true)
                .format(input, FormattingScope.WholeFile)

            if (MapperXmlDetector.isMapperXml(input)) {
                val signatureUnmasked = SqlTextMasker.signature(unmasked)
                val signatureMasked = SqlTextMasker.signature(masked)
                when {
                    signatureUnmasked == null || signatureMasked == null -> mismatches +=
                        "$caseName: layout signature projection failed " +
                            "(unmaskedProjected=${signatureUnmasked != null}, maskedProjected=${signatureMasked != null})"
                    signatureUnmasked != signatureMasked -> mismatches +=
                        "$caseName: layout signature differs: ${describeDiff(signatureUnmasked, signatureMasked)}"
                }
            } else if (unmasked != masked) {
                mismatches += "$caseName: non-mapper raw output differs between masked and unmasked paths"
            }
            if (masked.contains(SENTINEL_LEAK_MARKER)) {
                mismatches += "$caseName: island sentinel leaked into the formatted output"
            }
            // Mirror GoldenFormatTest: non-mapper / deliberately malformed cases bypass the token
            // inventory conservation gate; mask neutrality for them is already covered by the
            // signature comparison above.
            if (MapperXmlDetector.isMapperXml(input)) {
                val before = TokenInventoryCollector.collect(input)
                val after = TokenInventoryCollector.collect(masked)
                if (before != after) {
                    mismatches += "$caseName: protected inventory differs: ${before.mismatches(after).joinToString("; ")}"
                }
            }

            // Issue #53 acceptance 2/5: the signature projection intentionally ignores island
            // interiors, so it cannot catch restore-equality or boundary-first-column drift. Run
            // the pure mask seam over the same input and assert (b) restored interiors are
            // byte-for-byte equal to the source, and (a) every island's leading gap and sentinel
            // first column match the source island's indentation. The dynamic-label case
            // `dynamic-nested-if-where-foreach` is covered by this loop alongside the rest.
            val mask = SqlTextMasker.mask(input)
            if (mask != null) {
                val restored = SqlTextMasker.restore(mask.masked, mask.islands)
                if (restored != input) {
                    mismatches += "$caseName: mask/restore did not round-trip the input byte-for-byte"
                }
                mask.islands.forEachIndexed { index, interior ->
                    val sourceAt = input.indexOf(interior)
                    if (sourceAt < 0) {
                        mismatches += "$caseName: island $index interior not found in source"
                        return@forEachIndexed
                    }
                    val sentinel = "_MsfSql" + index.toString().padStart(SENTINEL_SLOT_WIDTH, '0') + "_"
                    val sentAt = mask.masked.indexOf(sentinel)
                    if (sentAt < 0) {
                        mismatches += "$caseName: island $index sentinel missing in masked body"
                        return@forEachIndexed
                    }
                    val sourceLeading = leadingRunBefore(input, sourceAt)
                    val maskedLeading = leadingRunBefore(mask.masked, sentAt)
                    if (mask.boundaries.getOrNull(index)?.leading != sourceLeading) {
                        mismatches += "$caseName: island $index captured leading boundary differs from source"
                    }
                    if (maskedLeading != sourceLeading) {
                        mismatches += "$caseName: island $index leading gap changed"
                    }
                    if (indentBefore(input, sourceAt) != indentBefore(mask.masked, sentAt)) {
                        mismatches += "$caseName: island $index first column changed"
                    }
                }
            }
        }

        assertTrue(
            "layout-neutrality mismatches:\n${mismatches.joinToString("\n")}",
            mismatches.isEmpty(),
        )
    }

    private companion object {
        /** Prefix of an unreplaced [SqlTextMasker] island sentinel; must not appear in output. */
        const val SENTINEL_LEAK_MARKER = "_MsfSql"
        private const val SENTINEL_SLOT_WIDTH = 4

        /** Leading whitespace between the previous line break and [offset] (the first column). */
        private fun indentBefore(text: String, offset: Int): String {
            val lineStart = text.lastIndexOf('\n', offset - 1).let { if (it < 0) 0 else it + 1 }
            return text.substring(lineStart, offset).takeWhile { it.isWhitespace() }
        }

        /** Immediate whitespace run directly before [offset], including inline gaps after a tag. */
        private fun leadingRunBefore(text: String, offset: Int): String {
            var end = offset
            while (end > 0 && text[end - 1].isWhitespace()) end--
            return text.substring(end, offset)
        }

        fun describeDiff(a: String, b: String): String {
            val n = minOf(a.length, b.length)
            var i = 0
            while (i < n && a[i] == b[i]) i++
            fun window(s: String, at: Int) =
                s.substring(maxOf(0, at - 25), minOf(s.length, at + 45))
                    .replace("\n", "\\n").replace("\r", "\\r")
            return "len=${a.length}/${b.length} at=$i unmasked=[${window(a, i)}] masked=[${window(b, i)}]"
        }
    }
}