package io.github.shuora.mybatissqlformatter.progress

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.FormatSession
import io.github.shuora.mybatissqlformatter.entry.WorkerThreadFormatTaskRunner
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlDocumentFormatter
import io.github.shuora.mybatissqlformatter.sql.TempSqlSqlIslandEngine
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.test.MapperFixtureSupport
import io.github.shuora.mybatissqlformatter.xml.PlatformXmlFragmentHost
import kotlin.math.ceil

/**
 * Performance and cancellation-latency benchmark for issue #30 (progress, cancel and large-file
 * performance). Kept in its own test class so the regular suite is not dragged by the 2000-line
 * fixture; run it on both platforms when SQL-layer numbers matter:
 *
 * ```
 * gw test --tests '*FormatPerformanceBenchmarkTest*'
 * gw test -PplatformPath=/home/shuora/.cache/msf-agent/ide-iu/IU-2026.2.6 --tests '*FormatPerformanceBenchmarkTest*'
 * ```
 *
 * Recorded lines (`MSF-PERF-BENCH`, `MSF-PERF-CANCEL`) carry lines, top-level statement count,
 * median / P95 / worst plan-phase wall time, second-pass stability and the cancel-to-exit latency.
 * Assertions use the hard ceiling only; the 1-second soft target is a product goal recorded in
 * `docs/research/progress-cancel-perf.md`, not a brittle suite assertion (spike #8 §5).
 */
class FormatPerformanceBenchmarkTest : MybatisPlatformTestBase() {

    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    fun testBenchmark_tenLines_planTimeStableAndCancelLatency() = measure("10", STATEMENTS_SMALL)

    fun testBenchmark_twoHundredLines_planTimeStableAndCancelLatency() = measure("200", STATEMENTS_MEDIUM)

    fun testBenchmark_twoThousandLines_planTimeStableAndCancelLatency() = measure("2000", STATEMENTS_LARGE)

    private fun measure(label: String, statements: Int) {
        val original = mapperXml(statements)
        myFixture.configureByText("PerfMapper-$label.xml", original)
        val doc = myFixture.editor.document
        val project = myFixture.project
        val formatter = chainedFormatter(project)

        fun formatOnce(current: String): String =
            WriteCommandAction.runWriteCommandAction(project, Computable {
                formatter.format(current, xmlStyle, sqlStyle)
            })

        // Warm-up: JIT, PSI and platform formatter warm-up, excluded from the recorded reps. The
        // large mixed fixture needs more than one untimed pass before detached SQL PSI creation and
        // dialect reflection are on steady state; cold-start skew must not become the recorded worst.
        var current = original
        repeat(WARMUP_REPS) { current = formatOnce(current) }

        val planMs = mutableListOf<Long>()
        repeat(REPS) {
            val start = System.nanoTime()
            current = formatOnce(current)
            planMs += (System.nanoTime() - start) / 1_000_000
        }
        val stable = formatOnce(current) == current

        val lines = original.count { it == '\n' } + 1
        val topLevelStatements = MapperFixtureSupport.statements(original).size
        val elements = ELEMENT_OPEN.findAll(original).count()
        val sqlSupport = TempSqlDocumentFormatter.isSqlSupportPresent()
        val sorted = planMs.sorted()
        val median = sorted[sorted.size / 2]
        val p95Index = ceil(P95_QUANTILE * sorted.size).toInt() - 1
        val p95 = sorted[p95Index]
        val worst = sorted.last()

        val cancelLatencyMs = measureCancelLatency(project, doc, original, formatter)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        SpikeMetrics.record(
            "MSF-PERF-BENCH label=$label statements=$statements elements=$elements " +
                "topLevelStatements=$topLevelStatements lines=$lines planMs=${planMs.joinToString("/")} " +
                "min=${sorted.first()} median=$median " +
                "p95=$p95 worst=$worst idempotent=$stable sqlSupport=$sqlSupport",
        )
        SpikeMetrics.record(
            "MSF-PERF-CANCEL label=$label cancelLatencyMs=$cancelLatencyMs " +
                "docUnchanged=${doc.text == original}",
        )

        assertTrue("worst-case format over the hard ceiling: ${worst} ms", worst < HARD_CEILING_MS)
        assertTrue("second format pass must be byte-for-byte stable", stable)
    }

