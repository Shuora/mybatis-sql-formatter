package io.github.shuora.mybatissqlformatter.golden

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.MapperDocument
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Golden harness for the pure formatter seam. One test per discovered case under
 * `src/test/testData/golden/<case>/`; expected output comes from the checked-in `expected.xml`,
 * never from recomputing the formatter result.
 *
 * Issue #13 wiring: the platform XML formatter is replaced by a scripted [XmlFragmentHost] that
 * returns the expected reference fragment (the checked-in expected document's body between the
 * root open and close tags). The pure XML Layer composition — prolog preservation, token-anchored
 * backfill, reassembly — is what this host exercises; formatter fidelity against the real
 * `Code Style | XML` formatter lives in [io.github.shuora.mybatissqlformatter.xml.XmlLayerFormatterPlatformTest].
 *
 * Idempotence is asserted here for every case: formatting the XML Layer output a second time
 * leaves it unchanged.
 */
@RunWith(Parameterized::class)
class GoldenFormatTest(
    @Suppress("unused") private val caseName: String,
    private val case: GoldenCase,
) {

    @Test
    fun `formatter output matches the expected golden file character by character`() {
        val host = XmlFragmentHost { _ ->
            MapperDocument.parse(case.expected)?.body ?: case.expected
        }
        val formatter = MapperXmlFormatter(xmlHost = host)

        val actual = formatter.format(case.input, XmlCodeStyle(), SqlCodeStyle())
        GoldenAssert.assertEqualsGolden(case, actual)
        PlaceholderConservation.assertConserved(case.name, case.input, actual)

        val second = formatter.format(actual, XmlCodeStyle(), SqlCodeStyle())
        assertEquals("XML Layer output must be idempotent on a second pass", actual, second)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun goldenCases(): List<Array<Any>> {
            val root = TestDataPaths.resolve("golden")
            return GoldenCase.discover(root).map { arrayOf<Any>(it.name, it) }
        }
    }
}
