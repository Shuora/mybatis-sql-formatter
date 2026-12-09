package io.github.shuora.mybatissqlformatter.golden

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * One golden case: an input Mapper XML file and its expected output file, compared character by
 * character. Cases are discovered from `src/test/testData/golden/<case>/` with the fixed file
 * names `input.xml` and `expected.xml`.
 *
 * Test convention (issue #3, spec #1 "Testing Decisions"): tests observe external behavior only —
 * given input text and style, assert output text. Never assert temporary file paths, PSI block
 * structure or backfill internals.
 */
data class GoldenCase(
    val name: String,
    val input: String,
    val expected: String,
) {
    companion object {
        fun discover(root: Path): List<GoldenCase> {
            check(Files.isDirectory(root)) { "golden testData directory not found: $root" }
            val cases = Files.list(root).use { stream ->
                stream.filter(Files::isDirectory)
                    .map { load(it) }
                    .toList()
                    .sortedBy { it.name }
            }
            check(cases.isNotEmpty()) { "no golden cases discovered under $root" }
            return cases
        }

        private fun load(dir: Path): GoldenCase {
            val name = dir.fileName.toString()
            return GoldenCase(
                name = name,
                input = readRequired(dir, "input.xml"),
                expected = readRequired(dir, "expected.xml"),
            )
        }

        private fun readRequired(dir: Path, fileName: String): String {
            val file = dir.resolve(fileName)
            check(Files.isRegularFile(file)) { "missing golden file: $file" }
            return String(Files.readAllBytes(file), StandardCharsets.UTF_8)
        }
    }
}
