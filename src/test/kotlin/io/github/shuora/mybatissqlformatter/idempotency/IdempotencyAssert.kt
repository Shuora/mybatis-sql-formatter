package io.github.shuora.mybatissqlformatter.idempotency

import io.github.shuora.mybatissqlformatter.golden.UnifiedDiff
import org.junit.Assert

/**
 * Shared second-pass stability assertion for issue #28. The contract is character-by-character
 * equality of the first-pass and second-pass outputs (`format(format(input)) == format(input)`);
 * on mismatch the message reports the first differing offset, its 1-based line/column, both lengths
 * and a line-based unified diff so the unstable point is visible at a glance.
 *
 * The comparison itself is plain string equality — the diff is a diagnostic aid only, same口径 as
 * `golden/GoldenAssert` (ADR-0004: tests observe external behavior, never PSI or backfill internals).
 */
object IdempotencyAssert {

    fun assertSecondPassStable(caseName: String, first: String, second: String) {
        if (first == second) return

        val offset = firstMismatch(first, second)
        val (line, column) = lineColumn(first, offset)
        val detail = buildString {
            appendLine("Idempotency case '$caseName' is not stable on the second format pass:")
            appendLine("  first pass  : ${first.length} chars")
            appendLine("  second pass : ${second.length} chars")
            appendLine("  first mismatch offset: $offset (1-based line $line, column $column)")
            appendLine("unified diff (first pass → second pass):")
            append(UnifiedDiff.diff(first, second))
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

    /** 1-based line and column of [offset] inside [text]; column counts characters after the last line break. */
    private fun lineColumn(text: String, offset: Int): Pair<Int, Int> {
        if (offset < 0) return 1 to 1
        val clamped = minOf(offset, text.length)
        var line = 1
        var lastBreak = -1
        for (i in 0 until clamped) {
            if (text[i] == '\n') {
                line++
                lastBreak = i
            }
        }
        return line to clamped - lastBreak
    }
}
