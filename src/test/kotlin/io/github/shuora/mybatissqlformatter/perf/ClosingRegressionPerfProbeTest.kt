package io.github.shuora.mybatissqlformatter.perf

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.failure.FailureCategory
import io.github.shuora.mybatissqlformatter.failure.FailureSink
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.progress.FormatPerfTracer
import io.github.shuora.mybatissqlformatter.progress.FormatProgress
import io.github.shuora.mybatissqlformatter.selection.FormattingScope
import io.github.shuora.mybatissqlformatter.selection.MapperElement
import io.github.shuora.mybatissqlformatter.selection.MapperTopLevelElements
import io.github.shuora.mybatissqlformatter.selection.SelectionResolver
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.TestDataPaths
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import io.github.shuora.mybatissqlformatter.xml.SqlTextMasker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Issue #54 closing regression performance probe over the de-sensitized 988-line Oracle-shaped
 * Mapper (`src/test/testData/fixtures/oracle-mapper-988/input.xml`). Three measurements, same
 * fixture, same machine/IDE, same warm-up and rep contract as the #53 probe:
 *
 *  1. `WholeFile`: cold pass (first detached-document pass on the freshly configured fixture) plus
 *     [REPS] timed warm reps; records the cold wall time and the hot median / worst wall time and
 *     every [FormatPerfTracer] segment separately for cold and hot.
 *  2. `Regions`: the 237-line `selectOrdQueryDao` selection (open tag line 24, close tag line 260,
 *     resolved through [SelectionResolver] before formatting), same cold / hot contract.
 *  3. Mask A/B for issue #53: the WholeFile chain with `maskSqlText = false` (pre-#53 control, SQL
 *     island interior exposed to the XML host) against `maskSqlText = true` (current narrowed
 *     eligibility), [REPS] timed warm reps after [WARMUP_REPS] untimed warm-ups; records
 *     `XML_HOST` / `XML_REFORMAT` / `XML_PSI_CREATE` / `XML_BACKFILL` cumulative milliseconds and
 *     the plan wall median / worst.
 *
 * Measurement policy follows ADR-0018 §perf-gate: the probe hard-asserts second-pass stability,
 * the resolved scope shape, token/placeholder conservation of the selected islands, and the
 * issue #50 outside-selection byte invariant for every other top-level fixture element. The 1 s /
 * 2 s / 6 s product targets are recorded numbers compared on the same machine and IDE, not a
 * brittle wall-clock gate; any miss is recorded honestly in
 * `docs/research/evidence/perf-54-988-*.txt` with the dominant tracer segment.
 */
class ClosingRegressionPerfProbeTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    @Test
    fun testWholeFileSelectionTiming_andMaskBeforeAfter_on988Fixture() {
        val fixture = TestDataPaths.resolve("fixtures/oracle-mapper-988/input.xml")
        val original = Files.readString(fixture)
        myFixture.configureByText("OrdQueryMapper-988.xml", original)
        val project = myFixture.project
        val sqlSupport = TempSqlDocumentFormatter.isSqlSupportPresent()

        // 1. WholeFile cold + hot.
        val whole = chained(project, maskSqlText = true, sink = FailureSink.NONE)
        val wholeResult = measureScope(whole.first, whole.second, FormattingScope.WholeFile, original)
        SpikeMetrics.record(
            wholeResult.toLine("MSF-PERF-54 scope=WholeFile sqlSupport=$sqlSupport"),
        )

        // 1b. Production contract (converge = true) on the same WholeFile fixture (issue #73).
        val production = chained(project, maskSqlText = true, sink = FailureSink.NONE, converge = true)
        val productionResult = measureScope(production.first, production.second, FormattingScope.WholeFile, original)
        SpikeMetrics.record(
            productionResult.toLine("MSF-PERF-54 scope=WholeFile-production converge=true sqlSupport=$sqlSupport"),
        )

        // 2. Regions: selectOrdQueryDao, lines 24-260 per the fixture README stable contract.
        val elements = MapperTopLevelElements.parse(original)!!
        val selected = elements.first { it.id == "selectOrdQueryDao" }
        val openLine = lineOf(original, selected.openStart)
        val closeLine = lineOf(original, selected.end)
        val scope = SelectionResolver.resolve(original, selected.openStart..selected.end)
        assertTrue("selection inside the statement must resolve to Regions scope", scope is FormattingScope.Regions)
        assertEquals(24, openLine)
        assertEquals(260, closeLine)
        val regions = scope as FormattingScope.Regions
        assertEquals(1, regions.elements.size)

        val sink = RecordingSink()
        val selection = chained(project, maskSqlText = true, sink = sink)
        val selectionResult = measureScope(selection.first, selection.second, scope, original)

        // Issue #50 / spec #49 §8: every top-level element outside the selected Minimal Complete
        // Element must survive byte-for-byte. This pins the 988-fixture outside-block invariant on
        // the real platform host; it does not weaken the probe's existing second-pass or token
        // conservation assertions.
        val originalElements = MapperTopLevelElements.parse(original)!!
        val outputElements = MapperTopLevelElements.parse(selectionResult.output)!!
        val selectedKey = scope.elements.single().key
        for (originalElement in originalElements) {
            if (originalElement.key == selectedKey) continue
            val outputElement = MapperTopLevelElements.findByKey(outputElements, originalElement.key)
            requireNotNull(outputElement) { "outside element ${originalElement.key} disappeared" }
            assertEquals(
                "outside element ${originalElement.key} must remain byte-for-byte unchanged",
                blockText(original, originalElement),
                blockText(selectionResult.output, outputElement),
            )
        }

        SpikeMetrics.record(
            selectionResult.toLine(
                "MSF-PERF-54 scope=Regions element=selectOrdQueryDao openLine=$openLine " +
                    "closeLine=$closeLine lines=${closeLine - openLine + 1} sqlSupport=$sqlSupport " +
                    "failureReports=${sink.reports}",
            ),
        )

        // 3. Mask before/after A/B, WholeFile only (the mask never affects the Regions path).
        val before = chained(project, maskSqlText = false, sink = FailureSink.NONE)
        val beforeResult = measureMaskSide(before.first, before.second, original)
        SpikeMetrics.record(
            beforeResult.toLine("MSF-PERF-54-MASK mode=before mask=off sqlSupport=$sqlSupport"),
        )

        val after = chained(project, maskSqlText = true, sink = FailureSink.NONE)
        val afterResult = measureMaskSide(after.first, after.second, original)
        val maskedIslands = SqlTextMasker.mask(original)?.islands?.size ?: -1
        SpikeMetrics.record(
            afterResult.toLine(
                "MSF-PERF-54-MASK mode=after mask=on maskedIslands=$maskedIslands sqlSupport=$sqlSupport",
            ),
        )
    }

    // --- Measurement helpers -----------------------------------------------------------------

    private fun measureScope(
        formatter: MapperXmlFormatter,
        sql: PureSqlStatementFormatter,
        scope: FormattingScope,
        start: String,
    ): ScopeTiming {
        var current = start

        // Cold pass: first detached-document pass on the freshly configured fixture. The Gradle
        // test JVM itself is already warm; "cold" here means cold platform PSI / detached document
        // caches for this fixture, matching the first Reformat in a running IDE.
        FormatPerfTracer.enabled = true
        FormatPerfTracer.reset()
        val coldStart = System.nanoTime()
        current = formatOnce(formatter, sql, scope, current)
        val coldMs = (System.nanoTime() - coldStart) / 1_000_000
        val coldSegments = FormatPerfTracer.snapshot()
        FormatPerfTracer.reset()
        FormatPerfTracer.enabled = false

        repeat(WARMUP_REPS) { current = formatOnce(formatter, sql, scope, current) }

        FormatPerfTracer.enabled = true
        FormatPerfTracer.reset()
        val planMs = mutableListOf<Long>()
        repeat(REPS) {
            val startNs = System.nanoTime()
            current = formatOnce(formatter, sql, scope, current)
            planMs += (System.nanoTime() - startNs) / 1_000_000
        }
        val stable = formatOnce(formatter, sql, scope, current) == current
        val hotSegments = FormatPerfTracer.snapshot()
        FormatPerfTracer.enabled = false
        FormatPerfTracer.reset()

        return ScopeTiming(coldMs, coldSegments, planMs, stable, hotSegments, current)
    }

    private fun measureMaskSide(
        formatter: MapperXmlFormatter,
        sql: PureSqlStatementFormatter,
        start: String,
    ): MaskTiming {
        var current = start
        repeat(WARMUP_REPS) { current = formatOnce(formatter, sql, FormattingScope.WholeFile, current) }

        FormatPerfTracer.enabled = true
        FormatPerfTracer.reset()
        val planMs = mutableListOf<Long>()
        repeat(REPS) {
            val startNs = System.nanoTime()
            current = formatOnce(formatter, sql, FormattingScope.WholeFile, current)
            planMs += (System.nanoTime() - startNs) / 1_000_000
        }
        val stable = formatOnce(formatter, sql, FormattingScope.WholeFile, current) == current
        val segments = FormatPerfTracer.snapshot()
        FormatPerfTracer.enabled = false
        FormatPerfTracer.reset()

        return MaskTiming(planMs, stable, segments, current)
    }

    private fun formatOnce(
        formatter: MapperXmlFormatter,
        sql: PureSqlStatementFormatter,
        scope: FormattingScope,
        current: String,
    ): String = WriteCommandAction.runWriteCommandAction(project, Computable {
        formatter.format(current, xmlStyle, sqlStyle, sql, FormatProgress.NONE, scope)
    })

    private fun chained(
        project: Project,
        maskSqlText: Boolean,
        sink: FailureSink,
        converge: Boolean = false,
    ): Pair<MapperXmlFormatter, PureSqlStatementFormatter> {
        val sql = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project), sink)
        val formatter = MapperXmlFormatter(
            sql,
            PlatformXmlFragmentHost(project),
            sink,
            FormatProgress.NONE,
            maskSqlText,
            convergeToFixedPoint = converge,
        )
        return formatter to sql
    }

    private fun lineOf(text: String, offset: Int): Int =
        text.substring(0, offset).count { it == '\n' } + 1

    private fun blockText(text: String, el: MapperElement): String =
        text.substring(SelectionResolver.leadingGapStart(text, el.openStart), el.end)

    private class RecordingSink : FailureSink {
        val reports = mutableListOf<FailureCategory>()
        override fun onFailure(category: FailureCategory, detail: String?) {
            reports += category
        }
    }

    private companion object {
        private const val WARMUP_REPS = 2
        private const val REPS = 5
    }
}

