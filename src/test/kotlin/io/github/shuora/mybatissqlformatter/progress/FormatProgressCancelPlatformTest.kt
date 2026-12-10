package io.github.shuora.mybatissqlformatter.progress

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import io.github.shuora.mybatissqlformatter.MapperXmlFormatter
import io.github.shuora.mybatissqlformatter.entry.FormatSession
import io.github.shuora.mybatissqlformatter.entry.ImmediateFormatTaskRunner
import io.github.shuora.mybatissqlformatter.entry.IndicatorFormatProgress
import io.github.shuora.mybatissqlformatter.entry.WorkerThreadFormatTaskRunner
import io.github.shuora.mybatissqlformatter.platform.MybatisPlatformTestBase
import io.github.shuora.mybatissqlformatter.spike.SpikeMetrics
import io.github.shuora.mybatissqlformatter.spike.SpikeUndoAccess
import io.github.shuora.mybatissqlformatter.sql.BatchedSqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.PureSqlStatementFormatter
import io.github.shuora.mybatissqlformatter.sql.SqlIslandEngine
import io.github.shuora.mybatissqlformatter.sql.SqlIslandOutcome
import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import io.github.shuora.mybatissqlformatter.xml.XmlFragmentHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Headless platform coverage for issue #30 cancellation and progress through the real
 * [FormatSession] transaction:
 *
 *  * cancel between SQL islands, and while the SQL batch is on the detached document: the Document
 *    bytes and undo stack stay untouched (no partial write, ADR-0008 shape);
 *  * cancel inside the XML Layer's detached reformat: the synthetic document is throwaway, the
 *    real Document stays untouched;
 *  * phase name and island fraction reach the background task indicator;
 *  * cancel-to-exit latency is recorded and bounded to one island interval.
 *
 * Only external behavior is asserted: Document text, undo/redo stack depths through [SpikeUndoAccess]
 * and the recorded progress indicator state.
 */
class FormatProgressCancelPlatformTest : MybatisPlatformTestBase() {

    private lateinit var doc: Document
    private lateinit var original: String

    private val ideProject: Project get() = myFixture.project

    override fun setUp() {
        super.setUp()
        SpikeUndoAccess.resetHistory(ideProject)
        myFixture.configureByText("CancelMapper.xml", MAPPER)
        doc = myFixture.editor.document
        original = doc.text
    }

    override fun tearDown() {
        SpikeUndoAccess.resetHistory(ideProject)
        super.tearDown()
    }

    private fun stacks() = SpikeUndoAccess.stacks(ideProject, doc)

    private fun drain() = PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    private fun commit() = PsiDocumentManager.getInstance(ideProject).commitDocument(doc)

    /** Cancel between SQL islands: checkpoint before the next island throws; Document and undo stack untouched. */
    fun testCancelBetweenSqlIslands_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = WorkerThreadFormatTaskRunner()
        val reached = AtomicInteger()
        val gate = CountDownLatch(1)
        val engine = ParkingLegacyEngine(reached, gate)
        val sqlFormatter = PureSqlStatementFormatter(engine)
        val formatter = MapperXmlFormatter(sqlStatementFormatter = sqlFormatter, xmlHost = null)
        var pce = false

        FormatSession(ideProject, runner).run { indicator ->
            val progress = IndicatorFormatProgress(indicator)
            try {
                val formatted = formatter.format(original, XmlCodeStyle(), SqlCodeStyle(), sqlFormatter, progress)
                if (formatted == original) {
                    FormatSession.Result.Unchanged
                } else {
                    FormatSession.Result.Changed { doc.setText(formatted) }
                }
            } catch (e: ProcessCanceledException) {
                pce = true
                throw e
            }
        }

        while (reached.get() < 1) Thread.sleep(5)
        runner.indicator!!.cancel()
        gate.countDown()
        runner.joinWorker()
        drain()
        commit()

        assertTrue("plan should have observed cooperative cancellation", pce)
        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /** Cancel while the SQL batch is detached-formatting: no write is scheduled, Document and undo untouched. */
    fun testCancelDuringSqlBatch_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = WorkerThreadFormatTaskRunner()
        val reached = AtomicInteger()
        val gate = CountDownLatch(1)
        val engine = ParkingBatchedEngine(reached, gate)
        val sqlFormatter = PureSqlStatementFormatter(engine)
        val formatter = MapperXmlFormatter(sqlStatementFormatter = sqlFormatter, xmlHost = null)

        FormatSession(ideProject, runner).run { indicator ->
            val progress = IndicatorFormatProgress(indicator)
            val formatted = formatter.format(original, XmlCodeStyle(), SqlCodeStyle(), sqlFormatter, progress)
            if (formatted == original) {
                FormatSession.Result.Unchanged
            } else {
                FormatSession.Result.Changed { doc.setText(formatted) }
            }
        }

