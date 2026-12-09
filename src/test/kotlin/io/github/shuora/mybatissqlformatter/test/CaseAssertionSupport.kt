package io.github.shuora.mybatissqlformatter.test

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Test-only text and fixture-file helpers shared by the golden and idempotency assertion facilities.
 *
 * The comparison and file-reading rules were duplicated across `golden/GoldenAssert`,
 * `golden/GoldenCase`, `idempotency/IdempotencyAssert` and `idempotency/IdempotencyCases`; they live
 * here so the diagnostic contract (first mismatch offset, missing-fixture message) has one
 * implementation. Assertion messages themselves stay in the per-facility assert objects: the golden
 * and idempotency failure layouts differ on purpose (case name, line/column, unified diff).
 */
object CaseAssertionSupport {

    /**
     * First offset where [expected] and [actual] differ: -1 when the strings are equal, the common
     * prefix length when the lengths differ but the shared prefix matches, otherwise the first
     * differing character position.
     */
    fun firstMismatchOffset(expected: String, actual: String): Int {
        val common = minOf(expected.length, actual.length)
        for (position in 0 until common) {
            if (expected[position] != actual[position]) return position
        }
        return if (expected.length == actual.length) -1 else common
    }

    /**
     * Reads [fileName] under [dir] as UTF-8. [kindLabel] names the fixture kind in the check message
     * (e.g. `golden`, `idempotency case`), preserving the original per-facility diagnostic wording.
     */
    fun readRequiredText(dir: Path, fileName: String, kindLabel: String): String {
        val file = dir.resolve(fileName)
        check(Files.isRegularFile(file)) { "missing $kindLabel file: $file" }
        return String(Files.readAllBytes(file), StandardCharsets.UTF_8)
    }
}
