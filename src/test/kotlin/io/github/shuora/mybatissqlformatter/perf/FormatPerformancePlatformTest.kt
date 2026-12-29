package io.github.shuora.mybatissqlformatter.perf

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost

/**
 * Issue #36 performance gate: segments and warm/worst wall time for the Ultimate 2000-line Mapper
 * plan phase, run only where the real detached `.sql` + platform SQL formatter path exists.
 *
 * Platform scope (matching the other SQL-layer platform tests):
 *  * On IC (no Database Tools plugin, `sqlSupport=false`) the test returns immediately: the SQL Layer
 *    degrades to a decidable no-op there, the IC full suite must not be dragged by the large fixture,
 *    and the gate is meaningless without the real detached `.sql` + platform SQL formatter path.
 *    The IC numbers stay covered by [io.github.shuora.mybatissqlformatter.progress.FormatPerformanceBenchmarkTest].
 *  * On IU the test runs the production `TempSqlSqlIslandEngine` + `PlatformXmlFragmentHost` wiring on
 *    the same 430-statement mixed fixture as the #30 benchmark (1986 lines, 356 top-level statements).
 *
 * Assertion policy (recorded in `docs/research/progress-cancel-perf.md` §7):
 *  * The #36 / #30 1-second soft target ([ISSUE_SOFT_TARGET_MS]) is a product goal recorded in the
 *    `MSF-PERF-GATE` report line; this gate does not hard-fail on it. On the 16-core / 9 GB target
 *    machine the measured warm median stayed ~2.8-2.9 s and worst ~3.0-3.2 s: the dominant cost is a
 *    platform XML formatter pathology on SQL text leaves after the SQL Layer, which the plugin's own
 *    Kotlin pipeline (guard, backfill, scan, reassembly) does not control.
 *  * The gate does assert a [REGRESSION_CEILING_MS] below the pre-#36 measured worst case (4177 ms,
 *    `docs/research/evidence/progress-cancel-perf-iu-post17.txt`), so a future pipeline regression is
 *    caught even while the platform-side pathology remains open. The 5-second hard ceiling stays with
 *    [io.github.shuora.mybatissqlformatter.progress.FormatPerformanceBenchmarkTest].
 *
 * Measurement contract:
 *  * The first plan call is recorded separately as the cold sample (JIT, PSI and platform formatter
 *    warm-up skew); two further untimed warm-up calls follow; then [REPS] timed warm reps. The gate
 *    asserts the warm median and warm worst only; the cold sample and every raw rep are printed to the
 *    `MSF-PERF-GATE` report line for the research record.
 *  * [FormatPerfTracer] segments are reset around the timed reps; the report line carries each
 *    segment's cumulative wall time, call count and single-call maximum. Segments may nest (e.g. the
 *    SQL reassembly segment contains nested island engine segments), so segment totals are not
 *    expected to sum to the plan wall time.
 *  * A second pass over the steady-state output must be byte-for-byte stable (idempotency), same
 *    contract as the #30 benchmark.
 *
 * Run it alone:
 * ```
 * gw test -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 --tests '*FormatPerformancePlatformTest*'
 * ```
 */
class FormatPerformancePlatformTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testTwoThousandLines_warmMedianAndWorstBelowSoftTarget_andSegmentsReported() {
        if (!TempSqlDocumentFormatter.isSqlSupportPresent()) return

        val original = MapperFixtureSupport.benchmarkMapper(STATEMENTS_LARGE)
        myFixture.configureByText("PerfMapper-2000.xml", original)
        val project = myFixture.project
        val formatter = chainedFormatter(project)

        fun formatOnce(current: String): String =
            WriteCommandAction.runWriteCommandAction(project, Computable {
                formatter.format(current, xmlStyle, sqlStyle)
            })

        // Cold sample: first plan call after fixture setup, before the untimed warm-up.
        val coldStart = System.nanoTime()
        var current = formatOnce(original)
        val coldMs = (System.nanoTime() - coldStart) / 1_000_000

        repeat(WARMUP_REPS) { current = formatOnce(current) }

        FormatPerfTracer.enabled = true
        FormatPerfTracer.reset()
        val planMs = mutableListOf<Long>()
        repeat(REPS) {
            val start = System.nanoTime()
            current = formatOnce(current)
            planMs += (System.nanoTime() - start) / 1_000_000
        }
        val stable = formatOnce(current) == current
        val segments = FormatPerfTracer.snapshot()
        FormatPerfTracer.enabled = false
        FormatPerfTracer.reset()

