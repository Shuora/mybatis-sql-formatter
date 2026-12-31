package io.github.shuora.mybatissqlformatter.compat

/**
 * Indexed collection transforms that avoid the `throwIndexOverflow` / `throwCountOverflow`
 * helpers Kotlin 2.4 inlines from `kotlin.collections.CollectionsKt`; those helpers are absent
 * from the Kotlin 1.2 stdlib bundled with IntelliJ IDEA 2018.1.
 */
internal inline fun <T, R> List<T>.mapIndexedCompat(transform: (index: Int, element: T) -> R): List<R> {
    val result = ArrayList<R>(size)
    for (index in indices) {
        result.add(transform(index, this[index]))
    }
    return result
}

internal inline fun <T> Iterable<T>.countCompat(predicate: (T) -> Boolean): Int {
    var count = 0
    for (element in this) {
        if (predicate(element)) count++
    }
    return count
}

internal inline fun <T, R> List<T>.flatMapIndexedCompat(
    transform: (index: Int, element: T) -> Iterable<R>,
): List<R> {
    val result = ArrayList<R>()
    for (index in indices) {
        for (item in transform(index, this[index])) result.add(item)
    }
    return result
}