    /**
     * Cancels the session worker as early as possible and measures the wall time from
     * `ProgressIndicator.cancel()` to the worker thread exiting. The plan reads detached documents
     * only; on the cancel path no write command is scheduled (post-plan checkpoint, ADR-0008), so
     * the real Document stays untouched. A plan that already finished before the cancel is a
     * post-plan race and is recorded via `docUnchanged` rather than asserted here.
     */
    private fun measureCancelLatency(
        project: Project,
        doc: Document,
        original: String,
        formatter: MapperXmlFormatter,
    ): Long {
        val runner = WorkerThreadFormatTaskRunner()
        FormatSession(project, runner).run {
            val formatted = formatter.format(original, xmlStyle, sqlStyle)
            if (formatted == original) {
                FormatSession.Result.Unchanged
            } else {
                FormatSession.Result.Changed { doc.setText(formatted) }
            }
        }

        while (runner.indicator == null) Thread.sleep(2)
        val start = System.nanoTime()
        runner.indicator!!.cancel()
        runner.joinWorker(CANCEL_JOIN_TIMEOUT_MS)
        return (System.nanoTime() - start) / 1_000_000
    }

    private fun chainedFormatter(project: Project): MapperXmlFormatter {
        val sqlFormatter = PureSqlStatementFormatter(TempSqlSqlIslandEngine(project))
        return MapperXmlFormatter(sqlFormatter, PlatformXmlFragmentHost(project))
    }

    private fun mapperXml(statements: Int): String {
        val sb = StringBuilder(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.PerfMapper">
                <resultMap id="userMap" type="com.example.User">
                    <id property="id" column="id"/>
                    <result property="name" column="name"/>
                </resultMap>
                <cache flushInterval="60000"/>
            """.trimIndent(),
        )
        sb.append('\n')
        val tags = listOf("select", "insert", "update", "delete", "sql")
        for (i in 0 until statements) {
            if (i % DYNAMIC_EVERY == DYNAMIC_EVERY - 1) {
                sb.append(dynamicStatement(i))
            } else {
                sb.append(eligibleStatement(i, tags[i % tags.size]))
            }
            sb.append('\n')
        }
        sb.append("</mapper>\n")
        return sb.toString()
    }

    private fun eligibleStatement(i: Int, tag: String): String = when (tag) {
        "insert" -> """
            |    <insert id="insert_$i">
            |        INSERT INTO perf_$i (id, name, status)
            |        VALUES (#{id_$i}, #{name_$i}, 'ACTIVE')
            |    </insert>
        """.trimMargin()
        "update" -> """
            |    <update id="update_$i">
            |        UPDATE perf_$i SET name = #{name_$i}, status = 'ACTIVE'
            |        WHERE id = #{id_$i}
            |    </update>
        """.trimMargin()
        "delete" -> """
            |    <delete id="delete_$i">
            |        DELETE FROM perf_$i WHERE id = #{id_$i}
            |    </delete>
        """.trimMargin()
        "sql" -> """
            |    <sql id="columns_$i">
            |        SELECT id, name, status FROM perf_$i
            |    </sql>
        """.trimMargin()
        else -> """
            |    <select id="select_$i" resultType="map">
            |        SELECT id, name, status
            |        FROM perf_$i
            |        WHERE id = #{id_$i}
            |        AND status = 'ACTIVE'
            |        ORDER BY created_at DESC
            |    </select>
        """.trimMargin()
    }

    private fun dynamicStatement(i: Int): String = """
        |    <select id="dynamic_$i" resultType="map">
        |        SELECT id, name
        |        FROM perf_$i
        |        WHERE 1 = 1
        |        <if test="name != null">AND name = #{name_$i}</if>
        |        <foreach collection="ids" item="id">AND id = #{id}</foreach>
        |    </select>
    """.trimMargin()

    private companion object {
        private const val WARMUP_REPS = 3
        private const val REPS = 7
        private const val P95_QUANTILE = 0.95
        private const val HARD_CEILING_MS = 5_000L
        private const val CANCEL_JOIN_TIMEOUT_MS = 10_000L
        private const val DYNAMIC_EVERY = 7

        private val ELEMENT_OPEN = Regex(
            """<(select|insert|update|delete|sql)\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )

        // ~4.6 lines per element: 1 -> ~16 lines, 30 -> ~145 lines, 430 -> ~2000 lines.
        private const val STATEMENTS_SMALL = 1
        private const val STATEMENTS_MEDIUM = 30
        private const val STATEMENTS_LARGE = 430
    }
}