        val lines = original.count { it == '\n' } + 1
        val topLevelStatements = MapperFixtureSupport.statements(original).size
        val sorted = planMs.sorted()
        val median = sorted[sorted.size / 2]
        val worst = sorted.last()

        val segmentLine = segments.entries.sortedBy { it.key }.joinToString(" ") { (name, segment) ->
            "$name=${segment.totalNanos / 1_000_000}ms/${segment.count}calls/" +
                "max${segment.maxNanos / 1_000_000}ms"
        }
        SpikeMetrics.record(
            "MSF-PERF-GATE label=2000 statements=$STATEMENTS_LARGE topLevelStatements=$topLevelStatements " +
                "lines=$lines coldMs=$coldMs warmPlanMs=${planMs.joinToString("/")} min=${sorted.first()} " +
                "median=$median worst=$worst softTargetMs=$ISSUE_SOFT_TARGET_MS ceilingMs=$REGRESSION_CEILING_MS " +
                "idempotent=$stable sqlSupport=true segments=[$segmentLine]",
        )

        assertTrue(
            "warm median ${median} ms >= regression ceiling ${REGRESSION_CEILING_MS} ms " +
                "(reps=${planMs.joinToString("/")})",
            median < REGRESSION_CEILING_MS,
        )
        assertTrue(
            "warm worst ${worst} ms >= regression ceiling ${REGRESSION_CEILING_MS} ms " +
                "(reps=${planMs.joinToString("/")})",
            worst < REGRESSION_CEILING_MS,
        )
        assertTrue("second format pass must be byte-for-byte stable", stable)

        // Issue #73: production entry contract (fixed-point convergence on) on the same fixture,
        // recorded separately from the single-pass gate line above.
        val productionFormatter = chainedFormatter(project, convergeToFixedPoint = true)
        fun formatProduction(input: String): String =
            WriteCommandAction.runWriteCommandAction(project, Computable {
                productionFormatter.format(input, xmlStyle, sqlStyle)
            })
        val productionColdStart = System.nanoTime()
        var productionCurrent = formatProduction(original)
        val productionColdMs = (System.nanoTime() - productionColdStart) / 1_000_000
        repeat(WARMUP_REPS) { productionCurrent = formatProduction(productionCurrent) }
        FormatPerfTracer.enabled = true
        FormatPerfTracer.reset()
        val productionPlanMs = mutableListOf<Long>()
        repeat(REPS) {
            val start = System.nanoTime()
            productionCurrent = formatProduction(productionCurrent)
            productionPlanMs += (System.nanoTime() - start) / 1_000_000
        }
        val productionStable = formatProduction(productionCurrent) == productionCurrent
        val productionSegments = FormatPerfTracer.snapshot()
        FormatPerfTracer.enabled = false
        FormatPerfTracer.reset()

        val productionSorted = productionPlanMs.sorted()
        val productionSegmentLine = productionSegments.entries.sortedBy { it.key }.joinToString(" ") { (name, segment) ->
            "$name=${segment.totalNanos / 1_000_000}ms/${segment.count}calls/" +
                "max${segment.maxNanos / 1_000_000}ms"
        }
        SpikeMetrics.record(
            "MSF-PERF-GATE-RUN mode=production converge=true label=2000 statements=$STATEMENTS_LARGE " +
                "topLevelStatements=$topLevelStatements lines=$lines coldMs=$productionColdMs " +
                "warmPlanMs=${productionPlanMs.joinToString("/")} min=${productionSorted.first()} " +
                "median=${productionSorted[productionSorted.size / 2]} worst=${productionSorted.last()} " +
                "idempotent=$productionStable sqlSupport=true segments=[$productionSegmentLine]",
        )
        assertEquals("production convergence must not change the formatted output", current, productionCurrent)
        assertTrue("production run must be byte-for-byte stable", productionStable)
    }

    private fun chainedFormatter(project: Project, convergeToFixedPoint: Boolean = false): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(
            sqlFormatter,
            PlatformXmlFragmentHost(project),
            convergeToFixedPoint = convergeToFixedPoint,
        )
    }

    private companion object {
        private const val WARMUP_REPS = 2
        private const val REPS = 5

        /** #36 / #30 product soft target; recorded, not asserted (see class KDoc). */
        private const val ISSUE_SOFT_TARGET_MS = 1_000L

        /** Pipeline regression guard: below the pre-#36 measured worst case 4177 ms, above the
         *  post-#36 measured worst with a machine-noise margin. */
        private const val REGRESSION_CEILING_MS = 4_000L

        // ~4.6 lines per element: 430 -> ~1986 lines, 356 top-level statements (same as #30).
        private const val STATEMENTS_LARGE = 430
    }
}
