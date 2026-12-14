package io.github.shuora.mybatissqlformatter.perf

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.SqlTextMasker
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Issue #53 performance probe over the de-sensitized 988-line Oracle-shaped Mapper
 * (`src/test/testData/fixtures/oracle-mapper-988/input.xml`, rebuilt per spec #49 Further Notes).
 *
 * The probe isolates the XML Layer cost that SQL-text masking targets: the production chain runs
 * WholeFile scope; [FormatPerfTracer] records `XML_HOST` (detached XML PSI creation + platform
 * reformat nested as `XML_PSI_CREATE` / `XML_REFORMAT`) and `XML_BACKFILL`. The SQL Layer engine is
 * injected as in [FormatPerformanceBenchmarkTest]; on an IDE without Database Tools it degrades to a
 * decidable no-op, so the wall time and XML segments remain comparable between the baseline run
 * (`MSF_PERF53_MODE=baseline`, pre-implementation, the issue #53 red probe) and the post-implementation
 * run (`MSF_PERF53_MODE=after`).
 *
 * Measurement contract mirrors the #30 / #36 benchmarks: one cold pass, two untimed warm-ups, then
 * [REPS] timed warm reps; the report line carries per-segment cumulative millis, call count and
 * single-call max, the plan wall-time list, median and worst, and second-pass idempotency. The probe
 * hard-asserts only second-pass stability; the ≥50% XML Layer reduction and the no-total-regression
 * targets are recorded numbers compared on the same machine and IDE, not a brittle wall-clock gate
 * (ADR-0018 §perf-gate policy).
 */
class WholeFileSqlMaskPerfProbeTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    @Test
    fun testWholeFileXmlLayerTiming_on988LineOracleFixture() {
        val fixture = TestDataPaths.resolve("fixtures/oracle-mapper-988/input.xml")
        val original = Files.readString(fixture)
        myFixture.configureByText("OrdQueryMapper-988.xml", original)
        val project = myFixture.project
        val formatter = chainedFormatter(project)

        fun formatOnce(current: String): String =
            WriteCommandAction.runWriteCommandAction(project, Computable {
                formatter.format(current, xmlStyle, sqlStyle)
            })

        var current = original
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

        val mode = System.getenv("MSF_PERF53_MODE") ?: "probe"
        val lines = original.trimEnd().count { it == '\n' } + 1
        val statements = STATEMENT_OPEN.findAll(original).count()
        // Issue #53 hit rate: source-block islands captured by the mask on this fixture; inline
        // single-line islands are deliberately left verbatim (SqlTextMasker narrowing rule).
        val maskedIslands = SqlTextMasker.mask(original)?.islands?.size ?: -1
        val sorted = planMs.sorted()
        val median = sorted[sorted.size / 2]
        val segmentLine = segments.entries.sortedBy { it.key }.joinToString(" ") { (name, segment) ->
            "$name=${segment.totalNanos / 1_000_000}ms/${segment.count}calls/" +
                "max${segment.maxNanos / 1_000_000}ms"
        }
        SpikeMetrics.record(
            "MSF-PERF-53 mode=$mode lines=$lines statements=$statements maskedIslands=$maskedIslands " +
                "planMs=${planMs.joinToString("/")} median=$median worst=${sorted.last()} " +
                "idempotent=$stable segments=[$segmentLine]",
        )

        assertTrue("second format pass must be byte-for-byte stable", stable)
    }

    private fun chainedFormatter(project: Project): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private companion object {
        private const val WARMUP_REPS = 2
        private const val REPS = 5

        private val STATEMENT_OPEN = Regex(
            """<(?:select|insert|update|delete|sql)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}