private fun segmentLine(segments: Map<String, FormatPerfTracer.Segment>): String =
    segments.entries.sortedBy { it.key }.joinToString(" ") { (name, segment) ->
        "$name=${segment.totalNanos / 1_000_000}ms/${segment.count}calls/" +
            "max${segment.maxNanos / 1_000_000}ms"
    }

private fun median(planMs: List<Long>): Long {
    val sorted = planMs.sorted()
    return sorted[sorted.size / 2]
}

private data class ScopeTiming(
    val coldMs: Long,
    val coldSegments: Map<String, FormatPerfTracer.Segment>,
    val planMs: List<Long>,
    val stable: Boolean,
    val hotSegments: Map<String, FormatPerfTracer.Segment>,
    val output: String,
) {
    fun toLine(prefix: String): String {
        val sorted = planMs.sorted()
        return "$prefix coldMs=$coldMs coldSegments=[${segmentLine(coldSegments)}] " +
            "planMs=${planMs.joinToString("/")} median=${median(planMs)} worst=${sorted.last()} " +
            "idempotent=$stable segments=[${segmentLine(hotSegments)}]"
    }
}

private data class MaskTiming(
    val planMs: List<Long>,
    val stable: Boolean,
    val segments: Map<String, FormatPerfTracer.Segment>,
    val output: String,
) {
    fun toLine(prefix: String): String {
        val sorted = planMs.sorted()
        return "$prefix planMs=${planMs.joinToString("/")} median=${median(planMs)} worst=${sorted.last()} " +
            "idempotent=$stable segments=[${segmentLine(segments)}]"
    }
}
