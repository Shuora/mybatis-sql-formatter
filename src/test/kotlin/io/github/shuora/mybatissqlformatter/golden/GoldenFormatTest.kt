package io.github.shuora.mybatissqlformatter.golden

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Golden harness for the pure formatter seam. One test per discovered case under
 * `src/test/testData/golden/<case>/`; expected output comes from the checked-in `expected.xml`,
 * never from recomputing the formatter result.
 */
@RunWith(Parameterized::class)
class GoldenFormatTest(
    @Suppress("unused") private val caseName: String,
    private val case: GoldenCase,
) {

    @Test
    fun `formatter output matches the expected golden file character by character`() {
        val actual = MapperXmlFormatter().format(case.input, XmlCodeStyle(), SqlCodeStyle())
        GoldenAssert.assertEqualsGolden(case, actual)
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
