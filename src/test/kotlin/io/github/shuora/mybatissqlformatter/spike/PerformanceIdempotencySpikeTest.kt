package io.github.shuora.mybatissqlformatter.spike

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Headless spike for issue #8, questions 3 (performance boundary) and 4 (idempotency pre-check).
 *
 * Measures wall time of the platform `ReformatCode` action on generated Mapper-XML-shaped fixtures
 * of roughly 10 / 200 / 2000 lines, plus a synthetic in-memory plan-building loop that bounds the
 * plugin's own scanning/descriptor overhead. Numbers are recorded to test system-out
 * (`SPIKE-PERF` lines); assertions use a loose upper bound only, so the suite does not depend on
 * machine load.
 *
 * Scope note (also recorded in the research note): this is IntelliJ Community headless, without the
 * Database Tools and SQL plugin, so the SQL Layer cost (temp `.sql` document + SQL formatter) is
 * **not** measured here; the measured action time covers action dispatch, the platform XML
 * formatter and document commit.
 *
 * Test-only: nothing in `src/main` references this probe.
 */
class PerformanceIdempotencySpikeTest : BasePlatformTestCase() {

    fun testTenLines_reformatTimeAndIdempotency() = measure("10", STATEMENTS_SMALL)

    fun testTwoHundredLines_reformatTimeAndIdempotency() = measure("200", STATEMENTS_MEDIUM)

    fun testTwoThousandLines_reformatTimeAndIdempotency() = measure("2000", STATEMENTS_LARGE)

    private fun measure(label: String, statements: Int) {
        val original = mapperXml(statements)
        myFixture.configureByText("PerfMapper.xml", original)
        val doc = myFixture.editor.document

        val isEdt = ApplicationManager.getApplication().isDispatchThread
        val threadName = Thread.currentThread().name

        // Warm-up: JIT / PSI warm-up, excluded from the recorded reps.
        reformat()

        val actionMs = mutableListOf<Long>()
        val planMs = mutableListOf<Long>()
        repeat(REPS) {
            val actionStart = System.nanoTime()
            reformat()
            actionMs += (System.nanoTime() - actionStart) / 1_000_000

            val planStart = System.nanoTime()
            val sink = planOverhead(statements)
            planMs += (System.nanoTime() - planStart) / 1_000_000
            check(sink > 0) { "plan overhead constant folded away" }
        }

        // Idempotency pre-check: one more reformat on the already-formatted document.
        val first = doc.text
        reformat()
        val second = doc.text
        val firstMismatch = first.zip(second).indexOfFirst { (a, b) -> a != b }

        val lines = doc.text.count { it == '\n' } + 1
        SpikeMetrics.record(
            "SPIKE-PERF label=$label statements=$statements lines=$lines " +
                "actionMs=${actionMs.joinToString("/")} actionMin=${actionMs.min()} " +
                "actionMedian=${median(actionMs)} planMs=${planMs.joinToString("/")} " +
                "thread=$threadName edt=$isEdt " +
                "idempotent=${first == second} lengths=${first.length}/${second.length} " +
                "firstMismatch=$firstMismatch",
        )

        assertEquals(first, second)
        if (label == "2000") {
            // Loose ceiling only; the spec's 1-second target is a product goal, not a spike assertion.
            assertTrue(
                "2000-line reformat too slow: ${median(actionMs)} ms",
                median(actionMs) < SLOW_CEILING_MS,
            )
        }
    }

    private fun reformat() {
        myFixture.performEditorAction(IdeActions.ACTION_EDITOR_REFORMAT)
    }

    /** Synthetic scanning/descriptor-building overhead; touches no document. */
    private fun planOverhead(statements: Int): Int {
        var sink = 0
        repeat(statements) { i ->
            sink += "SELECT id, name, status FROM perf_$i WHERE id = #{id_$i}\n".length
        }
        return sink
    }

    private fun median(values: List<Long>): Long = values.sorted().let { it[it.size / 2] }

    private fun mapperXml(statements: Int): String {
        val sb = StringBuilder(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <mapper namespace="com.example.PerfMapper">
            """.trimIndent(),
        )
        for (i in 0 until statements) {
            sb.append(
                """
                    |    <select id="select_$i" resultType="map">
                    |        SELECT id, name, status
                    |        FROM perf_$i
                    |        WHERE id = #{id_$i}
                    |        AND status = #{status_$i}
                    |        ORDER BY created_at DESC
                    |    </select>
                """.trimMargin(),
            )
            sb.append('\n')
        }
        sb.append("</mapper>\n")
        return sb.toString()
    }

    companion object {
        private const val REPS = 3
        private const val SLOW_CEILING_MS = 10_000L

        // ~7 lines per statement: 1 -> ~10 lines, 28 -> ~200 lines, 285 -> ~2000 lines.
        private const val STATEMENTS_SMALL = 1
        private const val STATEMENTS_MEDIUM = 28
        private const val STATEMENTS_LARGE = 285
    }
}