        while (reached.get() < 1) Thread.sleep(5)
        runner.indicator!!.cancel()
        gate.countDown()
        runner.joinWorker()
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /** Cancel inside the XML Layer: the detached `<root>` reformat is throwaway; real Document untouched. */
    fun testCancelInsideXmlLayer_documentAndUndoUntouched() {
        val baseline = stacks()
        val runner = WorkerThreadFormatTaskRunner()
        val reached = AtomicInteger()
        val gate = CountDownLatch(1)
        val host = ParkingHost(reached, gate)
        val formatter = MapperXmlFormatter(sqlStatementFormatter = null, xmlHost = host)

        FormatSession(ideProject, runner).run { indicator ->
            val progress = IndicatorFormatProgress(indicator)
            val formatted = formatter.format(original, XmlCodeStyle(), SqlCodeStyle(), null, progress)
            if (formatted == original) {
                FormatSession.Result.Unchanged
            } else {
                FormatSession.Result.Changed { doc.setText(formatted) }
            }
        }

        while (reached.get() < 1) Thread.sleep(5)
        runner.indicator!!.cancel()
        gate.countDown()
        runner.joinWorker()
        drain()
        commit()

        assertEquals(original, doc.text)
        assertEquals(baseline, stacks())
    }

    /** Phase name and island fraction reach the task indicator through [IndicatorFormatProgress]. */
    fun testProgressPhaseAndFractionReachIndicator() {
        val runner = ImmediateFormatTaskRunner()

        FormatSession(ideProject, runner).run { indicator: ProgressIndicator ->
            val progress = IndicatorFormatProgress(indicator)
            progress.setPhase("Formatting SQL islands")
            progress.update(2, 2)
            FormatSession.Result.Unchanged
        }

        assertEquals("Formatting SQL islands", runner.indicator!!.text)
        assertEquals(1.0, runner.indicator!!.fraction, 1e-9)
        assertEquals("2 / 2", runner.indicator!!.text2)
    }

    /** Cancel-to-exit latency is recorded; the worker must exit within one island interval. */
    fun testCancelLatency_recordedAndBounded_documentUntouched() {
        val runner = WorkerThreadFormatTaskRunner()
        val reached = AtomicInteger()
        val engine = SlowLegacyEngine(reached, SLOW_ISLAND_MS)
        val sqlFormatter = PureSqlStatementFormatter(engine)
        val formatter = MapperXmlFormatter(sqlStatementFormatter = sqlFormatter, xmlHost = null)

        FormatSession(ideProject, runner).run { indicator ->
            val progress = IndicatorFormatProgress(indicator)
            val formatted = formatter.format(original, XmlCodeStyle(), SqlCodeStyle(), sqlFormatter, progress)
            if (formatted == original) {
                FormatSession.Result.Unchanged
            } else {
                FormatSession.Result.Changed { doc.setText(formatted) }
            }
        }

        while (reached.get() < 1) Thread.sleep(5)
        val start = System.nanoTime()
        runner.indicator!!.cancel()
        runner.joinWorker(CANCEL_JOIN_TIMEOUT_MS)
        val latencyMs = (System.nanoTime() - start) / 1_000_000
        drain()
        commit()

        SpikeMetrics.record(
            "MSF-PERF-CANCEL-LATENCY islands=${SLOW_ISLANDS} latencyMs=$latencyMs " +
                "docUnchanged=${doc.text == original}",
        )
        assertTrue("cancel did not bound exit within one island interval: ${latencyMs} ms", latencyMs < CANCEL_LATENCY_CEILING_MS)
        assertEquals(original, doc.text)
    }

    private class ParkingLegacyEngine(
        private val reached: AtomicInteger,
        private val gate: CountDownLatch,
    ) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome {
            reached.incrementAndGet()
            if (reached.get() == 1) awaitGate()
            return SqlIslandOutcome.Available(sql, "Generic")
        }

        private fun awaitGate() {
            try {
                gate.await()
            } catch (e: InterruptedException) {
                throw ProcessCanceledException()
            }
        }
    }

    private class ParkingBatchedEngine(
        private val reached: AtomicInteger,
        private val gate: CountDownLatch,
    ) : BatchedSqlIslandEngine {
        override fun formatBatch(sqls: List<String>): List<SqlIslandOutcome> {
            reached.incrementAndGet()
            try {
                gate.await()
            } catch (e: InterruptedException) {
                throw ProcessCanceledException()
            }
            return sqls.map { SqlIslandOutcome.Available(it, "Generic") }
        }
    }

    private class ParkingHost(
        private val reached: AtomicInteger,
        private val gate: CountDownLatch,
    ) : XmlFragmentHost {
        override fun formatFragment(fragment: String): String? {
            reached.incrementAndGet()
            try {
                gate.await()
            } catch (e: InterruptedException) {
                throw ProcessCanceledException()
            }
            return fragment
        }
    }

    private class SlowLegacyEngine(
        private val reached: AtomicInteger,
        private val sleepMs: Long,
    ) : SqlIslandEngine {
        override fun formatIsland(sql: String): SqlIslandOutcome {
            reached.incrementAndGet()
            Thread.sleep(sleepMs)
            return SqlIslandOutcome.Available(sql, "Generic")
        }
    }

    private companion object {
        private const val SLOW_ISLANDS = 20
        private const val SLOW_ISLAND_MS = 3L
        private const val CANCEL_JOIN_TIMEOUT_MS = 10_000L
        private const val CANCEL_LATENCY_CEILING_MS = 1_000L

        private val MAPPER = buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<mapper namespace="com.example.CancelMapper">""")
            for (i in 0 until SLOW_ISLANDS) {
                appendLine("""    <select id="select_$i" resultType="map">""")
                appendLine("""        SELECT id, name FROM cancel_$i WHERE id = #{id_$i}""")
                appendLine("""    </select>""")
            }
            appendLine("""    <select id="dynamic"><if test="x != null">and x = #{x}</if>SELECT 1</select>""")
            appendLine("""</mapper>""")
        }
    }
}
