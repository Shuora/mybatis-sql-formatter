package io.github.shuora.mybatissqlformatter.golden

/**
 * Line-based unified diff used in golden failure messages. Lines are split on `\n`; carriage
 * returns are kept inside the line so a CRLF/LF mismatch stays visible in the reported output.
 *
 * The diff is a diagnostic aid only: the assertion itself is character-by-character string
 * equality, not a diff-based comparison.
 */
object UnifiedDiff {
    private const val CONTEXT_LINES = 3
    private const val LCS_CAP = 16_000_000L

    private sealed interface Op {
        data class Eq(val line: String) : Op
        data class Del(val line: String) : Op
        data class Add(val line: String) : Op
    }

    fun diff(expected: String, actual: String): String {
        val a = expected.split("\n")
        val b = actual.split("\n")
        val ops = ops(a, b)

        val out = StringBuilder()
        out.appendLine("--- expected")
        out.appendLine("+++ actual")

        var index = 0
        while (index < ops.size) {
            if (ops[index] is Op.Eq) {
                index++
                continue
            }
            val hunkStart = maxOf(0, index - CONTEXT_LINES)
            var hunkEnd = index
            while (hunkEnd < ops.size && ops[hunkEnd] !is Op.Eq) hunkEnd++
            hunkEnd = minOf(ops.size, hunkEnd + CONTEXT_LINES)

            var aLine = 1
            var bLine = 1
            for (op in ops.subList(0, hunkStart)) {
                when (op) {
                    is Op.Eq -> { aLine++; bLine++ }
                    is Op.Del -> aLine++
                    is Op.Add -> bLine++
                }
            }
            var aCount = 0
            var bCount = 0
            for (op in ops.subList(hunkStart, hunkEnd)) {
                when (op) {
                    is Op.Eq -> { aCount++; bCount++ }
                    is Op.Del -> aCount++
                    is Op.Add -> bCount++
                }
            }

            out.appendLine("@@ -$aLine,$aCount +$bLine,$bCount @@")
            for (op in ops.subList(hunkStart, hunkEnd)) {
                when (op) {
                    is Op.Eq -> out.append(' ').appendLine(op.line)
                    is Op.Del -> out.append('-').appendLine(op.line)
                    is Op.Add -> out.append('+').appendLine(op.line)
                }
            }
            index = hunkEnd
        }
        return out.toString()
    }

    private fun ops(a: List<String>, b: List<String>): List<Op> {
        val matchA = BooleanArray(a.size)
        val matchB = BooleanArray(b.size)

        if (a.size.toLong() * b.size <= LCS_CAP) {
            val lcs = lcsLength(a, b)
            var i = a.size
            var j = b.size
            while (i > 0 && j > 0) {
                if (a[i - 1] == b[j - 1]) {
                    matchA[i - 1] = true
                    matchB[j - 1] = true
                    i--; j--
                } else if (lcs[i - 1][j] >= lcs[i][j - 1]) {
                    i--
                } else {
                    j--
                }
            }
        }

        val ops = ArrayList<Op>()
        var x = 0
        var y = 0
        while (x < a.size || y < b.size) {
            when {
                x < a.size && y < b.size && matchA[x] && matchB[y] -> {
                    ops += Op.Eq(a[x]); x++; y++
                }
                y < b.size && !matchB[y] -> {
                    ops += Op.Add(b[y]); y++
                }
                x < a.size && !matchA[x] -> {
                    ops += Op.Del(a[x]); x++
                }
                x < a.size -> {
                    ops += Op.Del(a[x]); x++
                }
                else -> {
                    ops += Op.Add(b[y]); y++
                }
            }
        }
        return ops
    }

    private fun lcsLength(a: List<String>, b: List<String>): Array<IntArray> {
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in 1..a.size) {
            for (j in 1..b.size) {
                dp[i][j] = if (a[i - 1] == b[j - 1]) {
                    dp[i - 1][j - 1] + 1
                } else {
                    maxOf(dp[i - 1][j], dp[i][j - 1])
                }
            }
        }
        return dp
    }
}
