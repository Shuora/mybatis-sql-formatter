package io.github.shuora.mybatissqlformatter.golden

import org.junit.Assert

/**
 * Golden failure assertion: string equality is checked character by character; on mismatch the
 * message reports the first differing character offset, both lengths, and a unified diff.
 */
object GoldenAssert {
    fun assertEqualsGolden(case: GoldenCase, actual: String) {
        if (case.expected == actual) return

        val offset = firstMismatch(case.expected, actual)
        val detail = buildString {
            append("Golden case '${case.name}' output does not match the expected file.\n")
            append("expected: ${case.expected.length} chars; actual: ${actual.length} chars; ")
            append("first mismatch offset: ")
            append(if (offset < 0) "none" else offset)
            append('\n')
            append(UnifiedDiff.diff(case.expected, actual))
        }
        Assert.fail(detail)
    }

    private fun firstMismatch(expected: String, actual: String): Int {
        val common = minOf(expected.length, actual.length)
        for (position in 0 until common) {
            if (expected[position] != actual[position]) return position
        }
        return if (expected.length == actual.length) -1 else common
    }
}
