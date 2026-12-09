package io.github.shuora.mybatissqlformatter.golden

import io.github.shuora.mybatissqlformatter.MapperXmlDetector
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertEntityLiteralsConserved
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertNoDoubleEscapeIntroduced
import io.github.shuora.mybatissqlformatter.test.EntityConservationAssert.assertWellFormed
import io.github.shuora.mybatissqlformatter.idempotency.IdempotencyAssert
import io.github.shuora.mybatissqlformatter.test.PlaceholderConservation
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.assertConserved
import io.github.shuora.mybatissqlformatter.test.TokenInventoryCollector.collect
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.MapperDocument
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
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

        // Issue #26 / #20: for recognized mappers the golden output must stay well-formed XML,
        // conserve the #16 token inventory (including the entity class), conserve the ordered
        // `#{...}` / `${...}` placeholder slices byte-for-byte, and must not introduce or collapse
        // a double escape. Non-mapper and deliberately malformed cases are excluded: the detector
        // gate leaves them byte-identical, and legality is not their contract.
        if (MapperXmlDetector.isMapperXml(case.input)) {
            assertWellFormed("golden ${case.name}", actual)
            assertConserved("golden ${case.name}", collect(case.input), collect(actual))
            assertEntityLiteralsConserved("golden ${case.name}", case.input, actual)
            assertNoDoubleEscapeIntroduced("golden ${case.name}", case.input, actual)
            PlaceholderConservation.assertConserved("golden ${case.name}", case.input, actual)
        }

        val second = formatter.format(actual, XmlCodeStyle(), SqlCodeStyle())
        IdempotencyAssert.assertSecondPassStable(case.name, actual, second)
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
