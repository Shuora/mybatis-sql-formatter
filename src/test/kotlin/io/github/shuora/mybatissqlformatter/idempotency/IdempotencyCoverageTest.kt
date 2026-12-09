package io.github.shuora.mybatissqlformatter.idempotency

import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Discovery and coverage-matrix lock for issue #28: fails early if the fixture tree loses a
 * release-gate category, if the `platform-only.flag` convention leaks a platform-chain-only case
 * into the pure-JUnit seam, or if the discovery walk silently shrinks to a handful of cases.
 *
 * This test is IDE-free: it only inspects the metadata returned by [IdempotencyCases.discover],
 * never formatting anything.
 */
class IdempotencyCoverageTest {

    private val goldenRoot = TestDataPaths.resolve("golden")
    private val fixturesDir = TestDataPaths.resolve("fixtures")
    private val cases = IdempotencyCases.discover(goldenRoot, fixturesDir)
    private val pureCases = IdempotencyCases.pureSeamCases(goldenRoot, fixturesDir)

    @Test
    fun `every release-gate category has at least one discovered case`() {
        val missing = IdempotencyCases.REQUIRED_CATEGORIES.filter { required ->
            cases.none { required in it.categories }
        }
        assertTrue(
            "missing idempotency categories: ${missing.map { it.label }}",
            missing.isEmpty(),
        )
    }

    @Test
    fun `selection case is platform-only and excluded from the pure seam`() {
        val selection = cases.filter { IdempotencyCategory.SELECTION in it.categories }
        assertEquals("exactly one selection idempotency case", 1, selection.size)
        assertTrue("selection case must be marked platform-only", selection.single().platformOnly)
        assertTrue(
            "selection case must not reach the pure-JUnit seam",
            pureCases.none { IdempotencyCategory.SELECTION in it.categories },
        )
    }

    @Test
    fun `sql fragment success and fallback paths are both covered`() {
        assertTrue(
            "missing <sql> fragment success-path case",
            cases.any { IdempotencyCategory.SQL_FRAGMENT_SUCCESS in it.categories },
        )
        assertTrue(
            "missing <sql> fragment fallback-path case",
            cases.any { IdempotencyCategory.SQL_FRAGMENT_FALLBACK in it.categories },
        )
    }

    @Test
    fun `pure seam excludes every platform-only golden`() {
        val leaked = pureCases.filter { it.platformOnly }
        assertTrue(
            "platform-only cases leaked into the pure seam: ${leaked.map { it.name }}",
            leaked.isEmpty(),
        )
    }

    @Test
    fun `discovery covers the checked-in golden tree, the fixtures and both synthetic cases`() {
        val goldenCount = cases.count { it.source == IdempotencySource.GOLDEN }
        val fixtureCount = cases.count { it.source == IdempotencySource.FIXTURE }
        val syntheticCount = cases.count { it.source == IdempotencySource.SYNTHETIC }
        assertTrue("expected the full checked-in golden tree, got $goldenCount golden cases", goldenCount >= 30)
        assertEquals(3, fixtureCount)
        assertEquals(2, syntheticCount)
    }
}
