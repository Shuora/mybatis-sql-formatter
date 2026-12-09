package io.github.shuora.mybatissqlformatter.idempotency

import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.MapperDocument
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Pure-JUnit second-pass lock for issue #28 on the IDE-free formatter seam.
 *
 * Every discovered case that is not marked [IdempotencyCase.platformOnly] is formatted twice through
 * the same seam collaborators, and the second output must equal the first byte-for-byte (failure
 * message carries the first mismatch and a unified diff via [IdempotencyAssert]).
 *
 * Platform-chain-only goldens (the `platform-only.flag` convention, ADR-0016) are skipped here, not
 * failed: their `expected.xml` was produced by the real SQL + XML platform chain, which this seam
 * cannot inject. They are exercised by [IdempotencyPlatformTest] on the headless platform.
 *
 * Collaborator fakes mirror the existing pure-JUnit composition tests:
 *  * golden cases: the scripted host returns the checked-in expected reference fragment, the same
 *    contract as `golden/GoldenFormatTest`;
 *  * fixtures and synthetic cases: a recording engine canonicalizes island whitespace to single
 *    spaces and a recording host passes the fragment through (same fakes as `WholeFileCombinationTest`).
 *    Both fakes are idempotent by construction, so the lock targets the formatter's own orchestration
 *    and XML-layer reassembly, not fake drift.
 */
@RunWith(Parameterized::class)
class IdempotencyPureSeamTest(
    @Suppress("unused") private val caseName: String,
    private val case: IdempotencyCase,
) {

    @Test
    fun `formatting the first-pass output a second time leaves it byte-for-byte unchanged`() {
        val formatter = formatterFor(case)
        val first = formatter.format(case.input, XmlCodeStyle(), SqlCodeStyle())
        val second = formatter.format(first, XmlCodeStyle(), SqlCodeStyle())
        IdempotencyAssert.assertSecondPassStable(case.name, first, second)
    }

    private fun formatterFor(case: IdempotencyCase): MapperXmlFormatter {
        if (case.source == IdempotencySource.GOLDEN) {
            val expected = case.expected
            if (expected != null) {
                val host = XmlFragmentHost { _ -> MapperDocument.parse(expected)?.body ?: expected }
                return MapperXmlFormatter(xmlHost = host)
            }
        }
        val engine = SqlIslandEngine { sql ->
            SqlIslandOutcome.Available(canonicalize(sql), "Generic")
        }
        val sqlFormatter = PureSqlStatementFormatter(engine)
        val host = XmlFragmentHost { fragment -> fragment }
        return MapperXmlFormatter(sqlFormatter, host)
    }

    private fun canonicalize(sql: String): String =
        Regex("\\s+").replace(sql.trim(), " ")

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> {
            val pure = IdempotencyCases.pureSeamCases(
                TestDataPaths.resolve("golden"),
                TestDataPaths.resolve("fixtures"),
            )
            return pure.map { arrayOf<Any>(it.name, it) }
        }
    }
}
