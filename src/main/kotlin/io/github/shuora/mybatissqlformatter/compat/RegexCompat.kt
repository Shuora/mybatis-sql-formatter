package io.github.shuora.mybatissqlformatter.compat

/**
 * Kotlin 1.7's `Regex.matchAt` is absent from the Kotlin stdlib bundled with IntelliJ IDEA
 * 2018.1 (Kotlin 1.2). This helper reproduces its contract on older stdlibs: the match must
 * start exactly at [index], otherwise `null`.
 */
internal fun Regex.matchAtCompat(input: CharSequence, index: Int): MatchResult? {
    val match = find(input, index) ?: return null
    return if (match.range.first == index) match else null
}
