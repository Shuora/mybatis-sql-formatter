package io.github.shuora.mybatissqlformatter.progress

import java.util.concurrent.ConcurrentHashMap

/**
 * Internal segment timing seam for issue #36 ("Performance: IU 2000-row Mapper misses the #30
 * 1-second soft target").
 *
 * The tracer is disabled by default; every measurement call first checks the [enabled] flag, so a
 * disabled run pays at most one volatile read per instrumented call site. It holds no Project, PSI,
 * `CodeStyleSettings` or platform service: segments are plain nanosecond accumulators, and the pure
 * formatter layers' observable behavior is unchanged whether tracing is on or off.
 *
 * Scope (matching `docs/research/progress-cancel-perf.md` §7): mapper detection, SQL region scan,
 * per-island detached-file PSI creation, platform reformat, dialect reflection, placeholder
 * mask / backfill / restore, SQL reassembly, XML detached-file PSI creation, XML reformat, XML
 * backfill and the whole XML layer. The perf gate test resets the tracer around its recorded reps and
 * prints the segment totals to the `MSF-PERF-GATE` report line; nothing here is asserted on in
 * regular suites.
 */
internal object FormatPerfTracer {

    /** Cumulative [totalNanos], call [count] and single-call [maxNanos] for one segment. */
    data class Segment(
        val totalNanos: Long,
        val count: Int,
        val maxNanos: Long,
    ) {
        /** Average nanoseconds per call; 0 when the segment was never hit. */
        val avgNanos: Long
            get() = if (count == 0) 0L else totalNanos / count
    }

    /** `false` (default) makes every [measure] a plain delegating call with no timing. */
    @Volatile
    var enabled: Boolean = false

    private val segments = ConcurrentHashMap<String, Segment>()

    /** Clears every segment accumulator; called by the perf gate test before its recorded reps. */
    fun reset() {
        segments.clear()
    }

    /** Records one [nanos] sample under [name]; a disabled tracer discards it. */
    fun record(name: String, nanos: Long) {
        if (!enabled) return
        segments.merge(name, Segment(nanos, 1, nanos)) { a, b ->
            Segment(a.totalNanos + b.totalNanos, a.count + b.count, maxOf(a.maxNanos, b.maxNanos))
        }
    }

    /**
     * Times [block] under [name] when tracing is on; returns [block]'s result unchanged. The block
     * is still invoked and its exceptions still propagate when tracing is off.
     */
    fun <T> measure(name: String, block: () -> T): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            record(name, System.nanoTime() - start)
        }
    }

    /** Immutable copy of the current segment accumulators, in insertion-independent iteration order. */
    fun snapshot(): Map<String, Segment> = segments.toMap()
}
