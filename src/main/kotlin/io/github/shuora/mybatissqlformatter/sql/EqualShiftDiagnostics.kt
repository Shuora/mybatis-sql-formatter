package io.github.shuora.mybatissqlformatter.sql

/**
 * Internal in-memory record seam for non-fatal SQL Layer layout diagnostics (issue #51).
 *
 * Unlike [io.github.shuora.mybatissqlformatter.failure.FailureSink], these records are not
 * user-reportable failures: they observe conservative degradation paths that already keep their
 * existing output semantics unchanged. The object is plain Kotlin with no Project, PSI or platform
 * dependency; [snapshot] is consumed by pure-seam tests the same way
 * [io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer] exposes its accumulators to the
 * performance gate test. A recorded diagnostic must never change what the formatter returns.
 */
internal object EqualShiftDiagnostics {
    private val records = mutableListOf<String>()

    /** Clear every recorded diagnostic; called before a pure-seam test that asserts on records. */
    @Synchronized
    fun reset() {
        records.clear()
    }

    /** Record one one-line diagnostic observation. */
    @Synchronized
    fun record(line: String) {
        records.add(line)
    }

    /** Immutable copy of the current diagnostic records, in insertion order. */
    @Synchronized
    fun snapshot(): List<String> = records.toList()
}
