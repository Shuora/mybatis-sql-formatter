package io.github.shuora.mybatissqlformatter.spike

/**
 * Minimal process-wide record store for issue #8 ("Spike：撤销、取消、性能边界").
 *
 * Each recorded line is printed to test system-out (which lands in the JUnit test XML) and kept
 * in memory so the test method can assert on it if needed. Everything under `spike/` is
 * test-only: nothing in `src/main` references this object.
 */
object SpikeMetrics {
    private val records = mutableListOf<String>()

    @Synchronized
    fun reset() {
        records.clear()
    }

    @Synchronized
    fun record(line: String) {
        records.add(line)
        println(line)
    }

    @Synchronized
    fun snapshot(): List<String> = records.toList()
}
