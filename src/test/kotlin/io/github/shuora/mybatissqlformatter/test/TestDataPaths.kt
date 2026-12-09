package io.github.shuora.mybatissqlformatter.test

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Resolves `src/test/testData` without assuming the Gradle working directory: walks up from
 * `user.dir` until the directory exists. Both golden cases and platform fixtures live there.
 */
object TestDataPaths {
    val testDataRoot: Path = run {
        var dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (true) {
            val candidate = dir.resolve("src/test/testData")
            if (Files.isDirectory(candidate)) return@run candidate
            dir = dir.parent ?: break
        }
        error("Cannot locate src/test/testData under ${System.getProperty("user.dir")}")
    }

    fun resolve(relative: String): Path = testDataRoot.resolve(relative)
}
